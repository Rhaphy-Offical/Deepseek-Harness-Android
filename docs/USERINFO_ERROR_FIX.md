# `(0,__dsh$m5.userInfo) is not a function` — 根因与修复

日期：2026-11-29。范围：只读定位 + 改上游源码；未构建、未安装 APK、未 adb。

## 1. 结论（一句话）

Worker 的 `node:os` shim 没有导出 `userInfo`，而终端链路上的
`@deepseek-ai/dsh-subprocess-local` 在决定默认 shell 时调用
`require('node:os').userInfo().shell`，得到 `undefined`，于是抛出 TypeError。

## 2. 符号映射与调用点（证据）

报错里的 `__dsh$m5` 是**插件/lib bundle 内部**的 esbuild 重命名别名，不是 worker bundle 自身。
（已确认 `worker-BVQkq8kt.js` 中既没有 `__dsh$m5` 也没有 `userInfo` 字样。）

从 VFS 镜像（`app/src/main/assets/preview-app/preview/vfs-image.tar.gz.bin`）解包出的实际产物：

| 位置 | 内容 |
|---|---|
| `node_modules/@deepseek-ai/dsh-subprocess-local/lib/index.js:5` | `const __dsh$m5 = require("node:os");` |
| 同文件 `:1626` | `terminalEnvironment()` → `process.env.SHELL \|\| (0,__dsh$m5["userInfo"])().shell \|\| undefined` |
| `node_modules/@deepseek-ai/dsh-api-terminal-controller/lib/index.js:83` | `resolveShell()` 在无显式 shell 配置时调用 `subprocess.terminalEnvironment(signal)` |
| 同文件 `:1454` | 终端重连/附着路径同样调用 `terminalEnvironment(signal)` |

上游源码对应位置：

- `packages/subprocess/subprocess-local/src/index.ts:13`：`import { userInfo } from 'node:os'`
- 同文件 `:294-298`：`terminalEnvironment()` 用 `userInfo().shell` 兜底默认 shell。

Worker 的 `node:os` 实现：

- `packages/experimental/webworker-runtime/src/node/builtin_modules/implemented/os.ts`
  原本只导出 `EOL/tmpdir/homedir/platform/type/arch/release/hostname/availableParallelism/cpus/totalmem/freemem/networkInterfaces/constants`，
  **缺少 `userInfo`**。
- `packages/experimental/webworker-runtime/src/node/builtins.ts:98` 把该模块作为 `node:os`
  的 factory；`module-loader.ts:372` 直接把 factory 结果交给 `require('node:os')`。
  因此缺失的命名导出在调用时才炸，报错点离根因很远。
- `_tools/WIN_COMPAT_REGRESSION.md:87` 早已把 `os.userInfo()` 记为“未覆盖”，本次即该缺口的实际触发。

## 3. 触发场景

终端工具/终端面板打开 persistent shell 且没有显式配置 shell 时：
`terminal_open` → `dsh-api-terminal-controller.resolveShell()` → `subprocess.terminalEnvironment()`
→ `LocalSubprocessRuntime.terminalEnvironment()` → `userInfo()` → TypeError。
上一轮把 classic host 的 `terminal_open/send/close/list` 接到 `PersistentShell`
后这条链路被真实走到，所以用户此刻才看到错误。

## 4. 修法（通用，不逐插件 hack）

在 `os.ts` 补齐 `userInfo()`，并同时挂到命名导出与 CommonJS 默认导出：

- 普通（Android）模式返回设备真实身份：
  `{ username: 'shell', uid: 2000, gid: 2000, shell: '/system/bin/sh', homedir: '/dsh/home' }`
  （`homedir` 复用 `DSH_HOME`，与 `os.homedir()` 一致）。
- Windows 兼容模式返回 Windows 形状值（uid/gid `-1`、`C:\Windows\System32\cmd.exe`、
  `winHome()`），与该 shim 其他平台相关成员的策略一致。
- `NodeFace` 类型把 Node 自带的多载 `userInfo` 换成单签名版本，
  保证 `satisfies NodeFace` 仍成立。

`plugin-platform.ts` 的 `windowsOsFace()` 以 `Object.create(osShim.default)` 为原型，
自动继承新增成员；覆盖安装（overlay）的第三方插件也一并受益，无需另改。

### 修改文件

- `packages/experimental/webworker-runtime/src/node/builtin_modules/implemented/os.ts`
- `packages/experimental/webworker-runtime/tests/node/node-stubs.spec.ts`（新增 `userInfo` 回归断言）
- `packages/experimental/webworker-runtime/tests/node/win-compat-platform.spec.ts`（兼容模式 + `require('node:os')` 断言）

## 5. 验证

已执行（未构建、未安装）：

```
pnpm exec vitest run \
  packages/experimental/webworker-runtime/tests/node/node-stubs.spec.ts \
  packages/experimental/webworker-runtime/tests/node/win-compat-platform.spec.ts
→ 2 files passed, 49 tests passed
```

断言覆盖：`os.userInfo()` 可调用、`os.default.userInfo` 存在（CJS interop）、
Android 返回值、`require('node:os').userInfo` 可调用、Windows 兼容模式返回值。

主 agent 统一构建后，新 worker bundle 应包含 `userInfo` 导出；
用同一终端场景（不配置 shell 直接 `terminal_open`）复测，控制台不应再出现
`(0,__dsh$m5.userInfo) is not a function`。

## 6. 限制

- 本次没有按边界构建/安装，修改只在源码；旧产物 `worker-BVQkq8kt.js` 仍不含 `userInfo`，
  必须重构建才会生效。
- `__dsh$m5` 是**每个 bundle 各自的别名编号**，在新 bundle 里编号会漂移；定位时应搜
  `userInfo`，不要死搜 `__dsh$m5`。
- 仅补 `userInfo`；`os.devNull`、`os.loadavg()` 等仍未覆盖，未顺带修改。
- 未改任何触摸/侧栏/模型菜单/workspace/插件面板适配代码。
