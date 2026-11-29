# DSHA 现有 JS / TS / Shell / Python 运行时完整性审查（只读）

> 日期：2026-11-29　范围：`D:\dsh plus`（Kotlin 宿主 `_public/app/...`、上游 DSH 源码、预览工具包 `device-tools`、既有审计报告）。
> 方法：只读源码核对 + 文档声明逐条比对 + CDP 只读最小调用（不构建 APK、不安装 APK、不改设备状态、不改源码）。
> 口径：状态分为 **完整 / 降级 / 残缺（声称支持但实不可用）/ 不可行（平台限制）/ 未测**。本报告只写有代码位置或运行时返回支撑的结论；未执行的项目显式标注“未测”。

---

## 0. 结论速览

| 维度 | 总评 | 最关键的问题 |
|---|---|---|
| JS / TS (`dev_run/test/install/automate`) | **核心可用、周边残缺** | TS 是正则剥离器（非 tsc），无模块系统；`dev.test` 只有四件套且 `describe` 不等待异步；`dev.install` 只装单文件入口；审批门禁在模型工具路径上未接（`LocalDshHost` 自造一个无 `authorize` 的 `DevRuntime`） |
| Shell (`bash` / `device.shell.exec`) | **底层是真 shell，兼容层反而削弱它** | `AndroidShellCommands` 在 uid-2000 通道之前拦截 `pm/settings/wm/input`，使 `input tap|swipe`、`wm size/density` 修改、`pm clear`、`settings put` 即使有 adb-wireless 也不可用；`confirm()` 无任何调用方 |
| dshctl | **命令清单基本齐全，确认链路断裂** | preview 的 `bash dshctl …` 走 `dispatchBuiltin`，对 `pendingConfirmation` 明确不确认；高危子命令只能拿到 token，永远不生效 |
| Python (`python_run`) | **真 CPython/WASM，边界清晰** | 版本与 micropip 证据充分；MEMFS 与工作区不通；原生 wheel 不可装；超时不可中断（WASM 限制） |

**本轮实测确认（CDP 只读）**：`dev.status`、`dev.run`（JS 与简单 TS）、`python.run`（print + 首次加载 micropip）、`device.shell.exec`（echo，backend=`adb-wireless`）全部 HTTP 200 且返回真实值。即四种运行时的**主路径都真的能跑**；下面的缺口集中在边界、审批接线与声明一致性，而不是“核心功能是假的”。

**最重要的三项“声称 vs 实际”落差**：

1. `DEV_RUNTIME.md` §5 称 `dev.run/test/automate/install` 会在 strict/standard 下弹审批；但模型侧真正走的是 `POST /api/dev.run` → `LocalDshHost.devRuntime`，该实例没有注入 `authorize`（`LocalDshHost.kt:161-167`），默认放行。只有页面脚本走 `JsBridgeHandlers` 时才有门禁映射（`JsBridgeHandlers.kt:65-78`）。
2. 系统提示词称 `input tap|swipe` 与 `wm size|density` 可用于屏幕/显示操作（`capability-guidance.ts:29`）；`AndroidShellCommands.kt:475-480, 423-452` 明确返回 unavailable/denied，而该拦截先于 adb-wireless（`DeviceShell.kt:90-96`）。
3. 系统提示词称 shell 不支持“嵌套管道/重定向”（`capability-guidance.ts:46`）；上游 Worker shell 实际支持管道、`&&`/`||`、子 shell、分组与重定向（`webworker-runtime/README.md:74`），属于**低估**而非高估。

---

## 1. 四维度完整性表

### 1.1 JS / TS 运行时

| 能力 | 声明 / 入口 | 实际实现 | 状态 | 证据 |
|---|---|---|---|---|
| `dev_run` 执行 JS | 工具 `dev_run({code|path})` | WebView 页面世界 `new Function('__dsh','console', ...)` 内 async IIFE；顶层 `return`、`await` 可用；console 捕获、返回值 JSON 回传 | **完整（核心，本轮实测 42 + console 捕获）** | `JsBridgeScript.kt:182-200`；`DevRuntime.kt:482-508, 837-847`；`device-tools/src/index.ts:661-685`；§4.2 探针 3 |
| `dev_run` 语言参数 | `language: js|ts|typescript` | 只有 `ts/typescript` 触发正则剥离；`tsx` 被 `prepareSource` 识别但工具 schema 不暴露，且无 JSX 转换 | **残缺** | `DevRuntime.kt:672-676`；`device-tools/src/index.ts:667` |
| TypeScript 剥离程度 | 文档称“常见写法剥离；泛型、装饰器、enum、namespace、import/export 不支持” | 代码实际支持 interface/type/enum/变量注解/函数参数与返回类型；**enum 已实现但文档仍说不支持**（文档漂移）。剥离器没有词法上下文：`const o: {a: number, b: string} = …` 会被逗号截断后残留 `, b: string}`；含逗号的泛型参数也会被 `stripParamList` 切断；字符串/注释中的 `interface Foo {` 会被误删 | **降级** | `DevRuntime.kt:667-731, 737-793` vs `DEV_RUNTIME.md:168` |
| import / 模块 | 未承诺 ESM import | 无 `import`/`export`、无相对模块解析、无 `__dirname`、无 `process`；脚本里的 `__dsh.*` 桥可用（页面主世界注入），但 Worker 不能直接拿这些全局 | **不可行（按平台）/ 文档需澄清** | `JsBridgeScript.kt:26-112, 191`；`capability-guidance.ts:46`；`COMPAT_SCAN_2026_11_28.md:42` |
| async / 返回值 | 支持顶层 `await`/`return` | async IIFE + `await __devRuntimeValue__`，返回 `{ok,value:{ok,value,logs}}`；大结果受 200_000 字符桥截断 | **完整（有界）** | `DevRuntime.kt:503-508, 837-847`；`JsRuntime.kt:44` |
| 工作区脚本 `path` / `saveAs` | 支持 | `resolve()` canonical 边界校验；`saveAs` 先写盘后执行，写失败不执行 | **完整** | `DevRuntime.kt:70-129, 634-643` |
| `dev_test` 断言 API | `assert / ok / equal / strictEqual / notEqual / deepEqual / throws`，`test|it|describe` | 全部存在；但 `equal` 用 `===`（与 Node 的宽松 `equal` 语义不同）、`deepEqual` 用 `JSON.stringify`；缺 `deepStrictEqual/notStrictEqual/match/rejects/doesNotThrow`、hook（`before/after/beforeEach`）、`test.skip/only`、单测超时 | **降级** | `DevRuntime.kt:800-835`；`device-tools/src/index.ts:705-726` |
| `dev_test` 异步注册 | 文档称支持 async test | `test(name, asyncFn)` 的 Promise 进入 `P` 并在 `TEST_TAIL` 等待；但 `describe(async () => …)` 不等待，内部注册可能晚于 `results.slice()`；无“用例级”超时 | **残缺（边缘）** | `DevRuntime.kt:820-823, 849-859` |
| `dev_test` 零测试 | 零用例记失败 `<no tests>` | 已实现，不把空跑当通过 | **完整** | `DevRuntime.kt:199-205` |
| `dev_install` 能装什么 | “npm registry 装包” | 拉 tarball，只解 `package/` 下 `.js/.mjs/.json`；入口按 `module/browser/main` 选；`__dsh.npm.eval` 用 `new Function` 同步 `require` **明确抛错**，依赖树/postinstall/原生模块/.d.ts/二进制资源均不支持；失败判定靠字符串匹配（“安装失败/无法解析/…”） | **降级（单文件 eval 级）** | `NpmProvider.kt:50-82, 121-149`；`JsBridgeScript.kt:101-110`；`DEV_RUNTIME.md:169` |
| `js.npm.install` 失败判定 | 桥动作声称真安装 | `JsBridgeHandlers` 直接把 `NpmProvider.install` 的文本塞进 `ok:true.text`，即使返回“安装失败 …”也是成功信封；`dev.install` 已修正但旧桥未修 | **残缺（旧路径）** | `JsBridgeHandlers.kt:111-114` vs `DevRuntime.kt:294-319` |
| `dev_automate` | 顺序跑脚本、`args` 注入、`stopOnError` | 已实现；`__DEV_ARGS__` 为整个 payload（脚本内需 `__DEV_ARGS__.args`）；每步独立超时，最坏 N×timeout | **完整（有界）** | `DevRuntime.kt:398-467` |
| 审批门禁 | `DEV_RUNTIME.md` 称敏感动作会审批 | **模型工具路径无审批**：`LocalDshHost.devRuntime` 未注入 `authorize`，默认 `{_, _ -> true}`；只有页面 `dev.*` 桥调用经 `JsBridgeHandlers` 映射 `js.shell.run` 才弹窗 | **残缺（接线缺口）** | `LocalDshHost.kt:161-167`；`DevRuntime.kt:29-30, 39-42`；`JsBridgeHandlers.kt:65-78` |
| 日志串扰 | 捕获 console 并返回 logs | `program()` 重装 `console.info/warn/error` 且从不恢复；`__DSH_RUN_CODE__` 只恢复 `console.log`；跨次调用可能把上一次的日志数组留在闭包里 | **残缺（低优先级）** | `DevRuntime.kt:488-500, 849-859`；`JsBridgeScript.kt:185-193` |
| 与上游 PTC `run_code` 对照 | 上游：Node 进程执行 TS 程序、生成 TypeScript SDK 绑定工具、`tools.name(args)` 子调用、`inspect()`、子调用并发与配额 | DSHA：`dev_run` 是页面 JS 引擎 + 轻量剥离，无 Node API、无工具 SDK 绑定（脚本可经 `__dsh.*` 调桥但无类型化声明）、无 PTC 子调用日志视图 | **降级（平台限制为主）** | `docs/tool-catalog.md:23,580-622`；`webworker-runtime/README.md:65` |

### 1.2 Shell（`bash` / `device.shell.exec` / `dshctl`）

| 能力 | 声明 / 入口 | 实际实现 | 状态 | 证据 |
|---|---|---|---|---|
| 后端 | 声明 uid 2000 无线 adb，回退 app-uid | `DeviceShell.exec` 先 `dshctl` 内建拦截 → `AndroidShellCommands` 兼容层 → adb-wireless → app-uid `sh -c` | **完整（分层）** | `DeviceShell.kt:81-97, 99-104, 236-283` |
| 单条简单命令 | `bash echo/id/dshctl status` | adb-wireless 或 app-uid 真执行 | **完整（本轮实测 echo，backend=adb-wireless）** | `COMPAT_SCAN_2026_11_28.md:31`；`DeviceTypertBridge.kt:162-186`；§4.2 探针 3 |
| `device.shell.exec` 参数 | `command/cwd/timeoutMs/env` | 全部实现；`cwd` 强制工作区内；`env` 以 `export NAME='…';` 前缀注入；超时 1s–120s（见 `MAX_TIMEOUT_MS`） | **完整** | `device-tools/src/index.ts:368-385`；`DeviceTypertBridge.kt:155-186, 188-215` |
| 复合语法 | 提示词称 for/while/嵌套管道/函数都不支持 | 上游 Worker shell 实际支持管道、`&&`/`||`、子 shell、分组、重定向；不支持循环/函数/case/job control/进程替换；`sed` 仅替换、模式为 JS 正则、命令表只有 coreutils | **声明低估（实际部分可用）** | `capability-guidance.ts:46` vs `webworker-runtime/README.md:74-75`；`COMPAT_SCAN_2026_11_28.md:31`（`awk`/`while`/`mapfile` 不存在） |
| `pm list/path/dump` | 声明可用 | 由 `AndroidShellCommands` 用 PackageManager 实数据回答；`pm dump` 是精简视图而非逐字 dumpsys | **降级可用** | `AndroidShellCommands.kt:173-265` |
| `pm clear` | 声明“需用户确认” | 兼容层只返回 `pendingConfirmation` token；`AndroidShellCommands.confirm()` **全仓无调用方**；且兼容层先于 adb-wireless 拦截，绕不过去 → 永不执行 | **残缺** | `AndroidShellCommands.kt:267-284, 99-108`；`DeviceShell.kt:90-96`；grep `confirm(` 仅命中 `DshCtl` 路径 |
| `settings put` | 声明可写、需确认 | 同样只登记 token，无 confirmer；被兼容层拦截后不会落到 adb shell | **残缺** | `AndroidShellCommands.kt:534-552` |
| `wm size/density` 修改 | 提示词列为“screen/display actions” | 兼容层一律 `denied`（需 WRITE_SECURE_SETTINGS），无 adb 回退 | **残缺** | `AndroidShellCommands.kt:423-452`；`capability-guidance.ts:29` |
| `input text` | 声明可用 | 无障碍服务开启时为真；未开启时明确 unavailable | **降级可用** | `AndroidShellCommands.kt:464-473` |
| `input tap/swipe` | 提示词明确推荐 | 兼容层直接 unavailable（无坐标注入、未开 `canPerformGestures`），且拦截先于 adb-wireless | **残缺** | `AndroidShellCommands.kt:475-480`；`capability-guidance.ts:29` |
| `input keyevent` | 声明可用 | 仅 HOME/BACK/RECENTS/POWER 映射，其余 KEYCODE unavailable | **残缺（部分）** | `AndroidShellCommands.kt:486-507` |
| `dumpsys/getprop/logcat/ps` | 声明可用 | `dumpsys` 仅 8 个服务白名单；`getprop` 已知键走 Build API、其余子进程；`logcat` 仅 `-d -t N`；`ps/top` 只返回自身进程（Android 5+ 限制） | **降级可用** | `AndroidShellCommands.kt:642-708, 766-787, 802-804` |
| `content query` | 只读查询 | 仅 `query`，写操作 denied，200 行/200 字符上限 | **完整（只读）** | `AndroidShellCommands.kt:573-638` |
| `am start/broadcast` | 声明可用 | 支持 `-n/-a/-d/-p`；`javascript:` 永拒；外部 http(s) 在 `fullAccess=false` 时被拒，且这层先于 adb-wireless | **降级可用** | `AndroidShellCommands.kt:288-419, 326-349` |
| `dshctl` 命令清单 | 提示词列 11 类 | 代码 HELP 覆盖 `status/perm/<key>/admin/wireless/notify/clipboard/camera/appdetails/perm preset/fs/float/help`，另多出 `dshctl float *` 与 `fs list/write/exec`（提示词未在清单中列但另段提到 fs） | **完整（清单对齐）** | `DshCtl.kt:54-81, 435-459`；`capability-guidance.ts:31` |
| `dshctl` 高危命令确认（preview RPC 路径） | “需用户确认后生效” | `LocalDshHost.dispatchBuiltin` 明确不确认，只把 token 原样附加文本返回；模型工具无响应者 → 永生效不了。经典宿主 `DshHostEngine.dshctlOutcome` 才有 `requestApproval → confirm` | **残缺（preview 路径）** | `LocalDshHost.kt:293-308` vs `DshHostEngine.kt:2034-2053` |
| 与上游 bash 对照 | 上游 `bash`：fresh process、workdir、timeoutMs、run_in_background、job_*、spill、`DSH_*` env、sandbox 语义 | DSHA：有 `device.shell.exec` 的 timeout/cwd/env，但无 `run_in_background`（`js.shell.background` 仅在页面桥），无 spill，无 `DSH_*`，Worker 命令表仅 coreutils | **降级** | `docs/tool-catalog.md:25,657-693`；`JsBridgeHandlers.kt:87-98`；`webworker-runtime/README.md:74` |

### 1.3 Python 运行时

| 能力 | 声明 / 入口 | 实际实现 | 状态 | 证据 |
|---|---|---|---|---|
| 真 CPython | CPython 3.14 → WASM（Pyodide 314.0.8） | assets：`pyodide.asm.wasm` 9.6 MB、`python_stdlib.zip` 2.5 MB、`pyodide.js`、`pyodide.asm.mjs`、`lock`、micropip wheel；首次调用惰性加载 | **完整（本轮实测 print + micropip 加载）** | `PYTHON_COMPAT.md:5,30-55`；`assets/pyodide/` 目录；`PythonRuntimeScript.kt:79-117`；§4.2 探针 3 |
| 调用链 | `python_run` → `/api/python.run` → `PythonCompat` → `window.__DSH_PYTHON__.run` | 全部接线：`InjectedScripts.kt:53` 注入；`LocalDshHost.kt:1609-1612, 767` PyPI 代理；`device-tools/src/index.ts:687-703` 工具 | **完整** | grep 结果；`PythonCompat.kt:24-60` |
| stdout/stderr/result | 捕获并结构化返回 | `setStdout/setStderr({batched})`，上限各 200k；`result` 经 `toJs(depth:8)` 安全转换，PyProxy 销毁 | **完整（有界）** | `PythonRuntimeScript.kt:61-77, 119-168, 201-231` |
| 顶层 await | 支持 | `py.runPythonAsync(code)` | **完整** | `PythonRuntimeScript.kt:208` |
| micropip | 可装纯 Python wheel | 预加载 micropip 0.11.1（CDN 版，SRI 与锁文件一致）；`pyfetch` 改写走 `/api/pypi/raw`（仅 pypi.org/simple 与 files.pythonhosted.org/packages） | **完整（边界明确）** | `PythonRuntimeScript.kt:30-59, 100-106`；`PYTHON_COMPAT.md:57-63, 90-156` |
| 可装/不可装 wheel | 纯 Python `py3-none-any` 可装；原生/C 扩展不可 | 上游 micropip 行为 + 报告实测 numpy 如实失败；sdist 不可 | **完整（平台限制如实）** | `PYTHON_COMPAT.md:191-193, 211`；`capability-guidance.ts:62` |
| 文件 IO / 工作区连通 | 未承诺连通 | Pyodide MEMFS 与设备工作区隔离；需 `device_fs_*` / `bash` 搬运，数据以 code 文本传入；进程重启后已装包丢失 | **降级（需显式搬运）** | `PYTHON_COMPAT.md:193-194`；`PythonRuntimeScript.kt:90-117`（无 FS mount） |
| 超时 | 1s–300s | 页面 `withTimeout` 与 Kotlin latch 双层；超时返回 `PYTHON_TIMEOUT`，但 WASM 不可抢占，后台可能仍在跑 | **降级（平台限制）** | `PythonRuntimeScript.kt:170-184, 211-226`；`PythonCompat.kt:40-60` |
| 审批 | 不注册额外弹窗 | 与 `dev_run` 一致，靠本机 token；无独立确认 | **完整（如实）** | `PYTHON_COMPAT.md:220`；`device-tools/src/index.ts:695` |
| 与上游 Python SDK 对照 | 上游有本机 CPython、pip/PyPI、文件/包管理完整生态 | DSHA 是 WASM 沙箱；无 shell `python3`、无本地包索引、无文件系统挂载、无原生扩展 | **降级（平台限制为主）** | `capability-guidance.ts:40,61-62`；`PYTHON_COMPAT.md:219` |

### 1.4 声明 / 接线一致性（跨维度）

| 项 | 声明位置 | 实际 | 状态 | 证据 |
|---|---|---|---|---|
| “shell 已提权 uid 2000” | `capability-guidance.ts:21-22` 无条件声称已建立 | 本轮 CDP 实测 `shellBackend=adb-wireless`、`wirelessAdbConnected=true`、`echo` 走 `adb-wireless`；但 `COMPAT_SCAN` 在 11-28 当时读到 `app-uid`，说明该状态是**会话态**、重启/配对掉线会变 | **条件性（本轮为真，需每次复核）** | `capability-guidance.ts:21-22`；`DeviceShell.kt:99-104`；`COMPAT_SCAN_2026_11_28.md:131-133`；本轮 §4.2 探针 3 |
| “dev_run 是主 JS 运行时，worker 无 run_code” | `capability-guidance.ts:41-43` | 与 `AgentGuidance.kt:31` 一致；工具目录确有 dev_run，无 run_code | **一致** | 两者文本 + `COMPAT_SCAN_2026_11_28.md:42-43` |
| “脚本可调用 `__dsh.*`” | `DEV_RUNTIME.md:172` | 页面世界确有 `__dsh`（shell/fs/web/npm/libs）；但提示词对 Worker 侧说“不属于 Worker 工具”，两者不矛盾但易被误读 | **一致（需注明执行平面）** | `JsBridgeScript.kt:26-112`；`capability-guidance.ts:46` |
| `dev_test` 工具描述 vs 实现 | `device-tools/src/index.ts:707` 列 7 个断言 API | 实现完全对应；未列 `notEqual`（实现里有），未列 `assert()` 本身语义差异 | **基本一致（小漂移）** | `DevRuntime.kt:827-833` |
| `DEV_RUNTIME.md` enum 支持 | 文档 §6 说 enum 不支持 | `DevRuntime.kt:683-713` 已实现 enum → `var` 对象 | **文档漂移** | 两处对照 |
| 内置库注册表 | `__dsh.libs` 声称“覆盖找库需求” | 仅 csv/stats/html/url/date/json 六个零下载库 | **降级** | `JsBridgeScript.kt:113-168` |

---

## 2. 缺口清单（按影响排序）

### P0 — 真实不可用或语义失真

1. **`dev.*` 审批门禁在模型路径上未接**。`LocalDshHost.kt:161-167` 的 `DevRuntime` 用默认 `authorize = {_,_ -> true}`；`DEV_RUNTIME.md:160-161` 的“strict/standard 下真弹窗”只对页面桥链成立。影响：任意 `dev_run` 内联代码、`dev_install` 装包、`dev_automate` 多步脚本在 preview 中无审批提示（与 `capability-guidance.ts:37` 的说法一致，但与 `DEV_RUNTIME.md` 矛盾）。
2. **`AndroidShellCommands` 拦截并削弱了高权限后端**。`DeviceShell.kt:90` 先调用兼容层，命中后不再尝试 adb-wireless。受影响：`input tap/swipe`、`wm size/density` 写、`pm clear`、`settings put`、`am` 外链白名单。这些在 uid-2000 通道下本来可由真 `adb shell` 完成。
3. **`AndroidShellCommands.confirm()` 无调用方**：`pm clear` / `settings put` 的 token 没有任何审批者，永久停在 pendingConfirmation（`DshCtl.confirm` 有调用方，但二者是不同的 pending map）。
4. **preview 的 `dshctl` 高危子命令无确认响应者**：`LocalDshHost.dispatchBuiltin` 只回显 token；`DshHostEngine.dshctlOutcome` 的经典路径在 preview worker 工具链上不生效。

### P1 — 声称支持但能力缩水

5. **TS 剥离是正则级**，非 tsc；复杂类型注解/泛型参数/注释或字符串中的类型关键字会出错；`tsx` 无 JSX 转换。
6. **`dev.test` 无 hook / skip / only / 用例级超时 / 丰富断言**；`describe(async …)` 不被等待，可能漏测。
7. **`dev.install` 只装单文件入口**：无依赖树、无 postinstall、无原生模块、无类型声明；`__dsh.npm.eval` 同步 `require` 明确抛错。`js.npm.install` 旧桥仍把失败文本塞进 `ok:true`。
8. **console 包装跨调用不复位**（`console.info/warn/error` 永久被包装，`console.log` 只由 `__DSH_RUN_CODE__` 恢复），存在日志串扰与闭包残留。
9. **Python 与工作区不通**：MEMFS 隔离，需显式搬运；包重启即丢；原生 wheel 不可装（平台限制，需如实标注而非补代码）。
10. **提示词低估 shell**：说不支持嵌套管道/重定向，实际 Worker shell 支持管道与重定向（`webworker-runtime/README.md:74`）；这会让模型放弃可用能力，转用更慢的 `dev_run`。
11. **提示词高估 shell**：`input tap|swipe`、`wm size|density` 修改被列为可用，实际兼容层拒绝。

### P2 — 上游有、DSHA 缺（多数为平台限制）

12. 上游 `run_code` PTC：Node 进程、类型化工具 SDK、`tools.name()` 子调用编排、`inspect()`、并发配额、PTC 事件流；DSHA 用 `dev_run` 替代但只有裸 JS 计算 + `__dsh.*` 桥。
13. 上游 bash：`run_in_background` / `job_*`、spill、`DSH_*` 环境、完整 coreutils、`apply_patch` 等；DSHA 有有限的 `js.shell.background` 与 `DshBackgroundJobs`，但模型侧主路径未暴露同等作业控制。
14. Python 侧：本机包管理、文件系统挂载、原生扩展、可中断执行——WASM 下不可等价。

---

## 3. 完善建议（区分可行 / 不可行）

### 3.1 可行（Kotlin / TypeScript 侧可闭环，按优先级）

| # | 建议 | 落点 | 工作量 / 风险 |
|---|---|---|---|
| A1 | 给 `LocalDshHost.devRuntime` 注入真实 `authorize`（复用 `JsBridgeHandlers` 的 `js.shell.run` 映射或新增 `ApprovalPolicy` 判定），并让 `dev.list/status` 保持只读；同时更新 `DEV_RUNTIME.md` 与提示词，使声明一致 | `LocalDshHost.kt:160-167`；`JsBridgeHandlers.kt:65-78` | 小；需决定“是否要弹窗”与 `capability-guidance.ts:37`（当前说 dev_run 不弹窗）二选一 |
| A2 | 让 `AndroidShellCommands` 在高权限后端可用时让路：把 `pm clear/settings put/wm/input tap|swipe` 等命令交给 adb-wireless 真 shell；或在兼容层内补齐坐标注入（需 Kotlin 侧 `InputManager`/无障碍手势实现） | `DeviceShell.kt:90-96`；`AndroidShellCommands.kt:423-507` | 中；注意安全边界（系统全局状态写入仍需审批） |
| A3 | 给 `AndroidShellCommands.confirm()` 接上审批响应：在 `LocalDshHost.dispatchBuiltin` 与 `DshHostEngine` 的高危 bash 分支中识别其 token，与 `DshCtl` 共用一次审批决策 | `LocalDshHost.kt:293-308`；`DshHostEngine.kt:2039-2053`；`AndroidShellCommands.kt:99-108` | 中；避免两次弹窗 |
| A4 | 修正提示词：把“for/while/嵌套管道都不支持”改为准确描述（管道/`&&`/`||`/分组/重定向可用；循环/函数/case/进程替换不可用）；从屏幕操作列表中移除 `input tap|swipe` 与 `wm` 修改，或先完成 A2 | `capability-guidance.ts:29,46` | 小；纯文档、收益立竿见影 |
| A5 | 升级 TS 剥离：接入现成的 `typescript.transpileModule`（Worker 已打包 TypeScript 6.0.3，但 `webworker-runtime/README.md:65` 称 `stripTypeScriptTypes` 不可用；可在页面侧另载轻量 esbuild-wasm，或限制并明确拒绝复杂语法） | `DevRuntime.kt:667-731`；`device-tools` schema | 中高；受包体大小限制。短期可先补“遇到泛型/对象注解/import/export 返回明确 `SOURCE_PREPARE_FAILED`”，不要静默生成坏代码 |
| A6 | 扩充 `dev_test`：`before/after/beforeEach/afterEach`、`skip/only`、`assert.deepStrictEqual/match/rejects`、用例级超时；`describe` 改为 Promise 感知 | `DevRuntime.kt:800-859`；`device-tools/src/index.ts:705-726` | 中；纯 Kotlin/JS 代码 |
| A7 | 修 `js.npm.install` 的失败判定，复用 `DevRuntime.install` 的字符串检查或让 `NpmProvider.install` 返回结构化结果 | `JsBridgeHandlers.kt:111-114`；`NpmProvider.kt:50-82` | 小 |
| A8 | 修 console 包装：`program()` 保存并恢复 `console.log/info/warn/error`（含异常路径），避免跨调用串扰 | `DevRuntime.kt:488-500, 837-859`；`JsBridgeScript.kt:185-193` | 小 |
| A9 | 文档漂移修正：`DEV_RUNTIME.md:168` 去掉“enum 不支持”，补 `tsx` 无 JSX 与正则剥离边界；补“模型工具路径与页面桥路径审批不同” | `DEV_RUNTIME.md` | 小 |
| A10 | Python 工作区桥：提供 `python_run` 的 `files` 参数，把工作区文件以 base64/text 注入 MEMFS，并把结果文件回写；或明确文档化“仅 code 文本搬运” | `PythonRuntimeScript.kt:186-232`；`device-tools/src/index.ts:687-703`；`DeviceTypertBridge` fs RPC | 中；注意 200k 输出上限 |

### 3.2 不可行 / 不建议投入（平台限制）

- 在 WebView/Worker 中跑完整 Node/tsc/`run_code` PTC：无 Node 进程、无 `stripTypeScriptTypes`（`webworker-runtime/README.md:65`），无法等价上游。保持 `dev_run` + 明确降级文案即可。
- npm 完整语义（依赖树、postinstall、原生 `.node`、二进制 wheel）：`/system/bin` 无 node，tarball 解包器只取 `.js/.mjs/.json`（`NpmProvider.kt:121-149`）。只能保持“单文件 eval”口径。
- Python 原生/C 扩展 wheel、可中断 WASM 执行、本机文件系统挂载：WASM 沙箱限制（`PYTHON_COMPAT.md:192, 216`），只能如实失败。
- PowerShell / `pwsh`、`git`、`rg`、LibreOffice、GitHub CLI、LSP、Stagehand：上游实验包在 worker 明确拒绝或无对应二进制（`capability-guidance.ts:40`；`webworker-runtime/README.md:62-66`），不要伪装支持。
- Shell 脚本循环/函数：Worker shell 语法层不支持（`webworker-runtime/README.md:74`），用 `dev_run`/`dev_automate` 替代是正确设计，只需修文档口径。

---

## 4. 验证证据

### 4.1 静态证据（已核对）

- JS/TS：`DevRuntime.kt` 全文、`JsRuntime.kt:30-45`、`JsBridgeScript.kt:85-112,182-200`、`JsBridgeHandlers.kt:65-78,82-125`、`NpmProvider.kt:50-149`、`device-tools/src/index.ts:660-811`、`capability-guidance.ts:39-46,60-62`。
- Shell：`DeviceShell.kt:81-97`、`AndroidShellCommands.kt:76-93,267-284,423-507,534-552`、`DshCtl.kt:54-82,88-99,435-459`、`LocalDshHost.kt:293-308`、`DshHostEngine.kt:2034-2053`、`DeviceTypertBridge.kt:155-215`、`webworker-runtime/README.md:53-76`。
- Python：`PythonRuntimeScript.kt` 全文、`PythonCompat.kt` 全文、`LocalDshHost.kt:1275/767/1609-1612/1823`、`InjectedScripts.kt:53`、`PYTHON_COMPAT.md` 全文、`assets/pyodide/` 文件清单。
- grep 交叉核对：`AndroidShellCommands.confirm(` 全仓无调用点；`devRuntime` 在 `LocalDshHost.kt:161` 未传 `authorize`；`dev_run|dev_test|dev_install|dev_automate|python_run` 仅在 device-tools 包与文档中出现，未注册进 `DshHostEngine.staticToolSchemas`（经典宿主仍以 `run_code` 为 PTC 入口）。

### 4.2 CDP 只读运行时抽查

> 状态：**部分完成**（CDP 端点 `http://127.0.0.1:9222` 可用，页面 `http://127.0.0.1:3080/preview-app/preview.html`）。
> 方法：页面内 `POST /api/<method>`（`client-request` envelope + `X-Dsh-Local-Token`），通过 `Runtime.evaluate` 只读调用。不改设备状态。

**探针 1（transport 通道误用，留作排错证据）**：用 `window.__DSH_TRANSPORT__.fetch(new URL('/api/...'))` 时，`dev.status` / `dev.run` / `python.run` / `device.shell.exec` / `device.info` **全部返回 HTTP 404、body=`not found`**。这与历史 `scan_out_devrun.json` 的 404 形状一致，说明该入口在当前构建中不能用于页面侧 RPC 抽查（并非这些能力缺失）。

**探针 2（transport 形态核对 + 正确通道）**：

| 检查 | 结果 |
|---|---|
| `location.href` / `origin` | `http://127.0.0.1:3080/preview-app/preview.html` / `http://127.0.0.1:3080` |
| `window.__DSH_LOCAL_TOKEN__` | 存在 |
| `window.__DSH_TRANSPORT__` keys | `fetch, openStream, loadBundle, resolveAsset, ownsHost, __dshWsUiSync, __dshFloatWrapped` |
| `window.__DSH_POST__` | `function` |
| 普通 `fetch('/api/dev.status', POST)` | **200**，`{ok:true, runtime:"android-webview-js", jsAvailable:true, npmAvailable:true, workspace:"/storage/emulated/0/mods", consoleCapture:true, testHarness:true, actions:[dev.run,dev.test,dev.install,dev.list,dev.automate,dev.status]}` |
| 绝对 URL `fetch('http://127.0.0.1:3080/api/dev.status')` | 200，同上 |
| `__DSH_TRANSPORT__.fetch(new URL(...))` | 404 `not found`（同探针 1） |
| `GET /api/plugin-overlays` | 200，4 个 overlay（workbuddy / pet / whale-widget / mnemon） |
| `window.__DSH_POST__('dev.status', {})` | 返回 `{ok:true, runtime:"android-webview-js", …}`，与 RPC 一致 |

> 结论：能力自证`dev.status`在当前设备上**实测为真**；后续抽查必须用页面 `fetch`，不能用 `__DSH_TRANSPORT__.fetch` 传 URL 对象。

**探针 3（全部 200，能力声明与实测一致）**：

| 调用 | 返回（精简） | 结论 |
|---|---|---|
| `dev.run {code:"console.log('AUDIT_JS_LOG'); return 42;"}` | `{ok:true, value:{ok:true, value:{ok:true, value:42, logs:[{level:"log",text:"AUDIT_JS_LOG"}]}, logs:[…], durationMs:14, language:"js"}}` | JS 执行、console 捕获、返回值三层信封均与代码一致；**实测通过** |
| `dev.run {code:"const x: number = 7; return x + 1;", language:"ts"}` | `{ok:true, value:{ok:true, value:{ok:true, value:8, logs:[]}}, durationMs:6, language:"ts"}` | 简单类型注解剥离**实测通过**（不等于完整 tsc） |
| `python.run {code:"print('RUNTIME_AUDIT_PY_OK')"}` | `{ok:true, value:{ok:true, value:{stdout:"RUNTIME_AUDIT_PY_OK", stderr:"", result:null}}}`；console 事件含 `Loading micropip` → `Loaded micropip` | 真 Pyodide + micropip 首次加载**实测通过** |
| `device.shell.exec {command:"echo RUNTIME_AUDIT_SHELL_OK"}` | `{ok:true, value:{exitCode:0, stdout:"RUNTIME_AUDIT_SHELL_OK\n", stderr:"", backend:"adb-wireless", stdoutBytes:23, stderrBytes:0}}` | 真 shell + uid-2000 后端**实测通过** |
| `device.info` | `shellBackend:"adb-wireless"`, `wirelessAdbConnected:true`, `wirelessDebuggingEnabled:true`, `accessibility:false`, `workspace:"/storage/emulated/0/mods"`, appVersion `0.1.0` | 提权状态本轮为真；无障碍未启用（因此 `input text` 与 `device_screen_*` 会 unavailable） |

> 附带观察（与运行时无关，供后续排查）：页面 console 持续出现 `dsh-whale-widget/lib/index.js failed to compile: Unexpected token ';'`、`dsh-mnemon-source-*` 不在 VFS image、`terminal-panel`/`tool-terminal` 回退到 device-backed —— 插件生态仍有装载残缺，但不属于本报告的四种运行时缺口。

### 4.4 源码树口径

本仓库存在两份 Kotlin 源码：`D:\dsh plus\_public\app\src\...` 与 `D:\dsh plus\android\app\src\...`。已逐文件比对 MD5：`DevRuntime.kt`、`JsBridgeHandlers.kt`、`AndroidShellCommands.kt`、`DeviceShell.kt`、`PythonRuntimeScript.kt`、`DshCtl.kt` **完全一致**；`LocalDshHost.kt` 非完全一致，但两版的 `devRuntime`（161-167 行）与 `dispatchBuiltin`（约 293-308 行）关键段相同，故本报告结论对两棵树均成立。

### 4.3 历史真机证据（引用，不在本轮重复）

- `COMPAT_SCAN_2026_11_28.md:41-43`：python.run print 与 micropip import 成功；`dev.run {code:"return 42;"}` → 42；`dev.status` → jsAvailable=true；`dev_list` → `{ok:true,packages:[],count:0}`。
- `COMPAT_SCAN_2026_11_28.md:31`：bash `echo` 成功；`command/type/paste/awk/python3/while/mapfile` 均 command not found。
- `PYTHON_COMPAT.md:206-212`：Node 测试台验证 struct/micropip/top-level await/numpy 如实失败（真机结果见上条扫描）。

---

## 5. 未测项与红线

- 未测：`dev_test` 真机跑测试文件（需要写工作区文件，违反只读约束）；`dev_install` 真机装包（会改设备状态）；`dev_automate` 多步脚本；`dshctl` 高危命令确认链（需触发审批）；`input tap/swipe`、`pm clear`、`settings put` 真机执行（会改设备状态）；Python micropip 实际安装第三方包（会写 MEMFS）；`device_screenshot`（本轮未调用）。
- 未构建 APK、未安装 APK、未改任何源码或 preset；CDP 调用仅 `dev.status/dev.run/python.run/device.shell.exec(echo)/device.info` 等只读或无副作用命令。
- 不把 schema 存在当作能力可用；不把 `pendingConfirmation` 当作“已执行”；不把 WASM 的 Python 当作本机 CPython；不把 Worker shell 的部分语法能力当作完整 bash。
