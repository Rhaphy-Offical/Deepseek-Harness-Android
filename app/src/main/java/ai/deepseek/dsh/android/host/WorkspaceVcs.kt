package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** VCS 层的结构化失败；由 DeviceTypertBridge 统一转成 {ok:false,error:{code,message}}。 */
class VcsException(val code: String, message: String) : Exception(message)

/**
 * SAF 工作区内的轻量版本控制（不依赖 git、不触碰工作区外的任何路径）。
 *
 * 存储布局（全部在 `<workspace>/.dsh-vcs/` 内）：
 * ```
 * .dsh-vcs/config.json                格式版本、创建时间、哈希算法、limits
 * .dsh-vcs/commits/<id>.json          提交元数据：message/parent/files/stats
 * .dsh-vcs/objects/<sha[0..2]>/<sha>  内容寻址的 SHA-256 原始文件快照
 * .dsh-vcs/index/index.json           WorkspaceIndex 的索引（由 index.build 写）
 * ```
 *
 * 设计约定：
 *  - commit 是全量快照（每次都重新扫描并写入内容寻址 blob），不伪造增量；
 *  - diff/status 对纳入扫描范围的每个文件计算真实 SHA-256，而不是仅凭 mtime 猜测；
 *  - restore 从 blob 读回并重新校验 SHA-256，哈希不符立即失败；
 *  - 整库排除 `.dsh-vcs` 与常见的 VCS 缓存目录，避免自递归；
 *  - 所有外部路径参数都经 canonical 边界校验，软链接无法越出工作区，也不允许写穿软链接。
 *
 * 本类不注册路由：由 DeviceTypertBridge 的 vcs.* RPC 调用。
 */
class WorkspaceVcs(private val rootProvider: () -> File) {

    private val lock = Any()

    /** 创建仓库；已初始化时幂等返回，配置损坏时明确失败，绝不覆盖已有数据。 */
    fun init(): JSONObject = synchronized(lock) {
        val root = rootProvider()
        val dir = vcsDir(root)
        val configFile = File(dir, "config.json")
        if (configFile.isFile) {
            val cfg = parseObject(configFile, "VCS_CORRUPT")
            val version = cfg.optInt("version", -1)
            if (version != FORMAT_VERSION) {
                throw VcsException(
                    "VCS_VERSION",
                    "不支持的 VCS 格式版本 $version（期望 $FORMAT_VERSION），请人工处理 .dsh-vcs",
                )
            }
            // 原来 headId() 与 commitCount 各调用一次 loadCommits()，把同一个 commits
            // 目录里的全部 JSON 解析两遍；同一把锁内读一次即可，返回值逐字段不变。
            val commits = loadCommits(root)
            return@synchronized JSONObject().put("ok", true).put("initialized", true)
                .put("created", false).put("vcsDir", VCS_DIR)
                .put("hash", cfg.optString("hash", "SHA-256"))
                .put("head", commits.lastOrNull()?.optString("id") ?: JSONObject.NULL)
                .put("commitCount", commits.size)
        }
        if (dir.exists() && !dir.isDirectory) {
            throw VcsException("VCS_CORRUPT", ".dsh-vcs 已存在但不是目录: ${dir.absolutePath}")
        }
        listOf(dir, File(dir, "commits"), File(dir, "objects"), File(dir, "index")).forEach { d ->
            if (!d.isDirectory && !d.mkdirs() && !d.isDirectory) {
                throw VcsException("INIT_FAILED", "无法创建目录: ${d.absolutePath}")
            }
        }
        val cfg = JSONObject()
            .put("version", FORMAT_VERSION)
            .put("createdAt", System.currentTimeMillis())
            .put("workspace", root.absolutePath)
            .put("hash", "SHA-256")
            .put("layout", "commits/<id>.json + objects/<sha>/<sha>")
            .put("limits", JSONObject()
                .put("maxFiles", MAX_FILES)
                .put("maxDepth", MAX_DEPTH)
                .put("maxFileBytes", MAX_FILE_BYTES)
                .put("maxCommitBytes", MAX_TOTAL_BYTES))
        writeTextAtomic(configFile, cfg.toString())
        JSONObject().put("ok", true).put("initialized", true).put("created", true)
            .put("vcsDir", VCS_DIR).put("head", JSONObject.NULL).put("commitCount", 0)
    }

    /** 当前工作区相对 HEAD 的差异摘要；未初始化时返回 initialized=false 而不是伪造 head。 */
    fun status(): JSONObject = synchronized(lock) {
        val root = rootProvider()
        if (!isInitialized(root)) {
            return@synchronized JSONObject().put("ok", true).put("initialized", false)
                .put("message", "尚未初始化，先调用 vcs.init")
        }
        // computeDiff 内部也要读 commits；复用同一份快照，不再重复解析整个提交目录。
        val commits = loadCommits(root)
        val diff = computeDiff(root, MAX_DIFF_ITEMS, commits)
        JSONObject()
            .put("ok", true)
            .put("initialized", true)
            .put("vcsDir", VCS_DIR)
            .put("head", diff.opt("head"))
            .put("commitCount", commits.size)
            .put("changes", diff.opt("changes"))
            .put("items", diff.opt("items"))
            .put("scannedDirs", diff.optInt("scannedDirs"))
            .put("scannedFiles", diff.optInt("scannedFiles"))
            .put("scannedBytes", diff.optLong("scannedBytes"))
            .put("skippedFiles", diff.optInt("skippedFiles"))
            .put("truncated", diff.optBoolean("truncated"))
    }

    /** 保存一次全量快照；message 必填，幂等性由调用方决定（每次调用都会产生新提交）。 */
    fun commit(args: JSONObject): JSONObject = synchronized(lock) {
        val root = rootProvider()
        requireInitialized(root)
        val message = firstNonBlank(args, "message", "msg", "text")
        if (message.length > MAX_MESSAGE_CHARS) {
            throw VcsException("INVALID_ARGUMENT", "提交信息超过 $MAX_MESSAGE_CHARS 字符")
        }
        if (message.contains('\u0000')) throw VcsException("INVALID_ARGUMENT", "提交信息含非法字符")
        val commits = loadCommits(root)
        if (commits.size >= MAX_COMMITS) {
            throw VcsException("VCS_LIMIT", "提交数已达上限 $MAX_COMMITS，请先人工清理 .dsh-vcs/commits")
        }
        val parent = commits.lastOrNull()?.optString("id")
        val id = newCommitId(root)
        val scanned = scan(root) { entry, file -> storeBlob(root, entry, file) }

        val files = JSONArray()
        scanned.files.forEach { f ->
            files.put(JSONObject()
                .put("path", f.path)
                .put("size", f.size)
                .put("mtimeMs", f.mtimeMs)
                .put("sha256", f.sha256))
        }
        val manifest = JSONObject()
            .put("id", id)
            .put("message", message)
            .put("createdAt", System.currentTimeMillis())
            .put("parent", parent ?: JSONObject.NULL)
            .put("files", files)
            .put("stats", JSONObject()
                .put("files", scanned.files.size)
                .put("bytes", scanned.stats.bytes)
                .put("skippedFiles", scanned.stats.skippedFiles)
                .put("skippedBytes", scanned.stats.skippedBytes)
                .put("truncated", scanned.stats.truncated))
        writeTextAtomic(File(File(vcsDir(root), "commits"), "$id.json"), manifest.toString())

        JSONObject()
            .put("ok", true)
            .put("id", id)
            .put("shortId", id.take(8))
            .put("message", message)
            .put("parent", parent ?: JSONObject.NULL)
            .put("files", scanned.files.size)
            .put("bytes", scanned.stats.bytes)
            .put("skippedFiles", scanned.stats.skippedFiles)
            .put("truncated", scanned.stats.truncated)
    }

    /** 工作区与 HEAD 的真实内容差异（逐文件 SHA-256）。 */
    fun diff(): JSONObject = synchronized(lock) {
        val root = rootProvider()
        requireInitialized(root)
        computeDiff(root, MAX_DIFF_ITEMS)
    }

    /** 提交历史，最新在前；不返回完整文件清单，避免输出爆炸。 */
    fun log(limit: Int): JSONObject = synchronized(lock) {
        val root = rootProvider()
        requireInitialized(root)
        val all = loadCommits(root)
        val take = limit.coerceIn(1, MAX_LOG_LIMIT)
        val selected = all.takeLast(take).asReversed()
        val items = JSONArray()
        selected.forEach { c ->
            val stats = c.optJSONObject("stats")
            items.put(JSONObject()
                .put("id", c.optString("id"))
                .put("shortId", c.optString("id").take(8))
                .put("message", c.optString("message"))
                .put("createdAt", c.optLong("createdAt"))
                .put("parent", c.opt("parent") ?: JSONObject.NULL)
                .put("files", stats?.optInt("files", 0) ?: 0)
                .put("bytes", stats?.optLong("bytes", 0L) ?: 0L))
        }
        JSONObject().put("ok", true).put("commitCount", all.size)
            .put("limit", take).put("truncated", all.size > take).put("commits", items)
    }

    /**
     * 回滚。`target` 可以是提交 ID / ID 前缀 / HEAD / HEAD~N，也可以是相对路径；
     * `file` 给出时只恢复单个文件（此时 target 可省略或为提交引用）。
     *
     * 整库恢复只覆盖目标提交中的文件，并删除 HEAD 中有、目标提交中没有的文件；
     * 绝不删除工作区里从未被跟踪过的用户文件，也绝不触碰 `.dsh-vcs`。
     */
    fun restore(targetArg: String, fileArg: String?): JSONObject = synchronized(lock) {
        val root = rootProvider()
        requireInitialized(root)
        val commits = loadCommits(root)
        if (commits.isEmpty()) throw VcsException("NO_COMMITS", "没有任何提交，无法回滚")

        var ref = targetArg.trim()
        var file = fileArg?.trim()?.takeIf { it.isNotEmpty() }
        if (file == null && ref.isNotEmpty() && resolveCommit(commits, ref) == null) {
            // 位置参数不是提交引用时按文件路径理解，来源取 HEAD。
            file = ref
            ref = "HEAD"
        }
        if (ref.isEmpty()) ref = "HEAD"
        val commit = resolveCommit(commits, ref)
            ?: throw VcsException("COMMIT_NOT_FOUND", "找不到提交引用: $ref")
        val entries = entriesOf(commit)
        val commitId = commit.optString("id")

        if (file != null) {
            val rel = normalizeRel(root, file)
            val entry = entries.firstOrNull { it.path == rel }
                ?: throw VcsException("FILE_NOT_IN_COMMIT", "$rel 不在提交 $commitId 中")
            restoreOne(root, entry)
            return@synchronized JSONObject().put("ok", true).put("commit", commitId)
                .put("restored", JSONArray().put(JSONObject()
                    .put("path", rel).put("bytes", entry.size).put("sha256", entry.sha256)))
                .put("files", 1).put("deleted", JSONArray())
        }

        val restored = JSONArray()
        for (entry in entries) {
            restoreOne(root, entry)
            restored.put(JSONObject()
                .put("path", entry.path).put("bytes", entry.size).put("sha256", entry.sha256))
        }
        val headPaths = entriesOf(commits.last()).map { it.path }.toSet()
        val targetPaths = entries.map { it.path }.toSet()
        val deleted = JSONArray()
        for (path in headPaths - targetPaths) {
            val f = runCatching { resolveInside(root, path) }.getOrNull() ?: continue
            if (isInside(vcsDir(root), f)) continue
            if (!f.isFile) continue
            if (!f.delete()) throw VcsException("DELETE_FAILED", "回滚时无法删除: ${f.absolutePath}")
            deleted.put(path)
        }
        JSONObject().put("ok", true).put("commit", commitId)
            .put("restored", restored).put("files", entries.size).put("deleted", deleted)
    }

    // ---- 差异计算 ----

    private fun computeDiff(
        root: File,
        maxItems: Int,
        commits: List<JSONObject> = loadCommits(root),
    ): JSONObject {
        val head = commits.lastOrNull()
        val headFiles = if (head == null) emptyMap() else entriesOf(head).associateBy { it.path }
        val scanned = scan(root)
        val scannedPaths = scanned.files.map { it.path }.toHashSet()
        val items = JSONArray()
        var added = 0
        var modified = 0
        var deleted = 0

        fun add(status: String, path: String, size: Long?, oldSha: String?, newSha: String?) {
            if (items.length() >= maxItems) return
            val item = JSONObject().put("status", status).put("path", path)
            if (size != null) item.put("size", size)
            if (oldSha != null) item.put("oldSha256", oldSha)
            if (newSha != null) item.put("sha256", newSha)
            items.put(item)
        }

        for (f in scanned.files) {
            val old = headFiles[f.path]
            when {
                old == null -> { added++; add("added", f.path, f.size, null, f.sha256) }
                old.sha256 != f.sha256 -> {
                    modified++
                    add("modified", f.path, f.size, old.sha256, f.sha256)
                }
            }
        }
        var hadSkipped = false
        for ((path, old) in headFiles) {
            if (path in scannedPaths) continue
            // 仍在磁盘上但被扫描上限/类型规则跳过：如实标为 skipped，不谎报删除。
            val disk = runCatching { resolveInside(root, path) }.getOrNull()
            if (disk != null && disk.isFile) {
                hadSkipped = true
                add("skipped", path, old.size, old.sha256, null)
            } else {
                deleted++
                add("deleted", path, old.size, old.sha256, null)
            }
        }
        return JSONObject()
            .put("head", head?.optString("id") ?: JSONObject.NULL)
            .put("changes", JSONObject()
                .put("added", added).put("modified", modified).put("deleted", deleted))
            .put("items", items)
            .put("scannedDirs", scanned.stats.dirs)
            .put("scannedFiles", scanned.stats.files)
            .put("scannedBytes", scanned.stats.bytes)
            .put("skippedFiles", scanned.stats.skippedFiles)
            .put("skippedBytes", scanned.stats.skippedBytes)
            .put("truncated", scanned.stats.truncated || hadSkipped || items.length() >= maxItems)
    }

    // ---- 扫描 / 哈希 / 存储 ----

    private data class ScannedFile(val path: String, val size: Long, val mtimeMs: Long, val sha256: String)

    private data class ScanStats(
        val dirs: Int, val files: Int, val bytes: Long,
        val skippedFiles: Int, val skippedBytes: Long, val truncated: Boolean,
    )

    private class ScanResult(val files: List<ScannedFile>, val stats: ScanStats)

    /** BFS 扫描工作区；onFile 在算出哈希后同步回调（commit 用它写 blob，避免二次读盘）。 */
    private fun scan(root: File, onFile: ((ScannedFile, File) -> Unit)? = null): ScanResult {
        val queue = ArrayDeque<Pair<File, Int>>()
        queue.addLast(root to 0)
        val visited = HashSet<String>()
        val result = ArrayList<ScannedFile>()
        var dirs = 0
        var files = 0
        var bytes = 0L
        var skipped = 0
        var skippedBytes = 0L
        var truncated = false

        while (queue.isNotEmpty()) {
            val (dir, depth) = queue.removeFirst()
            if (depth > MAX_DEPTH) { truncated = true; continue }
            val canonical = canonicalOrNull(dir) ?: continue
            if (!visited.add(canonical.path)) continue
            if (dirs >= MAX_DIRS) { truncated = true; break }
            dirs++
            val children = canonical.listFiles() ?: continue
            for (child in children.sortedBy { it.name }) {
                if (truncated && files >= MAX_FILES) break
                val cc = canonicalOrNull(child) ?: continue
                if (!isInside(cc, root)) continue
                if (cc.isDirectory) {
                    if (skipDir(child.name)) continue
                    if (depth + 1 > MAX_DEPTH) { truncated = true; continue }
                    queue.addLast(cc to (depth + 1))
                } else if (cc.isFile) {
                    val size = cc.length()
                    if (skipFile(child.name) || size > MAX_FILE_BYTES) {
                        skipped++; skippedBytes += size
                        continue
                    }
                    if (files >= MAX_FILES || bytes + size > MAX_TOTAL_BYTES) {
                        skipped++; skippedBytes += size; truncated = true
                        continue
                    }
                    val hash = sha256(cc)
                    val entry = ScannedFile(relative(root, cc), size, cc.lastModified(), hash)
                    result.add(entry)
                    files++
                    bytes += size
                    onFile?.invoke(entry, cc)
                }
            }
        }
        return ScanResult(result, ScanStats(dirs, files, bytes, skipped, skippedBytes, truncated))
    }

    private fun storeBlob(root: File, entry: ScannedFile, file: File) {
        val blob = blobFile(root, entry.sha256)
        if (blob.isFile) return
        val bytes = try { file.readBytes() } catch (e: Exception) {
            throw VcsException("READ_FAILED", "读取失败 ${entry.path}: ${e.message ?: e.javaClass.simpleName}")
        }
        if (sha256(bytes) != entry.sha256) {
            throw VcsException("VCS_RACE", "文件在扫描期间发生变化: ${entry.path}")
        }
        val parent = blob.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw VcsException("WRITE_FAILED", "无法创建 blob 目录: ${parent.absolutePath}")
        }
        writeBytesAtomic(blob, bytes)
    }

    private fun restoreOne(root: File, entry: ScannedFile) {
        val target = resolveInside(root, entry.path)
        if (isInside(vcsDir(root), target)) {
            throw VcsException("PATH_FORBIDDEN", "禁止回滚写入 .dsh-vcs: ${entry.path}")
        }
        if (Files.isSymbolicLink(target.toPath())) {
            throw VcsException("PATH_INVALID", "拒绝写穿软链接: ${entry.path}")
        }
        val blob = blobFile(root, entry.sha256)
        if (!blob.isFile) throw VcsException("VCS_CORRUPT", "快照缺失: ${entry.sha256}")
        val bytes = try { blob.readBytes() } catch (e: Exception) {
            throw VcsException("VCS_CORRUPT", "快照读取失败 ${entry.sha256}: ${e.message ?: e.javaClass.simpleName}")
        }
        if (sha256(bytes) != entry.sha256) {
            throw VcsException("VCS_CORRUPT", "快照哈希不匹配: ${entry.sha256}")
        }
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            throw VcsException("WRITE_FAILED", "无法创建父目录: ${parent.absolutePath}")
        }
        if (target.isDirectory) throw VcsException("IS_DIRECTORY", "目标已经是目录: ${entry.path}")
        try {
            FileOutputStream(target, false).use { it.write(bytes) }
        } catch (e: Exception) {
            throw VcsException("WRITE_FAILED", "回滚写入失败 ${entry.path}: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---- 元数据 / 工具 ----

    private fun isInitialized(root: File): Boolean {
        val cfg = File(File(root, VCS_DIR), "config.json")
        if (!cfg.isFile) return false
        return parseObject(cfg, "VCS_CORRUPT").optInt("version", -1) == FORMAT_VERSION
    }

    private fun requireInitialized(root: File) {
        if (!isInitialized(root)) throw VcsException("VCS_NOT_INITIALIZED", "尚未初始化，先调用 vcs.init")
    }

    private fun loadCommits(root: File): List<JSONObject> {
        val dir = File(vcsDir(root), "commits")
        if (!dir.isDirectory) return emptyList()
        val out = ArrayList<JSONObject>()
        (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".json") }
            .forEach { file ->
                val obj = parseObject(file, "VCS_CORRUPT")
                if (obj.optString("id").isBlank()) {
                    throw VcsException("VCS_CORRUPT", "提交记录缺少 id: ${file.name}")
                }
                out.add(obj)
            }
        return out.sortedWith(compareBy<JSONObject> { it.optLong("createdAt") }.thenBy { it.optString("id") })
    }

    private fun entriesOf(manifest: JSONObject): List<ScannedFile> {
        val arr = manifest.optJSONArray("files")
            ?: throw VcsException("VCS_CORRUPT", "提交 ${manifest.optString("id")} 缺少 files")
        val out = ArrayList<ScannedFile>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i)
                ?: throw VcsException("VCS_CORRUPT", "提交文件项 #$i 不是对象")
            val path = o.optString("path")
            val sha = o.optString("sha256")
            if (path.isBlank() || sha.isBlank()) {
                throw VcsException("VCS_CORRUPT", "提交文件项 #$i 缺少 path/sha256")
            }
            out.add(ScannedFile(path, o.optLong("size"), o.optLong("mtimeMs"), sha))
        }
        return out
    }

    private fun resolveCommit(commits: List<JSONObject>, ref: String): JSONObject? {
        val key = ref.trim()
        if (key.isEmpty()) return null
        if (key.equals("HEAD", ignoreCase = true)) return commits.lastOrNull()
        if (key.startsWith("HEAD~", ignoreCase = true)) {
            val n = key.removePrefix("HEAD~").toIntOrNull() ?: return null
            if (n < 0 || n >= commits.size) return null
            return commits[commits.size - 1 - n]
        }
        if (key.length < 4) return null
        return commits.firstOrNull { c ->
            val id = c.optString("id")
            id.equals(key, ignoreCase = true) || id.startsWith(key, ignoreCase = true) ||
                id.endsWith("-$key", ignoreCase = true)
        }
    }

    private fun newCommitId(root: File): String {
        val fmt = SimpleDateFormat("yyyyMMdd'T'HHmmss", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        val dir = File(vcsDir(root), "commits")
        repeat(8) {
            val id = "${fmt.format(Date())}-${UUID.randomUUID().toString().take(8)}"
            if (!File(dir, "$id.json").exists()) return id
        }
        throw VcsException("ID_COLLISION", "无法生成唯一提交 ID")
    }

    private fun normalizeRel(root: File, raw: String): String {
        if (raw.contains('\u0000')) throw VcsException("PATH_INVALID", "路径含非法字符")
        val candidate = if (raw.startsWith("/") || WINDOWS_DRIVE.matches(raw)) {
            raw
        } else {
            raw.removePrefix("./").trimStart('/')
        }
        return relative(root, resolveInside(root, candidate))
    }

    private fun resolveInside(root: File, raw: String): File {
        if (raw.contains('\u0000')) throw VcsException("PATH_INVALID", "路径含非法字符")
        val candidate = if (raw.startsWith("/") || WINDOWS_DRIVE.matches(raw)) File(raw) else File(root, raw)
        val resolved = canonicalOrNull(candidate)
            ?: throw VcsException("PATH_INVALID", "无法解析路径: $raw")
        if (!isInside(resolved, root)) {
            throw VcsException("PATH_OUTSIDE_WORKSPACE", "路径越出 SAF 工作区: $raw")
        }
        return resolved
    }

    private fun vcsDir(root: File): File = File(root, VCS_DIR)

    private fun blobFile(root: File, sha256: String): File =
        File(File(File(root, VCS_DIR), "objects"), "${sha256.take(2)}/$sha256")

    private fun canonicalOrNull(file: File): File? = try { file.canonicalFile } catch (e: Exception) { null }

    private fun isInside(target: File, root: File): Boolean {
        val base = root.path.trimEnd(File.separatorChar)
        val path = target.path.trimEnd(File.separatorChar)
        return path == base || path.startsWith(base + File.separator)
    }

    private fun relative(root: File, file: File): String = runCatching {
        root.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
    }.getOrDefault(file.name)

    private fun skipDir(name: String): Boolean = name in SKIP_DIRS

    private fun skipFile(name: String): Boolean {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return false
        return name.substring(dot + 1).lowercase(Locale.ROOT) in SKIP_EXT
    }

    private fun sha256(file: File): String = try {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        hex(digest.digest())
    } catch (e: Exception) {
        throw VcsException("READ_FAILED", "哈希计算失败 ${file.name}: ${e.message ?: e.javaClass.simpleName}")
    }

    private fun sha256(bytes: ByteArray): String = hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String = buildString(bytes.size * 2) {
        val digits = "0123456789abcdef"
        for (b in bytes) {
            val v = b.toInt() and 0xff
            append(digits[v ushr 4]).append(digits[v and 0x0f])
        }
    }

    private fun parseObject(file: File, code: String): JSONObject = try {
        JSONObject(file.readText())
    } catch (e: Exception) {
        throw VcsException(code, "元数据损坏 ${file.name}: ${e.message ?: e.javaClass.simpleName}")
    }

    private fun firstNonBlank(args: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val v = args.optString(key, "").trim()
            if (v.isNotEmpty()) return v
        }
        throw VcsException("INVALID_ARGUMENT", "缺少参数: ${keys.joinToString("/")}")
    }

    private fun writeTextAtomic(target: File, text: String) =
        writeBytesAtomic(target, text.toByteArray(Charsets.UTF_8))

    private fun writeBytesAtomic(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { it.write(bytes) }
            if (target.exists() && !target.delete()) {
                throw VcsException("WRITE_FAILED", "无法覆盖: ${target.absolutePath}")
            }
            if (!tmp.renameTo(target)) throw VcsException("WRITE_FAILED", "写入失败: ${target.absolutePath}")
        } finally {
            tmp.delete()
        }
    }

    companion object {
        private const val VCS_DIR = ".dsh-vcs"
        private const val FORMAT_VERSION = 1
        private const val MAX_DEPTH = 12
        private const val MAX_DIRS = 2_000
        private const val MAX_FILES = 1_500
        private const val MAX_FILE_BYTES = 2 * 1024 * 1024
        private const val MAX_TOTAL_BYTES = 32L * 1024 * 1024
        private const val MAX_MESSAGE_CHARS = 2_000
        private const val MAX_COMMITS = 500
        private const val MAX_DIFF_ITEMS = 200
        private const val MAX_LOG_LIMIT = 100
        private val WINDOWS_DRIVE = Regex("^[A-Za-z]:[\\\\/].*")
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
