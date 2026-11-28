# DSHA Android Windows 兼容层修复报告（2026-11-28）

设备 `20042969`；运行时 `0.2.2-rc.5`，最终 worker `worker-Cm01Uk-m.js` / bootstrap `bootstrap-SoilX9Ne.js`（后续清理临时插件后仍为同一 worker，日志显示 `worker-Cm01Uk-m.js`）。

## 0. 结论

Windows 语义现在**只提供给 VFS 中由部署 overlay 安装的第三方插件模块**；Worker 自己的 `process`、系统提示、工具注册、preset `!!js` 求值继续看到真实的 Android/Linux 平台。兼容目标已达成且宿主未破坏：

- 插件 host worker 内：`process.platform='win32'`、`os.platform()='win32'`、`title='dsh-win32'`、`path.join(os.homedir(),'AGENTS.md')='\dsh\home\AGENTS.md'` 且 `fs.readFileSync` 成功。
- WorkBuddy 全部 19 项路由探针通过（`cli-live` 200、bridge `calls=21,fallback=0,errors=[]`）。
- 启动健康：`modules=961, data overlays=4`，无 `Failed to load plugins`，无 plain-text 405，主对话 textboxes=2。

## 1. 根因（三层）

1. **fs 路径不匹配（致命陷阱）**：`path` 切到 win32 后输出 `\dsh\home\...`，而 `fs`/`fs/promises` shim 的 `asPath` 原样把该字符串交给以 POSIX 键控的 VFS，导致 `local-sandbox-provider`/`settings-forms`/`workspace-registry` 大面积 ENOENT。先前「在插件里设 `process.title='dsh-win32'`」的实验因此毁掉整个 Worker。
2. **init 帧 env 丢失**：`src/transport/frames.ts` 的 `parseInboundFrame` 校验了 `image/overlays/deviceBridge/localToken` 却从未把 `env` 放进返回的 init 帧，尽管 `worker.ts:77` 已把 `frame.env` 传给 `createWorkerHost`。这是「页面侧条件为真、Worker 侧 envCompat=undefined」的直接原因。
3. **注入时序假设不成立/且方向错误**：`MainActivity.onPageStarted` 的 `evaluateJavascript(hostModeExpression)` 与页面 bootstrap 存在竞争，但更关键的是——即便让 env 及时到达，**全局** Windows 身份会误导 AI：preset 条件 `!!js process.platform !== 'win32'` 会让 `tool-pwsh` 注册（设备无真实 PowerShell），`app-boot/src/bundle-platform.ts` 的 `workerMatch` 只在 `platform==='linux'` 时承认 `web`/`android` bundle，win32 身份会跳过 bundle。因此不能把 Windows 身份做成 Worker 全局默认值。

## 2. 设计演进与最终架构

- 初版按「Android Worker 默认 Windows 身份」实现（host 传入 `platformIdentity:'win32'`）。单测通过，但真机暴露上述 bundle 跳过与工具误注册风险，已**放弃全局默认 Windows 身份**。
- 按用户最新约束改为**按消费者隔离**：全局 `process.platform` 保持 `linux`；只有 overlay 安装的第三方插件模块，在模块加载器层注入 Windows 面的局部 `process` 与 `os`/`path`/`child_process`/pi-ai 面。这正是用户允许的「插件加载时的局部平台注入」方案，兼顾「插件走 Windows 分支」与「AI 不误判」。
- 页面不再注入 `env:{DSH_WINDOWS_COMPAT:'1'}`（`apps/web/src/preview.ts` 已删除），因此不再依赖 `isAndroidPreviewHost()` 的求值时序；Kotlin 注入脚本**未改动**（避免破坏宿主注入链）。
- init 帧的 `env` 解析修复保留为通用 wire 契约（含单测），但不再是兼容层开关。

### 改动表

| 文件 | 改动 |
| --- | --- |
| `src/node/win-compat.ts` | 新增 `win32ToVfsPath`（**默认**生效，不作开关条件）、`WorkerPlatformIdentity`/`setWorkerPlatformIdentity`/`workerPlatformIdentity`、同步作用域 `withWindowsFace` |
| `src/node/builtin_modules/implemented/fs.ts` | `asPath`、`mkdtempSync`、`promises.mkdtemp` 统一走 win32→VFS 回写；盘符→VFS 根、UNC→顶层目录、`\dsh\home\x`→`/dsh/home/x` |
| `src/node/builtin_modules/implemented/fs-watch.ts` | watch 目标做同样回写，内部改用 `posix` 比较（VFS 恒为 POSIX） |
| `src/node/builtin_modules/implemented/child_process.ts` | `spawn` 的 `cwd` 做回写，避免 Windows 形态 cwd 落入 shell |
| `src/transport/frames.ts` | `parseInboundFrame` 解析并回传 init 帧 `env`，校验字符串值 |
| `src/node/plugin-platform.ts`（新增） | `windowsProcessFace`、`createPluginBuiltins`：仅插件可见的 Windows 面 |
| `src/module-system/module-loader.ts` | 新增 `pluginPackages/pluginProcess/pluginBuiltins`；插件模块以额外 `process` 参数编译，其 `require` 走 Windows 面 builtin 表；前缀映射（pi-ai 子路径）同步覆盖 |
| `src/worker-host.ts` | 从 overlay tar 的 `node_modules/<pkg>/` 识别插件包，装配插件面；host 仍以 `platformIdentity:'linux'` 初始化 |
| `src/worker.ts` | 传 `platformIdentity:'linux'`（桌面/普通 Web Worker 同样保持 linux） |
| `apps/web/src/preview.ts` | 删除页面侧 env 开关注入 |
| `tests/node/win-compat-fs-path.spec.ts`（新增） | fs 回写、盘符/UNC、promises、写入、watch、POSIX 不变 |
| `tests/node/plugin-platform.spec.ts`（新增） | 插件=win32、核心/全局=linux、fs 读通、作用域恢复 |
| `tests/node/win-compat-platform.spec.ts` | 新增 platformIdentity 覆盖 env 的单测 |
| `tests/transport/frames.spec.ts` | init env 往返与非法值拒绝 |

Kotlin **未修改**：`MainActivity.kt`、`PreviewBootstrapScript.kt`、`InjectedScripts.kt`、`Window.open`/`PluginFetchBridgeScript`/`PluginPatchGuard`/`PluginBootRecovery` 全部保持原样。

## 3. 单测与构建证据

```
pnpm exec vitest run packages/experimental/webworker-runtime/tests/node
  18 files / 221 tests passed
pnpm exec vitest run .../tests/node .../tests/transport
  21 files / 277 tests passed
pnpm exec tsc -p packages/experimental/webworker-runtime/tsconfig.json --noEmit
  exit 0
$env:DSH_CLIENT_COMMIT_HASH='d520262a'; pnpm run build:artifacts
  run-gates: 8 passed, 0 failed（一次因空闲内存不足 OOM，杀掉遗留 dir /s 进程后重跑通过）
gradle assembleDebug --offline --no-configuration-cache --no-daemon -x :app:checkDebugAarMetadata
  BUILD SUCCESSFUL
adb install -r app-debug.apk  → Success
```
日志：`_tools/winfix_artifacts_final.log`、`_tools/winfix_gradle2.log`（后续两次 assemble 复用同一命令）。新 bundle 已复制到 `app/src/main/assets/preview-app/preview/` 并更新 `preview.html` 的 bootstrap 引用。

## 4. 真机证据

### 4.1 host worker 插件探针（临时 plugin `winfix-probe`，取证后已删除）

```
[WINFIX] {"platform":"win32","envCompat":"undefined","osPlatform":"win32",
          "title":"dsh-win32","joined":"\\dsh\\home\\AGENTS.md",
          "fsReadOk":true,"fsErr":""}
```
`envCompat=undefined` 是预期结果：页面已不再注入兼容开关，Windows 身份由宿主在 Worker 内安装。

### 4.2 WorkBuddy 路由（19 项，`wb_full_func_suite.js`）

`usage_fast/full` 200、`account-credits` 200、`accounts/refresh` 200、`probe/tps` 400 校验分支、`oauth?action=start` 200（CN 与 global）、`cli-live` 200、`cli-live` 预览前缀 200、`device-profile` 200、`device-sdk` 200（插件内 `realTier.platform:"win32"`、`bundle:"win32-x64"`）、`__save` 400 校验分支；插件方法闸 405 为 JSON（正常）。桥计数 `{"calls":21,"fallback":0,"errors":[]}`。

### 4.3 宿主回归

- 最终干净态（删除临时插件并 reload）：`webworker host: tree active (modules=961, data overlays=4, lazy archives=5)`；`registered 7 slots`；无 `WINFIX`、无 `Failed to load plugins`、无 plain-text `method not allowed`。
- 主对话 `textboxes=2`；通过 `发送消息` 按钮实际提交过一条提问（输入框被清空），但 WebView 的会话正文由虚拟化组件渲染，`innerText`/DOM 未取到助手答复文本，因此「问答内容」未被独立取证，仅确认输入框与发送链路可用。
- AI 身份核实：探针的同一段源码在核心模块中返回 `platform:'linux'`，全局 `process.platform` 亦为 `linux`；`tool-pwsh` 的 preset 条件因此与基线一致（仍禁用）。工具目录的 RPC 探针返回 404（该构建未提供该 RPC），未取得完整工具名清单，故「无 pwsh」以 preset 条件与全局平台为依据，而非目录快照。
- 未触碰 `write`/`python_run`/`read_image` 的源码；其工具注册路径未因本改动改变（全局平台仍为 linux，preset 条件与基线一致）。
- 设备上另有其他 agent 安装的 `billion-context` overlay，其条目因自身源码 `const require` 与 wrapper 参数冲突、`process.stderr.on` 缺失而导入失败；该 overlay 不在本次任务范围，未代为修改；WorkBuddy overlay 不受影响。

## 5. 兼容层与 AI 视角的隔离（重点）

- Worker 全局 `process.platform==='linux'`，`os.platform()==='linux'`，`path.sep==='/'`；`installProcessGlobal` 收到的是 `platformIdentity:'linux'`。preset 的 `!!js process.platform !== 'win32'` 因此继续把 `tool-pwsh` 排除；`app-boot` 的 `assertBundlePlatform` 继续按 linux 承认 `web`/`android` bundle，插件树完整启动。
- 系统提示 `ANDROID_PREVIEW_AGENTS_MD` 未改动，仍如实声明运行在 Android WebView Worker、无 PowerShell/真实注册表/桌面登录。
- 插件模块通过 `WorkerModuleLoader` 获得局部 `process`（`platform:'win32'`、`title:'dsh-win32'`、Windows 环境变量）与 Windows 面 `os`/`path`；`child_process` 与 pi-ai 的构造门控在**同步调用期间**通过 `withWindowsFace` 生效，调用后立刻恢复，其他模块不会观察到该标记。
- 单测 `plugin-platform.spec.ts` 直接对比同一段源码在插件模块与核心模块中的输出：插件 `win32`/`\`/`\r\n`，核心与全局 `linux`/`/`/`\n`。
- 因此 AI 看到的仍是真实 Linux/Android 平台与原有工具目录，不会因为兼容层而尝试调用 Win32 桌面能力。

## 6. 最终开关状态与使用方法

- **没有用户可见开关**；不存在 env/title 触发的 opt-in。Android Worker 的 Windows 面由宿主根据 overlay 包自动安装。
- 使用方法：按既有 `plugin_install_local` 流程安装插件 → 重载页面 → 该插件的 host bundle 自动获得 Windows 面。桌面 DSH 与 Web 预览（非 Android 宿主）行为不变。
- 需要临时关闭时，移除对应插件 overlay（`plugin.overlay.remove`），Worker 全局身份不受影响。

## 7. 仍有限制（如实）

- Windows 语义是模拟：无真实 Win32 API/注册表/GUI/PowerShell 解释器；`child_process` 仍只做程序名/参数映射到设备 shell，PowerShell cmdlet 不翻译；请求路径（pi-ai stream）仍 `ERR_FEATURE_UNAVAILABLE_ON_PLATFORM`。
- 凭据/桌面登录态不存在：`/usage` 仍 `signed-out`；签到、领福利、真实探测等未做端到端（避免花积分/伪造）。
- `path.win32` 极端 UNC/设备路径未穷举；`win32ToVfsPath` 只对含反斜杠或盘符前缀的路径生效，普通 POSIX 路径完全不变。
- 插件面依赖「overlay 的 `node_modules/<包名>/` 条目」识别插件；若未来部署方式改变，需在 `worker-host.ts` 更新识别规则。
- `withWindowsFace` 是同步作用域；插件在异步 continuation 中若延迟读取全局 `process.platform`，看到的是真实 linux（插件模块自身的局部 `process` 仍为 win32）。WorkBuddy 的 platform 读取发生在模块/应用求值期，已验证生效。
- 全局 Windows 身份方案被放弃的原因已在 §1/§5 说明：它会跳过 `web`/`android` bundle 并误导 AI，属于不可接受的宿主回归。
