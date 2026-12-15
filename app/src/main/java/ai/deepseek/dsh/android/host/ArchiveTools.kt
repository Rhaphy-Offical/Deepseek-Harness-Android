package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * 工作区归档读取与解压：zip / tar / tar.gz。
 *
 * 只做本地文件的静态解析，不执行归档内任何代码。所有目标路径必须经调用方用
 * [DeviceTypertBridge.resolveWithin] 校验过的工作区内文件；解压目标同样由调用方
 * 在边界内解析。zip-slip 在这里再做一次独立防护，避免调用方将来复用时出漏洞。
 */
object ArchiveTools {

    private const val MAX_LIST = 2000
    private const val MAX_FILE_BYTES = 256L * 1024 * 1024
    private const val MAX_TOTAL_BYTES = 2L * 1024 * 1024 * 1024
    private const val MAX_REJECT_REPORT = 20

    /** 归档条目。 */
    data class Entry(
        val name: String,
        val size: Long,
        val directory: Boolean,
        val mtimeMs: Long? = null,
    )

    /** 归档格式。 */
    private enum class Kind { ZIP, TAR, TAR_GZ }

    /** 解压结果。 */
    data class ExtractResult(
        val extracted: Int,
        val skipped: Int,
        val bytes: Long,
        val root: String,
        val rejected: List<Pair<String, String>>,
    )

    /** 读取归档条目清单。 */
    fun list(file: File, limit: Int = MAX_LIST): JSONObject {
        val safeLimit = limit.coerceIn(1, MAX_LIST)
        val kind = detect(file)
        val entries = when (kind) {
            Kind.ZIP -> readZip(file)
            Kind.TAR, Kind.TAR_GZ -> readTar(openTarStream(file))
        }
        val array = JSONArray()
        entries.take(safeLimit).forEach { e ->
            array.put(JSONObject()
                .put("name", e.name)
                .put("size", e.size)
                .put("isDirectory", e.directory)
                .apply { e.mtimeMs?.let { put("mtimeMs", it) } })
        }
        return JSONObject()
            .put("format", kind.name.lowercase())
            .put("entries", array)
            .put("total", entries.size)
            .put("truncated", entries.size > safeLimit)
    }

    /** 解压到 destDir，entries 为 null/空时解压全部。 */
    fun extract(file: File, destDir: File, entries: Collection<String>?): JSONObject {
        val kind = detect(file)
        val wanted = entries?.filter { it.isNotBlank() }?.toSet()
        val source = when (kind) {
            Kind.ZIP -> readZip(file)
            Kind.TAR, Kind.TAR_GZ -> readTar(openTarStream(file))
        }
        if (!destDir.exists() && !destDir.mkdirs()) throw IOException("无法创建解压目录 ${destDir.absolutePath}")

        val base = destDir.canonicalFile
        var extracted = 0
        var skipped = 0
        var total = 0L
        val rejected = ArrayList<Pair<String, String>>()

        fun reject(name: String, reason: String) {
            skipped += 1
            if (rejected.size < MAX_REJECT_REPORT) rejected.add(name to reason)
        }

        val input: InputStream = when (kind) {
            Kind.ZIP -> BufferedInputStream(FileInputStream(file))
            Kind.TAR, Kind.TAR_GZ -> openTarStream(file)
        }
        input.use { stream ->
            when (kind) {
                Kind.ZIP -> extractZip(stream, source, wanted, base, { extracted++ }, { n, r -> reject(n, r) }) { n ->
                    total += n
                    if (total > MAX_TOTAL_BYTES) throw IOException("解压总量超过 2 GiB 上限")
                }
                Kind.TAR, Kind.TAR_GZ -> extractTar(stream, source, wanted, base, { extracted++ }, { n, r -> reject(n, r) }) { n ->
                    total += n
                    if (total > MAX_TOTAL_BYTES) throw IOException("解压总量超过 2 GiB 上限")
                }
            }
        }
        val arr = JSONArray()
        rejected.forEach { (n, r) -> arr.put(JSONObject().put("name", n).put("reason", r)) }
        return JSONObject()
            .put("extracted", extracted)
            .put("skipped", skipped)
            .put("bytes", total)
            .put("root", base.absolutePath)
            .put("rejected", arr)
    }

    /** 判定归档格式。 */
    private fun detect(file: File): Kind {
        if (!file.isFile) throw IOException("归档不存在: ${file.absolutePath}")
        val head = ByteArray(512)
        FileInputStream(file).use { it.read(head) }
        if (head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()) return Kind.ZIP
        if (head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte()) return Kind.TAR_GZ
        for (i in 257 until 262) {
            if (i < head.size && head[i] == 0x75.toByte() && i + 4 < head.size &&
                String(head, i, 5, Charsets.US_ASCII) == "ustar") return Kind.TAR
        }
        throw IOException("不支持的归档格式（需要 zip / tar / tar.gz）")
    }

    /** 打开 tar 数据流：gzip 解压或裸 tar。 */
    private fun openTarStream(file: File): InputStream {
        val raw = BufferedInputStream(FileInputStream(file))
        return try {
            val head = ByteArray(2)
            raw.mark(2)
            raw.read(head)
            raw.reset()
            if (head[0] == 0x1f.toByte() && head[1] == 0x8b.toByte()) GZIPInputStream(raw) else raw
        } catch (e: Exception) {
            raw.close()
            throw e
        }
    }

    /** 校验归档内相对路径，返回 destDir 内的目标文件或 null（拒绝）。 */
    private fun safeTarget(name: String, base: File): File? {
        if (name.isBlank()) return null
        val normalized = name.replace('\\', '/').trimStart('/')
        if (normalized.startsWith("content://") || normalized.contains("://")) return null
        val parts = normalized.split('/')
        if (parts.any { it == ".." || it == "." }) return null
        if (parts.any { it.contains('\u0000') }) return null
        val candidate = File(base, parts.joinToString(File.separator))
        val resolved = try { candidate.canonicalFile } catch (e: Exception) { return null }
        val root = base.path.trimEnd(File.separatorChar)
        val path = resolved.path.trimEnd(File.separatorChar)
        if (path != root && !path.startsWith(root + File.separator)) return null
        return resolved
    }

    private fun readZip(file: File): List<Entry> = ZipFile(file).use { zip ->
        val out = ArrayList<Entry>()
        val it = zip.entries()
        while (it.hasMoreElements()) {
            val e: ZipEntry = it.nextElement()
            out.add(Entry(e.name, e.size.coerceAtLeast(0), e.isDirectory,
                if (e.time == -1L) null else e.time))
        }
        out
    }

    private fun readTar(stream: InputStream): List<Entry> {
        val out = ArrayList<Entry>()
        var longName: String? = null
        val reader = TarReader(stream)
        while (true) {
            val h = reader.nextHeader() ?: break
            val rawName = h.name
            when (h.type) {
                'L' -> {
                    val data = reader.readData(h.size)
                    longName = String(data, Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                'x', 'g' -> {
                    reader.skipData(h.size)
                    continue
                }
            }
            val name = longName ?: rawName
            longName = null
            if (name.isBlank()) continue
            out.add(Entry(name, h.size, h.type == '5' || name.endsWith("/"), null))
            reader.skipData(h.size)
        }
        return out
    }

    private fun extractZip(
        stream: InputStream,
        source: List<Entry>,
        wanted: Set<String>?,
        base: File,
        onExtracted: () -> Unit,
        onReject: (String, String) -> Unit,
        onBytes: (Long) -> Unit,
    ) {
        val zis = java.util.zip.ZipInputStream(stream)
        while (true) {
            val e = zis.nextEntry ?: break
            val name = e.name
            if (wanted != null && name !in wanted) {
                zis.closeEntry()
                continue
            }
            if (e.size > MAX_FILE_BYTES) {
                onReject(name, "单文件超过 256 MiB 上限")
                zis.closeEntry()
                continue
            }
            val target = safeTarget(name, base)
            if (target == null) {
                onReject(name, "zip-slip 或非法路径")
                zis.closeEntry()
                continue
            }
            if (e.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(32 * 1024)
                    var n: Int
                    while (zis.read(buf).also { n = it } > 0) {
                        out.write(buf, 0, n)
                        onBytes(n.toLong())
                    }
                }
            }
            onExtracted()
            zis.closeEntry()
        }
    }

    private fun extractTar(
        stream: InputStream,
        source: List<Entry>,
        wanted: Set<String>?,
        base: File,
        onExtracted: () -> Unit,
        onReject: (String, String) -> Unit,
        onBytes: (Long) -> Unit,
    ) {
        val reader = TarReader(stream)
        var longName: String? = null
        while (true) {
            val h = reader.nextHeader() ?: break
            when (h.type) {
                'L' -> {
                    longName = String(reader.readData(h.size), Charsets.UTF_8).trimEnd('\u0000')
                    continue
                }
                'x', 'g' -> { reader.skipData(h.size); continue }
            }
            val name = longName ?: h.name
            longName = null
            if (wanted != null && name !in wanted) { reader.skipData(h.size); continue }
            if (h.size > MAX_FILE_BYTES) {
                onReject(name, "单文件超过 256 MiB 上限")
                reader.skipData(h.size)
                continue
            }
            val target = safeTarget(name, base)
            if (target == null) {
                onReject(name, "路径穿越或非法路径")
                reader.skipData(h.size)
                continue
            }
            if (h.type == '5' || name.endsWith("/")) {
                target.mkdirs()
                reader.skipData(h.size)
            } else {
                target.parentFile?.mkdirs()
                val data = reader.readData(h.size)
                FileOutputStream(target).use { it.write(data) }
                onBytes(data.size.toLong())
            }
            onExtracted()
        }
    }

    /** 512 字节 tar 头解析器。 */
    private class TarReader(private val input: InputStream) {
        data class Header(val name: String, val size: Long, val type: Char)

        private var remainder = 0L

        fun nextHeader(): Header? {
            // 跳过上一个条目的数据对齐填充。
            if (remainder > 0) {
                val pad = (512 - remainder % 512) % 512
                skip(pad)
                remainder = 0
            }
            val block = ByteArray(512)
            var off = 0
            while (off < 512) {
                val n = input.read(block, off, 512 - off)
                if (n < 0) return null
                off += n
            }
            if (block.all { it == 0.toByte() }) return null
            fun str(from: Int, len: Int): String =
                String(block, from, len, Charsets.UTF_8).trimEnd('\u0000', ' ').trim()
            val name = str(0, 100)
            val prefix = str(345, 155)
            val fullName = if (prefix.isEmpty()) name else "$prefix/$name"
            val sizeField = String(block, 124, 12, Charsets.US_ASCII).trimEnd('\u0000', ' ')
            val size = parseOctal(sizeField)
            val type = if (block[156] == 0.toByte()) '0' else Char(block[156].toInt() and 0xFF)
            return Header(fullName, size, type)
        }

        fun readData(size: Long): ByteArray {
            val out = ByteArrayOutputStream()
            var left = size
            val buf = ByteArray(16 * 1024)
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                out.write(buf, 0, n)
                left -= n
            }
            remainder = size
            return out.toByteArray()
        }

        fun skipData(size: Long) {
            skip(size)
            remainder = size
        }

        private fun skip(bytes: Long) {
            var left = bytes
            val buf = ByteArray(16 * 1024)
            while (left > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) break
                left -= n
            }
        }

        private fun parseOctal(value: String): Long {
            if (value.isEmpty()) return 0
            // GNU base-256 编码：最高位为 1。
            if (value[0].code and 0x80 != 0) {
                var n = 0L
                for (c in value) n = (n shl 8) or (c.code.toLong() and 0xFF)
                return n
            }
            return value.trimStart('0').toLongOrNull(8) ?: 0
        }
    }
}
