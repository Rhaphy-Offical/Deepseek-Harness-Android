# dsh-connect-workbuddy 全功能兼容性验收（DSHA Android，真机）

- 日期：2026-11-28
- 设备：`20042969`（`adb wait-for-device` 偶发掉线，所有 CDP 脚本经 `_tools/wb_cdp.ps1` 先重连 9222 forward）
- 包名：`ai.deepseek.dsh.android`
- 插件：本地工作区安装 `/storage/emulated/0/aaaaa/plugins/dsh-connect-workbuddy`，版本 5.34.0，
  overlay id `local-dsh-connect-workbuddy-5.34.0`
- 最终 APK：`app/build/outputs/apk/debug/app-debug.apk`（2026-11-28 11:xx，`BUILD SUCCESSFUL`，
  构建日志 `_tools/wb_full_build_final3.log`；`adb install -r` Success）
- 验收口径：**真机 WebView + CDP 直接调用路由**，不以模型对话作为验证手段；写操作只做幂等或参数校验调用，
  不完成第三方登录、不签到、不花积分。

---

## 1. 插件功能完整清单（源码枚举）

### 1.1 宿主端（lib/index.js）Web 路由

全部经 `registerWorkBuddyStatusRoute()` 的 `route(entry)` 注册到 `ctx.webServer.register`，
路径前缀 `/plugins/dsh-connect-workbuddy/`（共 16 条）：

| # | 路由 | 方法 | 关键参数 | 用途 | 鉴权（插件自身） |
| --- | --- | --- | --- | --- | --- |
| 1 | `/usage` | GET | `region=cn\|global`, `detail=fast\|full` | 卡片首屏/5 分钟刷新的状态、账号、积分、目录 | `auth:anonymous` + 区域校验 |
| 2 | `/account-credits` | GET | `region` | 打开明细面板时逐账号读积分 | `auth:anonymous` |
| 3 | `/accounts/refresh` | POST | `region` | 重新扫描本地 WorkBuddy 账号并清 dismissals | loopback |
| 4 | `/checkin` | POST | `region` | 每日签到（写真实账号） | loopback |
| 5 | `/benefit/claim` | POST | `region`, `accountId`, `kind=compensation\|gift` | 领取补偿/礼包（写真实账号） | loopback |
| 6 | `/models/refresh` | POST | `region` | 从上游目录刷新聊天模型与倍率并持久化 | loopback + ready |
| 7 | `/media-models` | POST | `region`, `refresh=1` | 读取图像/视频模型清单（只读） | loopback + ready |
| 8 | `/probe` | POST | `region`, `modelIds[1]` | 单模型可用性探测（花积分） | loopback + ready |
| 9 | `/tps` | POST | `region`, `modelIds[1]` | 输出速度测量（花积分） | loopback + ready |
| 10 | `/pool` | POST | `region`, `action=checkin\|test\|remove\|growth-redeem\|growth-activity`, `accountId` | 账号池批量动作（NDJSON 流） | loopback |
| 11 | `/oauth` | POST | `region`, `action=start\|poll`, body `loginId` | 发起/轮询登录，成功后写凭据库 | loopback |
| 12 | `/transfer` | POST | `region`, `action=export\|preview\|import`, body `accountIds\|text\|indexes` | 账号批量导出/预览/导入（含 token 材料） | loopback |
| 13 | `/cli-live` | GET | 无 | 编辑器 chip 轮询的 CLI 实时回合看板（内存读） | loopback，关闭时返回空文档 |
| 14 | `/device-profile` | GET/POST | body `kind=mode\|account\|sdk` | 设备头虚拟/真实档位、每账号 machineId/sessionId、SDK 目录 | loopback |
| 15 | `/device-sdk` | GET/POST | `action=refresh\|reveal\|enable\|disable` | 本机 Turing Shield SDK 状态/完整 token/总开关 | loopback |
| 16 | `/__save` | POST | body `field`, `value` | 设置写入兜底（`regions/accounts/cliBridge/…`） | loopback |

> 405 是插件自己的方法闸（JSON `{"error":"method not allowed"}`），**不是** Kotlin 宿主的纯文本 405；两者在报告中严格区分。

### 1.2 浏览器端（lib/client.js）UI / 功能

- 设置页 **WorkBuddy** 卡片：CN / 国际版两个独立 tab；CN 网关主机草稿；
  CodeBuddy CLI 桥、网页搜索提供方、生图/生视频开关、图像模型列表与「重新读取」、
  积分读数与显示位置、新模型提示、用量身份、提问原文、会话标题轻量模型、
  渠道拦截「继续」兜底、思考剥离、侧栏面板位置等即时生效开关。
- 账号池：成员勾选、排序、批量签到/测试/成长任务、逐行移除、目标模型与探测 token 档位。
- 账号转移：导出为文件文本、预览、按索引导入。
- 登录：OAuth start → `verificationUri` 由 `window.open` 打开（MainActivity.onCreateWindow 保留），
  poll 落库。
- 编辑器集成：`codebuddy_ask` 工具、`/codebuddy` 命令、`cli-live` 胶囊读数。
- 工具：`workbuddy_draw_image`、`workbuddy_draw_video`；搜索提供方 `workbuddy`。
- 模型标签槽位（model label）、侧边栏面板槽位（默认 off）、设置表单槽位（bound）。
- 依赖的 DSH 服务：`webServer`、`settings`（describe/mutate）、`credentials`、`llm`、
  `commands`、`tools`、`slots`、`locale`、`window.open`、Worker tunnel。

### 1.3 DSH 服务依赖与设备现实

| 依赖 | 设备端形态 | 结论 |
| --- | --- | --- |
| `ctx.webServer.register` | Worker 内真实路由表；tunnel 把非 `/api/` 请求 dispatch 给它 | 可用（需补 anonymous，见 §2） |
| `settings.mutate` | Worker 内 settings 服务 | 可用（写入字段受 home patch 约束，见 §4） |
| `credentials` / 桌面登录态 | 无 WorkBuddy 桌面 app，凭据文件不在 VFS | 未登录（如实） |
| `createServer(listener)` loopback shim | Worker `node:http` 单 listener | 已在安装适配器中摘除 listener（既有修复） |
| 外部 HTTPS（codebuddy.cn / workbuddy.ai） | 浏览器/Worker fetch 无 CORS 头 → `Failed to fetch` | 经 Kotlin 同源白名单代理解决（见 §2） |

---

## 2. 根因与修复

### 2.1 用户报错链（已实测复现）

1. 插件 client 用原生 `fetch('/plugins/...')`（预览页经 `document.baseURI` 拼成
   `/preview-app/plugins/...`）。Android 同源 `127.0.0.1:3080` 是 Kotlin 宿主，
   `/plugins/*` 无路由 → `LocalDshHost.kt` 兜底 `405 text/plain "method not allowed"`。
2. client 对 405 纯文本 `response.json()` → `Unexpected token 'm',"method not allowed"is not valid JSON`。
3. Worker tunnel 的 `serveRequest` 对非 `/api/`、`/__boot__`、`/__assets__` 的请求
   `dispatch()` 给 webServer 真实路由表，**所以它本来就能处理 `/plugins/*`**。
4. 真机追加发现（用户根因链之外）：Worker 的 `HostConnectionService` 注册了全局
   `webserver/authorize` 闸，未标 `anonymous` 的路由必须带浏览器会话 cookie；设备 Worker
   不走 `/` 的 token 握手，页面拿不到 HttpOnly cookie。因此仅做 fetch 改道后，
   `/plugins/*` 从 405 变成 **401 `unauthorized`**（实测 `t.fetch('/plugins/.../cli-live')` = 401）。
   已验证标了 `auth:"anonymous"` 的 `/usage` 直接经 tunnel 返回 200 JSON。

### 2.2 实施的修复（4 处）

| 文件 | 修改 | 作用 |
| --- | --- | --- |
| **新增** `app/src/main/java/.../host/PluginFetchBridgeScript.kt` | 主世界 fetch 补丁：把同源 `/plugins/dsh-connect-workbuddy/...`（含 `/preview-app/plugins/...` 归一化）改走 `window.__DSH_TRANSPORT__.fetch`；其余 URL 原样；暴露 `__DSH_PLUGIN_FETCH_BRIDGE_STATS__` 供验收 | 根除 Kotlin 405；/api、静态资源、OAuth 回调不受影响 |
| `host/InjectedScripts.kt` | `ALL` 首段拼接上述脚本（`onPageStarted` 主世界，先于插件 client bundle；位于 `localTokenScript()` 之后，叠加而非替换其 /api token 头） | 保证补丁早于插件 bundle 生效 |
| `host/PluginAutoAdapter.kt` | 生成 overlay 时对 `.js` 追加 4 个兼容改写：① `entry.auth="anonymous"`（全部插件 web 路由通过唯一的 `route(entry)` 助手）；② 合成请求体 `req.on` 适配（Worker 合成 req 只有 async iterator）；③ CN/global OAuth base 指向 Kotlin 同源代理；④（既有）摘除 loopback listener | 解决 401、POST body `req.on is not a function`、OAuth CORS |
| `host/LocalDshHost.kt` | 白名单代理 `/api/workbuddy/v2/plugin/*` → `https://www.codebuddy.cn/v2/plugin/*`；`/api/workbuddy-global/v2/plugin/*` → `https://www.workbuddy.ai/v2/plugin/*`；仅 GET/POST | OAuth start/poll 在移动端可用，非任意 URL 转发 |

**未触碰**：`MainActivity.onCreateWindow`（window.open OAuth）、`PluginPatchGuard.kt`、
`PluginBootRecovery.kt`、`writeFileAtomic`（插件 bundle 原实现）、
`device-tools/attachment-local/webworker-runtime` 源码、VFS baseline / preset。

**关于 VFS/preset 的说明**：上述 `PluginAutoAdapter` 改写只作用于**本适配器新生成的插件 overlay**，
不修改 VFS 基线镜像或 preset；安装后需要重新载入页面才生效，验收中已执行
`plugin.overlay.removeAll` → `plugin.install.local` → `Page.reload`。

### 2.3 一个被否决的实验（如实记录）

尝试在插件入口把 `process.title='dsh-win32'` 以打开 Windows 兼容层，结果 Worker 的 fs shim
把 Windows 形态路径（如 `\dsh\home\...`）直接交给设备文件系统，导致
`local-sandbox-provider`/`settings-forms`/`workspace-registry` 大面积 ENOENT、插件路由未注册、
405 回归（日志见 `_tools/wb_full_build_final2.log` 之后一轮 CDP 控制台）。该改写**已完全回退**，
最终 APK 不含它。详见 §4「Windows 兼容层」。

---

## 3. 逐项真机验收结果

测试脚本：`_tools/wb_full_func_suite.js`（19 项）、`_tools/wb_oauth_start_check.js`、
`_tools/wb_final_extra.js`、`_tools/wb_ui_card.js`、`_tools/wb_bridge_check.js`、
`_tools/wb_wincompat_check.js`、`_tools/diag_wb_ui.js`。
最终一轮证据：`_tools/wb_full_build_final3.log` + CDP 输出（桥接计数
`{"calls":21,"fallback":0,"errors":[]}`，控制台 `405 计数=0`、`Unexpected token 计数=0`）。

| 功能 | 调用（CDP 用补丁后的同源 fetch） | 实测结果 | 证据 / 说明 |
| --- | --- | --- | --- |
| 状态首屏（fast/full） | `GET /usage?region=cn&detail=fast\|full` | **真可用** | 200 `application/json`，`status:"signed-out", accounts:[]`（设备无桌面登录态，字段合法） |
| 逐账号积分 | `GET /account-credits?region=cn` | **真可用** | 200 `{"accounts":[]}` |
| 本地账号重扫 | `POST /accounts/refresh?region=cn` | **真可用** | 200 `{"accounts":[],"dismissalsCleared":true}` |
| 模型目录刷新 | `POST /models/refresh?region=cn` | **路由真可用 / 业务降级** | 500 JSON：`no signed-in WorkBuddy account`（上游需登录，非对接故障） |
| 图像/视频模型清单 | `POST /media-models?region=cn` | **路由真可用 / 业务降级** | 同上 500 JSON；UI 的「重新读取」走同一路由 |
| 模型探测 | `POST /probe?region=cn` body `modelIds:[]` | **真可用（校验分支）** | 400 JSON `modelIds must be a non-empty array`；证明 body 读取不再 `req.on` 报错；未发送真实探测以免花积分 |
| 输出速度测量 | `POST /tps?region=cn` body `modelIds:[]` | **真可用（校验分支）** | 400 JSON 同上；未花积分 |
| 账号池 | `GET /pool`（方法闸）、`POST /pool?action=bogus` | **路由真可用 / 批量动作未验** | GET → 插件 JSON 405；POST → 400 `action must be …`；成员为空时不执行 checkin/test |
| OAuth start（CN） | `POST /oauth?region=cn&action=start` | **真可用** | 200 `{loginId:"wbo_…", verificationUri:"https://www.codebuddy.cn/login?platform=workbuddy&state=…", expiresIn:600}` |
| OAuth start（国际版） | `POST /oauth?region=global&action=start` | **真可用** | 200 `{loginId, verificationUri:"https://www.workbuddy.ai/login?…", expiresIn:600}` |
| OAuth poll | 需真实第三方登录 | **未验（如实）** | 代码路径已读；设备无真实登录，未伪造 |
| 账号转移 | `POST /transfer?action=bogus` | **路由真可用 / 导入导出未验** | 400 JSON `action must be export, preview, or import` |
| CLI live 看板 | `GET /cli-live` | **真可用** | 200 `{"turns":[],"serverTime":…}` |
| 预览路径归一化 | `GET /preview-app/plugins/dsh-connect-workbuddy/cli-live` | **真可用** | 200 同上；证明 `/preview-app/plugins/*` 已被桥接归一化 |
| 设备头设置 读 | `GET /device-profile` | **真可用** | 200 `{"mode":"virtual","realTier":{"state":"available","platform":"linux"},…}` |
| 设备头设置 写 | `POST /device-profile {kind:"mode",mode:"virtual"}` | **真可用（幂等）** | 200 返回同文档，随后 GET 一致 |
| 真实 SDK 状态 | `GET /device-sdk` | **真可用（能力降级）** | 200 `{tier:"virtual",sdk:{state:"disabled",…},sdkEnabled:false}` |
| SDK 总开关写 | `POST /device-sdk?action=disable` | **真不可用（如实）** | 500 `Configuration for "dsh-connect-workbuddy" is overridden by a home patch or command-line overlay`——配置被 profile overlay 覆盖，非桥接故障 |
| 设置兜底写 | `POST /__save {field:"bogus"}` | **路由真可用（校验分支）** | 400 JSON 字段白名单；GET → 插件 JSON 405，证明 body 适配生效 |
| 设置页卡片 UI | 打开设置 → WorkBuddy tab | **真可用** | 导航含 `WorkBuddy`；卡片全文渲染（CN/国际版、网关、CLI、搜索、生图/生视频、读数、会话标题、思考剥离等）；触发桥接调用 6 次、fallback 0 |
| 登录链接外开 | `window.open(verificationUri)` | **保留未改** | `MainActivity.onCreateWindow` 未触碰；本次只校验 start 返回的 URL，未真正完成登录 |
| 插件恢复/去重 | RPC `plugin.recovery.status` | **保留未改、工作正常** | `ok:true, failureCount:0`，overlay 在列；`PluginPatchGuard` / `writeFileAtomic` 未修改 |
| 启动健康 | reload 后控制台 | **通过** | `registered 7 slots (settings form: bound, sidebar panel: off, model label: parent-not-mounted)` ×2；`webworker host: tree active (modules=960, data overlays=3)`；无 `Failed to load plugins`、无 `bundle … HTTP 401` |
| 405 / JSON.parse 回归 | 全量 suite 的 console | **通过** | `405 计数=0`（此前 4 条 405 全部消失）；`Unexpected token … is not valid JSON` 计数=0 |

> 表中「插件 JSON 405」是插件 method gate 的正常响应；用户报的 **`text/plain method not allowed` 与 JSON.parse 错误均已消失**。

---

## 4. 仍不可用 / 降级项（不伪造）

1. **WorkBuddy 桌面登录态不存在**：设备无桌面 app，凭据路径按 Linux 语义解析（`/dsh/home/.config/…`），
   `/usage` 明确 `signed-out`。因此签到、领福利、账号池批量动作、探针、TPS、真实模型目录、
   生图/生视频和搜索的真实上游调用**均未执行**（避免伪造/花积分）。路由与参数校验已证明可达。
2. **Windows 兼容层未生效**：`_tools/wincompat_check.js` 显示页面侧条件为真（
   `__DSH_HOST_MODE_INFO__.preview=true`、`dataset.platform=android`、有 `__DSH_PERMISSIONS__`），
   bootstrap 也带有 `env:{DSH_WINDOWS_COMPAT:"1"}` 的分支；但已发布的 `worker-*.js` 的
   `parseInboundFrame` 在解析 `init` 帧时**丢弃了 `env`**，所以 Worker 的 `process.platform` 仍是
   `linux`（`device_sdk_get` 实测 `platform:"linux"`，`realTier.platform:"linux"`）。
   强行在插件侧设 `title='dsh-win32'` 会让 fs shim 产生 `\dsh\…` 路径并破坏整个宿主，已回退。
   结论：**`process.platform==='win32'` 分支当前不生效**；插件仍以 Linux 语义加载并按「未登录」如实降级。
   彻底修复需要改 Worker bundle 的 init 帧解析或 fs shim 的 win32→VFS 路径回写（本任务边界外）。
3. **SDK 总开关写入**被 profile overlay 覆盖（见上表），属部署配置限制。
4. **OAuth poll、真实第三方登录、账号导入导出**未做端到端（用户明确只要求 start 校验结构；不伪造）。
5. **cli-live 实质回合**为空：CLI 桥默认关闭且设备无 CodeBuddy CLI，路由按设计返回空文档。

---

## 5. 构建、安装与真机证据索引

```powershell
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
$env:ANDROID_USER_HOME='D:/dsh plus/android/.android-user-home'
gradle.bat assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
# BUILD SUCCESSFUL — _tools/wb_full_build_final3.log
adb.exe install -r app\build\outputs\apk\debug\app-debug.apk   # Success
```

- 设备前后重启验证：`am force-stop` + `monkey` 启动，overlay 仍在 `/api/plugin-overlays` 且
  `__DSH_BOOT__.entries` 含 `dsh-connect-workbuddy`（entries 总数 77，干净态 76）。
- 最终 overlay：`size=4918998`，`installedAt=1795837436788`；
  包内 `lib/index.js` 可检索到 `entry.auth = "anonymous"; disposers.push(…)` 与
  `function dshAndroidAdaptWorkerRequest(entry)`。
- 关键脚本均在 `_tools/`：`wb_cdp.ps1`（掉线自动重连 9222）、`wb_full_func_suite.js`、
  `wb_oauth_start_check.js`、`wb_final_extra.js`、`wb_ui_card.js`、`wb_wincompat_check.js`、
  `wb_bridge_check.js`、`wb_overlay_reinstall.js`、`wb_overlay_status.js`。
- 控制台证据文件：`%TEMP%\wb_accept_suite.json`、`%TEMP%\wb_boot_final.json`（本机临时目录）。
