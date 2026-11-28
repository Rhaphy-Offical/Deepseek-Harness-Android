package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 用户反馈后端：所有反馈以 JSON 数组持久化在应用私有目录 [baseDir]/feedback.json。
 *
 * 每条记录形如 {id, sessionId, kind, value, ref, createdAt}，其中 ref 可为 null（写为 JSON null）。
 * 读写全部在同一把锁内完成，并发 add/remove/list 不会破坏落盘文件。
 */
class FeedbackStore(private val baseDir: File) {

    private val lock = Any()
    private val items = mutableListOf<JSONObject>()

    init {
        loadLocked()
    }

    /** 追加一条反馈并返回其 id。 */
    fun add(sessionId: String, kind: String, value: String, ref: String? = null): String = synchronized(lock) {
        val id = UUID.randomUUID().toString()
        items.add(JSONObject()
            .put("id", id)
            .put("sessionId", sessionId)
            .put("kind", kind)
            .put("value", value)
            .put("ref", ref ?: JSONObject.NULL)
            .put("createdAt", isoNow()))
        saveLocked()
        id
    }

    /** 列出某会话的反馈（按写入顺序）；传 "*" 可返回全部。返回的是副本，调用方可安全修改。 */
    fun list(sessionId: String): JSONArray = synchronized(lock) {
        val out = JSONArray()
        items.forEach { item ->
            if (sessionId == "*" || item.optString("sessionId") == sessionId) {
                out.put(JSONObject(item.toString()))
            }
        }
        out
    }

    /** 按 id 删除；返回是否真的删除了记录。 */
    fun remove(id: String): Boolean = synchronized(lock) {
        val removed = items.removeAll { it.optString("id") == id }
        if (removed) saveLocked()
        removed
    }

    private val storeFile: File get() = File(baseDir, "feedback.json")

    /** 兼容根为数组或 {items:[...]} 两种历史布局。 */
    private fun loadLocked() {
        try {
            val f = storeFile
            if (!f.isFile) return
            val value = JSONTokener(f.readText(Charsets.UTF_8)).nextValue()
            val arr = when (value) {
                is JSONArray -> value
                is JSONObject -> value.optJSONArray("items") ?: JSONArray()
                else -> JSONArray()
            }
            items.clear()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                items.add(JSONObject(o.toString()))
            }
        } catch (_: Exception) {
            items.clear()
        }
    }

    private fun saveLocked() {
        val root = JSONObject()
            .put("version", 1)
            .put("items", JSONArray().also { arr -> items.forEach { arr.put(it) } })
        writeAtomic(storeFile, root.toString())
    }

    private fun writeAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            try { target.writeText(text, Charsets.UTF_8) } catch (_: Exception) {}
            try { tmp.delete() } catch (_: Exception) {}
        }
    }

    private fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        .apply { timeZone = TimeZone.getTimeZone("UTC") }
        .format(Date())
}
