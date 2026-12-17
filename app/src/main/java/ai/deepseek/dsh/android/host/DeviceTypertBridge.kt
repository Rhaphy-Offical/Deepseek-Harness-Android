package ai.deepseek.dsh.android.host

import ai.deepseek.dsh.android.bridge.CapabilityManager
import ai.deepseek.dsh.android.bridge.DshAccessibilityService
import ai.deepseek.dsh.android.bridge.ScreenOpCode
import ai.deepseek.dsh.android.bridge.ScreenOpResult
import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.Base64
import java.util.Locale
import java.util.regex.Pattern
import java.util.regex.PatternSyntaxException

/**
 * 设备内 DSH agent 通过 typert RPC 调用的 Android 真实能力桥。
 *
 * 本类不注册路由、不触碰 WebView/JS 桥：由调用方（LocalDshHost.respondRpc 的
 * typert 分支）执行 [supports] / [handle]，并把返回的 value 包进 server-response。
 *
 * 失败约定：任何参数错误、越权路径、后端不可用或执行异常都返回
 * `{ok:false,error:{code,message}}`，绝不伪装成成功，也不静默挂起。
 * 调用方若要走 RPC 级失败信封，检测到该形状后直接把 inner error 作为
 * `result:{ok:false,error:...}` 回传即可（见交接报告）。
 */
class DeviceTypertBridge(private val context: Context) {

    /** 可注入的命令执行器；不注入时使用 [DeviceShell]（无线 ADB 优先，App UID 兜底）。 */
    fun interface ShellExec {
        fun run(command: String, cwd: String?, timeoutMs: Int): DeviceShell.Result
    }

    private var execOverride: ShellExec? = null
    private var attachedShell: DeviceShell? = null
    private var builtinHandler: ((String) -> String)? = null

    constructor(context: Context, exec: ShellExec) : this(context) {
        execOverride = exec
    }

    private val appContext: Context = context.applicationContext ?: context
    /** 宿主注入：让能力状态反映真实的浏览器/提权能力，而不是恒为 false 的占位值。 */
    @Volatile
    private var attachedHost: LocalDshHost? = null
    /**
     * 后台任务注册表（宿主注入同一个实例）。
     * D10：任务状态/输出落盘，重启后仍可查询 —— 这个查询入口就是让落盘可见的地方。
     */
    @Volatile
    private var jobsProvider: (() -> JSONArray)? = null

    /**
     * 后台任务启动器（宿主注入）。args: {command, label?} → {jobId}。
     * 与 job_* 工具共享同一实例，因此这里启动的任务在 job_list 里同样可见。
     */
    @Volatile
    private var jobStarter: ((String, String?) -> String)? = null
    /** 优先复用宿主持有的 shell；单独构造时才创建自己的实例。 */
    private val shell by lazy { attachedShell ?: DeviceShell(appContext) }
    /** 真 Node.js / CPython 运行时，首次使用时从 assets 安装到 /data/local/tmp。 */
    private val nativeRuntime by lazy {
        NativeRuntime(appContext, { command, timeout -> shell.exec(command, null, timeout) }).also {
            // 先探测现有通道是否存活，只掉线时才重建：无条件 mDNS+握手会把健康会话
            // 拆掉重连，mDNS 偶发失败时反而退化成 app-uid（无法 exec /data/local/tmp）。
            it.ensurePrivileges = { (attachedShell ?: shell).ensureChannel() }
            it.toolchain = toolchain
        }
    }
    /** C/C++ 工具链（仅 adb-wireless 通道可用）：pip 编译 C 扩展、设备端 cc 编译。 */
    private val toolchain by lazy {
        ToolchainInstaller(
            { command, timeout -> shell.exec(command, null, timeout) },
            { (attachedShell ?: shell).ensureChannel() },
        )
    }
    private val capabilities by lazy { DeviceCapabilities(appContext, host = attachedHost) }
    /** 实例持有锁；root 每次取最新的 SAF 工作区，避免切换工作区后用旧 root。 */
    private val vcs by lazy { WorkspaceVcs { workspaceRoot() } }
    private val workspaceIndex by lazy { WorkspaceIndex { workspaceRoot() } }
    /** 用户添加的插件市场索引源，存于应用私有 SharedPreferences，与工作区/SAF 无关。 */
    private val marketIndexes by lazy { MarketIndexStore(appContext) }

    /**
     * 宿主注入同一份 shell：两侧的 adb key、wirelessPort、builtinHandler 完全一致。
     * 必须在第一次调用 [shell] 之前调用；提权通道的自动重建由宿主统一负责，
     * 否则两个实例会并发做 mDNS 发现并各自握手。
     */
    fun attachShell(shell: DeviceShell) {
        attachedShell = shell
        builtinHandler?.let { shell.builtinHandler = it }
    }

    /** 必须在首次调用 [capabilities] 之前注入；宿主用它上报真实浏览器/提权状态。 */
    fun attachHost(host: LocalDshHost) {
        attachedHost = host
    }

    /** 注入后台任务注册表（与 job_* 工具共享同一实例），使任务历史（含重启后恢复的）可查。 */
    fun attachJobs(provider: () -> JSONArray) {
        jobsProvider = provider
    }

    /** 注入后台任务启动器（与 job_* 工具共享同一实例）。 */
    fun attachJobStarter(starter: (String, String?) -> String) {
        jobStarter = starter
    }

    fun supports(method: String): Boolean = method in SUPPORTED

    /** 让宿主把 dshctl 等内建命令挂到本桥使用的 shell 实例。 */
    fun setShellBuiltinHandler(handler: (String) -> String) {
        builtinHandler = handler
        shell.builtinHandler = handler
    }

    fun handle(method: String, args: JSONObject): Any? {
        if (!supports(method)) return error("UNSUPPORTED", "no device typert route for $method")
        return try {
            dispatch(method, args)
        } catch (e: BridgeException) {
            error(e.code, e.message ?: "device typert error")
        } catch (e: VcsException) {
            error(e.code, e.message ?: "vcs error")
        } catch (e: IndexException) {
            error(e.code, e.message ?: "index error")
        } catch (e: Exception) {
            error("INTERNAL", "${e.javaClass.simpleName}: ${e.message ?: "unknown error"}")
        }
    }

    private fun dispatch(method: String, args: JSONObject): Any? = when (method) {
        "device.shell.exec" -> shellExec(args)
        "device.fs.list" -> fsList(args)
        "device.fs.read" -> fsRead(args)
        "device.fs.write" -> fsWrite(args)
        "device.fs.stat" -> fsStat(args)
        "device.fs.remove" -> fsRemove(args)
        "device.fs.rename" -> fsRename(args)
        "device.fs.mkdir" -> fsMkdir(args)
        "device.fs.search" -> fsSearch(args)
        "device.permission.status" -> permissionStatus()
        "device.permission.request" -> permissionRequest(args)
        "device.admin.status" -> adminStatus()
        "device.admin.activate" -> adminActivate()
        "computer_use.describe" -> computerDescribe(args)
        "computer_use.click" -> computerClick(args)
        "computer_use.tap" -> computerTapXY(args)
        "computer_use.swipe" -> computerSwipeXY(args)
        "computer_use.input" -> computerInput(args)
        "computer_use.home" -> computerGlobal("home", AccessibilityService.GLOBAL_ACTION_HOME)
        "computer_use.back" -> computerGlobal("back", AccessibilityService.GLOBAL_ACTION_BACK)
        "device.screen.capture" -> screenCapture(args)
        "device.image.info" -> imageInfo(args)
        "device.image.transform" -> imageTransform(args)
        "device.archive.list" -> archiveList(args)
        "device.archive.extract" -> archiveExtract(args)
        "device.runtime.status" -> nativeRuntime.status()
        "device.runtime.install" -> if (args.optBoolean("toolchain")) toolchain.start() else nativeRuntime.ensureInstalled()
        "device.runtime.exec" -> nativeRuntime.exec(
            args.optString("command", ""), args.optInt("timeoutMs", 120_000))
        "host.describe" -> hostDescribe()
        "device.info" -> deviceInfo()
        "device.path.resolve" -> pathResolve(args)
        // 工作区版本控制 / 索引：全部在 workspaceRoot() 的 canonical 边界内执行。
        "vcs.init" -> vcs.init()
        "vcs.status" -> vcs.status()
        "vcs.commit" -> vcs.commit(args)
        "vcs.diff" -> vcs.diff()
        "vcs.log" -> vcs.log(args.optInt("limit", 50))
        "vcs.restore" -> vcs.restore(
            args.optString("target", "").ifBlank { args.optString("commit", "") }
                .ifBlank { args.optString("ref", "") },
            args.optString("file", "").ifBlank { args.optString("path", "").ifBlank { null } },
        )
        "index.build" -> workspaceIndex.build(args)
        "index.search" -> workspaceIndex.search(args)
        "index.status" -> workspaceIndex.status()
        // 后台任务列表（D10：含重启后从落盘恢复的历史任务）。
        "job.list" -> jobsProvider?.invoke() ?: JSONArray()
        // 启动后台任务（D10：启动即落盘）。
        "job.start" -> {
            val command = args.optString("command", "").trim()
            if (command.isEmpty()) fail("INVALID_ARGUMENT", "job.start 需要 command")
            val starter = jobStarter ?: fail("UNAVAILABLE", "后台任务注册表未就绪")
            JSONObject().put("ok", true).put("jobId", starter(command, args.optString("label").ifBlank { null }))
        }
        // 插件市场索引源：Worker 侧的 WorkerMarketIndex 经同源 RPC 读写，带本机 token 门禁。
        "pluginMarket/getIndexes" -> JSONObject().put("sources", marketIndexes.list())
        "pluginMarket/setIndexes" -> marketIndexSet(args)
        else -> error("UNSUPPORTED", "no device typert route for $method")
    }

    /** 当前设备屏幕截图，写入工作区并返回 VFS 路径；不经过浏览器 DOM。 */
    private fun screenCapture(args: JSONObject): JSONObject {
        val name = args.optString("name", "").ifBlank { "screen-${System.currentTimeMillis()}.png" }
        if (!name.matches(Regex("[A-Za-z0-9._-]{1,120}"))) fail("INVALID_ARGUMENT", "截图文件名非法：只接受字母数字点横线")
        val file = java.io.File(workspaceRoot(), name)
        // 首选无障碍通道的 takeScreenshot：应用自身 uid 无权执行系统 screencap
        // （实测 Status: -1），无障碍截图不需要任何额外权限。
        val a11y = ai.deepseek.dsh.android.bridge.DshAccessibilityService.instance
        if (a11y != null) {
            val shot = a11y.captureScreenPng()
            if (shot.ok && shot.png != null) {
                try {
                    file.writeBytes(shot.png)
                    return JSONObject()
                        .put("ok", true)
                        .put("path", "/dsh/workspace/$name")
                        .put("absolutePath", file.absolutePath)
                        .put("bytes", file.length())
                        .put("source", "accessibility")
                } catch (e: Exception) {
                    android.util.Log.w("DshTypert", "a11y capture write failed: " + e.message)
                }
            } else {
                android.util.Log.w("DshTypert", "a11y capture unavailable: " + shot.message)
            }
        }
        // 退路：提权 shell 下的 screencap（需要 uid 2000 通道）。
        val result = shell.exec("screencap -p ${shellQuote(file.absolutePath)}", null, 15_000)
        if (result.exitCode != 0 || !file.isFile) {
            fail(
                "SCREENCAP_FAILED",
                "截图失败：exitCode=${result.exitCode}，stderr=${result.stderr.take(160)}" +
                    "（应用 uid 无权执行 screencap；请开启无障碍服务或提权 shell 通道）",
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("path", "/dsh/workspace/$name")
            .put("absolutePath", file.absolutePath)
            .put("bytes", file.length())
            .put("source", "shell")
    }

    // ---- 图片与归档：Worker 的 sharp/未zip 能力在设备侧的真实实现 ----

    /** args: {path} → 图片宽高、格式、alpha 与字节数。 */
    private fun imageInfo(args: JSONObject): JSONObject {
        val file = resolveWithin(optPath(args, "path"), workspaceRoot())
        return try {
            ImageTools.info(file)
        } catch (e: Exception) {
            fail("IMAGE_DECODE_FAILED", "读取图片元数据失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** args: {path, ops?, format?, quality?, outPath?} → 转码结果。 */
    private fun imageTransform(args: JSONObject): JSONObject {
        val file = resolveWithin(optPath(args, "path"), workspaceRoot())
        val out = args.optString("outPath", "").ifBlank { null }?.let { resolveWithin(it, workspaceRoot()) }
        val format = args.optString("format", "png").ifBlank { "png" }
        val quality = args.optInt("quality", 85)
        var ops: JSONArray? = null
        val raw = args.opt("ops")
        if (raw is JSONArray) ops = raw
        else if (raw is String && raw.isNotBlank()) ops = try { JSONArray(raw) } catch (_: Exception) { null }
        return try {
            ImageTools.transform(file, ops, format, quality, out)
        } catch (e: Exception) {
            fail("IMAGE_TRANSFORM_FAILED", "图片转码失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** args: {path, limit?} → 归档条目清单。 */
    private fun archiveList(args: JSONObject): JSONObject {
        val file = resolveWithin(optPath(args, "path"), workspaceRoot())
        return try {
            ArchiveTools.list(file, args.optInt("limit", 2000))
        } catch (e: Exception) {
            fail("ARCHIVE_LIST_FAILED", "读取归档失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** args: {path, dest?, entries?} → 解压结果；dest 缺省为归档同级同名目录。 */
    private fun archiveExtract(args: JSONObject): JSONObject {
        val file = resolveWithin(optPath(args, "path"), workspaceRoot())
        val rawDest = args.optString("dest", "").ifBlank { null }
        val dest = if (rawDest == null) {
            val base = file.nameWithoutExtension.ifBlank { "${file.name}-out" }
            File(file.parentFile, "$base-$basedTimeStamp")
        } else resolveWithin(rawDest, workspaceRoot())
        val entries: Collection<String>? = when (val raw = args.opt("entries")) {
            is JSONArray -> (0 until raw.length()).mapNotNull { raw.optString(it, "").ifBlank { null } }
            is String -> raw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
            else -> null
        }
        return try {
            ArchiveTools.extract(file, dest, entries)
        } catch (e: Exception) {
            fail("ARCHIVE_EXTRACT_FAILED", "解压失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private val basedTimeStamp: String
        get() = System.currentTimeMillis().toString()

    // ---- device.shell.exec ----

    /**
     * args: {command, cwd?, timeoutMs?, env?} →
     * {exitCode, stdout, stderr, backend, stdoutTruncated, stderrTruncated, stdoutBytes, stderrBytes}。
     * env 以 POSIX `export NAME='value';` 前缀注入命令（两种后端共用同一条 shell 命令）。
     */
    private fun shellExec(args: JSONObject): JSONObject {
        val command = args.optString("command", "").trim()
        if (command.isEmpty()) fail("INVALID_ARGUMENT", "device.shell.exec 需要 command")

        // cwd 也属于文件访问：必须落在 SAF 工作区内。未传 cwd 时沿用 DeviceShell 的私有目录。
        val cwd = args.optString("cwd", "").ifBlank { null }?.let { raw ->
            val dir = resolveWithin(raw, workspaceRoot())
            if (!dir.isDirectory) fail("NOT_A_DIRECTORY", "cwd 不是目录: ${dir.absolutePath}")
            dir.absolutePath
        }
        val timeoutMs = args.optInt("timeoutMs", DEFAULT_TIMEOUT_MS).coerceIn(1_000, MAX_TIMEOUT_MS)
        val fullCommand = buildEnvPrefix(args.opt("env")) + command
        val result = execOverride?.run(fullCommand, cwd, timeoutMs) ?: shell.exec(fullCommand, cwd, timeoutMs)
        val out = truncateOutput(result.stdout)
        val err = truncateOutput(result.stderr)
        return JSONObject()
            .put("exitCode", result.exitCode)
            .put("stdout", out.text)
            .put("stderr", err.text)
            .put("backend", result.backend)
            .apply { result.degraded?.let { put("degraded", it) } }
            .apply { result.degradedCode?.let { put("degradedCode", it) } }
            .put("stdoutTruncated", out.truncated)
            .put("stderrTruncated", err.truncated)
            .put("stdoutBytes", out.bytes)
            .put("stderrBytes", err.bytes)
    }

    /** env 只接受标识符键与单引号转义的值；拒绝 NUL、超长值与超长总量。 */
    private fun buildEnvPrefix(raw: Any?): String {
        if (raw == null || raw == JSONObject.NULL) return ""
        val entries = LinkedHashMap<String, String>()
        when (raw) {
            is JSONObject -> raw.keys().forEach { key ->
                val value = raw.opt(key)
                if (value != null && value != JSONObject.NULL) entries[key] = value.toString()
            }
            is JSONArray -> for (i in 0 until raw.length()) {
                val item = raw.optString(i, "")
                val eq = item.indexOf('=')
                if (eq <= 0) fail("INVALID_ARGUMENT", "env 数组项必须是 NAME=value")
                entries[item.substring(0, eq)] = item.substring(eq + 1)
            }
            else -> fail("INVALID_ARGUMENT", "env 必须是对象或 NAME=value 数组")
        }
        if (entries.size > MAX_ENV_ENTRIES) fail("INVALID_ARGUMENT", "env 最多 $MAX_ENV_ENTRIES 项")
        val sb = StringBuilder()
        for ((key, value) in entries) {
            if (!ENV_NAME.matches(key)) fail("INVALID_ARGUMENT", "env 键非法: $key")
            if (value.contains('\u0000')) fail("INVALID_ARGUMENT", "env 值含非法字符: $key")
            if (value.length > MAX_ENV_VALUE_CHARS) fail("INVALID_ARGUMENT", "env 值过长: $key")
            sb.append("export ").append(key).append('=').append(shellQuote(value)).append("; ")
            if (sb.length > MAX_ENV_PREFIX_CHARS) fail("INVALID_ARGUMENT", "env 总量过大")
        }
        return sb.toString()
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private data class OutputPage(val text: String, val bytes: Int, val truncated: Boolean)

    /** 输出按字符截断到尾部并保留原始字节数；marker 让模型明确知道结果不完整。 */
    private fun truncateOutput(raw: String): OutputPage {
        val bytes = raw.toByteArray(Charsets.UTF_8).size
        if (raw.length <= MAX_STREAM_CHARS) return OutputPage(raw, bytes, false)
        val marker = "[truncated: showing last $MAX_STREAM_CHARS of ${raw.length} chars]\n"
        return OutputPage(marker + raw.takeLast(MAX_STREAM_CHARS), bytes, true)
    }

    // ---- device.fs.list / read / write ----

    /** args: {path?} → {path, entries:[{name,path,directory,type,size}], truncated}。 */
    private fun fsList(args: JSONObject): JSONObject {
        val requested = args.optString("path", "").ifBlank { null }
        val rootUri = DirectoryPicker.selectedPath()

        // 非主存储 SAF 工作区只有 URI，没有可直接 File 化的路径；委托 DirectoryPicker 列根目录。
        if (rootUri != null && isContentUri(rootUri)) {
            // VFS 别名只对应 file-backed 工作区；SAF URI 工作区没有可 File 化的路径。
            if (requested != null && requested.startsWith("/dsh/")) {
                fail("WORKSPACE_NOT_FILE_BACKED", "SAF URI 工作区不支持 VFS 路径: $requested")
            }
            val rootRequest = requested == null || requested == "." || requested == rootUri
            if (!rootRequest) {
                if (requested!!.startsWith(rootUri + "/")) {
                    // DirectoryPicker.list() 只会列举 tree URI 的根目录；若伪装成子目录列举
                    // 会返回错误的条目，明确失败比静默返回错误内容安全。
                    fail("UNSUPPORTED", "SAF（content://）工作区仅支持列根目录，不支持子路径: $requested")
                }
                fail("PATH_OUTSIDE_WORKSPACE", "路径越出 SAF 工作区: $requested")
            }
            val entries = JSONArray()
            DirectoryPicker.list(rootUri).take(MAX_ENTRIES).forEach { entry ->
                entries.put(JSONObject()
                    .put("name", entry.name)
                    .put("path", entry.path)
                    .put("directory", entry.directory)
                    .put("type", if (entry.directory) "directory" else "file")
                    .put("size", 0L))
            }
            return JSONObject()
                .put("path", rootUri)
                .put("entries", entries)
                .put("truncated", false)
        }

        val root = workspaceRoot()
        val target = if (requested == null) root else resolveWithin(requested, root)
        if (!target.isDirectory) fail("NOT_A_DIRECTORY", "不是目录: ${target.absolutePath}")
        val children = target.listFiles() ?: fail("LIST_FAILED", "无法列出目录: ${target.absolutePath}")

        val entries = JSONArray()
        children.sortedBy { it.name }.take(MAX_ENTRIES).forEach { child ->
            // 软链接指向工作区外时不暴露目标路径。
            val canonical = runCatching { child.canonicalFile }.getOrNull()
            if (canonical != null && !isInside(canonical, root)) return@forEach
            entries.put(JSONObject()
                .put("name", child.name)
                .put("path", child.absolutePath)
                .put("directory", child.isDirectory)
                .put("type", if (child.isDirectory) "directory" else "file")
                .put("size", if (child.isFile) child.length() else 0L))
        }
        return JSONObject()
            .put("path", target.absolutePath)
            .put("entries", entries)
            .put("truncated", children.size > MAX_ENTRIES)
    }

    /**
     * args: {path, encoding?, offset?, length?} →
     * 文本 {path,size,offset,eof,encoding:"utf-8",content,text,lines}；
     * 二进制 {path,size,offset,eof,encoding:"base64",content,data,binary:true}。
     */
    private fun fsRead(args: JSONObject): JSONObject {
        val requested = optPath(args, "path")
        val target = resolveWithin(requested, workspaceRoot())
        if (!target.isFile) fail("NOT_A_FILE", "不是普通文件: ${target.absolutePath}")
        val size = target.length()
        val offset = args.optLong("offset", 0L).coerceAtLeast(0L)
        val length = args.optLong("length", MAX_READ_BYTES.toLong()).coerceIn(0L, MAX_READ_BYTES.toLong())
        val bytes = readRange(target, offset, length.toInt())

        val out = JSONObject()
            .put("path", requested)
            .put("size", size)
            .put("offset", offset)
            .put("eof", offset + bytes.size >= size)

        val asBase64 = args.optString("encoding", "").equals("base64", ignoreCase = true) || bytes.any { it == 0.toByte() }
        if (asBase64) {
            val encoded = Base64.getEncoder().encodeToString(bytes)
            out.put("encoding", "base64")
                .put("content", encoded)
                .put("data", encoded)
                .put("binary", true)
        } else {
            val text = String(bytes, Charsets.UTF_8)
            out.put("encoding", "utf-8")
                .put("content", text)
                .put("text", text)
                .put("lines", if (text.isEmpty()) 0 else text.count { it == '\n' } + 1)
        }
        return out
    }

    /** args: {path, content|text|data, append?, encoding?} → {ok,path,bytes,appended,created}。 */
    private fun fsWrite(args: JSONObject): JSONObject {
        val requested = optPath(args, "path")
        val target = resolveWithin(requested, workspaceRoot())
        if (target.isDirectory) fail("IS_DIRECTORY", "目标是目录: ${target.absolutePath}")

        val raw = when {
            args.has("content") -> args.optString("content")
            args.has("text") -> args.optString("text")
            args.has("data") -> args.optString("data")
            else -> fail("INVALID_ARGUMENT", "device.fs.write 需要 content/text/data")
        }
        val bytes = if (args.optString("encoding", "").equals("base64", ignoreCase = true)) {
            runCatching { Base64.getDecoder().decode(raw) }
                .getOrElse { fail("INVALID_ARGUMENT", "content 不是合法 base64: ${it.message}") }
        } else {
            raw.toByteArray(Charsets.UTF_8)
        }
        if (bytes.size > MAX_WRITE_BYTES) {
            fail("FS_TOO_LARGE", "写入内容 ${bytes.size} 字节，超过上限 $MAX_WRITE_BYTES")
        }
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
            fail("WRITE_FAILED", "无法创建父目录: ${parent.absolutePath}")
        }
        val existed = target.exists()
        val append = args.optBoolean("append", false)
        try {
            FileOutputStream(target, append).use { it.write(bytes) }
        } catch (e: Exception) {
            fail("WRITE_FAILED", "写入失败: ${e.message ?: e.javaClass.simpleName}")
        }
        return JSONObject()
            .put("ok", true)
            .put("path", requested)
            .put("bytes", bytes.size)
            .put("appended", append)
            .put("created", !existed)
    }

    // ---- device.fs.stat / remove / rename / mkdir / search ----

    /** args: {path} → {path, canonicalPath, exists, directory, file, size, mtimeMs, mode, type, ...}。 */
    private fun fsStat(args: JSONObject): JSONObject {
        val requested = optPath(args, "path")
        val target = resolveWithin(requested, workspaceRoot())
        val exists = target.exists()
        val directory = target.isDirectory
        val file = target.isFile
        val readable = target.canRead()
        val writable = target.canWrite()
        val executable = target.canExecute()
        return JSONObject()
            .put("path", requested)
            .put("canonicalPath", target.absolutePath)
            .put("exists", exists)
            .put("directory", directory)
            .put("file", file)
            .put("size", if (file) target.length() else 0L)
            .put("mtimeMs", if (exists) target.lastModified() else 0L)
            .put("mode", if (exists) synthesizeMode(directory, readable, writable, executable) else 0)
            .put("type", if (!exists) "missing" else if (directory) "directory" else if (file) "file" else "other")
            .put("readable", readable)
            .put("writable", writable)
            .put("executable", executable)
    }

    /**
     * Android/Java 没有可移植的 POSIX mode 读取接口。这里合成 Node Stats 风格的整数：
     * 文件类型位 S_IFDIR=0o4000 / S_IFREG=0o8000，权限位取本进程 canRead/canWrite/canExecute，
     * group/other 镜像 owner。它反映的是本进程访问能力，不是磁盘上的真实 mode。
     */
    private fun synthesizeMode(directory: Boolean, readable: Boolean, writable: Boolean, executable: Boolean): Int {
        var mode = if (directory) 0x4000 else 0x8000
        if (readable) mode = mode or 0x124 // 0o444
        if (writable) mode = mode or 0x092 // 0o222
        if (executable) mode = mode or 0x049 // 0o111
        return mode
    }

    /** args: {path, recursive?} → {ok, path, removed, recursive}。 */
    private fun fsRemove(args: JSONObject): JSONObject {
        val requested = optPath(args, "path")
        val root = workspaceRoot()
        val target = resolveWithin(requested, root)
        if (target == root) fail("PATH_OUTSIDE_WORKSPACE", "不能删除工作区根目录")
        if (!target.exists()) fail("NOT_FOUND", "路径不存在: ${target.absolutePath}")
        val recursive = args.optBoolean("recursive", false)
        if (target.isDirectory && !recursive && (target.listFiles()?.isNotEmpty() == true)) {
            fail("DIR_NOT_EMPTY", "目录非空，需 recursive=true: ${target.absolutePath}")
        }
        val removed = if (target.isDirectory) target.deleteRecursively() else target.delete()
        if (!removed) fail("REMOVE_FAILED", "删除失败: ${target.absolutePath}")
        return JSONObject().put("ok", true).put("path", requested)
            .put("removed", true).put("recursive", recursive)
    }

    /** args: {from|src|source|oldPath|path, to|dst|destination|newPath, overwrite?} → {ok, from, to, overwritten}。 */
    private fun fsRename(args: JSONObject): JSONObject {
        val root = workspaceRoot()
        val from = firstNonBlank(args, "from", "src", "source", "oldPath", "path")
        val to = firstNonBlank(args, "to", "dst", "destination", "newPath")
        val src = resolveWithin(from, root)
        val dst = resolveWithin(to, root)
        if (src == root || dst == root) fail("PATH_OUTSIDE_WORKSPACE", "不能移动工作区根目录")
        if (!src.exists()) fail("NOT_FOUND", "源路径不存在: ${src.absolutePath}")
        var overwritten = false
        if (dst.exists()) {
            if (!args.optBoolean("overwrite", false)) fail("ALREADY_EXISTS", "目标已存在: ${dst.absolutePath}")
            if (src.isDirectory || dst.isDirectory) fail("IS_DIRECTORY", "overwrite 仅适用于普通文件")
            if (!dst.delete()) fail("RENAME_FAILED", "无法覆盖目标: ${dst.absolutePath}")
            overwritten = true
        } else {
            val parent = dst.parentFile
            if (parent != null && !parent.isDirectory) fail("NOT_A_DIRECTORY", "目标父目录不存在: ${parent.absolutePath}")
        }
        if (!src.renameTo(dst)) fail("RENAME_FAILED", "移动失败: ${src.absolutePath}")
        return JSONObject().put("ok", true).put("from", from).put("to", to).put("overwritten", overwritten)
    }

    /** args: {path, recursive?} → {ok, path, created, recursive}。 */
    private fun fsMkdir(args: JSONObject): JSONObject {
        val requested = optPath(args, "path")
        val target = resolveWithin(requested, workspaceRoot())
        val recursive = args.optBoolean("recursive", false)
        if (target.exists()) {
            if (target.isDirectory && recursive) {
                return JSONObject().put("ok", true).put("path", requested)
                    .put("created", false).put("recursive", true)
            }
            fail("ALREADY_EXISTS", "路径已存在: ${target.absolutePath}")
        }
        val created = if (recursive) target.mkdirs() else target.mkdir()
        if (!created) fail("MKDIR_FAILED", "创建目录失败: ${target.absolutePath}")
        return JSONObject().put("ok", true).put("path", requested)
            .put("created", true).put("recursive", recursive)
    }

    /**
     * args: {path?, pattern, mode:'glob'|'grep', limit?, include?} →
     * {path, mode, pattern, matches:[{path,line?,lineNumber?,preview?,text?}], truncated, ...}。
     * 只遍历工作区，软链接按 canonical 解析后越界即跳过；目录/文件数、单文件大小、命中数与输出字节均设上限。
     */
    private fun fsSearch(args: JSONObject): JSONObject {
        val root = workspaceRoot()
        val requested = args.optString("path", "").ifBlank { null }
        val searchRoot = if (requested == null) root else resolveWithin(requested, root)
        if (!searchRoot.isDirectory && !searchRoot.isFile) {
            fail("NOT_FOUND", "搜索路径不存在: ${searchRoot.absolutePath}")
        }
        val mode = args.optString("mode", "glob").trim().lowercase(Locale.ROOT)
        if (mode != "glob" && mode != "grep") fail("INVALID_ARGUMENT", "mode 必须是 glob 或 grep")
        val pattern = args.optString("pattern", "")
        if (pattern.isEmpty() || pattern.length > MAX_PATTERN_CHARS) {
            fail("INVALID_ARGUMENT", "pattern 必须是非空且不超过 $MAX_PATTERN_CHARS 字符的字符串")
        }
        if (pattern.contains('\u0000')) fail("INVALID_ARGUMENT", "pattern 含非法字符")
        val includeRaw = args.optString("include", "").ifBlank { null }
        if (includeRaw != null && includeRaw.startsWith("!")) fail("INVALID_ARGUMENT", "include 不支持否定模式")
        val limit = args.optInt("limit", if (mode == "grep") DEFAULT_GREP_LIMIT else DEFAULT_GLOB_LIMIT)
            .coerceIn(1, MAX_SEARCH_LIMIT)

        val spec = if (mode == "grep") {
            SearchSpec(compileRegex(pattern, "grep 表达式非法"), false)
        } else {
            SearchSpec(compileRegex(globToRegex(pattern), "glob 表达式非法"), pattern.contains('/'))
        }
        val include = includeRaw?.let { compileRegex(globToRegex(it), "include 表达式非法") }

        val matches = JSONArray()
        var outputBytes = 0
        var truncated = false
        var scannedDirs = 0
        var scannedFiles = 0
        var skippedFiles = 0

        fun relative(file: File): String = if (file == searchRoot) {
            file.name
        } else {
            runCatching {
                searchRoot.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
            }.getOrDefault(file.name)
        }

        fun addMatch(rel: String, line: Int?, preview: String?): Boolean {
            val approx = rel.toByteArray(Charsets.UTF_8).size +
                (preview?.toByteArray(Charsets.UTF_8)?.size ?: 0) + 64
            if (outputBytes + approx > MAX_SEARCH_OUTPUT_BYTES) {
                truncated = true
                return false
            }
            val item = JSONObject().put("path", rel)
            if (line != null) item.put("line", line).put("lineNumber", line)
            if (preview != null) item.put("preview", preview).put("text", preview)
            matches.put(item)
            outputBytes += approx
            return matches.length() < limit
        }

        if (searchRoot.isFile) {
            scannedFiles = 1
            if (include == null || include.matcher(searchRoot.name).matches()) {
                if (matchesFile(searchRoot, relative(searchRoot), mode, spec, ::addMatch)) truncated = true
            }
        } else {
            val queue = ArrayDeque<File>()
            queue.add(searchRoot)
            val visited = HashSet<String>()
            while (queue.isNotEmpty() && matches.length() < limit && !truncated) {
                val dir = queue.removeFirst()
                val canonical = canonical(dir.absolutePath)
                if (!visited.add(canonical.path)) continue
                if (++scannedDirs > MAX_SEARCH_DIRS) {
                    truncated = true
                    break
                }
                val children = canonical.listFiles() ?: continue
                for (child in children.sortedBy { it.name }) {
                    if (matches.length() >= limit || truncated) break
                    val childCanonical = try { child.canonicalFile } catch (e: Exception) { continue }
                    if (!isInside(childCanonical, root)) continue
                    if (childCanonical.isDirectory) {
                        if (child.name in VCS_DIRS) continue
                        queue.addLast(childCanonical)
                    } else if (childCanonical.isFile) {
                        if (++scannedFiles > MAX_SEARCH_FILES) {
                            truncated = true
                            break
                        }
                        if (childCanonical.length() > MAX_SEARCH_FILE_BYTES) {
                            skippedFiles++
                            truncated = true
                            continue
                        }
                        if (include != null && !include.matcher(childCanonical.name).matches()) continue
                        if (matchesFile(childCanonical, relative(childCanonical), mode, spec, ::addMatch)) truncated = true
                    }
                }
            }
        }
        return JSONObject()
            .put("path", if (requested == null) root.absolutePath else searchRoot.absolutePath)
            .put("mode", mode)
            .put("pattern", pattern)
            .put("matches", matches)
            .put("truncated", truncated || skippedFiles > 0)
            .put("limit", limit)
            .put("scannedDirs", scannedDirs)
            .put("scannedFiles", scannedFiles)
            .put("skippedFiles", skippedFiles)
    }

    private data class SearchSpec(val regex: Pattern, val pathAnchored: Boolean)

    private fun compileRegex(source: String, label: String): Pattern = try {
        Pattern.compile(source)
    } catch (e: PatternSyntaxException) {
        fail("INVALID_PATTERN", "$label: ${e.description}")
    }

    /** 把 DSH glob 转成 Java 正则：双星号加斜杠匹配零层或多层目录，单星号与问号不跨斜杠，花括号转分支。 */
    private fun globToRegex(glob: String): String {
        val out = StringBuilder("^")
        var i = 0
        while (i < glob.length) {
            when {
                glob.startsWith("**/", i) -> { out.append("(?:[^/]+/)*"); i += 3 }
                glob.startsWith("**", i) -> { out.append(".*"); i += 2 }
                glob[i] == '*' -> { out.append("[^/]*"); i++ }
                glob[i] == '?' -> { out.append("[^/]"); i++ }
                glob[i] == '{' -> {
                    val end = glob.indexOf('}', i + 1)
                    if (end < 0) {
                        out.append(Pattern.quote("{"))
                        i++
                    } else {
                        val parts = glob.substring(i + 1, end).split(',')
                        out.append("(?:").append(parts.joinToString("|") { Pattern.quote(it.trim()) }).append(')')
                        i = end + 1
                    }
                }
                glob[i] == '[' -> {
                    val end = glob.indexOf(']', i + 1)
                    if (end < 0) {
                        out.append(Pattern.quote("["))
                        i++
                    } else {
                        out.append(glob, i, end + 1)
                        i = end + 1
                    }
                }
                else -> { out.append(Pattern.quote(glob[i].toString())); i++ }
            }
        }
        return out.append('$').toString()
    }

    /** 返回 true 表示命中上限或该文件被跳过，调用方需要把 truncated 置位。 */
    private fun matchesFile(
        file: File,
        rel: String,
        mode: String,
        spec: SearchSpec,
        addMatch: (String, Int?, String?) -> Boolean,
    ): Boolean {
        if (mode == "glob") {
            val candidate = if (spec.pathAnchored) rel.trimStart('/') else file.name
            if (!spec.regex.matcher(candidate).matches()) return false
            return !addMatch(rel, null, null)
        }
        if (file.length() > MAX_SEARCH_FILE_BYTES) return true
        try {
            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { reader ->
                var lineNo = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    lineNo++
                    if (!spec.regex.matcher(line).find()) continue
                    val preview = if (line.length > MAX_PREVIEW_CHARS) line.take(MAX_PREVIEW_CHARS) + "…" else line
                    if (!addMatch(rel, lineNo, preview)) return true
                }
            }
        } catch (e: Exception) {
            // 单个文件读取失败只跳过，不伪造命中；由 truncated 告知调用方结果不完整。
            return true
        }
        return false
    }

    // ---- permission / admin ----

    /** 复用 DeviceCapabilities；shell 字段以**实测 uid/context** 为准，不再只看端口缓存。 */
    private fun permissionStatus(): JSONObject {
        val status = capabilities.status()
        // 宿主在线时 capabilities.status() 已完成一次强制实测，直接复用，避免双跑 shell。
        if (attachedHost == null) {
            val identity = runCatching { shell.identityStatus(refresh = true) }.getOrDefault(JSONObject())
            val backend = identity.optString("shellBackend", "app-uid")
            status.put("wirelessAdb", backend == "adb-wireless")
            status.put("shellBackend", backend)
            status.put("shellUid", identity.optInt("uid", android.os.Process.myUid()))
            status.put("shellPrivileged", identity.optBoolean("privileged", false))
            status.put("shellSelinuxContext", identity.optString("selinuxContext", ""))
            status.put("shellDegraded", identity.optBoolean("degraded", false))
            status.put("shellDegradedReason", identity.opt("degradedReason"))
            status.put("shellDegradedCode", identity.opt("degradedCode"))
        }
        return status
    }

    /** args: {key|permission|name} → {ok,pending,key}。 */
    private fun permissionRequest(args: JSONObject): JSONObject {
        val key = args.optString("key", "")
            .ifBlank { args.optString("permission", "") }
            .ifBlank { args.optString("name", "") }
            .ifBlank { fail("INVALID_ARGUMENT", "device.permission.request 需要 key/permission") }
        if (key !in PERMISSION_KEYS) return fail("INVALID_ARGUMENT", "未知权限键: $key")
        return capabilities.request(key)
    }

    /** → {active}。 */
    private fun adminStatus(): JSONObject =
        JSONObject().put("active", runCatching { CapabilityManager.isDeviceAdminActive(context) }.getOrDefault(false))

    /**
     * → {ok,active,pending,message}。Android 设备管理员必须由用户在系统页手动确认，
     * 代码不能静默激活，因此这里明确返回 pending=true，而不是假装已激活。
     */
    private fun adminActivate(): JSONObject {
        if (CapabilityManager.isDeviceAdminActive(context)) {
            return JSONObject().put("ok", true).put("active", true).put("pending", false)
                .put("message", "设备管理员已激活")
        }
        CapabilityManager.requestDeviceAdmin(context)
        return JSONObject().put("ok", true).put("active", false).put("pending", true)
            .put("message", "已拉起系统激活页，需用户手动确认")
    }

    // ---- computer_use ----

    private fun accessibility(): DshAccessibilityService {
        if (!AccessibilityState.isUsable(context)) {
            fail(
                "ACCESSIBILITY_UNAVAILABLE",
                "无障碍服务未启用或未连接，请在「设备权限」中开启 DSH 无障碍服务",
            )
        }
        return DshAccessibilityService.instance
            ?: fail("ACCESSIBILITY_UNAVAILABLE", "无障碍服务实例不可用")
    }

    /**
     * 把无障碍服务的结构化结果转成 RPC value：
     *  - 始终输出 code/message（来自 ScreenOpResult.toJson()）；
     *  - 失败时附带 error.{code,message}，LocalDshHost 会把它提升为 RPC 级失败信封；
     *  - 同时保留旧字段 text/clicked/input/action，旧调用方不会因升级失明。
     * 绝不把失败改写成 ok=true。
     */
    private fun screenResult(result: ScreenOpResult, legacy: JSONObject.() -> Unit): JSONObject {
        val out = result.toJson()
        out.apply(legacy)
        if (!result.ok) {
            out.put("error", JSONObject()
                .put("code", result.code.value)
                .put("message", result.message)
                .also { legacy(it) })
        }
        return out
    }

    /**
     * → {ok,code,message,text,...}。
     * 默认只返回紧凑 text（156 节点时完整 snapshot 会让结果翻倍并触发截断）；
     * 只有 args.snapshot=true 才附带结构化节点，供按 index 点击等精确操作使用。
     */
    private fun computerDescribe(args: JSONObject): JSONObject {
        val result = accessibility().describe()
        val includeSnapshot = args.optBoolean("snapshot", false) || args.optBoolean("structured", false)
        return screenResult(result) {
            put("text", result.text ?: "读取屏幕失败：${result.code.value} ${result.message}")
            if (!includeSnapshot) remove("snapshot")
            put("snapshotIncluded", includeSnapshot && result.snapshot != null)
        }
    }

    /** args: {text|label|value} → {ok,code,message,clicked,text,...}。 */
    private fun computerClick(args: JSONObject): JSONObject {
        val text = optText(args)
        val result = accessibility().click(text)
        return screenResult(result) {
            put("clicked", result.ok).put("text", text)
            if (!result.ok) put("message", result.message)
        }
    }

    /** args: {x,y}（屏幕物理像素）→ {ok,code,message,clicked,...}。 */
    private fun computerTapXY(args: JSONObject): JSONObject {
        val x = args.optInt("x", Int.MIN_VALUE)
        val y = args.optInt("y", Int.MIN_VALUE)
        if (x == Int.MIN_VALUE || y == Int.MIN_VALUE) {
            return screenResult(ScreenOpResult(false, ScreenOpCode.INVALID_ARGUMENT, "computer_use.tap 需要整数 x、y（屏幕物理像素）")) {
                put("clicked", false).put("text", "x/y 缺失")
            }
        }
        val result = accessibility().tapXY(x, y)
        return screenResult(result) {
            put("clicked", result.ok).put("text", "tap($x,$y)")
            if (!result.ok) put("message", result.message)
        }
    }

    /** args: {x1,y1,x2,y2,duration?}（屏幕物理像素）→ {ok,code,message,swiped,...}。 */
    private fun computerSwipeXY(args: JSONObject): JSONObject {
        val x1 = args.optInt("x1", Int.MIN_VALUE)
        val y1 = args.optInt("y1", Int.MIN_VALUE)
        val x2 = args.optInt("x2", Int.MIN_VALUE)
        val y2 = args.optInt("y2", Int.MIN_VALUE)
        if (x1 == Int.MIN_VALUE || y1 == Int.MIN_VALUE || x2 == Int.MIN_VALUE || y2 == Int.MIN_VALUE) {
            return screenResult(ScreenOpResult(false, ScreenOpCode.INVALID_ARGUMENT, "computer_use.swipe 需要整数 x1,y1,x2,y2")) {
                put("swiped", false).put("text", "坐标缺失")
            }
        }
        val duration = args.optLong("duration", 300L).coerceIn(50L, 5000L)
        val result = accessibility().swipeXY(x1, y1, x2, y2, duration)
        return screenResult(result) {
            put("swiped", result.ok).put("text", "swipe($x1,$y1)->($x2,$y2)")
            if (!result.ok) put("message", result.message)
        }
    }

    /** args: {text|value} → {ok,code,message,input,text,...}。 */
    private fun computerInput(args: JSONObject): JSONObject {
        val text = optText(args)
        val result = accessibility().input(text)
        return screenResult(result) {
            put("input", result.ok).put("text", text)
            if (!result.ok) put("message", result.message)
        }
    }

    /** → {ok,code,message,action}。 */
    private fun computerGlobal(action: String, globalAction: Int): JSONObject {
        val result = accessibility().global(globalAction)
        return screenResult(result) {
            put("action", action)
            if (!result.ok) put("message", result.message)
        }
    }

    // ---- host.describe ----

    /** 上报 Android 平台、真实 shell 后端与 SAF 工作区。 */
    private fun hostDescribe(): JSONObject {
        val workspace = DirectoryPicker.selectedPath().orEmpty()
        val identity = runCatching { shell.identityStatus() }.getOrDefault(JSONObject())
        val backend = identity.optString("shellBackend", "app-uid")
        val attachmentsMirror = runCatching {
            appContext.getExternalFilesDir(null)?.let { File(it, ".dsh-attachments").absolutePath } ?: ""
        }.getOrDefault("")
        return JSONObject()
            .put("version", "0.0.1")
            .put("cwd", workspace.ifBlank { shell.appHome() })
            .put("home", workspace.ifBlank { DEFAULT_HOME })
            .put("attachedSessions", 0)
            // Android 交接文件已接入 FileActions（show in folder / 默认应用打开 / 另存为）。
            .put("canOpenPath", true)
            .put("platform", "android")
            .put("variant", "dsh-android-local")
            .put("shellBackend", backend)
            .put("shellUid", identity.optInt("uid", android.os.Process.myUid()))
            .put("shellPrivileged", identity.optBoolean("privileged", false))
            .put("shellMeasuredAtMs", identity.optLong("measuredAtMs", 0L))
            .put("lastExecBackend", identity.optString("lastExecBackend", backend))
            .put("lastExecAtMs", identity.optLong("lastExecAtMs", identity.optLong("measuredAtMs", 0L)))
            .put("workspaceDevicePath", workspace.ifBlank { JSONObject.NULL })
            .put("attachmentsDevicePath", attachmentsMirror)
            .put("pathMapping", "/dsh/<workspace-alias> -> $workspace；/dsh/home/attachments -> $attachmentsMirror；" +
                "/dsh/home|tmp|config|node_modules 其余路径为镜像 VFS，设备不可见")
            .put("deviceShell", true)
            .put("workspace", workspace)
    }

    /** → Android 版本/ABI/工作区/设备管理员/无线调试等状态；不含任何密钥或凭据。 */
    private fun deviceInfo(): JSONObject {
        val workspace = DirectoryPicker.selectedPath()
        val identity = runCatching { shell.identityStatus() }.getOrDefault(JSONObject())
        val backend = identity.optString("shellBackend", "app-uid")
        val abis = JSONArray()
        Build.SUPPORTED_ABIS.forEach { abis.put(it) }
        val appVersion = runCatching {
            @Suppress("DEPRECATION")
            appContext.packageManager.getPackageInfo(appContext.packageName, 0).versionName
        }.getOrDefault(null)
        fun safe(block: () -> Boolean): Boolean = try { block() } catch (e: Exception) { false }
        return JSONObject()
            .put("platform", "android")
            .put("variant", "dsh-android-local")
            .put("androidVersion", Build.VERSION.RELEASE)
            .put("sdkInt", Build.VERSION.SDK_INT)
            .put("brand", Build.BRAND)
            .put("manufacturer", Build.MANUFACTURER)
            .put("model", Build.MODEL)
            .put("device", Build.DEVICE)
            .put("abi", Build.SUPPORTED_ABIS.firstOrNull().orEmpty())
            .put("abis", abis)
            .put("appVersion", appVersion ?: JSONObject.NULL)
            .put("workspace", workspace ?: JSONObject.NULL)
            .put("hasWorkspace", workspace != null)
            .put("workspaceFileBacked", workspace?.let { !isContentUri(it) } ?: false)
            .put("cwd", workspace ?: shell.appHome())
            .put("deviceAdmin", safe { CapabilityManager.isDeviceAdminActive(appContext) })
            .put("developerOptionsEnabled", safe { CapabilityManager.isDeveloperOptionsEnabled(appContext) })
            .put("wirelessDebuggingEnabled", safe { CapabilityManager.isWirelessDebuggingEnabled(appContext) })
            .put("shellBackend", backend)
            .put("shellUid", identity.optInt("uid", android.os.Process.myUid()))
            .put("shellMeasuredAtMs", identity.optLong("measuredAtMs", 0L))
            .put("lastExecBackend", identity.optString("lastExecBackend", backend))
            .put("lastExecUid", identity.optInt("lastExecUid", identity.optInt("uid", android.os.Process.myUid())))
            .put("lastExecAtMs", identity.optLong("lastExecAtMs", identity.optLong("measuredAtMs", 0L)))
            .put("wirelessAdbConnected", backend == "adb-wireless")
            .put("accessibility", safe { AccessibilityState.isUsable(appContext) })
    }

    // ---- 插件市场索引源 ----

    /**
     * 整体替换用户索引源。只接受 HTTP(S) 地址——设备上无法本地 clone Git 仓库，也无法读取
     * `file://` 路径；明确拒绝而不是静默写入。固定的 overlay 目录不经过这里，由 Worker 合成。
     * args: {urls:[string,...]} → {ok,sources:[{id,url,type,enabled},...]}。
     */
    private fun marketIndexSet(args: JSONObject): JSONObject {
        val urls = args.optJSONArray("urls")
            ?: fail("INVALID_ARGUMENT", "pluginMarket/setIndexes 需要 urls 数组")
        if (urls.length() > MAX_MARKET_INDEXES) {
            fail("TOO_MANY_INDEXES", "索引源最多 $MAX_MARKET_INDEXES 个")
        }
        for (i in 0 until urls.length()) {
            val url = urls.optString(i, "").trim()
            if (url.isEmpty()) continue
            val lower = url.lowercase(Locale.ROOT)
            if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
                fail("UNSUPPORTED_INDEX_SOURCE", "设备端仅支持 HTTP(S) 索引源：$url")
            }
        }
        val sources = marketIndexes.set(urls)
        return JSONObject().put("ok", true).put("sources", sources)
    }

    // ---- 工作区边界 ----

    /**
     * VFS 路径 ↔ Android 真实路径映射。
     *
     * DSH 有两套可见域：`/dsh/<workspace>`（如 /dsh/mods、/dsh/workspace）
     * 经 SAF 落到真实目录（如 /storage/emulated/0/mods）；而 `/dsh/home`、
     * `/dsh/tmp`、`/dsh/config`、`/dsh/node_modules` 是**镜像内 VFS**，
     * 只存在于 worker 持久化文件里，设备 shell/SAF 工具天然看不到。
     * 以前越界只报「路径越出 SAF 工作区」，模型会误以为文件不存在。
     */
    private fun pathResolve(args: JSONObject): JSONObject {
        val raw = args.optString("path", "").trim()
        if (raw.isEmpty()) fail("INVALID_ARGUMENT", "device.path.resolve 需要 path")
        val workspace = runCatching { workspaceRoot() }.getOrNull()
        val relative = DeviceWorkspacePaths.workspaceRelative(raw)
        val imageRoot = DeviceWorkspacePaths.imageRoot(raw)
        val isAbsolute = raw.startsWith("/") || WINDOWS_DRIVE.matches(raw)
        // F6：相对路径先按工作区根归一化再判定；绝对路径若落在工作区内也应识别为
        // workspace（文件工具可见），而不是一律 unknown/device-absolute。
        if (workspace != null && (relative != null || !isAbsolute)) {
            val rel = relative ?: raw
            val target = try {
                if (rel.isEmpty() || rel == ".") workspace else File(workspace, rel).canonicalFile
            } catch (e: Exception) {
                fail("PATH_INVALID", "无法解析路径 $raw: ${e.message}")
            }
            val inside = isInside(target, workspace)
            return JSONObject()
                .put("vfsPath", raw)
                .put("kind", if (inside) "workspace" else "outside-workspace")
                .put("devicePath", target.absolutePath)
                .put("workspaceRoot", workspace.absolutePath)
                .put("visibleToDeviceShell", inside)
                .put("visibleToFileTools", inside)
                .put("hint", if (inside) null else "路径穿越到工作区外，文件工具拒绝访问")
        }
        if (imageRoot != null) {
            return JSONObject()
                .put("vfsPath", raw)
                .put("kind", "image-vfs")
                .put("imageRoot", imageRoot)
                .put("devicePath", JSONObject.NULL)
                .put("workspaceRoot", workspace?.absolutePath ?: JSONObject.NULL)
                .put("visibleToDeviceShell", false)
                .put("visibleToFileTools", false)
                .put("hint", "该路径属于 DSH 镜像 VFS（$imageRoot），不会自动同步到 Android 文件系统。" +
                    "设备 shell 与 device.fs.* 看不到它；如需用设备工具处理，先把文件复制到" +
                    "工作区（read 读取内容后 write 到 /dsh/workspace/...）。附件原始字节还可通过" +
                    " read 的 binary 结果或会话附件对象获取。")
        }
        if (workspace != null && isAbsolute) {
            val target = try { File(raw).canonicalFile } catch (e: Exception) { null }
            if (target != null && isInside(target, workspace)) {
                return JSONObject()
                    .put("vfsPath", raw)
                    .put("kind", "workspace")
                    .put("devicePath", target.absolutePath)
                    .put("workspaceRoot", workspace.absolutePath)
                    .put("visibleToDeviceShell", true)
                    .put("visibleToFileTools", true)
                    .put("hint", null)
            }
        }
        return JSONObject()
            .put("vfsPath", raw)
            .put("kind", if (raw.startsWith("/storage/") || raw.startsWith("/data/")) "device-absolute" else "unknown")
            .put("devicePath", raw)
            .put("workspaceRoot", workspace?.absolutePath ?: JSONObject.NULL)
            .put("visibleToDeviceShell", true)
            .put("visibleToFileTools", false)
            .put("hint", if (workspace != null && !isInside(File(raw), workspace))
                "这是设备真实路径，但不在当前 SAF 工作区内：文件工具不可见；" +
                    "提权 shell（adb-wireless）可读，app-uid 仅能读应用可访问的公共目录。"
            else null)
    }

    private fun workspaceRoot(): File {
        val selected = DirectoryPicker.selectedPath()?.trim()
            ?: fail("WORKSPACE_NOT_SELECTED", "尚未选择工作区，请先在设置中选择设备文件夹")
        if (isContentUri(selected)) {
            fail("WORKSPACE_NOT_FILE_BACKED", "当前工作区是 SAF URI（$selected），不支持直接文件读写")
        }
        val root = canonical(selected)
        if (!root.isDirectory) fail("WORKSPACE_UNAVAILABLE", "工作区目录不可访问: ${root.absolutePath}")
        return root
    }

    /** 绝对路径、相对（工作区）路径与 VFS 工作区别名都接受；canonical 后必须仍在 root 内，软链接无法越界。 */
    private fun resolveWithin(raw: String, root: File): File {
        if (raw.contains('\u0000')) fail("PATH_INVALID", "路径含非法字符")
        // 直连 RPC 可能把 /dsh/<name> 或 /dsh/workspace 原样传来；先归一成工作区相对
        // 路径，再和 Worker 适配器发出的相对路径走同一套 canonical 边界校验。
        val mapped = DeviceWorkspacePaths.workspaceRelative(raw) ?: raw
        val candidate = if (mapped.isEmpty() || mapped == ".") {
            root
        } else if (mapped.startsWith("/") || WINDOWS_DRIVE.matches(mapped)) {
            File(mapped)
        } else {
            File(root, mapped)
        }
        val resolved = canonical(candidate.absolutePath)
        if (!isInside(resolved, root)) {
            fail("PATH_OUTSIDE_WORKSPACE", DeviceWorkspacePaths.outsideWorkspaceMessage(raw))
        }
        return resolved
    }

    private fun canonical(path: String): File = try {
        File(path).canonicalFile
    } catch (e: Exception) {
        fail("PATH_INVALID", "无法解析路径 $path: ${e.message ?: e.javaClass.simpleName}")
    }

    /** 边界判定一律用 canonical 后的路径，并做分段比较，禁止裸 startsWith。 */
    private fun isInside(target: File, root: File): Boolean {
        val base = root.path.trimEnd(File.separatorChar)
        val path = target.path.trimEnd(File.separatorChar)
        return path == base || path.startsWith(base + File.separator)
    }

    private fun isContentUri(path: String): Boolean =
        path.startsWith("content://", ignoreCase = true)

    private fun optPath(args: JSONObject, key: String): String =
        args.optString(key, "").trim().ifBlank { fail("INVALID_ARGUMENT", "device.fs.* 需要 $key") }

    /** 按优先级取第一个非空参数，用于兼容 rename 的常见别名。 */
    private fun firstNonBlank(args: JSONObject, vararg keys: String): String {
        for (key in keys) {
            val value = args.optString(key, "").trim()
            if (value.isNotEmpty()) return value
        }
        fail("INVALID_ARGUMENT", "缺少参数: ${keys.joinToString("/")}")
    }

    private fun optText(args: JSONObject): String =
        args.optString("text", "")
            .ifBlank { args.optString("label", "") }
            .ifBlank { args.optString("value", "") }
            .ifBlank { fail("INVALID_ARGUMENT", "computer_use 需要 text/label/value") }

    private fun readRange(file: File, offset: Long, length: Int): ByteArray {
        if (length == 0) return ByteArray(0)
        try {
            FileInputStream(file).use { input ->
                var remaining = offset
                while (remaining > 0L) {
                    val skipped = input.skip(remaining)
                    if (skipped <= 0L) break
                    remaining -= skipped
                }
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(16 * 1024)
                var left = length
                while (left > 0) {
                    val n = input.read(chunk, 0, minOf(chunk.size, left))
                    if (n < 0) break
                    buffer.write(chunk, 0, n)
                    left -= n
                }
                return buffer.toByteArray()
            }
        } catch (e: Exception) {
            fail("READ_FAILED", "读取失败: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---- 错误信封 ----

    private class BridgeException(val code: String, message: String) : Exception(message)

    private fun fail(code: String, message: String): Nothing = throw BridgeException(code, message)

    private fun error(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))

    companion object {
        /** 与 DeviceCapabilities.status() 的键保持一致，拒绝任意键跳进设置页。 */
        private val PERMISSION_KEYS = setOf(
            "accessibility", "deviceAdmin", "storage", "notifications", "camera", "microphone",
            "media", "overlay", "installUnknown", "wirelessAdb", "wirelessPairing", "developerOptions",
        )
        private val SUPPORTED = setOf(
            "device.shell.exec",
            "device.fs.list", "device.fs.read", "device.fs.write",
            "device.fs.stat", "device.fs.remove", "device.fs.rename",
            "device.fs.mkdir", "device.fs.search",
            "device.permission.status", "device.permission.request",
            "device.admin.status", "device.admin.activate",
            "computer_use.describe", "computer_use.click", "computer_use.input",
            "computer_use.tap", "computer_use.swipe",
            "computer_use.home", "computer_use.back", "device.screen.capture",
            "device.image.info", "device.image.transform",
            "device.archive.list", "device.archive.extract",
            "device.runtime.status", "device.runtime.install", "device.runtime.exec",
            "host.describe", "device.info", "device.path.resolve",
            "vcs.init", "vcs.status", "vcs.commit", "vcs.diff", "vcs.log", "vcs.restore",
            "index.build", "index.search", "index.status",
            "job.list", "job.start",
            "pluginMarket/getIndexes", "pluginMarket/setIndexes",
        )
        private val WINDOWS_DRIVE = Regex("^[A-Za-z]:[\\\\/].*")
        private val ENV_NAME = Regex("^[A-Za-z_][A-Za-z0-9_]*$")
        private val VCS_DIRS = setOf(".git", ".svn", ".hg", ".bzr", ".jj", ".sl", ".dsh-vcs")
        private const val DEFAULT_TIMEOUT_MS = 120_000
        private const val MAX_TIMEOUT_MS = 600_000
        private const val MAX_ENTRIES = 2_000
        private const val MAX_READ_BYTES = 8 * 1024 * 1024
        private const val MAX_WRITE_BYTES = 8 * 1024 * 1024
        private const val DEFAULT_HOME = "/storage/emulated/0"
        private const val MAX_STREAM_CHARS = 128 * 1024
        private const val MAX_ENV_ENTRIES = 64
        private const val MAX_ENV_VALUE_CHARS = 8 * 1024
        private const val MAX_ENV_PREFIX_CHARS = 32 * 1024
        private const val MAX_PATTERN_CHARS = 4 * 1024
        private const val DEFAULT_GLOB_LIMIT = 100
        private const val DEFAULT_GREP_LIMIT = 250
        private const val MAX_SEARCH_LIMIT = 1_000
        private const val MAX_SEARCH_DIRS = 5_000
        private const val MAX_SEARCH_FILES = 20_000
        private const val MAX_SEARCH_FILE_BYTES = 2 * 1024 * 1024
        private const val MAX_SEARCH_OUTPUT_BYTES = 256 * 1024
        private const val MAX_PREVIEW_CHARS = 2_000
        private const val MAX_MARKET_INDEXES = 64
    }
}
