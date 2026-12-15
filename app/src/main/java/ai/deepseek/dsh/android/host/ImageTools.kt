package ai.deepseek.dsh.android.host

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Base64
import java.util.Locale

/**
 * 工作区图片元数据与变换，使用 Android framework 的 Bitmap 解码器。
 *
 * Worker 里的 sharp 是结构性 stub，无法解码像素；本对象提供设备侧真实解码，
 * 让 read_image / 图片查看链路拿到宽高、alpha 与转码结果。
 * 输入文件必须由调用方通过工作区边界校验后传入。
 */
object ImageTools {

    private const val MAX_PIXELS = 4096 * 4096
    private const val MAX_BASE64_BYTES = 4 * 1024 * 1024

    /** 图片元数据。 */
    data class Info(
        val width: Int,
        val height: Int,
        val format: String,
        val hasAlpha: Boolean,
        val sizeBytes: Long,
    )

    /** 读取元数据：头部拿宽高，真实解码一次拿 alpha。 */
    fun info(file: File): JSONObject {
        if (!file.isFile) throw IllegalArgumentException("图片不存在: ${file.absolutePath}")
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) throw IllegalArgumentException("无法解码图片（不支持的格式或损坏）: ${file.name}")

        var hasAlpha = false
        val sample = sampleSize(w, h)
        val decode = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = BitmapFactory.decodeFile(file.absolutePath, decode)
        if (bitmap != null) {
            hasAlpha = bitmap.hasAlpha()
            bitmap.recycle()
        }

        return JSONObject()
            .put("width", w)
            .put("height", h)
            .put("format", detectFormat(file))
            .put("hasAlpha", hasAlpha)
            .put("sizeBytes", file.length())
    }

    /**
     * 图片变换。
     * @param ops JSON 数组，支持 `{op:"resize",width,height,fit:"cover|contain|fill"}`。
     * @param format 输出格式 png / jpeg / webp。
     * @param quality jpeg/webp 质量 0-100。
     * @param outPath 可选输出文件（调用方已校验在工作区内）；为空时返回 base64。
     */
    fun transform(
        file: File,
        ops: JSONArray?,
        format: String,
        quality: Int,
        outPath: File?,
    ): JSONObject {
        if (!file.isFile) throw IllegalArgumentException("图片不存在: ${file.absolutePath}")
        val fmt = format.lowercase(Locale.ROOT)
        if (fmt !in setOf("png", "jpeg", "jpg", "webp")) {
            throw IllegalArgumentException("不支持的输出格式: $format（仅 png/jpeg/webp）")
        }
        val q = quality.coerceIn(0, 100)

        val decode = BitmapFactory.Options().apply { inSampleSize = sampleSizeFromFile(file) }
        var bitmap = BitmapFactory.decodeFile(file.absolutePath, decode)
            ?: throw IllegalArgumentException("无法解码图片: ${file.name}")

        var targetW = bitmap.width
        var targetH = bitmap.height
        var fit = "cover"
        if (ops != null) {
            for (i in 0 until ops.length()) {
                val op = ops.optJSONObject(i) ?: continue
                if (op.optString("op", "") != "resize") continue
                val width = op.optInt("width", 0)
                val height = op.optInt("height", 0)
                if (width <= 0 && height <= 0) continue
                fit = op.optString("fit", if (width > 0 && height > 0) "cover" else "contain")
                    .lowercase(Locale.ROOT)
                if (width > 0 && height > 0) {
                    targetW = width
                    targetH = height
                } else if (width > 0) {
                    // 单轴 resize（sharp 语义：请求轴精确输出，另一轴按同一 scale 一次
                    // floor 推出，fit=fill 精确落位）。此前缺省轴被当成 1 像素，1920x1200
                    // 被压成 1610x1 的 1 像素条（自检报告 D9）；再之前的 contain 重适配
                    // 二次取整又会把 1610 宽缩成 1609（BUG-read_image-预览退化.md 的
                    // 1609/1610 双口径根因）——两轴必须出自同一 scale。
                    val scale = width.toDouble() / bitmap.width
                    targetW = width
                    targetH = maxOf(1, (bitmap.height * scale).toInt())
                    fit = "fill"
                } else {
                    val scale = height.toDouble() / bitmap.height
                    targetH = height
                    targetW = maxOf(1, (bitmap.width * scale).toInt())
                    fit = "fill"
                }
            }
        }
        if (targetW != bitmap.width || targetH != bitmap.height) {
            bitmap = resize(bitmap, targetW, targetH, fit)
        }
        // 上报真实产出尺寸（缩放取整可能与请求差 1 像素）。
        val outW = bitmap.width
        val outH = bitmap.height

        val compressFormat = when (fmt) {
            "png" -> Bitmap.CompressFormat.PNG
            "webp" -> Bitmap.CompressFormat.WEBP
            else -> Bitmap.CompressFormat.JPEG
        }
        val bytes = ByteArrayOutputStream().use { out ->
            bitmap.compress(compressFormat, q, out)
            out.toByteArray()
        }
        bitmap.recycle()

        val result = JSONObject()
            .put("width", outW)
            .put("height", outH)
            .put("bytes", bytes.size)
            .put("format", if (fmt == "jpg") "jpeg" else fmt)
        if (outPath != null) {
            outPath.parentFile?.mkdirs()
            FileOutputStream(outPath).use { it.write(bytes) }
            result.put("path", outPath.absolutePath)
        } else if (bytes.size <= MAX_BASE64_BYTES) {
            result.put("base64", Base64.getEncoder().encodeToString(bytes))
        } else {
            throw IllegalArgumentException("图片转码后超过 4 MiB，请指定 outPath 写入工作区")
        }
        return result
    }

    /** 按最大像素上限计算 sampleSize，避免大图 OOM。 */
    private fun sampleSize(w: Int, h: Int): Int {
        var sample = 1
        while (w / sample > 4096 || h / sample > 4096 || (w / sample) * (h / sample) > MAX_PIXELS) {
            sample *= 2
        }
        return sample
    }

    /** 从文件头读宽高后计算 sampleSize。 */
    private fun sampleSizeFromFile(file: File): Int {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, o)
        return sampleSize(o.outWidth.coerceAtLeast(1), o.outHeight.coerceAtLeast(1))
    }

    /** 按 fit 模式缩放。 */
    private fun resize(src: Bitmap, width: Int, height: Int, fit: String): Bitmap {
        if (fit == "fill") {
            // fill：拉伸到精确尺寸，忽略宽高比（sharp 语义）。
            val stretched = Bitmap.createScaledBitmap(src, width, height, true)
            if (stretched !== src) src.recycle()
            return stretched
        }
        val scale = when (fit) {
            // contain/inside：等比缩放到框内，不裁剪。
            "contain", "inside" -> minOf(width.toFloat() / src.width, height.toFloat() / src.height)
            else -> maxOf(width.toFloat() / src.width, height.toFloat() / src.height)
        }
        val scaledW = maxOf(1, (src.width * scale).toInt())
        val scaledH = maxOf(1, (src.height * scale).toInt())
        val scaled = Bitmap.createScaledBitmap(src, scaledW, scaledH, true)
        if (fit != "cover" || (scaledW == width && scaledH == height)) {
            if (scaled !== src) src.recycle()
            return scaled
        }
        // cover：居中裁剪到目标尺寸。
        val x = maxOf(0, (scaledW - width) / 2)
        val y = maxOf(0, (scaledH - height) / 2)
        val cropped = Bitmap.createBitmap(scaled, x, y, width, height)
        scaled.recycle()
        if (cropped !== src) src.recycle()
        return cropped
    }

    /** 从文件魔数判定图片格式。 */
    private fun detectFormat(file: File): String {
        val head = ByteArray(16)
        try {
            FileInputStream(file).use { it.read(head) }
        } catch (_: Exception) {
            return "unknown"
        }
        fun ascii(from: Int, len: Int): String =
            String(head, from, minOf(len, head.size - from), Charsets.US_ASCII)
        if (head[0] == 0x89.toByte() && ascii(1, 3) == "PNG") return "png"
        if (head[0] == 0xFF.toByte() && head[1] == 0xD8.toByte() && head[2] == 0xFF.toByte()) return "jpeg"
        if (ascii(0, 3) == "GIF") return "gif"
        if (ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP") return "webp"
        if (head[0] == 0x42.toByte() && head[1] == 0x4D.toByte()) return "bmp"
        if (ascii(4, 4) == "ftyp") {
            val brand = ascii(8, 4)
            if (brand in setOf("heic", "heix", "hevc", "hevx")) return "heif"
            if (brand == "mif1" || brand == "msf1") return "heif"
        }
        return "unknown"
    }
}
