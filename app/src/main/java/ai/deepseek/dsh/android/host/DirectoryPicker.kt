package ai.deepseek.dsh.android.host

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Android 多工作区目录选择器。
 *
 * 每个工作区是一条真实 SAF（ACTION_OPEN_DOCUMENT_TREE）授权：持久化的 tree URI +
 * 换算出的文件系统路径 + 展示名。全部条目存为 SharedPreferences 里的一个 JSON 数组，
 * 并可在这几个已授权目录之间切换。primary:/raw: 前缀换算成可直接用于 File API 的路径；
 * 非主存储 provider 保留 URI，目录列举时回退到 DocumentFile。
 *
 * 安全：新增工作区必须持有真实的持久化 URI 授权（[hasPersistedUriPermission]），
 * 且显式传入的 path 必须与 tree document id 换算出的路径一致，拒绝伪造路径。
 */
object DirectoryPicker {

    private const val PREFS = "dsh_android"
    /** 多工作区条目（JSON 数组）：每个条目含 id / uri / path / displayName。 */
    private const val KEY_WORKSPACES = "workspace_list"
    /** 当前选中的工作区 id。 */
    private const val KEY_SELECTED_ID = "workspace_selected_id"
    /** 旧版单工作区键，仅用于一次性迁移并保持同步写入（供外部读取旧偏好）。 */
    private const val KEY_TREE_URI = "workspace_tree_uri"
    private const val KEY_PATH = "workspace_path"

    private const val LEGACY_ID = "ws-legacy"

    /** 一个工作区条目。uri 可为 null（非主存储 provider 或旧数据缺 URI）。 */
    data class Workspace(
        val id: String,
        val uri: String?,
        val path: String,
        val displayName: String,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("id", id)
            .put("uri", uri ?: JSONObject.NULL)
            .put("path", path)
            .put("displayName", displayName)
    }

    /** 保护 SharedPreferences 的读-改-写序列，避免并发选择/删除丢条目。 */
    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    private val pending = AtomicReference<String?>(null)
    private var latch: CountDownLatch? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs(): android.content.SharedPreferences? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- 迁移与持久化 ----

    /**
     * 首次访问时把旧的单 [KEY_TREE_URI]/[KEY_PATH] 迁移为一个工作区并选中它。
     * 没有旧数据时写入空数组作为“已迁移”标记，避免每次重复判断。
     */
    private fun migrateIfNeeded(p: android.content.SharedPreferences) {
        if (p.contains(KEY_WORKSPACES)) return
        val oldUri = p.getString(KEY_TREE_URI, null)?.takeIf { it.isNotBlank() }
        val oldPath = p.getString(KEY_PATH, null)?.takeIf { it.isNotBlank() }
        if (oldUri == null && oldPath == null) {
            p.edit().putString(KEY_WORKSPACES, "[]").apply()
            return
        }
        // 旧版 uriToPath 失败时 path 回落到 tree URI 字符串，这里保持同样语义。
        val path = oldPath ?: oldUri ?: return
        val ws = Workspace(LEGACY_ID, oldUri, path, displayNameOf(path))
        p.edit()
            .putString(KEY_WORKSPACES, JSONArray().put(ws.toJson()).toString())
            .putString(KEY_SELECTED_ID, LEGACY_ID)
            .apply()
    }

    /** org.json 对 NULL / 缺字段用 optString 会得到 "null" 或 ""，统一在这里归整。 */
    private fun stringOrNull(value: Any?): String? = (value as? String)?.takeIf { it.isNotBlank() }

    private fun parseWorkspaces(raw: String?): List<Workspace> {
        if (raw.isNullOrBlank()) return emptyList()
        val out = ArrayList<Workspace>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = stringOrNull(o.opt("id")) ?: continue
                val path = stringOrNull(o.opt("path")) ?: continue
                out.add(Workspace(
                    id = id,
                    uri = stringOrNull(o.opt("uri")),
                    path = path,
                    displayName = stringOrNull(o.opt("displayName")) ?: displayNameOf(path),
                ))
            }
        } catch (e: Exception) {
            Log.w(TAG, "bad workspace list: ${e.message}")
        }
        return out
    }

    private fun displayNameOf(path: String): String = java.io.File(path).name.ifBlank { path }

    private fun canonicalEquals(a: String, b: String): Boolean = try {
        java.io.File(a).canonicalPath == java.io.File(b).canonicalPath
    } catch (_: Exception) {
        a == b
    }

    private fun save(p: android.content.SharedPreferences, list: List<Workspace>, selectedId: String?) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        val e = p.edit().putString(KEY_WORKSPACES, arr.toString())
        if (selectedId == null) e.remove(KEY_SELECTED_ID) else e.putString(KEY_SELECTED_ID, selectedId)
        e.apply()
    }

    /** 旧偏好键随当前选中工作区同步，保证外部直接读 dsh_android 的代码仍可用。 */
    private fun syncLegacy(p: android.content.SharedPreferences, ws: Workspace?) {
        val e = p.edit()
        if (ws == null) {
            e.remove(KEY_TREE_URI).remove(KEY_PATH)
        } else {
            if (ws.uri != null) e.putString(KEY_TREE_URI, ws.uri) else e.remove(KEY_TREE_URI)
            e.putString(KEY_PATH, ws.path)
        }
        e.apply()
    }

    private fun grantPersistable(uriString: String) {
        val ctx = appContext ?: return
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            ctx.contentResolver.takePersistableUriPermission(Uri.parse(uriString), flags)
        } catch (e: Exception) {
            Log.w(TAG, "takePersistableUriPermission failed: ${e.message}")
        }
    }

    private fun releasePersistable(uriString: String) {
        val ctx = appContext ?: return
        try {
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            ctx.contentResolver.releasePersistableUriPermission(Uri.parse(uriString), flags)
        } catch (e: Exception) {
            Log.w(TAG, "releasePersistableUriPermission failed: ${e.message}")
        }
    }

    /** 该 tree URI 是否真的持有本应用的持久化读授权；未授权目录一律拒绝登记。 */
    private fun hasPersistedUriPermission(uriString: String): Boolean {
        val ctx = appContext ?: return false
        return try {
            val target = Uri.parse(uriString).toString()
            ctx.contentResolver.persistedUriPermissions.any {
                it.uri.toString() == target && it.isReadPermission
            }
        } catch (_: Exception) {
            false
        }
    }

    // ---- 对外 API ----

    /** 全部工作区（含 id/uri/path/displayName），无授权时为空列表。 */
    fun listWorkspaces(): List<Workspace> {
        val p = prefs() ?: return emptyList()
        return synchronized(lock) {
            migrateIfNeeded(p)
            parseWorkspaces(p.getString(KEY_WORKSPACES, null))
        }
    }

    /**
     * 登记一个工作区并选中它。要求 uri 持有真实持久化授权；若能从 tree document id
     * 换算出文件系统路径，还会校验显式 path 与其一致（防止伪造路径绕过包含检查）。
     * 同 URI 或同路径已存在时不重复建条目，直接返回并选中已有条目。
     */
    fun addWorkspace(uri: String?, path: String): Workspace? {
        val ctx = appContext ?: return null
        val p = prefs() ?: return null
        // 必须持有真实 SAF tree URI 授权；拒绝仅凭路径登记（防止绕过包含检查提权）。
        if (uri.isNullOrBlank()) return null
        val normalizedPath: String = if (path.isBlank()) uri else path
        grantPersistable(uri)
        var persisted = hasPersistedUriPermission(uri)
        if (!persisted) {
            // 个别 OEM 上权限表同步有短暂延迟，重试几次再判定，避免刚选的目录登记失败。
            for (attempt in 0 until 3) {
                try { Thread.sleep(50) } catch (_: InterruptedException) { break }
                persisted = hasPersistedUriPermission(uri)
                if (persisted) break
            }
        }
        if (!persisted) {
            Log.w(TAG, "addWorkspace: URI 无持久化授权：$uri")
            return null
        }
        val mapped = uriToPath(ctx, Uri.parse(uri))
        if (mapped != null && !canonicalEquals(mapped, normalizedPath)) {
            Log.w(TAG, "addWorkspace: path 与 URI 不一致：$normalizedPath != $mapped")
            return null
        }
        return synchronized(lock) {
            migrateIfNeeded(p)
            val list = parseWorkspaces(p.getString(KEY_WORKSPACES, null)).toMutableList()
            val existing = list.firstOrNull { w ->
                (!uri.isNullOrBlank() && w.uri == uri) || canonicalEquals(w.path, normalizedPath)
            }
            val ws = if (existing != null) {
                existing
            } else {
                val created = Workspace(
                    id = "ws-" + UUID.randomUUID().toString(),
                    uri = if (uri.isNullOrBlank()) null else uri,
                    path = normalizedPath,
                    displayName = displayNameOf(normalizedPath),
                )
                list.add(created)
                created
            }
            save(p, list, ws.id)
            syncLegacy(p, ws)
            ws
        }
    }

    /** 删除工作区并释放其 URI 持久化授权；若删的是当前工作区则回退到第一个。 */
    fun removeWorkspace(id: String): Boolean {
        val p = prefs() ?: return false
        return synchronized(lock) {
            migrateIfNeeded(p)
            val list = parseWorkspaces(p.getString(KEY_WORKSPACES, null)).toMutableList()
            val target = list.firstOrNull { it.id == id } ?: return@synchronized false
            list.remove(target)
            target.uri?.let { releasePersistable(it) }
            val selected = stringOrNull(p.getString(KEY_SELECTED_ID, null))
            val next = if (selected == id) list.firstOrNull()?.id else selected
            save(p, list, next)
            syncLegacy(p, next?.let { sid -> list.firstOrNull { it.id == sid } })
            true
        }
    }

    /** 切换到指定工作区；id 不存在时保持原状并返回 false。 */
    fun selectWorkspace(id: String): Boolean {
        val p = prefs() ?: return false
        return synchronized(lock) {
            migrateIfNeeded(p)
            val list = parseWorkspaces(p.getString(KEY_WORKSPACES, null))
            val target = list.firstOrNull { it.id == id } ?: return@synchronized false
            p.edit().putString(KEY_SELECTED_ID, id).apply()
            syncLegacy(p, target)
            true
        }
    }

    /** 当前选中的工作区；未显式选中时回退到第一个（兼容旧单工作区行为）。 */
    fun currentWorkspace(): Workspace? {
        val p = prefs() ?: return null
        return synchronized(lock) {
            migrateIfNeeded(p)
            val list = parseWorkspaces(p.getString(KEY_WORKSPACES, null))
            val selected = stringOrNull(p.getString(KEY_SELECTED_ID, null))
            list.firstOrNull { it.id == selected } ?: list.firstOrNull()
        }
    }

    /** 当前工作区路径；无任何工作区时返回 null（由调用方回落到内部存储根）。 */
    fun selectedPath(): String? = currentWorkspace()?.path?.takeIf { it.isNotBlank() }

    /** 当前工作区的 tree URI（保留给单工作区语义的调用方）。 */
    fun selectedTreeUri(): String? = currentWorkspace()?.uri

    /** 全部已授权 tree URI，供 SAF 相关判断使用。 */
    fun selectedTreeUris(): List<String> =
        listWorkspaces().mapNotNull { it.uri?.takeIf { u -> u.isNotBlank() } }

    /** 全部已授权工作区的文件系统路径，供宿主做“任一已授权根”包含检查。 */
    fun authorizedPaths(): List<String> = listWorkspaces().map { it.path }

    /** 发起一次选择并同步等待结果（调用方必须已经把 launcher 回调接到 [complete]）。 */
    fun pickSync(launch: () -> Unit, timeoutSec: Long = 90): String? {
        val current = latch
        if (current != null && current.count > 0) return null // 已有选择在进行中
        val l = CountDownLatch(1)
        latch = l
        pending.set(null)
        launch()
        return try {
            if (l.await(timeoutSec, TimeUnit.SECONDS)) pending.get() else null
        } catch (e: InterruptedException) {
            null
        } finally {
            latch = null
        }
    }

    /** 由 Activity 的 OpenDocumentTree 结果回调驱动：持久授权并登记/选中新工作区。 */
    fun complete(uri: Uri?) {
        val ctx = appContext
        if (ctx == null || uri == null) {
            pending.set(null)
            latch?.countDown()
            return
        }
        val uriString = uri.toString()
        grantPersistable(uriString)
        val path = uriToPath(ctx, uri)
        val ws = addWorkspace(uriString, path ?: uriString)
        pending.set(ws?.path ?: path ?: uriString)
        latch?.countDown()
    }

    /** 把 tree URI 换算成主存储文件系统路径；其他 provider 返回 null（保留 URI）。 */
    private fun uriToPath(context: Context, uri: Uri): String? {
        return try {
            val docId = DocumentsContract.getTreeDocumentId(uri) ?: return null
            when {
                docId.startsWith("primary:") ->
                    "/storage/emulated/0/" + docId.removePrefix("primary:").trimStart('/')
                docId.startsWith("raw:") ->
                    docId.removePrefix("raw:").trimStart('/').let { if (it.startsWith("/")) it else "/$it" }
                else -> null
            }
        } catch (e: Exception) {
            Log.w(TAG, "uriToPath failed: ${e.message}")
            null
        }
    }

    /** 列出目录：命中任一已授权工作区根时用其 DocumentFile，否则退回 File。 */
    fun list(path: String): List<Entry> {
        val ctx = appContext
        val ws = listWorkspaces().firstOrNull { w -> canonicalEquals(w.path, path) }
        if (ctx != null && ws != null && !ws.uri.isNullOrBlank()) {
            try {
                val root = DocumentFile.fromTreeUri(ctx, Uri.parse(ws.uri))
                if (root != null && root.isDirectory) {
                    return root.listFiles().map { Entry(it.name ?: "", path + "/" + (it.name ?: ""), it.isDirectory) }
                        .sortedWith(compareBy({ !it.directory }, { it.name }))
                }
            } catch (e: Exception) {
                Log.w(TAG, "DocumentFile list failed: ${e.message}")
            }
        }
        return java.io.File(path).listFiles()
            ?.map { Entry(it.name, it.absolutePath, it.isDirectory) }
            ?.sortedWith(compareBy({ !it.directory }, { it.name }))
            ?: emptyList()
    }

    data class Entry(val name: String, val path: String, val directory: Boolean)

    private const val TAG = "DirectoryPicker"
}
