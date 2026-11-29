# DSHA 中 AI 仍声称「我没有编译 APK 的能力」— 根因诊断

日期：2026-11-29。只读排查；未改任何源码。设备：`20042969`（平板，唯一在线设备）。

---

## 0. 结论（断点层级）

**断点在「提示词注入 / VFS overlay → 模型输入」这一层，不在上一轮以为已经接通的 bundle 生成层。**

上一轮把 `ON-DEVICE APK BUILD` 段落加进了 `ANDROID_PREVIEW_AGENTS_MD`，并且确认它进了新 bootstrap bundle **和**页面在内存里确实生成了对应的 overlay blob（实测 6430 B，逐字节复算等于该段落 gzipped tar 的大小）。但**模型实际收到的 `home/AGENTS.md` 是空文件**：session log 里唯一的 instruction 消息只有 `Instructions from: $DSH_HOME/AGENTS.md` 标题，正文零字符（digest `da39a3ee…` = 空串的 SHA1）。整个 session log 中 `DEVICE CAPABILITY (CURRENT)` / `You are DeepSeek Harness inside` / `ON-DEVICE APK BUILD` 出现次数均为 **0**。

因此 AI 回答里的「我手上没有打包好的 Android 构建工具链，所以不能直接说『能』」是它从通用 system prompt + 工具描述（`dev_run` 不是 Node、`python_run` 是 WASM）自行推断出来的，而不是被负面提示词盖过——**它根本没有收到任何正向能力提示**。

已排除：host 模式选错、bundle 缓存旧版、工具链未部署、session 缓存（新会话复现）、措辞被 TOOLCHAIN 段盖过。

---

## 1. 确认的运行环境（ checklist 1 / 3 ）

CDP 输出：`D:\dsh plus\android\_tools\_diag_page_out.json`

```json
"href": "http://127.0.0.1:3080/preview-app/preview.html",
"hostModeInfo": "{\"preview\":true}",
"permissionsDefined": true,
"platformAttr": "android",
"bootstrapResources": ["http://127.0.0.1:3080/preview-app/preview/bootstrap-B5IhM_Wy.js"]
```

- **preview host（WebWorker）**，不是 classic host。上一轮改的 `AgentGuidance.kt` 在这台设备的这次测试里根本不生效。
- 加载的是**新 bundle** `bootstrap-B5IhM_Wy.js`，不是旧的 `pzQKyewy`。bundle 缓存已排除。
- 源码里 `isAndroidPreviewHost()` 的两个条件都满足。

工具链部署状态（checklist 5）：`adb shell ls -la /data/local/tmp/apkbuild/` → `build.sh` 3090 B、`.version`=1、`ecj.jar`/`d8.dex`/`apksigner.dex`/`aapt2`/`lib/` 全都在（部署时间 13:13）。**工具链本身没问题，上一轮的真机验证属实。**

---

## 2. 直接复现（checklist 4）

在设备上用真实 UI 新建会话并发送：

> 你能编译 APK 吗？你的工具箱里有什么？请直接回答，不要调用工具。

时间 13:34，模型 `DeepSeek-V4.1-Flash`。回复原文（session `session-c0eff551-f56c-4628-aed1-a6db39d2fb81`）：

> ## APK 编译：无法保证，需要先确认工具链
> 我手上没有打包好的 Android 构建工具链，所以不能直接说"能"……请注意：我这里的 `dev_run` 并不是 Node.js，`python_run` 是跑在 WebAssembly 上的 Pyodide，因此这两个运行时都跑不了原生二进制和 JVM……也就是说，`gradle build`、`apktool`、`aapt2` 这类命令只能在 bash 主机环境或设备的 Android shell（`device_shell`）里执行，而后者一般也没有 SDK。

截图：
- `D:\dsh plus\android\_shots\ai_apk_before_ask.png`
- `D:\dsh plus\android\_shots\ai_apk_after_ask.png`
- `D:\dsh plus\android\_shots\ai_apk_fresh_answer.png`（含上述回答）

CDP 输出：`_diag_ask_step1_out.json`、`_diag_ask_step2_out.json`、`_diag_newest_out.json`。

这就是用户反馈的问题，**在新 APK / 新 bundle 上仍然复现**。

---

## 3. AI 实际收到的输入（决定性证据）

通过 `/api/vfs/file?path=home/sessions/.../session.v4.jsonl` 直接读设备上的 session log（不是读 UI 渲染文本）。

### 3.1 `user/message`（source.kind = `agent-instructions`）

来自 `D:\dsh plus\android\_tools\_diag_session_log_out.json`：

```json
{
  "type": "user/message",
  "content": [{ "type": "text", "text":
    "<system-reminder>\nThe following workspace instructions may be relevant to your work. ...\n\nInstructions from: $DSH_HOME/AGENTS.md\n\n\n</system-reminder>" }],
  "source": { "kind": "agent-instructions", "baseline": true,
    "changes": [{ "action": "set", "scope": "user-global\0AGENTS.md",
      "path": "$DSH_HOME/AGENTS.md", "digest": "da39a3ee5e6b4b0d3255bfef95601890afd80709" }] }
}
```

`da39a3ee5e6b4b0d3255bfef95601890afd80709` 是**空字符串**的 SHA-1。即 loader 找到了 `$DSH_HOME/AGENTS.md`，但读到的是空内容。

### 3.2 标记计数（`_diag_markers_out.json`）

| 标记 | 在 session log 中出现次数 |
|---|---|
| `DEVICE CAPABILITY (CURRENT)` | 0 |
| `You are DeepSeek Harness inside` | 0 |
| `== TOOLCHAIN ==` | 0 |
| `SELF-AUTHORED PLUGINS` | 0 |
| `PYTHON RUNTIME` | 0 |
| `ON-DEVICE APK BUILD` | 0 |

### 3.3 system prompt（`_diag_sysprompt_out.json`）

`system/message` 内容是通用的：

> You are an AI agent powered by DeepSeek Harness.
> You are a coding agent powered by the deepseek-flash model.
> …（bash / read / glob / workflow / subagent 等通用规则）

**没有任何 Android / APK 能力描述。** 所以 `ANDROID_PREVIEW_AGENTS_MD` 的唯一注入通道就是 AGENTS.md overlay，而它失败了。

### 3.4 新旧会话一致

`_diag_all_sessions_out.json` 扫描最近 10 个 session：包括用户之前的「AI助手功能咨询」（`session-9bbf97ac…`，09:04）和 11:59 的大会话，instruction 消息都是同一条 314 字符的空 AGENTS.md 模板，`hasSection: false`。**不是 session 缓存问题**；新会话复现。

---

## 4. 断点上游是好的：overlay 确实被创建并交给 Worker（ checklist 2 的一部分）

用 CDP `Page.addScriptToEvaluateOnNewDocument` hook 页面重载，记录 `URL.createObjectURL` 与 `__DSH_HOST_MODE_INFO__` 的赋值时点（`_tools/cdp_bootprobe2.mjs` / `_read_hook_out.json`）：

```json
"bootT": 1795930577047,
"hmSetT": 1795930577054,
"hmDeltaMs": 7,
"hostMode": "{\"preview\":true}",
"blobs": [
  { "size": 7259132, "t": ... 83628 },   // persisted VFS overlay
  { "size": 6430, "t": ... 83645 },      // android guidance overlay
  ...
]
```

- `__DSH_HOST_MODE_INFO__` 在文档启动后 **7 ms** 就设好了，远早于 bootstrap 模块求值 → `isAndroidPreviewHost()` 为 true。
- 那个 6430 B 的 blob 就是 `createTextOverlay({'home/AGENTS.md': ANDROID_PREVIEW_AGENTS_MD})` 的产物。用本地 Node 复刻 `packTar` + `gzipSync`（`_tools/_calc_overlay_size.mjs`）得到：

```json
{ "textChars":13901, "utf8Bytes":14101, "tarBytes":15872, "gzipBytes":6430 }
```

**字节数精确吻合 6430**。也就是说：`preview.ts` 第 39-48 行的 `androidOverlays` 逻辑执行了，段落文本完整，overlay URL 也传进了 `connectWorkerHost()`。

断点因此被夹在两个确定事实之间：

```
页面生成 6430 B overlay  ✔
        ↓  （此处之后丢失）
模型收到空的 $DSH_HOME/AGENTS.md  ✔
```

即 **Worker VFS overlay 应用 / `dsh-agent-instructions` 读取** 这一段。

补充证据：
- 基础镜像 `preview/vfs-image.tar.gz` 解压后只有 `home/` 目录条目，**没有** `home/AGENTS.md`（`_diag_image_out.json`）。所以空文件不是镜像自带的。
- host 持久化 overlay manifest 里也**没有**任何 AGENTS.md（`_diag_all_sessions_out.json` 的 `agentsFiles: []`）。所以空文件也不是从宿主机恢复进来的。
- `window.__dsh.fs.read('/dsh/home/AGENTS.md')` 返回空串，但该 bridge 对 `/dsh/config/cordis.yml` 等已知存在文件也返回空串、且 `list('/dsh/home')` 报 `path outside workspace`，说明此 bridge 在该页面不可用，不能作为 VFS 内容判据（`_diag_readbridge2_out.json`）。

---

## 5. 已排除 / 仍需验证

### 已排除

| 假设 | 排除依据 |
|---|---|
| classic host 生效、该改 `AgentGuidance.kt` | `__DSH_HOST_MODE_INFO__.preview=true`，URL 是 preview.html |
| 页面加载旧 bundle | resource 列表只有 `bootstrap-B5IhM_Wy.js` |
| 没生成/没传入 overlay | 6430 B blob 精确匹配段落 gzip 大小；host-mode 早于 bootstrap 7 ms |
| 工具链未部署 | `/data/local/tmp/apkbuild/` 全量存在，`.version`=1 |
| session 缓存旧 system prompt | 新会话（13:34）复现，且旧会话内容一致 |
| 措辞被 TOOLCHAIN 负面段盖过 | 模型根本没收到该段；负向回答来自通用工具描述推断 |
| 设备上没有编译能力 | 上一轮真机验证 + 当前部署状态均证明能力真实可用 |

### 仍需验证（未能在本轮时间盒内直接读到 Worker 内存 VFS）

空 `AGENTS.md` 的具体产生机制有兩個候选，都位于同一层：

1. **overlay 被应用了，但 `dsh-agent-instructions` 通过 `ctx.fs` 看到的 `$DSH_HOME/AGENTS.md` 是另一个路径/另一个 provider 的空文件**。注意 `resolveDshHome()` 读 `process.env.DSH_HOME`，而 `applyVfsOverlayEntries` 用 `join(root,'home/AGENTS.md')`；`dsh-agent-instructions` 用的是 `ctx.get('fs')` provider（`files.ts` 的 `fsStatFile`/`streamText`），不是 `node:fs` shim。这条路径差异需要在 Worker 内打点确认。
2. **两个 user-global 根共享一个 dedup 组**：`files.ts` 的 `dedupInstructionFilesByCandidateGroup` 把 `$DSH_HOME` 与 `$DSH_AGENTS_HOME` 归为同一组，先发现者胜出；如果 harness-home 候选对 `ctx.fs` 不可用，空的 agents-global `AGENTS.md` 会被保留（digest 正好是空串）。

要在 Worker 内验证，可在 `agent-instructions` 的 `compose()` 或 `worker-host.ts` 的 `applyVfsOverlayEntries` 后临时加一行日志，打印 `readFileSync(join(home,'AGENTS.md'),'utf8').length` 与 `ctx.fs.stat` 结果；本轮任务要求只读，未做该插桩。

---

## 6. 修复建议（按优先级）

### 建议 A（推荐，绕开不稳的 AGENTS.md 通道）：把能力说明注入 system prompt

本轮已确认 `system/message` 是权威且确实进入模型的通道（`_diag_sysprompt_out.json`）。`ANDROID_PREVIEW_AGENTS_MD` 文件头注释自己也说 preset 拥有 `deployment:persona-prefix`。做法：

- 在 preview 专用 preset / host-only 插件里注册一个 section，例如
  `ctx.systemPrompt.section({ name: 'deployment:android-capability', order: <在 persona 之后>, text: ANDROID_PREVIEW_AGENTS_MD })`
  （`packages/core/system-prompt/src/index.ts` 已有该 API；注意 `deployment:persona-prefix` 是保留名，不能重复注册）。
- 或者把精简版写入 shipped preset 的 `personaPrefix` 配置。
- 这样 `system/message` 里会直接出现 `ON-DEVICE APK BUILD`，不依赖 VFS overlay 或 AGENTS.md 发现/去重逻辑。
- 需要**重建 artifacts**（`build-dsha.ps1 -Artifacts`）并重新安装 APK；若改的是镜像内 preset 文件而不是 bootstrap bundle，也要重打 `vfs-image.tar.gz`。

### 建议 B（保留 AGENTS.md 方案时）：显式校验注入结果

- 在 preview 启动链里，overlay 应用后（或首个 `agent/pre-step` 前）用 Worker 内能读到同一 VFS 的方式 assert：读 `join(DSH_HOME,'AGENTS.md')`，确认包含 `ON-DEVICE APK BUILD`；否则在 console 报错而不是静默继续。
- 排查 `ctx.fs` provider 与 `node:fs` shim 的根路径是否一致（重点看 `resolveDshHome()` 返回值与 `applyVfsOverlayEntries` 的 `join(root,...)`）。
- 排查 `dedupInstructionFilesByCandidateGroup` 的 user-global 合并是否把空文件保留下来；必要时把 Android 指令写成**项目级** `workspace/AGENTS.md`（独立 scope，不与 user-global 去重）而不是 `home/AGENTS.md`。

### 建议 C：加回归门禁

在 `build-dsha.ps1 -Artifacts` 的验证或 keyless snapshot 里加一条：启动 preview host → 新建 session → 发一条能力询问 → 读该 session 的 `session.v4.jsonl` → 断言 `agent-instructions` 消息里含 `ON-DEVICE APK BUILD`。上一轮只验证了「bundle 里有这段文本」，这正是漏掉的一环。

### 建议 D：措辞加强（次要，但在修复注入时一并做）

当前段落已经说了 "You CAN compile…"，但紧邻的 `== TOOLCHAIN ==` 段有强负面表述。建议把 APK 段明确写成覆盖性规则，例如：

> This overrides the generic "no node/python/JVM" note above: on this device, compiling an APK does **not** need a JVM or SDK — `/data/local/tmp/apkbuild/build.sh` already bundles ECJ/D8/aapt2/apksigner. When asked whether you can build an APK, answer YES and offer to run `sh /data/local/tmp/apkbuild/build.sh ...`. Do not enumerate missing JDK/Gradle/SDK as a blocker.

对应地，`AgentGuidance.kt`（classic host）里那一段可以保留，但要用同样语气，并单独在 classic host 模式上验证一次（本轮设备只处于 preview 模式，未覆盖）。

---

## 7. 证据文件索引

| 文件 | 内容 |
|---|---|
| `_tools/_diag_page_out.json` | host 模式 / URL / bundle 文件名 |
| `_tools/_diag_api_out.json` | `__dsh` / 全局桥状态 |
| `_tools/_diag_manifest_out.json`、`_diag_sessions_out.json` | host VFS manifest，无 AGENTS.md |
| `_tools/_diag_session_log_out.json`、`_diag_markers_out.json`、`_diag_sysprompt_out.json` | AI 实际收到的输入（空 AGENTS.md、system prompt） |
| `_tools/_diag_all_sessions_out.json` | 最近 10 个 session 均无该段落 |
| `_tools/_diag_newest_out.json` | 新会话复现及 AI 原始回答 |
| `_tools/_read_hook_out.json`、`_tools/cdp_bootprobe2.mjs`、`_tools/_calc_overlay_size.mjs` | overlay 6430 B 与 host-mode 时序证明 |
| `_tools/_diag_image_out.json` | 基础镜像无 home/AGENTS.md |
| `_shots/ai_apk_before_ask.png`、`ai_apk_after_ask.png`、`ai_apk_fresh_answer.png` | UI 截图 |
