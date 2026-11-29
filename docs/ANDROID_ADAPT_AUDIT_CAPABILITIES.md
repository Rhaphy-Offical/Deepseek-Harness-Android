# DSHA 设备能力安卓适配度审查（设备能力 / 权限 / 传感器维度）

> 审查日期：2026-11-29。时间盒 45 分钟。**只读审查**：未改源码、未构建、未安装 APK、未授权任何权限、未弹 SAF、未改系统设置、未发消息、未改 UI。
> 审查对象：`D:\dsh plus\android`（`app/src/main/java/ai/deepseek/dsh/android/{bridge,host}/`）对照上游 DSH `D:\dsh plus\deepseek-harness-master\deepseek-harness-master`（`docs/tool-catalog.md` 为权威工具清单）。
> 对照报告：`DSH_MISSING_FEATURES.md`、`COMPAT_SCAN_2026_11_28.md`、`WIN_COMPAT_FIXED.md`、`FLOAT_CHAT_UI.md`、`CAPABILITY_MISREPORT_FIX.md`、`AI_APK_CAPABILITY_DIAGNOSIS.md`、`host/adb/WIRELESS_PAIRING_REPORT.md`。
>
> **与另一子 agent 的分工**：本报告只负责设备能力/权限/传感器；预设、创造模式、插件/工具目录兼容性由另一 agent 负责。实验性兼容工具（`cua`/`browser_navigate`/`user_terminal_run`/`subagent_oar`/`liveshare_device_share`/`enter_worktree` 等）仅在本报告做设备能力侧的交叉引用，不重复其结论。

---

## 0. 口径、设备与状态定义

### 0.1 设备与连接方式

| 项 | 值 |
|---|---|
| 本次唯一在线设备 | `20042969`（Redmi 23073RPBFC / `device=xun` / Android 15 / SDK 35 / arm64-v8a） |
| 手机 `ZY32MZXR7D` | **离线**（`adb devices` 无此项）→ 该设备全部能力未测 |
| adb 路径 | `C:\Users\MECHREVO\AppData\Local\Android\Sdk\platform-tools\adb.exe` |
| App 进程 | PID `16662`，`webview_devtools_remote_16662` 可用 |
| CDP 方式 | `adb -s 20042969 forward tcp:9222 localabstract:webview_devtools_remote_16662` + 复用 `_tools/mp_cdp.mjs`，只读表达式 `_tmp/capaudit_readonly.js` |
| 采集时刻 | CDP `ts=1795935037661`（约 2026-11-29 14:40 本机时间） |

### 0.2 状态标签

- 🟢 **真实可用**：本轮只读实测状态为真，且有权限/桥接/历史实调用证据支撑。
- 🟡 **可用但受限 / 降级**：入口与权限在，但语义、路径或触发条件缩水。
- 🔴 **声明了但实测不可用 / 完全缺失**：状态宣称或工具 schema 存在，但真实链路失败或代码不存在。
- ⚪ **可用但 AI 不知道**：原生/RPC 层可用，但模型工具目录（`DshHostEngine.toolSchemas()`）或 `AgentGuidance` 未暴露。
- ⚫ **上游无此概念**：Android 专属能力，上游桌面 DSH 无等价工具（不计为 Android 移植缺口）。

### 0.3 “上游是否有”的判定

以 DSH `docs/tool-catalog.md` + upstream `packages/` 为准：上游有 `bash`/`terminal_*`/`schedule_*`/`job_*`/`computer_use`(实验 CUA)/`stagehand_*`、`present`、`skill`、`workflow` 等；**没有**相机、麦克风、通知、无障碍、设备管理员、悬浮窗、SAF、剪贴板、位置、蓝牙、传感器、通知气泡的专用工具。因此这些项目属于 DSHA 自研的 Android 新增能力，本报告的“上游是否有”列按此标注。

---

## 1. 结论速览

| 维度 | 结论 |
|---|---|
| 权限真值（本轮 CDP） | `accessibility=false`（但 `accessibilityEnabled=true`、`accessibilityConnected=false`）、`deviceAdmin=true`、`storage=true`、`notifications=true`、`camera=true`、`microphone=true`、`media=true`、`overlay=true`、`installUnknown=true`、`wirelessAdb=true` |
| shell/adb 后端 | `backend=adb-wireless, privileged=true, spake2=true`（本轮实测已是 uid 2000 提权通道，与 11-28 报告里的 `app-uid` 不同，说明状态已变化） |
| 最严重问题 1 | **无障碍总开关关闭**：服务在 `ENABLED_ACCESSIBILITY_SERVICES` 里，但 `accessibility_enabled=0` → `AccessibilityState.isUsable()=false` → `computer_use`/`device_screen`/`device_screen_describe` 全部不可用 |
| 最严重问题 2 | **设备管理员“激活但无策略执行”**：`force-lock`/`reset-password`/`wipe-data`/`disable-camera` 已在 `device_admin.xml` 声明，代码里只有 status/activate，无任何工具可调用 |
| 最严重问题 3 | **通知气泡 / 麦克风采集“可用但 AI 不知道”**：`notifier.*`、`media.*` RPC 已接入 DesktopBridge + LocalDshHost，但 `toolSchemas()` 无对应工具，`AgentGuidance` 也未提及 |
| 最严重问题 4 | **`device_camera` schema 文案与实现相反**：schema 说“打开系统相机由用户拍照”，实现是 `Camera2` 静默抓拍 |
| 完全缺失（非退化） | 位置、蓝牙、传感器：`AndroidManifest.xml` 无权限声明，全代码树无 `LocationManager`/`BluetoothAdapter`/`SensorManager` 引用，工具层无入口 |
| 历史仍失败项 | `device_screenshot` 运行时 `Status:-1`（`COMPAT_SCAN_2026_11_28`）；本轮未复测（避免写文件） |
| 已验证可用（历史实调用） | 相机拍照、麦克风录音、SAF 目录选择、悬浮窗显示/同会话发送、通知权限、剪贴板读取、`dshctl` 全套命令、无线调试提权 |

---

## 2. 能力清单表

图例：🟢真实可用 / 🟡受限 / 🔴不可用或缺失 / ⚪AI 不知道 / ⚫上游无概念。
“证据”列标注本轮（11-29）只读实测与历史报告的区分。

| 能力 | 上游 DSH 是否有 | DSHA 是否真实可用 | 证据 | 限制 |
|---|---|---|---|---|
| **相机** | ⚫ 无（桌面无相机工具） | 🟢 可用（权限+实现+历史实拍） | 本轮 `permissionStatus.camera=true`；`appops CAMERA: allow`；Manifest `CAMERA`；`DeviceCamera.capture()` 走 Camera2 静默抓 JPEG；`CAPABILITY_MISREPORT_FIX.md` 实拍 `photo-*.jpg` 1.3 MB；`COMPAT_SCAN` 中 `device_camera_capture` 在工具目录 | `device_camera` **schema 文案错误**（说“打开系统相机、用户按快门”，实为静默抓拍）；后置镜头优先，无变焦/闪光/多摄控制；无实时取景；拍照落工作区后才交给 `read_image` |
| **通知（POST_NOTIFICATIONS）** | ⚫ 无（DSH account 通知 ≠ OS 通知） | 🟢 可用 | 本轮 `permissionStatus.notifications=true`；`appops POST_NOTIFICATION: allow`；`dshctl notify <文本>` 已实现（`DshCtl.kt:356-382`）；`DshNotifier` 通道 `dsh_agent_bubble` | 只能发“用户可见提示”，**不读取他人通知内容**；`AgentGuidance` 未把 `dshctl notify` 列入示例（只在 `dshctl help` 里） |
| **无障碍（读屏/点击/输入）** | ⚠️ 近似（实验 CUA/stagehand，桌面） | 🔴 **声明了但实测不可用** | 本轮 CDP `accessibility=false`、`accessibilityEnabled=true`、`accessibilityConnected=false`；adb `settings get secure enabled_accessibility_services` = `ai.deepseek.dsh.android/...DshAccessibilityService`，但 `accessibility_enabled=0`；`AccessibilityState.isUsable()` 三条件缺 master+connected；`COMPAT_SCAN` 中 `device_screen_describe` 报“无障碍服务未启用” | 服务代码本身完整（`DshAccessibilityService.kt` 1082 行：describe/click/#index/tap_xy/swipe_xy/input/home/back、跨窗口、快照签名防误触），但**用户未开启总开关**即全链路不可用；`dshctl perm request accessibility` 只打开通用设置页，需用户再找“已下载的服务→DSH”；未改设置（按要求） |
| **设备管理员** | ⚫ 无 | 🟡 激活成功，但**策略无法被调用** | 本轮 `permissionStatus.deviceAdmin=true`；adb `dumpsys device_policy` 显示 `ai.deepseek.dsh.android/.bridge.DshDeviceAdminReceiver` active；`res/xml/device_admin.xml` 声明 `force-lock`/`reset-password`/`wipe-data`/`disable-camera`/`limit-password`/`watch-login`/`expire-password`/`encrypted-storage` | 代码只在 `CapabilityManager`/`DshCtl` 提供 `status`/`activate`，**全代码树无 `DevicePolicyManager.lockNow()/resetPassword()/wipeData()/setCameraDisabled()` 调用**；AI 工具目录无相应工具 → 只有“已激活”状态可读，策略形同虚设 |
| **悬浮窗 / overlay** | ⚫ 无 | 🟢 可用（权限+历史真机显示） | 本轮 `permissionStatus.overlay=true`、`appops SYSTEM_ALERT_WINDOW: allow`；`FloatWindowService`+`FloatChatAdapter` 实现，`FLOAT_CHAT_UI.md` 真机证据（同会话显示/发送，截图 `fc_float2/6/8.png`）；`dshctl float status/show/hide/progress/send` | 本轮 CDP 经 `__DSH_POST__('floatwindow.status')` 返回 `{unsupported}` —— 这是**路由不匹配**（该 RPC 走 typert/本机桥，不是 DesktopBridge），不是能力失效；历史报告 `floatwindow.status` 曾返回 `running:false, visible:false, permissionGranted:true`；后台 WebView `setInterval` 被节流，靠原生 pulse 补偿；后台发送落库回归未跑完 |
| **SAF 文件（ACTION_OPEN_DOCUMENT_TREE）** | ⚠️ 部分（桌面 fs 工具；SAF 为 Android 专属） | 🟡 可用但写入受限 | `DirectoryPicker.kt`（真实 tree URI 持久化 + 多工作区）、`DirectoryPickerEarlyScript`/`WorkspaceUiSyncScript` 同步前端；`COMPAT_SCAN` 与 `WORKSPACE_*` 报告证明选择/列举可用；`dshctl fs write/list/exec` 限定 SAF 工作区 | `content://` 工作区**不支持直接文件读写**：`ExtraTools.read_image`、`MediaTools`、`PluginAutoAdapter`、`LocalDshHost` 写入均明确拒绝并降级；SAF tree 只能列根目录、不支持子路径列举；本轮未弹选择器（按要求） |
| **剪贴板** | ⚫ 无专用工具 | 🟢 可用 | `CapabilityManager.openBrowser()` 失败兜底写剪贴板；`DeviceCapabilities.clipboardText()`；`DshCtl.kt:70` `dshctl clipboard`；`DesktopBridge.clipboard.readImage`；`AgentGuidance` 明示 `dshctl clipboard` | 本轮**未读取用户剪贴板**（隐私，只读原则）；后台 clipboard 写入可能被系统拒绝，代码已 try/catch 并省略提示 |
| **位置** | ⚫ 无 | 🔴 **完全缺失** | `AndroidManifest.xml` 无任何 `ACCESS_FINE_LOCATION`/`ACCESS_COARSE_LOCATION`；全代码树无 `LocationManager` 引用；`docs/tool-catalog.md` 无位置工具 | 不是“声明但不可用”，而是从未声明；AI 工具目录也没有；若需支持要新增 manifest 权限+运行时请求+工具 schema |
| **蓝牙** | ⚫ 无 | 🔴 **完全缺失** | Manifest 无 `BLUETOOTH*`/`BLUETOOTH_CONNECT`/`BLUETOOTH_SCAN`；全代码树无 `BluetoothAdapter`；工具目录无 | 同上；无线 ADB 配对走的是 adbd TLS/SPAKE2，**不是**蓝牙，勿混淆 |
| **传感器** | ⚫ 无 | 🔴 **完全缺失** | Manifest 无 `ACTIVITY_RECOGNITION`/`BODY_SENSORS`；全代码树无 `SensorManager`；`dumpsys device_policy` 显示 `mAdminCanGrantSensorsPermissions=false`；工具目录无 | `device_admin.xml` 无传感器策略；设备管理员激活不授予传感器读取 |
| **麦克风** | ⚫ 无 | 🟢 可用（权限+历史实录） | 本轮 `permissionStatus.microphone=true`、`appops RECORD_AUDIO: allow`；Manifest `RECORD_AUDIO` + `MODIFY_AUDIO_SETTINGS`；`DesktopBridge.MEDIA_OPS` 含 `media.recordAudio/recordVideo/stop/status` → `MediaCapture`；`CAPABILITY_MISREPORT_FIX.md` 实录 4,849 B m4a / 1024 ms | **⚪ AI 不知道**：`DshHostEngine.toolSchemas()` 无 `media.*` 工具，`AgentGuidance` 无示例；模型只能走页面/JS 桥或 `dshctl`（`dshctl` 无录音子命令）；本轮未实录（避免产生文件） |
| **后台任务 / 保活** | ✅ 有（`schedule_*`/`job_*`/`workflow`） | 🟡 可用但依赖进程存活 | `KeepAliveService`：前台服务 + `START_STICKY` + `AlarmManager` 看门狗(60 s) + `onTaskRemoved` 重启；`ScheduleStore.due()` + `LocalDshHost.start()` 5 s 轮询注入 `session.prompt`；`COMPAT_SCAN` 中 `schedule_list`/`todo_write` 可用 | **定时触发是进程内 5 s 轮询，不是系统闹钟**：进程被杀/Force Stop/Doze/OEM 自启限制下不会触发（代码注释已如实声明“不承诺永生”）；`COMPAT_SCAN` 中无 `schedule_delete/update` |
| **通知气泡（动作按钮 + RemoteInput 回复）** | ⚫ 无（DSH 无 OS 通知动作） | ⚪ 原生可用，AI 无工具 | `DshNotifier.kt`：channel `dsh_agent_bubble`，`publish/update/cancel/pending/drain/ack/status`；`NotifyReplyReceiver` 接收 RemoteInput 内联回复、动作按钮、正文点击，nonce 去重；`DesktopBridge.NOTIFIER_OPS` + `LocalDshHost` RPC 已接线；通知权限本轮为真 | **AI 不知道**：`toolSchemas()` 无 `notifier.*`，`AgentGuidance` 无示例；模型侧只有 `dshctl notify <文本>`（纯文本，无动作/回复框）；本轮未发布通知（避免打扰用户）；“气泡”是通知动作/RemoteInput 语义，**不是 Android 12 Bubble API**，无 `setBubbleMetadata` |
| **shell / adb** | ✅ 有（`bash`/`terminal_*`） | 🟢 可用（本轮已提权） | `DeviceShell.exec()` 三后端：Android API 兼容层 → 无线 ADB(uid 2000) → app-uid `ProcessBuilder(/system/bin/sh)`；`DeviceShell.builtinHandler` 拦截 `dshctl`；`COMPAT_SCAN` 中 `bash echo` 成功；本轮 CDP `wirelessStatus.backend=adb-wireless, privileged=true` | `bash` 在设备上缺 `command`/`type`/`paste`/`awk`/`python3` 等，PATH 为空（`COMPAT_SCAN`）；`pwsh` 未注册（Windows 兼容层仅给 overlay 插件局部 win32 面，见 `WIN_COMPAT_FIXED.md`）；本轮未执行非只读 shell 命令 |
| **无线调试 / adb-wireless 提权** | ⚫ 无（桌面无此概念） | 🟢 可用（本轮实测已建立） | 本轮 CDP `wirelessStatus={backend:"adb-wireless",privileged:true,spake2:true}`；adb `settings get global adb_wifi_enabled=1`、`development_settings_enabled=1`；`DeviceShell.enableWirelessPrivileges()` mDNS 发现 + ADB AUTH；`CAPABILITY_MISREPORT_FIX.md` 中 `id → uid=2000(shell)` | `dshctl wireless pair <6位码>` 仍需审批令牌 + 用户在系统界面输入当前 6 位码；`DeviceShell.pairWireless` 注释仍写“未打包 libadb.so / SPAKE2 不可用”（**过期文档**，实际 `NativeSpake2.available()` 已加载 `libadb.so`）；系统设置里的“配对码配对设备”授权的是电脑 key，不是应用 key；本轮未重新配对 |
| **存储 / 全文件访问（MANAGE_EXTERNAL_STORAGE）** | ⚠️ 部分（桌面 fs 工具） | 🟢 可用 | 本轮 `permissionStatus.storage=true`、`appops MANAGE_EXTERNAL_STORAGE: allow`；Manifest 声明；历史拍照/录音/截图写入 `/storage/emulated/0/aaaaa` 成功 | 与设备管理员无关；`dshctl fs scope` 明确区分 app-uid 与 adb-wireless 可见范围 |
| **媒体库读（READ_MEDIA_*）** | ⚫ 无 | 🟢 可用 | 本轮 `permissionStatus.media=true`（三项全 granted）；`CAPABILITY_MISREPORT_FIX.md` 已修三套状态口径不一致的 bug | `DshCtl.HELP` 文案仍漏 `media`（`PERMISSION_KEYS` 已支持），属展示缺陷 |
| **安装未知应用（installUnknown）** | ⚫ 无 | 🟡 权限位真，但无安装器 | 本轮 `permissionStatus.installUnknown=true`、`appops REQUEST_INSTALL_PACKAGES: allow` | 全代码树无 `PackageInstaller`/`ACTION_INSTALL_PACKAGE` 调用；历史报告已注明“权限位 ≠ 具备安装器功能”；APK 构建工具链在 `/data/local/tmp/apkbuild/`，但有工具链不等于有安装入口 |
| **内建浏览器 / 截图** | ✅ 有（stagehand_*，桌面） | 🟡 浏览器可用、`device_screenshot` 历史失败 | `CAPABILITY_MISREPORT_FIX.md` 修掉 `browser.status` 假阴性后 `browser.open/dom/screenshot/close` 均真机成功（截图 145 KB）；`COMPAT_SCAN` 中 `device_screenshot` 报 `Failed to take screenshot. Status:-1`，而 adb `screencap` 成功 | 本轮 CDP `browser.status` 未单独复测；`device_screenshot` 本轮未复测（避免写文件）；当前 adb-wireless 后端可用，可走 `bash screencap -p` + `read_image` 作为替代路径 |

---

## 3. 重点标出：“声明了但实测不可用” / “可用但 AI 不知道”

### 3.1 声明了但实测不可用（🔴）

1. **无障碍：`accessibilityEnabled=true` 但 `accessibility=false`**
   - 三套状态面（`CAPABILITY_MISREPORT_FIX.md` 定义）现在口径一致，真值就是 false。根因是 `settings get secure accessibility_enabled=0`（系统总开关关），服务虽在 enabled 列表但未 `onServiceConnected`。
   - 受影响工具：`computer_use`、`device_screen`、`device_screen_describe`（`COMPAT_SCAN` 已实测后者报错）。
   - `DshHostEngine` 的 tool schema 已在描述里要求“先 dshctl perm status”，所以 AI **知道要检查**，但检查后得到的 `false` 会让用户误以为“服务没装”，实际是总开关没开 → 引导文案不够精确。

2. **设备管理员：策略声明齐全但零调用路径**
   - `device_admin.xml` 声明 8 类策略，`DshCtl`/`CapabilityManager` 只有 `admin status|activate`。AI 工具目录无 `device_admin_lock` 等工具。
   - 属于“配置层面声明了、运行层面不可用、AI 层面完全不知道”的三重断点。

3. **`device_camera` schema 与实现语义相反**
   - Schema（`DshHostEngine.kt:1690`）："capture opens the system camera and the USER takes the photo"。
   - 实现（`DeviceCamera.kt:17-19`）："设备静默拍照：不拉起系统相机、不要求用户按快门"。
   - 这是**“AI 被告知了错误能力”**，比“AI 不知道”更有害：模型会向用户承诺“请按快门”。

4. **`device_screenshot`（历史实测失败，本轮未复测）**
   - `COMPAT_SCAN_2026_11_28.md:45`：工具在目录，调用返回 `截图失败：exitCode=1 ... Status:-1`，同设备 adb `screencap` 成功 → App 侧截图链路故障，不是未实现。
   - `WIN_COMPAT_FIXED.md` 未触及该链路；本轮为避免写文件未复测 → 状态保持“历史失败/待复测”。

5. **位置 / 蓝牙 / 传感器：完全缺失**
   - 无 manifest 权限、无系统 API 引用、无工具 schema。不在“声明但不可用”范畴，而是“从未声明”。如果任何文档/提示词暗示支持，应删除。

### 3.2 可用但 AI 不知道（⚪）

| 能力 | 原生/RPC 层证据 | AI 侧断点 |
|---|---|---|
| 通知气泡（`notifier.publish/update/pending/drain/ack/status`） | `DesktopBridge.NOTIFIER_OPS`、`LocalDshHost:1610-1612`、`DshNotifier` 完整实现且通知权限已授予 | `DshHostEngine.toolSchemas()` 无 `notifier.*`；`AgentGuidance` 无示例；模型只能发纯文本 `dshctl notify` |
| 麦克风录音（`media.recordAudio/recordVideo/stop/status`） | `DesktopBridge.MEDIA_OPS` → `MediaCapture`，历史实录 4,849 B m4a | `toolSchemas()` 无 `media.*`；`dshctl` 无录音子命令 |
| 设备管理员策略（force-lock / wipe-data / disable-camera 等） | 权限已激活，`device_admin.xml` 声明 | 无 `DevicePolicyManager` 调用、无工具 schema |
| SAF 多工作区管理（`workspace.list/create/select/remove`） | `DshHostEngine:973-1018` RPC 已实现 | 是否在工具 schema 中未逐项验证（归另一 agent 的工具目录维度） |
| 无线 ADB 提权（当前已 privileged） | CDP 实测 `backend=adb-wireless, privileged=true` | `AgentGuidance` 已告知 `dshctl wireless status`，AI 能发现；但 `DeviceShell.pairWireless` 注释过期，可能影响后续维护者判断 |

---

## 4. 按优先级的修复 / 补全建议

> 以下均未动手，仅给最小可行方向。

### P0（用户可感知且在设备能力维度可独立闭环）

1. **无障碍总开关的精确引导**
   - 在 `device_capability(status)` / `computer_use` 的失败结果里区分三种状态：`enabled in settings=true, master=false, connected=false`（当前） vs 未安装服务 vs 服务已崩溃。
   - 给出可点击路径：`设置 → 辅助功能/无障碍 → 已下载的服务 → DSH 移动端 → 打开`；`dshctl perm request accessibility` 目前只打开通用无障碍页，建议直接定位到服务列表。
   - 这是当前**唯一阻断 CUA/屏幕控制全维度**的配置问题，且无需改代码即可由用户解决。

2. **修正 `device_camera` schema 文案**
   - 改为："capture silently grabs one JPEG frame via Camera2 and saves it into the workspace; no system camera UI and no user shutter. Returns the saved path only after the file exists."
   - 落点：`DshHostEngine.kt:1690` 的 `functionTool("device_camera", ...)` 描述。

3. **补 `notifier.*` / `media.*` 的 AI 工具入口**
   - 最小方案：在 `toolSchemas()` 增加 `notifier_publish`（title/body/actions[{key,title,replyLabel}])、`notifier_pending`/`notifier_drain`、`media_record`/`media_stop`，并在 `AgentGuidance` 加用法示例。
   - 不重建 assets：这些都是 Kotlin 侧经典宿主工具；preview 路径若要让 Worker 里的 AI 看到，还需按另一 agent 的工具目录方案挂载。

4. **`device_screenshot` 链路修复**
   - 优先走已验证的 `device.shell.exec("screencap -p <workspace路径>")` + `read_image`，避开 App 侧截图 API 的 `Status:-1`。
   - 当前 `adb-wireless` 后端已建立，权限条件具备；修完需在 `20042969` 上复测。
   - 本轮未复测，修复前先补一条只读诊断（返回 shell backend + screencap exitCode）。

### P1（语义/可信度）

5. **设备管理员：二选一收口**
   - 若不需要策略执行：从 `device_admin.xml` 删除未用策略，并在 UI/dshctl 明确“仅用于状态展示”，避免夸大。
   - 若需要：补 `dshctl admin lock|wipe|disable-camera` + `DshHostEngine` 工具 schema + 一次性确认令牌（复用 `DshCtl.pendingMarker`）；`wipe-data` 必须二次强确认。

6. **位置 / 蓝牙 / 传感器：显式标注不支持**
   - 保持 manifest 不加权限；在能力说明/system prompt 中写清“本设备助手无位置/蓝牙/传感器能力”，避免模型被通用 system prompt 误导后承诺。

7. **`installUnknown` 语义澄清**
   - UI 面板文案改为“允许安装未知应用（权限位）—— 本应用尚无安装器入口”，与 `CAPABILITY_MISREPORT_FIX.md` 未修项 4 一致。

8. **三套状态口径与文案补齐**
   - `DesktopBridge.permissionStatus()` 补 `wirelessPairing`/`shellBackend`/`developerOptions`/`wirelessAdbReason`/`accessibilityEnabled`/`accessibilityConnected`（`CAPABILITY_MISREPORT_FIX.md` 未修项 1）。
   - `DshCtl.HELP` 补 `media` 一行（未修项 7）。
   - `DeviceShell.pairWireless` 注释删除“未打包 libadb.so/SPAKE2 不可用”的过期描述（`NativeSpake2` 现为 true）。

### P2（工程卫生 / 长期）

9. **后台任务语义**：在 `schedule_*` 工具描述里写明“进程内 5 s 轮询，进程被杀后不触发；保活服务不能对抗强制停止/Doze”，避免 AI 把它当系统级定时器承诺。
10. **SAF 工作区**：UI 在创建/选择 `content://` 工作区时立即提示“此工作区仅支持列举与读取，不支持写入/拍照落盘/插件安装”，减少后续 `WORKSPACE_NOT_FILE_BACKED` 错误。
11. **权限请求可达性**：`dshctl perm request <key>` 对 `camera`/`microphone`/`media` 走运行时弹窗（需前台 Activity），对 `accessibility`/`overlay`/`storage`/`notifications` 只能拉系统设置页；建议在工具返回里明确 `pending` 与“用户需手动确认”的区别（现已在 `DshCtl` 文案中，保持）。

---

## 5. 未测项（如实标注）

| 未测项 | 原因 |
|---|---|
| 手机 `ZY32MZXR7D` 全部能力 | 设备离线，`adb devices` 无此项 |
| 相机实际拍照（本轮） | 避免产生新文件；权限与实现用 adb 只读 + 历史实拍证据支撑 |
| 麦克风实际录音（本轮） | 同上；历史报告已有 4,849 B m4a 实证 |
| 通知气泡实际发布 / 点击 / RemoteInput 回复 | 只读原则，未发通知、未点按钮；权限与代码路径已确认 |
| 剪贴板实际读取 | 保护用户隐私，未读 |
| 悬浮窗实际显示 / 后台发送（本轮） | 只读原则，未改 UI；`FLOAT_CHAT_UI.md` 有历史真机证据；本轮 CDP 路由不匹配导致 `floatwindow.status` 返回 unsupported |
| `device_screenshot` 本轮复测 | 需写截图文件，违反只读约束；沿用 11-28 失败结论 |
| `dshctl status` 直调 | 需经审批桥/权限令牌，可能改变设备状态；用同源 `window.__DSH_PERMISSIONS__.status()` 代替 |
| `shell id` / `dshctl fs scope` 本轮复测 | 避免执行非只读命令；用 CDP `wirelessStatus.privileged=true` 交叉确认 |
| SAF 选择器实际弹出 | 明确禁止弹 SAF |
| 无障碍 describe/click 实效 | 总开关关闭，未改设置；开启后才能测 |
| 位置 / 蓝牙 / 传感器真机探测 | 无权限无代码，属静态判定，无需实测 |
| Windows 兼容层 / 实验工具注册状态 | 属另一 agent 分工；本轮仅引用 `WIN_COMPAT_FIXED.md` / `COMPAT_SCAN` 结论 |

---

## 6. 证据索引

| 文件 | 用途 |
|---|---|
| `_tmp/capaudit_readonly.js`（临时，会话目录） | 本轮 CDP 只读表达式：`__DSH_PERMISSIONS__.status()`、`device.info`、`device.wirelessAdb.status`、`floatwindow.status`、`host.describe` |
| `_tools/mp_cdp.mjs` | 复用的 CDP 客户端（Node v24 全局 WebSocket） |
| `app/src/main/AndroidManifest.xml` | 权限声明全集（无位置/蓝牙/传感器） |
| `bridge/CapabilityManager.kt` | 权限入口、设备管理员激活、无线调试诊断、overlay 设置 |
| `bridge/DesktopBridge.kt` | `device.info`/`device.permissions.status`/`device.wirelessAdb.*`/`notifier.*`/`media.*`/SAF `directory.pick` |
| `bridge/DshAccessibilityService.kt`、`host/AccessibilityState.kt`（位于 `DeviceCapabilities.kt`） | 无障碍三条件真值判定与完整屏幕操作实现 |
| `bridge/DshNotifier.kt`、`bridge/NotifyReplyReceiver.kt` | 通知气泡/RemoteInput 实现 |
| `bridge/FloatWindowService.kt`、`bridge/FloatChatAdapter.kt` | 悬浮窗会话归属与聊天渲染 |
| `bridge/KeepAliveService.kt` | 前台服务 + AlarmManager 保活 |
| `host/DeviceCapabilities.kt`、`host/DshCtl.kt`、`host/DshCommands.kt` | 设备能力 provider、`dshctl` 命令调度、斜杠命令 |
| `host/DeviceShell.kt`、`host/adb/{AdbPairingClient,ShizukuCompat}.kt`、`host/adb/WIRELESS_PAIRING_REPORT.md` | 三后端 shell、SPAKE2/libadb.so、配对方案 |
| `host/DeviceCamera.kt`、`host/MediaCapture.kt` | 相机静默抓拍、录音/录视频 |
| `host/DirectoryPicker.kt` | SAF tree URI 持久化与多工作区 |
| `host/DshHostEngine.kt:1633-1694` | AI 工具 schema（`computer_use`/`dshctl`/`device_capability`/`device_camera`/`device_screen`） |
| `res/xml/device_admin.xml` | 8 类设备管理员策略声明（无调用路径） |
| `_tools/CAPABILITY_MISREPORT_FIX.md`、`_tools/COMPAT_SCAN_2026_11_28.md`、`_tools/FLOAT_CHAT_UI.md`、`_tools/WIN_COMPAT_FIXED.md`、`_tools/AI_APK_CAPABILITY_DIAGNOSIS.md`、`_tools/DSH_MISSING_FEATURES.md` | 历史真机交叉证据与已知缺口 |

> 红线：本轮未修改任何源码、preset、Manifest、系统设置或设备文件；`adb forward` 仅为主机侧端口转发，未改变应用状态。
