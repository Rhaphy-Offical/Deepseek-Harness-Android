package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

/**
 * 运行时 npm 能力获取（类似 Python 的 pip install）。
 *
 * 从 npm registry 拉取 tarball，解包到应用私有 npm/<name>/ 目录，并暴露入口文件源码；
 * JS 侧用 new Function 包装 CommonJS 模块后即可 require。不修改系统、不需要 Node。
 */
class NpmProvider(private val context: Context) {

    private val baseDir = File(context.filesDir, "npm").also { it.mkdirs() }
    private val registryFile = File(baseDir, "registry.json")
    private val lock = Any()

    fun list(): JSONArray = synchronized(lock) {
        val root = readRegistry()
        val out = JSONArray()
        root.keys().forEach { key -> out.put(root.optJSONObject(key)) }
        out
    }

    fun isInstalled(name: String): Boolean = synchronized(lock) {
        readRegistry().has(safeName(name))
    }

    fun installedPath(name: String): String? {
        val key = safeName(name)
        val entry = synchronized(lock) { readRegistry().optJSONObject(key) } ?: return null
        val entryFile = File(File(baseDir, key), entry.optString("entry", "index.js"))
        if (!entryFile.isFile) return null
        return entryFile.absolutePath
    }

    /** 读取入口模块源码，供 JS 侧 require/eval。 */
    fun require(name: String): String? = installedPath(name)?.let {
        try { File(it).readText().take(2_000_000) } catch (e: Exception) { null }
    }

    /** 安装一个 npm 包（可指定版本）；返回安装结果描述。 */
    fun install(name: String, version: String? = null): String {
        val key = safeName(name)
        if (key.isBlank() || key.contains("..")) return "非法包名：$name"
        return synchronized(lock) {
            val registry = readRegistry()
            try {
                val meta = fetchJson("https://registry.npmjs.org/$name")
                val ver = version?.takeIf { it.isNotBlank() }
                    ?: meta.optJSONObject("dist-tags")?.optString("latest")
                    ?: return@synchronized "无法解析最新版本：$name"
                val versionMeta = if (ver == "latest") meta else fetchJson("https://registry.npmjs.org/$name/$ver")
                val tarball = versionMeta.optJSONObject("dist")?.optString("tarball")
                    ?: return@synchronized "包缺少 tarball：$name"
                val tmp = File(context.cacheDir, "npm-${System.currentTimeMillis()}.tgz")
                download(tarball, tmp)
                unpack(tmp, File(baseDir, key))
                tmp.delete()
                val manifest = try {
                    JSONObject(File(File(baseDir, key), "package.json").readText())
                } catch (e: Exception) { JSONObject() }
                val entry = listOf("module", "browser", "main").map { manifest.optString(it) }
                    .firstOrNull { it.isNotBlank() && File(File(baseDir, key), it).isFile }
                    ?: "index.js"
                registry.put(key, JSONObject()
                    .put("name", name).put("version", ver)
                    .put("entry", entry).put("installedAt", System.currentTimeMillis()))
                registryFile.writeText(registry.toString())
                "已安装 $name@$ver（入口 $entry）"
            } catch (e: Exception) {
                "安装失败 $name：${e.message}"
            }
        }
    }

    fun remove(name: String): Boolean = synchronized(lock) {
        val key = safeName(name)
        val removed = readRegistry().remove(key) != null
        if (removed) {
            registryFile.writeText(readRegistry().toString())
            File(baseDir, key).deleteRecursively()
        }
        removed
    }

    private fun safeName(name: String): String = name.trim().trim('/')
        .replace(Regex("[^A-Za-z0-9._@/-]"), "_")
        .replace("/", "__")

    private fun fetchJson(url: String): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        return try {
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun download(url: String, dest: File) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 120_000
        try {
            conn.inputStream.use { input -> FileOutputStream(dest).use { output -> input.copyTo(output) } }
        } finally {
            conn.disconnect()
        }
    }

    /** 极简 tar.gz 解包：只取 package/ 前缀下的 .js/.mjs/.json 文件。 */
    private fun unpack(archive: File, dest: File) {
        dest.mkdirs()
        GZIPInputStream(archive.inputStream()).use { tar ->
            val header = ByteArray(512)
            while (tar.read(header, 0, 512) == 512) {
                val rawName = String(header, 0, 100, Charsets.UTF_8).trim('\u0000').trim()
                if (rawName.isBlank()) break
                val sizeText = String(header, 124, 12, Charsets.UTF_8).trim('\u0000').trim()
                val size = sizeText.toLongOrNull(8) ?: 0L
                val type = header[156].toInt()
                val skip = ByteArray(if (size in 0..20_000_000) size.toInt() else 0)
                var read = 0
                while (read < skip.size) {
                    val n = tar.read(skip, read, skip.size - read)
                    if (n < 0) break
                    read += n
                }
                if (type == 0 || type == '0'.code) {
                    val clean = rawName.removePrefix("package/").removePrefix("./")
                    if (clean.isNotBlank() && !clean.contains("..") &&
                        (clean.endsWith(".js") || clean.endsWith(".mjs") || clean.endsWith(".json"))) {
                        val out = File(dest, clean)
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { it.write(skip) }
                    }
                }
            }
        }
    }

    private fun readRegistry(): JSONObject = try {
        if (registryFile.isFile) JSONObject(registryFile.readText()) else JSONObject()
    } catch (e: Exception) {
        JSONObject()
    }
}
