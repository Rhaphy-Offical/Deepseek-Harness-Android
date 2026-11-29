# `subprocess-local: command "/system/bin/sh" is not an executable file` — 根因与修复

日期：2026-11-29。范围：**只读定位 + 改上游源码**；未构建、未安装 APK、未 adb、未碰触摸/侧栏/模型菜单/workspace/插件面板适配。

## 1. 根因

上一轮给 Worker 的 `node:os` shim 补了 `userInfo()`，Android 模式返回 `shell: '/system/bin/sh'`。这条链路随后被真正走到：

```
terminal.shells() / terminal.create()  (Client UI 或 Agent)
  → dsh-api-terminal-controller/src/shells.ts: resolveShell()
  → subprocess.terminalEnvironment()                  → defaultShell = '/system/bin/sh'
  → subprocess.resolveExecutable('/system/bin/sh')
  → packages/subprocess/subprocess-local/src/index.ts: isExecutableFile()
       stat('/system/bin/sh') + access(X_OK)
  → Worker VFS 里没有该条目 → 抛 SubprocessExecutableNotFoundError
```

抛出点证据：

- `packages/subprocess/subprocess-local/src/index.ts:196-198`（`lib/index.js:1554` 同一句）：
  `absolute ? "... is not an executable file" : "... was not found on PATH"`。
- 判定方式是 `isExecutableFile()`（`src/index.ts:380-384`）：`stat(path).isFile()` + `access(path, constants.X_OK)`。
- `packages/api/terminal-controller/src/shells.ts:12-22`：`resolveShell()` **没有**任何设备后端分支；它把 `terminalEnvironment().defaultShell` 当本地文件交给 `resolveExecutable()`。这就是"设备后端没走到"的原因——不是配置漏了，而是 `dsh-subprocess-local` 的可执行性判定只认 worker VFS。
- Worker 的真实命令执行面是 `packages/experimental/webworker-runtime/src/node/builtin_modules/implemented/child_process.ts:276-303`：`deviceBridgeEnabled()` 时 `bash -c`/`sh -c` 经 `deviceExec()` → `device.shell.exec`（uid 2000，无线 adb）。但 `shellScriptOf()` 原来只认**裸名** `bash`/`sh`，解析后的绝对路径 `/system/bin/sh` 会漏过这条设备分支。

结论：`/system/bin/sh` 在设备上是真文件，在 worker VFS 里不是；用 VFS 的 `stat/access` 去验证设备 shell，本身就是错误的验证域。

## 2. 修法（通用、最小、不造假）

没有在 VFS 里造假的 `sh` 占位文件，也没有把错误吞掉；改为让**验证域和执行域都落到设备 shell**。

### 2.1 给本地子进程提供者一个外部可执行性验证钩子

`packages/subprocess/subprocess-local/`

- `src/spawn.ts`：`SpawnInternals` 新增可选 `executableVerifier(path, signal?)`。约定：返回 `true` 表示该候选由外部执行域确认可执行，直接采纳；返回 `false` 保留原来的本地 `stat/access` 检查；**抛错原样向上传播**（设备 RPC 失败不能被伪装成"文件不存在"）。
- `src/index.ts: resolveExecutable()`：每个候选先问 verifier，再做本地检查。这是 seam 级的通用扩展，不写任何 Android 字样。

### 2.2 只在 Android Worker 接入设备 shell 后端

`packages/experimental/webworker-runtime/`

- `src/android/device-shell.ts`：新增 `DEVICE_SHELL = '/system/bin/sh'`（与 `os.userInfo()` 共用同一常量）和 `deviceExecutable(path, signal)`：通过 `device.shell.exec` 跑 `test -x '<path>'`，**只有设备返回 exitCode 0 才认可能执行**。
- `src/worker-host.ts`：在已有 `deviceBridgeEnabled()` 分支里，把 `ctx.subprocess.internals.executableVerifier` 接到上述函数，并且**只接管 `DEVICE_SHELL` 一个路径**；其他命令仍走 VFS 检查。没有 subprocess 服务时直接报错，不静默降级。
- `src/node/builtin_modules/implemented/os.ts`：`userInfo().shell` 改用 `DEVICE_SHELL` 常量，避免两处字符串漂移。
- `src/node/builtin_modules/implemented/child_process.ts`：`shellScriptOf()` 改为按 **basename** 识别 shell。于是 `/system/bin/sh -c <script>` 与 `bash -c` 一样走 `deviceExec()`，不再落到 worker 内置解释器。

### 2.3 为什么通用

- `executableVerifier` 是 `SpawnInternals` 的可选能力，语义是"执行域在别处时的权威验证"，不是针对某个插件名的补丁；桌面/Web 预览不注入它就**逐字保持原行为**。
- 设备判定是真实 RPC（`test -x`），不是硬编码返回 `true`，也不是往 VFS 塞假文件。
- 只对 `DEVICE_SHELL` 一个路径启用，避免把 workspace 内的 `stat/access` 语义改变。
- 执行侧复用已有的 `device.shell.exec` 桥（与 `terminal_exec`、`user_terminal_run`、`bash` 工具同一后端），没有新建第二套命令通道。

## 3. 修改文件

| 文件 | 变更 |
|---|---|
| `packages/subprocess/subprocess-local/src/spawn.ts` | `SpawnInternals.executableVerifier` 及契约注释 |
| `packages/subprocess/subprocess-local/src/index.ts` | `resolveExecutable()` 先问外部 verifier |
| `packages/subprocess/subprocess-local/tests/local.spec.ts` | 新增"外部验证通过 / 未通过 / verifier 抛错"回归 |
| `packages/experimental/webworker-runtime/src/android/device-shell.ts` | `DEVICE_SHELL`、`deviceExecutable()` |
| `packages/experimental/webworker-runtime/src/worker-host.ts` | Android 分支安装 verifier |
| `packages/experimental/webworker-runtime/src/node/builtin_modules/implemented/os.ts` | `userInfo().shell` 用共享常量 |
| `packages/experimental/webworker-runtime/src/node/builtin_modules/implemented/child_process.ts` | `shellScriptOf()` 支持绝对路径 shell |
| `packages/experimental/webworker-runtime/tests/android/device-bridge.spec.ts` | 新增绝对路径 shell 走设备 RPC、设备 `test -x` 两项回归 |

## 4. 验证证据（已执行，未构建/未安装）

在上游仓库 `deepseek-harness-master` 执行：

```
pnpm exec vitest run packages/experimental/webworker-runtime/tests/android/device-bridge.spec.ts
  → 1 file passed, 7 tests passed  (原 5 项 + 新增 2 项)

pnpm exec vitest run packages/experimental/webworker-runtime/tests/node/win-compat-platform.spec.ts \
                    packages/experimental/webworker-runtime/tests/node/node-stubs.spec.ts
  → 2 files passed, 49 tests passed  (os.userInfo / CJS interop 未回归)

pnpm exec tsc --noEmit -p packages/experimental/webworker-runtime/tsconfig.json       → 无错误
pnpm exec tsc --noEmit -p packages/subprocess/subprocess-local/tsconfig.json           → 无错误
```

> PowerShell 会把 vite 的 `vite-tsconfig-paths` 弃用提示当 stderr 报成 Exit code 1；上面每行输出的 vitest 汇总均为 passed。

`packages/subprocess/subprocess-local/tests/local.spec.ts` 在 Windows 上被 `vitest.config.ts:44-51` 明确排除（POSIX-only），本会话未执行；新增用例由主 agent 在 Linux CI 覆盖。

## 5. 主 agent 构建后应复测

1. 统一构建 `build:artifacts` 并重建 worker bundle / APK（本次只改 `src`，`lib/` 与 assets 里的旧 bundle 不含修复）。
2. 真机打开 WebView 预览：Client UI 终端页 / `terminal.shells()` 不再出现 `"/system/bin/sh" is not an executable file`。
3. `device.shell.exec` 收到一次 `test -x '/system/bin/sh'` 探针（exitCode 0），随后 shell 解析得到 `/system/bin/sh`。
4. 触发 `/system/bin/sh -c <cmd>`（或 `bash -c`）时，命令走设备 RPC，输出带真实 `backend`（`adb-wireless` / `app-uid`），不是 worker 内置解释器。
5. 回归：桌面/Web 预览（未启用 device bridge）的 `resolveExecutable` 行为不变；`os.userInfo()` 的 Android 与 Windows 兼容两组断言仍通过。

## 6. 限制

- 只消除"VFS 验证设备 shell"这一处错误。Worker 里 `dsh-api-terminal-controller` 的 `spawnTerminal()` 仍走 `node-pty` stub（明确报未实现）；侧栏 PTY 在 Worker 下本来就不存在，`terminal-panel` 的 Worker 分支早已改为设备端一次性 `terminal_exec` / `user_terminal_run`。**持久 shell 以 Kotlin classic host 的 `terminal_open/send/close/list` → `PersistentShell` 为准**，本修复不改变这个口径。
- `deviceExecutable()` 每次解析都会发一次 RPC，没有缓存；终端 shell 解析不是高频路径，故未引入额外共享状态。
- 未改 `dsh-api-terminal-controller` 的公共契约（没有新增配置/远程方法）；`resolveShell()` 仍然"验证后返回"，只是验证由执行域的提供者决定。
- 未构建、未安装、未 adb；未验证真机端到端结果。
- 未触碰 GitHub、触摸/侧栏/模型菜单/workspace/插件面板适配代码。
