# 经典 host（Kotlin）预设假切换 / 终端空桩修复报告

> 日期：2026-11-29。范围：仅改 Kotlin 源码。**未构建、未安装 APK、未 adb、未改 Worker TS / 插件适配器 / 模型菜单 / 悬浮窗 / 触摸注入 / workspace。**
> 依据：`_tools/ANDROID_ADAPT_AUDIT_PRESETS.md`、`_tools/TERMINAL_DIAGNOSIS.md`。
> 说明：工程内 `android/app/...` 与 `_public/app/...` 两份 Kotlin 源码树修复前逐字节一致（SHA256 相同）。为避免两树分叉，本次对两棵树的同名文件做了完全相同的修改，改后哈希再次核对一致。

## 改动文件

| 文件 | 说明 |
|---|---|
| `android/app/src/main/java/ai/deepseek/dsh/android/host/DshHostEngine.kt` | 两项修复的主战场 |
| `android/app/src/main/java/ai/deepseek/dsh/android/host/AgentGuidance.kt` | 终端能力口径改为如实描述 |
| `_public/app/src/main/java/ai/deepseek/dsh/android/host/DshHostEngine.kt` | 与上面逐字节同步 |
| `_public/app/src/main/java/ai/deepseek/dsh/android/host/AgentGuidance.kt` | 与上面逐字节同步 |

未修改 `PersistentShell.kt`（现成实现直接可用）、`ApprovalPolicy.kt`、`dsh-rpc.json` 或任何 assets/JS bundle。

---

## 任务 1：预设"假切换"（P0）

### 修复前
`agentPreset.select` 只 `JSONObject().put("agentPreset", id)`；`buildMessages` 的 system prompt 固定为 `MOBILE_AGENT_PROMPT`；`toolSchemas()` 无 preset 参数；`read` 四个 id 返回同一段文本；PTC id 为 `code`，与上游 `ptc` 分叉。

### 修复后（保守方案：宿主默认 + 会话覆盖 + 真实模型输入差异）

1. **选择被真实记录**
   - 新增 `selectedAgentPreset`（`@Volatile`，从 `SharedPreferences["agentPreset.selected"]` 恢复）。
   - `agentPreset.select` 写入宿主默认并持久化；请求带 `sessionId` 时（client-connection 的请求 schema 确认会带该字段）同步写入 `session.agentPreset` 并 `saveState()`；无 `sessionId` 时回落到 `activeSessionId`。返回 `{agentPreset, applied:true}`。
   - `session.create` 会把显式 preset 归一后写入会话，未指定时用宿主默认；`loadState` 对历史 `code` 值做归一。

2. **system prompt 真实读取选择**
   - `buildMessages` 用 `effectivePreset(s)`（会话值优先、否则宿主默认）取 `PresetProfile`，把 `persona` + `toolNote` 以 `== AGENT PRESET ==` 段追加到 system prompt。
   - **`standard` 的 persona 为空串，不追加任何内容**——标准模式行为逐字不变，这是对现有行为的核心保护。

3. **工具集按 preset 过滤（仅 minimal，可一行回滚）**
   - `toolSchemas(presetId)` 对内置 schema 与实时 MCP schema 按 `hiddenTools` 过滤。
   - `standard` / `ptc` / `cordis` / 自定义 preset 的 `hiddenTools` 为空 → 工具集与改动前一致。
   - `minimal` 仅隐藏 `subagent`、`job_list`、`job_output`、`job_kill`（对应上游 minimal 不挂载 jobs 的口径），产生可观测的实际差异；不删除插件、模型、workspace 相关工具。

4. **`read` / `copy` 返回各 preset 的真实生效配置**
   - 新增四份 YAML 风格文档常量（standard/ptc/minimal/cordis），如实描述 persona 前缀、工具口径、执行后端与存储；`read` 按 id 返回对应文档，自定义 preset 仍返回用户内容。
   - `agentPreset.copy` 的源内容也改用同一文档（原 golden 列表没有 `content` 字段，实际一直回落到通用 prompt）。

5. **PTC id 对齐**
   - `agentPreset.list` 把 golden 中的 `code` 改为 `ptc`，并带 `aliases:["code"]`。
   - `canonicalPresetId` 把 `code` 归一为 `ptc`；`select` / `read` / `copy` / `loadState` / `session.create` 全走归一。
   - UI 兼容性已核对：bundle 的 `BUILT_IN_PRESET_KEYS` 仍用 `code`，但 `presetDisplayText` 对未知 id 回退到 `name`/`description`，golden 自带「PTC 模式」与描述，显示不受影响；`cordis` 入口判断不受影响。

---

## 任务 2：终端空桩（P0-A）

### 修复前
`terminal_send` 永远返回「后台任务不提供交互式 stdin」，从不执行命令；`terminal_list` 注册了 schema 但无 handler，落入未知工具；`PersistentShell` 只被构造、从未调用；`AgentGuidance` 反而宣传「交互式 shell」。

### 修复后（接现成 `PersistentShell`，非 PTY 但真实持久）

| 工具 | 新实现 |
|---|---|
| `terminal_open` | `persistentShell.open(label)`；可选 `command` 作为首条命令执行；返回会话 id |
| `terminal_send` | `persistentShell.send(session_id, command)`——真实执行，cwd/变量跨调用保留；`dshctl` 命令仍由 Kotlin 调度 |
| `terminal_close` | `persistentShell.close(id)`；失败时回退 `jobs.kill(id)` 兼容旧调用 |
| `terminal_list` | 新增 handler → `persistentShell.list().toString()`（`{id, running}`） |

- 4 个 schema 的描述改为如实：非交互式 `/system/bin/sh`、无 PTY / 交互式 stdin / 信号、依赖 stdin 的程序会超时；`terminal_open` 的 `command` 改为可选。
- `terminal_open` / `terminal_send` 保持 `guarded(..., policyToolName="bash")`，与 `ApprovalPolicy.SHELL_TOOLS` 口径一致；`terminal_close` / `terminal_list` 不新增门禁。
- `AgentGuidance.kt`：第 14 行「interactive terminal_open session」改为「persistent shell session」；第 32 行删除「交互式 shell / keeps cwd/variables」承诺，改为如实口径（持久非交互 shell、无 stdin/PTY/信号；单条命令用 bash，多步逻辑用 run_code/dev_run；preview worker 只有单次 device-backed 命令）。

---

## 验证方式（供主 agent 统一构建与验证；本 subagent 未执行）

1. **构建**：常规 `assembleDebug`（本任务边界禁止，留给主 agent）。
2. **预设 RPC**
   - `agentPreset.list` 返回 `ptc`（带 `aliases:[code]`），其余 3 个 id 不变。
   - `agentPreset.select({sessionId, agentPreset:"cordis"})` → `applied:true`；随后 `session.list` 该会话 `agentPreset="cordis"`。
   - 下一轮模型请求的 system 中出现 `== AGENT PRESET ==` 与 cordis persona；`agentPreset.read("cordis")` 返回 cordis 文档，与 `read("standard")` / `read("ptc")` / `read("minimal")` 内容互不相同。
   - `select("code")` 归一为 `ptc`；`read("code")` 同样归一。
   - `select("minimal")` 后发给模型的 `tools` 不含 `subagent` / `job_*`；切回 `standard` 后全部恢复，且 standard 的 system prompt 与改动前逐字一致。
3. **终端**
   - `terminal_open{label:"t1"}` 返回 id；`terminal_send{command:"cd /sdcard; pwd"}` 返回 `/sdcard`；再发 `pwd` 仍为 `/sdcard`（cwd 保留）。
   - `X=7; echo $X` → `7`；下一次 `echo $X` → `7`（变量保留）。
   - `terminal_list` 含 `t1`；`terminal_close` 后 list 不含。
   - 未知 session_id 的 `terminal_send` 返回明确错误文本（不会静默成功）。
   - 依赖 stdin 的命令在 20s 超时后返回「错误：terminal 命令超时」——这是预期行为，不是回归。
4. **回归**：standard 模式下无 `== AGENT PRESET ==` 段、工具集完整；模型菜单、workspace、插件、悬浮窗、触摸注入未触及。

---

## 限制 / 如实标注

- **平台硬限制未变**：无真正 PTY、无交互式 stdin、无信号/进程组、无侧栏终端。`PersistentShell` 用 `ProcessBuilder("/system/bin/sh")` 的 app-uid 进程，文件系统权限等同 app 自身（**不是** adb-wireless 的 uid 2000）；`dshctl` 仍由 Kotlin 调度。多步 JS/TS 逻辑请用 `run_code` / `dev_run`。
- `PersistentShell` 的会话表是 host 级全局 map，未按会话隔离；两个会话使用相同 `label` 时，第二次 `open` 会关闭前一个。
- `terminal_open` 的 label 直接作为会话 id 使用；建议模型使用返回的 id 调用 send/close。
- minimal 的工具过滤只隐藏 4 个工具；上游 minimal 的 Office 工具在本 host 本就不存在，无需再隐藏。
- `agentPreset.read` 返回的是**经典 host 真实生效配置**的 YAML 风格文本，不是上游 `presets/<id>.patch.yml` 的逐字副本（Android assets 中没有这些 YAML）。
- 未伪造不可用的能力：`cordis` 不提供完整 bundle-patch 生成（那是 preview host 能力），`ptc` 不提供 Node PTC runtime；system prompt 中已明确写出这些边界。
- 经典 host 允许在会话任意时刻切换 preset；上游 registry 限制为会话首轮之前。这是为保留现有 UI 行为做的简化。
- 自定义 preset 仍只在内存 map（`userPresets`），重启丢失；本次未扩大范围去改持久化（仅宿主默认选择做了 SharedPreferences 持久化）。
- 本 subagent 未做构建/安装/adb/真机验证，运行时结论需主 agent 确认。

---

## 回滚

最省事：从备份/版本控制还原上表 4 个文件（`android` 与 `_public` 两棵树同步还原）。

逐项回滚：

1. **预设**
   - 删除 `SharedPreferences` key `agentPreset.selected`（或忽略它）。
   - `agentPreset.select` 改回 `JSONObject().put("agentPreset", ...)` 回显；`buildMessages` 删除 `PresetProfile` 段；`toolSchemas()` 去掉 `presetId` 参数与 `appendVisible` 过滤；`agentPreset.list` 不再映射 `code`；`agentPreset.read`/`copy` 恢复为 `MOBILE_AGENT_PROMPT`。
   - 快速停用工具过滤：把 `presetProfile("minimal")` 的 `hiddenTools` 改为 `emptySet()` 即可，不影响其它改动。
2. **终端**
   - 4 个 handler 恢复：`terminal_open → jobs.start`、`terminal_send → 固定文案桩`、`terminal_close → jobs.kill`、删除 `terminal_list` 分支。
   - 4 个 schema 描述与 `AgentGuidance.kt` 第 14/32 行文案恢复原值。
   - `PersistentShell` 会重新变为未调用的死代码，但本身无副作用。
