package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * 定时跟进（DSH `schedule` 包的最小 Android 适配）：把「到点后自动向会话注入一条消息」
 * 持久化到应用私有目录。真正的唤醒由宿主轮询 due() 后调用 session.prompt 完成。
 */
class ScheduleStore(private val baseDir: File) {

    private val file = File(baseDir, "schedule.json")
    private val lock = Any()

    fun add(sessionId: String, dueAt: Long, prompt: String, kind: String = "followup"): String {
        val id = UUID.randomUUID().toString()
        synchronized(lock) {
            val root = read()
            root.put(id, JSONObject()
                .put("id", id)
                .put("sessionId", sessionId)
                .put("dueAt", dueAt)
                .put("prompt", prompt)
                .put("kind", kind)
                .put("createdAt", System.currentTimeMillis())
                .put("fired", false))
            file.writeText(root.toString())
        }
        return id
    }

    fun list(sessionId: String? = null): JSONArray = synchronized(lock) {
        val root = read()
        val out = JSONArray()
        root.keys().forEach { key ->
            val item = root.optJSONObject(key) ?: return@forEach
            if (sessionId == null || item.optString("sessionId") == sessionId) out.put(item)
        }
        out
    }

    /** 取所有已到期且未触发的任务，并原子标记为已触发，避免重复注入。 */
    fun due(now: Long = System.currentTimeMillis()): JSONArray = synchronized(lock) {
        val root = read()
        val out = JSONArray()
        var changed = false
        root.keys().forEach { key ->
            val item = root.optJSONObject(key) ?: return@forEach
            if (!item.optBoolean("fired") && item.optLong("dueAt") <= now) {
                item.put("fired", true).put("firedAt", now)
                out.put(item)
                changed = true
            }
        }
        if (changed) file.writeText(root.toString())
        out
    }

    fun remove(id: String): Boolean = synchronized(lock) {
        val root = read()
        val existed = root.remove(id) != null
        if (existed) file.writeText(root.toString())
        existed
    }

    fun clearFired() = synchronized(lock) {
        val root = read()
        val keep = JSONObject()
        root.keys().forEach { key ->
            val item = root.optJSONObject(key) ?: return@forEach
            if (!item.optBoolean("fired")) keep.put(key, item)
        }
        file.writeText(keep.toString())
    }

    private fun read(): JSONObject = try {
        if (file.isFile) JSONObject(file.readText()) else JSONObject()
    } catch (e: Exception) {
        JSONObject()
    }
}
