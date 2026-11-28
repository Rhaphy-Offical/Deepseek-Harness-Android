package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.net.URL
import java.util.Arrays
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipInputStream

/**
 * 下载 DSH 插件预编译产物并打成 webworker-runtime 可加载的 gzip + ustar VFS overlay。
 *
 * 产物形状依据 `webworker-runtime/src/storage/tar.ts`（`writeOctal` / `splitName` / 校验和）、
 * `storage/image-gzip.ts`（gzip magic 1f 8b）与 `webworker-packer/src/pack.ts` 的
 * `compressImage(packTar(files))`。镜像内路径依据 `storage/memory.ts::loadVfsImage`：
 * 包文件位于 `<root>/node_modules/<name>/<file>`，故默认 overlay 条目为
 * `node_modules/<name>/<file>`。
 *
 * 注意：该运行时当前的 `loadVfsOverlay` 只放行首段为 `home` / `workspace` 的条目
 * （`image-layout.ts::IMAGE_OVERLAY_DIRECTORIES`），会把默认前缀的条目判为非法。
 * 若部署的 worker 未放宽该白名单，把 [vfsPrefix] 设为 `"home"` 即可得到
 * `home/node_modules/<name>/<file>`，由宿主另行把该目录接入模块解析。
 *
 * 私有目录文件不经过 aapt，故运行时产物直接使用 `.tar.gz` 后缀。
 */
class PluginOverlayStore(private val context: Context) {

    /**
     * overlay 条目在 VFS 内的顶层前缀。空串表示 `node_modules/<name>/<file>`；
     * 设为 `home` 表示 `home/node_modules/<name>/<file>`。
     */
    @Volatile
    var vfsPrefix: String = ""

    private val rootDir: File get() = File(context.filesDir, "plugin-overlays")
    private val registryFile: File get() = File(rootDir, "registry.json")
    private val lock = Any()

    /**
     * 下载并安装一个插件 overlay。成功返回 `{id,name,message}` JSON 文本；
     * 任何失败返回中文错误文本，不向调用方抛异常。
     */
    fun installFromUrl(url: String, name: String? = null): String = try {
        val connection = openConnection(url)
        val downloaded = connection.inputStream.use { readWithLimit(it, MAX_DOWNLOAD_BYTES, "下载内容") }
        connection.disconnect()

        val format = detectFormat(downloaded, url)
        val limits = Limits()
        val archive = if (format == "zip") extractZip(downloaded, limits) else extractTarGz(downloaded, limits)
        val files = stripPackageRoot(archive)
        if (files.isEmpty()) fail("压缩包中没有可打包的 package.json / lib/*.js / dist/*.js / client.js")

        val vfsName = resolvePackageName(files, name, url)
        val displayName = name?.trim().takeUnless { it.isNullOrBlank() } ?: vfsName
        val id = idOf(displayName, url)
        val prefix = vfsPrefixOf()

        val overlayEntries = LinkedHashMap<String, ByteArray>()
        for ((path, bytes) in files.toSortedMap()) {
            val entryName = "$prefix$NODE_MODULES/$vfsName/$path"
            if (entryName.toByteArray(Charsets.UTF_8).size > 255) {
                fail("VFS 路径过长，无法写入 ustar：$entryName")
            }
            overlayEntries[entryName] = if (path.endsWith(".js")) guardWorkerWebServerRoutes(bytes) else bytes
        }
        val overlay = buildOverlay(overlayEntries)

        synchronized(lock) {
            rootDir.mkdirs()
            val targetDir = File(rootDir, id)
            val tempDir = File(rootDir, "$id.tmp-${UUID.randomUUID().toString().take(8)}")
            if (tempDir.exists()) deleteRecursively(tempDir)
            if (!tempDir.mkdirs()) fail("无法创建临时目录：${tempDir.absolutePath}")
            val overlayFile = File(tempDir, OVERLAY_FILE_NAME)
            overlayFile.writeBytes(overlay)
            if (targetDir.exists() && !deleteRecursively(targetDir)) fail("无法清理旧版本 overlay：$id")
            if (!tempDir.renameTo(targetDir)) fail("无法写入 overlay 目录：$id")

            val registry = readRegistry()
            registry.put(id, JSONObject()
                .put("id", id)
                .put("name", vfsName)
                .put("sourceUrl", url)
                .put("path", File(targetDir, OVERLAY_FILE_NAME).absolutePath)
                .put("size", overlay.size.toLong())
                .put("installedAt", System.currentTimeMillis()))
            writeRegistry(registry)
        }

        JSONObject()
            .put("id", id)
            .put("name", vfsName)
            .put("message", "已安装插件 $vfsName（id=$id）：${overlayEntries.size} 个文件，overlay ${overlay.size / 1024} KB")
            .toString(2)
    } catch (t: Throwable) {
        "安装失败：${t.message?.takeUnless { it.isNullOrBlank() } ?: t.javaClass.simpleName}"
    }

    /** `[{id,name,path,size,installedAt}, ...]`，按安装时间升序；缺失文件的条目自动跳过。 */
    fun list(): JSONArray = synchronized(lock) {
        val registry = readRegistry()
        val out = JSONArray()
        val entries = registry.keys().asSequence()
            .mapNotNull { registry.optJSONObject(it) }
            .sortedBy { it.optLong("installedAt") }
        for (entry in entries) {
            val path = entry.optString("path")
            if (path.isBlank() || !File(path).isFile) continue
            out.put(JSONObject()
                .put("id", entry.optString("id"))
                .put("name", entry.optString("name"))
                .put("path", path)
                .put("size", entry.optLong("size"))
                .put("installedAt", entry.optLong("installedAt")))
        }
        out
    }

    /** 供 WebView `connectWorkerHost({ overlays })` 使用的同源 URL；未安装返回 null。 */
    fun overlayUrl(id: String): String? {
        val path = synchronized(lock) { readRegistry().optJSONObject(id)?.optString("path") }
        if (path.isNullOrBlank() || !File(path).isFile) return null
        return "$LOCAL_HOST/api/plugin-overlay?name=${URLEncoder.encode(id, "UTF-8")}"
    }

    /** overlay 原始 gzip 字节；未安装或读取失败返回 null。 */
    fun readOverlay(id: String): ByteArray? {
        val path = synchronized(lock) { readRegistry().optJSONObject(id)?.optString("path") }
        if (path.isNullOrBlank()) return null
        return try {
            val file = File(path)
            if (file.isFile) file.readBytes() else null
        } catch (e: Exception) {
            null
        }
    }

    /** 从注册表与磁盘同时移除；不存在返回 false。 */
    fun remove(id: String): Boolean = synchronized(lock) {
        val registry = readRegistry()
        if (registry.optJSONObject(id) == null) return@synchronized false
        registry.remove(id)
        writeRegistry(registry)
        deleteRecursively(File(rootDir, id))
        true
    }

    /**
     * 恢复中心的「停用全部插件」：清空注册表并删除各 overlay 目录。
     * 返回实际移除的 id；调用方必须把结果如实展示给用户。
     */
    fun clear(): List<String> = synchronized(lock) {
        val registry = readRegistry()
        val ids = registry.keys().asSequence().toList()
        for (id in ids) deleteRecursively(File(rootDir, id))
        writeRegistry(JSONObject())
        ids
    }

    // ---------------------------------------------------------------- 下载 / 解包

    private fun openConnection(initial: String): HttpURLConnection {
        var current = initial
        for (hop in 0 until MAX_REDIRECTS) {
            val url = URL(current)
            if (url.protocol != "http" && url.protocol != "https") fail("仅支持 http/https 下载地址：$current")
            val connection = url.openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.setRequestProperty("User-Agent", "dsh-android-plugin-overlay/1")
            connection.setRequestProperty("Accept-Encoding", "identity")
            val code = connection.responseCode
            if (code in 300..399 && code != HttpURLConnection.HTTP_NOT_MODIFIED) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) fail("下载重定向缺少 Location（HTTP $code）")
                current = URL(url, location).toString()
                continue
            }
            if (code !in 200..299) {
                connection.disconnect()
                fail("下载失败：HTTP $code（$current）")
            }
            return connection
        }
        fail("下载重定向次数超过 $MAX_REDIRECTS 次")
    }

    private fun detectFormat(data: ByteArray, url: String): String {
        if (data.size >= 4 && data[0] == 'P'.code.toByte() && data[1] == 'K'.code.toByte()
            && (data[2] == 3.toByte() || data[2] == 5.toByte())
            && (data[3] == 4.toByte() || data[3] == 6.toByte())) return "zip"
        if (data.size >= 2 && data[0] == 0x1f.toByte() && data[1] == 0x8b.toByte()) return "tar.gz"
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        return when {
            path.endsWith(".zip") -> "zip"
            path.endsWith(".tar.gz") || path.endsWith(".tgz") -> "tar.gz"
            else -> fail("无法识别压缩包格式：需要 .zip / .tar.gz / .tgz，或 zip / gzip 文件头")
        }
    }

    private fun extractZip(data: ByteArray, limits: Limits): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(data)).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val path = normalizeEntryPath(entry.name)
                if (path != null && keepFile(path)) {
                    val out = ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    var count: Int
                    while (zip.read(buffer).also { count = it } >= 0) {
                        limits.scan(count.toLong())
                        out.write(buffer, 0, count)
                    }
                    addFile(files, path, out.toByteArray(), limits)
                } else {
                    zip.closeEntry()
                }
                entry = zip.nextEntry
            }
        }
        return files
    }

    private fun extractTarGz(data: ByteArray, limits: Limits): Map<String, ByteArray> {
        val files = LinkedHashMap<String, ByteArray>()
        GZIPInputStream(ByteArrayInputStream(data)).use { input ->
            val bounded = BoundedInput(input, limits)
            val header = ByteArray(TAR_BLOCK)
            while (true) {
                bounded.readFully(header)
                if (header.all { it == 0.toByte() }) break
                val shortName = readField(header, 0, 100)
                val prefix = readField(header, 345, 155)
                val rawName = if (prefix.isEmpty()) shortName else "$prefix/$shortName"
                val size = readOctal(header, 124, 12)
                if (size > Int.MAX_VALUE) fail("tar 条目过大：$rawName")
                val type = header[156].toInt()
                val path = normalizeEntryPath(rawName)
                val keep = (type == 0 || type == '0'.code) && path != null && keepFile(path)
                if (keep) {
                    if (size > MAX_EXTRACTED_BYTES) fail("单个插件文件超过 ${MAX_EXTRACTED_BYTES / 1024 / 1024}MB：$rawName")
                    addFile(files, path!!, bounded.readBytes(size.toInt()), limits)
                } else {
                    bounded.skip(size)
                }
                val padding = (TAR_BLOCK - (size % TAR_BLOCK).toInt()) % TAR_BLOCK
                if (padding > 0) bounded.skip(padding.toLong())
            }
        }
        return files
    }

    /** GitHub 源码 zip / npm tarball 常带一层顶层目录，例如 `repo-main/` 或 `package/`。 */
    private fun stripPackageRoot(files: Map<String, ByteArray>): Map<String, ByteArray> {
        if (files.containsKey("package.json")) return files
        val heads = files.keys.mapNotNull { path ->
            val head = path.substringBefore('/')
            if (head != path && files.containsKey("$head/package.json")) head else null
        }.distinct()
        if (heads.size != 1) return files
        val prefix = heads[0] + "/"
        val out = LinkedHashMap<String, ByteArray>()
        for ((path, bytes) in files) {
            out[if (path.startsWith(prefix)) path.removePrefix(prefix) else path] = bytes
        }
        return out
    }

    private fun normalizeEntryPath(raw: String): String? {
        var path = raw.replace('\\', '/')
        while (path.startsWith("./")) path = path.removePrefix("./")
        path = path.trimStart('/')
        if (path.isEmpty() || path.endsWith("/")) return null
        val parts = path.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        return path
    }

    private fun keepFile(path: String): Boolean = when {
        path == "package.json" || path == "client.js" -> true
        path == "cordis.patch.yml" || path == "cordis.yml" -> true
        path.endsWith(".d.ts") -> true
        path.startsWith("lib/") && path.endsWith(".js") -> true
        path.startsWith("dist/") && path.endsWith(".js") -> true
        else -> false
    }

    private fun addFile(files: MutableMap<String, ByteArray>, path: String, bytes: ByteArray, limits: Limits) {
        limits.extract(bytes.size.toLong())
        files[path] = bytes
    }

    // ---------------------------------------------------------------- WebWorker 路由保护

    /**
     * Worker 的 `node:http` mock 只有一个全局 request listener；插件调用
     * `createServer(listener)` 会覆盖宿主 webServer 的路由表，使客户端 bundle 请求
     * 落到插件自己的鉴权 handler 并 401。设备内没有真实 loopback socket，这类
     * shim 无法工作，故只摘掉 listener 参数。
     */
    private fun guardWorkerWebServerRoutes(bytes: ByteArray): ByteArray {
        val source = String(bytes, Charsets.UTF_8)
        val needle = "createServer"
        val out = StringBuilder(source.length + 128)
        var cursor = 0
        var patched = 0
        while (true) {
            val at = source.indexOf(needle, cursor)
            if (at < 0) break
            val prev = if (at > 0) source[at - 1] else '\u0000'
            var open = at + needle.length
            while (open < source.length && source[open].isWhitespace()) open++
            val isMember = prev.isLetterOrDigit() || prev == '_' || prev == '$'
            if (isMember || open >= source.length || source[open] != '(') {
                out.append(source, cursor, at + needle.length)
                cursor = at + needle.length
                continue
            }
            val close = matchingParen(source, open)
            val args = if (close == null) "" else source.substring(open + 1, close).trim()
            val first = args.firstOrNull()
            val isFunction = args.startsWith("(") || args.startsWith("function") || args.startsWith("async") ||
                (first != null && (first.isLetter() || first == '_' || first == '$') && args.contains("=>"))
            if (close == null || !isFunction) {
                out.append(source, cursor, at + needle.length)
                cursor = at + needle.length
                continue
            }
            out.append(source, cursor, open + 1)
            out.append("/* dsh-android: loopback HTTP listener disabled to keep the WebWorker webServer route */")
            cursor = close
            patched++
        }
        if (patched == 0) return bytes
        out.append(source, cursor, source.length)
        return out.toString().toByteArray(Charsets.UTF_8)
    }

    private fun matchingParen(source: String, open: Int): Int? {
        var depth = 0
        var quote: Char? = null
        var i = open
        while (i < source.length) {
            val c = source[i]
            if (quote != null) {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == quote) quote = null
                i++
                continue
            }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '/') {
                val end = source.indexOf('\n', i + 2)
                if (end < 0) return null
                i = end + 1
                continue
            }
            if (c == '/' && i + 1 < source.length && source[i + 1] == '*') {
                val end = source.indexOf("*/", i + 2)
                if (end < 0) return null
                i = end + 2
                continue
            }
            if (c == '\'' || c == '"' || c == '`') {
                quote = c
                i++
                continue
            }
            if (c == '(') depth++
            else if (c == ')') {
                depth--
                if (depth == 0) return i
            }
            i++
        }
        return null
    }

    // ---------------------------------------------------------------- 打包 ustar + gzip

    private fun buildOverlay(files: Map<String, ByteArray>): ByteArray {
        val tar = ByteArrayOutputStream()
        for ((path, bytes) in files.toSortedMap()) writeTarEntry(tar, path, bytes)
        tar.write(ByteArray(TAR_BLOCK * 2))
        val gzip = ByteArrayOutputStream()
        GZIPOutputStream(gzip).use { it.write(tar.toByteArray()) }
        return gzip.toByteArray()
    }

    private fun writeTarEntry(out: ByteArrayOutputStream, entryName: String, bytes: ByteArray) {
        val nameBytes = entryName.toByteArray(Charsets.UTF_8)
        val name: ByteArray
        val prefix: ByteArray
        if (nameBytes.size <= 100) {
            name = nameBytes
            prefix = ByteArray(0)
        } else {
            var split = -1
            for (i in nameBytes.indices) {
                if (nameBytes[i] == '/'.code.toByte() && i <= 155 && nameBytes.size - i - 1 <= 100) {
                    split = i
                    break
                }
            }
            if (split < 0) fail("VFS 路径无法拆分为 ustar name+prefix：$entryName")
            name = nameBytes.copyOfRange(split + 1, nameBytes.size)
            prefix = nameBytes.copyOfRange(0, split)
        }
        val header = ByteArray(TAR_BLOCK)
        System.arraycopy(name, 0, header, 0, name.size)
        System.arraycopy(prefix, 0, header, 345, prefix.size)
        writeOctal(header, 100, 8, 0x1a4L) // 0644
        writeOctal(header, 108, 8, 0L)
        writeOctal(header, 116, 8, 0L)
        writeOctal(header, 124, 12, bytes.size.toLong())
        writeOctal(header, 136, 12, 0L)
        Arrays.fill(header, 148, 156, 0x20)
        val magic = "ustar00".toByteArray(Charsets.US_ASCII)
        System.arraycopy(magic, 0, header, 257, magic.size)
        header[156] = '0'.code.toByte()
        var checksum = 0
        for (byte in header) checksum += byte.toInt() and 0xff
        val digits = checksum.toString(8).padStart(6, '0').toByteArray(Charsets.US_ASCII)
        System.arraycopy(digits, 0, header, 148, digits.size)
        header[154] = 0
        header[155] = 0x20

        out.write(header)
        out.write(bytes)
        val padding = (TAR_BLOCK - bytes.size % TAR_BLOCK) % TAR_BLOCK
        if (padding > 0) out.write(ByteArray(padding))
    }

    // ---------------------------------------------------------------- 注册表与工具

    private fun readRegistry(): JSONObject = try {
        if (registryFile.isFile) JSONObject(registryFile.readText()) else JSONObject()
    } catch (e: Exception) {
        JSONObject()
    }

    private fun writeRegistry(registry: JSONObject) {
        rootDir.mkdirs()
        val temporary = File(rootDir, "registry.json.tmp")
        temporary.writeText(registry.toString(2))
        if (!temporary.renameTo(registryFile)) {
            registryFile.writeText(registry.toString(2))
            temporary.delete()
        }
    }

    private fun deleteRecursively(dir: File): Boolean {
        if (!dir.exists()) return true
        val children = dir.listFiles() ?: return dir.delete()
        for (child in children) {
            if (child.isDirectory) deleteRecursively(child) else child.delete()
        }
        return dir.delete()
    }

    private fun resolvePackageName(files: Map<String, ByteArray>, explicit: String?, url: String): String {
        val fromManifest = files["package.json"]?.let { bytes ->
            try {
                JSONObject(String(bytes, Charsets.UTF_8)).optString("name")
            } catch (e: Exception) {
                ""
            }
        }
        // VFS 目录名必须等于 manifest 声明的包名，否则按包名 require 会解析失败。
        val candidate = sequenceOf(fromManifest, explicit, guessNameFromUrl(url))
            .mapNotNull { it?.takeIf { value -> sanitizePackageName(value) != null } }
            .firstOrNull()
            ?: fail("无法确定插件包名，请传 name 参数")
        return sanitizePackageName(candidate)!!
    }

    private fun sanitizePackageName(raw: String?): String? {
        val value = raw?.trim()?.trim('/') ?: return null
        if (value.isEmpty()) return null
        val parts = value.split('/')
        if (parts.size > 2 || parts.any { part ->
                part.isEmpty() || part.any { c -> !c.isLetterOrDigit() && c !in "._-@" }
            }) return null
        if (parts.size == 2 && !parts[0].startsWith("@")) return null
        return value
    }

    private fun guessNameFromUrl(url: String): String? {
        val path = url.substringBefore('?').substringBefore('#')
        var leaf = path.substringAfterLast('/')
        for (suffix in listOf(".tar.gz", ".tgz", ".zip")) {
            if (leaf.endsWith(suffix, ignoreCase = true)) {
                leaf = leaf.dropLast(suffix.length)
                break
            }
        }
        return sanitizePackageName(leaf)
    }

    private fun idOf(displayName: String, url: String): String {
        val safe = displayName.replace('/', '_').filter { it.isLetterOrDigit() || it in "._-@" }.take(80)
        return safe.ifBlank { "plugin-" + Integer.toHexString(url.hashCode()) }
    }

    private fun vfsPrefixOf(): String {
        val clean = vfsPrefix.trim().trim('/')
        if (clean.isEmpty()) return ""
        if (clean.split('/').any { it.isEmpty() || it == "." || it == ".." }) fail("vfsPrefix 含非法路径段：$vfsPrefix")
        return "$clean/"
    }

    private fun readWithLimit(input: InputStream, limit: Long, label: String): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        var count: Int
        while (input.read(buffer).also { count = it } >= 0) {
            total += count
            if (total > limit) fail("$label 超过 ${limit / 1024 / 1024}MB 上限")
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun readField(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    private fun readOctal(header: ByteArray, offset: Int, length: Int): Long {
        var start = offset
        var end = offset + length
        while (start < end && (header[start] == ' '.code.toByte() || header[start] == 0.toByte())) start++
        while (end > start && (header[end - 1] == ' '.code.toByte() || header[end - 1] == 0.toByte())) end--
        if (start == end) return 0L
        var value = 0L
        for (i in start until end) {
            val byte = header[i]
            if (byte < '0'.code.toByte() || byte > '7'.code.toByte()) fail("tar 头部含非法八进制字段")
            value = value * 8 + (byte - '0'.code)
        }
        return value
    }

    private fun writeOctal(header: ByteArray, offset: Int, length: Int, value: Long) {
        val digits = value.toString(8).padStart(length - 1, '0').toByteArray(Charsets.US_ASCII)
        if (digits.size > length - 1) fail("tar 数字字段溢出")
        System.arraycopy(digits, 0, header, offset, digits.size)
    }

    private class Limits {
        private var scannedBytes = 0L
        private var extractedBytes = 0L

        fun scan(count: Long) {
            scannedBytes += count
            if (scannedBytes > MAX_SCAN_BYTES) fail("解压数据量超过 ${MAX_SCAN_BYTES / 1024 / 1024}MB，已拒绝")
        }

        fun extract(count: Long) {
            extractedBytes += count
            if (extractedBytes > MAX_EXTRACTED_BYTES) fail("解压后文件总量超过 ${MAX_EXTRACTED_BYTES / 1024 / 1024}MB，已拒绝")
        }
    }

    private class BoundedInput(private val input: InputStream, private val limits: Limits) {
        fun readFully(target: ByteArray) {
            var done = 0
            while (done < target.size) {
                val count = input.read(target, done, target.size - done)
                if (count < 0) fail("tar 归档意外结束")
                done += count
                limits.scan(count.toLong())
            }
        }

        fun readBytes(length: Int): ByteArray {
            val out = ByteArray(length)
            readFully(out)
            return out
        }

        fun skip(length: Long) {
            val buffer = ByteArray(8192)
            var left = length
            while (left > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                if (count < 0) fail("tar 归档意外结束")
                left -= count
                limits.scan(count.toLong())
            }
        }
    }

    private companion object {
        const val LOCAL_HOST = "http://127.0.0.1:3080"
        const val NODE_MODULES = "node_modules"
        const val OVERLAY_FILE_NAME = "overlay.tar.gz"
        const val TAR_BLOCK = 512
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 120_000
        const val MAX_REDIRECTS = 5
        /** 与系统堆上限一致（本设备 256MB），不申请 largeHeap。 */
        private const val SYSTEM_HEAP_LIMIT = 256L * 1024 * 1024
        const val MAX_DOWNLOAD_BYTES = SYSTEM_HEAP_LIMIT
        const val MAX_EXTRACTED_BYTES = SYSTEM_HEAP_LIMIT
        const val MAX_SCAN_BYTES = SYSTEM_HEAP_LIMIT
    }
}

private fun fail(message: String): Nothing = throw IllegalArgumentException(message)
