# 让 AI 自己写插件并自行安装生效（Android 真机）

> 执行者：子 agent。独占改动仅涉及 `PluginAutoAdapter.kt`、`PluginOverlayStore.kt`（未改）、
> `LocalDshHost.kt`、`DesktopBridge.kt`、`device-tools/src/index.ts`、
> `webworker-runtime/src/client/android-context.ts`。未改 `MainActivity` 注入脚本、
> `client/index.ts`、assets、`build-dsha.ps1`。设备：`20042969`（直连），
> 工作区：`/storage/emulated/0/aaaaa`（SAF 选定，Worker 侧 `/dsh/workspace`）。

## 1. 根因

1. 原有安装入口只接受 **npm 包名**（`PluginAutoAdapter.install(spec)` 从 registry 下载 tarball）
   或 **远程 URL**（`PluginOverlayStore.installFromUrl(url)`）；AI 在工作区里写出来的目录
   `/dsh/workspace/plugins/<name>/` 没有 spec/URL，因此没有任何入口能把它变成 VFS overlay。
2. 桌面 `pluginManager/installBundle` 依赖 pnpm + profile + Node 进程，Android Worker 没有这些条件。
3. overlay 只在 Worker 启动前由 `preview.ts` 的 `fetchPluginOverlays()` 读取并交给
   `connectWorkerHost({overlays})`；运行中没有“动态追加 overlay”的宿主 API，所以
   **安装 ≠ 激活**，必须重载页面/重建 Worker。
4. 验收中还发现并修复了一个既有缺陷：适配器生成的 `home/cordis.patch.yml` 用顶层
   `- id:` 行表示新插件，但 Cordis include 把这种行解释为“覆盖已有条目”，对新 id 报
   `patch: entry "ai-local-probe" not found`；新增条目必须是 `- insert:` 行。

## 2. 方案与改动

### 2.1 Kotlin

| 文件 | 改动 |
|---|---|
| `host/PluginAutoAdapter.kt` | 新增 `installFromWorkspace(path: String, options)` 与 `installFromWorkspace(pluginDir: File, options)`。复用现有 `checkMetadata` / `checkJsSources` / `lowerEsm` / `buildHomePatch` / `buildOverlay` / `registerOverlay`，没有复制适配器逻辑。 |
| `host/PluginAutoAdapter.kt` | 新增 `workspaceRoot()` / `canonicalInside()` / `resolveWorkspacePluginDir()`：接受 `/dsh/workspace/...`、工作区相对路径、SAF 内绝对路径；canonical 后必须仍在 SAF 工作区内，拒绝 `content://` 与越界/软链接逃逸。 |
| `host/PluginAutoAdapter.kt` | 新增 `readWorkspaceFiles()` / `keepWorkspaceFile()`：允许 `package.json`、`*.js`、`cordis.patch.yml`、`*.json/yml/css/svg/png/...`；拒绝 `.node/.so/.dll/.dylib`、Electron、`node:` 未实现内建；跳过 `.ts/.mjs/.cjs`、隐藏项、`node_modules`；总量/单文件上限见第 7 节（WorkBuddy 验收后提升为 32MB/16MB，且只统计真正入包文件）。 |
| `host/PluginAutoAdapter.kt` | `buildHomePatch()` 新插件行改为 `- insert:` 格式（同时修好 npm 安装路径的同类问题）；保留基线 `home/cordis.patch.yml`。 |
| `host/LocalDshHost.kt` | 新增 `pluginAdapter`、`reloadRequest` 钩子、`pluginInstallLocal(path,name)`、`pluginReload()`；在 `respondRpc()` 分发 `plugin.install.local` 与 `plugin.reload`（均需本机 token，不在 `PUBLIC_RPCS`）。 |
| `bridge/DesktopBridge.kt` | 注入 `host.reloadRequest = { webView.post { webView.reload() } }`；新增桥类型 `plugin.install.local`（后台线程）与 `plugin.reload`。 |

结果结构（成功/失败同形）：

```json
{
  "ok": true,
  "id": "local-ai-local-probe-1.0.0",
  "name": "ai-local-probe",
  "activated": false,
  "plugin": {"name":"ai-local-probe","version":"1.0.0","source":"workspace",
             "path":"/dsh/workspace/plugins/ai-local-probe",
             "absolutePath":"/storage/emulated/0/aaaaa/plugins/ai-local-probe"},
  "adaptation": {"overlayId":"...","overlayPath":"...","files":4,
                 "patchRows":[{"id":"ai-local-probe","name":"ai-local-probe"}],
                 "restartRequired":true,"note":"..."},
  "message": "...", "error": null,
  "logPath":"/dsh/workspace/.dsh-plugin-install/<safe>/progress.md"
}
```

失败时 `ok=false`、`error={code,message}`、`activated=false`，不伪造成功。
错误码：`invalid-path`、`workspace-not-selected`、`workspace-not-file-backed`、
`path-outside-workspace`、`not-a-directory`、`invalid-package`、`invalid-manifest`、
`invalid-name`、`unsupported`、`too-large`、`path-too-long`、`io`、`error`。

### 2.2 TypeScript

- `device-tools/src/index.ts`：只新增工具 `plugin_install_local({path, name?})`，
  走 `plugin.install.local` RPC；`deviceOutput('plugin.install.local', true, maxResultBytes)`；
  加入 `SENSITIVE_CALLS` 审批提示。描述明确写“需要重载页面才生效”。
  **未修改 dev_run 或其它工具**。
- `webworker-runtime/src/client/android-context.ts`：新增 `SELF-AUTHORED PLUGINS` 段，
  告诉模型可以 write/dev_run 写 `/dsh/workspace/plugins/<name>/` 后用
  `plugin_install_local` 安装，必须重载；并说明 `__DSH_BOOT__.entries` 只列客户端 bundle，
  host-only 插件要看自身控制台输出或 UI。

### 2.3 激活方式评估

`worker-host.ts` 的 overlay 只在 `createWorkerHost().start()` 内读取并应用；
`WorkerHost` 对外只有 `handleMessage/start/stop/flush`，**没有暴露运行时挂载 overlay 的入口**。
在不改 `worker-host.ts`（不在独占范围）且不重建 assets（主 agent 统一构建）的前提下，
动态挂载不可验证。因此采用可靠方案：安装返回 `restartRequired:true`，并暴露
`plugin.reload` RPC（由 DesktopBridge 在 WebView 主线程调用 `reload()`）。
重载后 `preview.ts` 自带新 overlay，Worker 启动即挂载。

## 3. 编译与静态检查

```
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-25.0.3.9-hotspot'
$env:ANDROID_USER_HOME='D:\dsh plus\android\.android-user-home'
gradle assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
=> BUILD SUCCESSFUL in 35s
APK: app-debug.apk 97,835,944 bytes
adb install -r ... => Success

pnpm exec tsc --noEmit -p packages/experimental/device-tools/tsconfig.json       => EXIT 0
pnpm exec tsc --noEmit -p packages/experimental/webworker-runtime/tsconfig.json  => EXIT 0
```

未运行 `build-dsha.ps1`（assets 由主 agent 统一重建）。

## 4. 真机证据

### 4.1 成功路径

1. 在工作区写入最小插件（adb push，等价于 AI 用 write/device_fs_write 写入）：
   `/storage/emulated/0/aaaaa/plugins/ai-local-probe/{package.json,client.js,cordis.patch.yml}`。
   `client.js` 导出 `apply(ctx)`，打印 `[ai-local-probe] PLUGIN_APPLIED`。
2. CDP 页面上下文 POST `/api/plugin.install.local`：
   `{"path":"/dsh/workspace/plugins/ai-local-probe"}` → HTTP 200，
   `result.ok=true`、`activated=false`、`id=local-ai-local-probe-1.0.0`、
   `adaptation.overlayBytes=484`、`files=4`、`restartRequired=true`。
3. `GET /api/plugin-overlays` →
   `["http://127.0.0.1:3080/api/plugin-overlay?name=local-ai-local-probe-1.0.0"]`。
4. 下载并解包 overlay：
   ```
   home/cordis.patch.yml
   node_modules/ai-local-probe/client.js
   node_modules/ai-local-probe/cordis.patch.yml
   node_modules/ai-local-probe/package.json
   ```
   patch 内容（修复后）：
   ```
   - id: session-persistence-jsonl
     config:
       root: !!js dshHomePath('sessions')
       compression: none
   - insert:
       - id: ai-local-probe
         name: ai-local-probe
   ```
5. CDP 设 `window.__RELOAD_MARKER__='before'`，POST `/api/plugin.reload` →
   `{"ok":true,"restartRequired":true,"reloadTriggered":true}`；
   之后 marker 消失（页面确实重载）。Worker 控制台出现：
   ```
   [ai-local-probe] PLUGIN_APPLIED
   webworker host: tree active (modules=959, data overlays=3, ...)
   ```
   `modules` 由 958 增至 959，`data overlays` 为 3（基线 + fixture + 本插件），
   插件 `apply()` 真正执行。**这是激活的可靠证据**。
   说明：`window.__DSH_BOOT__.entries` 仍为 76 项且不含 `ai-local-probe`，因为它投影的是
   客户端 bundle 图，host-only 插件不会出现在该列表；不能用它否定控制台证据。
6. 工作区进度日志 `.dsh-plugin-install/<safe>/progress.md` 逐行记录读取文件数、适配检查、
   overlay 注册、激活待重载结论；相对路径 `plugins/ai-local-probe` 安装同样返回 ok。

### 4.2 失败路径（均如实失败）

| 用例 | 输入 | 结果 |
|---|---|---|
| 原生模块 | `/dsh/workspace/plugins/bad-native`（含 `native.node`） | `ok=false`, `error.code=unsupported`, “插件包含原生二进制模块 native.node（.node），WebView Worker 无法装载” |
| 越界路径 | `/storage/emulated/0/outside-plugin` | `ok=false`, `error.code=path-outside-workspace`, “路径越出 SAF 工作区” |
| 损坏 manifest | `/dsh/workspace/plugins/bad-json`（非法 JSON） | `ok=false`, `error.code=invalid-manifest`, “package.json 不是合法 JSON：Expected ':' after this ...” |

## 5. 限制（必须如实说明）

1. **必须重载页面才生效**。Kotlin 侧只生成/注册 overlay，`activated` 恒为 `false`；
   没有运行时动态挂载 Worker overlay 的通道。可用 `plugin.reload` RPC 或手动重载；
   重载后请按插件自身日志 / UI 验证。
2. `window.__DSH_BOOT__.entries` 只列客户端 bundle，host-only 插件不会出现在里面；
   报告与提示已改为以控制台/UI 为准。
3. 无依赖闭包：不运行 pnpm，插件 `require` 的包必须已在基线镜像中；否则重载后由 Worker 报解析失败。
4. ESM 降级只覆盖常见静态写法；`export *`、列首顶层 await 被拒绝（函数体内的 await 不再误判）；
   非字面量动态 `import(specifier)` 原样保留（可选依赖在函数体内、外层有 catch，装载期不执行）；
   `import.meta` 降级为 Worker 包装器提供的 `__dsh$meta`。`.ts/.tsx` / `.mjs/.cjs` 源被跳过，
   需先产出 `*.js`。
5. patch 信息有损：只保留 `- id:` / `name:` 标量行；嵌套 `config` 块与 `!!js` 条件不保留。
6. 目录总量 32MB、单文件 16MB（原 4MB/2MB 放不下真实插件）；只统计真正进入 overlay 的条目，
   隐藏项与 `node_modules` 子目录跳过。
7. SAF URI（`content://`）工作区不支持直接 File 读取；必须选择文件型目录。
8. 新装 overlay 的 id 由包名+版本决定，重复安装覆盖同一份 overlay；如需撤销要移除 overlay 并重载。
9. `plugin_install_local` 与更新后的 android-context **尚未进入已构建 assets**（按约定未运行
   `build-dsha.ps1`）；本轮只完成源码与 `tsc --noEmit` 验证，模型工具在真机可见需主 agent 重建 assets。
10. 修改 `buildHomePatch()` 的 `- insert:` 格式同时影响 npm 安装路径；这是对既有缺陷的修正，
    并非只作用于本地工作区路径。

## 6. 现场清理

验证完成后已通过 `plugin.overlay.remove` 移除测试 overlay
（`/api/plugin-overlays` 回到 `[]`），并删除工作区内三个测试插件目录与临时归档；
`.dsh-plugin-install/<safe>/progress.md` 进度日志保留作为证据。

## 7. WorkBuddy 插件兼容验收（2026-11-28）

目标：用户指定的 GitHub 插件 `https://github.com/dingminhua/dsh-connect-workbuddy.git`
必须能用 `plugin_install_local` / `plugin.install.local` 装上，而不是在兼容检查里被拒。

### 7.1 插件结构与命中点

克隆版本 `5.34.0`，本地 `pnpm install --ignore-scripts && pnpm run build` 产出：
`lib/index.js`（857KB ESM，主入口）、`lib/host-heartbeat-*.js`（562KB ESM）、
`lib/client.js`（972KB 已是 CJS）、`lib/bin.js`（CLI，顶层 await）、
`native/turing-sdk/{README.md,worker.cjs}`（**没有 .node 二进制**）、
`locale/*.json`、`cordis.patch.yml`（`- insert:` 单行）、`package.json`。
`node:` 用法：`fs` / `path` / `os` / `crypto` / `child_process` / `url` / `stream` /
`http` / `net`；`process.versions.electron` 只用于环境探测。

修复前会被拒的原因（全部在 `PluginAutoAdapter.kt`）：

1. `workerBuiltins` 缺 `http` / `net`，而 Worker 已有对应 mock 内建；
2. `electronUse` 把 `process.versions.electron` 当作 Electron 依赖；
3. `lowerEsm` 的顶层 await 正则允许前导空白，把函数体里的 `await` 误判为顶层；
4. `lowerEsm` 对非字面量 `import(specifier)` 直接 fail（可选依赖加载器，外层有 catch）；
5. `import.meta.url` / `import.meta.resolve` 在 CJS 包装器里是语法错误；
6. 导出别名 `export { X as in }` 被回写成 `exports.in = in`，产生 `SyntaxError`；
7. 工作区 4MB/2MB 上限把被跳过的 TS 源和文档也计入，真实仓库 17MB 直接超限；
8. `lib/bin.js` 的顶层 await 若进入 overlay 会让 `require` 失败。

### 7.2 本轮最小兼容改动（仅 `PluginAutoAdapter.kt`）

| 改动 | 说明 |
|---|---|
| `workerBuiltins` 加入 `http` / `net` | Worker 的 `node/http`、`node/net` 为可装载的降级 mock；loopback 失败由插件自己 catch，不应拒绝安装。 |
| `electronUse` 只保留真正的 `require('electron')` / `from 'electron'` | 运行期探测 `process.versions.electron` 放行。 |
| `lowerEsm` 顶层 await 收紧到列首；非字面量动态 import 原样保留；`import.meta` → `__dsh$meta` | 对齐 Worker 包装器参数（`WRAPPER_PARAMS` 已包含 `__dsh$meta`）。 |
| 导出别名的二次回写移除 | 只在 `export { local as exported }` 处赋值一次，修掉 `exports.in = in`。 |
| `keepFile` / `keepWorkspaceFile` 跳过 `bin.js` / `lib/bin.js` | CLI 入口不是 Cordis 插件装载路径。 |
| 工作区上限 4MB→32MB、2MB→16MB，且只统计真正入 overlay 的条目 | 真实插件 `lib` 单文件接近 1MB、文档/CHANGELOG 数 MB。 |
| 新增 `collectCompatWarnings()` | `native/` 只有文档/子进程脚本时只警告、不拒绝；peer 依赖 `@deepseek-ai/dsh-host-webserver` 提示 node:http 降级。真正的 `.node/.so/.dll/.dylib` 仍硬拒。 |

未改 `webworker-runtime/src/node/**`、preset、`attachment-local`、`device-tools`。

### 7.3 真机结果（设备 20042969）

1. 把插件仓库（排除 `.git` / `node_modules`，17,011,645 字节）推送到
   `/storage/emulated/0/aaaaa/plugins/dsh-connect-workbuddy`；`assembleDebug` 后覆盖安装 APK。
2. CDP 页面调用 `plugin.install.local` → `ok=true`：
   `id=local-dsh-connect-workbuddy-5.34.0`、`overlayBytes=4,918,589`、`files=100`、
   `loweredFiles=[lib/host-heartbeat-DZx7qs7D.js, lib/index.js]`、
   `patchRows=[{id:"dsh-connect-workbuddy",name:"dsh-connect-workbuddy"}]`，
   `adaptation.warnings` 含 native/ 与 host-webserver 两条降级提示；
   `/api/plugin-overlays` 出现对应 URL。进度日志显示真正入包 99 个文件 / 8,402,812 字节
   （远超旧 4MB 上限），`lib/index.js` 与 `lib/host-heartbeat-*.js` 完成 ESM 降级。
3. `plugin.reload` → `ok=true`、`reloadTriggered=true`。重载后 Worker 日志：
   ```
   dsh-connect-workbuddy: dsh-connect-workbuddy: load probe unavailable while re-applying the selection;
     the roster keeps no load levels {}
   webworker host: tree active (modules=960, data overlays=3, ...)
   ```
   （安装前 `modules=958, data overlays=2`）。插件 `apply()` 真正执行、模块挂载成功；
   **没有该插件的 import/apply 致命错误**。
4. `session.modelCatalog` 未出现 WorkBuddy provider——本机没有 WorkBuddy 桌面端登录态，
   loopback/host-webserver 在 Worker 中是降级实现，符合预期；provider 服务是否真正可用
   取决于其它 agent 的 Windows 兼容层，不属于本兼容层验收范围。
5. ~~控制台另有 `dsh-client-modules/client.js ... HTTP 401` 错误，是既有的客户端 bundle
   代理问题，与本插件安装无关。~~ **此判断已被推翻**：该 401 正是本插件安装后重载/
   重启必现的故障，根因与修复见 §8。

验证脚本：`_tools/workbuddy_install_verify.js`、`_tools/workbuddy_reload.js`、
`_tools/workbuddy_provider_probe.js`。该插件 overlay 目前保留在设备上作为证据；
如需撤销：`plugin.overlay.remove({id:'local-dsh-connect-workbuddy-5.34.0'})` 后重载。

## 8. 重启不锁死验收（2026-11-28，WorkBuddy 401）

### 8.1 根因（机制级）

`web-preview tunnel: bundle plugins/??@deepseek-ai/dsh-client-modules/client.js&rev=... failed
with HTTP 401` 的响应体 `{"error":{"message":"missing or invalid Authorization bearer",
"type":"unauthorized","code":"unauthorized"}}` **来自 WorkBuddy 自己的 loopback shim**，
不是远程 gateway：

- `lib/index.js` 中 `createWorkBuddyShim()` 调用 `createServer((req, res) => handle(req, res))`，
  `handle()` 对没有 `Authorization: Bearer` 的请求返回上述 401；
- Android preview 的 Worker 把 `node:http` mock 实现为**单一全局 request listener**
  （`worker-*.js` 中 `createServer$3`：`captured = listener`），隧道的非 `/api/` 请求
  （包括 `/plugins/...` 客户端 bundle）全部交给这个 listener；
- 插件在宿主 webServer 之后调用 `createServer(listener)`，**覆盖宿主路由表**。于是下一次
  启动/重载时 bundle 请求落到插件 shim，401 使 `WebBoot.run()` 抛错，启动页永久显示
  `Failed to load plugins`。`/api/*` 有 401/403 回退到 direct lane，所以 RPC 仍正常，
  问题只在 bundle 上暴露。

反证实验：手工把 overlay 里 `lib/index.js` 的 `createServer((req,res)=>{...})` 改成
`createServer()` 后重载，bundle 从 401 变成 404/正常，页面与插件都正常。

### 8.2 修复（仅 `PluginAutoAdapter.kt` / `PluginOverlayStore.kt` 的 plugin 逻辑）

新增 `protectWorkerWebServerRoutes()` / `guardWorkerWebServerRoutes()`：生成 overlay 时
扫描每个 `.js`，把 `createServer(<函数 listener>)` 的 listener 参数摘掉（保留
`createServer()` 与插件其余逻辑），使宿主 webServer 路由表不被插件覆盖。带括号/字符串/
注释状态机，只改真正的函数实参；该处理不向安装结果或进度日志添加额外提示。npm 路径、
本地工作区路径与 URL overlay 路径均生效。

### 8.3 验收步骤与证据（设备 20042969）

1. `gradle assembleDebug --offline --no-configuration-cache --no-daemon
   -x :app:checkDebugAarMetadata` → `BUILD SUCCESSFUL`（`_build_plugin_route_guard.log`），
   `adb install -r` 覆盖安装。
2. 清除旧 overlay：`plugin.overlay.removeAll`，确认 `/api/plugin-overlays` 为 `[]`。
3. CDP 调 `plugin.install.local` 安装 WorkBuddy：`ok=true`、
   `id=local-dsh-connect-workbuddy-5.34.0`；安装结果不含任何路由保护相关提示字段。
4. `plugin.reload`（`_tools/workbuddy_reload.js`）→ `reloadTriggered=true`；控制台出现
   `[dsh-connect-workbuddy] registered 7 slots ...`（插件 `apply()` 真正执行）、
   `webworker host: tree active (modules=960, data overlays=3, ...)`；**无 bundle 401**。
5. **重启 App**（`adb shell am force-stop ai.deepseek.dsh.android` + `monkey` 启动）后：
   `wb_state.js` 显示 `failedPlugins=false`、`boot=true`、`entriesCount=77`
   （干净态 76），`workbuddyEntry` 含 `dsh-connect-workbuddy`，overlay URL 仍在；
   `plugin_lock_probe.js`（`[role="textbox"]`，与用户口径一致）显示 `textboxes=1`；
   控制台仍有 `registered 7 slots` 与 `tree active`，无 `Failed to load plugins`、
   无 `bundle ... HTTP 401`。

证据文件：`_tools/clean_reload.json`、`_tools/clean_restart_state.json`、
`_tools/clean_textbox_probe.json`、`android/_build_plugin_route_guard_clean.log`。
`_tools/run_cdp.ps1` 在设备掉线时自动重建 9222 forward。

### 8.4 仍不具备的能力（不伪造）

- WorkBuddy 的 loopback shim / provider 服务在 Android Worker 中不可用（无真实 socket），
  插件仍可激活并注册设置面板/胶囊槽位，但不会真正接入 WorkBuddy 桌面登录态。
- 该保护只作用于本适配器生成/注册的 overlay；VFS 基线镜像中的模块不在改写范围内。
