# Windows↔Android 兼容层回归审查（2026-11-29）

审查范围：`D:\dsh plus\deepseek-harness-master\deepseek-harness-master\packages\experimental\webworker-runtime\src` 的 Windows 兼容链路，以及 P1（`transport/tunnel.ts`）、P3（`client/index.ts`、`storage/http-vfs-sink.ts`）、APK 能力 agent（`worker-host.ts` system prompt section）的最近改动。
基线：`_public/docs/WIN_COMPAT_FIXED.md`（2026-11-28，WorkBuddy 19 项探针全过）。
设备：`20042969` 在线；CDP forward `tcp:9222 → webview_devtools_remote_21788` 已存在。
**只读声明**：未修改任何源码、未构建、未安装/卸载插件、未改设置、未 reload、未 adb 写状态。只在 `_tools/` 新建了只读探针脚本并读取 CDP/logcat；探针只发 GET 与只读 RPC。

---

## 0. 回归结论

**✓ 未发现回归。当前仍满足 `WIN_COMPAT_FIXED.md` 的验收标准（其中「插件 19 项探针全过」本轮未复测，见 §5 未测项）。**

- 全局身份仍为 linux：`worker.ts:68-83` 仍传 `platformIdentity:'linux'`，`worker-host.ts:293-298` 仍按该值装配；`preview.ts` 不再注入 `DSH_WINDOWS_COMPAT`（grep 无命中）。preset 与 bundle 判定不受影响。
- 插件面装配顺序完整：`worker-host.ts:343-352` 从 overlay tar 识别第三方包 → `:375-389` 构造 `WorkerModuleLoader` 时传入 `pluginProcess: windowsProcessFace(processShim)` 与 `createPluginBuiltins(...)`，均在 `appBoot.boot()`（`:410`）之前。`module-loader.ts:299-306, 375-408` 仍对插件模块绑定局部 `process` 与 Windows builtin 表。
- init env wire 契约仍完好：`frames.ts:194-215` 解析并回传 `env`，`worker.ts:77` 仍把 `frame.env` 交给 host。页面不再依赖该开关，但契约未断。
- `tunnel.ts` 的 `isClientRpcEnvelope`（`:46-57`）只把**带 `{"type":"client-request|client-response"...}` 的 client RPC 信封**改走 direct lane（`:536-567`）；WorkBuddy 的插件 HTTP 路由（`/plugins/dsh-connect-workbuddy/*`）是无信封的普通 HTTP，仍走 route lane。direct lane 用的是同一个 `connection.createSharedFetchHandler('/api')`（`worker-host.ts:475`），不是绕过插件 RPC。真机桥计数 `fallback=0, errors=[]` 印证分流未破。
- VFS 路径回写仍生效：`fs.ts:28-33`（`asPath` 统一 `win32ToVfsPath`）、`:285-291`（`mkdtempSync`）、`:823-866`（promises）；`fs-watch.ts:30-36`；`child_process.ts:278`（spawn cwd）。P3 的 `http-vfs-sink.ts:102-109` 与 `client/index.ts:121-123` 只过滤 `home/storages/session_projcache/*.tmp` 暂存文件，位于回写之后的 POSIX 路径域，不触碰 Windows 语义。
- APK 能力 agent 对 `worker-host.ts` 的改动（与 `worker-host.ts.bak-apkfix` 比对：**仅 +33 行**，新增 import 与 `:431-460` 的 system-prompt section）发生在 boot 之后，不参与插件面装配；提示词仍如实声明 Android WebView Worker，无 Windows 能力宣称（`android/capability-guidance.ts:18+`）。
- 审批门禁 agent 正在改的 Worker TS 文件本轮快照未在 `worker-host.ts`（mtime 13:51:43）落入新的兼容相关改动；该文件 diff 仅 APK 那一段。其后续改动仍可能改变结论，本审查是时间点快照。

---

## 1. 静态证据（逐项）

| 关注点 | 文件:行 | 结论 |
| --- | --- | --- |
| init env 解析 | `transport/frames.ts:194-215` | ✓ 校验字符串值并原样回传；`worker.ts:77` 传给 host |
| 全局平台身份 | `worker.ts:78-82` | ✓ 显式 `'linux'`，注释与实现一致 |
| 插件面装配顺序 | `worker-host.ts:343-352, 375-389` | ✓ 先识别 overlay 包，再建 loader，最后 boot；`pluginBuiltins` 包含前缀表（pi-ai 子路径可达） |
| 插件模块注入 | `module-loader.ts:300-306, 387-408, 452-466` | ✓ `isPluginPath` 命中 `node_modules/<pkg>/`；wrapper 追加 `process` 形参；`require` 走 `pluginBuiltins` |
| Windows process 面 | `plugin-platform.ts:35-42` | ✓ `platform='win32'`、title 只读/写入惰性、env 合并 `windowsEnvironment` |
| Windows os/path 面 | `plugin-platform.ts:45-81` | ✓ os EOL/type/homedir/tmpdir/release/hostname/cpus；path 全套 win32 方法 + `posix`/`win32`/`default` |
| 同步门控作用域 | `plugin-platform.ts:84-103` + `win-compat.ts:64-72` | ✓ `withWindowsFace` 在 `finally` 恢复；child_process / pi-ai 的工厂成员被包裹 |
| fs 回写 | `fs.ts:28-33, 285-291, 823-866`、`fs-watch.ts:30-36` | ✓ 同步、promises、mkdtemp、watch 全覆盖；设备桥调用也用回写后的 POSIX 路径 |
| child_process | `child_process.ts:230, 278`、`win-compat-command.ts:99-134` | ✓ cwd 回写；Windows 程序名/PowerShell/cmd 前缀翻译仍在 |
| tunnel 直连分类 | `tunnel.ts:46-57, 536-567` | ✓ 仅 client RPC 信封直连；插件 HTTP 路由不受影响；401/403 回退保留 |
| P3 暂存文件过滤 | `client/index.ts:121-123`、`http-vfs-sink.ts:102-109` | ✓ 仅 `session_projcache/*.tmp`，与 Windows 路径无关 |
| APK system prompt | `worker-host.ts:431-460` | ✓ boot 后注册，条件 `deviceBridgeEnabled()`；不改插件面 |
| Kotlin 注入链 | `preview.ts`（grep 无 `DSH_WINDOWS_COMPAT`） | ✓ 未回退到页面 env 开关方案 |

---

## 2. 真机只读抽查证据（`20042969`）

采集时间 `2026-11-29T07:36:38Z`（本地 15:36），页面 `http://127.0.0.1:3080/preview-app/preview.html`，`preview=true`，`__DSH_TRANSPORT__` 与 local token 均在。

**插件激活与 Windows 面：**
- `pluginInventory/list` → **200**，共 232 条；`include:dsh-connect-workbuddy / dsh-connect-workbuddy / enabled=true / fiberPhase=active`。
- 控制台（CDP 启动后捕获）：`[dsh-connect-workbuddy] registered 7 slots (settings form: bound, ...)` ×2——与基线一致。
- `GET /plugins/dsh-connect-workbuddy/device-sdk` → **200**，返回 `sdk.platform:"win32"`、`sdk.bundle:"win32-x64"`、`sdk.arch:"x64"`。
- `GET /plugins/dsh-connect-workbuddy/device-profile` → **200**，返回 `realTier:{state:"available", platform:"win32"}`。
- 插件 fetch 桥：`calls=1150, fallback=0, errors=[]`（调用前后无变化，探针自身两次 GET 经同一桥）。
- 日志：`webworker host: tree active (modules=984, data overlays=6, lazy archives=5, direct lane=connection.createSharedFetchHandler, als causality=snapshot/restore, image lowering=dsh-worker-transform/1)`，时间 15:20:43；`webworker host: Android capability registered in system prompt`；`webworker tunnel: serving (unary /api lane=route with 401/403 retry, privileged set=none)`。

**负面信号核对：**
- 捕获日志与 logcat 中 **无 `Failed to load plugins`**、无 plain-text `method not allowed`。
- 有 `dsh: warning: 8 entries did not activate`，条目为 `dsh-whale-widget`（编译失败 `Unexpected token ';'`）与 `dsh-mnemon*`（缺 source 子包）——属于其他 agent 安装的 overlay，**与 Windows 兼容层无关**，WorkBuddy 不在失败列表中。`modules=984 / overlays=6` 与基线的 `961 / 4` 差异同样来自这些新增 overlay，不是兼容层回归。

**页面全局身份**：探针未取得 `window.__DSH_WORKER_INFO__`（null），故本轮没有独立的「全局 linux」真机断言；依据是源码 `worker.ts:82` 未变，以及基线已取证。

---

## 3. 缺口清单（按值得补的程度）

### P1 — 建议补

1. **`require('node:process')` / `require('process')` 仍看到 linux。**
   `plugin-platform.ts:114-129` 的 `createPluginBuiltins` 只替换 `os`/`path`/`child_process`/pi-ai，`process` 与 `node:process` 仍是 `worker-host.ts:372-374` 的「返回 globalThis.process」工厂。插件若用 `require('node:process').platform` 或 `import process from 'node:process'` 会读到 `linux`；只有 wrapper 注入的词法 `process` 是 win32。WorkBuddy 用的是词法全局，所以未暴露。

2. **default import 的 interop 面未同步 Windows 化。**
   `plugin-platform.ts:84-103` 的 `scopedFactory` 只包裹命名空间**自身的函数成员**；`child_process` / pi-ai 的 `default` 是对象，其内部方法未被 `withWindowsFace` 包裹。`windowsOsFace()`（`:45-62`）没有自有 `default`，插件 `import os from 'node:os'` 会沿原型拿到 `osShim.default`（linux 面）。`path` 因 `:78` 设了 `face.default = face` 不受影响。建议对 `default` 对象成员递归包裹，并给 os 面设自有 `default`。

### P2 — 视目标插件决定

3. **child_process 的隐式 env 是全局 env，不是插件 Windows env。**
   `child_process.ts:180-185` 的 `environmentOf` 读 `globalThis.process.env`，未读插件局部 `process.env`（含 `USERPROFILE`/`APPDATA`/`TEMP`/`ComSpec` 等）。插件 `spawn(..., {})` 启动的子进程拿不到这些 Windows 变量。建议让插件面 child_process 包装器把 `options.env` 默认填为 `pluginProcess.env`。

4. **`os.tmpdir()` / `os.homedir()` 读全局 env，不跟随插件 env 修改。**
   `win-compat.ts:215-225` 的 `winHome()`/`winTemp()` 读 `ambientEnv()`（globalThis.process）。插件改 `process.env.TEMP`/`USERPROFILE` 后 os 面不会反映。建议让插件 os 面闭包持有 `pluginProcess.env`。

5. **`PATH` 分隔符与 `path.delimiter` 不一致。**
   `win-compat.ts:170` 构造的 `PATH` 用 `:` 连接，而插件 `path.delimiter=';'`、`PATHEXT` 也是 Windows 形态。按 `;` split 的插件只会得到一个条目。设备 shell 仍需 POSIX `:`，建议至少在文档标明，或提供独立的 Windows PATH 变量。

### P3 — 记录即可 / 安卓本就不适用

6. `os.devNull`（`/dev/null` 非 `nul`）、`os.userInfo()`（Android 用户）、`os.networkInterfaces()` 的 Windows 网卡名、`os.loadavg()`、`os.constants` 的 Windows 值——未覆盖，多数插件不依赖。
7. `windowsEnvironment` 未含 `ProgramFiles`、`ProgramFiles(x86)`、`ProgramData`、`ALLUSERSPROFILE`、`PUBLIC`、`CommonProgramFiles`、`USERDNSDOMAIN`、`HOMESHARE`。真需要时可低成本补（文件 `win-compat.ts:157-183`）。
8. `win32ToVfsPath`（`win-compat.ts:198-209`）对 `\\?\UNC\server\share` 会留下 `/UNC/server/share`，`C:dir` 变成相对 `dir`；`fs.realpathSync`/`process.cwd()` 返回 POSIX 形态而非反斜杠形态。属模拟边界，基线已披露。
9. `child_process` 只翻译少量程序名与 PowerShell/cmd 前缀（`win-compat-command.ts:21-28, 99-134`），无 `PATHEXT` 探测、`%VAR%` 展开、cmd 内建命令与 Windows 引号语义；真实注册表/GUI/PowerShell 解释器在安卓上本就不适用，不建议补，只需保持文档措辞。

---

## 4. 修复建议（优先级 → 文件）

1. `node/plugin-platform.ts`：在 `createPluginBuiltins` 增加 `process` / `node:process` 两个工厂，返回插件面 process（需把 `pluginProcess` 作为参数传入，或在 `worker-host.ts:385` 的调用处补入）；同步处理 `default` 导出（os 面设自有 `default`，child_process/pi-ai 的 `default` 对象成员递归 `withWindowsFace`）。补单测 `tests/node/plugin-platform.spec.ts`：`require('node:process').platform==='win32'`、`import os from 'node:os'` 与 `import cp from 'node:child_process'` 的 Windows 面断言。
2. `node/builtin_modules/implemented/child_process.ts`：`environmentOf` 支持注入插件 env 默认值；`tests/node/` 增加「插件 spawn 继承 USERPROFILE/TEMP」用例。
3. `node/win-compat.ts` + `node/plugin-platform.ts`：让 `winHome()`/`winTemp()` 接受 env 参数或由插件 os 面闭包持有插件 env；补单测验证插件改 `process.env.TEMP` 后 `os.tmpdir()` 跟随。
4. 文档 `_public/docs/WIN_COMPAT_FIXED.md` §7：补记缺口 5/6/8/9，明确 PATH 分隔符与 POSIX 返回值是模拟边界。
5. 审批门禁 agent 完成 `worker-host.ts` / device-tools / 提示词改动后，**重跑本报告的 §1 静态核对 + §2 只读抽查**；重点确认新的 system prompt section 未改 `installProcessGlobal` 的 `platformIdentity` 与插件面装配顺序。

---

## 5. 未测项（如实标注）

- 未运行 `vitest` / `tsc` / `build:artifacts` / `gradle assembleDebug`（任务禁止构建）。静态结论基于源码阅读与真机已装 bundle 的行为。
- 未复跑 WorkBuddy 19 项完整探针：其中多个 POST（`accounts/refresh`、`probe`、`oauth/start` 等）会触发网络/积分或状态变更，只读任务不执行；本轮只做了 2 个只读 GET + 3 个只读 RPC/插件清单。
- 未安装临时插件重跑 `process.platform/title/path.join(os.homedir(),'AGENTS.md')/fs.readFileSync` 的插件内探针（基线已取证；本轮以 `device-sdk`/`device-profile` 的 `platform:"win32"` 作为间接证据）。
- 未验证 P1 direct lane 的安全边界（是否会让 client RPC 绕过插件方法授权）；本轮只确认分流未破坏功能。
- 未做干净 overlay 集（仅 WorkBuddy）的全新启动；设备当前另有 6 个 overlay，其中 whale/mnemon 的 8 条未激活条目属其他 agent 工作范围。
- 页面侧 `window.__DSH_WORKER_INFO__` 为 null，全局 linux 身份未取得独立真机断言。
- 审批门禁 agent 仍在运行；本报告是其改动完成前的时间点快照。

---

## 6. 产物

- 探针：`_tools/wincompat_regression_probe.js`、`_tools/_wc_eval.mjs`（只读 CDP evaluate）
- 原始输出：`_tools/wincompat_regression_probe_slim.json`、`_tools/wincompat_regression_probe_out.json`
- 提取脚本：`_tools/_wc_extract.cjs`
