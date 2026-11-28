package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 设备内 DSH 斜杠命令：`commands/list` 的描述符与 `commands/execute` 的文本结果。
 *
 * 命令通过 [DshHostEngine] 的 RPC 入口和本地持久化状态兑现；本类自身不发网络请求，
 * 也不注册 HTTP 路由。执行结果是可直接交给模型/UI 的纯文本，失败以“错误：”开头。
 */
internal class DshCommands(
    private val engine: DshHostEngine,
    private val workspacePath: () -> String,
) {

    private data class Descriptor(
        val name: String,
        val description: String,
        val hint: String = "",
        val images: Boolean = false,
        val usage: String = "",
    )

    private val descriptors = listOf(
        Descriptor("compact", "压缩当前会话上下文", usage = "/compact（无参数）"),
        Descriptor(
            "goal", "设置或查看长任务目标",
            hint = "[<objective>|view|create|edit|pause|resume|complete|clear]", images = true,
            usage = "/goal 查看；/goal <objective> 创建；/goal edit <objective> 修改；" +
                "/goal pause|resume|complete|clear 控制状态",
        ),
        Descriptor("help", "查看斜杠命令帮助", hint = "[command]", usage = "/help [command]"),
        Descriptor("model", "选择模型", hint = "<model-id>", usage = "/model 列出可用模型；/model <model-id> 切换"),
        Descriptor(
            "permission", "切换权限预设（沙箱 + 审批策略）",
            hint = "<read-only|workspace-write|danger-full-access>",
            usage = "/permission 查看当前预设；/permission <preset> 切换",
        ),
        Descriptor("plugin", "列出已安装插件", hint = "[moduleName]", usage = "/plugin [moduleName]"),
        Descriptor(
            "schedule", "设置定时跟进",
            hint = "<list|create|view|edit|delete> ...",
            usage = "/schedule list；/schedule create <when> <prompt>；/schedule view|edit|delete <id>",
        ),
        Descriptor("skill", "加载技能", hint = "<name>", usage = "/skill 列出技能；/skill <name> 加载正文"),
        Descriptor("clear", "清空当前会话历史", usage = "/clear（无参数）"),
        Descriptor("echo", "回显文本", hint = "text to echo", images = true, usage = "/echo <text>"),
    )

    /** 中文与常见复数别名；精确名称优先级由 descriptors 保证。 */
    private val aliases = mapOf(
        "压缩" to "compact", "目标" to "goal", "计划" to "plan", "反馈" to "feedback",
        "权限" to "permission", "导出" to "export", "插件" to "plugin", "技能" to "skill",
        "定时" to "schedule", "模型" to "model", "清空" to "clear", "清除" to "clear",
        "帮助" to "help", "回显" to "echo", "?" to "help",
        "goals" to "goal", "permissions" to "permission", "models" to "model",
        "plugins" to "plugin", "skills" to "skill", "schedules" to "schedule",
    )

    /** `commands/list` 结果形状：`[{name,description,input?:{hint,images?}}]`。 */
    fun list(sessionId: String): JSONArray {
        val out = JSONArray()
        descriptors.forEach { d ->
            val item = JSONObject().put("name", d.name).put("description", d.description)
            if (d.hint.isNotBlank()) {
                val input = JSONObject().put("hint", d.hint)
                if (d.images) input.put("images", true)
                item.put("input", input)
            }
            out.put(item)
        }
        return out
    }

    /** `commands/execute`：返回渲染给模型/用户的文本；未知命令返回明确帮助。 */
    fun execute(sessionId: String, line: String, images: JSONArray): String {
        val body = line.trim()
        if (!body.startsWith("/")) return error("请输入斜杠命令（以 / 开头）。输入 /help 查看可用命令。")
        val raw = body.substring(1).trimStart()
        if (raw.isBlank()) return error("空命令。输入 /help 查看可用命令。")

        val split = splitFirst(raw)
        val token = split.first.lowercase(Locale.ROOT)
        val name = if (descriptors.any { it.name == token }) token else aliases[token] ?: token
        val rest = split.second
        return try {
            when (name) {
                "compact" -> compact(sessionId)
                "goal" -> goal(sessionId, rest, images)
                "permission" -> permission(rest)
                "schedule" -> schedule(sessionId, rest)
                "model" -> model(rest)
                "clear" -> clear(sessionId)
                "skill" -> skill(rest)
                "plugin" -> plugin(rest)
                "help" -> help(rest)
                "echo" -> echo(rest, images)
                else -> error("未知命令 /${split.first}。\n可用命令：${descriptors.joinToString(", ") { "/" + it.name }}\n输入 /help 查看用法。")
            }
        } catch (e: DshHostEngine.RpcException) {
            error("${e.code}: ${e.message}")
        } catch (e: Exception) {
            error("命令执行失败：${e.message ?: e::class.java.simpleName}")
        }
    }

    // ---- 命令实现 ----

    /**
     * `/compact`：历史事件不多时明确报告无可压缩内容；否则用本地文本摘要替换旧事件，
     * 摘要写入会话 summary，使后续 agent 请求共享同一份压缩结果。不调用 LLM。
     */
    @Suppress("UNCHECKED_CAST")
    private fun compact(sessionId: String): String {
        val history = rpc("session.history", "sessionId" to sessionId)
        val events = history.optJSONArray("events") ?: JSONArray()
        if (events.length() == 0) return "没有可压缩的历史。"

        val digest = buildDigest(events)
        val compacted = withSession(sessionId, save = true) { s ->
            val list = fieldValue(s, "events") as? MutableList<JSONObject> ?: return@withSession 0
            val count = list.size
            val seq = (fieldValue(s, "seq") as? Number)?.toInt() ?: 0
            list.clear()
            list.add(JSONObject()
                .put("type", "user/message")
                .put("seq", seq + 1)
                .put("time", System.currentTimeMillis())
                .put("data", JSONObject()
                    .put("content", JSONArray().put(JSONObject()
                        .put("type", "text")
                        .put("text", digest)))
                    .put("source", JSONObject().put("kind", "user")))
                .put("surfaceOp", "append"))
            setField(s, "seq", seq + 1)
            setField(s, "summary", digest)
            setField(s, "updatedAt", System.currentTimeMillis())
            count
        }
        return if (compacted != null && compacted > 0) {
            "已压缩 $compacted 条历史事件；后续对话使用本地摘要作为上下文。"
        } else {
            "已生成压缩摘要，但会话状态不可写：\n$digest"
        }
    }

    /** `/goal`：按 DSH 的 goal 命令语法解析，子命令之外的输入即目标正文。 */
    private fun goal(sessionId: String, rest: String, images: JSONArray): String {
        val usage = "用法：/goal [<objective>|view|create <objective>|edit <objective>|pause|resume|complete|clear]"
        val input = rest.trim()
        val split = splitFirst(input)
        val verb = split.first.lowercase(Locale.ROOT)
        val arg = split.second

        return when (verb) {
            "", "view", "show", "get" -> viewGoal(sessionId)
            "create", "new", "set" -> createGoal(sessionId, arg, images, usage)
            "edit", "update" -> {
                if (arg.isBlank()) error("编辑目标需要提供新目标。$usage")
                else {
                    engine.handle("goal.edit", goalPayload(sessionId, arg))
                    "目标已更新：$arg${attachmentNote(images)}"
                }
            }
            "pause" -> {
                engine.handle("goal.pause", goalPayload(sessionId))
                "目标已暂停。使用 /goal resume 恢复。"
            }
            "resume" -> {
                engine.handle("goal.resume", goalPayload(sessionId))
                "目标已恢复。使用 /goal view 查看。"
            }
            "complete", "done" -> {
                engine.handle("goal.complete", goalPayload(sessionId))
                "目标已标记完成。使用 /goal clear 清除或使用 /goal <objective> 创建新目标。"
            }
            "clear", "delete" -> {
                engine.handle("goal.clear", goalPayload(sessionId))
                "目标已清除。"
            }
            else -> createGoal(sessionId, input, images, usage)
        }
    }

    private fun createGoal(sessionId: String, objective: String, images: JSONArray, usage: String): String {
        if (objective.isBlank()) return error("创建目标需要提供目标正文。$usage")
        val result = rpc("goal.create", "sessionId" to sessionId, "objective" to objective)
        val revision = result.optJSONObject("ref")?.optInt("revision", 1) ?: 1
        return "目标已创建：$objective${attachmentNote(images)}\n修订：$revision；使用 /goal view 查看，/goal edit 修改。"
    }

    private fun goalPayload(sessionId: String, objective: String? = null): JSONObject =
        JSONObject().put("sessionId", sessionId).apply {
            if (objective != null) put("objective", objective)
        }

    private fun viewGoal(sessionId: String): String {
        val goals = goalMap() ?: return error("无法读取目标状态。")
        val goal = synchronized(goals) {
            val direct = goals["$sessionId-goal"]
            if (direct != null) direct
            else goals.values.firstOrNull { g ->
                (g as? JSONObject)?.optString("id", "")?.startsWith(sessionId) == true
            }
        } as? JSONObject
        if (goal == null) return "当前没有目标。使用 /goal <objective> 创建。"

        val status = goal.optString("status").ifBlank { "active" }
        return listOf(
            "目标：${goal.optString("objective").ifBlank { "(空)" }}",
            "状态：$status",
            "轮次上限：${goal.optInt("maxGoalRounds", 5)}",
            "修订：${goal.optInt("revision", 0)}",
            "",
            "可用命令：/goal edit <objective>、/goal pause、/goal resume、/goal complete、/goal clear",
        ).joinToString("\n")
    }

    /** `/permission`：settings 的 permission 命名空间保存新会话默认预设。 */
    private fun permission(rest: String): String {
        val presets = linkedMapOf(
            "read-only" to "只读：仅允许读取和搜索",
            "workspace-write" to "工作区可写：越权操作需要审批（默认）",
            "danger-full-access" to "完全访问：无需审批",
        )
        val options = presets.entries.joinToString("；") { "${it.key}（${it.value}）" }
        val arg = rest.trim()
        val lower = arg.lowercase(Locale.ROOT)
        if (arg.isBlank() || lower in setOf("list", "view", "show", "查看")) {
            val current = settingValue("permission").optString("defaultPreset").ifBlank { "workspace-write" }
            return "当前权限预设：$current\n可选：$options\n用法：/permission <preset>"
        }
        val preset = when (lower) {
            "ro", "read" -> "read-only"
            "write", "workspace" -> "workspace-write"
            "full", "all" -> "danger-full-access"
            else -> lower
        }
        if (preset !in presets) return error("未知权限预设：$arg。可选：$options")
        rpc(
            "settings.update",
            "ns" to "permission",
            "patch" to JSONObject().put("defaultPreset", preset),
        )
        return "权限预设已切换为 $preset（${presets[preset]}）。"
    }

    /** `/schedule`：复用引擎暴露的持久化 ScheduleStore，不经过网络。 */
    private fun schedule(sessionId: String, rest: String): String {
        val store = engine.exposedScheduleStore()
        val split = splitFirst(rest.trim())
        val verb = split.first.lowercase(Locale.ROOT)
        val arg = split.second
        return when (verb) {
            "", "list", "ls", "查看" -> {
                val items = store.list(sessionId)
                if (items.length() == 0) "当前会话没有定时任务。"
                else buildString {
                    append("当前会话的定时任务（${items.length()}）：\n")
                    for (i in 0 until items.length()) {
                        val item = items.optJSONObject(i) ?: continue
                        append("- ${item.optString("id")}｜${formatDue(item.optLong("dueAt"))}｜" +
                            "${if (item.optBoolean("fired")) "已触发" else "待触发"}｜${item.optString("prompt")}\n")
                    }
                    append("用法：/schedule view|edit|delete <id>")
                }
            }
            "create", "add", "new", "创建" -> {
                val (delay, prompt) = parseWhen(arg)
                    ?: return error("用法：/schedule create <when> <prompt>，例如 /schedule create 10m 检查构建结果")
                val id = store.add(sessionId, System.currentTimeMillis() + delay, prompt)
                "已创建定时跟进 $id：${formatDelay(delay)}后提醒“$prompt”。"
            }
            "view", "show", "详情" -> {
                val item = findSchedule(store.list(sessionId), arg)
                    ?: return error("未找到定时任务 $arg。输入 /schedule list 查看。")
                "任务：${item.optString("id")}\n触发时间：${formatDue(item.optLong("dueAt"))}\n" +
                    "内容：${item.optString("prompt")}\n类型：${item.optString("kind")}\n" +
                    "状态：${if (item.optBoolean("fired")) "已触发" else "待触发"}"
            }
            "edit", "update", "编辑" -> {
                val target = splitFirst(arg)
                val item = findSchedule(store.list(sessionId), target.first)
                    ?: return error("未找到定时任务 ${target.first}。输入 /schedule list 查看。")
                if (target.second.isBlank()) return error("用法：/schedule edit <id> <新内容>")
                store.remove(item.optString("id"))
                val id = store.add(
                    sessionId, item.optLong("dueAt"), target.second,
                    item.optString("kind").ifBlank { "followup" },
                )
                "定时任务已更新为 $id：${item.optString("prompt")} → ${target.second}"
            }
            "delete", "remove", "rm", "删除" -> {
                val item = findSchedule(store.list(sessionId), arg)
                    ?: return error("未找到定时任务 $arg。输入 /schedule list 查看。")
                if (store.remove(item.optString("id"))) "定时任务 ${item.optString("id")} 已删除。"
                else error("定时任务删除失败。")
            }
            else -> {
                val (delay, prompt) = parseWhen(rest.trim())
                    ?: return error("未知调度操作：$verb。用法：/schedule <list|create|view|edit|delete> ...")
                val id = store.add(sessionId, System.currentTimeMillis() + delay, prompt)
                "已创建定时跟进 $id：${formatDelay(delay)}后提醒“$prompt”。"
            }
        }
    }

    /** `/model`：模型来自 llm.models，选择写入 llm-deepseek 的 settings 值，立即影响下一次请求。 */
    private fun model(rest: String): String {
        val models = availableModels()
        val options = models.joinToString("\n") { "- ${it.id}（${it.name}）" }
            .ifBlank { "- 未发现可用模型" }
        val arg = rest.trim()
        val lower = arg.lowercase(Locale.ROOT)
        if (arg.isBlank() || lower in setOf("list", "view", "show", "当前")) {
            return "当前模型：${currentModel()}\n可用模型：\n$options\n用法：/model <model-id>"
        }
        val target = models.firstOrNull { it.id.equals(arg, true) || it.name.equals(arg, true) }
            ?: return error("未知模型：$arg。可用模型：\n$options")
        rpc(
            "settings.update",
            "ns" to "llm-deepseek",
            "patch" to JSONObject().put("model", target.id),
        )
        runCatching {
            engine.handle("session.selectModel", JSONObject()
                .put("provider", "deepseek-official")
                .put("model", target.id))
        }
        return "已切换模型为 ${target.id}（${target.name}）。"
    }

    /** `/clear`：清空会话事件与摘要；保留会话本身，后续输入从空白上下文开始。 */
    @Suppress("UNCHECKED_CAST")
    private fun clear(sessionId: String): String {
        val done = withSession(sessionId, save = true) { s ->
            (fieldValue(s, "events") as? MutableList<JSONObject>)?.clear()
            setField(s, "summary", null)
            setField(s, "blank", true)
            setField(s, "updatedAt", System.currentTimeMillis())
            true
        } ?: false
        return if (done) "已清空会话 $sessionId 的历史。" else error("无法清空会话 $sessionId：会话不存在或状态不可写。")
    }

    /** `/skill`：先用引擎的技能目录，再回退到工作区中的 SKILL.md。 */
    private fun skill(rest: String): String {
        val listed = skillEntries()
        val names = listed.joinToString("、") { it.first }.ifBlank { "(无)" }
        val arg = rest.trim()
        if (arg.isBlank() || arg.equals("list", true)) {
            if (listed.isEmpty()) return "当前工作区没有可用技能（已查找 .dsh/skills 与 .agents/skills）。"
            return "可用技能：$names\n用法：/skill <name>"
        }
        val content = try { engine.skillContent(arg) } catch (_: Exception) { null }
            ?: readSkillFromWorkspace(arg)
            ?: return error("未找到技能：$arg。可用技能：$names")
        return if (content.length > 12_000) content.take(12_000) + "\n（内容已截断）" else content
    }

    /** `/plugin`：展示 APK assets 中实际打包的插件清单。 */
    private fun plugin(rest: String): String {
        val entries = try {
            (engine.handle("pluginInventory/list", JSONObject()) as? JSONObject)
                ?.optJSONArray("entries") ?: JSONArray()
        } catch (_: Exception) {
            JSONArray()
        }
        val arg = rest.trim()
        if (arg.isBlank() || arg.equals("list", true)) {
            if (entries.length() == 0) return "未发现已安装插件。"
            return buildString {
                append("已安装插件（${entries.length()}）：\n")
                for (i in 0 until entries.length()) {
                    val e = entries.optJSONObject(i) ?: continue
                    val name = e.optString("moduleName").ifBlank { e.optString("entryId") }
                    append("- $name｜${e.optString("fiberPhase")}｜${if (e.optBoolean("enabled")) "启用" else "停用"}\n")
                }
                append("用法：/plugin <moduleName> 查看详情")
            }
        }
        for (i in 0 until entries.length()) {
            val e = entries.optJSONObject(i) ?: continue
            val name = e.optString("moduleName").ifBlank { e.optString("entryId") }
            if (name.equals(arg, true)) {
                return buildString {
                    append("插件：$name\n")
                    append("入口：${e.optString("entryId")}\n")
                    append("阶段：${e.optString("fiberPhase")}\n")
                    append("状态：${if (e.optBoolean("enabled")) "启用" else "停用"}\n")
                    append("描述：${e.optString("description").ifBlank { "（无）" }}")
                }
            }
        }
        return error("未找到插件：$arg。输入 /plugin 查看列表。")
    }

    private fun help(rest: String): String {
        val arg = rest.trim()
        if (arg.isBlank()) {
            return buildString {
                append("DSH 斜杠命令：\n")
                descriptors.forEach { append("/${it.name} — ${it.description}\n") }
                append("\n输入 /help <command> 查看单个命令用法。")
            }
        }
        val token = arg.lowercase(Locale.ROOT)
        val name = if (descriptors.any { it.name == token }) token else aliases[token] ?: token
        val d = descriptors.firstOrNull { it.name == name }
            ?: return error("未知命令 /$arg。输入 /help 查看可用命令。")
        val hint = if (d.hint.isBlank()) "" else " ${d.hint}"
        return "/${d.name} — ${d.description}\n用法：${d.usage.ifBlank { "/${d.name}$hint" }}"
    }

    private fun echo(rest: String, images: JSONArray): String {
        val text = rest.ifBlank { "(空)" }
        val suffix = if (images.length() > 0) "（另收到 ${images.length()} 张图片）" else ""
        return text + suffix
    }

    // ---- RPC / 本地状态辅助 ----

    private fun rpc(method: String, vararg params: Pair<String, Any>): JSONObject {
        val payload = JSONObject()
        params.forEach { (key, value) -> payload.put(key, value) }
        return engine.handle(method, payload) as? JSONObject ?: JSONObject()
    }

    private fun settingValue(ns: String): JSONObject {
        val namespaces = rpc("settings.describe").optJSONArray("namespaces") ?: return JSONObject()
        for (i in 0 until namespaces.length()) {
            val row = namespaces.optJSONObject(i) ?: continue
            if (row.optString("ns") == ns) return row.optJSONObject("value") ?: JSONObject()
        }
        return JSONObject()
    }

    private data class ModelEntry(val id: String, val name: String)

    private fun availableModels(): List<ModelEntry> {
        val groups = (runCatching { engine.handle("llm.models", JSONObject()) }.getOrNull() as? JSONObject)
            ?.optJSONArray("groups") ?: return emptyList()
        val out = mutableListOf<ModelEntry>()
        for (i in 0 until groups.length()) {
            val models = groups.optJSONObject(i)?.optJSONArray("models") ?: continue
            for (j in 0 until models.length()) {
                val m = models.optJSONObject(j) ?: continue
                val id = m.optString("id")
                if (id.isNotBlank()) out.add(ModelEntry(id, m.optString("name").ifBlank { id }))
            }
        }
        return out
    }

    private fun currentModel(): String = ((runCatching { engine.handle("session.models", JSONObject()) }
        .getOrNull() as? JSONObject)?.optJSONObject("current")?.optString("model"))
        ?.ifBlank { "未知" } ?: "未知"

    private fun skillEntries(): List<Pair<String, String>> {
        val arr = (runCatching { engine.handle("skill.list", JSONObject()) }.getOrNull() as? JSONObject)
            ?.optJSONArray("skills") ?: return emptyList()
        val out = mutableListOf<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val name = s.optString("name")
            if (name.isNotBlank()) out.add(name to s.optString("description"))
        }
        return out
    }

    private fun readSkillFromWorkspace(name: String): String? {
        if (name.contains("..") || name.startsWith("/") || name.contains("\\")) return null
        val root = File(workspacePath())
        val candidates = listOf(
            File(root, ".dsh/skills/$name/SKILL.md"),
            File(root, ".dsh/skills/$name.md"),
            File(root, ".agents/skills/$name/SKILL.md"),
            File(root, ".agents/skills/$name.md"),
        )
        val file = candidates.firstOrNull { it.isFile } ?: return null
        val text = try { file.readText() } catch (_: Exception) { return null }
        val body = if (text.startsWith("---") && text.indexOf("---", 3) >= 0) {
            text.substringAfter("---").substringAfter("---").trim()
        } else text.trim()
        return "<skill_content name=\"$name\">\n<skill_instructions>\n$body\n</skill_instructions>\n</skill_content>"
    }

    private fun attachmentNote(images: JSONArray): String =
        if (images.length() > 0) "（已附带 ${images.length()} 张图片引用）" else ""

    private fun splitFirst(text: String): Pair<String, String> {
        val t = text.trim()
        val idx = t.indexOfFirst { it.isWhitespace() }
        return if (idx < 0) t to "" else t.substring(0, idx) to t.substring(idx).trim()
    }

    private fun parseWhen(arg: String): Pair<Long, String>? {
        val split = splitFirst(arg)
        if (split.second.isBlank()) return null
        val delay = parseDelay(split.first) ?: return null
        return delay to split.second
    }

    private fun parseDelay(token: String): Long? {
        val m = Regex("""(?i)^(\d+)\s*(ms|s|m|h|d)?$""").matchEntire(token.trim()) ?: return null
        val n = m.groupValues[1].toLongOrNull() ?: return null
        return when (m.groupValues[2].lowercase(Locale.ROOT)) {
            "ms", "" -> n
            "s" -> n * 1_000
            "m" -> n * 60_000
            "h" -> n * 3_600_000
            "d" -> n * 86_400_000
            else -> null
        }
    }

    private fun formatDelay(ms: Long): String = when {
        ms < 1_000 -> "$ms 毫秒"
        ms < 60_000 -> "${ms / 1_000} 秒"
        ms < 3_600_000 -> "${ms / 60_000} 分钟"
        ms < 86_400_000 -> "${ms / 3_600_000} 小时"
        else -> "${ms / 86_400_000} 天"
    }

    private fun formatDue(dueAt: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(java.util.Date(dueAt))

    private fun findSchedule(items: JSONArray, idOrPrefix: String): JSONObject? {
        if (idOrPrefix.isBlank()) return null
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.equals(idOrPrefix, true) || id.startsWith(idOrPrefix, true)) return item
        }
        return null
    }

    private fun blockText(blocks: JSONArray?): String {
        if (blocks == null) return ""
        val sb = StringBuilder()
        for (i in 0 until blocks.length()) {
            val b = blocks.optJSONObject(i) ?: continue
            when (b.optString("type")) {
                "text" -> sb.append(b.optString("text"))
                "tool-result" -> sb.append(blockText(b.optJSONArray("content")))
            }
        }
        return sb.toString()
    }

    private fun buildDigest(events: JSONArray): String {
        val sb = StringBuilder("以下是此前对话的本地压缩摘要（未调用模型生成）：\n")
        var budget = 8_000
        for (i in 0 until events.length()) {
            if (budget <= 0) break
            val ev = events.optJSONObject(i)?.optJSONObject("event") ?: continue
            val data = ev.optJSONObject("data") ?: continue
            val label = when (ev.optString("type")) {
                "user/message" -> "用户"
                "assistant/message" -> "助手"
                "tool/result" -> "工具结果"
                "compaction/summary" -> "历史摘要"
                else -> continue
            }
            val text = if (ev.optString("type") == "assistant/message" || ev.optString("type") == "tool/result") {
                blockText(data.optJSONObject("message")?.optJSONArray("content"))
            } else {
                blockText(data.optJSONArray("content"))
                    .ifBlank { blockText(data.optJSONArray("summary")) }
            }
            if (text.isBlank()) continue
            val line = "- $label：${text.take(400)}\n"
            sb.append(line)
            budget -= line.length
        }
        if (budget <= 0) sb.append("（摘要已截断）")
        return sb.toString()
    }

    /** 引擎没有暴露会话写入 RPC；这里只读写引擎自身的持久化对象，不引入任何新依赖。 */
    private fun engineSessions(): MutableMap<String, Any>? = try {
        val field = DshHostEngine::class.java.getDeclaredField("sessions")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        field.get(engine) as? MutableMap<String, Any>
    } catch (_: Exception) {
        null
    }

    private fun goalMap(): MutableMap<String, Any>? = try {
        val field = DshHostEngine::class.java.getDeclaredField("goals")
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        field.get(engine) as? MutableMap<String, Any>
    } catch (_: Exception) {
        null
    }

    private fun fieldValue(target: Any, name: String): Any? = try {
        val field = target.javaClass.getDeclaredField(name)
        field.isAccessible = true
        field.get(target)
    } catch (_: Exception) {
        null
    }

    private fun setField(target: Any, name: String, value: Any?) {
        try {
            val field = target.javaClass.getDeclaredField(name)
            field.isAccessible = true
            field.set(target, value)
        } catch (_: Exception) {
        }
    }

    private fun saveEngineState() {
        try {
            val method = DshHostEngine::class.java.getDeclaredMethod("saveState")
            method.isAccessible = true
            method.invoke(engine)
        } catch (_: Exception) {
        }
    }

    private fun <T> withSession(sessionId: String, save: Boolean, block: (Any) -> T): T? {
        val sessions = engineSessions() ?: return null
        synchronized(sessions) {
            val session = sessions[sessionId] ?: return null
            val result = block(session)
            if (save) saveEngineState()
            return result
        }
    }

    private fun error(text: String): String = "错误：$text"
}
