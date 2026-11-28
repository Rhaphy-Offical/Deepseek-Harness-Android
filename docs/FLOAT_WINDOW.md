# 全局悬浮窗（DSHA）实现与验证报告

日期：2026-11-27  
设备：`20042969`（真机，Android，`wm density=280`，overlay 权限 `SYSTEM_ALERT_WINDOW: allow`）  
构建：`assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata` **BUILD SUCCESSFUL**  
日志：`_build_float.log`；TS：`tsc --noEmit` 两个包均 exit=0。

## 1. 功能总览

| 需求 | 实现 | 状态 |
|---|---|---|
| 应用外悬浮窗 | 前台服务 `bridge/FloatWindowService.kt` + `TYPE_APPLICATION_OVERLAY`，独立通知通道 `dsh_float_window` / id 1007，Manifest 注册 `foregroundServiceType="specialUse"` | ✅ |
| 默认只显示 Logo | 初始窗口 52dp，`floatLogo` 显示 `@mipmap/ic_launcher_round`（App 启动图标），点击展开 | ✅ 截图 |
| 展开面板 | 300dp 卡片：会话行、状态胶囊、阶段/详情、分隔线、输入框+胶囊按钮、反馈行 | ✅ 截图 |
| 折叠/关闭 | 拖动手柄或 `−` 回到 Logo；`×` 停止服务并移除视图 | ✅ |
| 拖动 | Logo 与标题区共用“按下-移动-轻点”手势，移动不误触发展开/收起；输入框与按钮不参与拖动 | ✅ 截图 |
| 真实进度 | 只读 RPC `ui.progress.get`，从 `DshHostEngine` 的 `Session.events` / `running` 推导 1s 轮询；无伪造进度 | ✅ logcat 每秒一条 |
| 发送消息 | 输入框 → `floatwindow.send` → 带本机 token 的 `/api/session.prompt`（与页面同入口、同会话、同审批路径）；成功后回显“已发送”，失败回显真实错误 | ✅ 会话历史验证 |
| 开关 | RPC `floatwindow.show/hide/status/progress/send/permission` + `dshctl float ...`；模型工具 `overlay_show`/`overlay_hide` | ✅ |
| 权限 | `Settings.canDrawOverlays()` 真检查；未授予则拉起 `ACTION_MANAGE_OVERLAY_PERMISSION` 并返回 `ok:false / OVERLAY_PERMISSION_REQUIRED`，不伪造成功 | ✅ 代码路径 |

## 2. 进度数据来源（真实、不伪造）

`DshHostEngine.handle()` 新增只读分支 `ui.progress.get`（`args.sessionId` 可选，省略取最近更新会话）：

- `busy` = 任一会话 `running`；
- `phase` / `detail` 由事件序列推导：`turn/start`→处理中、`step/start`→推理、`tool/call`→工具名、`tool/result`→工具完成、`approval/asked`→等待审批、`turn/end`→空闲、`assistant/message`→回复文本前 80 字；
- `sessions` 仅含 id、标题、运行态、seq，不含事件正文或凭据；
- 标题里历史遗留的字面量 `"null"` 由 `displayTitle()` 归一为“新会话”。

悬浮窗每 1s 通过回环 HTTP RPC 读取（`logcat` 可见 `/api/ui.progress.get` 持续请求）。找不到宿主时只显示“连接宿主失败”，不显示假进度。

## 3. 发送链路（不绕过门禁）

1. 悬浮窗输入框点击发送 → `FloatWindowService.send()`；
2. 从最近一次 `ui.progress.get` 得到 `sessionId`（无会话则明确返回 `NO_SESSION`）；
3. `POST http://127.0.0.1:3080/api/session.prompt`，header `X-Dsh-Local-Token: <宿主私有 token>`，body 为页面同款 `client-request` 信封；
4. `LocalDshHost.respondRpc()` 做 token 白名单校验后交给 `engine.handle("session.prompt")`，事件写入真实会话并启动 agent turn；
5. 悬浮窗显示“已发送：<文本>”或“发送失败：<真实错误>”。

真机会话历史证据（`sessionId=68974647-...`，`seq=10`）：

```json
{"type":"user/message","seq":10,"data":{"role":"user",
 "content":[{"type":"text","text":"ui-send-check"}],"source":{"kind":"user"}}}
```

## 4. 视觉对齐（验收项）

原生 View 无法直接读 CSS 变量，因此新增只读映射 `bridge/FloatTheme.kt`，从**真实主题偏好**解析：

- 优先 `settings.describe` RPC 的 `ui-theme` 命名空间 `preference`（`assets/dsh-rpc.json` 中 `ui-theme` schema，值 `light|dark|system`，默认 `system`）；
- 首帧用 SharedPreferences 候选键 + 系统夜间模式，避免主线程网络等待和闪烁；
- 每 30s 重新读取页面主题并应用。

| DSH token / 来源 | 浅色原生值 | 深色原生值 | 用途 |
|---|---|---|---|
| `--dsw-alias-bg-layer-2` = `--dsw-static-neutral-bluish-00 / 850` | `#FFFFFF` | `#2C2C2E` | 面板底色（同一 token 加 alpha：`EB/F0`） |
| `--dsw-alias-border-l3` | `#1F000000` | `#29FFFFFF` | 1dp 细边框 |
| `--dsw-alias-label-primary` | `#0F1115` | `#F9FAFB` | 标题/阶段文字 |
| `--dsw-alias-label-secondary` | `#61666B` | `#CFD3D6` | 详情/反馈 |
| `--dsw-alias-label-tertiary` | `#81858C` | `#ADB2B8` | 提示/时间/关闭 |
| `--dsw-radius-panel` / `lg` / `md`（12/16/28px） | 28dp | 28dp | 面板圆角；Logo 26dp；状态胶囊 11dp |
| 设置脚本按钮 `border-radius:15px` | 15dp | 15dp | 按钮/状态胶囊 |
| 设置脚本输入框 `border-radius:8px` | 8dp | 8dp | 输入框 |
| `--dsw-shadow-lv3`（12px/32px 模糊） | 8dp elevation | 8dp elevation | `ViewOutlineProvider.BACKGROUND` + elevation |
| `dsh_client_ui_theme` 的 `body[data-ds-dark-theme]` | 由 `ui-theme.preference` 驱动 | 同左 | 明暗切换 |

**毛玻璃**：Android S+（API 31+）展开态设置 `FLAG_BLUR_BEHIND` + `blurBehindRadius=12dp`，折叠态清除；低版本/ROM 不支持时保留半透明底色，视觉上仍是轻量玻璃卡片，不伪造“已模糊”。截图中可清楚看到展开态背后图标被真实虚化。

**交互反馈**：按钮用 `StateListDrawable`，`state_pressed` / `state_hovered` 填充同一 token 的低透明度色（`pressedFill`），不引入高饱和色块；错误仅用低饱和语义色（浅 `#B3261E` / 深 `#FFB4AB`），成功不涂绿块。

参考文件：
- `app/src/main/assets/plugins/@deepseek-ai/dsh-client-ui-theme/client.js`（design-platform.css / gradient-shadow-text.css token 定义）
- `app/src/main/assets/dsh-rpc.json`（`ui-theme` 命名空间）
- `app/src/main/assets/preview-app/assets/index-*.js`（`.Icfa7a_dialog`：`--dsw-radius-panel` + `--dsw-alias-bg-layer-2` + `--dsw-elevation-prominent`）
- `host/AndroidSettingsScript.kt`、`host/AccountUiScript.kt`（面板 padding 14px、边框 `--dsw-alias-border-l3`、15px 胶囊、8px 输入框）

## 5. 改动文件

- 新增 `app/src/main/java/ai/deepseek/dsh/android/bridge/FloatWindowService.kt`
- 新增 `app/src/main/java/ai/deepseek/dsh/android/bridge/FloatTheme.kt`
- 新增 `app/src/main/res/layout/float_window.xml`
- `AndroidManifest.xml`：注册 `FloatWindowService`（复用 `SYSTEM_ALERT_WINDOW` / `FOREGROUND_SERVICE_SPECIAL_USE`）
- `host/DshHostEngine.kt`：新增只读 `ui.progress.get` + `displayTitle()`（未触碰已有 plugin/YAML 代码）
- `host/LocalDshHost.kt`：新增 `floatwindow.*` RPC 分发分支（位于 notifier/media 分支旁）
- `host/DshCtl.kt`：`float status|permission|show|hide|progress|send` 与 help
- `packages/experimental/device-tools/src/index.ts`：新增 `overlay_show` / `overlay_hide` 及审批提示（未改其它工具）
- `packages/experimental/webworker-runtime/src/client/android-context.ts`：仅新增一小段悬浮窗说明

## 6. 真机验证证据

截图（`_shots/`，均为主屏上的原生悬浮窗）：

| 文件 | 内容 |
|---|---|
| `logo_state_small.png` | **默认折叠态**：仅 52dp 应用图标，无面板 |
| `expanded_state_small.png` | 点击 Logo 后展开：玻璃卡片、会话行、阶段、详情、输入框、发送按钮、细边框与阴影 |
| `typed2_small.png` | 输入 `ui-send-check`；背后桌面图标被 `blurBehind` 真实虚化 |
| `sent2_small.png` | 点发送后显示“已发送：ui-send-check”，进度同步变为真实“推理 / 推理步骤 0” |
| `collapsed_again_small.png` | 点标题拖动手柄后回到 Logo 态；RPC `collapsed=true` |
| `dragged_small.png` | 拖动 Logo 到新位置，未误展开 |
| `hidden_small.png` | `floatwindow.hide` 后窗口完全消失 |

RPC 响应：

```text
floatwindow.show -> {"ok":true,"value":{"ok":true,"visible":true,"alreadyRunning":false,"permissionGranted":true}}
floatwindow.status -> {"ok":true,"value":{"running":true,"visible":true,"permissionGranted":true,"collapsed":false,...}}
floatwindow.hide  -> {"ok":true,"value":{"ok":true,"visible":false,"alreadyStopped":false}}
```

`dshctl` 真机（`device.shell.exec`）：

```text
dshctl float status   exit=0 -> 正确的运行/折叠/权限状态 JSON
dshctl float progress exit=0 -> 真实 ui.progress.get 快照
```

logcat（`FLOAT_LOGCAT_LIFECYCLE.txt`）：

```text
I DshFloatWindow: onCreate
I DshFloatWindow: onStartCommand show startId=1
D LocalDshHost: request method=POST path=/api/floatwindow.show bodyBytes=85
D LocalDshHost: request method=POST path=/api/floatwindow.hide bodyBytes=85
I DshFloatWindow: onDestroy
```

`FLOAT_LOGCAT.txt`：连续 `/api/ui.progress.get`（约 1s 间隔）、`/api/settings.describe`（30s 主题刷新）、`/api/session.prompt`（发送）。  
`FLOAT_CDP.txt`：CDP `http://127.0.0.1:9222/json/list` 仍为 `preview.html` 页面，宿主 WebView 未被悬浮窗影响。

## 7. 已知限制 / 交接说明

- 按任务边界**未运行 `build-dsha.ps1`**。本次 APK 内的 assets 仍是旧的：因此 `overlay_show` / `overlay_hide` 与 `android-context.ts` 新段落已在源码中并通过 `tsc --noEmit`，但要等主 agent 重构建 assets 后才会进入 Worker  bundles。原生 RPC 与 `dshctl` 入口在当前 APK 已可用。
- `blurBehind` 是 Android S+ 的尽力而为能力；设备/ROM 不支持时仅退化为半透明玻璃底色，不报告为“模糊成功”。
- 发送要求存在会话；无会话时返回 `NO_SESSION`，不会自动创建隐藏会话。
- 悬浮窗状态（折叠/展开）不跨进程重启持久化；服务被系统重启后回到 Logo 态。
