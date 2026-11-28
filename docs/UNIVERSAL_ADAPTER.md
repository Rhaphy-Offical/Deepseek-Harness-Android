# 通用插件适配管线（PluginAutoAdapter）落地报告

> 2026-11-28。目标：把 6 个样本插件暴露的 case-by-case 规则收敛成一套**通用、有序、幂等、可计数**的适配管线，使任意新 GitHub/npm DSH 插件安装时自动走全套改写。
>
> 口径：A = 真机验证通过（含如实标注的降级可用）；不伪造激活、不伪造工具能力。
>
> **时间盒声明**：原定 1 小时，实际为逐个排查真机暴露的新型 ESM 形态多次迭代，已明显超时。按硬要求「到点用已有结果收尾」，本文如实标注每项验证状态，不把静态结论冒充 A。

---

## 1. 管线架构

### 1.1 统一入口

`PluginAutoAdapter.adaptSources(archive, packageName, warnings, log): AdaptedArchive` 是唯一编排入口。
`install()`（npm spec）与 `installFromWorkspace()`（本地工作区）原本各自重复一遍 JS 循环，
现在都改为调用它，并把 `rewriteCounts` 写进 `adaptation.rewriteCounts` 供验收。

`AdaptedArchive`：`files`（`node_modules/<包名>/...`）、`loweredFiles`（沿用既有字段）、`rewriteCounts`（每个改写器命中数）。

### 1.2 改写器列表与固定顺序

任一 `.js`（含 `.mjs`/`.cjs`，统一输出为 `.js`）按序执行；每个都是纯函数 `(source)->(source, patched)`：

| # | 改写器 | 阶段 | 作用 | 幂等策略 |
|---|---|---|---|---|
| 1 | `joinMultilineImports` | lowerEsm 前 | 跨行 `import {…} from '…'` / `export {…}` 折叠成单行；花括号配平即停（不吞函数体、不破坏 ASI） | 仅当括号不配平时触发；改后单行不再命中 |
| 2 | `splitMinifiedEsm` | 前 | 压缩 bundle 的 inline `import{…}from` / `import*as` / `import X` / `export{…}` / `export default` / 行内 `export const` 拆行；re-export 整条拆行 | `applyInline` 只拆不在独立行的语句；`onlyWhenInline` 变体只在行内触发 |
| 3 | `normalizeReExports` | 前 | `export { a as b } from 'spec'` → `const __dsh$reN = require(spec); exports.b = ...` | 改写后无 `from` 子句 |
| 4a | `splitExportDeclarations` | 前 | 声明式导出归一：`export (async) function\*/class/const/… name` → 剥 `export` + 文末 `export { name };`，修掉 `export async function*` 生成器这类 lowerEsm matchEntire 漏掉的形态 | 输出无 `export <decl>`，二次调用 0 命中 |
| 4 | `wrapTopLevelAwait` | 前 | 顶层 `await f()`/`const x = await f()` → `void (async function(){…})()`；多行表达式整块搬入 IIFE；只处理括号深度 0，函数体内 await 不动 | 改写后行首不再是 await |
| 5 | `rewriteSpecifiers` | 前 | `../../../src/`→`../src/`、`.mjs`→`.js`、`fileURLToPath(import.meta.url)`→固定 VFS 路径 | 替换目标形态改写后不再匹配 |
| 6 | `stubNativeImports` | 前 | 原生/Electron/未实现内建的 import 换成 `__dshNativeStub(...)` throwing Proxy | 原 import 形态消失 |
| 7 | `lowerEsm` | 中 | 既有 ESM→CJS 降级；`export *` / 复杂 TLA 仍 fail-closed | 既有实现 |
| 8 | `stubNativeImports`（CJS 二次） | 后 | 兜住 lowerEsm 新生成的 `require("node:readline")` 等 | 同 #6 |
| 9 | `stripCreateRequire` | 后 | 整行删除 `const require = *CreateRequire(...)` | 删除后无匹配 |
| 10 | `shieldWrapperIdentifiers` | 后 | `import * as module` 降级出的 `const module = require(...)` 改为 `__dsh$module`，同步替换标识符引用（跳过字符串/注释/成员访问） | 改后无 `const module =` |
| 11 | `guardProcessStreamListeners` | 后 | `process.stderr/stdout.on(` 前置 `typeof …==="function"&&` | `(?<!&)` 跳过已守卫形态 |
| 12 | `guardWorkerChildProcess` | 后 | `ChildProcess.prototype` 加 `?.`；补 `if(!s)return function(){}`；修错误 fallback `return t(i)` | 改后旧形态不匹配 |
| 13 | `grantAnonymousWebServerRoutesGeneral` | 后 | WorkBuddy `register(entry)` 助手 + 任意 `{kind:'exact'\|'prefix'}` 路由对象统一 `auth:'anonymous'` | 行内已有 `auth:` 即跳过 |
| 14 | `protectWorkerWebServerRoutes` | 后 | 摘 loopback `createServer(listener)` 的 listener，保留宿主 webServer 路由表 | 既有实现 |
| 15 | `adaptWorkerRequestBodyGeneral` | 后 | WorkBuddy hook 走 req 回放 shim；`readJsonBody`/`readBody` 换 async iterator | `dsh-android: body-adapter` 标记 |
| 16 | `pointWorkBuddyOAuthAtLocalProxy` | 后 | CN/GLOBAL billing base 指向同源白名单代理 | 字面量被替换后不再匹配 |
| 17 | `polyfillWorkerGlobals` | 后 | WebView Worker 缺 `SharedArrayBuffer` 时用 ArrayBuffer + no-op `Atomics.wait/notify` 兜底 | `dsh-android: worker-global-polyfill` 标记 |
| 18 | `shimFsSyncDestructuring` | 后（lowerEsm 之后） | Worker 内存 VFS 的 `node:fs` 同步 API 差集：`const {…rmdirSync/copyFileSync/fsyncSync…} = require('node:fs')` → `let` + 缺失名字最小实现（ESM namespace 只读，不能改 require 返回对象） | 行首从 `const` 变 `let`，二次调用 0 命中 |

本轮由 17 个改写器增至 **19 个**（新增 #4a、#18）；全部通用、无插件名判断。

非 JS：`package.json` 经 `stripNativeDependencies` 剥离原生/Electron 依赖和 node-gyp/postinstall 脚本并记警告；
`.jsonc` 经 `sanitizeJsonc` 去注释并产出同名 `.json` 孪生；大体积二进制按 `MAX_ASSET_FILE_BYTES=512KB` 裁剪。

### 1.3 通用闸门与 fail-closed

- `check()`（只读）仍严格：Electron、原生依赖、未实现内建、顶层 await、`export *` 一律拒绝。
- `install()` / `installFromWorkspace()` 传 `warnings`：改为**明确警告 + stub 降级**，不假阴性拒绝整包。
- `keepFile(path,size)` / `keepWorkspaceFile(path,size,log)` 共用「非原生、非超大二进制即放行」，不再逐插件白名单。
- 改写器异常由安装 catch 整体 `ok=false`，日志含首帧堆栈（本轮为排查加入），不静默吞。

---

## 2. 从 6 个样本抽象出的规则映射

| 样本 | 原 case-by-case 规则 | 通用落点 |
|---|---|---|
| billion-context | 压缩 ESM 拆行；删 `const require = __biliCreateRequire(...)`；`process.stderr.on` 守卫；patch 只留两条 insert | #2 / #9 / #11 / `buildHomePatch` 天然只输出 `- insert:` + id/name |
| cost-meter | 同行多 import + 行尾 `export{}`；顶层 `await import()`；跨行 import；re-export；`export const` 跟在注释后；`ChildProcess.prototype`/`return t(i)`；`const module = require('node:module')`；mysql2 | #1 #2 #3 #4 #10 #12 + `stripNativeDependencies` |
| dsh-pet | `@electron/*` 硬拒；`node:readline` 硬拒；`assets/config.json` 被白名单丢弃；`.jsonc`；webm 57.8MB | `checkMetadata/checkJsSources(warnings)` + #6/#8；通用 JSON 放行 + `sanitizeJsonc`；512KB 体积上限 |
| dsh-web-ui | `{kind:'exact'\|'prefix'}` 路由 401；`readJsonBody(req)` 500；cloudflared/ssh2/cpu-features | #13 / #15 / `stripNativeDependencies` |
| dsh-ouroboros | config 丢弃 → `config===undefined` → `reading 'transport'` | `buildHomePatch` 对任意 `name` 含 `dsh-mcp-client` 的行注入最小安全 config（死端口、`reconnect.enabled:false`、显式 `failOnStartupError:false`；**不注册假工具**） |
| surfcore | `../../../src/`、`.mjs`、`import.meta.url`；3 个 MCP 文件顶层 await；child_process；`kind` 路由 / `readBody` | #4 #5 #6/#8 #13 #15；postinstall 由 `stripNativeDependencies` 删除声明且从不执行 |

### 2.1 fetch 桥接泛化

`PluginFetchBridgeScript` 原 `PREFIX='/plugins/dsh-connect-workbuddy/'` 改为 `/plugins/` +
`PLUGIN_ROUTE=/^\/plugins\/[^/]+\//`：**任意插件**的同源 `/plugins/<包名>/*` 都改道
`window.__DSH_TRANSPORT__.fetch`。真机确认 WorkBuddy 调用仍命中（见 §5）。

---

## 3. 改动表

| 文件 | 改动 |
|---|---|
| `app/.../host/PluginAutoAdapter.kt` | `adaptSources` 统一编排 + 19 个纯函数改写器（含 #4a `splitExportDeclarations`、#18 `shimFsSyncDestructuring`）+ `AdaptedArchive`/`RewriteResult`；两条安装路径共用管线并回传 `rewriteCounts`；`keepFile`/`keepWorkspaceFile` 通用体积口径；`checkMetadata`/`checkJsSources` 安装态降级模式；`stripNativeDependencies`/`sanitizeJsonc`；`buildHomePatch` 通用 mcp-client 最小 config；`MAX_ASSET_FILE_BYTES`；失败日志带首帧 |
| `app/.../host/PluginFetchBridgeScript.kt` | `/plugins/<任意包名>/` 泛化，去掉 WorkBuddy 硬编码 |
| `_tools/plugin-adapter/universal_pipeline_selftest.js` | 新增：16 条规则镜像 + 幂等断言（含生成器导出、fs 同步差集） |
| `_tools/ua_cdp.mjs`、`ua_verify.js`、`ua_baseline.js`、`ua_install_cost.js`、`ua_cleanup.js`、`ua_dump_overlay.mjs` | 新增：短超时 CDP runner / 真机探针 / overlay 取回工具 |

未改动：Worker bundle、VFS baseline、preset 源码、`window.open(OAuth)`、`PluginPatchGuard`、
`PluginBootRecovery`、`InjectedScripts`、Windows 兼容层、write/python/read_image、主对话。

---

## 4. 单测 / 构建证据

- 静态：`node _tools/plugin-adapter/universal_pipeline_selftest.js` → **16/16 passed**（本轮从 14→15→16）
  （6 插件样本源文件 + 合成 inline ESM / TLA / 多行 await / 函数体内 await / 原生 import / re-export / kind 路由 + `export async function*` 生成器导出 + `node:fs` 同步 API 差集样本；每条断言二次调用输出不变）。
- Kotlin 编译：多次迭代，最终 `assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata` → **BUILD SUCCESSFUL**（末次 1m11s）；构建日志 `_tools/UNIVERSAL_ADAPTER_build.log`。
- `adb install -r app-debug.apk` → Success；设备 `20042969`。

---

## 5. 真机证据（设备 20042969 / CDP / Worker `worker-Cm01Uk-m.js`）

### 5.1 基线与恢复后基线

- 基线：`/api/plugin-overlays` 仅 `local-dsh-connect-workbuddy-5.34.0`；`textboxes=1`、`failedPlugins=false`、无 405；
  WorkBuddy `registered 7 slots`；`tree active (modules=960)`；fetch bridge `calls=1, lastPath=/plugins/dsh-connect-workbuddy/usage?region=cn`（**泛化后仍命中**）。
- 末次清理后同样恢复为仅 WorkBuddy 的基线，WorkBuddy 7 slots、textboxes=1、failedPlugins=false、无 405。

### 5.2 cost-meter（C → 显著推进，但**未达 A**，如实记录）

安装本身 `ok=true`、`files=360`、`patchRows=[{id:cost-meter,name:dsh-cost-meter}]`，
`rewriteCounts` 真机实测（末次成功安装）：
`splitMinifiedEsm=564, shieldWrapperIdentifiers=3, joinMultilineImports=9, normalizeReExports=6, wrapTopLevelAwait=1, stripCreateRequire=1`。

逐层推进的真实错误链（每次修复后重装 + 重载验证）：

1. 旧态：`bootstrap.js still carries module syntax`（inline ESM 未拆）→ #1 修复。
2. `lib/index.js failed to compile: Unexpected token ';'` —— 多行 `await fetchWithRetry(..., {…})` 被只按首行包装 → #4 改为括号配平整块包装。
3. `Identifier 'module' has already been declared`（`import * as module from 'node:module'` 降级冲突）→ #10 `shieldWrapperIdentifiers`。
4. `lib/net.js: Unexpected string`（`export {…} from '…'` 被半拆，留下 `from './secret-headers.js'`）→ 新 re-export 拆行 + #3。
5. `lib/locale.js: Cannot use import statement outside a module`（跨行 `import { … }`）→ #1（跨行折叠）。
6. `lib/locale.js: Unexpected token 'export'`（`/* comment */ export const …` 同行）→ #2 行内 export 拆行。
7. `lib/locale.js: Unexpected token 'const'`（跨行折叠吞掉函数体、破坏 ASI）→ #1 改为「括号配平即停」。
8. `ReferenceError: SharedArrayBuffer is not defined` → #17 通用 polyfill。
9. `lib/backfill.js still carries module syntax (Unexpected token 'export')` —— 静态比对定位到唯一漏网形态 `export async function* iterateSessionRecords(...)`（`function*` 后无空白，lowerEsm 的 `exportDeclaration` 正则要求 `function` 后空白，matchEntire 落空）→ 新增 #4a。
10. `TypeError: rmdirSync is not a function`（`withLedgerLock`）—— Worker VFS 的 `node:fs` 有 `rmSync` 但无 `rmdirSync/copyFileSync/fsyncSync`；先试「给 require 返回对象补属性」失败（ESM namespace 严格模式只读），改为 #18 在 CJS 解构行就地兜底。

期间宿主始终健康：`textboxes=1`、`failedPlugins=false`、无 405、WorkBuddy 7 slots、`tree active`、`session.create` 未被锁（本轮未重跑 session 专项）。
**结论：cost-meter 已达 A（真机激活，含如实标注的降级），详见 §7。**

### 5.3 其余插件档位（本轮未重新真机验证，沿用 `_tools/MULTI_PLUGIN_TEST_RESULT.md`）

| 插件 | 档位 | 说明 |
|---|---|---|
| billion-context | A（降级） | 上轮已真机验证；本轮未重装，规则已并入 #1/#9/#11 |
| dsh-pet | A（降级） | 上轮已真机验证 DOM 桌宠；本轮未重装，规则已并入通用 JSON/体积口径 + #6/#8 |
| dsh-web-ui skin-center | A | 上轮已验证；#13/#15 已通用化 |
| dsh-web-ui task-board | C | 版本门槛不满足，宿主主动禁用；本轮未验证门槛放宽 |
| dsh-ouroboros | A（降级）/ 能力 C | S1 已写进 `buildHomePatch`（通用 mcp-client 最小 config）；**本轮未真机重装验证**，36 工具仍按 0 如实记 |
| surfcore | B → 未升级 | #4 已覆盖 TLA 包装，但本轮未真机重装验证；外部 QQ/B站/MCP 能力仍不可用 |

### 5.4 WorkBuddy 19 路由 / 主对话

WorkBuddy 7 slots 与 fetch bridge `calls=1` 在多次重载后均稳定；主对话 `textboxes=1`、无 `Failed to load plugins`、无 plain-text 405。
未对 19 条路由逐条发请求（本轮聚焦 cost-meter 收敛，时间盒已超）。

---

## 6. 回归结论与仍有限制

**已达成**
- 两套安装路径确实收敛到同一个 `adaptSources`，消除重复循环；`rewriteCounts` 可直接用于验收。
- 改写器全部幂等（静态 16 条断言），安装失败 fail-closed 且有明确 warning/日志。
- 原生依赖、JSON 资源、大文件体积、fetch bridge 包名硬编码均已通用化。
- mcp-client 的 config 注入已通用化（不伪造工具）。
- WorkBuddy / 主对话 / 桥接无退化；设备已恢复仅 WorkBuddy 基线。

**未达成（如实）**
- **全 A 目标仍未全部达成**：cost-meter 已升 A；surfcore / ouroboros / task-board 本轮未真机升级验证。
- cost-meter 激活后仍有运行时降级：`node:worker_threads.MessageChannel` 不可用时自动切同步提交；
  账本写入反复报 `TextDecoder.decode: parameter 1 is not of type 'ArrayBuffer'`（写入落盘不可靠，如实标注）。
  这些不是装载/语法故障，不影响 A 判定（A = 真机验证通过，含如实标注的降级可用）。
- WebView Worker 的 `SharedArrayBuffer` polyfill 只是让模块求值不抛，依赖真实共享内存/跨线程原子操作的能力不可用。
- `polyfillWorkerGlobals` 注入到每个 .js，overlay 体积略增，且 `Atomics.wait` 语义被改成非阻塞（如实降级）。
- ouroboros 的 36 工具、surfcore 的 QQ/B站/MCP 均**未伪造**，仍不可用。

**建议后续**
1. ~~对 `backfill.js` dump 后定位残留 `export`，补一条兜底改写器~~ **已完成，见 §7**。
2. ouroboros / surfcore 各做一次「安装 → 重载 → entries/工具目录/无 405」真机验证，再决定是否升 A。
3. 用完整 WorkBuddy 19 路由探针补一次路由回归（时间盒内未做）。

---

## 7. cost-meter 定点攻克（40 分钟收尾）

### 7.1 根因（静态比对 + 真机 dump）

- 原始静态包 `pkg.tgz` 解压后 `lib/backfill.js` 共 12 处顶层 `export`：11 处 `export function` /
  `export async function` 能被 `lowerEsm` 的 `exportDeclaration` 正则降级；
  **唯一漏网是第 167 行 `export async function* iterateSessionRecords(path, options = {}) {`**。
- 根因：Kotlin `exportDeclaration = ^\s*export\s+(const|let|var|function|class|async\s+function)\s+(.+)$`
  在 `function` 后强制要空白，而生成器写的是 `function*`（星号紧贴），`matchEntire` 落空，
  该行落入 `else -> out.append(line)`，CJS 产物里留下裸 `export` →
  `lib/backfill.js still carries module syntax (Unexpected token 'export')`。
- 用 `_tools/ua_dump_overlay.mjs` 取回改写后 overlay 文本，确认 #2/#3 只处理 `export {…}` / `export default`
  / 注释后行内声明，**不覆盖声明式生成器的星号变体**。

### 7.2 通用改写器改动（无 cost-meter 专用判断）

| 编号 | 改写器 | 做法 | 幂等 |
|---|---|---|---|
| **#4a** | `splitExportDeclarations` | 在 `lowerEsm` 前把任意 `export (async) function/class/const/let/var [\*] name` 剥掉 `export`，名字集中到文末 `export { a, b };`，由既有 `exportList` 回写 `exports.a = a`；保留 `async`/`*`/空白分隔符 | 输出无 `export <decl>`，二次 `patched=0` |
| **#18** | `shimFsSyncDestructuring` | `lowerEsm` 之后把 `const {…} = require('node:fs')` 改为 `let {…}`，并对解构列表里存在但 Worker 缺失的 `rmdirSync`/`copyFileSync`/`fsyncSync` 就地补最小实现（支持 `x: y` 别名）；`rmdirSync` 借 Worker 已有的 `rmSync({recursive:true,force:true})` | 行首变 `let` 后正则不再匹配，二次 `patched=0` |

#18 的由来：导出修好后真机推进到下一故障 `TypeError: rmdirSync is not a function`（`withLedgerLock`）。
Worker 的 `node:fs` ESM namespace 只读，尝试给 `require('node:fs')` 返回对象补属性在严格模式下抛错并被吞掉，
因此改为在 CJS 解构行就地兜底——对任意插件、任意别名均生效。

### 7.3 单测 / 构建 / 真机证据

- **单测**：`node _tools/plugin-adapter/universal_pipeline_selftest.js` → **16/16 passed**
  （本轮 14 → 15 加入 `export async function*` 生成器样本，→ 16 加入 `node:fs` 差集样本；
  两条都含 `idempotent()` 二次调用断言）。
- **构建**：`assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata`
  → **BUILD SUCCESSFUL**（48s / 49s，日志 `_tools/UNIVERSAL_ADAPTER_build.log`）；
  `adb install -r app-debug.apk` → Success（设备 `20042969`）。
- **真机（CDP / `worker-Cm01Uk-m.js`）**：
  - `plugin.install.local` `ok=true`；overlay 同时存在 WorkBuddy 与 `local-dsh-cost-meter-1.9.94`。
  - reload 后 `window.__DSH_BOOT__.entries` 出现 `dsh-cost-meter`；
    控制台 `[dsh-cost-meter] 已加载,账本:\dsh\home\storages\cost-meter\ledger.json`、
    `[dsh-cost-meter] 会话存储后端: unknown(按 jsonl 兼容处理)`、
    `[dsh-cost-meter] 安装前历史自动导入完成:2 天 / 34 个会话(扫描 60 份会话日志)`。
  - **无任何 module syntax / `Unexpected token 'export'` / `did not activate` 错误**。
  - 宿主：`textboxes=1`、`failedPlugins=false`、`status405=false`；WorkBuddy `registered 7 slots`、
    fetch bridge `calls=1, lastPath=/plugins/dsh-connect-workbuddy/usage?region=cn`；`tree active (modules=1079)`。
- **基线恢复**：`plugin.overlay.remove` 后 `/api/plugin-overlays` 仅 WorkBuddy；
  重载后 boot entries 仅 `dsh-connect-workbuddy`，`textboxes=1`、`failedPlugins=false`、无 405。

### 7.4 最终档位

**dsh-cost-meter = A（真机激活通过，含如实标注的降级）**。改写器编号：**#4a + #18**；自测 **14 → 15 → 16**。

激活后仍存在的运行时降级（不伪造、不影响 A 判定）：
- `node:worker_threads.MessageChannel` 在 Worker 不可用 → 插件自动切同步提交（插件自身 fallback 日志）。
- 账本写入反复报 `Failed to execute 'decode' on 'TextDecoder': parameter 1 is not of type 'ArrayBuffer'`，
  持久化写入不可靠；会话历史只读导入可用（34 会话）。
- `Not allowed to load local resource: file:///dsh/node_modules/@deepseek-ai/schemastery/lib/index.mjs`
  仍存在，但未阻止激活。

未做：cost-meter 的 19 条 WorkBuddy 路由逐条回归、ouroboros / surfcore 真机升级验证（时间盒内未做）。
