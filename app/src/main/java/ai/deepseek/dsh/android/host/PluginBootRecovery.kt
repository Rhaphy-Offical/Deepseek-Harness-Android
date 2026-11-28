package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * Worker 启动失败时的插件定位与恢复中心。
 *
 * 背景：`connectWorkerHost` 在装载 overlay / 执行 index injection 失败时会 reject
 * `window.__DSH_BOOT_READY__`，页面停在 "Failed to load plugins"，Worker 与页面 UI
 * 都不可用。此类故障必须能从**宿主进程**（不依赖 Worker / 客户端 bundle）恢复：
 * 这里只使用 [PluginOverlayStore] 的本地注册表，不读取任何远程资源。
 *
 * - [reportFailure] 从错误信息里的 `name=` / `id=` / `plugins/??<pkg>` 推断可疑 overlay；
 *   **推断失败时明确标注 confidence=none/inferred**，绝不把猜测冒充定位结果。
 * - [disable] / [recover] 真正移除 overlay，并把每一次停用写入本地恢复日志，
 *   下次启动成功时由 `boot.ok` 回传给页面展示；插件不会被静默丢弃。
 */
class PluginBootRecovery(
    private val context: Context,
    private val overlays: PluginOverlayStore,
) {
    /** 由 DesktopBridge 注入，把停用事件投递到页面（页面重载期间由桥自行排队）。 */
    @Volatile
    var onRecoveryEvent: ((JSONObject) -> Unit)? = null

    private val lock = Any()

    fun reportFailure(message: String): JSONObject = synchronized(lock) {
        val items = overlays.list()
        val found = identify(message, items)
        val prefs = prefs()
        val count = prefs.getInt(KEY_FAILURES, 0) + 1
        prefs.edit()
            .putInt(KEY_FAILURES, count)
            .putString(KEY_LAST_FAILURE, message.take(MAX_MESSAGE_CHARS))
            .apply()

        JSONObject()
            .put("ok", true)
            .put("message", message.take(MAX_MESSAGE_CHARS))
            .put("items", items)
            .put("suspects", found.ids)
            .put("suspectIds", found.ids)
            .put("confidence", found.confidence)
            .put("hint", found.hint)
            .put("failureCount", count)
            .put("disabled", disabledLog())
    }

    /** 启动成功后调用：清连续失败计数，并回传最近一次恢复动作停用的插件清单。 */
    fun reportSuccess(): JSONObject = synchronized(lock) {
        val prefs = prefs()
        val count = prefs.getInt(KEY_FAILURES, 0)
        if (count != 0) prefs.edit().putInt(KEY_FAILURES, 0).apply()
        // 只提示「当下确实还处于停用状态」的插件：已经被用户重新安装的 id 不能再
        // 说成已停用；同一 id 多次恢复只保留最近一条，避免重复噪音。
        val installed = HashSet<String>()
        for (item in objects(overlays.list())) installed.add(item.optString("id"))
        val latestBy = LinkedHashMap<String, JSONObject>()
        val now = System.currentTimeMillis()
        for (entry in objects(disabledLog())) {
            val id = entry.optString("id")
            if (id.isBlank() || installed.contains(id)) continue
            if (now - entry.optLong("at") > NOTICE_WINDOW_MS) continue
            val previous = latestBy[id]
            if (previous == null || entry.optLong("at") > previous.optLong("at")) latestBy[id] = entry
        }
        val recent = JSONArray()
        for (entry in latestBy.values) recent.put(entry)
        JSONObject()
            .put("ok", true)
            .put("previousFailures", count)
            .put("disabled", recent)
    }

    /** 停用单个 overlay，并如实记录 reason/source；返回 `{ok,id,name,disabled}`。 */
    fun disable(id: String, reason: String = DEFAULT_REASON, source: String = "rpc"): JSONObject =
        synchronized(lock) { disableLocked(id, reason, source) }

    /** 按顺序停用多个 overlay；跳过不存在的 id，结果逐项列明。 */
    fun disableMany(ids: Collection<String>, reason: String = DEFAULT_REASON, source: String = "rpc"): JSONObject =
        synchronized(lock) {
            val out = JSONArray()
            for (id in ids) out.put(disableLocked(id, reason, source))
            JSONObject().put("ok", true).put("results", out).put("disabled", disabledLog())
        }

    /**
     * 统一的恢复 RPC。不传 ids 时按「上次失败推断的可疑插件 → 最近安装」排序，
     * 最多处理 [maxAttempts] 个；每次只真删 overlay，是否需要重载由调用方触发。
     */
    fun recover(args: JSONObject): JSONObject = synchronized(lock) {
        val items = overlays.list()
        val byId = HashMap<String, JSONObject>()
        for (item in objects(items)) byId[item.optString("id")] = item
        val ids = LinkedHashSet<String>()

        val explicit = args.optJSONArray("ids") ?: args.optJSONArray("idList")
        if (explicit != null) {
            for (i in 0 until explicit.length()) {
                val value = explicit.optString(i)
                if (value.isNotBlank() && byId.containsKey(value)) ids.add(value)
            }
        }
        if (args.optBoolean("all", false)) {
            ids.clear()
            ids.addAll(byId.keys)
        }
        if (ids.isEmpty()) {
            val last = lastFailureMessage()
            val suspects = if (last.isNullOrBlank()) emptyList<String>() else strings(identify(last, items).ids)
            val byTime = objects(items)
                .sortedByDescending { it.optLong("installedAt") }
                .map { it.optString("id") }
            ids.addAll(suspects)
            ids.addAll(byTime)
        }

        val maxAttempts = args.optInt("maxAttempts", DEFAULT_MAX_ATTEMPTS).coerceIn(1, MAX_ATTEMPTS)
        val reason = args.optString("reason").ifBlank { DEFAULT_REASON }
        val source = args.optString("source").ifBlank { "rpc" }
        val results = JSONArray()
        for (id in ids.take(maxAttempts)) results.put(disableLocked(id, reason, source))

        JSONObject()
            .put("ok", true)
            .put("attempts", results.length())
            .put("results", results)
            .put("disabled", disabledLog())
            .put("remaining", overlays.list())
            .put(
                "message",
                if (results.length() == 0) "没有可停用的插件"
                else "已停用 ${results.length()} 个插件，正在恢复",
            )
    }

    fun status(): JSONObject = synchronized(lock) {
        val message = lastFailureMessage()
        val items = overlays.list()
        val identified = if (message.isNullOrBlank()) null else identify(message, items)
        JSONObject()
            .put("ok", true)
            .put("lastFailure", message ?: JSONObject.NULL)
            .put("failureCount", prefs().getInt(KEY_FAILURES, 0))
            .put("items", items)
            .put("suspects", identified?.ids ?: JSONArray())
            .put("confidence", identified?.confidence ?: "none")
            .put("disabled", disabledLog())
    }

    private fun disableLocked(id: String, reason: String, source: String): JSONObject {
        var before: JSONObject? = null
        for (item in objects(overlays.list())) {
            if (item.optString("id") == id) {
                before = item
                break
            }
        }
        val removed = overlays.remove(id)
        if (!removed) {
            return JSONObject().put("ok", false).put("id", id)
                .put("message", "没有可停用的插件：$id")
        }
        val record = JSONObject()
            .put("id", id)
            .put("name", before?.optString("name") ?: id)
            .put("at", System.currentTimeMillis())
            .put("reason", reason.take(MAX_REASON_CHARS))
            .put("source", source)
        val log = disabledLog()
        log.put(record)
        // 只保留最近 50 条，避免日志无限增长；删除的是日志，不是插件文件。
        while (log.length() > MAX_LOG_RECORDS) log.remove(0)
        prefs().edit().putString(KEY_DISABLED_LOG, log.toString()).apply()

        val event = JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("name", record.optString("name"))
            .put("reason", record.optString("reason"))
            .put("source", source)
        runCatching { onRecoveryEvent?.invoke(event) }

        return JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("name", record.optString("name"))
            .put("message", "已停用：${record.optString("name")}")
    }

    // ---------------------------------------------------------------- 定位

    private data class Identification(val ids: JSONArray, val confidence: String, val hint: String)

    private fun identify(message: String, items: JSONArray): Identification {
        if (items.length() == 0 || message.isBlank()) {
            return Identification(JSONArray(), "none", "没有可停用的插件。")
        }
        val haystack = message.lowercase()
        val tokens = LinkedHashSet<String>()
        for (match in TOKEN_REGEX.findAll(message)) {
            val raw = listOf(match.groupValues[1], match.groupValues[2]).firstOrNull { it.isNotBlank() }
                ?: continue
            val decoded = runCatching { URLDecoder.decode(raw, "UTF-8") }.getOrDefault(raw)
            tokens.add(decoded)
            tokens.add(decoded.lowercase())
        }
        val itemObjects = objects(items)
        for (item in itemObjects) {
            val id = item.optString("id")
            val name = item.optString("name")
            if (id.isNotBlank() && haystack.contains(id.lowercase())) tokens.add(id.lowercase())
            if (name.isNotBlank() && haystack.contains(name.lowercase())) tokens.add(name.lowercase())
        }

        val suspectSet = LinkedHashSet<String>()
        var explicit = false
        for (item in itemObjects) {
            val id = item.optString("id")
            val name = item.optString("name")
            val candidates = listOf(id, name).filter { it.isNotBlank() }
            var exact = false
            var partial = false
            for (candidate in candidates) {
                val lower = candidate.lowercase()
                for (token in tokens) {
                    if (token == lower) exact = true
                    if (candidate.length >= 4 && token.length >= 4 &&
                        (token.contains(lower) || lower.contains(token))
                    ) partial = true
                }
            }
            if (exact) {
                suspectSet.add(id)
                explicit = true
            } else if (partial) suspectSet.add(id)
        }

        if (suspectSet.isNotEmpty()) {
            val confidence = if (explicit) "explicit" else "likely"
            val hint = if (explicit) "优先停用该插件。" else "建议先停用该插件。"
            return Identification(arrayOfStrings(suspectSet.toList()), confidence, hint)
        }

        // 无法从错误文本定位时：按安装时间给出「最近的那个」作为尝试顺序，
        // 但明确标注为推断，绝不声称它一定是坏插件。
        val latest = itemObjects.sortedByDescending { it.optLong("installedAt") }
            .first().optString("id")
        return Identification(
            arrayOfStrings(listOf(latest)),
            "inferred",
            "未能精确定位，建议逐个停用。",
        )
    }

    // ---------------------------------------------------------------- 持久化 / JSON 工具

    private fun prefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun lastFailureMessage(): String? =
        prefs().getString(KEY_LAST_FAILURE, null)?.takeIf { it.isNotBlank() }

    private fun disabledLog(): JSONArray {
        val raw = prefs().getString(KEY_DISABLED_LOG, null) ?: return JSONArray()
        return runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
    }

    private fun objects(array: JSONArray): List<JSONObject> {
        val out = ArrayList<JSONObject>(array.length())
        for (i in 0 until array.length()) {
            val value = array.opt(i)
            if (value is JSONObject) out.add(value)
        }
        return out
    }

    private fun strings(array: JSONArray): List<String> {
        val out = ArrayList<String>(array.length())
        for (i in 0 until array.length()) out.add(array.optString(i))
        return out
    }

    private fun arrayOfStrings(values: Collection<String>): JSONArray {
        val out = JSONArray()
        for (value in values) out.put(value)
        return out
    }

    private companion object {
        const val PREFS = "dsh_plugin_recovery"
        const val KEY_FAILURES = "boot.failures"
        const val KEY_LAST_FAILURE = "boot.lastFailure"
        const val KEY_DISABLED_LOG = "disabled.log"
        const val DEFAULT_REASON = "插件加载失败恢复"
        const val DEFAULT_MAX_ATTEMPTS = 3
        const val MAX_ATTEMPTS = 10
        const val MAX_MESSAGE_CHARS = 2000
        const val MAX_REASON_CHARS = 200
        const val MAX_LOG_RECORDS = 50
        const val NOTICE_WINDOW_MS = 10 * 60 * 1000L
        // 覆盖 /api/plugin-overlay?name=<id>、id=<id> 与 `plugins/??<pkg>/client.js`。
        val TOKEN_REGEX = Regex("""(?:name|id)=([^&\s"'<>)]+)|plugins/\?\?([^&\s"'<>)]+)""")
    }
}
