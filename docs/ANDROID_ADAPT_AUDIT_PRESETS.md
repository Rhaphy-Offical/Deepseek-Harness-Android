# DSHA 安卓适配审查 — Agent 预设 / 模式维度

> 审查日期：2026-11-29。时间盒 45 分钟。**只读审查**：未改源码、未构建、未装 APK、未发消息、未改 UI。
> 证据来源：上游源码 + 工程 assets/Kotlin 源码 + 既有报告 + 一次只读 CDP 取值（设备预览页 `http://127.0.0.1:3080/preview-app/preview.html`）。
> 只读 CDP 探针：`window.__DSH_TRANSPORT__.fetch` 调 `agentPresets/list` / `agentPreset.list`；不点击、不输入、不切换会话。

---

## 0. 结论摘要

1. **上游有 4 个内置 agent preset**：`standard`（标准模式）、`ptc`（PTC 模式）、`minimal`（极简模式）、`cordis`（**创造模式**）。它们不是代码里的 class，而是 `dsh-web-app` bundle 中的 `presets/<id>.patch.yml` 声明，由 `agent-preset-registry` 服务挂载。
2. **"创造模式" = `cordis` preset**，不是独立 persona 包；它在 preset 声明里带一个专属 persona 前缀 + `cordis_inspect` / `plugin_manager` / `plugin_market` / `dsh-doc` skill 等工具行，用于在对话中写 bundle 补丁来创建/覆盖 preset。
3. **预览 host（Worker 内真实 DSH）**：4 个 preset **全部已声明、全部挂载成功**（本次 CDP 实测 `agentPresets/list` 返回 standard/ptc/minimal/cordis，order 1–4，无 `broken`）。但既有报告显示**实际活动 preset 一直是 `standard`**，创造模式从未被真正切过去复测。
4. **经典 host（Kotlin `DshHostEngine`）**：`agentPreset.*` 是**静态 golden RPC 模拟**。`list` 返回 4 条（id 为 `standard/code/minimal/cordis`），`select` 只回显请求的 id，**不改 persona、不改工具集、不改 system prompt**；`read` 一律返回通用移动端 prompt。UI 上"选了创造模式"在本地 host 下不改变模型实际能力 —— 这是本维度最严重的退化。
5. **UI 下拉选项数量完整（4 个）**，但存在 id 漂移（`code` vs 上游 `ptc`）、旧版 UI bundle 缺少上游的"模式说明 / 如何使用"引导、以及"查看配置"读到的是通用 prompt 而非真实 YAML 组装。

---

## 1. 上游预设 / 模式清单

### 1.1 定义位置

| 项 | 上游位置 | 说明 |
|---|---|---|
| registry 服务 | `packages/preset/agent-preset-registry/src/index.ts:53-213` | `list()` / `remoteExportList()`（`Remote('list')`）、`resolve()`、`readDocument()`（`Remote('read')`）、`select()`（`Remote('select')`，:363-382） |
| 声明格式 | `packages/preset/agent-preset-registry/src/definition.ts:5-11` | `PresetDefinition { id, name?, description?, order?, plugins }` |
| 4 个内置声明 | `packages/bundle/web-app/presets/{standard,ptc,minimal,cordis}.patch.yml`；`packages/bundle/web-app/package.json:37-41,52-56` | 每个是一个 `@deepseek-ai/dsh-agent-preset` 行；`cordis.patch.yml:8-9` 为 `id: cordis, order: 4` |
| 默认 | `packages/bundle/web-app/cordis.patch.yml:642` 附近 `default: standard`；`agent-preset-registry/src/preset.ts:13-17` | `default` + volatile `selectedDefault` |
| 显示名映射 | `packages/client/ui-agent-preset/src/client/PresetGuideDialog.tsx:19-24`；`apps/web/tests/agent-preset-authoring.e2e.ts:46,52` | `standard/ptc/minimal/cordis` → 标准 / PTC / 极简 / 创造模式；e2e 断言「创造模式专注于定制 DSH」 |
| persona 服务 | `packages/preset/persona/src/index.ts`；各 preset 的 `persona` 行 | `dsh-persona` 提供 `{{model}}` 前缀 |

### 1.2 四个 preset 的能力差异（关键行）

| preset | persona 前缀 | 代表工具 / 行 |
|---|---|---|
| `standard` | `standard.patch.yml:14` — `You are a coding agent powered by the {{model}} model.` | shell（`tool-bash` `:21-28`）、fs/fs-search、subagent/workflow、skill、web、cordis inspect |
| `ptc` | PTC 专属 | Code Mode SDK（`run_code` 等在 PTC 下可达） |
| `minimal` | 固定 persona | 持久 shell + `read_image` + 自动压缩；**不挂载** Office / jobs（`bundle/web-app/README.zh.md:51`） |
| `cordis` | `cordis.patch.yml:15-17` — `...You help the user customize DeepSeek Harness itself.` | `tool-cordis` `:149-150`、`skill-filesystem` `:151-159`（`dsh-doc` skill）、`plugin-manager/tools` `:164-167`、`plugin-market/tools` `:168-170`、plan/compaction/delegation 组 |

### 1.3 "创造模式"到底是什么

- **不是** `packages/preset/persona` 里单独定义的 persona，也**不是** deployment profile；它是 **agent preset id `cordis`** 的中文 UI 名。
- 定义实体：`packages/bundle/web-app/presets/cordis.patch.yml`（整文件即一条 preset 声明）。
- 用途（上游原文）：`agent-preset-registry/README.zh.md:48` — "新建 preset 或覆盖内置 preset 都是 bundle 补丁……**创造模式在对话中编写这类 bundle**"；`ui-agent-preset/README.zh.md:30,38,40,54` — 设置页「创建/修改」与插件页「让 Agent 创建插件」都进入 `cordis` 草稿；analytics 将 `cordis` 映射为 `creator`（`ui-agent-preset/src/client/analytics.ts:11`）。
- 客户端能进入创造模式的前置条件（`ui-agent-preset/client.js:1179`）：`rows.some(row => row.id === 'cordis')`。

---

## 2. DSHA 实际可用清单（两套 host 必须分开看）

DSHA 同时存在两条完全不同的 preset 路径，不能混为一谈：

- **A. 预览 host / Worker**：`preview-app/preview/worker-*.js` 内运行真实 DSH + `webworker-runtime`，VFS image 中带 `dsh-web-app` 的 4 个 preset 补丁。
- **B. 经典 host / Kotlin**：`DshHostEngine.kt` 用 `dsh-rpc.json` golden 回复模拟 RPC。

| preset | 上游定义 | DSHA 预览 host（Worker 真实 registry） | DSHA 经典 host（Kotlin） | 判定 |
|---|---|---|---|---|
| `standard` 标准模式 | ✓ | ✓ 已挂载、默认（order 1） | ✓ 列表可见（默认）；实际能力见下"注" | 部分 |
| `ptc` PTC 模式 | ✓ | ✓ 已挂载（order 2） | ✗ **id 为 `code`**，与上游不一致 | 部分 |
| `minimal` 极简模式 | ✓ | ✓ 已挂载（order 3） | ✓ 列表可见；实际 composition 未实现 | 部分 |
| `cordis` 创造模式 | ✓ | ✓ 已挂载（order 4），**但未实测切换** | ✗ 仅在 golden 列表里；`select` 仅回显 | 部分 |

> 注：经典 host 中四个 id 共用同一套 `toolSchemas()` 与 `MOBILE_AGENT_PROMPT`，"部分"指**选项可见但切换不改变任何行为**。

### 2.1 预览 host 的实测证据（本次只读 CDP）

经 `window.__DSH_TRANSPORT__.fetch('/api/agentPresets/list', { payload: { args: {} } })`：

```json
{"ok":true,"value":{"presets":[
 {"id":"standard","order":1,"isDefault":true},
 {"id":"ptc","order":2,"isDefault":false},
 {"id":"minimal","order":3,"isDefault":false},
 {"id":"cordis","order":4,"isDefault":false}
]}}
```

- 这是**真实 `agent-preset-registry` 服务**的返回（typert 命名空间 `agentPresets`，Remote 见上游 `index.ts:209-213`），无 `broken` 字段 → 4 条声明均通过激活审计。
- 既有报告口径一致：`_tools/COMPAT_SCAN_2026_11_28.md:5` 记「活动 Agent 预设：`standard`」；`_tools/PLUGIN_COMPAT_AUDIT.md:22` 明确「设备当前活动预设是 `standard`，不是 `cordis`」；`pa_configs_preset.json` 中 `cordis_inspect` 查 `include:preset-cordis` 状态为 `schema`（声明在册但未作为活动组合）。
- 旁证：`cordis.patch.yml:26,31` 的 `!!js process.platform` 条件在 Worker 上按 Linux 求值 → `tool-bash` 开、`tool-pwsh` 关，与 `COMPAT_SCAN:99` 的 pwsh 缺失一致。

### 2.2 经典 host 的退化证据（Kotlin）

| 行为 | 证据 | 影响 |
|---|---|---|
| 列表来自静态 golden，不是插件树 | `DshHostEngine.kt:1165-1173` `goldenValue("agentPreset.list")`；golden 在 `app/src/main/assets/dsh-rpc.json:2256-2304` | preset 内容与真实 DSH 版本脱节；上游改声明不会反映 |
| `select` 只回显 | `DshHostEngine.kt:556` `"agentPreset.select" -> JSONObject().put("agentPreset", payload.optString(...))`；`session.agentPreset` 仅在 `:41,374,452,672,691,746` 做记录/继承 | 选创造模式后会话标签会变，但**不产生 `cordis` 的 persona、工具或审批差异** |
| system prompt 固定 | `DshHostEngine.kt:2612` `val system = StringBuilder(MOBILE_AGENT_PROMPT)`，`:2822` 常量 | `cordis.patch.yml:15-17` 的 "customize DeepSeek Harness" persona 前缀永不生效 |
| 工具集固定 | `DshHostEngine.kt:1429` `callLlm(s, toolSchemas())`，`:1737` `toolSchemas()` 无 preset 参数 | `cordis` 的 `cordis_inspect` / `plugin_manager` / `plugin_market` 不会因选择而出现；`minimal` 也不会减少 |
| `read` 返回通用文本 | `DshHostEngine.kt:1175-1183`，`content` 恒为 `MOBILE_AGENT_PROMPT` | UI「查看配置」对四个 preset 显示同一段 prompt，不是上游的 entry-list YAML |
| 自定义 preset 可增删改但只在内存 map | `DshHostEngine.kt:1177,1194,1199` 的 `userPresets`；未见落盘 | 复制/删除创造模式派生物重启即丢（未做重启实测，见 §5） |

### 2.3 UI 入口与选项完整度

| 检查项 | 结果 | 证据 |
|---|---|---|
| 下拉选项数量 | **4 个，完整** | golden `dsh-rpc.json:2269-2298`；本次 CDP `agentPreset.list` 返回同 4 条 |
| 中文名 | ✓ 标准 / PTC / 极简 / 创造 | bundle `client-ui-agent-preset/client.js:83-90`；golden `:2274,2281,2288,2295` |
| 默认值 | ✓ `standard` | golden `:2273`；settings `agent-presets.default` `dsh-rpc.json:1091` |
| id 一致性 | **✗ `code` vs 上游 `ptc`** | golden `:2278`；bundle `BUILT_IN_PRESET_KEYS` `client.js:130-133` 用 `code`；Worker registry 用 `ptc` |
| 「查看配置」 | 部分：有按钮，内容错 | bundle `client.js:26,82`；Kotlin `read` 返回通用 prompt（§2.2） |
| 「模式说明 / 如何使用」引导 | **✗ 缺失** | 上游 `PresetGuideDialog.tsx:19-24` + locale `guide*Intro/Explanation/Usage`；DSHA bundle `client.js:14-124` 字典无这些键，e2e `apps/web/tests/expected/agent-preset-authoring/section.expected.md:19-21,43-45` 断言存在 |
| 「进入创造模式创建 preset」入口 | 部分：条件满足但目标无行为 | bundle `client.js:1179` 只在 `cordis` 在列表时显示；经典 host 下切换无行为（§2.2） |
| 本次 DOM 观察 | 未复现下拉（当前为已有会话，`presetEls: []`） | CDP DOM 探针；`ui-android.md:12,44,52` 记录空会话首页有「标准模式」下拉 |

**命名空间补充**：UI bundle 调 `api.agentPresets.list`（`client.js:535,1441`），`dsh-client-connection/client.js:10036` 把它映射到 wire `agentPreset.list`，所以经典 host golden 能被 UI 消费；而真实 Worker registry 的 `agentPresets/list` 需要 typert `{args:{}}` 信封。我最初用扁平 payload 调 `agentPresets/list` 得到 `UNSUPPORTED: no local host` —— **这是探针信封错误，不是产品缺陷**，已用正确信封复测成功（§2.1）。

---

## 3. 影响排序

| # | 问题 | 影响面 | 严重度 |
|---|---|---|---|
| 1 | 经典 host 的 preset 是"标签式"模拟，`select` 不改能力 | 用户以为切到创造模式就能让 Agent 写 bundle / 用 plugin_manager；实际不会；误导且不可复现上游工作流 | **高** |
| 2 | `read` 返回通用 prompt 而非 YAML 组装 | 「查看配置」对每个模式显示相同内容，无法比较 preset 差异 | 中 |
| 3 | PTC id `code` vs `ptc` | 同一 id 在两套 host 语义不一致；按上游文档/bundle 写的覆盖补丁对不上 | 中 |
| 4 | 模式说明/如何使用引导缺失 | 用户不知道各模式适用边界，创造模式入口价值下降 | 中低 |
| 5 | 自定义 preset 仅内存 | 重启后丢失，与上游「持久化到 profile patch」预期不符 | 中低（未实测重启） |

---

## 4. 修复建议

### 4.1 值得做（按优先级）

1. **P0 — 让经典 host 的 `select` 至少改变可见能力，或明确降级标注。**
   - 最低成本：`agentPreset.select` 后按 id 切换 Kotlin 的 system prompt 前缀（`cordis` 加 "customize DeepSeek Harness" 段），并在 `toolSchemas()` 按 id 过滤/暴露 `cordis_inspect` / `plugin_manager` 等；否则在 UI 上把非 `standard` 选项标为「仅预览，设备端未启用」，避免伪装成功。证据：`DshHostEngine.kt:556,2612,1429,1737`。
   - 更彻底：经典 host 不实现 preset 切换，直接把下拉锁为 `standard` 并说明原因（与 `DSH_MISSING_FEATURES.md:199` 的「明确降级文案、隐藏不存在 schema」原则一致）。
2. **P1 — 对齐 id：golden 与 bundle 把 `code` 改成 `ptc`**（`dsh-rpc.json:2278`、`client.js:130-133` 及对应 locale key），并同步 `selectedDefault` 兼容旧 `code` 值。否则 Worker 与 Kotlin 双 host 的 preset id 永久分叉。
3. **P1 — `agentPreset.read` 按 id 返回真实组装文本**：至少从 VFS 读取 `presets/<id>.patch.yml` 并渲染 entry-list YAML；对 Kotlin host 可在 assets 内嵌四份文本。避免四模式同一段 prompt。证据：`DshHostEngine.kt:1175-1183`。
4. **P2 — 升级 `dsh-client-ui-agent-preset` 客户端产物到含 `PresetGuideDialog` 的版本**（上游 `PresetGuideDialog.tsx` + locale `guide* keys`），恢复"模式说明/如何使用"。注意上游新版依赖 `agentPresets` 命名空间的更多 Remote，需确认 Kotlin 桥接覆盖。
5. **P2 — 自定义 preset 持久化到设备 profile 或明确提示"仅本次会话有效"**。证据：`DshHostEngine.kt:1194,1199`。

### 4.2 安卓上本就不适用 / 不建议投入

- **PTC preset 的 `run_code`（Node 进程执行 TS 程序）**：`webworker-runtime/README.md:65` 明确 Worker 拒绝 PTC；`DSH_MISSING_FEATURES.md:84` 已定级为明确降级。不要为了"四个模式都能选"而在设备上伪装 Node PTC。
- **`pwsh` 分支**：`cordis.patch.yml:31` / `standard.patch.yml` 的 `!!js process.platform !== 'win32'` 在设备上恒为禁用；PowerShell 语法翻译成本极高且无实际用户场景（`COMPAT_SCAN:141,144`）。
- **创造模式里的 host-plane `plugin_manager` 完整安装链路**：报告已确认设备侧工具可达但 `execa` 路径需重载页面（`COMPAT_SCAN:36,143`、`PLUGIN_COMPAT_FIX.md`），属于工具层适配而非 preset 层；通过 preset 切换解决不了。
- **把 `dsh-web-app` 的 bundle 补丁生成能力完整搬到经典 Kotlin host**：这是重写整个 Cordis Loader，超出"预设适配"范围。

---

## 5. 未测项（如实标注）

- 未在 UI 上实际点击切换到 `cordis` 并验证 Worker 侧工具集确实变化（任务禁止改 UI / 发消息）；`agentPresets/select` 在 Worker 下的真机行为只有源码依据（`agent-preset-registry/src/index.ts:363-382`），无运行时取证。
- 未验证平板 `20042969` 与手机 `ZY32MZXR7D` 上 preset 列表是否一致；`adb` 不在 PATH，本次未执行 `adb devices`，只确认 CDP 9222 可连、页面为 `127.0.0.1:3080/preview-app/preview.html`。
- 未验证经典 host 自定义 preset 重启后是否保留（代码上仅内存 map，推断会丢）。
- 未逐项验证 `minimal` / `ptc` 在 Worker 下切换后的工具差异（如 `run_code`、`office_*`）。
- 未验证设置页「Agent 预设」tab 的完整卡片渲染（含复制/删除弹窗）在真机上的可用性。
- 本报告的"预览 host 四个 preset 均挂载"来自一次只读 RPC 快照；若设备 Profile 的 `cordis.patch.yml` 被用户改动，结果可能不同。
