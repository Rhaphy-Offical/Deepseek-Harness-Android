# 悬浮窗「轻量对话」大改 —— 设计与真机验证

时间盒：2026-11-29 约 09:00–09:50。构建：`assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata`，多次 BUILD SUCCESSFUL（日志 `_build_float_chat5/6/7/8.log`），`adb install -r` 成功。

## 1. 会话归属（最高优先级）

**悬浮窗显示/发送的都属于「切后台前 DSHA 前台正在进行」的会话，绝不新建会话。**

- 注入脚本的 tracker（`INJECT_BRIDGE_JS_A` 的 `window.__DSH_FLOAT_SESSION_TRACKER__` 区块）每次快照都用
  `localStorage['dsh.sessions.current'].sessionId` 覆盖 `activeSid`；只读取页面已存在的当前会话。
- 历史优先走页面 Worker 通道 `session.history`（wire：`result.value.events[]`，`user/message` 的文本在
  `data.content[]`，`assistant/message` 在 `data.message.content[]`）；UI 会话在前端以 `session-<uuid>`
  标识且不在 Worker 的 `session.prompt` 会话表里，因此补充从页面 DOM
  （`[data-chat-flow-kind=user]` / `assistant-step[data-chat-group-part=response]` / `turn-error`）
  折叠消息，保证悬浮窗看到的就是主界面那条对话。
- **发送**：悬浮窗输入框 → `FloatWindowService.send()` preview 分支只把文本排入 companion 队列
  （不再调用 Kotlin 引擎的 `session.prompt`，也不调用 `session.create`）；页面 tracker 取走后
  直接写页面自己的输入框并点击「发送消息」按钮，因此消息进入**当前会话 A**。
  `domSend()` 用 `textContent + InputEvent('input')` 触发 React 受控输入框，延迟 400ms 再点击，
  避免用旧草稿。
- **空态**：没有当前会话时推 `messages: []`，原生显示「前往 DSHA 开始对话」入口，
  点击走 `FloatWindowService.bringAppToFront()`（复用应用 launch Intent），不创建会话。
- 真机证据：前台在会话 A（`session-31a27270-a655-45be-909a-67fe583094a9`，标题「在吗」）→
  切后台 → 悬浮窗显示该会话的「你可以用adb吗」与 AI 长回复：
  `_shots/fc_float2.png`、`_shots/fc_float6.png`、`_shots/fc_float8.png`。
  `floatwindow.status` 的 `sessionId` 与页面当前会话一致（探针 `fc_rpc_probe.js`）。

## 2. UI 对齐 DSHA / DeepSeek App 风格（非 Material）

- 主对话的真实样式由 tracker 从页面 computed style 读取并随快照推给原生
  （`floatwindow.session.style`）：`primary`（主文字）、`panel`、`userBubble`、`userText`、
  `sendBg`、`sendText`、`radius`。
- 实测页面 token：主文字 `rgb(15,17,21)=#0F1115`；用户气泡 `rgb(237,243,254)=#EDF3FE`
  + 同色系深字、圆角 `20px`；发送按钮 `rgb(65,118,230)=#4176E6`、胶囊 `999px`。
  这些值直接用在悬浮窗气泡/按钮上，未使用系统蓝或 Material 默认色。
- `float_window.xml` 的发送按钮改为普通 `TextView` + 自绘圆角胶囊（不再是 `AppCompatButton`），
  去掉 Material 系统按钮观感；`FloatTheme` 继续提供玻璃卡片、边框、阴影、输入边框等 DSH token，
  页面 token 在其之上覆盖颜色。
- 气泡：用户右对齐浅蓝灰、AI 左对齐浅灰/白底、圆角 20dp、单条最多 16 行 + 省略号，
  列表在 ScrollView 中滚动并自动落到底部。
- 真机证据：`_shots/fc_float8.png`（与 App 主界面配色一致的浅色用户气泡、蓝色胶囊发送按钮、
  灰色 AI 气泡）；对比修改前的深蓝色系统气泡 `_shots/fc_float2.png`。

## 3. 既有交互保持

后台才显示 Logo、`onActivityResumed/Paused` 的 PAUSE/RESUME 只 detach/attach window、点击 Logo 展开、
标题栏拖动、原位置展开/收起、× 收回 Logo、`FLAG_NOT_TOUCH_MODAL` 不遮挡全屏、显式清掉
`FLAG_BLUR_BEHIND`（无全屏模糊）——均未改动。

## 4. 数据流

```
页面 tracker (1s)
  ├─ session.list / session.history / floatwindow.pendingPrompt  (Worker/宿主 RPC)
  ├─ readDomMessages()  (UI 会话的权威视图回退)
  ├─ readStyleTokens()  (computed style → DSH token)
  └─ post('floatwindow.session', {sessionId,title,running,messages,style,ts})
        → DesktopBridge → FloatWindowService.onPageSession()
              → companion pageMessages/pageStyle → pollRunnable → FloatChatAdapter.render()
悬浮窗发送 → FloatWindowService.send() preview → companion pendingPrompt
        → 原生 wakePage() evaluateJavascript('__DSH_FLOAT_PULSE__')
        → tracker submitPending() → domSend() → 页面当前会话的输入框 + 发送按钮
```

classic 模式仍走本机 RPC `session.history` / `session.prompt`，保留原行为。

## 5. 限制与后续

- App 在后台时 WebView 的 `setInterval` 会被系统节流；已通过原生 `evaluateJavascript` 主动 pulse
  补偿（发送时 + 展开面板每 3s）。真机多次进程重启（其它并行工作触发）导致最后一次
  「后台发送落库」回归未完成：观察到队列已被创建（优化气泡出现）、但 pending 未被页面取走的
  一次（`floatwindow.pendingPrompt` 仍返回 pending），需要在稳定版本上复测 pulse 路径。
- Worker `session.history` 只看到自己的 bare-uuid 会话；UI 的 `session-<uuid>` 会话以 DOM 为准，
  流式增量因此是在 `assistant/message` 落库/渲染后由下一轮快照刷新，不是逐 token。
- 「切换最近会话列表」未实现（时间盒内优先级低于会话归属与样式统一）。
- 回归未完全跑完：设备在此期间反复重启（pid 多次变化、CDP 端口掉线），未能稳定采集
  `textboxes=1` / 405 / plugin 面板的最终快照；相关操作未触碰工作区、插件兼容层、
  Worker bundle、VFS 或 preset。

## 6. 主要文件

- `bridge/FloatWindowService.kt`：卡片/聊天渲染、companion 会话与样式快照、排队发送、空态回前台、wakePage。
- `bridge/FloatChatAdapter.kt`（新增）：气泡列表、主题/页面 token 应用、签名去重、自动滚动。
- `res/layout/float_window.xml`、`res/layout/float_chat_item.xml`（新增）：聊天面板与气泡。
- `host/MainActivity.kt`：仅 `floatwindow.session` tracker 区块 + 一行 `FloatWindowService.setPageWaker`。
