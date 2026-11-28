package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.GZIPInputStream

/**
 * 插件 overlay 与 profile patch 的挂载去重。
 *
 * overlay 通过 `home/cordis.patch.yml` 的 `- insert:` 挂载插件；如果用户或工具
 * 把同一个 id 再写进 `home/profiles/web/cordis.patch.yml`，Cordis 会以重复挂载
 * fail-fast，页面停在 "Failed to load plugins"，插件入口随之消失。这里只移除
 * 「与已安装 overlay 重复的 insert 行」，其它补丁配置原样保留。
 */
internal class PluginPatchGuard(private val context: Context) {

    private val overlayRoot: File get() = File(context.filesDir, "plugin-overlays")
    private val profilePatch: File
        get() = File(context.filesDir, "preview-vfs-overlay/home/profiles/web/cordis.patch.yml")

    /** 当前已安装 overlay 声明的插件 id。 */
    fun overlayPluginIds(): Set<String> {
        val ids = LinkedHashSet<String>()
        val registry = File(overlayRoot, "registry.json")
        if (!registry.isFile) return ids
        val entries = try {
            JSONObject(registry.readText())
        } catch (_: Exception) {
            return ids
        }
        for (key in entries.keys()) {
            val path = entries.optJSONObject(key)?.optString("path").orEmpty()
            if (path.isBlank()) continue
            val patch = try {
                readOverlayPatch(File(path)) ?: continue
            } catch (_: Exception) {
                continue
            }
            ids += insertedIds(patch)
        }
        return ids
    }

    /**
     * 清理 profile patch 中与 overlay 重复的挂载行。
     * @return 被移除的插件 id；为空表示文件未改动。
     */
    fun guard(bytes: ByteArray): Pair<ByteArray, List<String>> {
        val overlayIds = overlayPluginIds()
        if (overlayIds.isEmpty()) return bytes to emptyList()
        val text = String(bytes, Charsets.UTF_8)
        if (!text.contains("- insert:", ignoreCase = false) && !hasStrayEmptyArray(text)) {
            return bytes to emptyList()
        }
        val kept = StringBuilder()
        val removed = ArrayList<String>()
        val lines = text.lines()
        var keptTopLevelRows = 0
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val trimmed = line.trim()
            if (trimmed == "- insert:" && line.indexOf("- insert:") == 0) {
                val block = StringBuilder(line).append('\n')
                var j = i + 1
                while (j < lines.size && (lines[j].startsWith(" ") || lines[j].startsWith("\t"))) {
                    block.append(lines[j]).append('\n')
                    j++
                }
                val ids = insertedIds(block.toString())
                if (ids.any { it in overlayIds }) {
                    removed += ids.filter { it in overlayIds }
                    i = j
                    continue
                }
                kept.append(block)
                keptTopLevelRows++
                i = j
                continue
            }
            // `[]` 与后续 insert 行同时存在时不是合法 YAML；末尾按剩余条目重建数组根。
            if (trimmed == "[]") {
                i++
                continue
            }
            kept.append(line)
            if (trimmed.startsWith("- ") && line == trimmed) keptTopLevelRows++
            if (i < lines.size - 1) kept.append('\n')
            i++
        }
        var result = kept.toString().trimEnd()
        if (keptTopLevelRows == 0) result += "\n[]\n"
        if (removed.isEmpty() && result.trimEnd() == text.trimEnd()) return bytes to emptyList()
        return (result + "\n").toByteArray(Charsets.UTF_8) to removed.distinct()
    }

    /** 落盘版：启动与重载时自愈已存在的冲突补丁。 */
    fun guardFile(): List<String> {
        if (!profilePatch.isFile) return emptyList()
        val original = try {
            profilePatch.readBytes()
        } catch (_: Exception) {
            return emptyList()
        }
        val (fixed, removed) = guard(original)
        if (removed.isEmpty()) return emptyList()
        try {
            val tmp = File(profilePatch.parentFile, "cordis.patch.yml.guard-${System.nanoTime()}")
            tmp.writeBytes(fixed)
            if (profilePatch.exists()) profilePatch.delete()
            if (!tmp.renameTo(profilePatch)) {
                tmp.delete()
                return emptyList()
            }
        } catch (_: Exception) {
            return emptyList()
        }
        return removed
    }

    private fun hasStrayEmptyArray(text: String): Boolean =
        text.lines().any { it.trim() == "[]" } && text.lines().any { it.trim().startsWith("- ") }

    /** 读取 overlay tar.gz 中的 home/cordis.patch.yml；找不到返回 null。 */
    private fun readOverlayPatch(file: File): String? {
        GZIPInputStream(ByteArrayInputStream(file.readBytes())).use { input ->
            val header = ByteArray(TAR_BLOCK)
            var scanned = 0L
            while (true) {
                var done = 0
                while (done < TAR_BLOCK) {
                    val n = input.read(header, done, TAR_BLOCK - done)
                    if (n < 0) return null
                    scanned += n
                    if (scanned > MAX_SCAN_BYTES) return null
                    done += n
                }
                if (header.all { it == 0.toByte() }) return null
                val shortName = tarField(header, 0, 100)
                val prefix = tarField(header, 345, 155)
                val name = if (prefix.isEmpty()) shortName else "$prefix/$shortName"
                val size = tarOctal(header, 124, 12)
                if (size < 0 || size > MAX_PATCH_BYTES) return null
                val bytes = ByteArray(size.toInt())
                var read = 0
                while (read < bytes.size) {
                    val n = input.read(bytes, read, bytes.size - read)
                    if (n < 0) return null
                    read += n
                }
                val padding = (TAR_BLOCK - size % TAR_BLOCK).toInt() % TAR_BLOCK
                if (padding > 0) {
                    val sink = ByteArray(padding)
                    var skipped = 0
                    while (skipped < padding) {
                        val n = input.read(sink, skipped, padding - skipped)
                        if (n < 0) return null
                        skipped += n
                    }
                }
                if (name == "home/cordis.patch.yml") return String(bytes, Charsets.UTF_8)
            }
        }
    }

    /** 只取 `- insert:` 块内声明的 id，不把顶层 `- id:` 的 config 覆盖算作挂载。 */
    private fun insertedIds(patch: String): List<String> {
        val ids = ArrayList<String>()
        var inInsert = false
        for (raw in patch.lines()) {
            val line = raw.trim()
            val topLevel = raw == raw.trimStart()
            if (line == "- insert:" && topLevel) {
                inInsert = true
                continue
            }
            // 只有顶层 `- ` 才是新补丁行；缩进的 `- id:` 属于 insert 块。
            if (line.startsWith("- ") && topLevel) {
                inInsert = false
                continue
            }
            if (inInsert && line.startsWith("- id:")) {
                val id = line.removePrefix("- id:").trim().trim('"', '\'')
                if (id.isNotBlank()) ids += id
            }
        }
        return ids
    }

    private fun tarField(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    private fun tarOctal(header: ByteArray, offset: Int, length: Int): Long {
        var start = offset
        var end = offset + length
        while (start < end && (header[start] == ' '.code.toByte() || header[start] == 0.toByte())) start++
        while (end > start && (header[end - 1] == ' '.code.toByte() || header[end - 1] == 0.toByte())) end--
        if (start == end) return 0L
        var value = 0L
        for (i in start until end) {
            val b = header[i]
            if (b < '0'.code.toByte() || b > '7'.code.toByte()) return -1
            value = value * 8 + (b - '0'.code)
        }
        return value
    }

    private companion object {
        const val TAR_BLOCK = 512
        const val MAX_PATCH_BYTES = 1024L * 1024L
        const val MAX_SCAN_BYTES = 64L * 1024L * 1024L
    }
}
