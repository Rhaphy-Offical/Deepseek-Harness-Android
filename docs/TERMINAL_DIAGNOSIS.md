# DSHA「终端 / 持久终端」只读诊断报告（2026-11-29）

> 范围：只读调研 + 修复方案。**未改源码、未构建、未安装、未 adb 改状态**。
> 工程：`D:\dsh plus\android`；上游：`D:\dsh plus\deepseek-harness-master\deepseek-harness-master`。
> 设备：CDP `127.0.0.1:9222` 页面 `http://127.0.0.1:3080/preview-app/preview.html`（标题「推荐几个dsh插件」），运行时 `0.2.2-rc.5-d520262`，Worker `worker-DKq6lPLl.js`。`adb` 不在 PATH（未使用 adb）。
> 方法：静态源码/RPC schema 核对 + CDP `Runtime.evaluate` 只读探针 + 复用历史权威扫描（`COMPAT_SCAN_2026_11_28.md`、其 `scan_out_*` 证据）。
> **结论定性**：约一半是**平台硬限制**（无 PTY/无交互式 stdin），约一半是**可修 bug / 接线缺口**（classic host 的 `terminal_send` 是桩、系统提示词虚假宣传、Worker 设备回退工具未被引导使用）。

---

## 0. 结论速览

| 维度 | 结论 |
|---|---|
| 真 PTY / 交互式持久 shell | **平台硬限制，不可修**：WebWorker 无 fork/exec、`node-pty` 被硬 stub，Android 宿主无 PTY |
| classic host 的 `terminal_*`（4 个已注册） | **可修 bug**：`terminal_send` 是固定文案桩（从不执行命令）、`terminal_list` 无 handler、`terminal_open` 只是后台任务；`PersistentShell` 已实现但**从未被调用** |
| preview Worker 的 6 个 PTY 工具 | **不注册**：`tool-terminal` 在 Worker 分支主动降级为单次 `terminal_exec`；服务层 `terminals`/`terminalController` 在册但模型工具层不是 6 件套 |
| Worker 设备回退工具（`terminal_exec` / `user_terminal_*`） | **当前已注册**（CDP console 实证），`device.shell.exec` 通道**实测可用**（`backend=adb-wireless`）；但属**单次命令、无持久状态**，且系统提示词从不提及它们、反而把模型引向 `bash`/`dev_run` → 模型基本不会用 |
| 用户体感「几乎完全无法使用」 | 主因：① classic host 里工具**广告存在但调用是空桩**；② Worker 里系统提示词明确说「设备 shell 是 minimal command channel，多步逻辑用 dev_run」，AI 被引导放弃终端；③ 真正的持久 PTY 在这台设备上不存在 |

---

## 1. 上游终端工具完整清单

### 1.1 服务层（无模型工具，提供能力）
| 包 | 暴露 | 作用 |
|---|---|---|
| `packages/terminal/terminal/src/index.ts` | `ctx.terminals` = `TerminalSessionService` | PTY 会话注册表：`registerBackend` / `spawn` / `startSend` / `read` / `signal` / `kill` / `list`；owner(Agent) 隔离；`:140-141` 无 backend 时抛 `NO_BACKEND` |
| `packages/terminal/terminal-bash/src/index.ts:187-241` | `BashTerminalBackend` | 真正的持久 shell PTY 后端；`:195` 默认 `ctx.subprocess.spawnTerminal(spec)`，`:213-220` 需要 `cwd/env/rows/cols/terminalType/graceMs`；`:28` `inject=['terminals','sandboxPolicy','subprocess','workingDirectory']` |
| `packages/shell/tool-bash-persistent`、`tool-pwsh-persistent` | 持久 bash/pwsh 工具 | 同属持久化 shell 家族 |
| `packages/subprocess/subprocess-local` | 子进程制造层 | 真实 OS 子进程 substrate（Worker 无此能力） |

### 1.2 模型工具层
| 工具 | 定义位置 | 说明 |
|---|---|---|
| `terminal_open` | `packages/experimental/tool-terminal/src/index.ts:196-231` | 从 backend 创建持久化、owner 隔离会话；参数 `type/name/cwd`；依赖真实 PTY backend |
| `terminal_send` | 同文件 `:233-335` | 向持久会话写文本+回车；等待 `stdin_read/inferred_idle/timeout/session_exit`；支持 `run_in_background` |
| `terminal_read` | 同文件 `:337-368` | 分页读取 retained 输出/滚动缓冲 |
| `terminal_signal` | 同文件 `:370-393` | 向前台进程组发 SIGINT/SIGTERM/SIGKILL/SIGTSTP/SIGHUP；shell 目标 SIGKILL 被拒 |
| `terminal_close` | 同文件 `:395-424` | 关闭会话并等待进程树清理 |
| `terminal_list` | 同文件 `:426-439` | 列出当前 Agent 拥有的会话 |
| `user_terminal_list` / `user_terminal_read` | `packages/experimental/terminal-panel/src/tools.ts:87` 等 | 桌面侧栏「人控制的终端」只读工具；设备上有 device-compat 替代 |
| `user_terminal_run` / `user_terminal_list` / `user_terminal_read` | `packages/experimental/terminal-panel/src/device-compat.ts:104-155` | **设备回退**：单次 `device.shell.exec` + Worker 内存 `Map<id, DeviceJob>` 记账，非交互式 |

### 1.3 Worker 关键分支（决定 6 件套消失）
`packages/experimental/tool-terminal/src/index.ts:154-185`：
- `isWorkerRuntime()`（`:159-167`）检测 `process.title==='dsh-webworker'` 或 `__DSH_DEVICE_TOKEN__` / `__DSHA_DIRECT_WRITE__`；
- Worker 下 `:176-185` **直接 `return`**，只调用 `installWorkerTerminalTool(ctx, maxResultBytes)` 注册**一个** `terminal_exec`，并写入系统提示词：
  > "In the Web Worker, terminal_exec runs one command on the Android device shell. There are no persistent sessions or interactive stdin; use dev_run for multi-step logic."
- `worker-device.ts:93-125`：`terminal_exec` 每次请求 `POST /api/device.shell.exec`，返回 `exitCode/stdout/stderr/backend`，不伪造成功。

`packages/experimental/terminal-bundle/src/index.ts` 只是 profile 层，条目在 `cordis.patch.yml`。`terminal-panel/src/device-compat.ts:104-110` 同样写入提示词：
> "On the Android device there is no sidebar PTY. One-shot device commands are recorded as jobs by user_terminal_run ... for interactive state use device_shell or terminal_exec."

---

## 2. DSHA 中的实际状态（两张运行时的对照表）

### 2.1 Classic host（`DshHostEngine.kt`，原生 Kotlin LLM 循环）
| 工具 | 注册 | 实际实现 | 判定 |
|---|---|---|---|
| `terminal_open` | ✅ `:1659-1664` | `:2142-2144` → `jobs.start(command, null, label)`，即**后台任务**，schema 却写 "Start a long-running command in the background"（措辞较诚实，但给模型的是 shell 会话预期） | 降级/误导 |
| `terminal_send` | ✅ `:1665-1670`（描述承诺「交互式 shell、保留 cwd 与变量、等价于桌面 bash/PowerShell 命令行」） | `:2145-2147` → **硬编码返回** `"后台任务不提供交互式 stdin，请使用新命令或 job_output 查看结果"`，**从不执行命令** | 🔴 **空桩，可修 bug** |
| `terminal_close` | ✅ `:1671-1674` | `:2148-2152` → `jobs.kill(session_id)` | 降级可用 |
| `terminal_list` | ✅ `:1675-1677` | **无 handler**（`grep` 仅命中定义行）；落入 `:2249` `else -> ToolOutcome("未知工具 terminal_list", true)` | 🔴 **可修 bug** |
| `persistentShell` | 无工具 | `:1819` `private val persistentShell = PersistentShell { dshCtl.run(it) }` —— **全文件仅此 1 处引用，从未调用** | 🔴 死代码 |
| 审批门禁 | `ApprovalPolicy.kt:55` `SHELL_TOOLS` 含 `terminal_open`/`terminal_send` | 二者走 `guarded(..., policyToolName="bash")` | 可修（属 c 类门禁，但真正失败在桩本身） |

`PersistentShell.kt` 本身是**可用的**最小持久 shell：`:53` `ProcessBuilder("/system/bin/sh")`，`:71-107` 每条命令追加唯一 marker、读 stdout 到 marker、保留 cwd/变量；`:75` 把 `dshctl` 交给 Kotlin 调度；`:109-122` close/list。**这是现成的修复素材**。

系统提示词虚假宣传：`AgentGuidance.kt:32`
> "terminal_open/terminal_send/terminal_close/terminal_list: an interactive shell session; terminal_send keeps cwd/variables."

与 `terminal_send` 空桩、`terminal_list` 未知工具直接矛盾 —— 这是「几乎完全无法使用」体验的直接来源之一。

### 2.2 Preview Worker（WebView，当前活动会话）
| 项 | 状态 | 证据 |
|---|---|---|
| `terminal_open/send/read/signal/close/list` 6 件套 | ❌ 不注册 | `COMPAT_SCAN_2026_11_28.md:63`：`user_terminal_run/terminal_exec` 未注册，Service 目录有 `terminals`/`terminalController` 但模型工具层无对应工具；`tool-terminal/src/index.ts:176-185` 的 Worker 分支直接 `return` |
| `terminal_exec` | ✅ **当前已注册**（本次实测） | CDP console 原文：`"tool-terminal: persistent PTY sessions need a desktop terminal backend; registering the device-backed terminal_exec tool instead"`（见 `_term_tool_probe_out.json` console 段） |
| `user_terminal_run/list/read` | ✅ **当前已注册**（本次实测） | CDP console 原文：`"terminal-panel: terminal-panel: the sidebar PTY controller is unavailable; registering device-backed terminal tools"` |
| `device.shell.exec` RPC | ✅ 实测可用 | CDP 直调：HTTP 200，`{"exitCode":0,"stdout":"TERM_PROBE_OK\n","stderr":"","backend":"adb-wireless"}`（证据 `_term_probe3.js` 输出） |
| 模型是否被引导使用终端工具 | ❌ 基本不会 | `webworker-runtime/src/android/capability-guidance.ts:25,46,47`：明示「用 bash 执行单条简单命令，用 dev_run 执行 JS/TS」「device shell is a minimal command channel... composite syntax NOT supported... For ANY multi-step logic... use dev_run」「bash + dev_run + dshctl cover the full device capability set」——**通篇不提任何 terminal 工具** |
| `window.__dsh` | 仅为 classic host shim | CDP：`{web,shell,fs,image,document,capability,dshctl,libs,npm}`，无 `tools` / 无 terminal |
| `dsh-rpc.json` | 仅 6 个 golden 方法 | `host.describe`、`dynamicCordisRunner/syncInspectManifest`、`settings.describe`、`dynamicCordisRunner/inventory`、`credentials.describe`、`agentPreset.list` —— **无 terminal/pty 相关 RPC**，即 RPC schema 里没有为终端预留任何方法 |

> 注：历史扫描说回退工具「未注册」，本次 console 证明它们现在会注册。两者不一致的最可能解释是 profile/overlay 组合在两次之间发生变化（当前页面已挂载 `terminal-bundle` 相关插件），或历史扫描的工具目录读取发生在注册前的另一会话。无论哪种，**当前注册的是回退工具而非 6 件套**，不影响本报告核心结论。
> 另一个活证据：本次创建的探测 session 通过 classic host 的 `session.history` 查询返回 `session/not-found`（Worker 会话与 Kotlin 会话引擎分离），所以我无法从该通道直接 dump 模型可见工具表；工具注册结论以 Worker console 原文 + 上游源码分支为准，未伪造。

---

## 3. 根因证据（区分「平台硬限制」与「可修 bug」）

### 3.1 平台硬限制（不可修）
1. **无真实 PTY**。`packages/experimental/webworker-runtime/src/node/external_packages/node-pty.ts:1-13` 明确：
   > "pseudo-terminals belong to the excluded surface… `export const spawn = notImplementedFail(MODULE,'spawn')` … `open = notImplementedFail(...)`."
   `packages/terminal/terminal-bash/src/index.ts:195,211` 依赖 `ctx.subprocess.spawnTerminal` 产出 TTY；Worker 里没有 TTY，`TerminalSessionService.spawn` 在 `:140-141` 会因无 backend 抛 `NO_BACKEND`。
2. **无 fork/exec 语义**。`webworker-runtime/src/node/builtin_modules/implemented/child_process.ts:3-15`：`spawn` 只是 Worker 自建 shell 进程（另一个 Web Worker），`:13-14` 明说 `execSync`/`fork` 不可能。子进程 ≠ PTY，无 controlling terminal、无 job control、无交互式 stdin。
3. **无交互式 stdin / 信号 / 侧栏终端接管**。设备的 shell 通道是「每条命令一次 RPC」：`DeviceTypertBridge.kt:155-174` 的 `device.shell.exec` 同步执行整条命令并返回退出码，没有可写的 stdin 流；`terminal-panel` 的桌面侧栏控制器在 Worker 里不可用（console 原文）。
4. **设备 shell 是 minimal channel**。`capability-guidance.ts:46`：复合语法（`for`/`while`/嵌套管道/函数）不支持。即便做了「持久会话载体」，也不能靠 `cd X && cmd` 这类复合语法可靠地模拟 cwd。

### 3.2 可修 bug / 接线缺口（可修）
1. **`terminal_send` 空桩**：`DshHostEngine.kt:2145-2147` 永远返回一句提示，不执行任何命令。模型按 schema 相信它会执行命令并保留 cwd/变量 → 调用后拿到纯文本提示 → 用户体感「终端完全不能用」。
2. **`terminal_list` 无 handler**：注册在 `:1675-1677`，但 `:2249` 落到未知工具。schema 广告了但调用必失败。
3. **`persistentShell` 死代码**：`PersistentShell.kt` 已实现 marker-framed 持久 `/system/bin/sh`（保留 cwd/变量），但 `DshHostEngine.kt:1819` 之后全文件无调用。这是最低成本的修复素材。
4. **系统提示词与实现相反**：`AgentGuidance.kt:32` 承诺交互式 shell；`capability-guidance.ts` 又完全不告诉 Worker 里存在 `terminal_exec`/`user_terminal_run`。结果：classic host 里 AI 反复撞空桩；Worker 里 AI 根本不知道有终端工具（或知道也没被鼓励用）。
5. **回退工具无持久语义**：`worker-device.ts:93-125` 和 `device-compat.ts:104-155` 都是无状态单次命令；`device-compat.ts:105` 的 `jobs` Map 只存输出快照，不存 cwd/env，因此「持久终端」在 Worker 里名存实亡。

### 3.3 不是根因的项（排除）
- **不是 RPC 没桥接**：`device.shell.exec` 实测成功，`backend=adb-wireless`（uid 2000 通道在线）。
- **不是审批门禁导致失败**：classic host 的 `terminal_*` 走 `guarded(..., policyToolName="bash")` 有审批语义，但真正失败点是空桩本身；Worker 的回退工具不注册独立审批。
- **不是「Worker 里 terminal 插件依赖被裁掉后完全没加载」**：插件加载并执行了降级分支（console 实证），只是降级成了单次工具。

---

## 4. 修复 / 降级方案（按优先级）

### P0-A（推荐，最低风险）：把 classic host 的 `terminal_*` 接到现成的 `PersistentShell`
- 动作：`DshHostEngine.kt:2142-2152` 把 `terminal_open` 改为 `persistentShell.open(label)`；`terminal_send` 改为 `persistentShell.send(session_id, command)`；`terminal_close` 改为 `persistentShell.close(id)`；补 `terminal_list` → `persistentShell.list()`。
- 这样得到的是**非 PTY 的持久 shell**：cwd/变量跨调用保留（marker framing），`dshctl` 仍由 Kotlin 调度，无需 root、无需 adb。
- 风险（如实标注）：
  - **无交互式 stdin**：依赖 stdin 的程序（readline/vi/top 交互态）会卡到 20s 超时；不能发 Ctrl-C/信号。
  - 后台守护进程会持有会话，需靠 `close()` 清理；marker 行理论上可能被命令输出伪造（UUID 随机，风险极低）。
  - 仍走 `guarded` 审批，需与 `ApprovalPolicy.SHELL_TOOLS` 口径一致。
- 若不想引入新语义：更保守的做法是**直接隐藏/移除这 4 个工具**，并把 `AgentGuidance.kt:32` 改成「终端不可用；单条命令用 bash，多步逻辑用 dev_run」。二者择一，不要保留现状。

### P0-B：修正系统提示词（两个运行时都要改）
- `AgentGuidance.kt:32`：删除「interactive shell / keeps cwd and variables」承诺；若采用 P0-A，改写为「持久 shell 会话：保留 cwd/变量，无交互式 stdin；需要交互程序时用 bash/dev_run」；若移除工具，明确写「无终端工具」。
- `capability-guidance.ts`：增补一节明确「`terminal_exec` / `user_terminal_run` 是单次设备命令（无持久会话、无 stdin），仅为兼容而存在；单条命令优先 `bash`，多步逻辑优先 `dev_run`」。这样 AI 不再盲目尝试 6 件套，也不浪费 token 探测不存在的 PTY。

### P1：Worker 设备回退工具「去误导」
- 保留 `terminal_exec` / `user_terminal_run`，但把 system-prompt 段落统一成一句话口径（见 P0-B），并在工具描述里加「This is not a persistent terminal」。
- 或在 web standard preset 里显式禁用回退工具（若产品上决定只保留 bash/dev_run），避免 AI 在两套单次命令工具间摇摆。

### P2：用 Worker 内存模拟「持久会话载体」（不改设备）
- 在 `device-compat.ts` 的 `jobs` Map 基础上扩展 `SessionCarrier { id, cwd?, env: Record<string,string>, history: DeviceJob[] }`：`user_terminal_run`/`terminal_exec` 接受可选 `sessionId`，把 cwd/env 作为**显式请求字段**传给设备侧（而不是靠 shell 复合语法）。
- 可行性边界：`DeviceTypertBridge.kt:157-174` 的 `device.shell.exec` 已接受 `args: {command, cwd?, timeoutMs?, env?}`：`:167-171` 把 `cwd` 限制在 SAF 工作区内，`:173` 用 `buildEnvPrefix(env)` 把环境变量前缀注入命令。**因此 cwd 与 env 的按调用传递都无需改设备/Kotlin，Worker 内存载体方案可行**。
- 命令历史可直接来自 Worker Map，零设备改动；`env` 的「跨调用保留」由 Worker 载体合并后每次显式下发实现，不依赖设备进程状态。
- 不提供：交互式 stdin、信号、前后台进程组、侧栏终端接管 —— 这些是平台硬限制，只能标注不支持。

### P3（不建议作为近期目标）：真 PTY parity
- 需要设备侧 PTY 实现 + 信号/进程组 + UI 侧栏，依赖宿主进程模型，无法在 WebWorker 内等价实现。PARITY.md:199 已有同结论。

---

## 5. 可修 bug vs 平台硬限制（最终判定）

| 问题 | 定性 | 是否可修 |
|---|---|---|
| `terminal_send` 返回固定文案、从不执行 | 实现桩 | ✅ 可修（接 `PersistentShell` 或移除工具） |
| `terminal_list` 未注册 handler | 接线遗漏 | ✅ 可修（一行分支） |
| `AgentGuidance` 承诺交互式 shell | 文档与实现相反 | ✅ 可修（改提示词） |
| Worker 提示词不提回退工具 | 引导缺失 | ✅ 可修（补一段） |
| Worker 回退工具无持久 cwd/env | 设计降级 | ✅ 可修（用 Worker 内存载体 + `device.shell.exec` 现成的 `cwd`/`env` 请求字段，零设备改动） |
| 真 PTY / 交互式 stdin / 信号 / 侧栏终端 | 平台能力缺失 | ❌ 不可修（硬限制） |
| PowerShell / pwsh 终端 | 设备无 PowerShell | ❌ 不可修（应如实禁用） |

---

## 6. 未测项（如实标注，未做即未做）

1. **未直接 dump 模型可见工具表**：本次通过 classic host `session.history` 查探测会话返回 `session/not-found`（Worker 会话与 Kotlin 会话引擎分离），因此「`terminal_exec`/`user_terminal_run` 当前已注册」依据是 **Worker console 原文 + 上游源码分支**，不是从 `Tool.listTools` 结果现场读取。历史权威扫描（`COMPAT_SCAN_2026_11_28.md`）给出的是另一时刻的「未注册」结论；两者差异已在 §2.2 注明。
2. **未逐个真机调用 `terminal_exec` / `user_terminal_run`**：只验证了它们依赖的 `device.shell.exec` 可用（`echo` 成功）；未通过模型调用确认 schema/结果渲染无误。
3. **未验证 `cd <dir> && cmd` 这类复合语法在设备 shell 上是否成立**：系统提示词明确说复合语法不支持（§3.1-4），因此 P2 采用 `cwd`/`env` 请求字段而非 shell 前缀；这两个字段虽在 `DeviceTypertBridge.kt:157-174` 源码中确认存在，但**本次未真机调用带 `cwd`/`env` 的 `device.shell.exec`**。
4. **未验证 `PersistentShell` 在真机上与 adb-wireless shell 并发时的稳定性**：仅源码审查（marker framing + 20s 超时 + close 清理）。
5. **未测设备掉线/重配对后回退工具的行为**：当前 `backend=adb-wireless` 在线；掉线时应走 `device.shell.exec` 的原生错误，不伪造成功（源码 `worker-device.ts:62-83` 已如此设计）。
6. **`terminal_*` 6 件套是否通过某些用户安装插件在设备本体（非 WebView）注册**：未安装/未改状态，无法确认；当前页面只在 Worker 中。

---

## 7. 证据索引

| 证据 | 位置 |
|---|---|
| 6 个 PTY 工具定义 + Worker 降级分支 | `packages/experimental/tool-terminal/src/index.ts:154-185,196-439` |
| `terminal_exec` 单次设备命令实现 | `packages/experimental/tool-terminal/src/worker-device.ts:41-125` |
| `user_terminal_*` 设备回退 + 内存 jobs | `packages/experimental/terminal-panel/src/device-compat.ts:1-155` |
| PTY registry / backend 契约 | `packages/terminal/terminal/src/index.ts:87-206`；`terminal-bash/src/index.ts:187-241` |
| `node-pty` 硬 stub | `webworker-runtime/src/node/external_packages/node-pty.ts:1-13` |
| `child_process` 只能 Worker shell 进程 | `webworker-runtime/src/node/builtin_modules/implemented/child_process.ts:3-15` |
| Worker 系统提示词「minimal command channel / 用 dev_run」 | `webworker-runtime/src/android/capability-guidance.ts:25,46,47` |
| classic host 终端 schema（广告） | `DshHostEngine.kt:1659-1677` |
| classic host `terminal_send` 空桩 / 缺 `terminal_list` | `DshHostEngine.kt:2142-2152`，`:2249` |
| `persistentShell` 构造但从未调用 | `DshHostEngine.kt:1819`（grep 仅 1 处） |
| 可用的持久 shell 实现 | `PersistentShell.kt:13-123` |
| 系统提示词虚假宣传 | `AgentGuidance.kt:32` |
| 审批门禁 | `ApprovalPolicy.kt:55` |
| RPC schema 无终端方法 | `assets/dsh-rpc.json`（仅 6 个方法） |
| 历史权威工具清单结论 | `_tools/COMPAT_SCAN_2026_11_28.md:16-17,55,63,71` |
| 本次 CDP：window 全局 shim | `_term_probe1.js` → shell 输出文件 `sh_22618...out`（`__dsh` 仅 web/shell/fs/…） |
| 本次 CDP：插件降级 console 原文 | `_term_tool_probe_out.json` console 段（terminal-panel / tool-terminal 两行 warning） |
| 本次 CDP：`device.shell.exec` 可用 | `_term_probe3.js` → `{"exitCode":0,"stdout":"TERM_PROBE_OK\n","backend":"adb-wireless"}` |
| 本次 CDP：session 引擎分离 | `_term_probe3.js` → `session/not-found` |

> 本次诊断新建的临时探针文件均位于 `_tools/`（`_term_probe1.js`、`_term_probe2.js`、`_term_probe3.js`、`_term_tool_prompt.txt`、`_term_tool_probe_out.json`），未触碰任何源码、preset、Kotlin 或设备状态。
