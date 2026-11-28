package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * typert 远程 RPC（`POST /api/<namespace>/<method>`，payload.args）的最小适配。
 * 这些端点由 `@deepseek-ai/dsh-api-remotes` 暴露给斜杠命令、@文件/@会话引用与反馈 UI。
 */
internal class TypertRoutes(
    private val context: Context,
    private val engine: DshHostEngine,
    /** DshCommands 实现；未注入时回退到内置的最小命令表，保持可降级。 */
    private val commandDelegate: DshCommands? = null,
) {

    private val feedback = FeedbackStore(context.filesDir)

    fun supports(method: String): Boolean = method in SUPPORTED

    fun handle(method: String, args: JSONObject): Any? = when (method) {
        "commands/list" -> if (commandDelegate != null) commandDelegate.list(sessionIdOf(args)) else commands()
        "commands/execute" -> if (commandDelegate != null) executeWith(commandDelegate, args) else execute(args)
        "fileReferences/list" -> fileReferences(args.optString("query", ""))
        "sessionReferenceResolver/candidates" -> sessionCandidates(args.optString("query", ""))
        "goals/create" -> engine.handle("goal.create", JSONObject()
            .put("sessionId", args.optString("agentId"))
            .put("objective", args.optJSONObject("request")?.optString("objective") ?: ""))
        "goals/edit" -> engine.handle("goal.edit", JSONObject()
            .put("sessionId", args.optString("agentId"))
            .put("ref", args.opt("ref") ?: JSONObject.NULL)
            .put("objective", args.optJSONObject("request")?.optString("objective") ?: ""))
        "goals/pause" -> goalOp("goal.pause", args)
        "goals/resume" -> goalOp("goal.resume", args)
        "goals/complete" -> goalOp("goal.complete", args)
        "goals/clear" -> goalOp("goal.clear", args)
        "messageFeedback/add" -> JSONObject().put("id", feedback.add(
            args.optString("sessionId"),
            args.optString("kind", "like"),
            args.optString("value"),
            args.optString("ref").takeIf { it.isNotBlank() },
        ))
        "messageFeedback/list" -> feedback.list(args.optString("sessionId", "*"))
        "messageFeedback/remove" -> JSONObject().put("removed", feedback.remove(args.optString("id")))
        else -> throw DshHostEngine.RpcException("UNSUPPORTED", "no typert route for $method")
    }

    private fun goalOp(method: String, args: JSONObject): Any? = engine.handle(method, JSONObject()
        .put("sessionId", args.optString("agentId"))
        .put("ref", args.opt("ref") ?: JSONObject.NULL))

    /** typert 远程的 agent 参数在 wire 上是 agentId；旧调用方可能仍传 sessionId。 */
    private fun sessionIdOf(args: JSONObject): String =
        args.optString("agentId").ifBlank { args.optString("sessionId") }

    /**
     * 委托 DshCommands 返回 DSH `commands/execute` 远端契约的 result：
     * `{commandId, result:{kind,text}}`，由连接层包进 server-response 的 value。
     */
    private fun executeWith(delegate: DshCommands, args: JSONObject): Any? {
        val text = delegate.execute(
            sessionIdOf(args),
            args.optString("line"),
            args.optJSONArray("images") ?: JSONArray(),
        )
        val result = JSONObject()
            .put("kind", if (text.startsWith("错误：")) "error" else "success")
            .put("text", text)
        return JSONObject()
            .put("commandId", "dsh-" + java.util.UUID.randomUUID().toString())
            .put("result", result)
    }

    private fun commands(): JSONArray = JSONArray()
        .put(JSONObject().put("name", "compact").put("description", "压缩当前会话上下文"))
        .put(JSONObject().put("name", "goal").put("description", "设置或查看长任务目标")
            .put("input", JSONObject().put("hint", "<objective>").put("images", true)))
        .put(JSONObject().put("name", "permission").put("description", "切换权限预设（沙箱 + 审批策略）")
            .put("input", JSONObject().put("hint", "<preset>")))
        .put(JSONObject().put("name", "schedule").put("description", "设置定时跟进")
            .put("input", JSONObject().put("hint", "<when> <prompt>")))
        .put(JSONObject().put("name", "skill").put("description", "加载技能")
            .put("input", JSONObject().put("hint", "<name>")))
        .put(JSONObject().put("name", "echo").put("description", "回显文本")
            .put("input", JSONObject().put("hint", "text to echo")))

    private fun execute(args: JSONObject): Any? {
        val line = args.optString("line").trim()
        val body = line.removePrefix("/").trim()
        val (name, rest) = if (body.contains(' ')) body.substringBefore(' ') to body.substringAfter(' ').trim()
        else body to ""
        val sessionId = args.optString("agentId")
        return when (name) {
            "goal" -> engine.handle("goal.create", JSONObject().put("sessionId", sessionId).put("objective", rest))
            "echo" -> JSONObject().put("ok", true).put("value", JSONObject().put("text", rest))
            "permission" -> JSONObject().put("ok", true).put("value", JSONObject()
                .put("preset", rest.ifBlank { "ask" }).put("sandbox", "workspace-write"))
            "schedule" -> JSONObject().put("ok", true).put("value", JSONObject()
                .put("message", "定时跟进需要在会话中通过工具创建"))
            "compact", "clear", "skill" -> JSONObject().put("ok", true).put("value", JSONObject().put("accepted", true))
            else -> throw DshHostEngine.RpcException("UNSUPPORTED", "unknown command $name")
        }
    }

    /** @文件引用候选：在工作区内按查询前缀匹配。 */
    private fun fileReferences(query: String): JSONArray {
        val root = File(ai.deepseek.dsh.android.host.DirectoryPicker.selectedPath() ?: "/storage/emulated/0")
        val out = JSONArray()
        if (!root.isDirectory) return out
        root.walkTopDown().take(3000).forEach { f ->
            if (out.length() >= 50) return@forEach
            if (query.isBlank() || f.name.contains(query, true)) {
                out.put(JSONObject()
                    .put("path", f.absolutePath)
                    .put("kind", if (f.isDirectory) "directory" else "file"))
            }
        }
        return out
    }

    /** @会话引用候选：从持久化状态文件读取。 */
    private fun sessionCandidates(query: String): JSONArray {
        val out = JSONArray()
        val state = File(context.filesDir, "dsh-host-state.json")
        if (!state.isFile) return out
        try {
            val arr = JSONObject(state.readText()).optJSONArray("sessions") ?: return out
            for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                val id = s.optString("id")
                val label = s.optString("title").ifBlank { id }
                if (query.isBlank() || label.contains(query, true) || id.contains(query, true)) {
                    out.put(JSONObject()
                        .put("mention", "@$id")
                        .put("sessionId", id)
                        .put("label", label)
                        .put("createdAt", s.optLong("updatedAt", 0L)))
                }
            }
        } catch (_: Exception) {}
        return out
    }

    companion object {
        private val SUPPORTED = setOf(
            "commands/list", "commands/execute",
            "fileReferences/list", "sessionReferenceResolver/candidates",
            "goals/create", "goals/edit", "goals/pause", "goals/resume", "goals/complete", "goals/clear",
            "messageFeedback/add", "messageFeedback/list", "messageFeedback/remove",
        )
    }
}
