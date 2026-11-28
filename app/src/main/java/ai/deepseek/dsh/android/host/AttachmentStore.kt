package ai.deepseek.dsh.android.host

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.UUID

/**
 * 图片附件存储：把系统分享/文件选择器选中的图片转成 DSH 的 attachment 结构。
 *
 * 字节落到应用私有目录，元数据（媒体类型、尺寸、文件名）写入 JSON；
 * 不把原图路径暴露给 WebView，避免 SAF URI 权限在进程重启后失效。
 */
class AttachmentStore(private val context: Context, private val baseDir: File) {

    data class Attachment(
        val id: String,
        val mediaType: String,
        val bytes: ByteArray,
        val width: Int,
        val height: Int,
        val name: String?,
    ) {
        /**
         * DSH 客户端 imageAttachmentRefSchema 要求 `bytes` 为正整数（原始字节数），
         * base64 内容放在 `data`。之前把 base64 塞进 bytes 会导致客户端 decode 失败。
         */
        fun toJson(): JSONObject = JSONObject()
            .put("attachmentId", id)
            .put("mediaType", mediaType)
            .put("bytes", bytes.size)
            .put("data", Base64.getEncoder().encodeToString(bytes))
            .put("width", width)
            .put("height", height)
            .put("name", name ?: JSONObject.NULL)
    }

    private val metaFile = File(baseDir, "attachments.json")
    private val blobDir = File(baseDir, "attachments").also { it.mkdirs() }
    private val lock = Any()

    /** 从 content:// 或 file:// URI 读取图片并入库；失败返回 null。 */
    fun fromUri(uriString: String): Attachment? = try {
        val uri = Uri.parse(uriString)
        val mediaType = context.contentResolver.getType(uri)?.takeIf { it.startsWith("image/") }
            ?: return null
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        insert(bytes, mediaType, mediaType.removePrefix("image/").uppercase())
    } catch (e: Exception) {
        null
    }

    /** 从 data URL（前端粘贴图片）读取并入库。 */
    fun fromDataUrl(dataUrl: String): Attachment? {
        val comma = dataUrl.indexOf(',')
        if (!dataUrl.startsWith("data:image/") || comma < 0) return null
        val header = dataUrl.substringBefore(",")
        val mediaType = header.removePrefix("data:").substringBefore(";")
        if (!mediaType.startsWith("image/")) return null
        return try {
            insert(Base64.getDecoder().decode(dataUrl.substring(comma + 1)), mediaType, null)
        } catch (e: Exception) {
            null
        }
    }

    private fun insert(bytes: ByteArray, mediaType: String, fallbackName: String?): Attachment {
        val id = UUID.randomUUID().toString()
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val att = Attachment(
            id, normalizeMediaType(mediaType), bytes,
            if (opts.outWidth > 0) opts.outWidth else 1,
            if (opts.outHeight > 0) opts.outHeight else 1,
            fallbackName,
        )
        FileOutputStream(File(blobDir, "$id.bin")).use { it.write(bytes) }
        synchronized(lock) {
            val root = readMeta()
            root.put(id, JSONObject()
                .put("attachmentId", id)
                .put("mediaType", att.mediaType)
                .put("width", att.width)
                .put("height", att.height)
                .put("name", att.name ?: JSONObject.NULL))
            metaFile.writeText(root.toString())
        }
        return att
    }

    fun get(id: String): Attachment? {
        val meta = synchronized(lock) { readMeta().optJSONObject(id) } ?: return null
        val bytes = try { File(blobDir, "$id.bin").readBytes() } catch (e: Exception) { return null }
        return Attachment(
            id,
            meta.optString("mediaType", "image/png"),
            bytes,
            meta.optInt("width", 1),
            meta.optInt("height", 1),
            meta.optString("name").takeIf { it.isNotBlank() && it != "null" },
        )
    }

    fun list(): JSONArray = synchronized(lock) {
        val root = readMeta()
        val out = JSONArray()
        root.keys().forEach { key -> out.put(root.optJSONObject(key)) }
        out
    }

    fun remove(id: String): Boolean {
        val removed = synchronized(lock) {
            val root = readMeta()
            val existed = root.remove(id) != null
            metaFile.writeText(root.toString())
            existed
        }
        try { File(blobDir, "$id.bin").delete() } catch (_: Exception) {}
        return removed
    }

    private fun readMeta(): JSONObject = try {
        if (metaFile.isFile) JSONObject(metaFile.readText()) else JSONObject()
    } catch (e: Exception) {
        JSONObject()
    }

    private fun normalizeMediaType(type: String): String = when {
        type.contains("jpeg") || type.contains("jpg") -> "image/jpeg"
        type.contains("webp") -> "image/webp"
        type.contains("gif") -> "image/gif"
        else -> "image/png"
    }
}
