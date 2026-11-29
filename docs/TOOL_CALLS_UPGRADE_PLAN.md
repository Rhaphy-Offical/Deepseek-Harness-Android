# DSHA 升级支持 DeepSeek 新 Tool Calls 能力 — 只读可行性调研

> 调研时间盒 30 分钟；只读，未改源码、未构建、未碰设备。
> 结论先行：**DSHA 真正跑会话的"经典宿主"走 Chat Completion（`/chat/completions`），按新文档无法使用 defer_loading**；
> 但**预览 Worker 内的上游 DSH 已走 Anthropic Messages（`/anthropic/v1/messages`），且上游代码已实现 defer_loading / 对话内工具更新**。
> 所以"支持延迟加载"的可行路径有两条：改经典宿主的推理线（大改），或把主推理迁到已具备能力的 Worker/上游 seam（更大改但可复用现成实现）。

---

## 1. DSHA 当前用的 API 格式

### 1.1 经典宿主（设备上的真实会话，70+ 工具 / 审批 / 插件 / 工作区 / 悬浮窗所在层）

**证据链（Chat Completion API）：**

- `android/app/src/main/java/ai/deepseek/dsh/android/host/DshHostEngine.kt:769` → `runAgent(s)`
- `DshHostEngine.kt:1404 runAgent()` 每步 `val reply = callLlm(s, toolSchemas())`（`:1411`）
- `DshHostEngine.kt:2674 callLlm()`：
  - `:2685-2689` 组装 `{model, messages, stream:true, tools}`（**OpenAI Chat 风格**）
  - `:2690` `val conn = URL("${cfg.baseURL}/chat/completions").openConnection()`
  - `:2696` `Authorization: Bearer ${cfg.apiKey}`
  - `:2712-2725` 解析 `choices[0].delta.content` 与 `delta.tool_calls[].function.{name,arguments}`（**Chat Completion 的 tool_calls 增量格式**）

⇒ 经典宿主**明确是 Chat Completion API**，不是 Anthropic，也不是 Responses。

**当前 endpoint / 模型：**

- `DshHostEngine.kt:243` 官方路由默认 `https://api.deepseek.com`（settings `llm-deepseek.baseURL` 可覆盖）；`:264` `trimEnd('/')` 后与 `/chat/completions` 拼接。
- `android/app/src/main/assets/dsh-rpc.json:18`  golden `model = "deepseek-v4-flash"`；`DshHostEngine.kt:231-235` 回退 `deepseek-chat`。
- 注意：上游目录里 flash 的 wire id 是 **`deepseek-flash`**（见 §2），设备 golden 写的是 `deepseek-v4-flash`，两者需以 `/models` 实测对齐。

### 1.2 预览 Worker（`preview-app`，完整 DSH 0.2.2-rc.5 运行时）

**证据链（Anthropic Messages API）：**

- VFS 解包（`tar -xzf ...preview/vfs-image.tar.gz.bin`）后：
  `node_modules/@deepseek-ai/dsh-base/cordis.patch.yml:568` 挂载 `llm-deepseek` → `@deepseek-ai/dsh-llm-deepseek-api-key`；`:571` 另有 account 路由。
- `packages/llm/llm-deepseek/src/config.ts:125` `PUBLIC_BASE_URL = 'https://api.deepseek.com/anthropic'`
- `packages/llm/llm-deepseek/src/config.ts:332` `baseURL = config.baseURL ?? $DEEPSEEK_BASE_URL ?? PUBLIC_BASE_URL`
- `llm-deepseek/tests/adapter.spec.ts:155` 实际请求路径 `/anthropic/v1/messages`（多个测试 `:174 / :479 / :556` 同）
- `cordis.patch.yml:90-94` `agent-default-model` = `provider: deepseek-official, model: deepseek-flash`
- VFS 中同时存在 `dsh-llm-pi-ai`，但基础配置默认启用的是原生 `llm-deepseek` adapter；pi-ai 只是可选 seam。

⇒ 预览 Worker 走 **Anthropic-compatible Messages API**（也正是唯一支持 defer_loading 的格式之一）。

### 1.3 pi-ai 支持哪些格式

- `packages/llm/llm-pi-ai/src/provider.ts:48-53` 协议表：
  `openai-completions` / `openai-responses` / **`anthropic-messages`** / `google-generative-ai`。
- 所以 **pi-ai 已支持 Anthropic 格式和 Responses 格式**，不存在格式层缺口；缺口在 DSHA 经典宿主根本没有接入 pi-ai / 上游 LLM seam。

### 1.4 设备侧 base_url 在哪改

| 位置 | 作用 | 备注 |
|---|---|---|
| `LlmProviderRegistry.kt:54` `DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1"` | provider 目录默认值、`discover()` 的 `/models` 探测基址 | 仅"目录 + 配置"，不持有密钥；`DEFAULT_API = "openai-completions"`（`:56`） |
| `LlmProviderRegistry.kt:46-47` SharedPreferences `dsh_llm_providers` / `configs` | 自定义 provider 配置持久化 | `configureProvider()` `:168`，`configureDeepSeek()` `:252` |
| `DshHostEngine.kt:187-189 llmSettingsNs()` / `:228-265 llmConfig()` | **真正影响推理的 baseURL** | 官方路由取 `settings["llm-deepseek"].baseURL`，默认 `https://api.deepseek.com` |
| `DshHostEngine.kt:274-280 setLlmConfig()` | 写入上面那个值 | 写后推进 revision 立即生效 |
| `PreviewCredentialBridge.kt:20/44` | 只提供 `DEEPSEEK_API_KEY` 引用与密钥文本 | **不负责 base_url** |

> 结论：改 URL 本身很容易（写 settings `llm-deepseek.baseURL`），但经典宿主的 `callLlm` 只会拼 `/chat/completions`，所以把 URL 改成 `/anthropic` 会直接 404 —— 必须同步改请求/响应序列化。

---

## 2. 延迟加载（defer_loading / tool_search）可行性

### 2.1 格式约束

- 新文档：**defer_loading 仅 Anthropic API 与 Responses API 支持，Chat Completion API 不支持**；`deepseek-flash` 支持，`deepseek-v4-pro` 不支持。
- 因此：
  - 经典宿主（Chat Completions）**不能**直接支持；
  - 预览 Worker（Anthropic Messages）**具备格式前提**；
  - pi-ai 的 `openai-responses` / `anthropic-messages` 都能承载，**但经典宿主未接入**。

### 2.2 上游已经实现了什么（重要：不需要从零造）

| 能力 | 代码位置 |
|---|---|
| 工具声明上的 `deferLoading` 字段（Anthropic 术语） | `packages/llm/llm/src/types.ts:519-521`；`llm/src/content.ts:373,428-432` |
| 工具更新投影 `projectToolUpdates`，模式 `'addition-only'` / `'in-history'` | `llm/src/content.ts:428-447`；`llm/tests/content.spec.ts:422-639` |
| provider 侧声明端点能力 `toolUpdate` | `llm-deepseek/src/types.ts:39-45`；`config.ts:88,196-199` |
| 序列化写出 `defer_loading: true` | `llm-deepseek/src/serialize.ts:165`；`src/wire-types.ts:39` |
| **`deepseek-flash` 原生声明 `toolUpdate:'addition-only'` + `systemPromptUpdate:'in-history'`；`deepseek-v4-pro` 两者都没有** | `llm-deepseek/src/models.ts:8-22` |
| 全延迟时插入占位工具（Anthropic 拒绝空工具列表） | `llm-pi-ai/src/adapter.ts:69-77` `__pi_deferred_placeholder__`；`conversation-updates.spec.ts:170-188` |
| `tool_search_call` / `tool_search_output` 往返 | `llm-pi-ai/tests/conversation-updates.spec.ts:267-269` |
| 快照夹具 | `llm-deepseek/tests/fixtures/deferred-tools.ts`、`all-deferred-tools.ts`；`serialize.spec.ts:76-90` |

⇒ **上游 DSH 已经把 DSH 官方文档里的新能力（延迟加载、对话中工具增补、对话中 system 更新）实现并测试好了**，且默认模型目录精确对应"flash 支持 / v4-pro 不支持"。DSHA 没有用上，是因为经典宿主是 Kotlin 自研的最小 agent loop。

### 2.3 需要改哪些文件（按路径）

**路径 A：改经典宿主（真正解决用户会话问题）— 大改**

1. `DshHostEngine.kt:2674 callLlm()`：改 wire 格式为 Anthropic Messages：
   - 端点 `${baseURL}/v1/messages`（若 baseURL = `https://api.deepseek.com/anthropic`）
   - 头 `x-api-key` / `anthropic-version`，而非 `Authorization: Bearer`
   - body：`system`（可放在消息任意位置，in-history）、`messages`（content blocks）、`tools[].input_schema` + `defer_loading`
   - SSE 事件：`content_block_start`/`content_block_delta`/`message_stop`，tool_use / tool_result 块
2. `DshHostEngine.kt:1404 runAgent()` / `:1719 toolSchemas()`：引入工具投影层：
   - 少量"入口工具"立即声明，其余标 `defer_loading:true`
   - 模型发出 `tool_search_call` 后，把激活的工具以 `tool_addition` 形式注入后续请求
   - 保留 `executeTool` 的审批门禁调用点（`:1439-1440`）不变
3. `LlmProviderRegistry.kt:54,56`：`DEEPSEEK_BASE_URL` 改 `https://api.deepseek.com/anthropic`；`DEFAULT_API` 改 `anthropic-messages`（仅影响目录/探测展示，真正值在 settings）。
4. Kotlin 侧工具 schema 生成器（见 §4）加 `defer_loading` 标记透传。

**路径 B：把主推理迁到预览 Worker / 上游 seam — 更大改，但复用现成实现**

- 让经典会话走 Worker 的 `llm.streamSimple` 而不是 Kotlin `callLlm`；上游已具备 defer_loading、tool_search、system-in-history。
- 代价：需要把经典宿主的 70+ Kotlin 工具、插件适配、MCP、审批门禁全部桥接进 Worker 会话，风险最高；且与已修好的经典宿主管线重复。

**是否需要重建 preview assets？**

- 仅改 Kotlin（路径 A）：**不需要**。
- 改上游 `packages/` 或 tool 声明（路径 B / 上游增强）：**需要**重跑 `pnpm build:artifacts` → `apps/web` 的 `build:preview` → 回拷 `android/app/src/main/assets/preview-app/`（脚本 `android/build-dsha.ps1:29-44` 负责拷 `bootstrap-*.js` / `worker-*.js` / `vfs-image.tar.gz.bin`）。VFS 可临时解包验证：`tar -xzf ...vfs-image.tar.gz.bin -C <dir>`（本次已解包到临时目录，未改动）。
- 注意：一旦重打 assets，必须保持 Windows 兼容层、插件适配管线等已验证补丁（见 §5）。

---

## 3. 工具目录规模与收益量化

**现状：**

- `DshHostEngine.kt:1719 toolSchemas()` 每步把 `staticToolSchemas` + 实时 MCP 工具**全量**发给模型；`:1411` 每个 agent step 都调用。
- 静态工具中 `DshHostEngine.kt` 内 `functionTool(...)` 直接定义 **32 个**，另加 `codegen.schema()`、`extraTools.schemas()`、`pluginManager.schemas()`、`mcpResources.schemas()`、`workflowTools.schemas()`、`subagentControl.schemas()`、`sessionQueryTools.schemas()`、`goalScheduleTools.schemas()` 与动态 MCP 工具 —— 与用户给出的"70+"一致。
- 每个工具定义（名称 + 较长的中文/英文 description + JSON Schema + 必填项）粗估 **150–400 tokens**；70 个约 **1.0万–2.8万 tokens / 请求**。
- 一次会话常跑 5–20 个 agent step ⇒ 仅工具目录一项就重复消耗 **5万–50万+ tokens/轮**；在 1M 上下文里占比虽不致命，但叠加 system prompt、历史、工具结果后压力显著，且直接影响首 token 延迟与缓存命中。

**延迟加载收益（粗估）：**

- 初始只声明 ~5–10 个入口工具 + 其余工具名/描述的紧凑索引：工具声明 token 从 ~2万降到 ~2千–5千 ⇒ **每请求省 ~1.5万–2.5万 tokens**。
- 多步会话按 10 步算，**每轮省 ~15万–25万 tokens**，并减少 prompt cache 失效面。
- 代价：`tool_search` 往返增加 1–2 次请求/被激活工具；未被调用的工具本来也不会产生工具结果 token。净收益在"工具多、命中少"的场景最明显 —— DSHA 正是这种场景。
- 若模型固定为 `deepseek-v4-pro`（不支持 defer_loading），收益归零 —— 必须确认模型。

---

## 4. strict 模式现状与影响面

**strict 要求：所有 property 都进 `required` + 每个 object（含嵌套）`additionalProperties:false`。**

**现状（不满足）：**

- Kotlin 工具 schema 普遍只把**语义必填**的子集写进 `required`。例：`DshHostEngine.kt:1666-1671 device_capability` 有 `action`/`key` 两个属性，但 `required` 只有 `action`；`:1687-1693 image_transform` 有 `source`/`op`/`params`，`required` 只有 `source`/`op`。
- 全仓 Kotlin 工具代码里 **没有出现 `additionalProperties:false`**（grep `additionalProperties` 无匹配）。
- MCP：`McpBridge.kt:633-634` 仅在远端 `required` 非空时透传，`:652-655 normalizeSchema` 只补 `type`/`properties`，不补 `additionalProperties`；插件/工作流/MCP schema 来自外部，合规性不可控。
- 上游 pi-ai 有明确的能力开关：`llm-pi-ai/src/catalog.ts:438-441 supportsStrictMode`（openai-completions / Responses / bedrock）、`:459-460 supportsStrictTools`（anthropic-messages）—— 但 DSHA 经典宿主不读这些开关。

**改为 strict 的影响面：**

1. 70+ 工具的每个 object（含 `params`/嵌套参数）都要补 `additionalProperties:false`。
2. 所有可选参数要变成必填 ⇒ 模型必须显式传值（包括空串/null），会改变调用行为，需重写 prompt 约束与工具分发默认值。
3. MCP/插件工具 schema 来自远端/三方，无法保证合规，需一层 schema 规范化 gate。
4. strict 是 **Beta，base_url=/beta**；不能全局切 baseURL（会影响所有非 strict 请求），只能在支持 strict 的路由上单独开启并做特性开关。
5. 与 defer_loading 正交：strict 解决"参数结构可靠"，defer_loading 解决"上下文压力"，不要捆绑上线。

**建议：暂不启用 strict**。若要试点，优先在 pi-ai/Anthropic 路由加 schema 规范化并通过开关灰度，经典宿主保持现状。

---

## 5. 风险与分阶段建议

### 不可破坏的既有能力（改动红线）

| 能力 | 位置 | 风险点 |
|---|---|---|
| 审批门禁 | `ApprovalPolicy.kt:84-159`、`DshHostEngine.kt:1439-1440 executeTool()` | 改 agent loop / 工具分发时最容易绕过 `ask/never`；`approval_status` 工具（`:1664`）说明经典宿主与 Worker 策略独立 |
| 插件适配管线 | `PluginAutoAdapter.kt`、`PluginManager.kt:249 schemas()`、`PluginPatchGuard.kt` | 重打 preview assets 会覆盖已修补丁；插件 schema 必须继续被 `pluginManager.schemas()` 收集 |
| Windows 兼容层 | `PythonCompat.kt`、`DeepSeek` 插件的 Windows patch | 与上游包重建强耦合，重建 assets 后需回归 |
| 悬浮窗 / UI | `WorkspaceUiSyncScript.kt`、`UiLayoutFix.kt`、`SettingsScrollFix.kt`、`PluginUiScript.kt` | 属于注入脚本，重打 bootstrap 会丢 |
| 工作区 | `WorkspaceIndex.kt`、`WorkspaceVcs.kt`、`LocalDshHost.kt` | 工具执行路径变化不能改变路径解析与沙箱语义 |
| 工具调用兼容 | `DshHostEngine.kt:2218` 等分发、`schedule_add` 兼容别名（`:1708-1709`） | schema 裁剪/延迟加载不能移除旧调用分发 |

### 阶段 0 — 立即可做（零协议改动、零资产重建、低风险）

1. **模型 id 对齐**：确认设备实际调用的是 `deepseek-flash`（支持 defer）还是 `deepseek-v4-flash` / `deepseek-v4-pro`；用 `/models` 与一次真实请求验证。若目标是延迟加载，必须切到 flash。
2. **工具目录按需裁剪**：在 `toolSchemas()`（`:1719`）按"当前预设 + 已启用插件 + 已配置 MCP server"过滤工具，不向模型暴露未安装/未授权工具。这是 defer_loading 的"穷人版"，不需要改协议，收益立竿见影。
3. **token 计量**：接入上游 `packages/llm/token-meter`（已有 projection/usage 代码）或在 `callLlm` 里对 `tools` 序列化后计数，先量化再优化。
4. **对话中 system 消息**：新文档说三种 API 都支持但排列规则不同；在现有 Chat Completion `buildMessages()`（`:2684`）里 experiment 把 system 插入中间位置，做小范围回归。

### 阶段 1 — 中等改动（加 schema 能力，不改主协议）

5. 给 Kotlin schema 生成器统一注入 `additionalProperties:false`（用一个 helper 包住 `functionTool`），但**不启用 strict beta**；仅提升结构化质量。
6. 设计"工具目录投影"抽象（声明集/激活集/搜索索引），先以全量模式运行，为阶段 2 做准备。

### 阶段 2 — 大改（真正的 defer_loading，需完整回归）

7. 经典宿主 `callLlm` 切 Anthropic Messages wire format；`toolUpdate` 用 `addition-only`，模型目录标 `toolUpdate:'addition-only'`、`systemPromptUpdate:'in-history'`。
8. 工具投影接 `defer_loading` + `tool_search_call`/`tool_addition`，保留 `executeTool` 审批门禁与全部分发别名。
9. 全程特性开关 + Chat Completion 回退路径；A/B 对比 token 与工具命中率。
10. 若改到上游/预览资产：按 `build-dsha.ps1` 重建并逐项回归上述红线（Windows 兼容、插件管线、审批、悬浮窗、工作区）。

### 阶段 3 — 备选（不推荐优先）

11. 迁到 pi-ai `openai-responses` / `anthropic-messages` seam：上游能力最完整，但要求把经典宿主工具/审批/插件桥进 Worker，改动面最大，且会与已修好的经典管线重复。

---

## 6. 一句话结论

- 经典宿主 = Chat Completion ⇒ **当前不支持 defer_loading**；预览 Worker = Anthropic Messages 且上游已实现 defer_loading/tool_search/system-in-history，**但 DSHA 主会话没有用到它**。
- 短期最高性价比：**按权限/插件/MCP 裁剪工具目录 + 计量 token + 校准模型 id**，不改协议、不碰资产、不碰红线。
- 长期要真正支持：**给经典宿主增加 Anthropic Messages 适配 + 工具投影（大改，必须特性开关与全量回归）**，或把主推理迁到上游 seam（风险更高）。
- strict 模式当前 schema **不合规**，且与延迟加载正交，建议单独灰度、不要现在上。
