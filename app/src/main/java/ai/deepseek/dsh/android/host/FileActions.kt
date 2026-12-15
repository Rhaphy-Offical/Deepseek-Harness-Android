package ai.deepseek.dsh.android.host

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File

/**
 * 交接文件的三个系统级操作：在文件夹中显示、用默认应用打开、另存为（SAF）。
 *
 * 全部使用 content Uri（FileProvider / DocumentsContract），不给外部应用裸 file:// Uri，
 * 以适配 Android 10+ 的 scoped storage。Kotlin 侧统一从工作区相对路径解析出真实文件，
 * 页面只需传一个 path（绝对路径或相对当前 SAF 工作区）。
 *
 * 「另存为」同时支持两种来源：
 * - 真实文件（[requestSaveAs]）：工作区/侧栏文件行、交付物面板；
 * - 内存字节（[requestSaveAsBytes]）：DSH 原生文件菜单（`dshDesktop.fileActions.save`）
 *   交回来的是 blob:/data: URL 或带鉴权的同源 URL，原生拿不到字节，由页面读出后传进来。
 */
object FileActions {

    /** 外部存储 DocumentsProvider 的 authority：覆盖 /storage/emulated/0 及其子目录。 */
    private const val EXTERNAL_DOCS_AUTHORITY = "com.android.externalstorage.documents"

    @Volatile private var appContext: Context? = null

    /** 由 MainActivity 注入：拉起 ACTION_CREATE_DOCUMENT（必须在 Activity 里注册 launcher）。 */
    @Volatile var saveLauncher: ((suggestedName: String) -> Unit)? = null

    /**
     * 一次「另存为」的结果回调；DesktopBridge 用它把 Promise resolve 给页面。
     * `uri` 是系统保存对话框返回的目标 content Uri（取消时为 null）。
     */
    @Volatile var onSaveResult: ((ok: Boolean, message: String, uri: String?) -> Unit)? = null

    @Volatile private var pendingSaveSource: File? = null
    @Volatile private var pendingSaveBytes: ByteArray? = null
    @Volatile private var pendingSaveName: String? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    /** 绝对路径原样使用；相对路径按当前 SAF 工作区解析。 */
    fun resolvePath(raw: String?): File? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        val ctx = appContext ?: return null
        val workspace = DirectoryPicker.selectedPath()
        val realWorkspace = workspace?.takeIf { it.isNotBlank() && !it.startsWith("content://") }
        val base = realWorkspace?.let { runCatching { File(it).canonicalFile }.getOrNull() }
        fun inside(root: File, target: File): File? {
            val canonical = runCatching { target.canonicalFile }.getOrNull() ?: return null
            val rootPath = root.path.trimEnd(java.io.File.separatorChar) + java.io.File.separator
            return canonical.takeIf { it.path == root.path || it.path.startsWith(rootPath) }
        }
        // 右侧栏「文件」页列出的是会话 cwd：Android 上它是 Worker VFS 的 /dsh/<工作区别名>/...
        // 统一用 DeviceWorkspacePaths 解析别名，并且 canonical 后必须仍在真实工作区内；
        // 旧实现按第一段直接剥除，/dsh/home/... 也会拼进工作区，且 .. 可穿越出工作区。
        val relative = DeviceWorkspacePaths.workspaceRelative(text)
        val file: File = when {
            relative != null -> {
                val root = base ?: return null
                inside(root, if (relative == ".") root else File(root, relative))
            }
            DeviceWorkspacePaths.imageRoot(text) != null -> null
            text.startsWith("/") -> File(text)
            else -> {
                val root = base
                if (root != null) inside(root, File(root, text))
                else inside(ctx.filesDir.canonicalFile, File(ctx.filesDir, text))
            }
        } ?: return null
        if (!file.exists()) return null
        return file
    }

    private fun error(message: String): JSONObject =
        JSONObject().put("ok", false).put("error", message)

    private fun mimeOf(file: File): String =
        MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?.takeIf { it.isNotBlank() } ?: "application/octet-stream"

    private fun authority(ctx: Context): String = "${ctx.packageName}.fileprovider"

    private fun safeStart(ctx: Context, intent: Intent): Boolean {
        val resolved = runCatching { intent.resolveActivity(ctx.packageManager) }.getOrNull()
        if (resolved == null) return false
        return try {
            ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (e: Exception) {
            android.util.Log.w("FileActions", "startActivity failed: ${e.message}")
            false
        }
    }

    /**
     * 在文件管理中显示：优先用 externalstorage DocumentsProvider 打开父目录，
     * 并把目标文件的 document Uri 放进 EXTRA_INITIAL_URI，支持高亮的文件管理器会选中它。
     * 非主存储或没有匹配活动时回退到 FileProvider + ACTION_VIEW。
     */
    fun revealInFolder(raw: String?): JSONObject {
        val ctx = appContext ?: return error("宿主未初始化")
        val file = resolvePath(raw) ?: return error("文件不存在：${raw.orEmpty()}")
        val parent = file.parentFile ?: return error("无法定位父目录")

        // 主存储：com.android.externalstorage.documents 的 document id 为 "primary:<相对路径>"
        val externalRoot = runCatching { Environment.getExternalStorageDirectory().canonicalFile }.getOrNull()
        if (externalRoot != null && file.path.startsWith(externalRoot.path + File.separator)) {
            val rel = file.path.removePrefix(externalRoot.path).trimStart(File.separatorChar).replace(File.separatorChar, '/')
            val parentRel = parent.path.removePrefix(externalRoot.path).trimStart(File.separatorChar).replace(File.separatorChar, '/')
            val folderUri = DocumentsContract.buildDocumentUri(EXTERNAL_DOCS_AUTHORITY, "primary:$parentRel")
            val fileDocUri = DocumentsContract.buildDocumentUri(EXTERNAL_DOCS_AUTHORITY, "primary:$rel")
            val view = Intent(Intent.ACTION_VIEW).apply {
                // DocumentUI / 第三方文件管理器按 MIME 声明目录过滤器，必须显式给类型。
                setDataAndType(folderUri, DocumentsContract.Document.MIME_TYPE_DIR)
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, fileDocUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            if (safeStart(ctx, view)) {
                return JSONObject().put("ok", true).put("revealed", true).put("exact", true).put("path", file.path)
            }
            // 部分文件管理器只响应 ACTION_OPEN_DOCUMENT：带 INITIAL_URI 定位到同一文件。
            val open = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
                putExtra(DocumentsContract.EXTRA_INITIAL_URI, fileDocUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            if (safeStart(ctx, open)) {
                return JSONObject().put("ok", true).put("revealed", true).put("exact", false).put("path", file.path)
            }
        }

        // 回退：把父目录作为 FileProvider document 打开，INITIAL_URI 指向目标文件。
        val uri = runCatching { FileProvider.getUriForFile(ctx, authority(ctx), parent) }.getOrNull()
            ?: return error("无法为目录生成 content Uri")
        val fileUri = runCatching { FileProvider.getUriForFile(ctx, authority(ctx), file) }.getOrNull()
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "resource/folder")
            if (fileUri != null) putExtra(DocumentsContract.EXTRA_INITIAL_URI, fileUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (safeStart(ctx, intent)) {
            return JSONObject().put("ok", true).put("revealed", true).put("exact", false).put("path", file.path)
        }
        return error("没有可处理的文件管理器")
    }

    /** 用默认应用打开：FileProvider Uri + READ 授权 + chooser（避免隐式 intent 解析失败）。 */
    fun openWithDefaultApp(raw: String?): JSONObject {
        val ctx = appContext ?: return error("宿主未初始化")
        val file = resolvePath(raw) ?: return error("文件不存在：${raw.orEmpty()}")
        val uri = runCatching { FileProvider.getUriForFile(ctx, authority(ctx), file) }.getOrNull()
            ?: return error("无法为文件生成 content Uri")
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeOf(file))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(view, "打开 ${file.name}")
        if (safeStart(ctx, chooser)) {
            return JSONObject().put("ok", true).put("opened", true).put("path", file.path)
        }
        return error("没有应用可以打开 ${file.name}")
    }

    /**
     * 直接打开一个 content Uri（「另存为」成功后 DSH 会用结果 path 触发「在文件夹显示」）。
     * 只接受 content://，且必须带临时读授权；解析不到处理方时如实失败。
     */
    fun openContentUri(raw: String?): JSONObject {
        val ctx = appContext ?: return error("宿主未初始化")
        val text = raw?.trim().orEmpty()
        if (!text.startsWith("content://")) return error("不是 content Uri：$text")
        val uri = runCatching { Uri.parse(text) }.getOrNull() ?: return error("无法解析 Uri")
        val type = runCatching { ctx.contentResolver.getType(uri) }.getOrNull() ?: "application/octet-stream"
        val view = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, type)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(view, "打开")
        if (safeStart(ctx, chooser)) return JSONObject().put("ok", true).put("opened", true).put("path", text)
        return error("没有应用可以打开该文件")
    }

    /**
     * host.openPath 的 Android 语义：目录 → 在文件夹中显示；文件 → 用默认应用打开；
     * content Uri（另存为结果）→ 直接交给系统应用打开。
     * 交付物卡片的 chip 与"在文件夹中显示"按钮都走这条旧 RPC，因此这里做分流即可让它们可用。
     */
    fun openPath(raw: String?): JSONObject {
        val text = raw?.trim().orEmpty()
        if (text.startsWith("content://")) {
            return openContentUri(text).apply { if (optBoolean("ok")) put("opened", true) }
        }
        val file = resolvePath(raw) ?: return error("路径不存在：${raw.orEmpty()}")
        // 客户端 host.openPath 的响应 schema 要求 opened === true。
        return if (file.isDirectory) {
            revealInFolder(file.path).apply { if (optBoolean("ok")) put("opened", true) }
        } else {
            openWithDefaultApp(file.path).apply { if (optBoolean("ok")) put("opened", true) }
        }
    }

    private fun clearPending() {
        pendingSaveSource = null
        pendingSaveBytes = null
        pendingSaveName = null
    }

    private fun safeFileName(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120).ifBlank { "download" }

    /** 另存为（真实文件）：launcher 由 MainActivity 注册；结果通过 [onSaveResult] 异步回传。 */
    fun requestSaveAs(raw: String?): JSONObject {
        val file = resolvePath(raw) ?: return error("文件不存在：${raw.orEmpty()}")
        if (!file.isFile) return error("不是文件：${file.path}")
        val ctx = appContext ?: return error("宿主未初始化")
        val launcher = saveLauncher ?: return error("系统保存对话框未就绪")
        clearPending()
        pendingSaveSource = file
        pendingSaveName = file.name
        try {
            launcher.invoke(file.name)
        } catch (e: Exception) {
            clearPending()
            return error("无法打开保存对话框：${e.message}")
        }
        return JSONObject()
            .put("ok", true)
            .put("pending", true)
            .put("name", file.name)
            .put("size", file.length())
    }

    /**
     * 另存为（内存字节）：DSH 原生文件菜单把 blob:/data: 或同源 URL 的内容读成字节后走这里。
     * 字节留在内存里，用户在系统对话框选好位置后直接写入目标 Uri，不落临时文件。
     */
    fun requestSaveAsBytes(name: String, bytes: ByteArray): JSONObject {
        val ctx = appContext ?: return error("宿主未初始化")
        val launcher = saveLauncher ?: return error("系统保存对话框未就绪")
        val safeName = safeFileName(name)
        clearPending()
        pendingSaveBytes = bytes
        pendingSaveName = safeName
        try {
            launcher.invoke(safeName)
        } catch (e: Exception) {
            clearPending()
            return error("无法打开保存对话框：${e.message}")
        }
        return JSONObject()
            .put("ok", true)
            .put("pending", true)
            .put("name", safeName)
            .put("size", bytes.size)
    }

    /** 「下载」：把字节写进应用可见的 Download 目录，返回真实路径。 */
    fun saveBytesToDownloads(name: String, bytes: ByteArray): File {
        val ctx = appContext ?: throw IllegalStateException("宿主未初始化")
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: throw IllegalStateException("外部存储不可用")
        if (!dir.isDirectory) dir.mkdirs()
        val file = File(dir, safeFileName(name))
        file.outputStream().use { it.write(bytes) }
        return file
    }

    /** 系统保存对话框返回：把源字节写入目标 content Uri，并回调页面。 */
    fun completeSaveAs(uri: Uri?) {
        val source = pendingSaveSource
        val bytes = pendingSaveBytes
        val name = pendingSaveName ?: "download"
        clearPending()
        val callback = onSaveResult
        onSaveResult = null
        if (uri == null) {
            callback?.invoke(false, "已取消另存为", null)
            return
        }
        val ctx = appContext
        if (ctx == null || (source == null && bytes == null)) {
            callback?.invoke(false, "保存失败：源文件已丢失", null)
            return
        }
        val ok = try {
            ctx.contentResolver.openOutputStream(uri, "w")?.use { out ->
                if (bytes != null) out.write(bytes) else source!!.inputStream().use { it.copyTo(out) }
            } != null
        } catch (e: Exception) {
            android.util.Log.w("FileActions", "saveAs failed: ${e.message}")
            false
        }
        callback?.invoke(ok, if (ok) "已另存为 $name" else "保存失败：无法写入目标位置", uri.toString())
    }
}
