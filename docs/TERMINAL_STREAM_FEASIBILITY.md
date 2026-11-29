# DSHA 右侧栏终端升级可行性验证 + 流式终端实现报告

> 交付时间：2026-11-29。探索性工程，时间盒 90 分钟。
> 本次**只改源码 + 写报告**：未构建、未安装 APK、未 adb 改状态、未改 GitHub。构建/打包/真机验证由主 agent 统一执行。
> 工程：`D:\dsh plus\android`。

---

## 1. 可行性结论（先说结论）

**可行，但不是桌面 PTY 终端。**

- **真 shell 进程**：`PersistentShell.kt:53` 已经用 `ProcessBuilder("/system/bin/sh")` 在 **App 进程内**启动真进程并持有 stdin/stdout 管道（`:57-60`），`:32-45` 有常驻读取线程。它目前是「发一整行 → 读到 marker」的帧模型（`:76-106`），但底层就是普通字节流，**可以改造成持续读写**；本次实现没有改它，而是新写了一个面向流的 `TerminalStreamService`，避免破坏经典 host 的 `terminal_*` 工具语义。
- **uid / capabilities**：App 进程 fork 出的子进程是 **App UID**，不是 `adb-wireless` 的 uid 2000。证据：`DeviceShell.kt:29-32` 明确区分两条通道「无线调试 ADB → uid 2000」与「应用自身 UID → ProcessBuilder，权限等于 App 自身」；`:274-300` 的退路实现就是 `ProcessBuilder("/system/bin/sh", "-c", ...)`。因此新终端的能力上限 = App 自身（可访问自身私有目录、`/sdcard` 视授权而定；**不能**做 adb/root 级操作）。
- **流通道**：选 **方案 B：local WebSocket**（详见 §3）。`LocalDshHost.kt` 已有可用的 RFC6455 升级路由（`:1195-1244`）、帧编解码（`MuxSocket.kt:92-157`）、Origin 白名单（`:791-800`）和 `?token=` 门禁先例（`:1223-1231`）。新增一个端点即可，工程量可控。
- **诚实边界**：管道不是 TTY。没有 `isatty()`、没有前台进程组、没有信号、没有窗口大小。**vim/top/ssh 这类依赖 TTY 的程序不能按桌面语义工作**，Ctrl+C 不能中断已提交命令。因此本次交付的是「真 shell + 真流 + 原生 cwd/env + 行式交互程序可用」，**不是**「接近桌面终端的完全替身」。若主目标是 vim/top/ssh，应判定为**不可行并停手**（见 §6）。

---

## 2. 为什么不是方案 A（SSE/长轮询）

| 维度 | A：SSE + POST 输入 | B：WebSocket（选用） |
| --- | --- | --- |
| 复用现有 local server | 需新增 SSE 路由 + POST 路由，两条连接配对 | 复用已有升级路由和帧编解码，单条全双工连接 |
| addon-attach 形状 | 不匹配（addon 只接 WebSocket） | 天然匹配 `onData → send` / `message → write` |
| WebView 兼容性 | 依赖 `fetch` ReadableStream 持续解析，机型差异风险 | 浏览器原生 WebSocket，DSHA 已在用（events.mux / remote.mux） |
| 鉴权 | GET 带 token query + POST 带 header，两处门禁 | 只在握手阶段一次 `?token=` + Origin 白名单 |
| 断线感知 | 需轮询/超时 | `onclose` 直接感知并可降级 |

结论：B 的风险显著更低。

---

## 3. 实现方案与协议

### 3.1 Kotlin 侧

| 文件 | 作用 |
| --- | --- |
| `app/src/main/java/ai/deepseek/dsh/android/host/TerminalStreamService.kt`（新增） | 管理多个常驻 `/system/bin/sh`（App UID）会话；`redirectErrorStream(true)`；后台 `BufferedReader` 持续读 stdout 并把 chunk 推给订阅者；`write()` 写 stdin；`close()`/`closeAll()` 清理。无 marker、无 20s 超时、无「等命令结束」。cwd 由 shell 进程自己保存，`cd`/`export` 原生生效。 |
| `app/src/main/java/ai/deepseek/dsh/android/host/TerminalSocket.kt`（新增） | `/api/terminal.ws` 的 RFC6455 文本帧端点（帧编解码与 `MuxSocket` 同款，服务端帧不加掩码）；会话生命周期、输入转发、输出推送。 |
| `app/src/main/java/ai/deepseek/dsh/android/host/LocalDshHost.kt`（改） | 新增 `terminalStreams` 单例；WS 升级分支增加 `/api/terminal.ws`，**在 101 之前**用 `?token=<localToken>` 校验（否则等于先升级再补 401），沿用 `isAllowedWsOrigin`；`stop()` 时 `closeAll()`。 |

协议（JSON 文本帧）：

```
client → host  {"type":"open"}                       // 可带 "cwd"
               {"type":"input","data":"echo OK\n"}  // 写 stdin
               {"type":"close"} / {"type":"ping"}
host → client  {"type":"ready","sid":"..."}
               {"type":"output","data":"..."}        // stdout+stderr 增量
               {"type":"ended"} / {"type":"error","message":"..."} / {"type":"pong"}
```

鉴权：`ws(s)://127.0.0.1:3080/api/terminal.ws?token=<window.__DSH_LOCAL_TOKEN__>`；浏览器带 `Origin` 时由既有白名单只放行本机 3080。

### 3.2 页面侧

| 文件 | 作用 |
| --- | --- |
| `app/src/main/java/ai/deepseek/dsh/android/host/DeviceTerminalScript.kt`（改） | 优先连流端点；`ready` 后 `term.onData` → 行编辑器 → `{"type":"input"}` 写 stdin；`output` → `term.write()`（`\n`→`\r\n`）；断线/握手失败/token 缺失 → **降级回原命令面板**（`device.shell.exec` 单条 RPC），标题显示当前模式。 |

**没有新增 addon-attach 资产**：`@xterm/addon-attach` 只是 `terminal.onData → socket.send` 与 `socket message → terminal.write` 的胶水。本次用约 30 行自写 JS 桥实现同等语义（MIT 组件 xterm.js 仍沿用已有 `assets/device-terminal/xterm.js`），不引入新依赖、不碰 bundle。

**为何按整行写入而不是逐字符 attach**：管道没有 tty 行规程，逐字符转发会把退格变成字面 `\b`，shell 提示符也不回显。复用原行编辑器按整行提交，退格/历史/提示符均正确；读取 stdin 行的多轮程序（python / sqlite3 REPL 等）仍可连续使用。逐字符 raw 模式对 vim/top 无意义（缺 TTY），故不做假能力。

### 3.3 生命周期

打开浮层 → 建 WS → `open` → 宿主 fork shell → `ready` → 用户输入/输出流；关闭浮层（× / 遮罩 / `exit` 无特殊处理）→ 发 `close` + 关 WS → 宿主杀 shell；页面刷新/崩溃 → WS 断开 → 宿主清理；宿主 `stop()` → `closeAll()`。

---

## 4. 已做的静态/无设备验证

1. `node --check` 抽取后的注入 JS（21 KB）——语法通过。
2. Node + 桩 DOM / FakeTerminal / FakeWebSocket 冒烟测试（两条路径均通过）：
   - 流式：按钮 → 浮层 → WS URL 含 token → 发 `open` → `ready` 切换标题 → 输入 `echo OK\r` 只发**一条** `{"type":"input","data":"echo OK\n"}` → `output:"OK\n"` 写出 `OK\r\n` → 空闲计时器补提示符。
   - 降级：token 缺失 → 不建 WS → 标题切「命令面板」→ `device.shell.exec` 返回后提示符出现。
3. Kotlin 侧**仅源码审查**，未编译（按边界不构建）。主 agent 构建时请重点看 `TerminalStreamService.kt` / `TerminalSocket.kt` 与 `LocalDshHost.kt:29-33,1209-1232`。

---

## 5. 真机待验证项（主 agent 构建后）

1. WebView 能完成 `ws://127.0.0.1:3080/api/terminal.ws?token=...` 握手（Origin 白名单放行、401 路径正确）。
2. `echo hello` 有增量输出；`pwd` 为 App 私有目录；`cd /sdcard && pwd` 后提示符路径跟随更新（页面 `st.cwd` 在 `cd` 时更新）。
3. `export FOO=bar` 后 `echo $FOO` → `bar`（真 shell 进程内原生生效，不再靠命令前缀）。
4. 长输出/持续输出命令（如 `for i in $(seq 1 5); do echo $i; sleep 1; done`）能在命令结束前逐块看到输出——这是与命令面板的关键差异。
5. 行式交互：`python3` 或 `sqlite3`（若设备有）进入后连续输入多行并看到提示；`cat` 后逐行输入。
6. 关闭浮层后 shell 进程消失（`ps -A` 查不到对应 `/system/bin/sh`）；宿主重启后会话清空。
7. 老 APK / token 失效 / WS 被拦截时确实降级到命令面板，且不出现双重提示符。
8. 中文输出跨 UTF-8 chunk 边界是否完整（`BufferedReader` 已处理，仍需真机确认）。
9. 大量输出时是否有帧堆积/内存增长（当前无背压控制）。

---

## 6. 能力边界（能 / 不能）

**能**
- 真 `/system/bin/sh` 进程，stdin/stdout 持续流；cwd 与 shell 变量跨命令原生保留。
- `cd` / `export` / 管道 / 重定向 / 多语句一行等 shell 语法（由真 shell 解释，不再受旧「minimal channel」限制）。
- 命令输出产生即回显，不必等整条 RPC 返回；无 20s RPC 超时限制。
- 读取 stdin 行的交互程序可多轮使用；命令历史、退格、方向键由复用行编辑器提供。
- 流不可用时自动降级到原有单条 RPC 命令面板。

**不能（如实标注）**
- **不是 PTY**：无 `isatty()`、无 tty 回显/行规程、无前台进程组、无作业控制、无窗口大小传递。
- **vim / top / ssh 不可用**（依赖 terminfo / tty / `/dev/tty`）；不要宣称支持。
- **Ctrl+C 不能发信号**：管道里的 `\x03` 只是普通字节；只能关闭/重开会话来终止 shell，shell 启动的子进程可能残留（无进程组 kill）。
- 逐字符 raw 模式未实现（非 tty 下退格会变字面量，收益为负）。
- App UID 权限：不能做 adb-wireless（uid 2000）/root 级操作；`/sdcard` 访问受运行时权限影响；`dshctl` 是 Kotlin 内建命令，流模式下不可用（降级面板仍可用）。
- 提示符是「输出空闲 260ms」的近似；长时间无输出命令会提前出现提示符；交互程序自带提示符时会有额外 `$ `。
- token 出现在 WS URL query 中（本地回环 + 注入全局 + Origin 白名单；与现有 `remote.mux` 的 `?token=` 先例同级），不要发到任何远端。
- 会话表是 host 级全局，未按 Agent/会话隔离；当前只从页面浮层使用。

---

## 7. 改动文件清单

| 文件 | 操作 |
| --- | --- |
| `app/src/main/java/ai/deepseek/dsh/android/host/TerminalStreamService.kt` | 新增 |
| `app/src/main/java/ai/deepseek/dsh/android/host/TerminalSocket.kt` | 新增 |
| `app/src/main/java/ai/deepseek/dsh/android/host/LocalDshHost.kt` | 改（3 处：字段、WS 路由+握手鉴权、stop 清理） |
| `app/src/main/java/ai/deepseek/dsh/android/host/DeviceTerminalScript.kt` | 改（KDoc、stream 状态/桥/降级、onData 重构成 handleInput、close 清理、标题） |
| `app/src/main/assets/device-terminal/*` | 未改（仍用 xterm.js 6.0.0 + addon-fit；未加 addon-attach） |
| `InjectedScripts.kt` | 未改（主 agent 已接好 `DeviceTerminalScript.SCRIPT`） |

---

## 8. 建议主 agent 的验证口径

构建后按 §5 跑真机；若 §5.4（增量输出）与 §5.5（行式 REPL）通过，可对外表述为「设备终端支持真 shell 流、cwd/env 持久、行式交互程序」；**不要**表述为「支持 vim/top/ssh 的桌面级交互终端」。若真机发现 `ProcessBuilder('/system/bin/sh')` 在该设备上无法启动或被 SELinux 拒绝，则流模式会自动降级到命令面板，此时结论应为「命令面板已是当前环境的合理上限」，应停止进一步 PTY 尝试。
