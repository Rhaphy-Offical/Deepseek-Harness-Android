# Android 右侧栏「新建终端」— device-backed 设备终端

> 交付时间：2026-11-29。本文只改源码与报告，**未构建、未安装、未 adb**。构建/打包由主 agent 统一执行。
> 目标：用户明确拒绝「拦截按钮显示不可用」，要求按钮真能用，且优先用开源组件。

---

## 1. 结论与方案选择

**采用方案 B：页面侧注入脚本 + MIT 开源 xterm.js UMD 资产 + `device.shell.exec` RPC 后端。**

- 按钮不再被拦截成「不可用提示」；点击后打开一个真实的终端浮层：xterm.js 负责终端渲染/输入，`onData` 接入行编辑器，回车把命令交给设备 shell 执行，stdout/stderr 写回 xterm.js。
- 保留 `cd` / `export` / `unset` 的跨命令状态（页面内存 cwd + 命令前缀），`history` 上下箭头，`clear`，`exit`，Ctrl+C。
- 不改上游 TS、不重建 Worker bundle / VFS image / client bundle：主 agent 只需重新编译 Kotlin 并把 3 个静态资产打进 APK。这是改动面最小、最不容易和主 agent 其他改动冲突的路径。

**为什么不选上游方案 A**：`TerminalScreen` 本身只是展示层，它依赖 `TerminalView`（`packages/api/terminal-controller/src/client/model.ts`）和 Worker 侧 `BrowserTerminal`（`packages/api/terminal-controller/src/terminal.ts`）。`BrowserTerminal` 的 PTY 来自 `subprocess.spawnTerminal()`，而 Worker 的 node-pty 是硬 stub；要让它跑起来必须实现一个 device-backed `SubprocessTerminalHandle`，并且 `BrowserTerminal` 依赖的 `@xterm/headless` 在现有 `preview-app/preview/worker-DURRNmAo.js` 里并不存在，需要重建 Worker bundle + VFS 插件镜像 + 客户端产物。同时现有 APK `assets/plugins/` 里也没有 `dsh-client-ui-sidebar-terminal` 的 client.js。改动/重建面过大，不适合本次时间盒，故退到方案 B。

---

## 2. 现成开源方案调研

`websearch` 工具本次返回 HTTP 402（额度不可用），改为直接抓取项目主页与源码文件。结论如下：

| 项目 | URL | 许可证 | 形态 | 对本场景的适配性 |
| --- | --- | --- | --- | --- |
| xterm.js / `@xterm/xterm` | https://github.com/xtermjs/xterm.js | MIT | 纯前端终端模拟器，零运行时依赖；v6.0.0 已随 DSHA Web 客户端打包 | **选用**。官方标准用法就是 `pty.onData(data => term.write(data))` / `term.onData(data => pty.write(data))`；我们只把 `pty` 换成行缓冲的设备 shell 适配器。 |
| `@xterm/addon-attach` | https://github.com/xtermjs/xterm.js/tree/master/addons/addon-attach | MIT | 官方 addon，`terminal.onData -> socket.send`，socket message -> `terminal.write` | **不适用**：源码明确只接 `WebSocket`，并要求 `socket.readyState === OPEN`。DSHA 只有 HTTP RPC，无持续字节流。 |
| `@xterm/addon-fit` | https://github.com/xtermjs/xterm.js/tree/master/addons/addon-fit | MIT | 自适应容器尺寸，1.5KB UMD | **选用**，随浮层 resize 调用 `fit()`。 |
| ttyd | https://github.com/tsl0922/ttyd | MIT | C/libuv 服务端 + xterm.js，WebSocket 转发 PTY | **不适用**：必须有原生 PTY 与双向 WebSocket。 |
| GoTTY | https://github.com/yudai/gotty | MIT | Go + hterm/xterm.js，WebSocket 转发 TTY | **不适用**：同上；`-w` 才允许写 TTY，仍是 PTY 字节流。 |
| Wetty | https://github.com/krishnasrinivas/wetty | MIT | Node SSH/login + xterm.js + websocket | **不适用**：需要 SSH/PTY。 |
| WebSSH2 / webssh / TermPair / Portainer 等 | xterm.js README 的 Real-world uses 列表 | 多为 MIT | 均为 WebSocket/SSH/PTY 架构 | **不适用**。 |

**关键判断**：所有成熟「浏览器终端」项目的服务端都建立在 **PTY + WebSocket 全双工字节流** 之上；DSHA 的 `device.shell.exec` 是**单次 HTTP RPC、无 stdin 流、无 PTY**，因此没有一个现成后端能直接接上。唯一可复用的现成开源件是 xterm.js 前端（MIT），后端只能用 xterm.js 官方 onData/write 模式配一个轻量「命令行 shell 适配器」（browser REPL over RPC）。这不是从零写终端模拟器：终端协议、渲染、输入、IME、滚动全部由 xterm.js 提供，自研部分只有约 200 行的行编辑 + RPC 桥。

---

## 3. 实现细节

### 3.1 开源组件用法

从本地已安装依赖取 **同一版本**（与 DSHA Web 客户端一致），以 UMD 形式复制到 APK assets，用 `<script>` 动态加载，暴露全局 `Terminal` / `FitAddon`：

- `@xterm/xterm@6.0.0` `lib/xterm.js` → `assets/device-terminal/xterm.js`（MIT）
- `@xterm/xterm@6.0.0` `css/xterm.css` → `assets/device-terminal/xterm.css`（MIT）
- `@xterm/addon-fit@0.11.0` `lib/addon-fit.js` → `assets/device-terminal/addon-fit.js`（MIT）

浮层初始化：`new Terminal({cursorBlink:true, scrollback:2000, minimumContrastRatio:4.5, theme:{...}})` → `loadAddon(new FitAddon())` → `open(host)` → `fit()` → `term.onData(onData)` → `term.write()` 回显。浮层底部常驻说明「非交互 PTY」，避免误导。

若资产加载失败（例如主 agent 漏拷），脚本自动退回纯文本 `<pre>+<input>` 模式，命令通道仍然可用。

### 3.2 device-backed 连接适配器

后端不是 Worker 的 PTY controller，而是页面主世界直接调用的本地 RPC：

```
POST /api/device.shell.exec
headers: content-type: application/json, X-Dsh-Local-Token: window.__DSH_LOCAL_TOKEN__
body: { type:'client-request', rpcId, method:'device.shell.exec',
        payload:{ args:{ command, cwd } } }
response: { type:'server-response', result:{ ok:true, value:{exitCode,stdout,stderr,backend} } }
```

- 服务端入口：`LocalDshHost.kt` → `DeviceTypertBridge.shellExec()` → `DeviceShell`（与 `bash` / `user_terminal_run` 同一设备 shell 后端，`cleanCwd` 支持 cwd）。
- token 来自 `localTokenScript()` 注入的 `window.__DSH_LOCAL_TOKEN__`；若 `window.__DSH_TRANSPORT__.fetch` 存在则复用它，否则用 `window.fetch`。
- 行编辑器（xterm `onData`）：可打印字符回显；`\r` 执行；Backspace/Ctrl+A/Ctrl+E/左右箭头；上下箭头历史；Ctrl+C/Ctrl+D 取消当前输入；Ctrl+L 清屏。
- 状态：`st.cwd` / `st.home` / `st.env` / `st.history`。首次打开执行 `pwd` 取得 home；`cd` 用目标 cwd 再执行 `pwd` 校验后更新；`export/unset` 改 `st.env`，之后每条命令前缀拼 `export KEY='val'; `，因此导出的变量对设备命令真实生效。
- 输出：`stdout` 直接 `write`（`\n`→`\r\n`），`stderr` 红色，非 0 退出码显示 `[exit N]`。

### 3.3 真实能力边界（如实标注）

**能**：执行任意单条设备 shell 命令并回显 stdout/stderr；`cd` / `export` 跨命令保留；命令历史；多行输出/ANSI 颜色；自适应尺寸；关闭/重开。

**不能（非真 PTY）**：
- 没有 stdin 流：交互式程序（`vim`、`top`、`ssh`、`python` REPL、密码提示）无法使用；命令必须一次写完再回车。
- 没有信号：Ctrl+C 只清当前输入行，**不能中断已提交的设备命令**。
- 没有伪终端语义：无 tty 检测、无窗口大小传给子进程、无前台进程组、无作业控制。
- `env` 仅通过 shell 命令前缀模拟，不是进程环境继承；未实现 `unset` 以外的高级 shell 语法。
- 命令在 App UID / 无线 ADB shell 后端执行；`js.shell.*` 路径可能受 ApprovalPolicy 门禁，本脚本直接走 `device.shell.exec`（本机 token 门禁），不额外弹审批。
- 每条命令独立进程，后台进程不随浮层生命周期管理；关闭浮层不会杀掉命令启动的后台进程。
- 输入行超过一列宽时，整行重绘只擦当前显示行，超长折行可能有残影（典型终端行编辑器的已知限制）。

---

## 4. 改动文件

| 文件 | 操作 | 说明 |
| --- | --- | --- |
| `android/app/src/main/java/ai/deepseek/dsh/android/host/DeviceTerminalScript.kt` | **新增** | 注入脚本：按钮接管 + xterm.js 浮层 + 行编辑器 + device.shell.exec 适配器。 |
| `android/app/src/main/assets/device-terminal/xterm.js` | **新增**（488,663 B） | MIT 开源 xterm.js 6.0.0 UMD。 |
| `android/app/src/main/assets/device-terminal/xterm.css` | **新增**（7,112 B） | 同版本样式。 |
| `android/app/src/main/assets/device-terminal/addon-fit.js` | **新增**（1,521 B） | MIT 开源 @xterm/addon-fit 0.11.0 UMD。 |
| `android/app/src/main/java/ai/deepseek/dsh/android/host/TerminalPanelGuardScript.kt` | **请主 agent 删除** | 拦截按钮显示「不可用」的旧降级，与新方案冲突。 |
| `android/app/src/main/java/ai/deepseek/dsh/android/host/InjectedScripts.kt` | **请主 agent 修改（我未改，避免冲突）** | 见下方接线指令。 |
| 上游 `deepseek-harness-master/packages/**` | 未改 | 方案 B 不需要重建 Worker / client bundle。 |

### 4.1 主 agent 接线指令（必做，否则按钮仍被拦截）

1. 删除文件 `android/app/src/main/java/ai/deepseek/dsh/android/host/TerminalPanelGuardScript.kt`。
2. 在 `InjectedScripts.kt` 中把第 63 行
   ```kotlin
             TerminalPanelGuardScript.SCRIPT + "\n" +
   ```
   替换为
   ```kotlin
             DeviceTerminalScript.SCRIPT + "\n" +
   ```
3. 同文件 KDoc 第 31–32 行的 `- TerminalPanelGuardScript.SCRIPT：...` 两条注释改为描述 `DeviceTerminalScript.SCRIPT`（或删除这两行）。

> 若暂时保留 Guard 文件但不接线，务必把 `InjectedScripts.ALL` 里的 Guard 那一行去掉——两者并存时 Guard 会先 `stopImmediatePropagation`，浮层打不开。

---

## 5. 验证方式（主 agent 构建后）

1. 真机打开 DSHA，右侧栏点「新建终端」；应直接弹出「设备终端 · device shell」浮层，**不再出现「不可用」toast**。
2. 浮层内依次执行：
   - `pwd` → 输出设备绝对路径；
   - `echo hello` → 回显 `hello`；
   - `cd /sdcard && pwd` → cwd 变化，提示符路径随之变化；
   - `export FOO=bar` 然后 `echo $FOO` → 输出 `bar`（证明 env 前缀生效）；
   - `history` → 列出上面几条命令；上下箭头可回填；
   - `ls /sdcard` → 真实设备目录；
   - 一条不存在命令 → 红色 stderr + `[exit N]`。
3. 关闭/重开浮层：历史与 cwd 在本页面会话内保留；刷新页面后重置（内存状态，符合设计）。
4. CDP console 检查：无 `node-pty.spawn is not available`，`/api/device.shell.exec` 返回 200。
5. 断网/本地 token 失效时：浮层显示错误字符串而不是假成功。

本次仅完成源码级验证：
- `node --check` 通过（从 Kotlin raw string 抽取的 JS，16,255 字节，语法合法）；
- Node + 桩 DOM/FakeTerminal 冒烟测试通过：按钮 → 浮层 → 输入 `echo OK` → RPC `command="echo OK"`、`cwd="/sdcard/dsh"` → stdout 回写 → 提示符出现；
- 第二轮测试确认 `export` 前缀与历史回填路径：`command="export FOO='bar'; echo $FOO"`。
- 未做真机验证（按边界不 adb / 不安装）。

---

## 6. 限制与风险

- 浮层固定 `z-index:2147483000`，可能与同样最高层级的新浮层竞争；点击遮罩空白处或右上角 × 关闭。
- 终端输入依赖 WebView 的 `<textarea>`（xterm.js 内部）；中文 IME 组合输入个别机型可能分段提交，已按字符逐字回显处理。
- 资产通过相对路径 `/device-terminal/*` 加载；若主 agent 改用非根路径部署，需要同步改 `DeviceTerminalScript.SCRIPT` 里的 `BASE`。
- 本方案绕开「新建终端」的上游 tab（PTY）流程，因此会话历史里不会出现 PTY terminal tab；这是有意的，因为 Worker 的 PTY 根本不存在。
- 若未来上游修复 Worker PTY，应优先切回方案 A 并移除本脚本。
