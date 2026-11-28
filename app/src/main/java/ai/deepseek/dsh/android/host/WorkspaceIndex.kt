package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/** 索引层的结构化失败；由 DeviceTypertBridge 统一转成 {ok:false,error:{code,message}}。 */
class IndexException(val code: String, message: String) : Exception(message)

/**
 * SAF 工作区的有界文本索引，存储于 `<workspace>/.dsh-vcs/index/index.json`。
 *
 * 与 vcs.* 独立：index.build 不要求先执行 vcs.init，但它会复用同一个 `.dsh-vcs` 目录。
 * 索引保存「路径 + 有界文本片段 + 元数据」，search 在索引上做字面量/正则匹配并返回
 * 真实片段；不做模糊语义打分，不返回未经扫描的文件内容。
 *
 * 有界性：目录深度、目录数、文件数、单文件读取量、索引总量、命中数与输出字节都有硬上限；
 * 归档/压缩包/二进制/图片等扩展名在读取前跳过，因此不会去读用户的大 zip。
 */
class WorkspaceIndex(private val rootProvider: () -> File) {

    private val lock = Any()

    /** 扫描并建立索引；args 可覆盖 limits（会被硬上限夹紧）。 */
    fun build(args: JSONObject): JSONObject = synchronized(lock) {
        val root = rootProvider()
        val limits = Limits.fromArgs(args)
        val scan = scan(root, limits, collectText = true)
        val files = JSONArray()
        scan.entries.forEach { e ->
            files.put(JSONObject()
                .put("path", e.path)
                .put("size", e.size)
                .put("mtimeMs", e.mtimeMs)
                .put("text", e.text))
        }
        val doc = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("builtAt", System.currentTimeMillis())
            .put("workspace", root.absolutePath)
            .put("limits", limits.toJson())
            .put("stats", scan.stats.toJson())
            .put("fingerprint", scan.stats.fingerprint)
            .put("files", files)
        val target = indexFile(root)
        ensureIndexDir(root)
        writeTextAtomic(target, doc.toString())

        JSONObject()
            .put("ok", true)
            .put("builtAt", doc.optLong("builtAt"))
            .put("workspace", root.absolutePath)
            .put("fileCount", scan.entries.size)
            .put("indexBytes", target.length())
            .put("stats", scan.stats.toJson())
            .put("limits", limits.toJson())
    }

    /**
     * 在未过期的轻量重扫基础上报告索引状态。stale 为 JSONObject.NULL 表示扫描被截断、
     * 无法可靠判定（不伪造结论）。
     */
    fun status(): JSONObject = synchronized(lock) {
        val root = rootProvider()
        val target = indexFile(root)
        if (!target.isFile) {
            return@synchronized JSONObject().put("ok", true).put("built", false)
                .put("stale", JSONObject.NULL).put("message", "尚未建立索引，先调用 index.build")
        }
        val doc = readIndex(target)
        val limits = Limits.fromJson(doc.optJSONObject("limits"))
        val stats = Stats.fromJson(doc.optJSONObject("stats"))
        val current = scan(root, limits, collectText = false)
        val stale: Any = if (stats.truncated || current.stats.truncated) {
            JSONObject.NULL
        } else {
            doc.optString("fingerprint") != current.stats.fingerprint
        }
        JSONObject()
            .put("ok", true)
            .put("built", true)
            .put("builtAt", doc.optLong("builtAt"))
            .put("workspace", doc.optString("workspace"))
            .put("fileCount", doc.optJSONArray("files")?.length() ?: 0)
            .put("indexBytes", target.length())
            .put("stats", stats.toJson())
            .put("limits", limits.toJson())
            .put("fingerprint", doc.optString("fingerprint"))
            .put("currentFingerprint", current.stats.fingerprint)
            .put("stale", stale)
    }

    /** 在已建索引上搜索；query 必填，默认字面量大小写不敏感，可选 mode=regex。 */
    fun search(args: JSONObject): JSONObject = synchronized(lock) {
        val root = rootProvider()
        val query = args.optString("query", "").ifBlank { args.optString("q", "") }.trim()
        if (query.isEmpty() || query.length > MAX_QUERY_CHARS) {
            throw IndexException("INVALID_ARGUMENT", "query 必须非空且不超过 $MAX_QUERY_CHARS 字符")
        }
        if (query.contains('\u0000')) throw IndexException("INVALID_ARGUMENT", "query 含非法字符")
        val mode = args.optString("mode", "literal").trim().lowercase(Locale.ROOT)
        if (mode != "literal" && mode != "regex") {
            throw IndexException("INVALID_ARGUMENT", "mode 必须是 literal 或 regex")
        }
        val limit = args.optInt("limit", DEFAULT_HITS).coerceIn(1, MAX_HITS)
        val regex: Pattern? = if (mode == "regex") {
            try {
                Pattern.compile(query)
            } catch (e: PatternSyntaxException) {
                throw IndexException("INVALID_PATTERN", "regex 非法: ${e.description}")
            }
        } else null
        val needle = query.lowercase(Locale.ROOT)

        val target = indexFile(root)
        if (!target.isFile) throw IndexException("INDEX_NOT_BUILT", "尚未建立索引，先调用 index.build")
        val doc = readIndex(target)
        val files = doc.optJSONArray("files")
            ?: throw IndexException("INDEX_CORRUPT", "索引缺少 files 数组")

        val hits = JSONArray()
        var outputBytes = 0
        var scanned = 0
        var truncated = false
        var longLineSkipped = false

        fun addHit(path: String, line: Int?, preview: String?, matchType: String) {
            val approx = path.toByteArray(Charsets.UTF_8).size +
                (preview?.toByteArray(Charsets.UTF_8)?.size ?: 0) + 96
            if (outputBytes + approx > MAX_OUTPUT_BYTES) { truncated = true; return }
            val item = JSONObject().put("path", path).put("matchType", matchType)
            if (line != null) item.put("line", line).put("lineNumber", line)
            if (preview != null) item.put("preview", preview)
            hits.put(item)
            outputBytes += approx
            if (hits.length() >= limit) truncated = true
        }

        for (i in 0 until files.length()) {
            if (truncated) break
            val entry = files.optJSONObject(i) ?: continue
            scanned++
            val path = entry.optString("path")
            val text = entry.optString("text")
            val pathHit = matches(path, needle, regex)
            var contentHits = 0
            if (text.isNotEmpty()) {
                var lineNo = 0
                for (line in text.split('\n')) {
                    lineNo++
                    // 超长行在 regex 模式下截断，避免用户提供的表达式造成长时间回溯；
                    // 截短会置 truncated，不把不完整结果伪装成全量。
                    val matchLine = if (regex != null && line.length > MAX_MATCH_LINE_CHARS) {
                        longLineSkipped = true
                        line.take(MAX_MATCH_LINE_CHARS)
                    } else line
                    if (!matches(matchLine, needle, regex)) continue
                    contentHits++
                    addHit(path, lineNo, snippet(matchLine, needle, regex), "content")
                    if (truncated) break
                }
            }
            if (pathHit && contentHits == 0 && !truncated) {
                addHit(path, null, path, "path")
            }
        }
        JSONObject()
            .put("ok", true)
            .put("query", query)
            .put("mode", mode)
            .put("limit", limit)
            .put("builtAt", doc.optLong("builtAt"))
            .put("scannedFiles", scanned)
            .put("hitCount", hits.length())
            .put("truncated", truncated || longLineSkipped)
            .put("hits", hits)
    }

    // ---- 扫描 ----

    private data class Entry(val path: String, val size: Long, val mtimeMs: Long, val text: String)

    private data class Meta(val path: String, val size: Long, val mtimeMs: Long)

    private data class Stats(
        val dirs: Int,
        val scannedFiles: Int,
        val indexedFiles: Int,
        val bytesIndexed: Long,
        val skippedFiles: Int,
        val skippedBytes: Long,
        val filteredFiles: Int,
        val truncated: Boolean,
        val maxDepthReached: Int,
        val fingerprint: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("dirs", dirs)
            .put("scannedFiles", scannedFiles)
            .put("indexedFiles", indexedFiles)
            .put("bytesIndexed", bytesIndexed)
            .put("skippedFiles", skippedFiles)
            .put("skippedBytes", skippedBytes)
            .put("filteredFiles", filteredFiles)
            .put("truncated", truncated)
            .put("maxDepthReached", maxDepthReached)
            .put("fingerprint", fingerprint)

        companion object {
            fun fromJson(o: JSONObject?): Stats {
                val src = o ?: JSONObject()
                return Stats(
                    src.optInt("dirs"), src.optInt("scannedFiles"), src.optInt("indexedFiles"),
                    src.optLong("bytesIndexed"), src.optInt("skippedFiles"), src.optLong("skippedBytes"),
                    src.optInt("filteredFiles"), src.optBoolean("truncated"),
                    src.optInt("maxDepthReached"), src.optString("fingerprint"),
                )
            }
        }
    }

    private class ScanResult(val entries: List<Entry>, val stats: Stats)

    /** collectText=false 时只算元数据指纹，用于 status 的轻量过期判定。 */
    private fun scan(root: File, limits: Limits, collectText: Boolean): ScanResult {
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.addLast(root to 0)
        val visited = HashSet<String>()
        val entries = ArrayList<Entry>()
        val eligible = ArrayList<Meta>()
        var dirs = 0
        var scanned = 0
        var indexed = 0
        var bytesIndexed = 0L
        var skipped = 0
        var skippedBytes = 0L
        var filtered = 0
        var truncated = false
        var maxDepth = 0

        while (queue.isNotEmpty()) {
            val (dir, depth) = queue.removeFirst()
            if (depth > limits.maxDepth) { truncated = true; continue }
            val canonical = canonicalOrNull(dir) ?: continue
            if (!visited.add(canonical.path)) continue
            if (dirs >= HARD_MAX_DIRS) { truncated = true; break }
            dirs++
            maxDepth = maxOf(maxDepth, depth)
            val children = canonical.listFiles() ?: continue
            for (child in children.sortedBy { it.name }) {
                val cc = canonicalOrNull(child) ?: continue
                if (!isInside(cc, root)) continue
                if (cc.isDirectory) {
                    if (child.name in SKIP_DIRS) continue
                    if (depth + 1 > limits.maxDepth) { truncated = true; continue }
                    queue.addLast(cc to (depth + 1))
                    continue
                }
                if (!cc.isFile) continue
                scanned++
                val size = cc.length()
                if (size > HARD_MAX_FILE_BYTES) {
                    skipped++; skippedBytes += size
                    continue
                }
                val name = child.name
                if (skipFile(name) || (limits.extensions != null && extensionOf(name) !in limits.extensions)) {
                    filtered++
                    continue
                }
                val rel = relative(root, cc)
                val meta = Meta(rel, size, cc.lastModified())
                if (eligible.size >= HARD_MAX_META_FILES) { truncated = true; continue }
                eligible.add(meta)
                if (!collectText || indexed >= limits.maxFiles || bytesIndexed + size > limits.maxTotalBytes) {
                    if (collectText) truncated = true
                    continue
                }
                val text = readText(cc, limits.maxFileBytes)
                if (text == null) {
                    skipped++
                    continue
                }
                entries.add(Entry(rel, size, meta.mtimeMs, text))
                indexed++
                bytesIndexed += text.toByteArray(Charsets.UTF_8).size.toLong()
            }
        }
        val stats = Stats(
            dirs, scanned, indexed, bytesIndexed, skipped, skippedBytes, filtered,
            truncated, maxDepth, fingerprint(eligible),
        )
        return ScanResult(entries, stats)
    }

    private fun readText(file: File, maxBytes: Int): String? {
        // 原来先 readBytes() 读满整文件（上限 2MB）再 copyOf(maxBytes) 丢弃尾部；
        // 改为最多只读 maxBytes 字节。参与 NUL 检测与 UTF-8 解码的字节完全相同，
        // 索引文本、跳过二进制的判定与统计口径不变，只是不再为丢弃的部分做 IO/拷贝。
        val buffer = ByteArray(minOf(maxBytes, 16 * 1024))
        val out = java.io.ByteArrayOutputStream()
        try {
            FileInputStream(file).use { input ->
                while (out.size() < maxBytes) {
                    val n = input.read(buffer, 0, minOf(buffer.size, maxBytes - out.size()))
                    if (n < 0) break
                    out.write(buffer, 0, n)
                }
            }
        } catch (e: Exception) {
            return null
        }
        val slice = out.toByteArray()
        if (slice.any { it == 0.toByte() }) return null // 二进制，不建文本索引
        return String(slice, Charsets.UTF_8)
    }

    private fun fingerprint(list: List<Meta>): String {
        // FNV-1a 64：用等价的十进制补码写法，避免 Kotlin 对超出 Long 范围的十六进制字面量报错。
        var h = -3_750_763_034_362_895_579L
        for (m in list.sortedBy { it.path }) {
            val s = "${m.path}\u0000${m.size}\u0000${m.mtimeMs}\u0001"
            for (b in s.toByteArray(Charsets.UTF_8)) {
                h = (h xor (b.toLong() and 0xffL)) * 1_099_511_628_211L
            }
        }
        return java.lang.Long.toHexString(h)
    }

    // ---- 匹配 / 片段 ----

    private fun matches(text: String, needle: String, regex: Pattern?): Boolean =
        if (regex != null) regex.matcher(text).find()
        else text.lowercase(Locale.ROOT).contains(needle)

    private fun snippet(line: String, needle: String, regex: Pattern?): String {
        val start: Int
        val end: Int
        if (regex != null) {
            val m = regex.matcher(line)
            if (m.find()) {
                start = m.start(); end = m.end()
            } else {
                start = 0; end = minOf(line.length, 80)
            }
        } else {
            val at = line.lowercase(Locale.ROOT).indexOf(needle)
            if (at >= 0) {
                start = at; end = at + needle.length
            } else {
                start = 0; end = minOf(line.length, 80)
            }
        }
        val from = maxOf(0, start - 60)
        val to = minOf(line.length, end + 120)
        val prefix = if (from > 0) "…" else ""
        val suffix = if (to < line.length) "…" else ""
        return (prefix + line.substring(from, to) + suffix).take(MAX_SNIPPET_CHARS)
    }

    // ---- limits / 工具 ----

    private data class Limits(
        val maxFiles: Int,
        val maxDepth: Int,
        val maxFileBytes: Int,
        val maxTotalBytes: Int,
        val extensions: Set<String>?,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("maxFiles", maxFiles)
            .put("maxDepth", maxDepth)
            .put("maxFileBytes", maxFileBytes)
            .put("maxTotalBytes", maxTotalBytes)
            .put("extensions", extensions?.sorted()?.joinToString(",") ?: JSONObject.NULL)

        companion object {
            fun fromArgs(args: JSONObject): Limits {
                fun int(key: String, def: Int, min: Int, max: Int): Int =
                    args.optInt(key, def).coerceIn(min, max)
                return Limits(
                    int("maxFiles", DEFAULT_MAX_FILES, 1, HARD_MAX_FILES),
                    int("maxDepth", DEFAULT_MAX_DEPTH, 0, HARD_MAX_DEPTH),
                    int("maxFileBytes", DEFAULT_MAX_FILE_BYTES, 1_024, HARD_MAX_FILE_BYTES),
                    int("maxTotalBytes", DEFAULT_MAX_TOTAL_BYTES, 4_096, HARD_MAX_TOTAL_BYTES),
                    parseExtensions(args.optString("extensions", "")),
                )
            }

            fun fromJson(o: JSONObject?): Limits {
                val src = o ?: JSONObject()
                return Limits(
                    src.optInt("maxFiles", DEFAULT_MAX_FILES).coerceIn(1, HARD_MAX_FILES),
                    src.optInt("maxDepth", DEFAULT_MAX_DEPTH).coerceIn(0, HARD_MAX_DEPTH),
                    src.optInt("maxFileBytes", DEFAULT_MAX_FILE_BYTES).coerceIn(1_024, HARD_MAX_FILE_BYTES),
                    src.optInt("maxTotalBytes", DEFAULT_MAX_TOTAL_BYTES).coerceIn(4_096, HARD_MAX_TOTAL_BYTES),
                    parseExtensions(src.optString("extensions", "")),
                )
            }

            private fun parseExtensions(raw: String): Set<String>? {
                val set = raw.split(',')
                    .map { it.trim().lowercase(Locale.ROOT).removePrefix(".") }
                    .filter { it.isNotEmpty() && EXT_NAME.matches(it) }
                    .toSet()
                return set.takeIf { it.isNotEmpty() }
            }
        }
    }

    private fun indexFile(root: File): File = File(File(File(root, VCS_DIR), "index"), "index.json")

    private fun ensureIndexDir(root: File) {
        val dir = File(File(root, VCS_DIR), "index")
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IndexException("INDEX_IO", "无法创建索引目录: ${dir.absolutePath}")
        }
    }

    private fun readIndex(file: File): JSONObject = try {
        val doc = JSONObject(file.readText())
        if (doc.optInt("version", -1) != FORMAT_VERSION) {
            throw IndexException("INDEX_VERSION", "不支持的索引版本 ${doc.optInt("version")}")
        }
        doc
    } catch (e: IndexException) {
        throw e
    } catch (e: Exception) {
        throw IndexException("INDEX_CORRUPT", "索引损坏: ${e.message ?: e.javaClass.simpleName}")
    }

    private fun canonicalOrNull(file: File): File? = try { file.canonicalFile } catch (e: Exception) { null }

    private fun isInside(target: File, root: File): Boolean {
        val base = root.path.trimEnd(File.separatorChar)
        val path = target.path.trimEnd(File.separatorChar)
        return path == base || path.startsWith(base + File.separator)
    }

    private fun relative(root: File, file: File): String = runCatching {
        root.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
    }.getOrDefault(file.name)

    private fun extensionOf(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot < 0 || dot == name.length - 1) "" else name.substring(dot + 1).lowercase(Locale.ROOT)
    }

    private fun skipFile(name: String): Boolean = extensionOf(name) in SKIP_EXT

    private fun writeTextAtomic(target: File, text: String) {
        val tmp = File(target.parentFile, "${target.name}.tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { it.write(text.toByteArray(Charsets.UTF_8)) }
            if (target.exists() && !target.delete()) {
                throw IndexException("INDEX_IO", "无法覆盖索引: ${target.absolutePath}")
            }
            if (!tmp.renameTo(target)) throw IndexException("INDEX_IO", "写入索引失败: ${target.absolutePath}")
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private const val VCS_DIR = ".dsh-vcs"
        private const val FORMAT_VERSION = 1
        private const val DEFAULT_MAX_FILES = 1_500
        private const val DEFAULT_MAX_DEPTH = 10
        private const val DEFAULT_MAX_FILE_BYTES = 128 * 1024
        private const val DEFAULT_MAX_TOTAL_BYTES = 8 * 1024 * 1024
        private const val HARD_MAX_FILES = 3_000
        private const val HARD_MAX_DEPTH = 16
        private const val HARD_MAX_FILE_BYTES = 2 * 1024 * 1024
        private const val HARD_MAX_TOTAL_BYTES = 12 * 1024 * 1024
        private const val HARD_MAX_DIRS = 4_000
        private const val HARD_MAX_META_FILES = 4_000
        private const val MAX_QUERY_CHARS = 512
        private const val DEFAULT_HITS = 50
        private const val MAX_HITS = 100
        private const val MAX_OUTPUT_BYTES = 256 * 1024
        private const val MAX_SNIPPET_CHARS = 1_000
        private const val MAX_MATCH_LINE_CHARS = 8_192
        private val EXT_NAME = Regex("[a-z0-9+_-]{1,16}")
        private val SKIP_DIRS = setOf(
            VCS_DIR, ".git", ".svn", ".hg", ".bzr", ".jj", ".sl",
            "node_modules", "build", ".gradle", ".idea", ".DS_Store",
        )
        private val SKIP_EXT = setOf(
            "zip", "apk", "jar", "aar", "tar", "gz", "tgz", "bz2", "xz", "7z", "rar", "zst",
            "db", "sqlite", "sqlite3", "so", "o", "a", "class", "dex", "pyc", "wasm", "bin",
            "png", "jpg", "jpeg", "gif", "webp", "bmp", "ico", "pdf",
            "mp3", "mp4", "mkv", "avi", "mov",
        )
    }
}
