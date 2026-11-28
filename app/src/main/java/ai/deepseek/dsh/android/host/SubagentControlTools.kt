package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject

/**
 * DSH subagent 控制与 Team 任务工具（对应 docs/tool-catalog.md:44-48 的
 * dsh-tool-subagent-control / dsh-tool-agent-team 以及 dsh-tool-subagent 的模型发现能力）。
 *
 * 设备宿主只有本地会话树和两个轻量 RPC（prompt / interrupt），没有 DSH 的 team /
 * workflow 服务与 Agent 收件箱，因此：
 * - list_agents / send_message / wait_agent / interrupt_agent 通过注入回调操作真实会话；
 *   wait_agent 以 list_agents 的活动变化近似收件箱等待，不伪造收到消息。
 * - spawn_teammate 与四个 team_task_* 一律返回明确不可用，不生成假的队友或任务。
 *
 * 会话隔离：[currentSessionId] 注入当前调用会话；list_agents 默认只返回该会话的后代子树，
 * send_message / interrupt_agent 只接受同一子树内的目标，绝不返回或驱动兄弟/父会话。
 * 宿主未注入 currentSessionId 时所有会话控制能力 fail-closed（返回结构化错误）。
 *
 * 返回文本约定（供 DshHostEngine 映射 isError）：
 * - 失败一律以 `错误：` 开头；降级一律以 `不可用（Android 设备宿主）` 开头；
 * - wait_agent 的超时/取消/变化是结构化 JSON 文本，带 timedOut / cancelled / accepted 布尔字段。
 *
 * 只依赖 Kotlin 标准库与 org.json，无新增依赖，也不触碰应用私有存储。
 * 所有结果都是纯文本；异常统一转成中文文本返回，不向外抛出。
 */
class SubagentControlTools(
    private val listAgents: () -> JSONArray,
    private val sendMessage: (String, String) -> String,
    private val interrupt: (String) -> Boolean,
    /** 当前调用会话 id。宿主必须注入；返回 null 时拒绝一切跨会话控制。 */
    private val currentSessionId: () -> String? = { null },
    /** wait_agent 等待上限（毫秒）。默认 30s，可由宿主配置更短/更长；请求值会被夹到该上限。 */
    private val maxWaitMs: Long = DEFAULT_MAX_WAIT_MS,
    /** 可选取消回调：宿主注入 session.cancel 状态；返回 true 时 wait_agent 立即返回。 */
    cancel: (() -> Boolean)? = null,
) {
    companion object {
        const val DEFAULT_MAX_WAIT_MS = 30_000L
        private const val DEFAULT_WAIT_MS = 30_000L
        private const val MIN_WAIT_MS = 1_000L
        private const val POLL_INTERVAL_MS = 250L
    }

    /** 可在构造后重新绑定（例如会话切换时），与构造参数等价。 */
    @Volatile
    var cancel: (() -> Boolean)? = cancel

    /**
     * 可选的模型目录提供者：设置后 list_subagent_models 工具返回其文本。
     * 宿主可接 LlmProviderRegistry.models() 的格式化结果；未设置时使用内置静态目录。
     */
    @Volatile
    var modelListProvider: (() -> String)? = null

    private val fallbackModelListText = listOf(
        "当前 provider 模型目录（Android 设备宿主内置；subagent 使用当前主路由，不能为单个子代理单独选模型）：",
        "- deepseek-chat | DeepSeek Chat | 通用对话模型",
        "- deepseek-reasoner | DeepSeek Reasoner | 深度推理模型",
        "提示：宿主可设置 modelListProvider 以返回 LlmProviderRegistry 中的真实配置目录。",
    ).joinToString("\n")

    /** OpenAI function calling 定义；可直接追加到 DshHostEngine.toolSchemas()。 */
    fun schemas(): JSONArray = JSONArray()
        .put(fn(
            "list_agents",
            "List the local subagent tree visible from the current session: only descendants of the calling session " +
                "are returned (never sibling or parent sessions). Rows carry id, activity (running|inactive) and label. " +
                "Use an id as the target of send_message and interrupt_agent. " +
                "Optional parentId limits the result to direct children of one agent in the visible tree. " +
                "inactive means no turn is executing; it does not report success or failure. " +
                "You will be notified when a child finishes, so repeated polling is unnecessary.",
            props("parentId" to str("Only include children of this parent id (default: all descendants of the current session)")),
            req()))
        .put(fn(
            "list_subagent_models",
            "List the model ids available for subagents from the current provider catalog. " +
                "On Android delegation uses the configured main route, so a model cannot be selected per child.",
            props(),
            req()))
        .put(fn(
            "send_message",
            "Send a message to a subagent in the current session's descendant tree. A working agent receives it at " +
                "its next turn; an idle agent starts a new turn with it. Returns delivery confirmation, not the agent's reply. " +
                "Targets outside the current session tree are rejected.",
            props(
                "agent" to str("Target agent id, as shown by list_agents (targetId is also accepted)"),
                "message" to str("Message to deliver")),
            req("agent", "message")))
        .put(fn(
            "wait_agent",
            "Wait for visible subagent activity changes observed through list_agents, including a child finishing or " +
                "a new child appearing. Returns immediately when something changed, when the session is cancelled, or " +
                "when the timeout elapses (never longer than the host cap, 30 seconds by default). " +
                "The result is JSON with timedOut / cancelled flags; on Android this approximates DSH's inbox wait: " +
                "it never claims a message was received. New messages are delivered to the model after the tool call ends.",
            props("timeout_ms" to intProp(
                "Wait duration in milliseconds, 1000 up to the host cap (30000 by default); defaults to 30000. " +
                    "Values above the cap are clamped, never extended.")),
            req()))
        .put(fn(
            "interrupt_agent",
            "Interrupt the current turn of one subagent in the current session's descendant tree. The session is kept " +
                "and can be continued with send_message. Returns accepted=false when the target is missing, finished, " +
                "not interruptible, or outside the current session tree.",
            props("agent" to str("Target agent id, as shown by list_agents (targetId is also accepted)")),
            req("agent")))
        .put(fn(
            "spawn_teammate",
            "UNAVAILABLE on Android. DSH creates teammates through the team/workflow service, which this device host does not run. " +
                "Use the existing subagent tool to delegate, then control the child with send_message / list_agents / wait_agent / interrupt_agent.",
            props(
                "name" to str("Requested teammate name (ignored; no teammate is created)"),
                "prompt" to str("Requested task prompt (ignored)")),
            req()))
        .put(fn(
            "team_task_create",
            "UNAVAILABLE on Android. Requires the DSH team task board (ctx.agentTeams) and an active Team member, " +
                "neither of which exists in this device host. No task is created.",
            props(
                "subject" to str("Requested task title (ignored)"),
                "description" to str("Requested task details (ignored)"),
                "blocked_by" to strArray("Requested blocker task ids (ignored)"),
                "write_scopes" to strArray("Requested advisory write scopes (ignored)")),
            req()))
        .put(fn(
            "team_task_get",
            "UNAVAILABLE on Android. Requires the DSH team task board (ctx.agentTeams). " +
                "No task is returned; do not assume the requested task exists.",
            props("task_id" to str("Requested shared task id (ignored)")),
            req()))
        .put(fn(
            "team_task_list",
            "UNAVAILABLE on Android. Requires the DSH team task board (ctx.agentTeams). " +
                "No task list is returned; the board is not merely empty, it is unavailable.",
            props(
                "status" to str("Requested status filter: pending|in_progress|completed (ignored)"),
                "owner" to str("Requested owner agent name (ignored)"),
                "unowned" to boolProp("Requested unowned filter (ignored)"),
                "ready" to boolProp("Requested readiness filter (ignored)"),
                "cursor" to intProp("Requested zero-based offset (ignored)"),
                "limit" to intProp("Requested page size (ignored)")),
            req()))
        .put(fn(
            "team_task_update",
            "UNAVAILABLE on Android. Requires the DSH team task board (ctx.agentTeams) and compare-and-set revisions. " +
                "No task is changed; do not assume the requested transition happened.",
            props(
                "task_id" to str("Requested shared task id (ignored)"),
                "expected_revision" to intProp("Requested current revision (ignored)"),
                "action" to str("Requested transition: claim|release|edit|set_dependencies|complete|reopen|reassign|delete (ignored)"),
                "subject" to str("Requested replacement title (ignored)"),
                "description" to str("Requested replacement details (ignored)"),
                "blocked_by" to strArray("Requested blocker list (ignored)"),
                "write_scopes" to strArray("Requested write scopes (ignored)"),
                "owner" to str("Requested new owner agent name (ignored)")),
            req()))

    /**
     * 执行一个工具，返回纯文本。任何异常（含注入回调抛出的异常）都被转成中文文本。
     */
    fun handle(name: String, args: JSONObject): String = try {
        when (name) {
            "list_agents" -> listAgentsTool(args)
            "list_subagent_models" -> listSubagentModels()
            "send_message" -> sendMessageTool(args)
            "wait_agent" -> waitAgent(args)
            "interrupt_agent" -> interruptAgent(args)
            "spawn_teammate" -> teamUnavailable(name, "本工具不会创建任何队友；请改用 subagent 委派任务。")
            "team_task_create" -> teamUnavailable(name, "本工具不会创建任何任务，也不会产生任务 id。")
            "team_task_get" -> teamUnavailable(name, "本工具不会返回任务内容；不要据此认为任务存在或不存在。")
            "team_task_list" -> teamUnavailable(name, "本工具不会返回任务列表；不要把它当成空任务板。")
            "team_task_update" -> teamUnavailable(name, "本工具不会更新任何任务状态；不要据此认为任务已变更。")
            else -> "错误：未知工具 $name"
        }
    } catch (e: Exception) {
        "错误：工具 $name 执行失败：${e.message ?: e.javaClass.simpleName}"
    }

    // ---- 会话树可见性 ----

    private data class AgentRow(val id: String, val parent: String, val activity: String, val label: String)

    private fun rows(): List<AgentRow> {
        val arr = listAgents()
        val out = mutableListOf<AgentRow>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").ifBlank { o.optString("name") }.trim()
            if (id.isBlank()) continue
            out.add(AgentRow(
                id = id,
                parent = o.optString("parentId").ifBlank { o.optString("parentSessionId") }.trim(),
                activity = o.optString("activity").ifBlank { o.optString("status") }.ifBlank { "unknown" },
                label = o.optString("label").ifBlank { o.optString("description") },
            ))
        }
        return out
    }

    /** 当前会话 id 与其可控后代（不含自身）；宿主未注入时返回 null，调用方必须拒绝操作。 */
    private fun visibleTree(): Pair<String?, List<AgentRow>> {
        val sid = currentSessionId()?.trim()?.ifBlank { null } ?: return null to emptyList()
        val all = rows()
        val byParent = all.groupBy { it.parent }
        val allowed = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        byParent[sid]?.forEach { queue.add(it.id) }
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (!allowed.add(id)) continue // 同时防环
            byParent[id]?.forEach { queue.add(it.id) }
        }
        return sid to all.filter { it.id in allowed }
    }

    private fun noScopeError(): String =
        "错误：无法确定当前会话，拒绝跨会话控制；请由宿主注入 currentSessionId。"

    // ---- 真实会话控制 ----

    private fun listAgentsTool(args: JSONObject): String {
        val (sid, visible) = visibleTree()
        if (sid == null) return noScopeError()
        val parentFilter = args.optString("parentId").ifBlank { args.optString("parentSessionId") }.trim()
        if (parentFilter.isNotBlank() && parentFilter != sid && visible.none { it.id == parentFilter }) {
            return "错误：parentId=$parentFilter 不在当前会话（$sid）的可控子树内，拒绝跨会话查询。"
        }
        val selected = if (parentFilter.isBlank()) visible else visible.filter { it.parent == parentFilter }
        val lines = selected.map { row ->
            val suffix = if (row.label.isBlank()) "" else " — ${row.label}"
            "- ${row.id} [${row.activity}] 父级=${row.parent.ifBlank { "(根)" }}$suffix"
        }
        return if (lines.isEmpty()) {
            if (parentFilter.isBlank()) "当前会话（$sid）的子代理树为空（没有可控制的 agent）"
            else "父级为 $parentFilter 的子代理为空"
        } else lines.joinToString("\n", "子代理（${lines.size} 个，仅限当前会话子树）：\n")
    }

    private fun listSubagentModels(): String = try {
        modelListProvider?.invoke()?.takeIf { it.isNotBlank() } ?: fallbackModelListText
    } catch (e: Exception) {
        "错误：读取 provider 模型列表失败：${e.message ?: e.javaClass.simpleName}\n$fallbackModelListText"
    }

    private fun sendMessageTool(args: JSONObject): String {
        val target = args.optString("agent").ifBlank { args.optString("targetId") }.trim()
        val message = args.optString("message").ifBlank { args.optString("text") }
        if (target.isBlank()) return "错误：send_message 缺少 agent（目标 id）"
        if (message.isBlank()) return "错误：send_message 缺少 message"
        val (sid, visible) = visibleTree()
        if (sid == null) return noScopeError()
        if (visible.none { it.id == target }) {
            return "错误：目标 agent $target 不在当前会话（$sid）的可控子树内，拒绝跨会话发送。"
        }
        val ack = sendMessage(target, message)
        return "消息已送达 agent $target\n${ack.ifBlank { "(回调未返回确认信息)" }}"
    }

    private fun waitAgent(args: JSONObject): String {
        val (sid, _) = visibleTree()
        if (sid == null) return noScopeError()
        val cap = maxWaitMs.coerceAtLeast(MIN_WAIT_MS)
        val requested = args.optLong("timeout_ms", DEFAULT_WAIT_MS)
        val timeoutMs = (if (requested <= 0) DEFAULT_WAIT_MS else requested).coerceIn(MIN_WAIT_MS, cap)
        val deadline = System.currentTimeMillis() + timeoutMs
        var previous = activitySnapshot()
        while (System.currentTimeMillis() < deadline) {
            if (cancel?.invoke() == true) {
                return JSONObject()
                    .put("timedOut", false)
                    .put("cancelled", true)
                    .put("timeoutMs", timeoutMs)
                    .put("before", previous)
                    .put("after", previous)
                    .put("note", "会话已取消，wait_agent 提前返回；不代表收到了消息。")
                    .toString()
            }
            try {
                Thread.sleep(POLL_INTERVAL_MS)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return "错误：wait_agent 被中断：${e.message ?: "等待线程已中断"}"
            }
            val current = activitySnapshot()
            if (current != previous) {
                return JSONObject()
                    .put("timedOut", false)
                    .put("cancelled", false)
                    .put("timeoutMs", timeoutMs)
                    .put("before", previous)
                    .put("after", current)
                    .put("note", "Android 端以当前会话子树的 list_agents 活动变化近似 DSH 收件箱等待，" +
                        "不代表收到了消息；待处理输入会在工具调用结束后交给模型。")
                    .toString()
            }
            previous = current
        }
        return JSONObject()
            .put("timedOut", true)
            .put("cancelled", false)
            .put("timeoutMs", timeoutMs)
            .put("before", previous)
            .put("after", previous)
            .put("note", "等待到达上限（${timeoutMs}ms，宿主上限 ${cap}ms），子代理活动状态未变化；" +
                "如需主动联系某个 agent，请使用 send_message。")
            .toString()
    }

    /** 稳定排序的活动快照：仅比较当前会话子树的 id 与活动状态，避免数组顺序抖动造成误判。 */
    private fun activitySnapshot(): String {
        val (_, visible) = visibleTree()
        return visible.sortedBy { it.id }.joinToString(";") { "${it.id}=${it.activity}" }
    }

    private fun interruptAgent(args: JSONObject): String {
        val target = args.optString("agent").ifBlank { args.optString("targetId") }.trim()
        if (target.isBlank()) return "错误：interrupt_agent 缺少 agent（目标 id）"
        val (sid, visible) = visibleTree()
        if (sid == null) return noScopeError()
        if (visible.none { it.id == target }) {
            return "错误：未能中断 agent $target（accepted=false）：目标不在当前会话（$sid）的可控子树内，拒绝跨会话中断。"
        }
        return if (interrupt(target)) {
            "已中断 agent $target（accepted=true）。仅停止当前回合，会话保留；可继续用 send_message 恢复。"
        } else {
            "错误：未能中断 agent $target（accepted=false）：目标不存在、已完成或不可中断。"
        }
    }

    // ---- 不可用工具：明确拒绝，不伪造成功 ----

    private fun teamUnavailable(name: String, hint: String): String =
        "不可用（Android 设备宿主）：工具 $name 无法执行（未伪造成功）。\n" +
            "原因：DSH 原版需要 team/workflow 服务（ctx.agentTeams、ctx.subagents 与 workflow 引擎）以及活跃的 Team 成员 Agent；" +
            "设备端只有本地 subagent 会话与 prompt/interrupt RPC，没有团队运行时。\n" +
            "替代方案：用 subagent 委派任务，配合 send_message / list_agents / wait_agent / interrupt_agent 控制子代理；" +
            "若需要团队模式，须先在宿主接入 team/workflow 服务再启用这些工具。\n" +
            hint

    // ---- OpenAI 工具定义辅助函数 ----

    private fun fn(name: String, desc: String, properties: JSONObject, required: JSONArray): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", properties).put("required", required)))

    private fun props(vararg pairs: Pair<String, JSONObject>): JSONObject = JSONObject().apply {
        pairs.forEach { (key, value) -> put(key, value) }
    }

    private fun req(vararg names: String): JSONArray = JSONArray().apply { names.forEach { put(it) } }

    private fun str(desc: String): JSONObject =
        JSONObject().put("type", "string").put("description", desc)

    private fun intProp(desc: String): JSONObject =
        JSONObject().put("type", "integer").put("description", desc)

    private fun boolProp(desc: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", desc)

    private fun strArray(desc: String): JSONObject =
        JSONObject().put("type", "array").put("description", desc)
            .put("items", JSONObject().put("type", "string"))
}
