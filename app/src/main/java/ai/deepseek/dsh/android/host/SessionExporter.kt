package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 会话导出后端：把会话事件日志落盘为 JSONL（session.v4 风格）或 Markdown。
 *
 * 两种格式都写入应用私有目录 [baseDir]/exports/<sessionId>.jsonl|.md：
 * - JSONL 每行一个完整事件对象，保留 type/seq/time/data 及 view、surfaceOp 等附加字段；
 * - Markdown 按角色（user / assistant / tool）分段输出可阅读的文本。
 *
 * sessionId 会被安全清洗为纯文件名，禁止路径穿越；格式读取与列表查询均不会抛异常给调用方。
 */
class SessionExporter(private val baseDir: File) {

    /** 导出 JSONL：每行一个事件对象，返回落盘文件。 */
    fun exportJsonl(sessionId: String, events: JSONArray): File {
        val out = StringBuilder()
        for (i in 0 until events.length()) {
            val event = normalize(events.opt(i), i) ?: continue
            out.append(event.toString()).append('\n')
        }
        val target = exportFile(sessionId, ".jsonl")
        writeAtomic(target, out.toString())
        return target
    }

    /** 导出 Markdown：按事件顺序、以角色标题分段输出文本内容。 */
    fun exportMarkdown(sessionId: String, events: JSONArray): File {
        val out = StringBuilder()
        out.append("# Session ").append(sessionId).append("\n\n")
            .append("_Exported: ").append(isoNow()).append("_\n\n")
        for (i in 0 until events.length()) {
            val event = normalize(events.opt(i), i) ?: continue
            val text = textOf(event)
            if (text.isBlank()) continue
            out.append("## ").append(roleOf(event)).append("\n\n")
                .append(text.trim()).append("\n\n")
        }
        val target = exportFile(sessionId, ".md")
        writeAtomic(target, out.toString())
        return target
    }

    /** 读取已导出的文本；format 为 jsonl|md（兼容 markdown/json/ndjson），文件不存在返回 null。 */
    fun read(sessionId: String, format: String): String? {
        val ext = when (format.trim().lowercase(Locale.US)) {
            "jsonl", "json", "ndjson" -> ".jsonl"
            "md", "markdown" -> ".md"
            else -> return null
        }
        return try {
            val f = exportFile(sessionId, ext)
            if (f.isFile) f.readText(Charsets.UTF_8) else null
        } catch (_: Exception) {
            null
        }
    }

    /** 列出所有导出：[{sessionId, format, path, size}]，按文件名排序。 */
    fun list(): JSONArray {
        val out = JSONArray()
        val dir = File(baseDir, "exports")
        val files = (dir.listFiles() ?: return out).filter {
            it.isFile && (it.name.endsWith(".jsonl") || it.name.endsWith(".md"))
        }.sortedBy { it.name }
        for (f in files) {
            val format = if (f.name.endsWith(".jsonl")) "jsonl" else "md"
            val sessionId = f.name.removeSuffix(".jsonl").removeSuffix(".md")
            out.put(JSONObject()
                .put("sessionId", sessionId)
                .put("format", format)
                .put("path", f.absolutePath)
                .put("size", f.length()))
        }
        return out
    }

    // ---- 事件规整 ----

    /** 把一条外层事件摊平成 DSH 事件对象；{event:{...}} 形式的包装也会被解开。 */
    private fun normalize(value: Any?, index: Int): JSONObject? {
        var o = when (value) {
            is JSONObject -> JSONObject(value.toString())
            is String -> try { JSONObject(value) } catch (_: Exception) { return null }
            else -> return null
        }
        if (o.length() == 1 && o.opt("event") is JSONObject) {
            o = JSONObject(o.getJSONObject("event").toString())
        }
        o.put("type", o.optString("type").ifBlank { "unknown" })
        if (!o.has("seq")) o.put("seq", index + 1)
        if (!o.has("time")) o.put("time", System.currentTimeMillis())
        if (!o.has("data")) o.put("data", JSONObject())
        return o
    }

    private fun roleOf(event: JSONObject): String {
        val data = event.optJSONObject("data") ?: event
        val message = data.optJSONObject("message") ?: data
        val raw = message.optString("role").ifBlank {
            event.optString("type").substringBefore('/')
        }
        return when (raw.lowercase(Locale.US)) {
            "user", "human", "steering" -> "user"
            "assistant", "model", "bot" -> "assistant"
            "tool", "function", "tool-result" -> "tool"
            "system" -> "system"
            else -> if (raw.isBlank()) "event" else raw
        }
    }

    private fun textOf(event: JSONObject): String {
        val data = event.optJSONObject("data") ?: event
        val message = data.optJSONObject("message") ?: data
        val content = message.opt("content")
        val direct = when (content) {
            is JSONArray -> blockText(content)
            is String -> content
            else -> ""
        }
        if (direct.isNotBlank()) return direct
        if (data.has("summary")) return blockText(data.optJSONArray("summary"))
        if (data.has("text")) return data.optString("text")
        return ""
    }

    /** 递归提取 text / tool-result.content 中的文本块。 */
    private fun blockText(blocks: JSONArray?): String {
        if (blocks == null) return ""
        val sb = StringBuilder()
        for (i in 0 until blocks.length()) {
            when (val block = blocks.opt(i)) {
                is JSONObject -> when (block.optString("type")) {
                    "text", "reasoning", "output_text" ->
                        sb.append(block.optString("text").ifBlank { block.optString("content") })
                    "tool-result" -> sb.append(blockText(block.optJSONArray("content")))
                    else -> if (block.has("text")) sb.append(block.optString("text"))
                }
                is String -> sb.append(block)
            }
        }
        return sb.toString()
    }

    // ---- 文件名与写入 ----

    private fun exportFile(sessionId: String, ext: String): File {
        val dir = File(baseDir, "exports")
        dir.mkdirs()
        val f = File(dir, safeName(sessionId) + ext)
        require(f.canonicalFile.parentFile?.canonicalPath == dir.canonicalPath) { "unsafe sessionId" }
        return f
    }

    /** 白名单清洗：只保留 ASCII 字母/数字/_-.，折叠点序列并截断长度。 */
    private fun safeName(raw: String): String {
        val sb = StringBuilder()
        for (c in raw.trim()) {
            sb.append(if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-' || c == '.') c else '_')
        }
        val cleaned = sb.toString().trim('.').replace(Regex("\\.{2,}"), "_")
        val base = if (cleaned.isBlank()) "session" else cleaned.take(120)
        // 清洗改变了原名时附加短哈希，避免不同 sessionId 碰撞或覆盖。
        return if (base == raw) base else "$base-${Integer.toHexString(raw.hashCode() and 0x7fffffff)}"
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
