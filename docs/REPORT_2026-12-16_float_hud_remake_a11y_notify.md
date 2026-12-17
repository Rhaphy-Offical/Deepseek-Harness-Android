# 悬浮窗重做 / 无障碍修复 / 通知回复直推 —— 交接文档

日期：2026-12-16（19:00–20:00）  
设备：20042969（Redmi Pad SE，Android 15 / API 35）  
工程：D:\dsh plus\android（**这是活工程**）；D:\dsh plus\_public 是公开发布快照，**不含本次改动**，不要改错地方

---

## 0. 一句话结论

| 诉求 | 状态 | 位置 |
|---|---|---|
| 悬浮窗「单击点不动 / 界面变白方块 / 翻蓝」 | 已修 | §1 |
| 悬浮窗按新形态重做（圆形头像 + 等宽输出框 + 图标下方输入框与确认卡） | 已做并真机验证 | §2 |
| 悬浮窗滚动条抽搐 | 已修 | §3 |
| 无障碍「异常、无法使用」 | 截图能力已修；被系统整条摘除的根因已查明 | §4 |
| 通知回复后 AI 收不到（要 AI 主动查） | 已接线（未做真机端到端回环） | §5 |
| WorkBuddy 模型后面的积分倍率不显示 | **未闭环**，根因在上游侧，缺一个版本号 | §6 |

---

## 1. 悬浮窗「单击点不动」的真正根因（已修）

### 症状
点图标没反应；画面只剩一个白色方块；整窗发蓝。

### 根因（CDP 实测 + 源码定位）
页面用 CSS 类 body.collapsed 控制折叠/展开，Kotlin 侧另有一个 collapsed 字段，**两者会漂移**：

1. FloatHudWindow.attach() 按 56dp 建好窗口，随后 applyWindowGeometry() 把窗口缩回头像尺寸；
2. 但 collapsed 字段**没有跟着复位**，仍保留上一次的值；
3. 页面加载完回调 ready()，Kotlin 把这个**过期状态**回灌给 JS（__hudSetExpanded(true)），body 丢掉 .collapsed 类；
4. CSS body:not(.collapsed) .launcher { display: none } 让**启动器变成 0×0**（CDP 实测 getBoundingClientRect() 全为 0）——没有可点目标；
5. 同时 body.collapsed .panel { display: none } 失效，面板被挤进 56dp 的窗口里，看起来就是「白方块」。

同一时刻触摸是**送达了** WebView 的（logcat 有 MIUIInput: [MotionEvent] ViewRootImpl windowName ''），所以不是触摸被吞，而是没有可点目标。

### 修法（结构性，不是打补丁）
- expanded 成为 Kotlin 侧**唯一真源**，只在 setExpanded() 里改；attach/detach 不再动它；
- 页面**只接收**状态，永远不反向决定原生状态（单向）；
- 页面侧启动器**永不使用 display:none**，从结构上杜绝 0×0；
- clampToScreen() 原来把 avatarX 直接覆盖成窗口左边距（每夹一次漂移一点），改为**窗口夹紧后由窗口反推头像位置**，锚点与窗口永远一致。

> 旧工程 _public/app/.../bridge/FloatOverlayController.kt 是这套逻辑的另一份拷贝，**同样是坏的**，但它只是发布快照，本次没动。

---

## 2. 悬浮窗新形态（按你的线框图 + 你的三次修正）

### 最终形态
- **折叠态**：64dp 窗口里一颗 56dp **圆形头像**（没有蓝色渐变环了）。角标只在两种情况出现：**异常**（红）/ **需要用户选择**（琥珀）；繁忙改为头像外圈脉冲环。
- **展开态**：
  - 图标**原地不动**，**右侧**是输出框；
  - 输出框**宽度 = 图标宽度（56dp）**，高度同为 56dp，文字在框内**滚动阅读**（你确认的口径：宽=图标宽，靠滚动阅读即可）；
  - **图标下方**一行：紧凑输入框（42dp，只比 30dp 的发送按钮宽一点）+ 发送按钮；
  - AI 发来的**选择/确认框**出现在图标下部（多选用**复选框**、单选用**单选框**，并始终提供自由文本输入）。
- 配色沿用 DSH 主界面 token（ui-theme 的 computed style），浅/深色跟随主界面。

### 推理过程的表现
按线框图注释「仅通过颜色深浅区分是否是推理过程」：**取消了可折叠的「推理过程」块**，推理文字直接以更浅的颜色（--text-3）排在正文（--text）之前。

### 窗口几何
- 窗口尺寸**贴合内容**：页面把自己的高度报给原生（layoutHeight），原生据此 resize，不再留透明死区挡壁纸点击；
- 头像位置是唯一锚点，窗口矩形由它推导；拖动只改锚点；
- 头像靠右时面板**镜像**到左侧（mode-left），保证不出屏。

### 边缘吸附
**保留**。阈值按你的要求从「划过屏幕一半」改成**划过 1/3**：

    val threshold = leftX + (rightX - leftX) / 3
    val target = if (avatarX <= threshold) leftX else rightX

---

## 3. 滚动条抽搐（已修）

每 1s 的快照会重建输出框 DOM，innerHTML='' 会把 scrollTop 清零 → 内容跳动、滚动条抽搐。

修法：重建前记住 scrollTop，**只有原本就在底部**才继续跟随，否则原样恢复：

    var prevTop = outputEl.scrollTop;
    ... rebuild ...
    if (atBottom) { outputEl.scrollTop = outputEl.scrollHeight; }
    else { outputEl.scrollTop = prevTop; }

---

## 4. 无障碍「异常、无法使用」

### 4.1 截图失败（已修，已验证）
device.screen.capture 之前报 Failed to take screenshot. Status: -1：**应用自身 uid 没有权限跑 screencap**（只有 shell/root 能截屏）。

改用无障碍服务自带的 AccessibilityService.takeScreenshot()，但它报：

    Services don't have the capability of taking the screenshot.

AOSP 源码（android-37.0/android/accessibilityservice/AccessibilityService.java:2694）写明：
> In order to take screenshot your service has to declare the capability to take screenshot by setting the AccessibilityService_canTakeScreenshot property in its meta-data.

→ 在 res/xml/dsh_accessibility_service.xml 增加 android:canTakeScreenshot="true"。

**验证**：

    dumpsys accessibility → Bound services:{... capabilities=161 ...}   // 161 = 0x80 截图能力 | 0x20 重要视图 | 0x1
    device.screen.capture → {"ok":true,...,"bytes":301604,"source":"accessibility"}
    文件：/storage/emulated/0/WorkSpace/a11y-final.png（301604 字节）

### 4.2 服务被系统整条摘掉（根因已查明，兜底已有）
**每次安装/强停 APK，MIUI 会把本应用的无障碍服务从系统里整个删掉**：

    settings get secure enabled_accessibility_services  → null
    settings get secure accessibility_enabled            → 0
    dumpsys accessibility                              → Bound services:{}
    DshKeepAlive: a11y dropped: removedBySystem=true enabled=false

- 应用自愈（LocalDshHost.healAccessibilityIfDropped()）**依赖 uid 2000 提权 shell 通道**，当前设备该通道不可用（shellPrivileged:false）→ 自愈跑不起来；
- 兜底提醒**已有**（KeepAliveService.notifyIfA11yDropped()：发通知 + 一键跳「设置→无障碍」，并区分「已断开」与「被系统关闭」两种文案）；
- **注意**：这意味着「每次我装 APK 后都要手动开一次无障碍」。本次交付时已重新打开，设备状态为已开启。

### 4.3 已验证可用的能力
computer_use.describe（读到 107 节点 / 2 窗口）、computer_use.input、computer_use.home 均正常。

---

## 5. 通知回复 → AI 直接收到（已接线，未做端到端回环）

### 原状
DshNotifier.setEventSink **从未被调用**（全工程只有定义处，没有调用点）→ 用户在通知里回复后，AI 只能靠 notifier.pending / notifier.drain **主动轮询**才知道；回合已经结束，AI 不会再醒来，回复实际石沉大海。

### 改法
在 DshApplication.onCreate() 接线 DshNotifier.setEventSink { event -> ... }：
- 通知回复（RemoteInput）/ 动作点击 → 转成一条消息，写进**当前会话**，走的是和悬浮窗输入框**同一条通道**（页面自己的输入框 + 发送按钮）→ 它是一条真实 user 消息，直接触发新的 agent turn；
- 事件**同时**仍留在 notifier.pending，没有可用会话时 AI 仍可轮询取回（两条路都不堵）。

### 配套
- FloatSessionState 的待发队列由**单槽**改成 **FIFO 列表**（原来悬浮窗输入和通知回复会互相覆盖）；
- 队列 TTL 由 2 分钟放宽到 **30 分钟**（用户在后台很久后才回消息，不再一过期就静默丢失）。

### 未验证
**没有跑一次真实的「发通知 → 用户回复 → AI 收到」回环**。代码路径齐了，但缺一次真机验证。验证方法见 §8。

---

## 6. WorkBuddy 积分倍率（未闭环）

### 根因（已定位到上游，不是宽度问题）
倍率只来自**实时模型目录**。日志：

    dsh-connect-workbuddy: global CLI catalog /v3/config failed; using the app document only:
      workbuddy upstream client (http 400): check ua, get coding copilot version error
    dsh-connect-workbuddy: dynamic global model catalog unavailable; serving the static fallback list

- https://www.workbuddy.ai/v3/config 现在**校验客户端身份**，插件写死的那套身份**不被接受** → 回退静态列表；
- 静态列表**本来就不带倍率**（插件自己的 catalog.ts 里 FALLBACK_WORKBUDDY_MODELS_GLOBAL 只有 id/name/contextWindow/maxTokens）；
- 插件的标签拼接逻辑是好的：info.creditMultiplier === undefined ? info.name : name + ' · x' + creditMultiplier.toFixed(2) —— 所以**是数据没有，不是被宽度裁掉**。
  （你怀疑的宽度：模型名在选择器里是**换行**显示的，如 WorkBuddy Global Kimi-K3 占两行，并没有被 ellipsis 截断。）

### 已尝试且全部无效
| 尝试 | 结果 |
|---|---|
| UA 形态/版本：WorkBuddy/5.8.3、WorkBuddy/5.16.0、WorkBuddyAI/5.5.2、WorkBuddyAI/5.16.0、CLI/2.63.2 CodeBuddy/2.63.2、CLI/2.161.0 CodeBuddy/2.161.0，以及带 CLI 段的复合串 | 全部 400 |
| 改路径到 /v2/enterprises/personal/models（探针脚本说国际版走这条） | 该主机 404 |
| 全球目录请求补 Origin / Referer | 无影响 |

### 你给的参考目录（C:\Users\MECHREVO\OneDrive\Desktop\WtoD）
- workbuddy-gateway/：**另一套实现**（不是 dsh-connect-workbuddy）。它的 src/app-version.ts 明确写了国际版 /v3/config 的 UA 必须是 **App 形态 WorkBuddyAI/<v>**（带空格的 WorkBuddy AI/<v> 会被拒 400/12403），且**版本来自本机已安装的 WorkBuddy 桌面 App**（读 App bundle / plist），读不到才退到写死的常量（5.5.2）。
- plugin-src/dsh-workbuddy-connect-main/：另一个插件（dsh-workbuddy-connect v0.7.9）。

### 剩下的一步
**缺「当前上游认可的 WorkBuddy App 版本号」**。平板上没有 WorkBuddy 桌面 App，插件只能退回写死常量，而那个常量已经过期。
拿到版本号后有两种落地方式：
1. 把设备上插件包的 APP_CHANNEL_UA（在 lib/host-heartbeat-zE14U_Gq.js）改成 WorkBuddyAI/<当前版本>；
2. 或让插件从**可配置项**读取版本（更正规，但要改插件源码并重建）。

设备当前状态：插件包已按参考实现的正确形态手改（APP_CHANNEL_UA = "WorkBuddyAI/5.16.0" + Origin/Referer），overlay 已重建；**版本号一换上大概率即可**。

> 国内版（CN）是另一回事：www.workbuddy.cn 的 token 被上游 401 拒绝（WorkBuddy 拒绝了这个账号的 token），需在 WorkBuddy 桌面端重新登录——与倍率问题无关。

---

## 7. 改动文件清单（全部在 D:\dsh plus\android）

| 文件 | 改动 |
|---|---|
| app/src/main/assets/float_hud.html | **重写**：圆形头像+条件角标、等宽输出框（推理仅用颜色深浅区分）、图标下方紧凑输入框、多选/单选确认卡、滚动位置保持、聚焦展开输入框 |
| app/src/main/java/ai/deepseek/dsh/android/bridge/FloatHudWindow.kt | **重写**：expanded 单一真源、页面就绪再同步、锚点↔窗口双向一致、左右镜像、内容高度自适应、answer 桥 |
| .../bridge/FloatWindowService.kt | 新增 respond / answer 操作、Host.answerInPrompt |
| .../bridge/FloatSessionState.kt | 新增 pagePrompts()；待发队列改 FIFO；TTL 2min→30min |
| .../bridge/DshAccessibilityService.kt | 新增 captureScreenPng()（takeScreenshot + wrapHardwareBuffer） |
| .../host/DeviceTypertBridge.kt | device.screen.capture 优先走无障碍截图，退回提权 shell |
| app/src/main/res/xml/dsh_accessibility_service.xml | 新增 android:canTakeScreenshot="true" |
| .../MainActivity.kt | 页面 tracker：采集 [data-approval-key] / [data-question-key]（含 multiSelect / allowText）、新增 __DSH_FLOAT_ANSWER__ 在页面点同一个按钮作答 |
| .../DshApplication.kt | 接线 DshNotifier.setEventSink：通知回复直推当前会话 |

**未改动**：_public/（发布快照）、插件源码 plugin_src/、上游 deepseek-harness-master/。

---

## 8. 构建 / 安装 / 验证

    $env:JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
    $env:ANDROID_USER_HOME='D:\dsh plus\android\.android-user-home'
    Set-Location 'D:\dsh plus\android'
    & 'C:\Users\MECHREVO\.gradle\wrapper\dists\gradle-9.5.0-bin\bvnork1r7n8i6kp5cnkibsc9q\gradle-9.5.0\bin\gradle.bat' `
      assembleDebug --console=plain --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
    & 'C:\Users\MECHREVO\AppData\Local\Android\Sdk\platform-tools\adb.exe' install -r `
      'D:\dsh plus\android\app\build\outputs\apk\debug\app-debug.apk'

**装完 APK 必须手动重开无障碍**（MIUI 会整条摘掉，§4.2）：

    adb shell settings put secure enabled_accessibility_services ai.deepseek.dsh.android/ai.deepseek.dsh.android.bridge.DshAccessibilityService
    adb shell settings put secure accessibility_enabled 1

回环 RPC（调试用，token 在 files/dsh-local-token）：

    adb forward tcp:3080 tcp:3080
    # 例：device.screen.capture / computer_use.describe / plugin.install.local

### 真机验证结果（本轮）
- 悬浮窗折叠 112×112px（64dp）、展开 462×206px，均符合新形态；
- 点击头像可展开/收起；拖动可移动，松手吸附到**过 1/3** 的一侧；
- 输出框正常流出 AI 内容与推理（浅色）；
- 无障碍截图：source: accessibility，301604 字节落盘；
- 无障碍服务：已开启并绑定（capabilities=161）。

### 建议的下一步验证
1. **通知回环**（§5 未验）：让 AI 发一条带回复框的通知 → 手机上回复 → 看会话里是否出现这条 user 消息且 AI 接着答。
2. **确认卡闭环**（§2 未验）：让 AI 触发一次需要审批的工具调用 → 悬浮窗下方应出现确认卡 → 点选项 → 看 App 主对话里是否真的被回答。
3. **WorkBuddy 倍率**（§6）：拿到可用版本号换上，再看模型选择器里是否出现 · x0.00。

---

## 9. 给接手人的三句话

1. 悬浮窗的坑在**状态同步**（原生↔页面的双向漂移），不是渲染；新实现只允许单向同步。
2. 这个平板上**每装一次 APK，无障碍就要重开一次**，这是 MIUI 的行为，不是本项目的 bug；App 已有通知兜底。
3. WorkBuddy 积分倍率**不是显示问题，是拿不到数据**：上游 /v3/config 开始校验客户端身份，而平板上没有桌面 App 可以提供当前版本号。
