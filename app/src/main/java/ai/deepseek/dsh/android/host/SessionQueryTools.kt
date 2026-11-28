package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 六个只读的 session-query 工具，补齐 DSH `docs/tool-catalog.md` 中
 * `@deepseek-ai/dsh-tool-session-query` / `dsh-tool-session-list` 在设备宿主上的缺口。
 *
 * 数据来自构造参数指定的状态文件（`context.filesDir/dsh-host-state.json`），
 * 结构为 `{sessions:[{id,title,updatedAt,seq,parentId,events:[{type,seq,time,data,...}]}]}`。
 * 不写文件、不添加依赖；文件缺失或解析失败时返回带 `错误：` 前缀的结构化失败文本而不抛异常。
 *
 * 会话授权：[currentSessionId] 注入当前调用会话。缺省 sessionId 时只查询当前会话，
 * 不再取 updatedAt 最大的会话；显式 sessionId 只允许当前会话及其后代（当前会话子树），
 * 兄弟/父/无关会话一律拒绝。宿主未注入 currentSessionId 时 fail-closed。
 *
 * [schemas] 返回 OpenAI function-calling 定义数组，可直接并入宿主的工具列表；
 * [handle] 执行单个工具并返回可读文本（markdown + JSON 美化），输出上限 5 万字符。
 */
class SessionQueryTools(
    private val stateFile: java.io.File,
    /** 当前调用会话 id。宿主必须注入；返回 null 时拒绝一切会话查询。 */
    private val currentSessionId: () -> String? = { null },
) {
    companion object {
        private const val MAX_OUTPUT_CHARS = 50_000
        private const val MAX_PRETTY_CHARS = 8_000
        private const val MAX_ITEMS = 100
        private const val SEARCH_LIMIT = 20
        private const val EVENT_LIMIT = 50
        private const val LIST_LIMIT = 50
    }

    // ---- OpenAI function-calling 定义 ----

    /** 六个工具的完整 schema；与 ExtraTools.schemas() 的元素形状一致。 */
    fun schemas(): JSONArray = JSONArray()
        .put(fn("session_search", "Search prior sessions from the on-device session state and return the strongest matching event from each session. Read-only.", props(
            "query" to str("Literal case-insensitive full-text query (required)"),
            "sessionId" to str("Restrict the search to one visible session id (current session or its descendants)"),
            "beforeSeq" to intProp("Only consider events with seq lower than this value"),
            "atSeq" to intProp("Only consider events with seq up to and including this value"),
            "limit" to intProp("Maximum sessions returned (default 20, max 100)")),
            req("query")))
        .put(fn("session_event_search", "Search events inside one session. Omit sessionId to search the current session (never the most recently updated one). Read-only.", props(
            "query" to str("Literal case-insensitive full-text query (required)"),
            "sessionId" to str("Target session id; omit for the current session; only the current session tree is visible"),
            "beforeSeq" to intProp("Only consider events with seq lower than this value"),
            "atSeq" to intProp("Only consider events with seq up to and including this value"),
            "type" to str("Only include events of this type, e.g. user/message"),
            "limit" to intProp("Maximum events returned (default 50, max 100)")),
            req("query")))
        .put(fn("session_event_read", "Read one full event by sequence number with optional neighbouring event summaries. Read-only.", props(
            "sessionId" to str("Target session id; omit for the current session; only the current session tree is visible"),
            "atSeq" to intProp("Target event sequence number (required; seq is accepted as an alias)"),
            "before" to intProp("Number of preceding events to summarize (0-20)"),
            "after" to intProp("Number of following events to summarize (0-20)")),
            req("atSeq")))
        .put(fn("session_event_trace", "Trace one event's lineage: source events it replaced and later events that reference it. Read-only.", props(
            "sessionId" to str("Target session id; omit for the current session; only the current session tree is visible"),
            "atSeq" to intProp("Target event sequence number (required; seq is accepted as an alias)")),
            req("atSeq")))
        .put(fn("session_trace", "Read session lineage within the current session tree: descendants by parentId with titles and event counts. Read-only.", props(
            "sessionId" to str("Target session id; omit for the current session; only the current session tree is visible")),
            req()))
        .put(fn("list_session", "List visible sessions (current session tree only) with id, title, update time, seq and event count. Read-only.", props(
            "limit" to intProp("Maximum sessions returned (default 50, max 100)")),
            req()))

    private fun fn(name: String, desc: String, properties: JSONObject, required: JSONArray): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", properties).put("required", required)))

    private fun props(vararg pairs: Pair<String, JSONObject>): JSONObject = JSONObject().apply {
        pairs.forEach { (k, v) -> put(k, v) }
    }

    private fun req(vararg names: String): JSONArray = JSONArray().apply { names.forEach { put(it) } }

    private fun str(desc: String): JSONObject = JSONObject().put("type", "string").put("description", desc)

    private fun intProp(desc: String): JSONObject = JSONObject().put("type", "integer").put("description", desc)

    // ---- 执行入口 ----

    /** 执行工具；任何失败都转为中文文本，绝不向调用方抛异常。 */
    fun handle(name: String, args: JSONObject): String = try {
        val text = when (name) {
            "session_search" -> sessionSearch(args)
            "session_event_search" -> eventSearch(args)
            "session_event_read" -> eventRead(args)
            "session_event_trace" -> eventTrace(args)
            "session_trace" -> traceSession(args)
            "list_session" -> listSession(args)
            else -> "错误：未知的会话查询工具：$name（可用：session_search、session_event_search、session_event_read、session_event_trace、session_trace、list_session）"
        }
        cap(text)
    } catch (e: Exception) {
        "错误：工具 $name 执行失败：${e.message ?: e.javaClass.simpleName}"
    }

    // ---- 状态读取 ----

    private sealed class LoadResult {
        data class Ok(val sessions: JSONArray) : LoadResult()
        data class Fail(val message: String) : LoadResult()
    }

    private fun load(): LoadResult {
        if (!stateFile.isFile) {
            return LoadResult.Fail("错误：会话状态文件不存在：${stateFile.absolutePath}。请先启动宿主并产生会话数据。")
        }
        val text = try {
            stateFile.readText(Charsets.UTF_8)
        } catch (e: Exception) {
            return LoadResult.Fail("错误：会话状态文件读取失败：${stateFile.absolutePath}（${e.message ?: e.javaClass.simpleName}）")
        }
        val root = try {
            JSONObject(text)
        } catch (e: Exception) {
            return LoadResult.Fail("错误：会话状态文件不是合法的 JSON：${stateFile.absolutePath}（${e.message ?: e.javaClass.simpleName}）")
        }
        val arr = root.optJSONArray("sessions")
            ?: return LoadResult.Fail("错误：会话状态文件缺少 sessions 数组：${stateFile.absolutePath}")
        return LoadResult.Ok(arr)
    }

    /** 当前会话及其后代的 id 集合；父/兄弟/无关会话均不可见。 */
    private data class Scope(val current: String, val allowed: Set<String>)

    /** 计算可见会话集合。失败时抛异常，由 [handle] 统一转成带 `错误：` 前缀的失败文本。 */
    private fun scope(sessions: JSONArray): Scope {
        val sid = currentSessionId()?.trim()?.ifBlank { null }
            ?: throw IllegalStateException("无法确定当前会话，拒绝查询其它会话；请由宿主注入 currentSessionId")
        val byParent = HashMap<String, MutableList<String>>()
        var found = false
        for (i in 0 until sessions.length()) {
            val s = sessions.optJSONObject(i) ?: continue
            val id = s.optString("id")
            if (id.isBlank()) continue
            if (id == sid) found = true
            val parent = s.optString("parentId").ifBlank { null } ?: continue
            byParent.getOrPut(parent) { mutableListOf() }.add(id)
        }
        if (!found) throw IllegalStateException("当前会话 $sid 不在会话状态文件中")
        val allowed = HashSet<String>().apply { add(sid) }
        val queue = ArrayDeque<String>().apply { add(sid) }
        while (queue.isNotEmpty()) {
            val parent = queue.removeFirst()
            for (child in byParent[parent].orEmpty()) {
                if (allowed.add(child)) queue.add(child) // 同时防环
            }
        }
        return Scope(sid, allowed)
    }

    /** 按 sessionId 精确选择；缺省时取当前会话。显式 id 必须先通过可见性校验。返回 (会话, 错误文本)。 */
    private fun selectSession(sessions: JSONArray, args: JSONObject, scope: Scope): Pair<JSONObject?, String?> {
        val id = optText(args, "sessionId", "session_id")
        if (id != null) {
            if (id !in scope.allowed) {
                return null to "错误：会话 $id 不在当前会话（${scope.current}）的可见范围内（仅允许当前会话及其后代）。"
            }
            for (i in 0 until sessions.length()) {
                val s = sessions.optJSONObject(i) ?: continue
                if (id == s.optString("id")) return s to null
            }
            return null to "错误：未找到会话：$id"
        }
        for (i in 0 until sessions.length()) {
            val s = sessions.optJSONObject(i) ?: continue
            if (s.optString("id") == scope.current) return s to null
        }
        return null to "错误：当前会话 ${scope.current} 不在会话状态文件中"
    }

    // ---- 工具实现 ----

    private fun listSession(args: JSONObject): String {
        val sessions = when (val r = load()) {
            is LoadResult.Ok -> r.sessions
            is LoadResult.Fail -> return r.message
        }
        val limit = limitArg(args, LIST_LIMIT)
        val scope = try { scope(sessions) } catch (e: Exception) { return "错误：${e.message}" }
        val sb = StringBuilder("# 会话列表（仅当前会话子树）\n\n")
        var count = 0
        for (i in 0 until sessions.length()) {
            val s = sessions.optJSONObject(i) ?: continue
            if (s.optString("id") !in scope.allowed) continue
            val events = s.optJSONArray("events")?.length() ?: 0
            sb.append("- `${s.optString("id")}` | ${s.optString("title").ifBlank { "(无标题)" }}")
                .append(" | 更新 ${iso(s.optLong("updatedAt"))} | seq=${s.optInt("seq", 0)} | 事件 $events\n")
            count++
            if (count >= limit) {
                sb.append("\n_仅显示前 $count 条（limit=$limit）。_\n")
                break
            }
        }
        if (count == 0) sb.append("_会话列表为空。_\n")
        else if (count < limit) sb.append("\n共 $count 个会话。\n")
        return sb.toString()
    }

    /** 每个会话返回最强命中的一条事件，与 DSH session_search 的输出思路一致。 */
    private fun sessionSearch(args: JSONObject): String {
        val query = queryArg(args) ?: return "错误：session_search: 缺少 query"
        val sessions = when (val r = load()) {
            is LoadResult.Ok -> r.sessions
            is LoadResult.Fail -> return r.message
        }
        val scope = try { scope(sessions) } catch (e: Exception) { return "错误：${e.message}" }
        val limit = limitArg(args, SEARCH_LIMIT)
        val beforeSeq = intArg(args, "beforeSeq")
        val atSeq = intArg(args, "atSeq")
        val onlyId = optText(args, "sessionId", "session_id")
        if (onlyId != null && onlyId !in scope.allowed) {
            return "错误：会话 $onlyId 不在当前会话（${scope.current}）的可见范围内（仅允许当前会话及其后代）。"
        }
        val needle = query.lowercase(Locale.US)
        val sb = StringBuilder("# 会话搜索：$query（仅当前会话子树）\n\n")
        var hits = 0
        for (i in 0 until sessions.length()) {
            val s = sessions.optJSONObject(i) ?: continue
            val sid = s.optString("id")
            if (sid !in scope.allowed) continue
            if (onlyId != null && sid != onlyId) continue
            val events = s.optJSONArray("events") ?: JSONArray()
            var hitIndex = -1
            var hitText = ""
            for (j in 0 until events.length()) {
                val e = events.optJSONObject(j) ?: continue
                val seq = seqOf(e, j)
                if (beforeSeq != null && seq >= beforeSeq) continue
                if (atSeq != null && seq > atSeq) continue
                val text = textOf(e)
                if (text.lowercase(Locale.US).contains(needle)) {
                    hitIndex = j
                    hitText = text
                    break
                }
            }
            if (hitIndex < 0) continue
            val e = events.getJSONObject(hitIndex)
            sb.append("## ${s.optString("title").ifBlank { "(无标题)" }} · `$sid`\n")
                .append("- seq=${seqOf(e, hitIndex)} | type=${e.optString("type")} | time=${iso(e.optLong("time"))}\n")
                .append("- 命中：${snippet(hitText, query)}\n\n")
            hits++
            if (hits >= limit) break
        }
        if (hits == 0) sb.append("_未找到匹配的会话事件。_\n")
        else sb.append("_共 $hits 个会话命中（limit=$limit）。_\n")
        return sb.toString()
    }

    private fun eventSearch(args: JSONObject): String {
        val query = queryArg(args) ?: return "错误：session_event_search: 缺少 query"
        val sessions = when (val r = load()) {
            is LoadResult.Ok -> r.sessions
            is LoadResult.Fail -> return r.message
        }
        val scope = try { scope(sessions) } catch (e: Exception) { return "错误：${e.message}" }
        val (session, error) = selectSession(sessions, args, scope)
        if (error != null) return error
        val s = session ?: return "错误：当前会话子树内没有可搜索的会话"
        val sid = s.optString("id")
        val limit = limitArg(args, EVENT_LIMIT)
        val beforeSeq = intArg(args, "beforeSeq")
        val atSeq = intArg(args, "atSeq")
        val type = optText(args, "type", "eventType")
        val needle = query.lowercase(Locale.US)
        val events = s.optJSONArray("events") ?: JSONArray()
        val sb = StringBuilder("# 事件搜索：$query\n\n")
            .append("sessionId=`$sid` | 标题=${s.optString("title").ifBlank { "(无标题)" }} | 事件 ${events.length()} 条\n\n")
        var n = 0
        var capped = false
        for (j in 0 until events.length()) {
            val e = events.optJSONObject(j) ?: continue
            val seq = seqOf(e, j)
            if (beforeSeq != null && seq >= beforeSeq) continue
            if (atSeq != null && seq > atSeq) continue
            if (type != null && e.optString("type") != type) continue
            val text = textOf(e)
            if (!text.lowercase(Locale.US).contains(needle)) continue
            sb.append("- seq=$seq | type=${e.optString("type")} | time=${iso(e.optLong("time"))} | ${snippet(text, query)}\n")
            n++
            if (n >= limit) {
                capped = true
                break
            }
        }
        if (n == 0) sb.append("_该会话中没有匹配的事件。_\n")
        else sb.append("\n_共显示 $n 条${if (capped) "（已达 limit=$limit，结果被截断）" else ""}。_\n")
        return sb.toString()
    }

    private fun eventRead(args: JSONObject): String {
        val target = intArg(args, "atSeq") ?: intArg(args, "seq")
            ?: return "错误：session_event_read: 缺少 atSeq"
        val sessions = when (val r = load()) {
            is LoadResult.Ok -> r.sessions
            is LoadResult.Fail -> return r.message
        }
        val scope = try { scope(sessions) } catch (e: Exception) { return "错误：${e.message}" }
        val (session, error) = selectSession(sessions, args, scope)
        if (error != null) return error
        val s = session ?: return "错误：当前会话子树内没有可读取的会话"
        val sid = s.optString("id")
        val events = s.optJSONArray("events") ?: JSONArray()
        val idx = indexOfSeq(events, target)
        if (idx < 0) return "错误：会话 `$sid` 中没有 seq=$target 的事件（共 ${events.length()} 条）"
        val before = (intArg(args, "before") ?: 0).coerceIn(0, 20)
        val after = (intArg(args, "after") ?: 0).coerceIn(0, 20)
        val sb = StringBuilder("# 事件详情\n\n")
            .append("sessionId=`$sid` | 标题=${s.optString("title").ifBlank { "(无标题)" }} | atSeq=$target\n\n")
            .append("```json\n").append(pretty(events.getJSONObject(idx))).append("\n```\n")
        appendNeighbours(sb, "前 $before 条", events, (idx - before).coerceAtLeast(0) until idx)
        appendNeighbours(sb, "后 $after 条", events, (idx + 1).coerceAtMost(events.length()) until (idx + after + 1).coerceAtMost(events.length()))
        return sb.toString()
    }

    /** 事件的 sourceEventSeqs 是被替换/引用的来源；反向扫描得到引用它的后续事件。 */
    private fun eventTrace(args: JSONObject): String {
        val target = intArg(args, "atSeq") ?: intArg(args, "seq")
            ?: return "错误：session_event_trace: 缺少 atSeq"
        val sessions = when (val r = load()) {
            is LoadResult.Ok -> r.sessions
            is LoadResult.Fail -> return r.message
        }
        val scope = try { scope(sessions) } catch (e: Exception) { return "错误：${e.message}" }
        val (session, error) = selectSession(sessions, args, scope)
        if (error != null) return error
        val s = session ?: return "错误：当前会话子树内没有可追踪的会话"
        val sid = s.optString("id")
        val events = s.optJSONArray("events") ?: JSONArray()
        val idx = indexOfSeq(events, target)
        if (idx < 0) return "错误：会话 `$sid` 中没有 seq=$target 的事件（共 ${events.length()} 条）"
        val event = events.getJSONObject(idx)
        val sources = seqArray(event.opt("sourceEventSeqs"))
            .ifEmpty { seqArray(event.optJSONObject("data")?.opt("sourceEventSeqs")) }
        val sb = StringBuilder("# 事件溯源\n\n")
            .append("sessionId=`$sid` | atSeq=$target | type=${event.optString("type")}\n\n")
            .append("## 目标事件\n\n```json\n").append(pretty(event)).append("\n```\n\n")
            .append("## 来源事件（sourceEventSeqs）\n\n")
        if (sources.isEmpty()) sb.append("_该事件没有声明来源事件。_\n\n")
        else {
            for (seq in sources) {
                val srcIdx = indexOfSeq(events, seq)
                if (srcIdx < 0) sb.append("- seq=$seq | _不在本会话日志中_\n")
                else {
                    val src = events.getJSONObject(srcIdx)
                    sb.append("- seq=$seq | type=${src.optString("type")} | ${short(textOf(src))}\n")
                }
            }
            sb.append('\n')
        }
        sb.append("## 引用该事件的后续事件\n\n")
        var descendants = 0
        for (j in 0 until events.length()) {
            if (j == idx) continue
            val e = events.optJSONObject(j) ?: continue
            val refs = seqArray(e.opt("sourceEventSeqs"))
                .ifEmpty { seqArray(e.optJSONObject("data")?.opt("sourceEventSeqs")) }
            if (target !in refs) continue
            sb.append("- seq=${seqOf(e, j)} | type=${e.optString("type")} | ${short(textOf(e))}\n")
            descendants++
            if (descendants >= MAX_ITEMS) break
        }
        if (descendants == 0) sb.append("_没有事件引用该事件。_\n")
        return sb.toString()
    }

    /** 按 parentId 还原会话血缘：祖先链 + 直属/后代会话。 */
    private fun traceSession(args: JSONObject): String {
        val sessions = when (val r = load()) {
            is LoadResult.Ok -> r.sessions
            is LoadResult.Fail -> return r.message
        }
        val scope = try { scope(sessions) } catch (e: Exception) { return "错误：${e.message}" }
        val (session, error) = selectSession(sessions, args, scope)
        if (error != null) return error
        val s = session ?: return "错误：当前会话子树内没有可追踪的会话"
        val id = s.optString("id")
        val byId = LinkedHashMap<String, JSONObject>()
        for (i in 0 until sessions.length()) {
            val x = sessions.optJSONObject(i) ?: continue
            if (x.optString("id") in scope.allowed) byId[x.optString("id")] = x
        }
        val sb = StringBuilder("# 会话血缘（仅当前会话子树）\n\n")
            .append("## 目标\n\n").append(sessionLine(s)).append('\n')
        sb.append("\n## 祖先\n\n")
        val seen = HashSet<String>().apply { add(id) }
        var cursor = s.optString("parentId").ifBlank { null }
        var ancestors = 0
        while (cursor != null && ancestors < 20 && seen.add(cursor)) {
            val parent = byId[cursor]
            if (parent == null) {
                sb.append("- `$cursor` | _父会话不在可见范围内或不在状态文件中_\n")
                ancestors++
                break
            }
            sb.append("- ").append(sessionLine(parent)).append('\n')
            ancestors++
            cursor = parent.optString("parentId").ifBlank { null }
        }
        if (ancestors == 0) sb.append("_没有祖先会话。_\n")
        sb.append("\n## 后代\n\n")
        val queue = ArrayDeque<Pair<String, Int>>().apply { add(id to 0) }
        val visited = HashSet<String>().apply { add(id) }
        var descendants = 0
        while (queue.isNotEmpty() && descendants < MAX_ITEMS) {
            val (parentId, depth) = queue.removeFirst()
            for (child in byId.values) {
                if (child.optString("parentId") != parentId) continue
                val childId = child.optString("id")
                if (!visited.add(childId)) continue
                sb.append("- ").append("  ".repeat(depth + 1)).append(sessionLine(child)).append('\n')
                descendants++
                if (descendants >= MAX_ITEMS) break
                queue.add(childId to depth + 1)
            }
        }
        if (descendants == 0) sb.append("_没有后代会话。_\n")
        return sb.toString()
    }

    private fun sessionLine(s: JSONObject): String {
        val events = s.optJSONArray("events")?.length() ?: 0
        return "`${s.optString("id")}` | ${s.optString("title").ifBlank { "(无标题)" }} " +
            "| seq=${s.optInt("seq", 0)} | 事件 $events | 更新 ${iso(s.optLong("updatedAt"))}"
    }

    private fun appendNeighbours(sb: StringBuilder, title: String, events: JSONArray, range: IntRange) {
        if (range.isEmpty()) return
        sb.append("\n## $title\n\n")
        for (j in range) {
            val e = events.optJSONObject(j) ?: continue
            sb.append("- seq=${seqOf(e, j)} | type=${e.optString("type")} | ${short(textOf(e))}\n")
        }
    }

    // ---- 参数 / 事件工具函数 ----

    private fun optText(args: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val v = args.opt(key)
            if (v is String && v.isNotBlank()) return v.trim()
        }
        return null
    }

    private fun intArg(args: JSONObject, key: String): Int? {
        if (!args.has(key)) return null
        return when (val v = args.opt(key)) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull()
            else -> null
        }
    }

    private fun queryArg(args: JSONObject): String? = optText(args, "query", "q")

    private fun limitArg(args: JSONObject, default: Int): Int =
        (intArg(args, "limit") ?: default).coerceIn(1, MAX_ITEMS)

    private fun seqOf(event: JSONObject, index: Int): Int = when (val v = event.opt("seq")) {
        is Number -> v.toInt()
        is String -> v.toIntOrNull() ?: index + 1
        else -> index + 1
    }

    private fun indexOfSeq(events: JSONArray, seq: Int): Int {
        for (j in 0 until events.length()) {
            val e = events.optJSONObject(j) ?: continue
            if (seqOf(e, j) == seq) return j
        }
        return -1
    }

    private fun seqArray(value: Any?): List<Int> {
        val arr = when (value) {
            is JSONArray -> value
            is String -> try { JSONArray(value) } catch (_: Exception) { return emptyList() }
            else -> return emptyList()
        }
        val out = mutableListOf<Int>()
        for (i in 0 until arr.length()) {
            val n = when (val v = arr.opt(i)) {
                is Number -> v.toInt()
                is String -> v.toIntOrNull()
                else -> null
            }
            if (n != null) out.add(n)
        }
        return out
    }

    /** 从 data.message.content / data.summary 中提取可读文本，兼容会话导出器的形状。 */
    private fun textOf(event: JSONObject): String {
        val data = event.optJSONObject("data") ?: event
        val message = data.optJSONObject("message") ?: data
        val direct = when (val content = message.opt("content")) {
            is JSONArray -> blockText(content)
            is String -> content
            else -> ""
        }
        if (direct.isNotBlank()) return direct
        if (data.has("summary")) return blockText(data.optJSONArray("summary"))
        if (data.has("text")) return data.optString("text")
        if (data.has("prompt")) return data.optString("prompt")
        return ""
    }

    private fun blockText(blocks: JSONArray?): String {
        if (blocks == null) return ""
        val sb = StringBuilder()
        for (i in 0 until blocks.length()) {
            when (val block = blocks.opt(i)) {
                is JSONObject -> when (block.optString("type")) {
                    "text", "reasoning", "output_text" ->
                        sb.append(block.optString("text").ifBlank { block.optString("content") })
                    "tool-result" -> sb.append(blockText(block.optJSONArray("content")))
                    "tool-call" -> sb.append(block.optString("name")).append(' ')
                        .append(block.optString("arguments"))
                    else -> if (block.has("text")) sb.append(block.optString("text"))
                }
                is String -> sb.append(block)
            }
        }
        return sb.toString()
    }

    private fun snippet(text: String, query: String): String {
        if (text.isEmpty()) return ""
        if (query.isBlank()) return short(text)
        val pos = text.lowercase(Locale.US).indexOf(query.lowercase(Locale.US))
        if (pos < 0) return short(text)
        val from = (pos - 40).coerceAtLeast(0)
        val to = (pos + query.length + 120).coerceAtMost(text.length)
        val body = text.substring(from, to).replace('\n', ' ')
        return (if (from > 0) "…" else "") + body + (if (to < text.length) "…" else "")
    }

    private fun short(text: String): String {
        val flat = text.trim().replace('\n', ' ')
        return if (flat.length <= 240) flat else flat.take(240) + "…"
    }

    private fun pretty(o: JSONObject): String {
        val s = try { o.toString(2) } catch (_: Exception) { o.toString() }
        return if (s.length <= MAX_PRETTY_CHARS) s else s.take(MAX_PRETTY_CHARS) + "\n…（单条事件已截断）"
    }

    private fun cap(text: String): String =
        if (text.length <= MAX_OUTPUT_CHARS) text
        else text.take(MAX_OUTPUT_CHARS) + "\n\n[输出已截断：超过 $MAX_OUTPUT_CHARS 字符；请减小 limit 或缩小查询范围]"

    private fun iso(ms: Long): String = if (ms <= 0) "-"
    else SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date(ms))
}
