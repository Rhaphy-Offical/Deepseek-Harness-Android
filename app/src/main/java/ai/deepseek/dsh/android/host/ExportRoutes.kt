package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 前端 `dsh-session-log-export` 插件的下载端点：`/api/session.export?sessionId=...`。
 * 从应用私有状态文件读取会话事件，导出 JSONL + Markdown 的 ZIP。
 */
class ExportRoutes(private val context: Context) {

    private val exporter = SessionExporter(context.filesDir)

    fun zip(sessionId: String, includeDescendants: Boolean): ByteArray? {
        val stateFile = File(context.filesDir, "dsh-host-state.json")
        if (!stateFile.isFile) return null
        val sessions = try {
            JSONObject(stateFile.readText()).optJSONArray("sessions") ?: return null
        } catch (e: Exception) {
            return null
        }
        val selected = mutableListOf<JSONObject>()
        for (i in 0 until sessions.length()) {
            val s = sessions.optJSONObject(i) ?: continue
            val id = s.optString("id")
            if (id == sessionId || (includeDescendants && s.optString("parentId") == sessionId)) selected.add(s)
        }
        if (selected.isEmpty()) return null

        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zip ->
            selected.forEach { s ->
                val id = s.optString("id")
                val events: JSONArray = s.optJSONArray("events") ?: JSONArray()
                val suffix = if (id == sessionId) "session" else "child-$id"
                put(zip, "$suffix.jsonl", exporter.exportJsonl(id, events).readBytes())
                put(zip, "$suffix.md", exporter.exportMarkdown(id, events).readBytes())
            }
            val manifest = JSONObject()
                .put("exportedAt", System.currentTimeMillis())
                .put("sessionId", sessionId)
                .put("includeDescendants", includeDescendants)
                .put("sessions", JSONArray().also { arr -> selected.forEach { arr.put(it.optString("id")) } })
            put(zip, "manifest.json", manifest.toString().toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    private fun put(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        zip.putNextEntry(ZipEntry(name.replace(Regex("[^A-Za-z0-9._-]"), "_")))
        zip.write(bytes)
        zip.closeEntry()
    }
}
