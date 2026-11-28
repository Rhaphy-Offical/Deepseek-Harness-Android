package ai.deepseek.dsh.android.host

import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 工作区路径校验的唯一实现：同一包下的 ExtraTools / MediaTools / ApprovalPolicy 共用。
 *
 * 必须是 `p == root || p.startsWith(root + File.separator)`，不能用裸 `startsWith(root)`：
 * `/dsh-workspace-backup/...` 会匹配 `/dsh-workspace`。两侧都先做 canonical 化，
 * 符号链接 / `..` 穿越在此被消解；无法规范化时 fail-closed。
 */
internal fun insideWorkspace(path: String, root: String): Boolean = try {
    insideWorkspaceCanonical(path, File(root).canonicalPath)
} catch (_: Exception) {
    false
}

/**
 * 与 [insideWorkspace] 完全相同的边界判定，供一次扫描里复用已算好的 canonical 根目录。
 * rootCanonical 为 null（根目录无法规范化）时 fail-closed 返回 false，与原实现一致。
 */
internal fun insideWorkspaceCanonical(path: String, rootCanonical: String?): Boolean {
    if (rootCanonical == null) return false
    return try {
        val p = File(path).canonicalPath
        p == rootCanonical || p.startsWith(rootCanonical + File.separator)
    } catch (_: Exception) {
        false
    }
}

/**
 * 补齐 DSH 已有、但设备宿主尚未实现的一类工具。
 *
 * 仅依赖 Android 框架与 org.json；所有持久化都落在 workspacePath() 下的
 * `.dsh-extra/`，不触碰应用私有目录，也不添加新依赖。工具结果一律返回纯文本。
 *
 * 构造参数只有工作区路径与命令执行器：需要会话数据的工具读取工作区内的
 * `.dsh-extra/sessions.json` 索引（由宿主按需写入），格式见各方法注释。
 */
class ExtraTools(
    private val workspacePath: () -> String,
    private val shellExec: (String, String?) -> DeviceShell.Result,
    /** 由宿主注入的权威审批预设读写口（与 DshCtl / ApprovalPolicy 同一实例、同一偏好键）。 */
    private val presetGet: (() -> String)? = null,
    private val presetSet: ((String) -> Boolean)? = null,
) {

    data class Result(val text: String, val isError: Boolean = false)

    @Volatile
    private var pwshAvailable: Boolean? = null

    // ---- OpenAI function calling 定义 ----

    /** full OpenAI 工具定义数组，可直接追加到 DshHostEngine.toolSchemas()。 */
    fun schemas(): JSONArray = JSONArray()
        .put(fn("pwsh", "Run a PowerShell-dialect command. On Android pwsh is usually absent; the call falls back to /system/bin/sh and the result says so explicitly. Do not rely on PowerShell-only syntax unless the result confirms pwsh was used.", props(
            "command" to str("PowerShell command line"),
            "description" to str("Short description of what the command does"),
            "workdir" to str("Optional working directory inside the workspace")),
            req("command")))
        .put(fn("read_image", "Read an image inside the workspace and return dimensions, mime and base64 bytes as text (not an image content block). Accepts file_path or path (absolute path / file:// URI); either alias is accepted. content:// URIs are refused: this tool has no Context/ContentResolver to read them, so it reports the limitation instead of faking success.", props(
            "file_path" to str("Image path or file:// URI inside the workspace (DSH alias)"),
            "path" to str("Same as file_path; accepted for backward compatibility")),
            req()))
        .put(fn("session_stats", "Aggregate counts from the session index.", props(), req()))
        .put(fn("session_export_list", "List session exports found under the workspace.", props(), req()))
        .put(fn("list_workspace", "Inspect the workspace and list a directory inside it.", props(
            "path" to str("Subdirectory inside the workspace (default: workspace root)")),
            req()))
        .put(fn("todo_read", "Read the current todo checklist as a markdown list.", props(
            "sessionId" to str("Optional session id for a session-specific checklist")),
            req()))
        .put(fn("web_search_deepseek", "DeepSeek web search. Requires a search endpoint/key configured in .dsh-extra/config.json; otherwise returns setup instructions. Use web_search as the keyless fallback.", props(
            "queries" to strArray("Search queries"),
            "query" to str("Single query (alternative to queries)")),
            req()))
        .put(fn("permission_preset", "Get, set or list the app-level sandbox/approval preset of the CLASSIC host. The authoritative value is ApprovalPolicy's SharedPreferences key (shared with dshctl); 'set' requires the host to be wired to that policy. .dsh-extra/config.json is display-only and never written by this tool. The WebView preview Worker has its own DSH session policy: 'approval_status' reports this host's policy, not the Worker's.", props(
            "action" to str("get|set|list"),
            "preset" to str("strict|standard|permissive (required for set)")),
            req("action")))

    private fun fn(name: String, desc: String, properties: JSONObject, required: JSONArray): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", properties).put("required", required)))

    private fun props(vararg pairs: Pair<String, JSONObject>): JSONObject = JSONObject().apply {
        pairs.forEach { (k, v) -> put(k, v) }
    }

    private fun req(vararg names: String): JSONArray = JSONArray().apply { names.forEach { put(it) } }

    private fun str(desc: String): JSONObject =
        JSONObject().put("type", "string").put("description", desc)

    private fun intProp(desc: String): JSONObject =
        JSONObject().put("type", "integer").put("description", desc)

    private fun strArray(desc: String): JSONObject =
        JSONObject().put("type", "array").put("description", desc)
            .put("items", JSONObject().put("type", "string"))

    // ---- 执行入口 ----

    @Synchronized
    fun execute(name: String, args: JSONObject): Result = try {
        when (name) {
            "pwsh" -> pwsh(args)
            "read_image" -> readImage(args)
            "session_stats" -> sessionStats()
            "session_export_list", "session_export" -> sessionExportList()
            "list_workspace" -> listWorkspace(args)
            "todo_read" -> todoRead(args)
            "web_search_deepseek" -> webSearchDeepSeek(args)
            "permission_preset" -> permissionPreset(args)
            else -> Result("未知工具 $name", true)
        }
    } catch (e: Exception) {
        Result("工具 $name 执行失败：${e.message ?: e.javaClass.simpleName}", true)
    }

    // ---- shell 方言 ----

    private fun pwsh(args: JSONObject): Result {
        val command = args.optString("command").trim()
        if (command.isEmpty()) return Result("pwsh: 缺少 command", true)
        val rawDir = args.optString("workdir")
        val workdir = if (rawDir.isBlank()) null else {
            val root = File(workspacePath()).canonicalFile
            val dir = (if (rawDir.startsWith("/")) File(rawDir) else File(root, rawDir)).canonicalFile
            if (!insideWorkspace(dir)) return Result("pwsh: workdir 超出工作区：$rawDir", true)
            dir.canonicalPath
        }

        if (pwshAvailable == null) {
            val probe = shellExec("command -v pwsh || command -v powershell || true", null)
            pwshAvailable = probe.stdout.trim().isNotBlank()
        }
        return if (pwshAvailable == true) {
            // PowerShell 用 '' 转义单引号，再交给 sh -c 时整体加一层引号。
            val ps = command.replace("'", "''")
            Result(shellText(shellExec("pwsh -NoProfile -Command ${shQuote(ps)}", workdir)))
        } else {
            val r = shellExec(command, workdir)
            Result("[pwsh 不可用，已降级为 /system/bin/sh；PowerShell 语法（\$env:、Get-* 等）不会生效]\n" +
                shellText(r))
        }
    }

    private fun shellText(r: DeviceShell.Result): String {
        val body = listOf(r.stdout, r.stderr)
            .filter { it.isNotBlank() }
            .joinToString("\n")
            .ifBlank { "[命令无输出]" }
        return "$body\n[exitCode=${r.exitCode}, backend=${r.backend}]"
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    // ---- 图片读取（独立于 MediaTools） ----

    private fun readImage(args: JSONObject): Result {
        // DSH 原版用 file_path；Android 旧调用方用 path / source，三个别名都接受。
        val raw = args.optString("file_path")
            .ifBlank { args.optString("path") }
            .ifBlank { args.optString("source") }.trim()
        if (raw.isEmpty()) return Result("read_image: 缺少 file_path/path", true)
        if (raw.startsWith("content://")) {
            return Result("read_image: content:// URI 需要 Context/ContentResolver 才能读取，" +
                "本工具运行在无 Context 的独立后端，无法支持（不会返回伪造的成功）。" +
                "请先把图片复制到工作区，再用 file_path/path 传绝对路径读取；" +
                "需要 SAF 图片的场合请使用带 Context 的图片入口。", true)
        }
        val target = (if (raw.startsWith("file://")) File(raw.removePrefix("file://")) else File(raw)).canonicalFile
        if (!insideWorkspace(target.path, workspacePath())) return Result("read_image: 路径超出工作区：$raw", true)
        if (!target.isFile) return Result("read_image: 文件不存在：$target", true)
        return try {
            val bytes = target.readBytes()
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                ?: return Result("read_image: 无法解码图片：$target", true)
            val width = bmp.width
            val height = bmp.height
            bmp.recycle()
            val mime = when (target.extension.lowercase(Locale.US)) {
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "gif" -> "image/gif"
                "webp" -> "image/webp"
                else -> "application/octet-stream"
            }
            Result("path=${target.canonicalPath}\nwidth=$width\nheight=$height\n" +
                "mime=$mime\nbytes=${bytes.size}\nbase64=" + Base64.encodeToString(bytes, Base64.NO_WRAP))
        } catch (e: Exception) {
            Result("read_image 失败：${e.message}", true)
        }
    }

    // ---- 定时跟进 ----

    /** 记录形状与 ScheduleStore.schedule.json 一致：{id,sessionId,dueAt,prompt,kind,createdAt,fired}。 */
    private fun scheduleList(args: JSONObject): Result {
        val root = readObj("schedules.json")
        val sid = args.optString("sessionId")
        val limit = args.optInt("limit", 100).coerceAtLeast(1)
        val rows = mutableListOf<String>()
        root.keys().forEach { key ->
            val item = root.optJSONObject(key) ?: return@forEach
            if (sid.isNotBlank() && item.optString("sessionId") != sid) return@forEach
            rows.add("- ${item.optString("id", key)} | due=${iso(item.optLong("dueAt"))} " +
                "| session=${item.optString("sessionId")} | fired=${item.optBoolean("fired")} " +
                "| ${item.optString("prompt")}")
            if (rows.size >= limit) return@forEach
        }
        val text = if (rows.isEmpty()) "没有定时跟进任务" else rows.joinToString("\n", "定时跟进（${rows.size} 条）：\n")
        return Result(text)
    }

    private fun scheduleCancel(args: JSONObject): Result {
        val id = args.optString("id")
        if (id.isBlank()) return Result("schedule_cancel: 缺少 id", true)
        val root = readObj("schedules.json")
        val removed = root.remove(id) != null
        if (removed) writeObj("schedules.json", root)
        return Result(if (removed) "已取消定时跟进：$id" else "未找到定时跟进：$id", !removed)
    }

    // ---- 目标 ----

    private fun createGoal(args: JSONObject): Result {
        val title = args.optString("title").ifBlank { args.optString("objective") }.trim()
        if (title.isEmpty()) return Result("create_goal: 缺少 title", true)
        val root = readObj("goals.json")
        val id = args.optString("id").ifBlank { "goal-${UUID.randomUUID()}" }
        val now = System.currentTimeMillis()
        val goal = JSONObject()
            .put("id", id)
            .put("title", title)
            .put("description", args.optString("description"))
            .put("status", "active")
            .put("parentId", args.optString("parentId").ifBlank { JSONObject.NULL })
            .put("notes", JSONArray())
            .put("revision", 1)
            .put("createdAt", now)
            .put("updatedAt", now)
        root.put(id, goal)
        writeObj("goals.json", root)
        return Result("已创建目标：$id\n${goal.toString(2)}")
    }

    private fun getGoal(args: JSONObject): Result {
        val id = args.optString("id")
        val goal = readObj("goals.json").optJSONObject(id)
            ?: return Result("未找到目标：$id", true)
        return Result(goal.toString(2))
    }

    private fun updateGoal(args: JSONObject): Result {
        val id = args.optString("id")
        val root = readObj("goals.json")
        val goal = root.optJSONObject(id) ?: return Result("未找到目标：$id", true)
        val status = args.optString("status")
        if (status.isNotBlank()) {
            if (status !in setOf("active", "paused", "completed", "blocked")) {
                return Result("无效状态：$status（可用 active|paused|completed|blocked）", true)
            }
            goal.put("status", status)
        }
        if (args.has("title")) goal.put("title", args.optString("title"))
        if (args.has("description")) goal.put("description", args.optString("description"))
        val note = args.optString("note")
        if (note.isNotBlank()) {
            val notes = goal.optJSONArray("notes") ?: JSONArray()
            notes.put(JSONObject().put("at", System.currentTimeMillis()).put("text", note))
            goal.put("notes", notes)
        }
        goal.put("revision", goal.optInt("revision") + 1)
            .put("updatedAt", System.currentTimeMillis())
        root.put(id, goal)
        writeObj("goals.json", root)
        return Result("已更新目标：$id\n${goal.toString(2)}")
    }

    private fun listGoals(args: JSONObject): Result {
        val status = args.optString("status")
        val root = readObj("goals.json")
        val rows = mutableListOf<String>()
        root.keys().forEach { key ->
            val g = root.optJSONObject(key) ?: return@forEach
            if (status.isNotBlank() && g.optString("status") != status) return@forEach
            rows.add("- ${g.optString("id", key)} [${g.optString("status")}] " +
                "${g.optString("title")} (rev=${g.optInt("revision")})")
        }
        return Result(if (rows.isEmpty()) "没有目标" else rows.joinToString("\n", "目标（${rows.size} 个）：\n"))
    }

    // ---- 会话 ----

    /** 会话索引：JSON 数组，元素为 {id,title,summary,updatedAt,cwd,status,events:[...]}。 */
    private fun sessions(): JSONArray = readArr("sessions.json")

    private fun listSession(args: JSONObject): Result {
        val arr = sessions()
        val limit = args.optInt("limit", 50).coerceAtLeast(1)
        val rows = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            rows.add("- ${s.optString("id")} | ${s.optString("title").ifBlank { "(无标题)" }} " +
                "| ${iso(s.optLong("updatedAt"))} | events=${s.optJSONArray("events")?.length() ?: 0}")
            if (rows.size >= limit) break
        }
        return Result(if (rows.isEmpty()) "会话索引为空（请让宿主写入 .dsh-extra/sessions.json）"
            else rows.joinToString("\n", "会话（${rows.size} 条）：\n"))
    }

    private fun sessionSearch(args: JSONObject): Result {
        val q = args.optString("query").trim()
        if (q.isEmpty()) return Result("session_search: 缺少 query", true)
        val limit = args.optInt("limit", 20).coerceAtLeast(1)
        val needle = q.lowercase(Locale.US)
        val rows = mutableListOf<String>()
        val arr = sessions()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            val hay = flatten(s).lowercase(Locale.US)
            if (!hay.contains(needle)) continue
            val pos = hay.indexOf(needle)
            val snippet = hay.substring((pos - 40).coerceAtLeast(0), (pos + needle.length + 80).coerceAtMost(hay.length))
            rows.add("- ${s.optString("id")} | ${s.optString("title").ifBlank { "(无标题)" }} | …$snippet…")
            if (rows.size >= limit) break
        }
        return Result(if (rows.isEmpty()) "未找到匹配的会话" else rows.joinToString("\n", "匹配会话（${rows.size} 条）：\n"))
    }

    private fun sessionStats(): Result {
        val arr = sessions()
        var events = 0
        var newest = 0L
        var oldest = Long.MAX_VALUE
        val statuses = mutableMapOf<String, Int>()
        for (i in 0 until arr.length()) {
            val s = arr.optJSONObject(i) ?: continue
            events += s.optJSONArray("events")?.length() ?: 0
            val t = s.optLong("updatedAt")
            if (t > newest) newest = t
            if (t in 1..oldest) oldest = t
            val st = s.optString("status").ifBlank { "unknown" }
            statuses[st] = (statuses[st] ?: 0) + 1
        }
        val byStatus = statuses.entries.sortedBy { it.key }.joinToString(", ") { "${it.key}=${it.value}" }
        return Result("会话数=${arr.length()}\n事件数=$events\n状态=$byStatus\n" +
            "最早更新=${if (oldest == Long.MAX_VALUE) "-" else iso(oldest)}\n最新更新=${if (newest == 0L) "-" else iso(newest)}")
    }

    private fun sessionExportList(): Result {
        val out = mutableListOf<String>()
        for (dirName in listOf(".dsh-extra/exports", "exports")) {
            val dir = File(File(workspacePath()).canonicalFile, dirName)
            if (!insideWorkspace(dir) || !dir.isDirectory) continue
            dir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.forEach { f ->
                out.add("- ${f.name} | ${f.length()} bytes | ${f.canonicalPath}")
            }
        }
        return Result(if (out.isEmpty()) "工作区内没有会话导出文件"
            else out.joinToString("\n", "会话导出（${out.size} 个）：\n"))
    }

    private fun flatten(v: Any?): String = when (v) {
        is JSONObject -> v.keys().asSequence()
            .filter { it != "type" && it != "role" }
            .map { flatten(v.opt(it)) }.joinToString(" ")
        is JSONArray -> (0 until v.length()).joinToString(" ") { flatten(v.opt(it)) }
        is String -> v
        else -> ""
    }

    // ---- 工作区与待办 ----

    private fun listWorkspace(args: JSONObject): Result {
        val root = File(workspacePath()).canonicalFile
        val sub = args.optString("path")
        val dir = if (sub.isBlank()) root else File(root, sub).canonicalFile
        if (!insideWorkspace(dir)) return Result("路径超出工作区：$sub", true)
        if (!dir.isDirectory) return Result("目录不存在：$dir", true)
        val entries = dir.listFiles()?.sortedBy { it.name } ?: emptyList()
        val rows = entries.take(300).map { f ->
            "- ${f.name} | ${if (f.isDirectory) "dir" else "file"} | ${if (f.isFile) f.length() else 0}"
        }
        return Result("工作区=$root\n当前目录=${dir.canonicalPath}\n条目（${entries.size}）：\n" +
            rows.joinToString("\n").ifBlank { "(空目录)" })
    }

    private fun todoRead(args: JSONObject): Result {
        val sid = args.optString("sessionId")
        val name = if (sid.isBlank()) "todos.json" else "todos-${safeName(sid)}.json"
        val arr = readArr(name)
        if (arr.length() == 0) return Result("待办清单为空（请让宿主在 $name 中写入 [{content,status}]）")
        val rows = mutableListOf<String>()
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val mark = if (t.optString("status").equals("completed", true)) "x" else " "
            rows.add("- [$mark] ${t.optString("content")} (${t.optString("status", "pending")})")
        }
        return rows.joinToString("\n", "待办清单：\n").let { Result(it) }
    }

    // ---- 配置类工具 ----

    /** 在配置文件的 webSearchEndpoint/webSearchKey 存在时发起一次 POST；否则给出设置指引。 */
    private fun webSearchDeepSeek(args: JSONObject): Result {
        val cfg = readObj("config.json")
        val endpoint = cfg.optString("webSearchEndpoint").trim()
        val key = cfg.optString("webSearchKey").trim()
        if (endpoint.isEmpty() || key.isEmpty()) {
            return Result("web_search_deepseek 未配置：请在 ${storeFile("config.json").canonicalPath} 中写入 " +
                "webSearchEndpoint 与 webSearchKey。未配置时请使用已有的 web_search（DuckDuckGo）工具代替。")
        }
        val queries = args.optJSONArray("queries")
        val list = mutableListOf<String>()
        if (queries != null) for (i in 0 until queries.length()) {
            queries.optString(i).takeIf { it.isNotBlank() }?.let { list.add(it) }
        }
        args.optString("query").takeIf { it.isNotBlank() }?.let { list.add(it) }
        if (list.isEmpty()) return Result("web_search_deepseek: 缺少 queries/query", true)

        val payload = JSONObject().put("queries", JSONArray().apply { list.forEach { put(it) } })
            .put("query", list.first())
            .put("model", cfg.optString("webSearchModel", "deepseek-chat")).toString()
        return try {
            val conn = URL(endpoint).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Authorization", "Bearer $key")
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
            conn.disconnect()
            Result("web_search_deepseek HTTP $code\n${body.take(30_000)}", code !in 200..299)
        } catch (e: Exception) {
            Result("web_search_deepseek 请求失败：${e.message}", true)
        }
    }

    private fun permissionPreset(args: JSONObject): Result {
        val action = args.optString("action").trim().lowercase(Locale.US)
        val presets = mapOf(
            "strict" to "仅读工具自动放行；写/执行/联网需逐次审批",
            "standard" to "工作区内读写自动放行；执行与联网需审批",
            "permissive" to "工作区内读写与执行自动放行；联网仍需审批",
        )
        // config.json 只用于只读展示（历史/手工编辑值），绝不再作为权威或写入目标。
        val displayOnly = readObj("config.json").optString("permissionPreset", "").takeIf { it.isNotBlank() }
        return when (action) {
            "get" -> {
                val authoritative = presetGet?.invoke()
                val dshPolicy = when (authoritative) {
                    "permissive" -> "never"
                    "strict", "standard" -> "ask"
                    else -> "unknown"
                }
                val body = if (authoritative != null) {
                    "当前权限预设（权威 · 经典宿主 ApprovalPolicy/SharedPreferences）：$authoritative" +
                        "（${presets[authoritative].orEmpty()}）\nDSH 口径审批策略：$dshPolicy"
                } else {
                    "当前权限预设：宿主未接入 ApprovalPolicy，无法读出权威值（不会把 config.json 当作权威）。"
                }
                val scopeNote = "\n范围：仅经典宿主。preview Worker 的会话策略独立，" +
                    "子代理被钉为 never、danger-full-access 也是 never；" +
                    "\"Approval prompts are disabled\" 只描述那条 Worker 会话。"
                Result(body + scopeNote + (displayOnly?.let { "\nconfig.json 展示值（非权威、只读）：$it" } ?: ""))
            }
            "list" -> Result(presets.entries.joinToString("\n", "可用权限预设：\n") { "- ${it.key}: ${it.value}" })
            "set" -> {
                val setter = presetSet ?: return Result(
                    "权限预设无法切换：宿主未注入 ApprovalPolicy 写入口；.dsh-extra/config.json 仅作只读展示，不会被写入。", true)
                val preset = args.optString("preset").trim().lowercase(Locale.US)
                if (preset !in presets) return Result("无效预设：$preset（可用 strict|standard|permissive）", true)
                if (!setter(preset)) return Result("权限预设切换失败：$preset", true)
                val applied = presetGet?.invoke() ?: preset
                Result("权限预设已切换为 $applied（${presets[applied].orEmpty()}），对所有会话生效。" +
                    "\n权威存储为 ApprovalPolicy 的 SharedPreferences 键；config.json 仅作只读展示。")
            }
            else -> Result("permission_preset: action 必须是 get|set|list", true)
        }
    }

    // ---- 工作区内的存储与工具函数 ----

    private fun storeRoot(): File {
        val root = File(workspacePath()).canonicalFile
        val dir = File(root, ".dsh-extra").canonicalFile
        if (!insideWorkspace(dir)) error("存储目录超出工作区")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun storeFile(name: String): File {
        val root = storeRoot()
        val f = File(root, name).canonicalFile
        if (f.parentFile?.canonicalPath != root.canonicalPath) error("存储文件超出工作区")
        return f
    }

    private fun insideWorkspace(f: File): Boolean = insideWorkspace(f.path, workspacePath())

    private fun readObj(name: String): JSONObject {
        val f = storeFile(name)
        return try { if (f.isFile) JSONObject(f.readText(Charsets.UTF_8)) else JSONObject() }
        catch (_: Exception) { JSONObject() }
    }

    private fun writeObj(name: String, o: JSONObject) = writeTextAtomic(storeFile(name), o.toString())

    private fun readArr(name: String): JSONArray {
        val f = storeFile(name)
        return try { if (f.isFile) JSONArray(f.readText(Charsets.UTF_8)) else JSONArray() }
        catch (_: Exception) { JSONArray() }
    }

    private fun writeTextAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) { target.writeText(text, Charsets.UTF_8); tmp.delete() }
        } catch (_: Exception) {
            try { target.writeText(text, Charsets.UTF_8) } catch (_: Exception) {}
            try { tmp.delete() } catch (_: Exception) {}
        }
    }

    private fun safeName(raw: String): String {
        val s = StringBuilder()
        for (c in raw.trim()) s.append(if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-') c else '_')
        return s.toString().take(80).ifBlank { "session" }
    }

    private fun iso(ms: Long): String = if (ms <= 0) "-"
    else SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(ms))
}
