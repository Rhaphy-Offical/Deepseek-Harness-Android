package ai.deepseek.dsh.android.host

import android.content.Context
import android.system.Os
import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * app-uid 原生运行时（无需无线调试也能跑 node/python）。
 *
 * Android 10+ 的 W^X 限制只禁 app_data_file 的 exec；nativeLibraryDir
 * （/data/app/…/lib/arm64）由系统从 APK jniLibs 解压，实测为 0755 +
 * apk_data_file，untrusted_app 可以直接 exec（真机 Android 15 验证：
 * exec 通过权限检查）。因此把 node/python3.14 及其依赖闭包以 lib*.so
 * 命名打进 jniLibs（build.gradle 开 useLegacyPackaging），即可获得
 * app-uid 下的真实执行能力。
 *
 * 依赖解析：ELF 的 DT_NEEDED 用的是带版本 soname（libz.so.1 等），这类
 * 文件名不以 .so 结尾、不会被系统解压，所以 jniLibs 里统一重命名为
 * lib*_so_N.so，运行时再按 assets/app-runtime-map.txt 在私有目录建
 * 「soname → nativeLibraryDir 实体」的符号链接目录（shimlib），用
 * LD_LIBRARY_PATH 指过去。符号链接目标落在 nativeLibraryDir，exec/dlopen
 * 的 SELinux 检查按目标标签放行。
 *
 * Python 标准库/pip/npm 的 JS 树等非 ELF 内容仍从 assets/runtime.tar
 * 解压到私有目录（只读不执行，不受 W^X 影响）。
 */
object AppNativeRuntime {
    private const val TAG = "AppNativeRuntime"
    private const val MAP_ASSET = "app-runtime-map.txt"
    private const val TARBALL_ASSET = "runtime.tar"
    private const val RUNTIME_FORMAT = "symlink-env-v4"

    private var appContext: Context? = null
    private val lock = Any()

    @Volatile
    private var ready = false

    @Volatile
    private var lastError: String? = null

    /** 幂等；构造后台预热线程，让第一条命令到来前尽量完成解压+建链。 */
    fun init(context: Context) {
        synchronized(lock) {
            if (appContext != null) return
            appContext = context.applicationContext ?: context
        }
        Thread({ ensureReady() }, "app-native-runtime").apply { isDaemon = true }.start()
    }

    fun isReady(): Boolean = ready

    fun rootDir(): File? = appContext?.let { File(it.filesDir, "dsh-runtime") }

    fun nativeLibDir(): String =
        appContext?.applicationInfo?.nativeLibraryDir.orEmpty()

    /** APK 是否带原生运行时（旧 APK/其他 ABI 缺失时为 false）。 */
    fun packaged(): Boolean {
        val dir = nativeLibDir()
        return dir.isNotEmpty() &&
            File(dir, "libnode.so").isFile && File(dir, "libpython3_14.so").isFile
    }

    /** 供状态接口上报。 */
    fun statusJson(): JSONObject = JSONObject()
        .put("packaged", packaged())
        .put("ready", ready)
        .put("root", rootDir()?.absolutePath ?: "")
        .put("nativeLibDir", nativeLibDir())
        .apply { lastError?.let { put("error", it) } }

    /**
     * 把原生运行时环境写进子进程环境变量（ProcessBuilder.environment()）。
     * 未就绪返回 false，调用方自行决定是否先 [ensureReady]。
     */
    fun applyEnv(env: MutableMap<String, String>, includeLibraryPath: Boolean = true): Boolean {
        if (!ready) return false
        val root = rootDir() ?: return false
        val rt = root.absolutePath
        val bin = File(root, "bin").absolutePath
        val shim = File(root, "shimlib").absolutePath
        val cert = File(root, "etc/tls/cert.pem").absolutePath
        val oldPath = env["PATH"]
        env["PATH"] = if (oldPath.isNullOrBlank()) "$bin:/system/bin:/system/xbin" else "$bin:$oldPath"
        // F5/F10：只有明确要执行运行时的调用方才注入 LD_LIBRARY_PATH；交互 shell
        // （PersistentShell / TerminalStreamService）传 false 并由 shellFunctions()
        // 在每条运行时命令上单独设环境，curl/screencap 等系统二进制保持干净。
        if (includeLibraryPath) {
            val oldLd = env["LD_LIBRARY_PATH"]
            env["LD_LIBRARY_PATH"] = if (oldLd.isNullOrBlank()) shim else "$shim:$oldLd"
        } else {
            env.remove("LD_LIBRARY_PATH")
            env.remove("LD_PRELOAD")
        }
        env["PYTHONHOME"] = rt
        env["DSH_APP_ROOT"] = rt
        env["DSH_APP_LIB"] = shim
        env["SSL_CERT_FILE"] = cert
        env["NODE_EXTRA_CA_CERTS"] = cert
        env["PIP_CACHE_DIR"] = "$rt/.cache/pip"
        env["npm_config_cache"] = "$rt/.npm"
        return true
    }

    /**
     * 交互 shell 用的运行时命令包装函数（mksh 函数定义，写入 shell stdin）。
     * 每个函数只对自身 env 进程注入 LD_LIBRARY_PATH / PYTHONHOME，shell 本身的
     * 环境保持干净：同会话随后执行 /system/bin/curl、screencap 不会加载运行时旧库。
     */
    fun shellFunctions(): String {
        if (!ready) return ""
        val root = rootDir()?.absolutePath ?: return ""
        val shim = File(root, "shimlib").absolutePath
        val cert = File(root, "etc/tls/cert.pem").absolutePath
        val bin = File(root, "bin").absolutePath
        val npmCli = "$root/lib/node_modules/npm/bin/npm-cli.js"
        val npxCli = "$root/lib/node_modules/npm/bin/npx-cli.js"
        return "" +
            "node() { env LD_LIBRARY_PATH=\"$shim\" HOME=\"$root\" NODE_EXTRA_CA_CERTS=\"$cert\" \"$bin/node\" \"${'$'}@\"; }\n" +
            "python3.14() { env LD_LIBRARY_PATH=\"$shim\" PYTHONHOME=\"$root\" SSL_CERT_FILE=\"$cert\" PIP_CACHE_DIR=\"$root/.cache/pip\" \"$bin/python3.14\" \"${'$'}@\"; }\n" +
            "python3() { python3.14 \"${'$'}@\"; }\n" +
            "python() { python3.14 \"${'$'}@\"; }\n" +
            "pip() { python3.14 -m pip \"${'$'}@\"; }\n" +
            "pip3() { python3.14 -m pip \"${'$'}@\"; }\n" +
            "pip3.14() { python3.14 -m pip \"${'$'}@\"; }\n" +
            "npm() { env LD_LIBRARY_PATH=\"$shim\" HOME=\"$root\" NODE_EXTRA_CA_CERTS=\"$cert\" \"$bin/node\" \"$npmCli\" \"${'$'}@\"; }\n" +
            "npx() { env LD_LIBRARY_PATH=\"$shim\" HOME=\"$root\" NODE_EXTRA_CA_CERTS=\"$cert\" \"$bin/node\" \"$npxCli\" \"${'$'}@\"; }\n"
    }

    /** 就绪即返回；否则执行安装（解压数据树 + 建符号链接），结果缓存在 [ready]/[lastError]。 */
    fun ensureReady(): JSONObject = synchronized(lock) {
        if (ready) return JSONObject().put("ready", true).put("root", rootDir()?.absolutePath ?: "")
        val ctx = appContext ?: return JSONObject().put("ready", false).put("error", "未初始化")
        if (!packaged()) {
            lastError = "APK 未内置原生运行时（jniLibs 缺失）"
            return JSONObject().put("ready", false).put("error", lastError)
        }
        try {
            doEnsure(ctx)
            ready = true
            lastError = null
            JSONObject().put("ready", true).put("root", rootDir()?.absolutePath ?: "")
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "ensureReady failed", e)
            JSONObject().put("ready", false).put("error", lastError)
        }
    }

    private fun doEnsure(ctx: Context) {
        val root = rootDir() ?: return
        val native = File(nativeLibDir())
        // 格式版本参与标记：升级为「包装器 + 隔离 LD_LIBRARY_PATH」后旧安装结构
        // 必须重建一次，否则已存在的 .app-ready 会让旧符号链接继续走系统库污染路径。
        val stamp = "${RUNTIME_FORMAT}|${native.absolutePath}|${ai.deepseek.dsh.android.BuildConfig.VERSION_CODE}"
        val marker = File(root, ".app-ready")
        if (marker.readTextOrNull() == stamp) return

        val entries = readMap(ctx)
        require(entries.isNotEmpty()) { "app-runtime-map.txt 缺失或为空" }

        // 1) 数据树（stdlib/pip/npm JS/证书）：整包解压后删除已由 jniLibs 承载的 ELF。
        if (!File(root, "lib/python3.14/ssl.py").isFile) {
            extractTarball(ctx, root)
        }
        for ((type, orig, packaged) in entries) {
            when (type) {
                "L" -> unlinkQuietly(File(root, "lib/$orig"))
                "A" -> unlinkQuietly(File(root, "lib/$orig"))
                "D" -> unlinkQuietly(File(root, "lib/python3.14/lib-dynload/$orig"))
                "B" -> unlinkQuietly(File(root, "bin/$orig"))
            }
            // packaged 文件在旧一次安装里可能没打过（升级中途失败）：缺失即视为不可修复。
            if (!File(native, packaged).isFile) {
                throw IllegalStateException("nativeLibraryDir 缺少 $packaged（安装不完整，请重装 APK）")
            }
        }

        // 2) shimlib：soname → nativeLibraryDir 实体，供 LD_LIBRARY_PATH 解析 DT_NEEDED。
        val shimlib = File(root, "shimlib").apply { mkdirs() }
        // 3) lib-dynload：python 按 PYTHONHOME 路径 dlopen 扩展模块。
        val dynload = File(root, "lib/python3.14/lib-dynload").apply { mkdirs() }
        // 4) bin：裸命令入口（symlink 到 nativeLibraryDir，exec 按目标标签放行）。
        //    清空重建：tar 里其余 Termux 工具在 app_data_file 下不可执行，
        //    留在 PATH 里只会制造 126 假象。
        val bin = File(root, "bin")
        bin.deleteRecursively()
        bin.mkdirs()
        for ((type, orig, packaged) in entries) {
            val target = File(native, packaged)
            val link = when (type) {
                "L", "A" -> File(shimlib, orig)
                "D" -> File(dynload, orig)
                // app_data_file 上的 shell 脚本对 untrusted_app 不可执行（SELinux W^X，
                // 实测 Permission denied）；必须保持指向 nativeLibraryDir 的符号链接，
                // 库路径改由调用层只对运行时命令注入（见 NativeRuntime.commandUsesRuntime）。
                "B" -> File(bin, orig)
                else -> continue
            }
            relink(target, link)
        }

        // 4.5) pip3.14 别名：assets 的 bin 映射只有 pip/pip3；bash/交互 shell 里
        //      直接敲 pip3.14 也应可用（与 pip3 指向同一真实 ELF）。
        runCatching {
            val pip3 = File(bin, "pip3")
            val pip314 = File(bin, "pip3.14")
            if (pip3.exists() && !pip314.exists()) {
                Os.symlink(Os.readlink(pip3.absolutePath), pip314.absolutePath)
            }
        }

        // 5) pip 的 vendored certifi 在 Termux 树里是指向不存在路径的 symlink，
        //    替换为随包证书，否则 app-uid 下 pip install 会 SSL 校验失败。
        val cert = File(root, "etc/tls/cert.pem")
        if (cert.isFile) {
            relink(cert, File(root, "lib/python3.14/site-packages/pip/_vendor/certifi/cacert.pem"))
        }
        marker.writeText(stamp)
        Log.i(TAG, "app native runtime ready: ${root.absolutePath}")
    }

    /** 清单行：`TYPE<TAB>origName<TAB>packagedName`。 */
    private fun readMap(ctx: Context): List<Triple<String, String, String>> = try {
        ctx.assets.open(MAP_ASSET).bufferedReader().useLines { lines ->
            lines.map { it.trimEnd('\n', '\r') }
                .filter { it.length > 2 && !it.startsWith("#") }
                .map { it.split('\t') }
                .filter { it.size == 3 }
                .map { Triple(it[0], it[1], it[2]) }
                .toList()
        }
    } catch (e: Exception) {
        emptyList()
    }

    private fun extractTarball(ctx: Context, root: File) {
        root.mkdirs()
        val tar = File(ctx.cacheDir, "app-runtime.tar")
        tar.parentFile?.mkdirs()
        ctx.assets.open(TARBALL_ASSET).use { input ->
            tar.outputStream().use { output -> input.copyTo(output) }
        }
        val process = ProcessBuilder(
            "/system/bin/sh", "-c",
            "mkdir -p ${root.absolutePath} && /system/bin/tar -xf ${tar.absolutePath} -C ${root.absolutePath}",
        ).redirectErrorStream(true).start()
        val out = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(300, java.util.concurrent.TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("解压 runtime.tar 超时")
        }
        if (process.exitValue() != 0) {
            throw IllegalStateException("解压 runtime.tar 失败(exit=${process.exitValue()}): ${out.take(300)}")
        }
        tar.delete()
    }

    private fun relink(target: File, link: File) {
        unlinkQuietly(link)
        link.parentFile?.mkdirs()
        try {
            Os.symlink(target.absolutePath, link.absolutePath)
        } catch (e: Exception) {
            throw IllegalStateException("创建符号链接失败 ${link.name} -> ${target.name}: ${e.message}")
        }
    }

    private fun unlinkQuietly(f: File) {
        // File.delete 对 symlink 删除的是链接本身，不跟随目标。
        runCatching { f.delete() }
    }

    private fun File.readTextOrNull(): String? = try { if (isFile) readText() else null } catch (_: Exception) { null }
}
