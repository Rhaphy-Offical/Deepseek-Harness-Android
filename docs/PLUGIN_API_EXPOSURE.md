# DSHA 新增能力暴露给插件调用：只读调研与方案

> 调研日期：2026-11-29。任务边界：**只读调研 + 方案**，未改源码、未构建、未安装 APK、未连真机。
> 所有“现状”结论来自静态读码；所有“方案”是设计建议，不代表已实现。
> 关键源码：`app/src/main/java/ai/deepseek/dsh/android/bridge/DesktopBridge.kt`、`host/LocalDshHost.kt`、`host/DshHostEngine.kt`、`host/DeviceTypertBridge.kt`、`host/JsBridgeHandlers.kt`、`host/JsBridgeScript.kt`、`MainActivity.kt`（`INJECT_BRIDGE_JS`）、`assets/dsh-rpc.json`、`assets/plugins/`；对照 DSH 源码 `packages/experimental/device-tools/src/index.ts`。

---

## 0. 结论摘要（TL;DR）

1. DSHA 已经有**三条**插件可达通道：`window.__DSH_POST__`（WebView 页面主世界桥）、`POST /api/<method>`（带 `X-Dsh-Local-Token` 的同源 RPC）、Cordis `ctx` 服务（如 `ctx.get('connection')`、`ctx.get('deviceBridge')`、`ctx.tools.register`）。**大部分“新增能力”其实已经有底层 RPC**，只是没有被整理成面向插件的稳定 API/目录。
2. `assets/dsh-rpc.json` **不是完整 schema**，而是 6 条抓包 golden（`host.describe`、`settings.describe`、`credentials.describe`、`agentPreset.list`、`dynamicCordisRunner/syncInspectManifest`、`dynamicCordisRunner/inventory`），仅用于 `DshHostEngine.handle()` 的兜底分支。**不能把它当 API 清单**；也不宜直接往里加新方法名，否则会命中 `else -> goldenValue(method)` 返回静态假数据。
3. 真正缺口不是“完全没有 RPC”，而是：
   - **APK 编译**：只有 AgentGuidance 文本提示 + 通用 `device.shell.exec`，没有结构化 RPC/审批/路径校验；
   - **latest_reminder**：只在页面桥，Worker 插件拿不到；
   - **设备/悬浮窗/工作区/插件安装/dev/python**：RPC 存在但分散、无目录、无类型、无每调用审批；
   - **能力发现**：没有 `describe`/`capabilities` 这样的自描述入口；
   - **调用者身份与审批**：所有特权 RPC 共用一个本地 token，`device-tools` 的模型工具层审批（`tools/pre-execute`）**对直连 RPC 的插件无效**。这是最大安全风险。
4. 推荐“统一暴露层”：**保持所有现有 wire 形状不变**，新增 (a) `dsha.describe` / `dsha.capabilities` 自描述 RPC，(b) 少量补齐缺口的新 RPC（`apkbuild.*`、`latestReminder.*`、`dsha.system.camera.capture` 等），(c) 一个薄 `ctx.get('dshApi')` 服务 + `window.__DSHA__` 页面全局作为唯一插件入口，(d) 独立目录文件 `dsha-api.json`（**不覆盖 `dsh-rpc.json`**），(e) 对新增敏感方法强制两步审批（原生弹窗，审批凭证与 RPC token 分离）。
5. 已适配的 6 个插件（cost-meter / billion-context / dsh-web-ui / ouroboros / dsh-pet / surfcore）只依赖既有 `ctx` 服务与 `/api/plugin-overlays` overlay 装载链路；上述新增全部是**附加式**，不改既有方法名/载荷/返回，兼容性风险低。

---

## 1. 现状 API 面盘点

### 1.1 通道 A：`window.__DSH_POST__(type, payload)` → `DesktopBridge.postMessage`

- 注入位置：`MainActivity.INJECT_BRIDGE_JS_A`（约 486–518 行）定义 `post()` 并挂到 `window.__DSH_POST__`，返回 Promise；`InjectedScripts.ALL` 在 `onPageStarted` 单次注入。
- 分发位置：`DesktopBridge.postMessage()`（77–354 行）。
- **可见范围：WebView 页面主世界**。Worker 侧插件看不到 `window.__DSH_POST__`；Worker 插件走同源 `/api/`（见 1.2）。

现有可直接调用的 type（按用途分组）：

| 组 | type |
|---|---|
| 启动/区域 | `boot.ready.get`、`boot.failed`、`boot.ok`、`locale.changed` |
| 设备只读 | `device.info`、`device.admin.status`、`device.permissions.status`、`device.wirelessAdb.status` |
| 设备写/申请 | `device.permissions.request`、`device.wirelessAdb.pair`、`device.wirelessAdb.enable`、`settings.openAccessibility`、`settings.openDeviceAdmin`、`settings.openAppDetails` |
| 文件/剪贴板 | `file.save`、`clipboard.readImage`、`directory.pick` |
| 审批预设 | `approval.preset.get`、`approval.preset.set`、`approval.preset.list` |
| latest_reminder | `latestReminder.get`、`latestReminder.set` |
| LLM 视图 | `llm.config.get`、`llm.config.set`（只回传视图，不明文密钥） |
| 账号/OAuth | `account.oauthStart`、`account.oauthStatus`、`account.oauthCancel`、`account.oauthSignOut`、`account.status`、`account.signIn`、`account.startDeviceCode`、`account.pollDeviceCode`、`account.signOut`、`account.setApiKey` |
| 插件管理 | `plugin.overlay.list`、`plugin.overlay.install`、`plugin.overlay.remove`、`plugin.panel.data`、`plugin.panel.toggle`、`plugin.disable`、`plugin.recover`、`plugin.recovery.status`、`plugin.add`、`plugin.adapter.check`、`plugin.install.local`、`plugin.reload` |
| 悬浮窗 | `floatwindow.session`（把页面会话快照推给原生窗；**不是** show/hide 控制） |
| 浏览器 | `browser.open`、`browser.dom`、`browser.screenshot`、`browser.click`、`browser.status`、`browser.close`，以及兼容别名 `js.browser.*` |
| 通知 | `notifier.publish`、`notifier.update`、`notifier.cancel`、`notifier.pending`、`notifier.drain`、`notifier.ack`、`notifier.status` |
| 音视频 | `media.recordAudio`、`media.recordVideo`、`media.stop`、`media.status` |
| 开发运行时/脚本 | `js.*`（见 1.4）、`dev.run`、`dev.test`、`dev.automate`、`dev.install`、`dev.list`、`dev.status` |
| 其它 | `host.usePreview`、`window.close`、`open.external`；`file.drag.*` / `updates.*` / `shortcuts.*` 返回 `{unsupported:true}` |

### 1.2 通道 B：`POST /api/<method>` RPC（Worker 与页面插件都能用）

**信封**（`LocalDshHost.respondRpc`，1572 行起）：

```json
{
  "type": "client-request",
  "rpcId": "<uuid>",
  "method": "device.shell.exec",
  "payload": { "args": { "command": "echo hi" } }
}
```

- 鉴权：`isPrivilegedRpc(method) = method !in PUBLIC_RPCS`，即**除 5 个只读握手方法外全部要求 `X-Dsh-Local-Token`**。`PUBLIC_RPCS`（1851 行）=`host.describe`、`device.info`、`device.permission.status`、`device.admin.status`、`device.wirelessAdb.status`。
- token 注入：`LocalDshHost.localTokenScript()` 给 `window.fetch` 打补丁，凡 `/api/` 请求自动加 header；Worker 侧由 webworker-runtime tunnel 的 `localToken` 初始化帧注入 `__DSH_DEVICE_TOKEN__`，`ctx.get('deviceBridge').token` 也可读。`window.__DSH_TRANSPORT__.fetch` 是页面侧走同一条 Worker tunnel 的入口。
- 分发顺序（`respondRpc`）：`client-response` → `browser.*` → `notifier.*` → `media.*` → `floatwindow.*` → `python.*` → `dev.*` → `RECOVERY_RPCS` → `plugin.install.local` / `plugin.reload` → `DeviceTypertBridge` → `TypertExtra` → `host.pickDirectory` / `device.shell.exec` / `device.fs.list` 特例 → `DshHostEngine.handle()`。
- 结果形状：成功 `{type:'server-response', rpcId, result:{ok:true, value:...}}`；失败 `{ok:false,error:{code,message}}`（部分方法在 `value` 内自带 `{ok:false,error}`）。

现有 RPC 方法名（按分发归属）：

| 归属 | 方法 |
|---|---|
| `DshHostEngine.handle()` | `host.describe`、`host.pickDirectory`、`host.workspace.list/add/select/remove`、`host.listDirectory`、`host.createDirectory`、`host.openPath`、`workspace.list/create/rename/delete/insertBefore/insertSessionBefore/archiveSession`、`session.list/create/history/search/models/selectModel/rename/fork/prompt/cancel/attachment/updateQueue`、`ui.progress.get`、`pluginInventory/list`、`skill.list`、`llm.providers/models/discoverModels`、`agentPreset.list/select/read/copy/openDocument/remove`、`settings.describe/openDocument/update/replace/mutate`、`credentials.describe/set/unset`、`goal.create/edit/pause/resume/complete/clear`、`subagent.list/history/prompt/interrupt` |
| `DeviceTypertBridge`（SUPPORTED 集合） | `device.shell.exec`、`device.fs.list/read/write/stat/remove/rename/mkdir/search`、`device.permission.status/request`、`device.admin.status/activate`、`computer_use.describe/click/input/tap/swipe/home/back`、`device.screen.capture`、`device.info`、`host.describe`、`vcs.init/status/commit/diff/log/restore`、`index.build/search/status` |
| `TypertExtra` | `dynamicCordisRunner/*`（12 个）、`pluginInventory/list` |
| `LocalDshHost` 前缀路由 | `browser.*`、`notifier.*`、`media.*`、`floatwindow.*`（`show/start`、`hide/close/stop`、`status`、`progress`、`send/prompt`、`permission`、`pendingprompt`、`promptack`）、`python.*`（`python.run`）、`dev.*`（`dev.run/test/automate/install/list/status`） |
| 恢复/插件 | `boot.failed`、`boot.ok`、`plugin.disable`、`plugin.recover`、`plugin.recovery.status`、`plugin.overlay.list/remove/removeAll`、`plugin.install.local`、`plugin.reload` |
| HTTP 端点（非 RPC 信封） | `/api/plugin-overlays`、`/api/plugin-overlay`、`/api/vfs/manifest|file|save`、`/api/webfetch`、`/api/pypi/raw`、`/api/present.host`、`/api/session.export`、`/api/events.mux`、`/api/events.host`、`/api/respond`、`/api/platform/*`、`/api/harness/*`、`/api/workbuddy*/*` |

### 1.3 通道 C：Cordis `ctx` 服务与模型工具

- 页面插件惯例：`ctx.get('connection')` → `.api.*`（`sessions`、`plugins`、`settings` 等 RPC 客户端）、`.hostDescription`、`.requestRejection`；`ctx.get('sessions')`、`ctx.get('workspaces')`、`ctx.get('slots')`、`ctx.get('theme')`、`ctx.get('modules')`、`ctx.get('remote')`、`ctx.get('locale')`、`ctx.get('inputTriggers')`、`ctx.get('conversation')` 等（见 `assets/plugins/@deepseek-ai/dsh-client-*/client.js`）。
- Worker 插件惯例：`inject = ['tools']`，`ctx.tools.register(defineTool({...}))`；`ctx.get('deviceBridge')` 取 token（`packages/experimental/device-tools/src/index.ts:205-213`）；`ctx.on('tools/pre-execute', ...)` 挂审批（358–366 行）。
- **`device-tools` 插件已把 30+ 项新增能力包装成模型工具**，覆盖了：设备 shell/fs/权限/相机/截图/无障碍/无线配对、`device_info`、`browser_*`、`dev_run/test/install/list/automate`、`python_run`、`plugin_install_local`、`overlay_show/hide`、`notify_bubble/pending`、`media_record/stop`、`vcs_*`、`index_search`。也就是说 **AI 能用的东西多数已经通过 RPC 可达**，插件要复用的是同一批 RPC，而不是另起一套。
- 审批语义：`device-tools` 的 `SENSITIVE_CALLS` 表 + `tools/pre-execute` 的 `{kind:'ask'}` 只在**模型工具调用**路径生效；插件直接 `fetch('/api/device.shell.exec')` 不经过它。

### 1.4 `dsh-rpc.json` 的真实角色

- 顶层只有 6 个 key（实测静态解析）：`host.describe`、`dynamicCordisRunner/syncInspectManifest`、`settings.describe`、`dynamicCordisRunner/inventory`、`credentials.describe`、`agentPreset.list`。
- 消费方：`DshHostEngine.goldenValue(method)` / `goldenNamespace(ns)`，用于 `host.describe`、`settings.describe` 的默认值与 revision，以及 `handle()` 的兜底 `else -> goldenValue(method)`。
- 结论：它是**抓包 golden fixture**，不是 API schema。新增方法名若只写进这个文件，会被 `handle()` 兜底成静态值，**看起来通了其实是假的**。

### 1.5 `__dsh.*` 脚本桥（旁路，非插件服务）

`JsBridgeScript.SCRIPT` 注入 `window.__dsh`，页面脚本/`run_code` 可用：`web.fetch/fetchMany/search`、`shell.run/background/jobs/output/kill/runMany`、`fs.read/write/list/readMany/writeMany`、`image.info/transform`、`document.text`、`capability.status/request`、`dshctl`、`libs.*`、`npm.install/list/require/remove/eval`。对应 `JsBridgeHandlers.handle()` 的 `js.*` 与 `dev.*`，敏感子调用经 `authorize`（`DshHostEngine` 注入，使用 `ApprovalPolicy` + `requestApproval`，fail-closed）。这是**页面脚本**能力，不是 Worker 插件服务；但页面插件理论上也能拿到 `window.__dsh`。

### 1.6 能力 → 现状可达性总表

| 新增能力 | 底层实现 | 页面桥 | `/api/` RPC | ctx 服务/模型工具 | 插件可直接拿到？ |
|---|---|---|---|---|---|
| 设备 shell/adb | `DeviceShell`（app-uid / adb-wireless） | `js.shell.*` | `device.shell.exec` | `device_shell` 工具（有 pre-execute 审批） | ✅ 但**RPC 无每调用审批** |
| 设备 fs / SAF 边界 | `DeviceTypertBridge` | `js.fs.*` | `device.fs.*` | `device_fs_*` 工具 | ✅ |
| 相机 | `MediaCapture` / `dshctl camera capture` | `js.capability.request('camera')` | ❌ 无结构化 `camera.*`；仅 shell `dshctl` | `device_camera_capture`（工具层审批） | ⚠️ 只能借 shell |
| 通知 | `DshNotifier` | `notifier.*` | `notifier.*` | `notify_bubble/pending` | ✅ |
| 无障碍 | `DshAccessibilityService` | `settings.openAccessibility` | `computer_use.*` | `device_screen_*` | ✅ |
| 悬浮窗 | `FloatWindowService` | `floatwindow.session` | `floatwindow.*` 全套 | `overlay_show/hide` | ✅ 但无目录/无类型 |
| 工作区 | `DirectoryPicker` / engine | ❌（页面 UI 用 RPC） | `host.workspace.*`、`workspace.*` | `openWorkspacePath` 等宿主服务 | ✅ 但无目录 |
| latest_reminder | `LatestReminderPrefs` | `latestReminder.get/set` | ❌ | ❌ | ❌ **Worker 插件拿不到** |
| 插件安装 | `PluginAutoAdapter` | `plugin.add/install.local` | `plugin.install.local`、`plugin.reload` | `plugin_install_local`（工具层审批） | ✅ 但 RPC 无审批 |
| APK 编译 | `ApkBuildToolchain` + `assets/apkbuild/build.sh` | ❌ | ❌（只能借 `device.shell.exec`） | ❌（AgentGuidance 文本提示） | ⚠️ **无结构化 API** |
| dev.* 运行时 | `DevRuntime` | `dev.*`、`js.*` | `dev.*` | `dev_run/test/install/list/automate` | ✅ 但 `LocalDshHost.devRuntime` 未注入 authorize |
| python_run | `PythonCompat`（Pyodide/WASM） | ❌ | `python.run` | `python_run`（工具层审批） | ✅ 但 RPC 无审批 |
| 审批预设 | `ApprovalPolicy` | `approval.preset.*` | ❌（仅 engine 内部） | `permission_preset` 工具（Kotlin 引擎） | ⚠️ 插件无法感知 Worker 会话策略 |

---

## 2. 缺口清单（按重要性）

| # | 缺口 | 证据 | 影响 |
|---|---|---|---|
| G1 | **审批门禁不覆盖 RPC** | `LocalDshHost.respondRpc` 只查 token；`device.shell.exec`（1690）、`plugin.install.local`（1657）、`dev.*`（1630）均无审批。`device-tools` 的审批在 `tools/pre-execute`（358-366），插件直连 RPC 绕过。`LocalDshHost.devRuntime`（161-167）未传 `authorize`，走 `DevRuntime` 默认放行；`python.run` 也无审批。 | 任何已装插件（拿到 token）可静默执行 uid 2000 shell、写工作区、装插件、跑任意 JS/Python。**最高优先级**。 |
| G2 | **APK 编译无 API** | 仅 `AgentGuidance.kt:36-37` 的提示文本；`ApkBuildToolchain` 只有 `isInstalled/ensureInstalled` 且只被宿主启动线程调用；`build.sh` 用法见 assets。 | 插件无法查询工具链状态、无法结构化编译、无法走审批；只能拼 shell 命令，路径未校验。 |
| G3 | **latest_reminder 只在页面桥** | `DesktopBridge.kt:161-169`、`LatestReminderUiScript.kt`；`respondRpc` 无对应分支。 | Worker 插件无法读/设置这个会影响模型上下文的用户标记。 |
| G4 | **无能力发现/目录** | `dsh-rpc.json` 只有 6 条 golden；无 `describe`/`capabilities` RPC；方法名分散在 4 个分发类。 | 插件作者只能读 Kotlin 源码或抓包；无法运行时探测宿主支持哪些能力。 |
| G5 | **悬浮窗控制面不完整/无类型** | `FloatWindowService.call` 支持 8 组 op；RPC 有前缀路由，但 `dsh-rpc.json` 无条目、无 ctx 服务。 | 插件只能硬编码字符串；`pendingprompt/promptack` 若被滥用会截走用户输入。 |
| G6 | **工作区 API 无契约** | `host.workspace.*` 在 `engine.handle`（503-506），`workspace.*` 在 511-517；无 schema。 | 多工作区 SAF 切换难以被插件可靠调用；`host.pickDirectory` 在 socket 线程同步拉起选择器，插件调用会卡住/依赖用户手势。 |
| G7 | **调用者不可区分** | 一个 `localToken` 全应用共用；`window.fetch` 补丁 + Worker 全局都携带；无 caller id、无审计日志、无限流。 | 无法按插件授权/追责；token 一旦泄漏等于全部设备能力泄漏。 |
| G8 | **审批可自签的风险** | `/api/respond` 处理 `client-response`，只要求同一个 local token（`respondRpc:1580-1599`），`pendingRespondents` 是全局表。 | 若用现有 `requestApproval` 流程做“插件调用审批”，持有 token 的插件可以自己 POST `/api/respond` 批准自己的请求。审批凭证必须与 RPC token 分离。 |
| G9 | **命名/载荷不一致** | `js.*`（postMessage）、`dev.*`（两处都有）、`payload.args` 与 `payload` 直取混用；`browser.*` 用 `callSync`，`floatwindow.*` 用 `call`。 | 统一封装层需要 normalize，否则插件要记两套形状。 |

---

## 3. 设计方案：统一暴露层

### 3.1 设计原则

1. **附加式，不改既有 wire**：现有方法名、`payload`、`result.value` 一个字节都不改；6 个已适配插件与 `device-tools` 继续工作。
2. **一个入口 + 一个目录**：插件只认 `ctx.get('dshApi')`（Worker/页面统一）与 `window.__DSHA__`（页面兼容）；入口先 `describe()`，再按目录调用。
3. **复用现有通道**：新 RPC 仍走 `/api/<method>` + `client-request` 信封 + `X-Dsh-Local-Token`；`respondRpc` 新增 `dsha.` / `apkbuild.` / `latestReminder.` 前缀分支，**不加入 `PUBLIC_RPCS`**。
4. **schema 分家**：新建 `assets/dsha-api.json` 作为**文档/发现目录**；**不动 `dsh-rpc.json`**，避免 `engine.handle()` 的 golden 兜底返回静态假值。
5. **敏感方法两步审批**：审批凭证由原生 UI 生成，不与 RPC token 同源；沿用 `ApprovalPolicy` 的 `strict/standard/permissive` 语义，fail-closed。

### 3.2 第 0 层：自描述与能力发现（P0）

| method | payload | result.value |
|---|---|---|
| `dsha.describe` | `{}` | `{version:"1", host:"dsha-android", methods:[{name, risk:"read|write|sensitive", approval:"never|ask", requires:"token|token+approval", payload:{...}, result:{...}}]}` |
| `dsha.capabilities` | `{}` | `{shellBackend, privileged, spake2, workspace:{id,path,fileBacked}, permissions:{camera,notifications,overlay,accessibility,...}, apkbuild:{installed,version,buildScript}, runtimes:{js:true,python:true}, latestReminder:{enabled}}` |

示例：

```json
{"type":"client-request","rpcId":"dsha-1","method":"dsha.describe","payload":{}}
→ {"type":"server-response","rpcId":"dsha-1","result":{"ok":true,"value":{...}}}
```

`dsha.capabilities` 是 `device.info` + `device.permission.status` + `device.wirelessAdb.status` + `ApkBuildToolchain.isInstalled()` + `LatestReminderPrefs.isEnabled()` 的**只读聚合**，不新增权限面。

### 3.3 审批设计（P0，含 G1/G8 收敛）

新增两步协议，**不复用 `/api/respond`**：

1. `dsha.approval.request`
   - payload：`{op, reason, pluginId?, sessionId?, argsDigest}`
   - result：`{approvalId, challenge, expiresAt, pending:true}` 或 `{ok:false,error:{code:"AUTO_ALLOWED"|"APPROVAL_REJECTED"}}`
   - 服务端先过 `ApprovalPolicy.decision(mapRisk(op), args)`：`permissive` → 仅低风险自动放行（高风险 install/apk.install/config-write 仍 ask）；`standard` → shell/install/apk/camera/overlay/latestReminder.set ask；`strict` → 全部敏感 ask。
   - `ask=true` 时由 `MainActivity` 弹原生对话框，`challenge` 是一次性随机串，**只经 `DshAndroidBridge` 的单独 `@JavascriptInterface` 方法回传**，不走 `/api/respond`，因此持有 RPC token 的插件无法自签。
2. `dsha.approval.confirm`
   - payload：`{approvalId, challenge, allow:boolean}`
   - result：`{approved:boolean}`；成功后服务端发 `dsha.approval.<approvalId>` 页面事件（通过 `DesktopBridge.emit`），插件再调用目标 RPC 时带 `{_approval: approvalId, _challenge: challenge}`。
   - 目标 RPC 在执行前复核 token ↔ approvalId ↔ op ↔ argsDigest 绑定，超时（建议 5 分钟，与 `requestApproval` 一致）或 digest 不符即 fail-closed。

> 不确定项：原生对话框与 `DshHostEngine.requestApproval(s, tc, reason)` 的会话绑定如何取舍，需要一次原型验证。方案 A（推荐）使用独立原生对话框，适合“无会话上下文的插件调用”；方案 B 若插件能给出可信 `sessionId`，可复用 `approval/requested` + `/api/respond`，但必须先解决 G8 的自签问题。

### 3.4 第 1 层：补齐缺口的新 RPC（P0/P1）

所有新方法统一：接受 `payload.optJSONObject("args") ?: payload`（兼容两种现有形状）；失败统一 `{ok:false,error:{code,message}}`；在 `dsha-api.json` 登记。

#### A. APK 编译（P0）

| method | 风险/审批 | payload | result.value |
|---|---|---|---|
| `apkbuild.status` | read / never | `{}` | `{installed,version,backend,buildScript:"/data/local/tmp/apkbuild/build.sh",reason}` |
| `apkbuild.ensure` | sensitive / ask | `{}` | `{ok,installed,reason}`（仅 `adb-wireless` 后端可装；见 `ApkBuildToolchain.ensureInstalled`） |
| `apkbuild.build` | sensitive / ask | `{sourceDir,outApk,package?,activity?,label?,timeoutMs?,_approval?}` | `{ok,exitCode,outPath,stdoutTail,stderrTail,backend,error?}` |
| `apkbuild.install` | high / ask（permissive 也问） | `{apkPath,_approval?}` | `{ok,exitCode,message}` |

`apkbuild.build` 实现要点：

- `sourceDir` / `outApk` 必须是**当前 SAF 工作区内**的绝对路径或工作区相对路径；canonical + `isInside()` 校验，拒绝 `content://`、符号链接越界。
- 参数用 `shQuote()` 逐项转义后拼命令：`sh /data/local/tmp/apkbuild/build.sh <src> <out> [package] [activity] [label]`（顺序已由 `assets/apkbuild/build.sh:3-5,12-16` 核实）。
- `package/activity/label` 限制为 `[A-Za-z0-9._]`，`timeoutMs` 钳制 `[1000,120000]`；输出尾部截断（如 64 KiB），不回传完整 stdout。
- 走 `DeviceShell.exec`，`backend` 如实回传；`build.sh` 用开发签名 key，结果文案不得声称可上架。
- **不自动 `pm install`**；`apkbuild.install` 单独审批。

#### B. latest_reminder（P0）

| method | 风险/审批 | payload | result.value |
|---|---|---|---|
| `latestReminder.get` | read / never | `{}` | `{enabled}` |
| `latestReminder.set` | sensitive / ask | `{enabled:boolean,_approval?}` | `{ok,enabled}` |

实现：在 `respondRpc` 增加显式分支，委托 `LatestReminderPrefs.setEnabled(context, enabled)` + `engine.syncLatestReminderSetting(enabled)`；页面桥 `DesktopBridge` 的现有同名 type 保持原样。设置会改变注入模型的用户元信息，故 `set` 必须审批（否则插件可静默改系统上下文）。

#### C. 相机（P1）

| method | 风险/审批 | payload | result.value |
|---|---|---|---|
| `dsha.camera.status` | read / never | `{}` | `{camera:boolean}` |
| `dsha.system.camera.capture` | sensitive / ask | `{name?,_approval?}` | `{ok,path,absolutePath,bytes,error?}` |

实现：复用 `MediaCapture` / `dshctl camera capture` 的宿主通道；用户必须真实拍照，路径未出现前不得报成功。避免让插件借 `device.shell.exec` 拼 `dshctl` 文本。

#### D. 悬浮窗 / 工作区 / 插件安装 / dev-python 的“目录化”（P1）

这些**不新增底层能力**，只在 `dsha.describe` 中登记既有方法，并标注风险与审批要求：

- `floatwindow.status`、`floatwindow.progress`（read）；`floatwindow.show/hide/send/permission`（sensitive/ask）；`floatwindow.pendingprompt`、`floatwindow.promptack`（**host-only，不进插件目录**）。
- `host.workspace.list`、`workspace.list`（read）；`host.workspace.add/select/remove`、`workspace.create/rename/delete`（write/ask）。`host.pickDirectory` 标记为 `user-gesture-required`，不建议插件调用（同步等 SAF，阻塞 socket 线程）。
- `plugin.overlay.list`、`plugin.recovery.status`（read）；`plugin.install.local`、`plugin.reload`、`plugin.disable/recover`（sensitive/ask）。建议在 `respondRpc` 里加薄包装 `dsha.plugin.install` / `dsha.plugin.reload`，强制审批 + 返回原有 `{ok,id,name,activated:false,adaptation,...}` 形状。
- `dev.list/status`、`python.run` 之外的 `dev.run/test/automate/install`：登记 sensitive/ask；同时**修复** `LocalDshHost.devRuntime` —— 让它注入与 `DshHostEngine.jsBridge` 相同的 `authorize`（基于 `ApprovalPolicy` + `requestApproval`），消除默认放行。
- `python.run` 增加审批包装 `dsha.python.run`（内部仍调 `pythonRuntime.handle`）。

#### E. Shell 收敛（P0 决策项）

不新增 `dsha.shell.exec` 的“更安全版本”来掩盖问题；应在以下二选一明确决策（本调研不替用户决定）：

- **方案 1（兼容优先）**：保留 `device.shell.exec` 现状（token only），在 `dsha.describe` 中把它标为 `sensitive` 并记录审计日志；文档声明“所有已安装插件视为受信代码”。好处是 6 插件与 `device-tools` 零改动。
- **方案 2（安全优先）**：给 `device.shell.exec` 增加 `_approval` 参数；缺失时按 `ApprovalPolicy.decision("bash", args)` 判定，ask=true 则返回 `APPROVAL_REJECTED` 并触发原生审批。代价是必须同步修改 `device-tools` 的 `device_shell` 工具以携带 `_approval`（跨 DSH 源码仓），属于跨 owner 改动。

### 3.5 ctx 服务与页面全局（P1）

- **页面**：新增独立脚本 `DshaApiScript.SCRIPT`，追加到 `InjectedScripts.ALL`（仿 `LatestReminderUiScript` 的独立注入方式，**不改 `INJECT_BRIDGE_JS` 主体**），只暴露：

```js
window.__DSHA__ = {
  describe: () => call('dsha.describe', {}),
  capabilities: () => call('dsha.capabilities', {}),
  call: (method, payload) => {
    const t = window.__DSH_TRANSPORT__
    if (!t || typeof t.fetch !== 'function') return Promise.reject(new Error('transport unavailable'))
    return t.fetch('/api/' + method, {
      method: 'POST', headers: { 'content-type': 'application/json' },
      body: JSON.stringify({ type: 'client-request', rpcId: 'dsha-' + (++seq), method, payload: payload || {} })
    }).then(r => r.json()).then(r => {
      if (!r.result || r.result.ok === false) throw Object.assign(new Error('RPC failed'), { rpcError: r.result && r.result.error })
      return r.result.value
    })
  },
}
```

- **Worker/插件**：提供 `ctx.get('dshApi')` 薄服务（与 `deviceBridge` 同一注入风格），方法签名与 `__DSHA__` 一致，内部 `fetch('/api/...')` 自动带 `X-Dsh-Local-Token`（worker tunnel 已自动加）。服务用 `ctx.provide('dshApi', service)` 注册，消费插件在自己的 `inject` 里声明 `'dshApi'`；**不强制现有插件声明**，因此 6 插件不受影响。
- **不确定项**：Worker 侧服务可以由 (a) 修改 `device-tools` 插件 `apply()` 顺带 `ctx.provide('dshApi', ...)`，或 (b) 在 VFS baseline 里加一个极小的 `dsh-api` bundle。两者都涉及 DSH 源码仓/镜像构建，超出本仓库改动范围，需主 agent 决策。页面全局方案在本仓库内可独立完成。

### 3.6 Schema 与文档（P1）

- 新增 `app/src/main/assets/dsha-api.json`（**与 `dsh-rpc.json` 并列、互不覆盖**），格式示例：

```json
{
  "version": "1",
  "host": "dsha-android",
  "methods": [
    {
      "name": "apkbuild.build",
      "risk": "sensitive",
      "approval": "ask",
      "payload": {
        "type": "object",
        "required": ["sourceDir", "outApk"],
        "properties": {
          "sourceDir": {"type":"string","description":"工作区内源码目录"},
          "outApk": {"type":"string","description":"工作区内输出 APK 路径"},
          "package": {"type":"string","pattern":"^[A-Za-z0-9._]+$"},
          "activity": {"type":"string"},
          "label": {"type":"string"},
          "timeoutMs": {"type":"integer","minimum":1000,"maximum":120000}
        },
        "additionalProperties": false
      },
      "result": {
        "type": "object",
        "properties": {"ok":{"type":"boolean"},"exitCode":{"type":"integer"},"outPath":{"type":"string"},"error":{"type":"object"}}
      }
    }
  ]
}
```

- `dsha.describe` 直接读这个 asset（或 Kotlin 常量表）返回；Java/Kotlin 侧用同一份表做审批分级，避免“文档说 ask、代码却放行”。
- 更新 `_tools/tool-adaptation/KOTLIN_RPC_SPEC.md` 风格的新文档 `PLUGIN_API.md`，列出方法、错误码、审批级别、插件示例。

### 3.7 对 6 个已适配插件的兼容性

- 6 插件（见 `MULTI_PLUGIN_PLAN.md`）：cost-meter、billion-context、dsh-web-ui、ouroboros、dsh-pet、surfcore。它们的 mount 依赖 `/api/plugin-overlays` + `PluginAutoAdapter`，运行依赖 `ctx.get('connection')` / `ctx.get('sessions')` 等既有服务。
- 本方案**不改动**：`dsh-rpc.json` 内容、`connection.api` 形状、`ctx` 既有服务名、`__DSH_POST__` 既有 type、`device-tools` 的工具名与 RPC 名、`/api/plugin-overlays` 协议。
- 新增内容全部可通过 `if (ctx.get('dshApi'))` / `if (window.__DSHA__)` 探测，旧宿主和未适配插件零感知。
- 唯一需要注意：新增页面注入脚本必须保持独立 IIFE（参考 `InjectedScripts.kt` 的注释），不能声明与现有脚本冲突的顶层 `const/let`，否则会破坏 29 个内置 client bundle 的启动。

---

## 4. 权限与安全建议

### 4.1 风险矩阵

| 能力 | 主要风险 | 建议收敛 |
|---|---|---|
| `device.shell.exec`（uid 2000） | 任意命令、读其它 app 私有数据受限但 DAC/SELinux 内可执行大量操作；`dshctl perm/preset/wireless/admin` 可改全局审批口径 | RPC 层审计日志；新增 `_approval` 门禁（方案 2）；禁止插件经 shell 调用 `dshctl perm preset set` / `dshctl admin activate` / 高危 `dshctl`（对齐 `DshHostEngine.isDshctlPresetChange` / `isHighRiskDshctl`）；命令长度/超时/输出上限 |
| `credentials.*`、`settings.update`（尤其 `llm-deepseek.baseURL`、`llm.discoverModels(payload.apiKey/baseURL)`）、`account.setApiKey`、页面 `llm.config.set` | 插件可改 API Key / 把模型流量指向攻击者服务器 → 凭据外泄 | **不进 `dsha.describe` 插件目录**；新服务显式不包装这些写方法；如确需开放，强制原生审批 + 禁止插件改 baseURL；`llm.discoverModels` 的 URL 走白名单 |
| `plugin.install.local` / `plugin.reload` | 任意 JS 在 Worker 内以 token 运行 = 完全的插件侧代码执行；reload 打断用户会话 | 审批 + 路径必须在工作区内 + 包元数据检查 + `activated:false` 语义保留 + 冷却时间 |
| `apkbuild.build` / `.install` | 写 `/data/local/tmp`、安装未知 APK、开发签名、可能覆盖工作区文件 | 路径白名单（工作区内）、参数转义、长度/超时限制、构建与安装分离、安装必须审批且不得自动；不把 debug key 说成生产签名 |
| `floatwindow.show/send` | 覆盖其它 App 钓鱼；`send` 以用户身份向主 agent 发消息 | 审批 + 频率限制 + 状态查询只读；`pendingprompt`/`promptack` **不开放给第三方插件**（防止截走用户输入） |
| `latestReminder.set` | 静默改变注入模型的用户元信息/系统上下文 | ask 审批；`get` 只读开放 |
| `notifier.publish` / `drain` | 伪造通知；`drain` 是一次性消费用户回复 | publish ask；drain 标为 `stateful`，文档中明确“谁读谁消费”，限制调用频率 |
| `dev.*` / `python.run` | 任意 JS/Python 执行、npm 安装 | 修复 `devRuntime` 默认放行；统一审批；`python.run` 增加审批包装；限制 `install` 包名与磁盘占用 |
| `device.permission.request` / `wireless pair` / `admin activate` | 反复弹系统页、诱导用户授权 | 审批 + 冷却时间；结果如实回传，禁止声称“已授权” |
| `X-Dsh-Local-Token` 自身 | 页面 `window.fetch` 补丁与 Worker 全局都暴露 token；任意脚本/XSS 可读 | 不日志、不回显到 `dsha.describe`；插件 id 只做审计不做鉴权；考虑给 Worker 单个插件分发 scoped token（跨仓改造，长周期） |
| `/api/respond` 自签 | 见 G8 | 审批凭证与 RPC token 分离；审批 challenge 只经原生 `@JavascriptInterface` 回传 |

### 4.2 审批分级建议（沿用现有语义）

- `never`：所有 `*.status` / `*.list` / `*.get` / `describe` / `capabilities` / fs read / browser.dom / notifier.status。
- `ask`（standard/strict）：shell、fs write、install/build/capture、float show/send、latestReminder.set、dev/python 执行、`host.workspace.*` 写、`vcs.commit`、`plugin.reload`。
- `always-ask`（permissive 也问）：`apkbuild.install`、`pm install`、审批预设改写、凭据/LLM baseURL 改写、超出工作区的写入。
- `permissive` 下低风险自动放行时仍必须写审计日志；`authorize` 抛异常一律 fail-closed（与 `JsBridgeHandlers.requireAuth` 一致）。

---

## 4A. 系统权限类 API 暴露给插件（补充）

> 依据：`_tools/ANDROID_ADAPT_AUDIT_CAPABILITIES.md`（2026-11-29 只读审查，设备 `20042969`）与本文 §3 的 `dsha.*` 目录 + §3.3 的两步审批。本节仍为**只读调研**，未改源码、未申请权限、未改系统设置、未发通知、未拍照。
> 核心立场：**系统权限不是“能调用就暴露”**，而是“状态全暴露、写操作按风险审批、没有实现的能力明确报不可用”。插件必须能先判断“这个能力当前到底能不能用”。

### 4A.1 候选清单：哪些适合给插件，哪些必须收窄

| 系统能力 | 底层实现 | 建议暴露级别 | 理由与收窄 |
|---|---|---|---|
| 权限状态快照（camera/microphone/media/notifications/overlay/installUnknown/storage/wirelessAdb/accessibility） | `DeviceCapabilities.status()` 已含约 20 个字段，含诊断字段 `accessibilityEnabled/accessibilityConnected/shellBackend/wirelessAdbReason` | ✅ 只读直放（`dsha.system.capabilities.status`） | 全部来自实时查询，无副作用；是插件判断“能不能用”的唯一入口 |
| 相机状态 | `DeviceCapabilities.status().camera`、`CapabilityManager` | ✅ 只读直放 | 权限位 + appops 均为真；状态不含图像 |
| 相机抓拍 | `DeviceCamera.capture()`（**Camera2 静默抓帧，不拉系统相机、无用户快门**）、`dshctl camera capture` | ⚠️ 暴露 `dsha.system.camera.capture`，**always ask** | 隐私敏感；落盘路径必须限制在工作区内；结果字段必须写明 `mode:"silent-camera2"`、`userShutter:false`，禁止沿用 `device_camera` schema 那句错误文案 |
| 无障碍状态 | `AccessibilityState.isUsable/isEnabledInSettings/isConnected` | ✅ 只读直放（`dsha.system.accessibility.status`） | 必须返回**三元组**，不能只回一个 `accessibility:false` |
| 屏幕描述 `device_screen_describe` | `DshAccessibilityService.performScreenAction("describe")` / `computer_use.describe` | ⚠️ 敏感读，standard/strict **ask** | 可读**其它 App 的窗口层级与文本**，是隐私能力；不是普通只读状态。当前 `accessibility=false` → 必须报不可用 |
| 屏幕操作（click/input/tap_xy/swipe_xy/home/back） | 同上 + `#index` 快照签名防误触 | ⚠️ 写操作，**always ask** | 自动点击/输入可操作任意可见窗口；保留 stale-target 校验，禁止插件绕过无障碍门禁改走 shell `input` |
| 通知发布 / 动作 / 回复 | `DshNotifier.publish/update/cancel/pending/drain/ack/status` + `NotifyReplyReceiver`（RemoteInput） | ⚠️ `status/pending` 只读直放；`publish/cancel/drain` ask | 可伪造用户可见通知；`drain` 一次性消费用户回复，标 `stateful`；**只发本 App 通知，不读他人通知内容** |
| 麦克风 / 录像 | `MediaCapture.recordAudio/recordVideo/stop/status` | ⚠️ `status` 直放；`record/stop` ask | 录音是隐私采集；历史已有 4,849 B m4a 实证；需明确“正在录音”语义，不静默声称完成 |
| 设备管理员 | `CapabilityManager.status/activate`；`device_admin.xml` 声明 8 类策略，但**全代码树无 `DevicePolicyManager` 调用** | ❌ **不暴露策略执行**；只暴露 `dsha.system.deviceAdmin.status` 且标明 `enforceable:false` | 权限位真但策略形同虚设；`lock/wipe/disable-camera` 一旦开放就是高风险权限提升，且当前根本没有实现 |
| 悬浮窗 | `FloatWindowService.call`：show/hide/status/progress/send/permission/pendingprompt/promptack | ⚠️ `status/progress` 直放；`show/send/permission` ask；`pendingprompt/promptack` **host-only** | 覆盖其它 App 可钓鱼；`send` 以用户身份给主 agent 发消息；`pendingprompt` 会截走用户输入 |
| SAF 文件 | `DirectoryPicker` + `device.fs.list/read/write/stat/...` | ⚠️ 复用现有 `device.fs.*`，不另造；`content://` 工作区返回 `WORKSPACE_NOT_FILE_BACKED` | 工作区 canonical 边界已有；**不向插件开放 SAF 选择器**（无 Activity 上下文且必须用户手势） |
| 剪贴板 | `DeviceCapabilities.clipboardText()`、页面 `clipboard.readImage` | ⚠️ `dsha.system.clipboard.readText` 敏感读 ask；不开放写 | 可读密码/验证码；本轮未实测读取（隐私） |
| 权限申请 | `DeviceCapabilities.request(key)` / `device.permission.request` | ⚠️ ask + 冷却；只回 `pending:true`，绝不回“已授权” | `camera/microphone/media` 走运行时弹窗，其余只拉系统设置页；`accessibility` 需要用户再进“已下载的服务” |
| 位置 / 蓝牙 / 传感器 | Manifest 无权限、代码无 `LocationManager`/`BluetoothAdapter`/`SensorManager` | ❌ 不暴露；在 `capabilities.status.unsupported` 中明示 | 不是退化，是从未声明；任何 API 都会是假的 |
| 凭据 / LLM baseURL / `/api/respond` | `credentials.*`、`settings.update`、`account.setApiKey`、respond 通道 | ❌ 不进插件目录 | 凭据外泄与审批自签（G8），与系统权限无关也不应混进来 |

### 4A.2 方法设计（`dsha.system.*`，沿用 §3.3 两步审批）

所有方法统一：`payload = payload.optJSONObject("args") ?: payload`；失败统一 `{ok:false,error:{code,message}}`；敏感方法必须带 `_approval:{approvalId,challenge}`（由原生审批 UI 生成，与 `X-Dsh-Local-Token` 无关）。

| method | 风险 | payload | result.value | 底层 |
|---|---|---|---|---|
| `dsha.system.capabilities.status` | read / never | `{}` | 见下方示例 | `DeviceCapabilities.status()` + 设备管理员/剪贴板/不支持项聚合 |
| `dsha.system.permission.request` | sensitive / ask | `{key, _approval?}` | `{ok,pending,key,message}` | `DeviceCapabilities.request()` |
| `dsha.system.camera.status` | read / never | `{}` | `{camera:true}` | `DeviceCapabilities.status()` |
| `dsha.system.camera.capture` | sensitive / ask | `{name?,timeoutMs?,_approval?}` | `{ok,mode:"silent-camera2",userShutter:false,path,absolutePath,bytes}` | `DeviceCamera.capture()` |
| `dsha.system.accessibility.status` | read / never | `{}` | `{usable,enabledInSettings,masterEnabled,connected,guidance}` | `AccessibilityState.*` |
| `dsha.system.accessibility.describe` | sensitive-read / ask | `{maxNodes?,windows?,_approval?}` | `{ok,nodes:[{index,label,bounds,windowId,packageName}],snapshotId,windowCount}` | `computer_use.describe` |
| `dsha.system.screen.act` | sensitive / ask | `{action,text?,index?,x?,y?,x1?,y1?,x2?,y2?,duration?,_approval?}` | `{ok,action,...}`（与 `computer_use.*` 同信封） | `DshAccessibilityService.performScreenAction` |
| `dsha.system.notify.publish` | sensitive / ask | `{title,text?,actions?:[{key,title,replyLabel?}],replyLabel?,_approval?}` | `{ok,id,channel:"dsh_agent_bubble"}` | `DshNotifier.call("publish")` |
| `dsha.system.notify.status` / `pending` | read / never（stateful 标记） | `{}` | `{ok,...}` | `DshNotifier.call()` |
| `dsha.system.notify.drain` / `cancel` | sensitive / ask | `{id?,_approval?}` | `{ok,events?:[...]}` | `DshNotifier.call()` |
| `dsha.system.media.status` / `record` / `stop` | read / ask / ask | `{kind?,name?,camera?,width?,height?,_approval?}` | `{ok,path?,state}` | `MediaCapture.call()` |
| `dsha.system.float.status` / `progress` | read / never | `{}` | `{ok,...}` | `FloatWindowService.call()` |
| `dsha.system.float.show` / `hide` / `send` / `permission` | sensitive / ask | `{text?,_approval?}` | `{ok,...}` | `FloatWindowService.call()` |
| `dsha.system.deviceAdmin.status` | read / never | `{}` | `{active:true,enforceable:false,policiesDeclared:[...],reason}` | `CapabilityManager` + `device_admin.xml` 静态清单 |
| `dsha.system.clipboard.readText` | sensitive-read / ask | `{}` | `{ok,text:string|null}` | `DeviceCapabilities.clipboardText()` |
| `dsha.system.fs.*` | 复用 `device.fs.*` | 同 `device.fs.*` | 同 `device.fs.*` | `DeviceTypertBridge`，工作区 canonical 边界 |

**示例 1：能力状态必须把“不可用”说清楚**

```json
{"type":"client-request","rpcId":"dsha-sys-1","method":"dsha.system.capabilities.status","payload":{}}
→ {"result":{"ok":true,"value":{
  "accessibility": false,
  "accessibilityEnabled": true,
  "accessibilityConnected": false,
  "deviceAdmin": {"active": true, "enforceable": false,
                  "reason": "已激活但无 DevicePolicyManager 策略调用"},
  "camera": true, "microphone": true, "media": true,
  "notifications": true, "overlay": true, "storage": true, "installUnknown": true,
  "shellBackend": "adb-wireless", "wirelessAdb": true, "wirelessPairing": true,
  "clipboard": {"readable": true},
  "unsupported": ["location", "bluetooth", "sensors"],
  "guidance": {
    "accessibility": "服务已在已启用列表，但系统总开关关闭：设置 → 辅助功能/无障碍 → 已下载的服务 → DSH → 打开"
  }
}}}
```

> 上述布尔值与审查报告的 11-29 CDP 快照一致，**本轮未复测**；插件必须每次调用都重读，不能缓存为“永久可用”。

**示例 2：相机抓拍（语义纠正）**

```json
{"type":"client-request","rpcId":"dsha-sys-2","method":"dsha.system.camera.capture",
 "payload":{"args":{"name":"plugin-shot.jpg","timeoutMs":20000,
                    "_approval":{"approvalId":"ap-...","challenge":"nonce-..."}}}}
→ {"result":{"ok":true,"value":{"ok":true,"mode":"silent-camera2","userShutter":false,
                                "path":"/dsh/workspace/plugin-shot.jpg",
                                "absolutePath":"/storage/emulated/0/aaaaa/plugin-shot.jpg",
                                "bytes":1321001}}}
```

失败码：`CAMERA_PERMISSION_REQUIRED` / `CAPABILITY_UNAVAILABLE` / `APPROVAL_REJECTED` / `PATH_OUTSIDE_WORKSPACE` / `CAPTURE_TIMEOUT`。**任何文案都不得出现“打开系统相机、请用户按快门”。**

**示例 3：无障碍状态与屏幕描述**

```json
// 状态：只读直放，且解释为什么不可用
dsha.system.accessibility.status
→ {"usable":false,"enabledInSettings":true,"masterEnabled":false,"connected":false,
   "guidance":"设置 → 辅助功能/无障碍 → 已下载的服务 → DSH → 打开"}

// 描述：敏感读，standard/strict 需审批；总开关关闭时如实失败
dsha.system.accessibility.describe {"maxNodes":200,"windows":"all","_approval":{...}}
→ {"ok":false,"error":{"code":"CAPABILITY_UNAVAILABLE",
   "message":"无障碍总开关未开启（accessibility=false，accessibilityEnabled=true，accessibilityConnected=false）"}}
```

**示例 4：通知**

```json
dsha.system.notify.publish {"title":"任务完成","text":"构建已结束",
  "actions":[{"key":"open","title":"打开"},{"key":"reply","title":"回复","replyLabel":"输入回复"}],
  "_approval":{...}}
→ {"ok":true,"id":17,"channel":"dsh_agent_bubble"}
```

`dsha.system.notify.drain` 是**一次性消费**用户回复的 `stateful` 方法，多个插件调用会互相抢事件，目录中必须标注并在 UI 上提示。

### 4A.3 门禁：谁可以直接读，谁必须审批，如何防绕过

| 分级 | 方法 | 说明 |
|---|---|---|
| `never`（只读直放） | `capabilities.status`、`camera.status`、`accessibility.status`、`deviceAdmin.status`、`notify.status/pending`、`float.status/progress`、`media.status`、`device.fs.read/list`（工作区内） | 无副作用；`pending` 只是窥视队列，不消费 |
| `ask`（standard/strict） | `camera.capture`、`accessibility.describe`、`screen.act.*`、`notify.publish/cancel/drain`、`media.record/stop`、`float.show/send/permission`、`permission.request`、`clipboard.readText` | 拍照/读屏/自动点击/通知/录音/覆盖层都是用户可感知或隐私动作 |
| `always-ask`（permissive 也问） | 设备管理员策略执行（**不实现**）、凭据/LLM baseURL 写入、`apkbuild.install`、`pm install`、工作区外写入 | 即便 permissive 也不自动放行 |

防绕过的硬约束（呼应 §2 的 G1/G8 与 §3.3）：

1. **门禁放在 RPC 分发处**：`dsha.system.*` 在 `LocalDshHost.respondRpc` 的前缀分支里统一调用 `authorizeDsha(op, args)`，异常一律 fail-closed。不能只依赖 `device-tools` 的 `tools/pre-execute`——那只管模型工具，插件直连 RPC 完全绕过。
2. **审批凭证与 RPC token 分离**：challenge 只经原生 `@JavascriptInterface` 回传；`/api/respond` 不能被插件用来给自己签批（G8）。`_approval` 绑定 `op + argsDigest + 有效期`，不符即拒绝。
3. **堵住旁门**：修复 `LocalDshHost.devRuntime` 未注入 `authorize`（默认放行）；插件不得借 `dev.run` / `python.run` / `device.shell.exec` 拼 `dshctl camera|notify|float|perm|admin` 或 `input` 来绕过审批。建议在 `DeviceShell.builtinHandler` 层对这类 `dshctl` 子命令同样要求 `_approval`。
4. **不可用即拒绝，不降级伪装**：`accessibility=false` 时 `screen.act` 返回 `CAPABILITY_UNAVAILABLE`，**不允许**偷偷改用 shell `input tap` 模拟；`deviceAdmin.enforceable=false` 时任何策略方法返回 `UNSUPPORTED`。
5. **目录与实现同源**：`dsha.describe` 的 `risk/approval/available` 由实现侧同一张表生成，避免“文档说 ask、代码放行”。

### 4A.4 与设备能力审查的呼应（可用性先行）

- **无障碍总开关关闭**：审查实测 `accessibility=false`、`accessibilityEnabled=true`、`accessibilityConnected=false`。`dsha.system.accessibility.status` 必须把三元组与精确路径一起返回，而不是抽象成“服务未启用”；`screen.act` / `accessibility.describe` 在总开关未开时直接报不可用。
- **设备管理员“激活但无策略”**：`deviceAdmin=true` 只代表 receiver active；`device_admin.xml` 的 8 类策略没有任何 `DevicePolicyManager` 调用。目录里只放 `deviceAdmin.status`，并明确 `enforceable:false`；不要暴露 `lock/wipe/disable-camera` 的假 API。
- **相机 schema 与实现相反**：现有 `device_camera` 工具描述说“打开系统相机由用户按快门”，实现是 `DeviceCamera.capture()` 静默抓帧（审查 P0 问题 3）。新的插件 API 必须以 `mode:"silent-camera2"`、`userShutter:false` 如实描述；schema 文案修正属于另一轮改动，本调研不改。
- **“可用但 AI 不知道”**：`notifier.*` / `media.*` 原生与 RPC 都在，`toolSchemas()` 却没有工具。把它们登记进 `dsha.describe` 能直接解决插件侧可发现性，无需新增模型工具。
- **权限位 ≠ 功能**：`installUnknown=true` 但全代码树无安装器；相机/麦克风权限位为真不等于本轮实测采集（只读约束未复测）。状态 API 回“权限位”，能力 API 回“是否真能执行”，两者分开字段。
- **历史失败项**：`device_screenshot` 曾 `Status:-1`；若插件要截图，优先经 `device.shell.exec("screencap -p <workspace路径>")` + 返回路径，并在目录里标 `degraded`。

### 4A.5 系统权限风险矩阵（收敛建议）

| 能力 | 风险 | 收敛 |
|---|---|---|
| 静默拍照 / 录像 | 隐私窃取；用户不知情 | always ask + `userShutter:false` 明示 + 工作区路径白名单 + 单次限时 + 审计日志；不开放连续取景 |
| 屏幕描述 / 自动点击 | 可读取并操作其它 App（输入密码、确认转账）；`#index` 快照防误触是现有保护 | sensitive-read/写均 ask；保留 stale-target 校验；总开关关闭时硬失败；禁止 shell `input` 旁路；频率限制 |
| 通知发布 / RemoteInput | 伪造系统提示、诱导点击；`drain` 抢用户回复 | publish/cancel/drain ask；`drain` 标 stateful + 单消费者提示；动作 key 白名单；限制标题/正文长度 |
| 悬浮窗 | 覆盖攻击/钓鱼；`send` 冒充用户 | show/send ask；`pendingprompt/promptack` 不开放；显示来源标识；权限未授予时返回 `OVERLAY_PERMISSION_REQUIRED` |
| 剪贴板 | 读密码/验证码 | sensitive-read ask；结果不进日志；只允许纯文本，不开放写 |
| 权限申请 | 反复弹窗诱导授权 | ask + 每 key 冷却；`pending:true` 与“已授权”严格区分；结果必须靠再次 `capabilities.status` 复查 |
| 设备管理员 | 锁屏/擦除/禁用相机是最高危权限提升 | 不暴露策略执行；状态里如实标 `enforceable:false`；将来若要实现需独立安全评审 + 二次强确认 |
| 位置 / 蓝牙 / 传感器 | 无权限无实现，暴露即假能力 | 不暴露；在 `unsupported` 列表明示，防止插件误判 |

### 4A.6 系统权限子优先级（嵌入 §5 的 P0/P1/P2）

| 优先级 | 系统类事项 | 理由 |
|---|---|---|
| **P0-2（扩展）** | `dsha.capabilities` / `dsha.system.capabilities.status` 与 `dsha.describe` 一起交付，**包含 available/unsupported/guidance 字段** | 让插件先判断能力真伪，避免照着错误 schema 承诺功能 |
| **P1-4** | 第一批系统 API：`dsha.system.camera.status/capture`、`accessibility.status`、`notify.status/publish/drain`、`permission.request`、`clipboard.readText`，全部带两步审批 | 用户点名的系统权限；底层已存在，改动集中在目录与门禁 |
| **P1-5** | 第二批：`screen.act`、`accessibility.describe`、`media.record/stop`、`float.show/send`、`fs.*` 目录化；`deviceAdmin.status` 标明不可执行 | 隐私/自动化风险更高，需先完成审批与限流 |
| **P2-4** | 无障碍精确引导 deep link、SAF 手势代理 `dsha.system.fs.pick`、caller id 与审计日志 | 前者改善可用性，后两者需跨仓改造 |

---

## 5. 优先级排序

| 优先级 | 事项 | 范围 | 理由 |
|---|---|---|---|
| **P0-1** | 明确并执行“RPC 审批门禁”决策（G1/G8）：至少先给**新增**敏感 RPC 做两步原生审批；同时评估是否收紧既有 `device.shell.exec` | Kotlin（+跨仓 device-tools） | 不修则“暴露 API 给插件”= 把 uid 2000 shell 无审批开放给所有插件 |
| **P0-2** | `dsha.describe` + `dsha.capabilities` + `dsha-api.json` 目录；含系统能力 `available/unsupported/guidance` | Kotlin + assets | 低风险、立即可用；让插件先判断能力真伪，见 §4A.6 |
| **P0-3** | `apkbuild.status/ensure/build`（+ `.install` 单独） | Kotlin | 用户点名的新增能力；现在完全没有结构化 API |
| **P0-4** | `latestReminder.get/set` 加入 `/api/` RPC | Kotlin | 一处改动补齐 Worker 插件盲区 |
| **P0-5** | 修复 `LocalDshHost.devRuntime` 未注入 `authorize` | Kotlin | 明确的安全缺口，改动小 |
| **P1-1** | 页面 `window.__DSHA__` + `ctx.get('dshApi')` 服务 | Kotlin 注入 + Worker bundle（跨仓） | 真正“像 DSH 那样供插件调用”的调用面 |
| **P1-2** | 既有能力的目录化登记（float/workspace/plugin/dev/python/camera/notify/media） | 文档 + Kotlin 前缀分支 | 不改底层，提升可发现性 |
| **P1-3** | `dsha.system.camera.capture`、`dsha.plugin.install/reload`、`dsha.python.run` 审批包装 | Kotlin | 把工具层审批语义带到 RPC 层 |
| **P1-4** | 系统 API 第一批：camera.status/capture、accessibility.status、notify.status/publish/drain、permission.request、clipboard.readText（均带两步审批） | Kotlin + 目录 | 见 §4A.6；底层已存在，主要补目录与门禁 |
| **P1-5** | 系统 API 第二批：screen.act、accessibility.describe、media.record/stop、float.show/send、fs.* 目录化；deviceAdmin.status 标不可执行 | Kotlin + 目录 | 隐私/自动化风险更高，需先完成审批与限流 |
| **P2-1** | caller id header、审计日志、限流 | Worker tunnel（跨仓）+ Kotlin | 需要调用者身份，短期做不到 |
| **P2-2** | `dsha.workspace.pick` 异步用户手势 UX | Kotlin + 页面 | 解决 `host.pickDirectory` 阻塞问题 |
| **P2-3** | 从 Kotlin 方法表生成 `dsha-api.json`，CI 校验文档与实现一致 | 工具链 | 防文档漂移 |
| **P2-4** | 无障碍精确引导 deep link、SAF 手势代理 `dsha.system.fs.pick`、系统权限调用审计 | Kotlin + 页面 | 见 §4A.6；前者改善可用性，后两者需跨仓改造 |

---

## 6. 不确定项（如实标注）

1. **Worker 侧 `ctx.get('dshApi')` 的具体提供方**尚未验证：是改 `device-tools`（DSH 源码仓）还是加 VFS baseline bundle，需要主 agent 决策；本仓库内只能确定页面全局与 RPC 方案。
2. **审批对话框实现方式**：独立原生 dialog vs. 复用 `requestApproval(session, ...)`。后者需要可信 sessionId，且必须先堵住 `/api/respond` 自签（G8）。本方案倾向前者，但未做原型验证。
3. **`dsh-rpc.json` 的副作用**：已确认 `engine.handle()` 的 `else -> goldenValue(method)` 会对“只写进 golden 的方法”返回静态值；因此新增方法必须同时在 `handle()`/`respondRpc()` 有显式分支。本文建议完全不动该文件，待真机回归确认。
4. **页面插件与 Worker 插件的边界**：`window.__DSH_POST__` / `window.__dsh` / `window.__DSHA__` 只在 WebView 主世界；Worker 侧插件只能用 `/api/`。6 插件里哪些同时有 client bundle 与 host bundle，本轮未逐个核实（静态清单见 `assets/plugins/`）。
5. **`build.sh` 的参数顺序**已从 `assets/apkbuild/build.sh:3-5,12-16` 核实，但实际设备上的工具链版本由 `ApkBuildToolchain.VERSION = "1"` 标记控制；若设备上残留旧版本，`ensureInstalled` 行为需真机确认。
6. **未做编译/真机验证**：遵照任务约束，本文所有结论均为静态读码，不含 build/adb/安装结果。
7. **系统能力状态时间点**：§4A 的 `accessibility=false`、`deviceAdmin=true(enforceable=false)`、相机/麦克风权限位等引自另一 agent 在 `20042969` 上的 2026-11-29 CDP 只读快照；本轮未复测，另一台设备 `ZY32MZXR7D` 离线。插件必须实时重读，不得缓存。
8. **静默拍照的产品决策**：`DeviceCamera.capture()` 是 Camera2 静默抓帧、无用户快门；是否允许插件调用属于产品/隐私决策，建议默认 ask 并在结果中显式写 `userShutter:false`。现有 `device_camera` schema 文案错误由能力审查报告记录，本调研未改。
9. **`dsha.system.deviceAdmin.apply` 不暴露**：当前只有策略声明、无 `DevicePolicyManager` 调用；将来若要开放 lock/wipe/disable-camera，需独立安全评审与二次强确认，不在本次 API 暴露范围。
10. **SAF 手势代理未验证**：`dsha.system.fs.pick` 需要页面 Activity 上下文，Worker 插件无法直接拉起 SAF；本节仅给方向，未做原型。`dsha.system.clipboard.readText` 与 `accessibility.describe` 的敏感读分级也需产品确认。
