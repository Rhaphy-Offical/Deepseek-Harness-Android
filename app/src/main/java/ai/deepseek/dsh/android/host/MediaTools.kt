package ai.deepseek.dsh.android.host

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.zip.ZipFile

/**
 * 图片与文档处理（Kotlin 原生，零下载）。
 * 相比在设备内打包 Python，这里直接用 Android 的 Bitmap/Canvas/PdfRenderer 能力，
 * 覆盖 resize/rotate/crop/grayscale/compress 与常见文本/文档取文。
 *
 * 所有磁盘输入都走与 ExtraTools / ApprovalPolicy 共用的 [insideWorkspace] 校验；
 * `content://` 没有可校验的文件路径，且没有 SAF URI 白名单机制，因此明确拒绝而不伪造成功。
 */
class MediaTools(
    private val context: Context,
    /** 工作区根；默认值与宿主 workspacePath() 一致，便于宿主按需注入同一实例。 */
    private val workspacePath: () -> String = { DirectoryPicker.selectedPath() ?: "/storage/emulated/0" },
) {

    private val outDir = File(context.cacheDir, "dsh-media").also { it.mkdirs() }

    /** [note] 仅用于把“PNG 无损、quality 被忽略”这类语义回传给调用方。 */
    data class ImageResult(
        val path: String, val width: Int, val height: Int, val mime: String,
        val note: String? = null,
    )

    /** 把来源解析为工作区内的文件；非工作区路径与 content:// 一律返回 null。 */
    private fun resolveWorkspaceFile(raw: String): File? = try {
        val trimmed = raw.trim()
        val path = if (trimmed.startsWith("file://")) trimmed.removePrefix("file://") else trimmed
        if (path.isEmpty() || path.startsWith("content://")) null
        else {
            val f = File(path).canonicalFile
            if (insideWorkspace(f.path, workspacePath())) f else null
        }
    } catch (_: Exception) {
        null
    }

    private fun unsupportedSource(source: String): String =
        "来源不在工作区内或不受支持：$source" +
            "（content:// 需要已授权的 SAF URI 白名单，本工具不支持；请先把文件放进工作区再传绝对路径）"

    private fun loadBitmap(source: String): Bitmap? {
        val file = resolveWorkspaceFile(source) ?: return null
        return try {
            BitmapFactory.decodeFile(file.absolutePath)
        } catch (e: Exception) {
            null
        }
    }

    fun imageInfo(source: String): JSONObject {
        if (resolveWorkspaceFile(source) == null) {
            return JSONObject().put("error", unsupportedSource(source))
        }
        val bmp = loadBitmap(source) ?: return JSONObject().put("error", "无法读取图片：$source")
        val result = JSONObject()
            .put("width", bmp.width).put("height", bmp.height)
            .put("source", source)
        bmp.recycle()
        return result
    }

    /**
     * 图片变换。op = resize|rotate|grayscale|crop|compress；
     * params: width/height/degrees/left/top/right/bottom/quality/format。
     *
     * `compress` 真正落地：JPEG/WebP 用 quality；PNG 无损、quality 被忽略（并通过 note 说明）。
     * 未显式指定 format 时，compress 按来源扩展名选择有损格式（PNG 来源转 JPEG），
     * 这样 `quality` 始终对 compress 有意义；resize/rotate/grayscale/crop 仍输出 PNG。
     */
    fun imageTransform(source: String, op: String, params: JSONObject): ImageResult? {
        if (op == "compress" && resolveWorkspaceFile(source) == null) return null
        var bmp = loadBitmap(source) ?: return null
        try {
            when (op) {
                "resize" -> {
                    val w = params.optInt("width", bmp.width).coerceAtLeast(1)
                    val h = params.optInt("height", bmp.height).coerceAtLeast(1)
                    bmp = Bitmap.createScaledBitmap(bmp, w, h, true)
                }
                "rotate" -> {
                    val m = Matrix().apply { postRotate(params.optInt("degrees", 90).toFloat()) }
                    bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                }
                "grayscale" -> {
                    val out = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(out)
                    val paint = android.graphics.Paint().apply {
                        colorFilter = android.graphics.ColorMatrixColorFilter(
                            android.graphics.ColorMatrix().apply { setSaturation(0f) })
                    }
                    canvas.drawBitmap(bmp, 0f, 0f, paint)
                    bmp = out
                }
                "crop" -> {
                    val left = params.optInt("left", 0).coerceIn(0, bmp.width - 1)
                    val top = params.optInt("top", 0).coerceIn(0, bmp.height - 1)
                    val right = params.optInt("right", bmp.width).coerceIn(left + 1, bmp.width)
                    val bottom = params.optInt("bottom", bmp.height).coerceIn(top + 1, bmp.height)
                    bmp = Bitmap.createBitmap(bmp, left, top, right - left, bottom - top)
                }
                "compress" -> Unit // 只重新编码并应用 quality/format，见下方输出逻辑。
                else -> return null
            }

            val requestedFormat = params.optString("format").trim().lowercase(Locale.US)
            val ext = when {
                requestedFormat in setOf("jpeg", "jpg") -> "jpg"
                requestedFormat == "webp" -> "webp"
                requestedFormat == "png" -> "png"
                op == "compress" -> {
                    val sourceExt = File(source.removePrefix("file://")).extension.lowercase(Locale.US)
                    if (sourceExt == "webp") "webp" else "jpg" // PNG 无损，压缩默认转 JPEG
                }
                else -> "png"
            }
            val (format, mime) = when (ext) {
                "jpg" -> Bitmap.CompressFormat.JPEG to "image/jpeg"
                "webp" -> @Suppress("DEPRECATION") Bitmap.CompressFormat.WEBP to "image/webp"
                else -> Bitmap.CompressFormat.PNG to "image/png"
            }
            val quality = params.optInt("quality", 90).coerceIn(1, 100)
            val note = if (format == Bitmap.CompressFormat.PNG)
                "PNG 为无损格式，quality 参数被忽略（如需按质量压缩请指定 format=jpeg 或 webp）" else null

            val name = "img-${System.currentTimeMillis()}-${(Math.random() * 10000).toInt()}.$ext"
            val file = File(outDir, name)
            file.outputStream().use { bmp.compress(format, quality, it) }
            return ImageResult(file.absolutePath, bmp.width, bmp.height, mime, note)
        } catch (e: Exception) {
            return null
        } finally {
            bmp.recycle()
        }
    }

    /** 取文本：txt/md/json/xml/html/docx；PDF 仅返回页数与元信息。 */
    fun documentText(path: String): String {
        val file = resolveWorkspaceFile(path) ?: return unsupportedSource(path)
        if (!file.isFile) return "文件不存在：$path"
        return try {
            when (file.extension.lowercase()) {
                "txt", "md", "json", "xml", "csv", "log", "kt", "java", "py", "js", "ts" ->
                    file.readText().take(200_000)
                "html", "htm" -> stripTags(file.readText()).take(200_000)
                "docx" -> ZipFile(file).use { zip ->
                    val entry = zip.getEntry("word/document.xml") ?: return "docx 缺少正文"
                    val xml = zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    stripTags(xml.replace("<w:p>", "\n")).take(200_000)
                }
                "pdf" -> {
                    val pfd = android.os.ParcelFileDescriptor.open(
                        file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                    val renderer = android.graphics.pdf.PdfRenderer(pfd)
                    val count = renderer.pageCount
                    renderer.close()
                    pfd.close()
                    "PDF 共 $count 页（本设备未打包 PDF 文本提取库，仅提供页数与文件信息）"
                }
                else -> "暂不支持的文档类型：${file.extension}"
            }
        } catch (e: Exception) {
            "读取失败：${e.message}"
        }
    }

    private fun stripTags(text: String): String = text
        .replace(Regex("<script[\\s\\S]*?</script>"), "")
        .replace(Regex("<style[\\s\\S]*?</style>"), "")
        .replace(Regex("<[^>]+>"), " ")
        .replace(Regex("&nbsp;"), " ")
        .replace(Regex("&lt;"), "<")
        .replace(Regex("&gt;"), ">")
        .replace(Regex("&amp;"), "&")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()
}
