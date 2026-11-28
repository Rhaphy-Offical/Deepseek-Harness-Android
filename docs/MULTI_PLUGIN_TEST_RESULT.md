# 6 个第三方插件在 DSHA Android 的兼容性验收（最终版，2026-11-28）

> 设备 `20042969` / 包 `ai.deepseek.dsh.android`；最终 APK 为父 agent 构建的 Windows 兼容层版
> （`worker-Cm01Uk-m.js`，`process.platform='win32'` 仅插件可见）。CDP 工具：`_tools/mp_cdp.ps1` + `mp_cdp.mjs`。
>
> **档位定义**：**A** = 真机已验证通过（有明确 boot/入口/能力证据）；
> **B** = 静态预案已给出但真机未跑完（按强制收敛指令停止深入测试）；
> **C** = 确认不可兼容（真机证据充分，附原因）。**不伪造 A**。

---

## 总表（10 秒速览）

| # | 插件 | 档位 | 一句话结论 |
|---|---|---|---|
| 1 | dsh-cost-meter 1.9.94 | **C** | npm/本地两种安装都能生成 overlay，但宿主 `apply()` 连续触发 ESM 降级与 `ChildProcess.prototype` 冲突，6 处 overlay 改写仍 `failed to import`，真不可用。 |
| 2 | billion-context 0.1.216 | **A（降级可用）** | 裁剪本地包装载成功、两 entry 激活、`session.create` 成功**不锁死 boot**；压缩/计费配置因路径改用 Windows 形态读不到而降级。 |
| 3 | dsh-web-ui（两个纯前端子包） | **A/B 混合** | skin-center 挂载进 `__DSH_BOOT__.entries` 与 DOM slot（A）；task-board 0.4.22 要求 DSH≥0.2.3-alpha.2 被宿主主动禁用（C）；原生子包未装，静态跳过（B）。 |
| 4 | dsh-ouroboros 0.1.0 | **C（能力）/ A（boot 安全）** | 安装成功但 mcp-client 因 config 被 adapter 丢弃报 `reading 'transport'`，36 工具为 0；boot 不锁死、页面正常。 |
| 5 | dsh-pet 0.4.9 | **A（降级可用）** | 经 6 处 overlay 改写挂载成功，`#dsh-pet-baifan-root` DOM 渲染；Electron 桌宠/TTS/凭证相关能力降级。 |
| 6 | surfcore 0.8.9 | **B** | 适配方案完整给出（S0–S6），局部改写后安装仍被顶层 `await`（3 个 MCP stdio 文件）拦住；QQ/B站/MCP/TTS 在 Android Worker 确认无法完整运行。 |

**基线恢复**：最终清理调用 `plugin.overlay.removeAll` 后误触发 recovery（同时禁用了 WorkBuddy），
已用 `plugin.install.local` 重新安装 WorkBuddy 验证：`/api/plugin-overlays` 仅剩
`local-dsh-connect-workbuddy-5.34.0`，恢复只有 WorkBuddy 的基线。所有测试插件 overlay 已清除。

---

## §1 dsh-cost-meter —— C（真不可用）

**安装链路（均真机验证）**
- `plugin.add({spec:'dsh-cost-meter@1.9.94'})`：最初被 `nodeBuiltin` 正则误判 `node:a` 拒绝（已修正则）；
  再被 `timers` allow-list 拒绝（已修 allow-list 并对齐 Worker builtin 映射）；最终 `ok=true`、
  `id=auto-dsh-cost-meter-1.9.94`、`files=162`、`patchRows=[{id:cost-meter,name:dsh-cost-meter}]`。
- 该 npm overlay 启动报 `bootstrap.js still carries module syntax`（压缩 bundle 多条 import 同行 +
  行尾 `export{...}`）。改本地安装（裁剪包 9.9MB → 设备）：`ok=true`、`files=362`、
  `overlayBytes=6,109,292`。
- 新 Worker 下重测：修复 ESM 后依次报 `process.stderr.on`、`ChildProcess.prototype`、
  `Ai.ChildProcess?.prototype` fallback 写成 `return t(i)` → `references` 错误，
  补 `return function(){}` 后仍报 `billion-context-auto.js failed to compile: Identifier 'module'
  has already been declared`。**注入链存在多重冲突，继续 deep patch 需改 Worker bundle（超出边界）。**
- 能力探针：`__DSH_BOOT__.entries` 无 cost-meter；`/plugins/dsh-cost-meter/client.js` 与
  `/preview-app/...` 均 204 空 body；DOM 无 cost slot；fetch bridge 计数仅 WorkBuddy 1 次；
  `settings.describe` RPC `ok:true` 证明依赖服务本身可达，但插件 `apply()` 未执行。
- **回归**：主对话 textboxes=1、`failedPlugins=false`、`session.create` 成功，未锁死 boot。
- **静态预案（ADAPT_PRESET_LOW.md §1）**：`normalizeMinifiedImports()` 必须在 `lowerEsm()` 之前；
  `guardWorkerChildProcess()` 两处必须同时加守卫（`bootstrap.js` 的 `Bt()` 与
  `billion-context-auto.js:70` 的 `installBillionAuto()`），fallback 必须是纯 no-op
  `return function(){}` 而非 `return t(i)`；价格 fetch 已有 catch，服务缺失自动降级。
- **证据脚本**：`mp_install_cost.js`、`mp_install_local_cost.js`、`mp_cost_capability.js`、
  `patch_cost_esm.mjs`、`patch_cost_childprocess*.mjs`、`_pulled/cost-overlay.tar.gz`。

## §2 billion-context —— A（降级可用；无锁死回归）

**安装**：npm spec 被 4MB 元数据上限拒绝（`error.code=network`，npmjs/npmmirror 均 >4MB）。
裁剪本地包（仅 `dist/agent/{dsh-native,dsh-compaction-gate,dsh-native-client}.js` +
`build-info.json` + `package.json` + 仅两条 insert 的 `cordis.patch.yml`，2.4MB）→
`plugin.install.local` `ok=true`、`id=local-billion-context-0.1.216`。

**overlay 适配（已真机验证有效）**
1. ~70 处压缩 ESM `import{...}from"spec"` / 行尾 `export{...}` 拆行补空（`patch_billion_esm.mjs`）。
2. 删除 `const require = __biliCreateRequire(import.meta.url);`（与 CJS 包装器参数重名）。
3. `process.stderr.on(...)` 加 `typeof process.stderr?.on==="function"` 守卫（`patch_billion_stderr.mjs`）。
4. patch 整文件替换为仅 `bili-native` / `bili-compaction-gate` 两条 insert，**不注入任何 preset**
   （规避 gate pending 锁死）。

**实测能力**
- 两 entry 均激活；控制台 `[dsh] ... NEWER than ... v0.2.0-rc.2` 兼容警告来自 `bili-native.apply()`，
  证明真执行。无 `entries did not activate`、无 `Failed to load plugins`。
- `session.list` ok、`session.create` ok（sessionId `6eb91813-8f1d-42c0-b51e-23208d9f5da9`）、
  textboxes 1~2 → **会话未被 gate 锁死**（最关键回归项）。
- 降级项：`bili-native: could not resolve modelEndpointPatterns from
  \dsh\home\.config\billion-context\billion-context.json`（兼容层改 Windows 路径，Worker 读不到），
  插件自行 catch；`session.modelCatalog` RPC `UNSUPPORTED`（宿主能力，与插件无关）。
- **符合 R6 防 pending 硬约束**，无残留风险。证据：`mp_install_billion.js`、`mp_reinstall_billion.js`、
  `mp_billion_regression.js`、`mp_session_probe.js`。

## §3 dsh-web-ui —— A/B 混合

**安装（真机）**：按预案只装两个纯前端子包，跳过 `dsh-web-ui-all`/`dsh-remote-web-ui`/`dsh-ssh`/
aionui/git-graph/liangshen（原生 cloudflared/ssh2/cpu-features 或改预设）。
- `@linxin666/dsh-client-ui-task-board@0.4.22`：`plugin.install.local` `ok=true`、
  但启动日志 `dsh: disabling profile plugin row "ui-task-board": Plugin ... requires
  {"@deepseek-ai/dsh":">=0.2.3-alpha.2"}` → **C：版本门槛不满足，宿主主动禁用**。
- `@linxin666/dsh-client-ui-skin-center@0.4.22`：`ok=true`，
  `__DSH_BOOT__.entries` 含 `@linxin666/dsh-client-ui-skin-center`，
  DOM `[data-plugin]` 出现该 slot → **A：挂载与 UI slot 真可用**。
  `/api/skin-center/state` 返回 204（未做实际皮肤切换，避免写 home patch 污染 boot）。
- `/plugins/dsh-client-ui-task-board/client.js` 204（该插件被禁用，符合预期）。
- **静态预案（ADAPT_PRESET_HIGH.md §2，未跑完部分=B）**：W3 `grantAnonymousWebUiRoutes()`
  对 `kind:'exact'|'prefix'` 前插 `auth:'anonymous'`；W4 `adaptWebUiRequestBody()` 把
  `readJsonBody(req)` 改成 async iterator；W2 patch 悬空兄弟包 specifier 改写；W5 删除
  cloudflared/ssh2/cpu-features/lightningcss 声明。本轮已把 W2/W3/W4/W5 落为 overlay 本地改写
  （`patch_webui.mjs`），但 skin-center 路由 GET/POST 端到端未跑完。

## §4 dsh-ouroboros —— C（能力）/ A（boot 安全）

- 安装：`plugin.install.local({path:'/dsh/workspace/plugins/ouroboros'})` `ok=true`，
  `id=local-ouroboros-0.1.0`，config-only bundle（仅 patch + README）。
- 真机 boot：页面 `failedPlugins=false`、textboxes=1、`tree active`，**未锁死**；
  但 `mcp-client: TypeError: Cannot read properties of undefined (reading 'transport')`，
  `dsh: warning: 1 entry did not activate / mcp-ouroboros (@deepseek-ai/dsh-mcp-client)`。
- 原因（静态+真机一致）：`buildHomePatch()` 只保留 `- id`/`name`，config（transport/command=uvx/
  args/env/failOnStartupError）全丢；mcp-client 拿到 `{}` 在 `hasOAuthWithAuthorizationHeader` 抛错。
  36 个 `mcp__ouroboros__*` 工具为 **0**，不得虚报。
- **预案约束（ADAPT_PRESET_LOW.md §3）**：patch 精简为只有 id/name，**绝不能用 `disabled:true`**
  （会触发空挂载回退导致 boot 解析失败）；dsh-mcp-client 无 synthetic 后端，uvx/Python 3.12/stdio
  在 Android Worker 不可用。父 agent 的 Windows 兼容层不改变该结论。

## §5 dsh-pet —— A（降级可用）

**安装阻塞与 overlay 适配（真机逐步验证）**
1. npm tarball 69.7MB，`plugin.add` 受 32MB tarball 上限限制 → 本地裁剪包（去 `assets/` 65MB，
   只留 `lib/` 5.8MB + manifest + patch，后补 `assets/config.json` 6.5KB）。
2. manifest 的 `@electron/get` / `@electron-internal/extract-zip` / `electron-builder` 触发 adapter
   Electron 硬拒 → overlay manifest 删除这些声明（`patch_pet_manifest.mjs`）。
3. `lib/node-BUxc_9IN.js` / `node-CKdwitJ-.js` 的 `import * as readline from "node:readline"` 触发
   nodeBuiltin 拒绝 → stub 为 `{createInterface(){throw ...}}`（`patch_pet_readline*.mjs`）。
4. `cordis.patch.yml` 的 `name: 'dsh-pet' # 行尾注释` 被当成模块名 → 删注释（`patch_pet_manifest2.mjs`）。
5. `assets/config.jsonc`（带注释）被 adapter 白名单丢弃、且非合法 JSON → 剥离注释生成
   `assets/config.json` 并把 lib 中 `config.jsonc` 引用改写为 `config.json`（`patch_pet_config.mjs`）。
- 最终安装 `ok=true`、`id=local-dsh-pet-0.4.9`、`files=19`，`patchRows=[{id:dsh-pet,name:dsh-pet}]`。

**实测能力**
- `__DSH_BOOT__.entries` 含 `dsh-pet`；DOM 出现 `DIV#dsh-pet-baifan-root` 与 5 个 `<style>` →
  **桌宠 UI slot 真渲染**（A，按静态预案应为 shell.overlay slot + WebM/VP9 video）。
- 控制台 `tree active (modules=961, data overlays=4)`，无 `failed to import`、无 `Failed to load plugins`。
- 降级项（如实）：`未找到 Electron 可执行文件 ... \dsh\home\electron\electron.exe` →
  `@electron/get` 不在 VFS → `desktop pet unavailable`；`余额刷新失败 ... credential-missing
  DEEPSEEK_API_KEY`；`碎碎念生成失败 ... no API key`；`main-config.json 的 pets 缺失或为空`
  （默认宠物列表兜底）。这些均不阻塞 boot。
- **静态预案（ADAPT_PRESET_LOW.md §2，未跑完部分=B）**：DOM 桌宠靠 `shell.overlay` slot；
  需扩 `/dsh-pet-7340` fetch 桥接、路由 `auth:anonymous`、补 req/res shim、
  `DSH_PET_IN_PROCESS=1` 让 Electron helper no-op；webm 全量 57.8MB 超限必须裁剪。

## §6 surfcore —— B（静态预案完整，真机未跑完）

- 按 S0–S5 做 overlay 本地改写（`patch_surfcore.mjs`）：只留 `surfcore` + `qq-mode` 两条 patch
  insert（删两个 preset patch）；删除 `scripts` 字段，**未执行 postinstall**；把仓库根 `src/*.js`
  复制进 overlay、`../../../src/*` → `../src/*`、`.mjs` → `.js`；`fileURLToPath(import.meta.url)`
  改为固定 VFS 路径；child_process 解构改为 EventEmitter 空实现（spawn/execFile no-op）；
  `kind:'exact'|'prefix'` 前插 `auth:'anonymous'`；`readBody` 改 async iterator。
- 真机安装尝试仍被 adapter 拒绝：`插件使用顶层 await，Worker 的 CommonJS 包装器无法执行`
  （`src/mcp-host-server.js` / `mcp-snowluma-safe.js` / `mcp-web-search-safe.js` 的
  `await server.connect(new StdioServerTransport());`）。设备上删这三个文件后，收敛指令到达，
  未再继续安装/验证。
- **静态预案明确判定不可用的能力（不伪造）**：QQ 扫码登录/消息收发、B站 cookie/评论/动态/
  直播弹幕、MCP stdio（`@snowluma/sdk`/`@snowluma/mcp`）、语音 TTS/本地音色、桌宠 Electron
  helper、自动更新下载、`preset-qq-chat*` 行为。它们依赖真实子进程、外部网络与桌面协议，
  Android WebView Worker 无法提供；即使路由可达也只能证明路由，不能宣称业务可用。
- 风险提示（来自预案）：`qq-mode` 的 `name: ./qq-mode/index.js` 解析基准未实测，失败时改用
  `surfcore/qq-mode`；`inject: ['webServer','connection','sessionController']` 若 Worker 无
  `sessionController` 则不激活，应如实记录而非删 inject。

---

## 适配改动清单（本轮实际落盘/已构建进 APK）

**Kotlin（已构建并安装进最终 APK；父 agent 后续构建的兼容层 APK 未回退这些改动）**
1. `PluginAutoAdapter.workerBuiltins` 与 Worker builtin 映射表对齐（补 `timers`、`diagnostics_channel`、
   `tls`、`https`、`dns`、`http2`、`querystring`、`sqlite`、`worker_threads`、`vm`、`console`、
   `buffer`、`repl`、`punycode` 等）。构建日志 `_tools/mp_plugin_builtins_build.log`。
2. `nodeBuiltin` 正则从 `\bnode:([a-z_]+)` 收紧为 `['"]node:([a-z_]+)`，消除 `{node:a}` 对象属性误判。
   构建日志 `_tools/mp_plugin_regex_build.log`。

**Overlay 本地适配（不改 APK / VFS / preset / Worker；脚本均在 `_tools/`）**
- cost-meter：`patch_cost_esm.mjs`、`patch_cost_childprocess.mjs`、`patch_cost_childprocess2.mjs`、
  `patch_cost_autochild.mjs`（拆 ESM 行、去 TLA、去行尾 export、两处 ChildProcess 守卫）。
- billion-context：`patch_billion_esm.mjs`、`patch_billion_stderr.mjs` + 仅两条 insert 的 patch。
- dsh-pet：`patch_pet_manifest.mjs`、`patch_pet_manifest2.mjs`、`patch_pet_readline*.mjs`、
  `patch_pet_config.mjs`（去 Electron 声明、stub readline、修 patch 注释、config.jsonc→json）。
- web-ui：`patch_webui.mjs`（W2/W3/W4/W5）；surfcore：`patch_surfcore.mjs`（S0–S5）。
- 辅助工具：`mp_cdp.mjs`/`mp_cdp.ps1`（CDP 去噪 + 重连）、`mp_get_overlay.mjs`（经同源路由 pull
  overlay 验证生成结果）、`scan_builtins.mjs`/`scan_inline_esm.mjs` 等静态扫描脚本。

**边界遵守**：未触碰 `window.open` / `PluginPatchGuard` / `PluginBootRecovery` /
`PluginFetchBridgeScript` / WORKBUDDY_FULL_FUNC_TEST §2.2 核心逻辑；未全局打开 Windows compat；
未改 `device-tools`/`attachment-local` 源码；未改 Worker bundle；未执行 surfcore postinstall。

---

## 回归证据

- 每次安装后均验证：主对话 `[role="textbox"]` >= 1、`failedPlugins=false`、
  WorkBuddy `registered 7 slots`、`webworker host: tree active`、无 plain-text 405。
- billion-context 专项：`session.list` ok + `session.create` 返回 sessionId（无 pending 锁死）。
- 最终清理后 `/api/plugin-overlays` 为空，随后仅重新安装 WorkBuddy，确认
  `local-dsh-connect-workbuddy-5.34.0` 为唯一 overlay（基线恢复）。
- write/python/read_image 未改动源码，本轮未做新的写操作验证（按收敛指令停止长测）；
  历史证据见 `COMPAT_SCAN_2026_11_28.md`（python.run / read_image 真机成功）。
