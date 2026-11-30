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
 */
object FileActions {

    /** 外部存储 DocumentsProvider 的 authority：覆盖 /storage/emulated/0 及其子目录。 */
    private const val EXTERNAL_DOCS_AUTHORITY = "com.android.externalstorage.documents"

    @Volatile private var appContext: Context? = null

    /** 由 MainActivity 注入：拉起 ACTION_CREATE_DOCUMENT（必须在 Activity 里注册 launcher）。 */
    @Volatile var saveLauncher: ((suggestedName: String) -> Unit)? = null

    /** 一次「另存为」的结果回调；DesktopBridge 用它把 Promise resolve 给页面。 */
    @Volatile var onSaveResult: ((ok: Boolean, message: String) -> Unit)? = null

    @Volatile private var pendingSaveSource: File? = null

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
        // 右侧栏「文件」页列出的是会话 cwd：Android 上它是 Worker VFS 的 /dsh/<工作区名>/...
        // 该 VFS 目录镜像真实 SAF 工作区，所以去掉第一段后拼回真实工作区即可。
        val vfs = if (text.startsWith("/dsh/")) {
            val rest = text.removePrefix("/dsh/").substringAfter('/', "")
            realWorkspace?.let { File(it, rest) }
        } else null
        val file = if (vfs != null) {
            vfs
        } else if (text.startsWith("/")) {
            File(text)
        } else {
            realWorkspace?.let { File(it, text) } ?: File(ctx.filesDir, text)
        }
        val canonical = runCatching { file.canonicalFile }.getOrNull() ?: return null
        if (!canonical.exists()) return null
        return canonical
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
     * host.openPath 的 Android 语义：目录 → 在文件夹中显示；文件 → 用默认应用打开。
     * 交付物卡片的 chip 与"在文件夹中显示"按钮都走这条旧 RPC，因此这里做分流即可让它们可用。
     */
    fun openPath(raw: String?): JSONObject {
        val file = resolvePath(raw) ?: return error("路径不存在：${raw.orEmpty()}")
        // 客户端 host.openPath 的响应 schema 要求 opened === true。
        return if (file.isDirectory) {
            revealInFolder(file.path).apply { if (optBoolean("ok")) put("opened", true) }
        } else {
            openWithDefaultApp(file.path).apply { if (optBoolean("ok")) put("opened", true) }
        }
    }

    /** 另存为：launcher 由 MainActivity 注册；结果通过 [onSaveResult] 异步回传。 */
    fun requestSaveAs(raw: String?): JSONObject {
        val file = resolvePath(raw) ?: return error("文件不存在：${raw.orEmpty()}")
        if (!file.isFile) return error("不是文件：${file.path}")
        val ctx = appContext ?: return error("宿主未初始化")
        val launcher = saveLauncher ?: return error("系统保存对话框未就绪")
        pendingSaveSource = file
        try {
            launcher.invoke(file.name)
        } catch (e: Exception) {
            pendingSaveSource = null
            return error("无法打开保存对话框：${e.message}")
        }
        return JSONObject()
            .put("ok", true)
            .put("pending", true)
            .put("name", file.name)
            .put("size", file.length())
    }

    /** 系统保存对话框返回：把源字节写入目标 content Uri，并回调页面。 */
    fun completeSaveAs(uri: Uri?) {
        val source = pendingSaveSource
        pendingSaveSource = null
        val callback = onSaveResult
        onSaveResult = null
        if (uri == null) {
            callback?.invoke(false, "已取消另存为")
            return
        }
        val ctx = appContext
        if (ctx == null || source == null) {
            callback?.invoke(false, "保存失败：源文件已丢失")
            return
        }
        val ok = try {
            ctx.contentResolver.openOutputStream(uri, "w")?.use { out ->
                source.inputStream().use { it.copyTo(out) }
            } != null
        } catch (e: Exception) {
            android.util.Log.w("FileActions", "saveAs failed: ${e.message}")
            false
        }
        callback?.invoke(ok, if (ok) "已另存为 ${source.name}" else "保存失败：无法写入目标位置")
    }
}
