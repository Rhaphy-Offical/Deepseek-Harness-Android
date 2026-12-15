package ai.deepseek.dsh.android.host

import android.content.Context
import android.system.Os
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Real Node.js and CPython runtimes for aarch64 Android.
 *
 * Android denies an untrusted_app exec permission on ELF files under its own
 * private directory, so the runtime is installed into /data/local/tmp and
 * executed through the caller-supplied privileged shell (wireless ADB, uid
 * 2000). The prefix is a trimmed Termux usr tree shipped in APK assets.
 */
class NativeRuntime(
    private val context: Context,
    private val shellExec: (String, Int) -> DeviceShell.Result,
) {

    /** Callback used to ensure the privileged channel is live before install. */
    var ensurePrivileges: (() -> Boolean)? = null

    /** C/C++ 工具链（提权通道下的 pip 编译环境）；由桥注入。 */
    var toolchain: ToolchainInstaller? = null

    private val prefix = File(PREFIX_PATH)
    private val bin: File get() = File(prefix, "bin")
    private val lib: File get() = File(prefix, "lib")
    /** Public staging: the privileged shell cannot read the app's private dir. */
    private val staging = File("/storage/emulated/0/.dsh-runtime-staging")
    private val lock = Any()

    companion object {
        const val PREFIX_PATH = "/data/local/tmp/dsh-runtime"

        /** 会被映射到运行时全路径的首命令；其余命令按原样交给 shell。 */
        private val RUNTIME_COMMANDS = setOf(
            "node", "npm", "npx", "python", "python3", "python3.14", "pip", "pip3",
        )

        /**
         * 真 ELF 判定：node/python3.14 必须以 \u007fELF 开头。历史上 bin/python3.14 曾被
         * 安装脚本自己写穿的 shim 覆盖（symlink 重定向），isFile() 恒真但解释器已经
         * 变成自引用 shell 脚本——exec 后 sh 死循环解析二进制，外部看就是无限挂起。
         * @return true=确凿完好；false=读到了非 ELF（确凿损坏）；null=无法判定（通道不可用）。
         */
        fun verifyElfMagic(exec: (String, Int) -> DeviceShell.Result): Boolean? {
            val p = PREFIX_PATH
            // bin/node 与 bin/python3.14 现在是设置隔离环境的 sh 包装器；真实 ELF 在
            // bin/*.real。曾校验包装器文本误判损坏 → 每次自愈都重装（F7 抖动）。
            val r = exec(
                "head -c 4 $p/bin/node.real 2>/dev/null; head -c 4 $p/bin/python3.14.real 2>/dev/null", 10_000)
            return when {
                r.stdout == "ELFELF" -> true
                r.stdout.isEmpty() -> null
                else -> false
            }
        }

        /**
         * 运行时可用时返回 env 前缀（PATH/LD_LIBRARY_PATH/证书/缓存），否则 null。
         * 供 DeviceShell 给所有 shell 后端注入，裸命令行为与全路径一致。
         *
         * 必须用 `export` 而不是 `VAR=x cmd` 前缀：`VAR=x a; b` 里赋值只绑定 a，
         * 复合命令的其余部分拿不到 PATH；export 在同一 shell 进程内对整行生效。
         * （嵌套 `sh -c` 仍会重置 PATH——Android mksh 启动时强制设默认值，
         * LD_LIBRARY_PATH 不受影响，这是平台限制，随平台行为告知。）
         *
         * @param executable 调用方已实测当前后端可执行该前缀。false 时绝不把
         *   /data/local/tmp/dsh-runtime/bin 塞进 PATH：untrusted_app 对该目录
         *   没有执行权限，塞进去只会让裸 node/python 报 126 而不是明确的降级说明。
         */
        /**
         * 命令是否真的在调用运行时（node/npm/npx/python/pip）或其路径。
         * F5/F10：只有这些命令才注入 LD_LIBRARY_PATH；系统二进制保持干净环境。
         */
        fun commandUsesRuntime(command: String): Boolean {
            if (!File(PREFIX_PATH, "bin/node").isFile && !AppNativeRuntime.isReady()) return false
            if (command.contains(PREFIX_PATH) || command.contains("dsh-runtime")) return true
            return Regex("""(?:^|[\s;|&()`])(node|npm|npx|python3?(?:\.14)?|pip3?(?:\.14)?)(?=$|[\s;|&()`])""")
                .containsMatchIn(command)
        }

        /** 仅对运行时命令导出的库/Python 路径（F5/F10 的隔离点）。 */
        fun runtimeLibraryEnv(): String {
            val p = if (File(PREFIX_PATH, "bin/node.real").isFile) PREFIX_PATH
            else AppNativeRuntime.rootDir()?.absolutePath ?: PREFIX_PATH
            val lib = if (p == PREFIX_PATH) "$p/lib" else "$p/shimlib"
            return "export LD_LIBRARY_PATH=$lib; export PYTHONHOME=$p; "
        }

        fun shellEnvPrefix(executable: Boolean = true): String? {
            if (!executable) return null
            if (!File(PREFIX_PATH, "bin/node").isFile) return null
            val p = PREFIX_PATH
            // 不导出 LD_LIBRARY_PATH：它是进程级全局变量，会把运行时自带旧
            // libcrypto / libunwindstack 强塞给 /system/bin/curl、screencap 等系统
            // 二进制（CANNOT LINK EXECUTABLE ...: F5/F10）。运行时包装器只在自己
            // exec 真实 ELF 前设置 LD_LIBRARY_PATH，系统命令保持干净环境。
            return "export PATH=$p/bin:/system/bin:/system/xbin; " +
                "export HOME=$p; " +
                "export SSL_CERT_FILE=$p/etc/tls/cert.pem NODE_EXTRA_CA_CERTS=$p/etc/tls/cert.pem; " +
                "export PIP_CACHE_DIR=$p/.cache/pip npm_config_cache=$p/.npm; "
        }
    }

    /** 部署运行时前缀；已完好时直接返回状态，损坏（非 ELF/缺失）时强制重装。 */
    /** 运行时是否已按当前格式（*.real + 入口包装器含 pip3.14 + pip 包）完整安装。 */
    private fun runtimeFilesPresent(): Boolean =
        File(bin, "node.real").isFile && File(bin, "python3.14.real").isFile &&
            File(bin, "node").isFile && File(bin, "python3.14").isFile && File(bin, "pip3.14").isFile &&
            File(lib, "python3.14/site-packages/pip").isDirectory

    fun ensureInstalled(): JSONObject = synchronized(lock) {
        val filesPresent = runtimeFilesPresent()
        if (filesPresent) {
            when (verifyElfMagic { cmd, t -> shellExec(cmd, t) }) {
                true -> return@synchronized status(probe = false)
                // 通道不可用导致无法判定：接受 isFile 事实，但如实标注未校验。
                null -> return@synchronized status(probe = false).put("verified", false)
                false -> { /* ELF 头不对：继续走重装修复 */ }
            }
        }
        ensurePrivileges?.invoke()
        try {
            // Stage one tar in public storage, then let the privileged shell
            // extract it. tar preserves symlinks and avoids per-file asset
            // copying, which breaks on symlinked stdlib entries.
            val tarAsset = "runtime.tar"
            val tarFile = File(staging, "runtime.tar")
            staging.mkdirs()
            context.assets.open(tarAsset).use { input: InputStream ->
                FileOutputStream(tarFile).use { output -> input.copyTo(output) }
            }
            val lib = File(prefix, "lib").absolutePath
            val prefixPath = prefix.absolutePath
            val links = "ln -sfn libz.so.1.4 $lib/libz.so.1; " +
                "ln -sfn libsqlite3.so.3.54.1 $lib/libsqlite3.so; " +
                "ln -sfn libsqlite3.so.3.54.1 $lib/libsqlite3.so.0; " +
                "ln -sfn libicui18n.so.79.1 $lib/libicui18n.so.79; " +
                "ln -sfn libicuuc.so.79.1 $lib/libicuuc.so.79; " +
                "ln -sfn libicudata.so.79.1 $lib/libicudata.so.79; " +
                "ln -sfn libicuio.so.79.1 $lib/libicuio.so.79; " +
                "ln -sfn libbz2.so.1.0.8 $lib/libbz2.so.1.0; " +
                "ln -sfn liblzma.so.5.8.4 $lib/liblzma.so.5; " +
                "ln -sfn libexpat.so.1.14.0 $lib/libexpat.so.1; " +
                "ln -sfn libzstd.so.1.6.0 $lib/libzstd.so.1; " +
                "ln -sfn libpython3.14.so $lib/libpython3.so; " +
                "ln -sfn python3.14 $prefixPath/bin/python3; " +
                "ln -sfn python3.14 $prefixPath/bin/python"
            // Termux ships absolute shebangs and hard links that cannot survive
            // extraction, so the launchers are regenerated as portable shims.
            val shims = launcherShims(prefixPath)
            // 证书路径修正：旧代码用 `val d='$'` 拼 "$d C" 实际展开成 "$ C"，导致 ln 目标错误。
            val certs = "C=$prefixPath/etc/tls/cert.pem; " +
                "[ -s \"\$C\" ] || C=\$(find $prefixPath -name 'cacert.pem' -type f 2>/dev/null | head -1); " +
                "if [ -n \"\$C\" ] && [ -s \"\$C\" ]; then " +
                "ln -sfn \"\$C\" $prefixPath/lib/python3.14/site-packages/pip/_vendor/certifi/cacert.pem; " +
                "fi"
            // 安装步骤写成脚本文件再 `sh` 执行：整条命令（links+certs+9 个包装器）此前超过
            // ADB A_OPEN 单帧载荷，adbd 可能在协议层卡住直到 240s 读超时（真机复现：RPC 挂死、
            // 所有 shell 命令被 adbLock 阻塞）。脚本走文件后命令只有几十字节。
            val script = buildString {
                appendLine("#!/system/bin/sh")
                appendLine("set -e")
                appendLine("mkdir -p ${prefixPath}/bin")
                appendLine("tar -xf ${tarFile.absolutePath} -C $prefixPath")
                appendLine("chmod -R 755 $prefixPath")
                // 真实 ELF 改名 *.real；bin/node、bin/python3.14 等由 launcherShims 写成
                // 只在自身进程内设置 LD_LIBRARY_PATH 的包装器，避免污染系统二进制。
                appendLine("[ -f ${prefixPath}/bin/node ] && mv -f ${prefixPath}/bin/node ${prefixPath}/bin/node.real || true")
                appendLine("[ -f ${prefixPath}/bin/python3.14 ] && mv -f ${prefixPath}/bin/python3.14 ${prefixPath}/bin/python3.14.real || true")
                appendLine("$links")
                appendLine("$shims")
                appendLine("$certs")
                appendLine("rm -f ${tarFile.absolutePath}")
                appendLine("echo INSTALLED")
            }
            val scriptFile = File(staging, "install-runtime.sh")
            scriptFile.writeText(script, Charsets.UTF_8)
            runCatching { android.system.Os.chmod(scriptFile.absolutePath, 420) }
            val result = try {
                shellExec("sh ${scriptFile.absolutePath}", 180_000)
            } finally {
                runCatching { scriptFile.delete() }
            }
            if (!result.stdout.contains("INSTALLED")) {
                return@synchronized JSONObject().put("ok", false).put("error", JSONObject()
                    .put("code", "RUNTIME_INSTALL_FAILED")
                    .put("message", ("exit=${result.exitCode} " + result.stderr.ifBlank { result.stdout }).take(400)))
            }
        } catch (e: Exception) {
            return@synchronized JSONObject().put("ok", false).put("error", JSONObject()
                .put("code", "RUNTIME_INSTALL_FAILED")
                .put("message", e.message ?: e.javaClass.simpleName))
        }
        status(probe = false)
    }

    /** Run one command with the runtime environment applied. */
    fun exec(command: String, timeoutMs: Int = 120_000): JSONObject {
        // 回调缺失时按不可用处理（fail-safe），与 probeExecutables 的默认值一致。
        val privileged = ensurePrivileges?.invoke() ?: false
        val trimmed = command.trim()
        val first = trimmed.substringBefore(' ').substringBefore('\t')
        val rest = trimmed.removePrefix(first).trim()
        val isRuntimeCommand = first in RUNTIME_COMMANDS
        // 提权通道不可用时走 app-uid 原生运行时（node/python 打进 jniLibs，
        // 从 nativeLibraryDir 执行，绕开 /data/local/tmp 的 W^X 限制）。
        if (isRuntimeCommand && !privileged) {
            val app = AppNativeRuntime.ensureReady()
            if (app.optBoolean("ready")) {
                val appBin = File(app.optString("root"), "bin").absolutePath
                val inner = when (first) {
                    "node" -> "$appBin/node $rest"
                    "npm", "npx" -> "$appBin/$first $rest"
                    "python", "python3", "python3.14" -> "$appBin/python3.14 $rest"
                    "pip", "pip3", "pip3.14" -> "$appBin/python3.14 -m pip $rest"
                    else -> trimmed
                }
                val appResult = shellExec(inner, timeoutMs)
                return JSONObject()
                    .put("exitCode", appResult.exitCode)
                    .put("stdout", appResult.stdout)
                    .put("stderr", appResult.stderr)
                    .put("backend", appResult.backend)
                    .put("channel", "app-native")
                    .apply { appResult.degraded?.let { put("degraded", it) } }
            }
            return JSONObject()
                .put("exitCode", 126)
                .put("stderr", "runtime unavailable: 提权通道未建立且 app 原生运行时不可用" +
                    "（${app.optString("error", "未知原因")}）。可开启「无线调试」走 adb 通道，" +
                    "或重装包含原生运行时的 APK；status 可查看实测 uid。")
                .put("stdout", "")
                .put("backend", "app-uid")
                .put("execOk", false)
                .put("repairAttempted", false)
        }
        // 运行时被系统清空后不再虚报：有提权通道才重装（app-uid 对
        // /data/local/tmp 无写权，重装必然失败，交给 app-native 通道）。
        // 不只是看文件存在：旧格式（无 *.real / 缺 pip3.14 包装器）也触发一次幂等迁移安装，
        // 否则存量设备上损坏的 pip3.14 shebang 永远不会被修复（F2/F7）。
        if (privileged && !runtimeFilesPresent()) {
            val installed = ensureInstalled()
            if (installed.optBoolean("ok") != true) return installed
        }
        val node = File(bin, "node").absolutePath
        val python = File(bin, "python3.14").absolutePath
        val npmCli = File(lib, "node_modules/npm/bin/npm-cli.js").absolutePath
        // 提权通道 + 已装工具链：注入 CC/CXX/CFLAGS/PATH，pip 源码包可直接编译 C 扩展。
        val env = (shellEnvPrefix(privileged) ?: "") + runtimeLibraryEnv() +
            (if (privileged && toolchain?.probeInstalled() == true) toolchain!!.envPrefix() else "")
        // 首命令走映射后的全路径（env 由 export 前缀保证全行可见）。
        val inner = when (first) {
            "node" -> "$node $rest"
            "npm", "npx" -> "$node $npmCli $rest"
            "python", "python3", "python3.14" -> "$python $rest"
            "pip", "pip3", "pip3.14" -> "$python -m pip $rest"
            else -> trimmed
        }
        val result = shellExec(env + inner, timeoutMs)
        // 自愈：二进制缺失/链接库损坏/不可执行（126/127，含被 shim 穿写的解释器与
        // 被系统清空的目录）的特征一旦出现，强制重装修复后重试一次。
        val combined = result.stdout + result.stderr
        val runtimeMentioned = combined.contains(PREFIX_PATH) ||
            combined.contains("node") || combined.contains("npm") || combined.contains("python") || combined.contains("pip")
        // 仅当失败确实指向运行时自身（126/127 且涉及 runtime 路径/命令，或链接到
        // runtime 库失败）才触发重装自愈；用户命令自己的 Permission denied 或系统
        // 二进制错误不应当触发（F7：每次 repairAttempted 都重写 wrapper）。
        val broken = ((result.exitCode == 126 || result.exitCode == 127) && runtimeMentioned) ||
            (combined.contains("CANNOT LINK EXECUTABLE") && combined.contains(PREFIX_PATH))
        if (!broken) {
            return JSONObject()
                .put("exitCode", result.exitCode)
                .put("stdout", result.stdout)
                .put("stderr", result.stderr)
                .put("backend", result.backend)
                .apply { result.degraded?.let { put("degraded", it) } }
        }
        if (!privileged) {
            // 与前置重装门控一致：app-uid 对 /data/local/tmp 无写权，重装必然失败，
            // 不做无效自愈（曾让 `cc` 之类 127 触发白跑一轮 RUNTIME_INSTALL_FAILED）。
            return JSONObject()
                .put("exitCode", result.exitCode)
                .put("stdout", result.stdout)
                .put("stderr", result.stderr)
                .put("backend", result.backend)
                .put("repairAttempted", false)
                .apply { result.degraded?.let { put("degraded", it) } }
        }
        val repaired = ensureInstalled()
        if (repaired.optBoolean("ok") != true) {
            return JSONObject()
                .put("exitCode", result.exitCode)
                .put("stdout", result.stdout)
                .put("stderr", result.stderr)
                .put("backend", result.backend)
                .put("repairAttempted", true)
                .put("repaired", false)
                .put("repairError", repaired.optJSONObject("error")?.optString("message") ?: "repair failed")
        }
        val retry = shellExec(env + inner, timeoutMs)
        val retryCombined = retry.stdout + retry.stderr
        val retryMentionsRuntime = retryCombined.contains(PREFIX_PATH) ||
            retryCombined.contains("node") || retryCombined.contains("npm") || retryCombined.contains("python") || retryCombined.contains("pip")
        val stillBroken = ((retry.exitCode == 126 || retry.exitCode == 127) && retryMentionsRuntime) ||
            (retryCombined.contains("CANNOT LINK EXECUTABLE") && retryCombined.contains(PREFIX_PATH))
        return JSONObject()
            .put("exitCode", retry.exitCode)
            .put("stdout", retry.stdout)
            .put("stderr", retry.stderr)
            .put("backend", retry.backend)
            .put("repairAttempted", true)
            // repaired 只在重试确实恢复后为 true；重装成功 ≠ 执行恢复。
            .put("repaired", !stillBroken)
            .apply {
                retry.degraded?.let { put("degraded", it) }
                if (stillBroken) put("repairError", "重装后仍然无法执行（exit=${retry.exitCode}）；" +
                    "通常是提权通道已降级为 app-uid，请用 device.permission.status 核对实测 uid。")
            }
    }

    /** 运行一次 `node -v`/`python3 -V` 实测可执行性；任何非零退出都视为不可用。 */
    private fun probeExecutables(): JSONObject {
        // 通道选择：提权在 → /data/local/tmp；否则若 jniLibs 原生运行时就绪 → nativeLibraryDir。
        val privileged = runCatching { ensurePrivileges?.invoke() ?: false }.getOrDefault(false)
        val appRoot = if (!privileged && AppNativeRuntime.isReady()) AppNativeRuntime.rootDir() else null
        val nodePath: String
        val pyPath: String
        val ldPath: String
        val pipDir: File
        val channel: String
        if (appRoot != null) {
            val b = File(appRoot, "bin").absolutePath
            nodePath = "$b/node"
            pyPath = "$b/python3.14"
            ldPath = File(appRoot, "shimlib").absolutePath
            pipDir = File(appRoot, "lib/python3.14/site-packages/pip")
            channel = "app-native"
        } else {
            nodePath = File(bin, "node").absolutePath
            pyPath = File(bin, "python3.14").absolutePath
            ldPath = lib.absolutePath
            pipDir = File(lib, "python3.14/site-packages/pip")
            // 提权通道不在且原生运行时未就绪：不能谎称 adb-tmp（曾误导为「有提权」）。
            channel = if (privileged) "adb-tmp" else "unavailable"
        }
        val r = shellExec(
            "export LD_LIBRARY_PATH=$ldPath; " +
                "$nodePath -v 2>&1; echo NODE_EXIT=$?; " +
                "$pyPath -V 2>&1; echo PY_EXIT=$?",
            20_000,
        )
        val out = r.stdout + "\n" + r.stderr
        val nodeExit = Regex("NODE_EXIT=(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull()
        val pyExit = Regex("PY_EXIT=(\\d+)").find(out)?.groupValues?.get(1)?.toIntOrNull()
        val nodeOk = nodeExit == 0
        val pyOk = pyExit == 0
        val detail = out.lineSequence()
            .filter { it.isNotBlank() && !it.startsWith("NODE_EXIT=") && !it.startsWith("PY_EXIT=") }
            .toList().takeLast(4).joinToString(" | ").take(400)
        return JSONObject()
            .put("node", nodeOk)
            .put("python", pyOk)
            .put("pip", pyOk && pipDir.isDirectory)
            .put("execOk", nodeOk && pyOk)
            .put("channel", channel)
            .put("nodeVersion", if (nodeOk) extractVersion(out, Regex("v\\d+\\.\\d+\\.\\d+")) else null)
            .put("pythonVersion", if (pyOk) extractVersion(out, Regex("Python \\d+\\.\\d+\\.\\d+")) else null)
            .put("backend", r.backend)
            .put("detail", if (nodeOk && pyOk) "" else detail)
    }

    private fun extractVersion(text: String, pattern: Regex): String? =
        pattern.find(text)?.value

    /**
     * Runtime paths and version facts。
     *
     * 旧实现只查文件 isFile：app-uid 下文件仍在但无法 exec（/data/local/tmp
     * 对 untrusted_app 无执行权限），status 却回报 node/python/pip=true。
     * 现在额外跑一次真实 `-v`：文件存在性（node/python/pip 字段）与
     * **可执行性**（execOk）分开上报，绝不再用文件存在冒充可用。
     *
     * @param probe true=实测（默认，status RPC 使用）；false=只做文件检查。
     */
    fun status(probe: Boolean = true): JSONObject {
        val tmpFiles = File(bin, "node.real").isFile && File(bin, "python3.14.real").isFile &&
            File(bin, "node").isFile && File(bin, "python3.14").isFile
        val appReady = AppNativeRuntime.isReady()
        val appRoot = if (appReady) AppNativeRuntime.rootDir() else null
        val base = JSONObject()
            .put("ok", tmpFiles || appReady)
            .put("prefix", prefix.absolutePath)
            .put("bin", bin.absolutePath)
            .put("lib", lib.absolutePath)
            .put("node", tmpFiles || appReady)
            .put("python", tmpFiles || appReady)
            .put("pip", (tmpFiles && File(lib, "python3.14/site-packages/pip").isDirectory) ||
                (appRoot != null && File(appRoot, "lib/python3.14/site-packages/pip").isDirectory))
            .put("appNative", AppNativeRuntime.statusJson())
            .put("toolchain", toolchain?.statusJson() ?: JSONObject().put("state", "absent"))
        // execOk 只随实测出现：未探测时省略该字段（曾让 install 成功响应带
        // execOk:false，被下游误读为「不可执行」）。
        if (!probe) return base.put("probed", false)
        return try {
            val exec = probeExecutables()
            base.put("ok", exec.optBoolean("execOk"))
                .put("execOk", exec.optBoolean("execOk"))
                .put("probed", true)
                .put("channel", exec.optString("channel"))
                .put("nodeExecOk", exec.optBoolean("node"))
                .put("pythonExecOk", exec.optBoolean("python"))
                .put("backend", exec.optString("backend"))
                .put("nodeVersion", exec.opt("nodeVersion"))
                .put("pythonVersion", exec.opt("pythonVersion"))
                .put("detail", exec.optString("detail"))
        } catch (e: Exception) {
            // 探测本身失败 = 未测得，不产出 execOk 值（同 !probe 语义）。
            base.put("ok", false).put("probed", false)
                .put("detail", "执行能力探测失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Shell snippet writing portable launchers. Termux ships absolute
     * `/data/data/com.termux/...` shebangs that do not exist here, and npm is
     * only reachable through `node npm-cli.js`.
     * @param p - absolute runtime prefix.
     * @returns one shell command that rewrites every launcher.
     */
    private fun launcherShims(p: String): String {
        // F2/F7：每个入口都是可重复生成的 sh 包装器（rm -f 先于重定向，避免跟随后续
        // symlink 把 ELF 本体穿写）。包装器只在自己的进程里设置 LD_LIBRARY_PATH /
        // PYTHONHOME，再 exec 真实 ELF（*.real）；这样 bash 里的系统二进制（curl、
        // screencap）不会被运行时旧库目录污染（F5/F10）。
        // pip3.14 以前漏写：沿用 Termux 的 /data/data/com.termux/... shebang 必 ENOENT。
        val lib = "$p/lib"
        val cert = "$p/etc/tls/cert.pem"
        fun script(name: String, body: String): String =
            "rm -f $p/bin/$name && printf '%s\\n' '#!/system/bin/sh' " +
                "$body > $p/bin/$name && chmod 755 $p/bin/$name"
        val rtEnv = "export LD_LIBRARY_PATH=$lib\${LD_LIBRARY_PATH:+:\$LD_LIBRARY_PATH}; "
        val nodeBody = "'${rtEnv}export HOME=$p NODE_EXTRA_CA_CERTS=$cert; exec $p/bin/node.real \"\$@\"'"
        val pyBody = "'${rtEnv}export PYTHONHOME=$p SSL_CERT_FILE=$cert PIP_CACHE_DIR=$p/.cache/pip; exec $p/bin/python3.14.real \"\$@\"'"
        val node = "$p/bin/node"
        val py = "$p/bin/python3.14"
        return listOf(
            script("node", nodeBody),
            script("python3.14", pyBody),
            script("python", "'exec $py \"\$@\"'"),
            script("python3", "'exec $py \"\$@\"'"),
            script("pip", "'exec $py -m pip \"\$@\"'"),
            script("pip3", "'exec $py -m pip \"\$@\"'"),
            script("pip3.14", "'exec $py -m pip \"\$@\"'"),
            script("npm", "'exec $node $p/lib/node_modules/npm/bin/npm-cli.js \"\$@\"'"),
            script("npx", "'exec $node $p/lib/node_modules/npm/bin/npx-cli.js \"\$@\"'"),
        ).joinToString("; ")
    }

    private fun copyAsset(assetPath: String, dest: File) {
        val entries = context.assets.list(assetPath) ?: emptyArray()
        if (entries.isEmpty()) {
            dest.parentFile?.mkdirs()
            context.assets.open(assetPath).use { input: InputStream ->
                FileOutputStream(dest).use { output -> input.copyTo(output) }
            }
            return
        }
        dest.mkdirs()
        for (entry in entries) copyAsset("$assetPath/$entry", File(dest, entry))
    }
}
