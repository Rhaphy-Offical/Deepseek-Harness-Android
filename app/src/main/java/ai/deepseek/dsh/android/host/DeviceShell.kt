package ai.deepseek.dsh.android.host

import ai.deepseek.dsh.android.host.adb.AdbClient
import ai.deepseek.dsh.android.host.adb.AdbInvalidPairingCodeException
import ai.deepseek.dsh.android.host.adb.AdbKey
import ai.deepseek.dsh.android.host.adb.AdbMdns
import ai.deepseek.dsh.android.host.adb.AdbPairingClient
import ai.deepseek.dsh.android.host.adb.AdbPairingException
import ai.deepseek.dsh.android.host.adb.AdbSpake2UnavailableException
import ai.deepseek.dsh.android.host.adb.AdbTlsExportException
import ai.deepseek.dsh.android.host.adb.PreferenceAdbKeyStore
import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * 设备命令执行器：给 DSH 的 agent 提供「本机行为操作」能力。
 *
 * 提权通道**自研**、不依赖 Shizuku 应用本体，但协议栈直接移植自 Shizuku
 * （Apache-2.0，见 host/adb/ 目录）：
 *  1. **无线调试 ADB** —— 通过系统 NsdManager 发现本机 adbd 端口，
 *     用自持的 RSA 密钥完成 ADB AUTH token 签名，再 OPEN shell 流。
 *     拿到的是 uid 2000 权限，等价 `adb shell`，且全程在设备内完成、
 *     不需要连接任何电脑。
 *  2. **应用自身 UID** —— 退路：用 ProcessBuilder 跑命令，权限等于 App 自身，
 *     永远可用。
 *
 * 两种后端都通过 [exec] 暴露给设备内宿主，再由宿主转成 DSH 的 RPC，
 * 前端与 agent 无需区分当前跑在哪一层。
 */
class DeviceShell(private val context: Context) {

    /**
     * 设备内建命令处理器：`dshctl` 这类宿主命令不是系统可执行文件，
     * 但在 shell 入口处拦截并交给宿主调度，AI 因此能用 bash 统一操作设备能力。
     */
    @Volatile
    var builtinHandler: ((String) -> String)? = null

    /** 完全权限提供者：由宿主注入，用于决定是否放宽 URL 白名单。 */
    @Volatile
    var fullAccessProvider: (() -> Boolean)? = null

    /**
     * 宿主审批回调：`pm clear` / `settings put` 登记一次性令牌后调用，返回 true 才会执行。
     * 未注入时一律不执行（fail-closed）；回调抛异常同样按拒绝处理。
     */
    @Volatile
    var confirmationGate: ((kind: String, description: String, token: String) -> Boolean)? = null

    /** pm/am/wm/input/settings/content/dumpsys/getprop/logcat/ps 等的 Android API 兼容层。 */
    private val androidCommands by lazy {
        AndroidShellCommands(
            context,
            fullAccess = { fullAccessProvider?.invoke() == true },
            confirmationGate = { kind, description, token ->
                try {
                    this@DeviceShell.confirmationGate?.invoke(kind, description, token) ?: false
                } catch (_: Exception) {
                    false
                }
            },
        )
    }

    private val prefs = context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
    private val adbKeyStore = PreferenceAdbKeyStore(prefs)
    private val adbKey = AdbKey(adbKeyStore, "dsh-android")

    /** 已建立的无线调试端口；0 表示尚未建立通道。 */
    @Volatile
    private var wirelessPort: Int = 0

    /** 最近一次配对成功的 pairing 服务端口（仅用于诊断/复用，不承载 shell 流）。 */
    @Volatile
    private var pairingPort: Int = 0

    /** 执行结果。 */
    data class Result(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val backend: String,
        /**
         * 声明 adb-wireless 但本次实际回落到 app-uid 时的降级原因。非空即代表
         * 「backend 字段不可信」，调用方必须把它显式带进返回，禁止静默降级。
         */
        val degraded: String? = null,
        /**
         * 降级原因对应的机器可读错误码（D3）。当前只有一种：PRIVILEGE_DEGRADED。
         * 提权通道身份与实测不一致时必须带上它，禁止只留一句人类可读文本。
         */
        val degradedCode: String? = null,
    )

    /**
     * 最近一次**实际执行**确认的身份，而不是缓存的通道声明。
     * uid 2000 + shell SELinux context 才算 adb-wireless；通道断开后这里会
     * 被下一次 exec 或 [probeIdentity] 立即纠正。
     */
    @Volatile
    private var verifiedIdentity: ShellIdentity? = null

    /** 最近一次 adb 执行失败的原因；用于解释为什么发生了降级。 */
    @Volatile
    private var lastAdbError: String? = null

    /**
     * 最近一次「没有以 uid 2000 执行」的原因（非空即代表提权已失效或无法校验）。
     * D3：身份不再靠缓存或通道声明推断，而是每条命令执行前实测；
     * 实测与期望不符时必须显式报错，不允许静默换后端。
     */
    @Volatile
    private var lastPrivilegeDegraded: String? = null

    /** 本进程是否曾成功建立过提权会话；只有这样，回落到 app-uid 才算「降级」。 */
    @Volatile
    private var privilegedEver: Boolean = false

    /** 最近一次实际执行（成功或降级）的真实 backend/uid/时间，状态接口以它为准。 */
    @Volatile
    private var lastExecBackend: String = ""
    @Volatile
    private var lastExecUid: Int = -1
    @Volatile
    private var lastExecAtMs: Long = 0

    /** 最近一次 adb 失败类型：TIMEOUT 表示命令超时（不判定为提权降级），CHANNEL 表示通道断开。 */
    @Volatile
    private var lastAdbFailureKind: String? = null

    private fun recordActual(backend: String, uid: Int, atMs: Long = System.currentTimeMillis()) {
        lastExecBackend = backend
        lastExecUid = uid
        lastExecAtMs = atMs
    }

    /** 身份探测结果。 */
    data class ShellIdentity(
        val uid: Int,
        val context: String,
        val backend: String,
        val executable: Boolean = true,
    ) {
        /** uid 2000 是 adb shell；uid 0 是 adbd 以 root 运行，同样属于提权通道。 */
        val privileged: Boolean get() = uid == 2000 || uid == 0
        fun describe(): String = "uid=$uid context=$context backend=$backend"
    }

    /**
     * 执行一条命令。
     *
     * @param command 完整命令行，由调用方拼装；这里不做 shell 解析，避免引号歧义。
     * @param cwd 工作目录，null 表示应用私有目录。
     */
    fun exec(command: String, cwd: String? = null, timeoutMs: Int = 120_000): Result {
        val trimmed = command.trim()
        if (trimmed.isEmpty()) return Result(0, "", "", "shell")

        // D2：`dshctl` 是宿主内建命令，不在磁盘上。拦截必须发生在**命令解析之后**，
        // 按 argv[0] 判定；早期实现按原文字符串替换，把复合语句切碎、也不给变量展开的机会。
        // 这里先问「这条命令是不是在探测 dshctl」（command -v / type / which），
        // 如实回答它是内建命令，而不是让 shell 报 not found。
        DshCtlCommand.probe(trimmed)?.let { probeOutput ->
            return Result(0, if (probeOutput.endsWith("\n")) probeOutput else "$probeOutput\n", "", "dshctl")
        }
        // 生成执行计划：静态参数的 dshctl 在管道/重定向/命令替换里先宿主求值再写回真实输出；
        // 其余调用点仍用「展开参数 + 打标记」片段，整条命令只跑一次。
        val evaluate: (String) -> String? = { line -> builtinHandler?.invoke(line) }
        val runInner: (String) -> String? = { inner ->
            try {
                exec(inner, cwd, timeoutMs).stdout
            } catch (_: Exception) {
                null
            }
        }
        val plan = DshCtlCommand.plan(trimmed, evaluate, runInner)
        if (plan != null) {
            val executed = execSingleShell(plan.rewritten, cwd, timeoutMs)
            val resolved = DshCtlCommand.resolve(executed.stdout, plan) { line ->
                builtinHandler?.invoke(line)
            }
            return executed.copy(stdout = resolved)
        }
        // 命令里出现了 dshctl 但写法仍无法安全拦截（动态参数 + 重定向等）：
        // 明确报错，而不是让它掉进 shell 变成 127 not found。
        if (mentionsDshctl(trimmed)) {
            return Result(
                126, "",
                "PRIVILEGE_UNSUPPORTED: dshctl 是宿主内建命令，此写法（动态参数+重定向）暂不支持；" +
                    "静态参数可放在管道/重定向/$(...) 中，动态参数请拆开执行再用变量承接结果。",
                "dshctl",
            )
        }
        execRuntimeCompat(trimmed, cwd, timeoutMs)?.let { return it }
        return execSingleShell(trimmed, cwd, timeoutMs)
    }

    /** 命令解析后，是否存在以 dshctl 为 argv[0] 的调用点（含命令替换内部）。 */
    private fun mentionsDshctl(command: String): Boolean =
        ShellParser.parse(command).any { segment ->
            val idx = segment.commandTokenIndex()
            idx >= 0 && segment.tokens[idx].text.equals("dshctl", ignoreCase = true)
        } || Regex("\\$\\([^)]*\\bdshctl\\b").containsMatchIn(command)

    /**
     * pip/npm 运行时兼容层（B3/C1/C2）：
     *  - `pip install a b c` 批量安装改为逐个安装：一个包没有 wheel/编译失败不会拖累其它包；
     *  - 无编译器导致的构建失败附带明确提示（C1）；
     *  - fastapi 与 pydantic v1 不兼容时自动降级 fastapi 到 0.99.x（C2）；
     *  - npm install -g 遇到 EEXIST 残留 bin 链接时自动清理并重试一次（B3）。
     */
    private fun execRuntimeCompat(command: String, cwd: String?, timeoutMs: Int): Result? {
        if (command.contains('\n') || command.contains('`') || command.contains("$(") ||
            command.contains('|') || command.contains('>') || command.contains('<')
        ) return null
        val segments = ShellParser.parse(command)
        if (segments.size != 1) return null
        val seg = segments.first()
        if (seg.commandTokenIndex() != 0) return null
        val words = seg.tokens.map { it.text }
        if (words.isEmpty()) return null
        if (words.any { it.equals("dshctl", ignoreCase = true) }) return null

        if (words[0] == "npm") {
            if (!words.any { it == "install" || it == "i" || it == "add" }) return null
            if (!words.any { it == "-g" || it == "--global" }) return null
            return runNpmInstallCompat(command, words, cwd, timeoutMs)
        }

        val pipPrefixLen = when {
            words[0] == "pip" || words[0] == "pip3" -> 1
            words[0] == "python" || words[0] == "python3" -> {
                if (words.getOrNull(1) == "-m" && words.getOrNull(2) == "pip") 3 else return null
            }
            else -> return null
        }
        if (words.getOrNull(pipPrefixLen) != "install") return null
        return runPipInstallCompat(words, pipPrefixLen, cwd, timeoutMs)
    }

    private fun runNpmInstallCompat(command: String, words: List<String>, cwd: String?, timeoutMs: Int): Result {
        val first = execSingleShell(command, cwd, timeoutMs)
        if (first.exitCode == 0) return first
        val blob = first.stdout + "\n" + first.stderr
        if (!blob.contains("EEXIST")) return first
        val paths = LinkedHashSet<String>()
        Regex("""(?:npm error path|File exists:)[ \t]+'?([^'"\s]+)'?""").findAll(blob)
            .forEach { paths.add(it.groupValues[1].trimEnd(':').trim()) }
        Regex("""EEXIST:[^\n]*?symlink '([^']+)'""").findAll(blob)
            .forEach { paths.add(it.groupValues[1]) }
        val safe = paths.filter { it.startsWith("/") && it.contains("/bin/") && !it.contains("..") }
        if (safe.isEmpty()) return first
        for (path in safe) {
            execSingleShell("rm -f ${ShellParser.shellQuote(path)}", null, 10_000)
        }
        val retry = execSingleShell(command, cwd, timeoutMs)
        return retry.copy(
            stdout = "已自动清理 npm 残留文件（${safe.joinToString(", ")}）后重试。\n" + retry.stdout,
            stderr = retry.stderr,
        )
    }

    /** 参数按需加引号；命令词/普通包名保持原样，避免破坏 NativeRuntime 的 `pip/python` 识别。 */
    private fun shellWord(s: String): String =
        if (Regex("^[A-Za-z0-9_@%+=:,./-]+$").matches(s)) s else ShellParser.shellQuote(s)

    private fun runPipInstallCompat(
        words: List<String>,
        prefixLen: Int,
        cwd: String?,
        timeoutMs: Int,
    ): Result {
        val installArgs = words.drop(prefixLen + 1)
        // 需求文件/可编辑安装/约束文件不拆包，保持 pip 原语义。
        if (installArgs.any { it in setOf("-r", "--requirement", "-e", "--editable", "-c", "--constraint", "--", "-f", "--find-links") }) {
            return execSingleShell(words.joinToString(" ") { shellWord(it) }, cwd, timeoutMs)
        }
        val valueOpts = setOf(
            "-i", "--index-url", "--extra-index-url", "-t", "--target", "--prefix", "--root",
            "--platform", "--python-version", "--implementation", "--abi", "--only-binary", "--no-binary",
            "--config-settings", "--cache-dir", "--timeout", "--retries",
        )
        val opts = mutableListOf<String>()
        val pkgs = mutableListOf<String>()
        var i = 0
        while (i < installArgs.size) {
            val w = installArgs[i]
            if (w.startsWith("-")) {
                opts.add(w)
                if (w in valueOpts && i + 1 < installArgs.size) {
                    opts.add(installArgs[i + 1])
                    i += 2
                } else i++
            } else {
                if (w.contains("://") || w.startsWith("git+") || w.startsWith("file:") ||
                    w.endsWith(".whl") || w.endsWith(".tar.gz") || w.endsWith(".zip") ||
                    w.startsWith(".") || w.startsWith("/") || w.contains("*") || w.contains("?")
                ) {
                    i++
                    // 路径/URL/通配符参数不拆包，整批原样执行。
                    return execSingleShell(words.joinToString(" ") { shellWord(it) }, cwd, timeoutMs)
                }
                pkgs.add(w)
                i++
            }
        }
        if (pkgs.isEmpty()) {
            return execSingleShell(words.joinToString(" ") { shellWord(it) }, cwd, timeoutMs)
        }
        val prefix = words.take(prefixLen)
        fun build(pkg: String): String =
            (prefix + "install" + opts + pkg).joinToString(" ") { shellWord(it) }

        val results = mutableListOf<Pair<String, Result>>()
        if (pkgs.size == 1) {
            val cmd = if (opts.any { it.startsWith("--only-binary") || it.startsWith("--no-binary") }) {
                build(pkgs[0])
            } else build(pkgs[0])
            results.add(pkgs[0] to execSingleShell(cmd, cwd, timeoutMs))
        } else {
            // 逐个安装：某个包缺 wheel / 编译失败时，其余包仍保持已安装状态。
            for (pkg in pkgs) {
                val r = execSingleShell(build(pkg), cwd, timeoutMs)
                results.add(pkg to r)
            }
        }
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        var exit = 0
        val failed = mutableListOf<String>()
        val ok = mutableListOf<String>()
        for ((pkg, r) in results) {
            if (r.exitCode == 0) ok.add(pkg) else {
                failed.add(pkg)
                if (exit == 0) exit = r.exitCode
            }
            if (results.size > 1) {
                stdout.append("==> ").append(pkg).append(" (exit ").append(r.exitCode).append(")\n")
            }
            if (r.stdout.isNotEmpty()) stdout.append(r.stdout).append(if (r.stdout.endsWith("\n")) "" else "\n")
            if (r.stderr.isNotEmpty()) stderr.append(r.stderr).append(if (r.stderr.endsWith("\n")) "" else "\n")
            if (r.exitCode != 0 && looksLikeMissingCompiler(r.stdout + "\n" + r.stderr)) {
                stderr.append(
                    "提示：当前 Android 环境没有 C/C++ 编译器，该包只提供源码包（无 Android 预编译 wheel），" +
                        "无法在本机编译安装。可加 --only-binary=:all: 快速确认，或改用纯 Python/纯 JS 替代方案。\n",
                )
            }
        }
        if (results.size > 1) {
            stdout.append("pip 逐个安装结果：成功 ${ok.size} 个").append(if (ok.isNotEmpty()) "（${ok.joinToString(", ")}）" else "")
                .append("，失败 ${failed.size} 个").append(if (failed.isNotEmpty()) "（${failed.joinToString(", ")}）" else "")
                .append("。\n")
        }
        val touched = pkgs.any {
            val n = it.substringBefore("==").substringBefore(">=").substringBefore("<").lowercase()
            n == "fastapi" || n == "pydantic"
        }
        if (exit == 0 && touched) {
            val fixNote = fixFastapiPydanticCompat(words, timeoutMs)
            if (fixNote != null) stdout.append(fixNote)
        }
        val backend = results.lastOrNull()?.second?.backend ?: "shell"
        return Result(exit, stdout.toString(), stderr.toString(), backend)
    }

    private fun looksLikeMissingCompiler(blob: String): Boolean {
        val lower = blob.lowercase()
        return lower.contains("failed building wheel") ||
            lower.contains("command 'cc' failed") ||
            lower.contains("clang: not found") ||
            lower.contains("gcc: not found") ||
            lower.contains("no such file or directory: 'clang'") ||
            lower.contains("error: command 'clang' failed") ||
            lower.contains("no module named 'setuptools'") && lower.contains("building wheel")
    }

    /**
     * C2：Python 3.14 (Android) 没有 pydantic v2 的 wheel，pip 可能选出 fastapi 0.100+
     * 与 pydantic v1 的组合，安装成功但 import 时报 TypeAdapter 缺失。这里做安装后快速校验，
     * 不兼容则自动降级到兼容 pydantic v1 的 fastapi 0.99.x。
     */
    private fun fixFastapiPydanticCompat(pipWords: List<String>, timeoutMs: Int): String? {
        val check = "import fastapi,pydantic\n" +
            "fv=tuple(int(x) for x in fastapi.__version__.split('.')[:2])\n" +
            "pv=int(pydantic.VERSION.split('.')[0])\n" +
            "print('DSH_INCOMPAT' if (fv >= (0,100) and pv < 2) else 'DSH_OK')"
        val checkResult = execSingleShell(
            "python -c ${ShellParser.shellQuote(check)}", null, 30_000.coerceAtMost(timeoutMs),
        )
        if (checkResult.exitCode != 0 || !checkResult.stdout.contains("DSH_INCOMPAT")) return null
        val prefix = if (pipWords[0].startsWith("python")) pipWords.take(3) else pipWords.take(1)
        val fixCmd = (prefix + listOf("install", "fastapi>=0.99,<0.100"))
            .joinToString(" ") { shellWord(it) }
        val fixed = execSingleShell(fixCmd, null, timeoutMs)
        return if (fixed.exitCode == 0) {
            "检测到 fastapi 与 pydantic v1 不兼容，已自动降级安装 fastapi 0.99.x。\n"
        } else {
            "检测到 fastapi 与 pydantic v1 不兼容，自动降级失败：${fixed.stderr.takeLast(400)}\n" +
                "可手动执行：pip install 'fastapi<0.100'\n"
        }
    }

    /** 一条不含 dshctl 拦截逻辑的普通命令执行（Android API 兼容层 + 后端选择）。 */
    private fun execSingleShell(trimmed: String, cwd: String?, timeoutMs: Int): Result {
        if (trimmed.isEmpty()) return Result(0, "", "", "shell")
        val compatible = androidCommands.handle(trimmed)
        if (compatible != null) {
            return Result(compatible.exitCode, compatible.stdout, compatible.stderr, "android-api")
        }
        // 身份不再在这里单独探测：那条探测会多开一条 adb 流，而 MIUI adbd 会把
        // 上一条流的残帧投递给下一条流（表现为第二条流被拒：CLSE before OKAY）。
        // 改为由 adbShellCommand 在**同一条流内**内联探针实测身份（见 PROBE_PREFIX）。
        // 这里只用缓存里的身份决定要不要注入真机运行时 PATH；缓存为空时按未提权处理。
        val cached = verifiedIdentity?.takeIf { System.currentTimeMillis() - lastIdentityProbeAt < IDENTITY_TTL_MS }
        // 开关已开但身份缓存还是 app-uid（例如用户刚打开无线调试）时，adb 尝试
        // 仍带上运行时 PATH；只有真正回落 app-uid 时才使用无 PATH 的原命令。
        val wirelessEnabled = runCatching {
            ai.deepseek.dsh.android.bridge.CapabilityManager.isWirelessDebuggingEnabled(context)
        }.getOrDefault(false)
        val needsRuntime = NativeRuntime.commandUsesRuntime(trimmed)
        val baseEnv = NativeRuntime.shellEnvPrefix(cached?.privileged == true || wirelessEnabled) ?: ""
        val adbCommand = baseEnv +
            (if (needsRuntime && baseEnv.isNotEmpty()) NativeRuntime.runtimeLibraryEnv() else "") +
            commandWithCwd(trimmed, cwd)
        val adb = adbShellCommand(adbCommand, null, timeoutMs)
        // adbShellCommand 返回非 null 即表示「已在提权通道上执行过」；
        // 其中实测身份不符的会以 degradedCode=PRIVILEGE_DEGRADED 显式报错，
        // 这里原样上抛，绝不悄悄改走 app-uid 冒充成功。
        if (adb != null) {
            if (adb.backend == "adb-wireless") {
                recordActual("adb-wireless", verifiedIdentity?.uid ?: 2000)
            } else {
                recordActual(adb.backend, verifiedIdentity?.uid ?: android.os.Process.myUid())
            }
            return adb
        }
        // 通道声明还在但执行失败：明确记录降级原因，并随结果返回给调用方。
        // 从未建立过提权通道（如用户根本没开无线调试）属于正常的 app-uid 模式，
        // 不应每条命令都挂一条「已降级」警告。
        val attempted = privilegedEver && (wirelessPort > 0 || lastAdbError != null)
        val reason = lastAdbError?.take(240)
        // app-uid 对 /data/local/tmp 无执行权：降级命令不注入该 PATH；
        // node/python 改由 jniLibs 原生运行时承载（appUidCommand 注入环境）。
        val fallback = appUidCommand(commandWithCwd(trimmed, cwd), null, timeoutMs, runtimeEnv = needsRuntime)
        // 本次实际执行发生在 app-uid：实测身份与时间同步回填，状态接口不会继续沿用旧的 uid 2000 缓存。
        val myUid = android.os.Process.myUid()
        verifiedIdentity = ShellIdentity(myUid, "", "app-uid")
        lastIdentityProbeAt = System.currentTimeMillis()
        recordActual("app-uid", myUid, lastIdentityProbeAt)
        if (!attempted) return fallback
        val warning = "PRIVILEGE_DEGRADED: shell 提权通道不可用，本次已降级为 app-uid（uid=${android.os.Process.myUid()}）。" +
            (reason?.let { " 原因：$it" } ?: "") +
            " 需要 uid 2000 的路径（/data/local/tmp、/dsh 系统映射等）将不可访问；" +
            "请确认开发者选项中的无线调试仍开启后重新建立通道。"
        Log.w(TAG, warning)
        lastPrivilegeDegraded = warning
        return fallback.copy(degraded = warning, degradedCode = PRIVILEGE_DEGRADED)
    }

    /** cwd 通过 `cd ... &&` 前置到唯一一条 shell 命令，避免 ProcessBuilder 目录不存在。 */
    private fun commandWithCwd(command: String, cwd: String?): String =
        if (cwd.isNullOrBlank()) command else "cd ${quote(cwd)} && $command"

    /**
     * 直接在 adb 提权通道执行一条命令，**不走** Android API 兼容层。
     *
     * 用途：宿主自身的设备级维护操作（如恢复被系统摘掉的无障碍启用项）。
     * 这些操作不能走 API 层——应用没有 WRITE_SECURE_SETTINGS 权限，
     * `settings put` 在 API 层只会挂起等审批，永远写不进去。
     *
     * 提权通道不可用时返回明确失败（exitCode=-1 + 原因），绝不假装成功。
     */
    fun execPrivilegedRaw(command: String, timeoutMs: Int = 30_000): Result {
        val adb = adbShellCommand(command, null, timeoutMs)
        return adb ?: Result(-1, "", "提权通道不可用：无法执行设备级命令", "app-uid")
    }

    /**
     * 实测当前真实身份：在指定后端跑 `id -u` 与 `/proc/self/attr/current`。
     * 不相信 wirelessPort 之类的缓存声明——MIUI 会在无线调试开关抖动后保留
     * 端口但断开 adbd，此前 status 因此长期虚报 adb-wireless/uid 2000。
     *
     * @param refresh true=强制重新执行探测；false=若 30s 内已有实测则复用。
     */
    fun probeIdentity(refresh: Boolean = true): ShellIdentity {
        val cached = verifiedIdentity
        if (!refresh && cached != null && System.currentTimeMillis() - lastIdentityProbeAt < IDENTITY_TTL_MS) {
            return cached
        }
        // 直接走底层两个后端，避免 exec() 的降级逻辑把探测本身循环化。
        // ungated=true：这条命令测的就是「当前到底是不是提权身份」，
        // 不能被提权门禁（uid≠2000 就 exit 126）提前挡掉。
        val adb = adbShellCommand(IDENTITY_PROBE, null, 8_000, gated = false)
        val parsed = adb?.let { parseIdentity(it.stdout, "adb-wireless") }
        val identity = if (adb != null && parsed != null) {
            parsed
        } else {
            val app = appUidCommand(IDENTITY_PROBE, null, 8_000, runtimeEnv = false)
            parseIdentity(app.stdout, "app-uid")
                ?: ShellIdentity(android.os.Process.myUid(), "", "app-uid")
        }
        verifiedIdentity = identity
        lastIdentityProbeAt = System.currentTimeMillis()
        if (identity.backend == "app-uid" && lastAdbFailureKind != "TIMEOUT") {
            // 实测 app-uid 说明声明的提权通道确实已失效：清掉端口，backend() 不再说谎。
            // 命令超时不代表通道失效（F1），保留端口让下一条命令直接复用/重连。
            wirelessPort = 0
        }
        return identity
    }

    @Volatile
    private var lastIdentityProbeAt: Long = 0

    private fun parseIdentity(output: String, expectedBackend: String): ShellIdentity? {
        val lines = output.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val uid = lines.firstOrNull()?.toIntOrNull() ?: return null
        val context = lines.getOrNull(1).orEmpty().trim('\u0000', ' ')
        // 以实测 uid 为准：adb 流若被系统/复用问题接到 app 进程，也不能冒称提权。
        val backend = if (isPrivilegedUid(uid) && expectedBackend == "adb-wireless") "adb-wireless" else "app-uid"
        return ShellIdentity(uid, context, backend)
    }

    /** 当前可用后端描述：优先返回最近一次实测身份，绝不用端口缓存冒称提权。 */
    fun backend(): String {
        val value = verifiedIdentity?.backend
            ?: if (wirelessPort > 0) "adb-wireless" else "app-uid"
        latestBackend = value
        return value
    }

    /** 供状态接口上报：实测 uid/SELinux context 与降级原因。 */
    fun identityStatus(refresh: Boolean = false): JSONObject {
        // F1：状态接口必须报告「最近一次实际执行」实测到的身份，而不是重新开一条
        // 可能偶然成功的连接来覆盖刚发生的降级。只有本进程从未执行过任何命令时
        // 才做一次初始探测。
        val identity = try {
            val actual = verifiedIdentity
            if (actual != null && lastIdentityProbeAt > 0) actual
            else probeIdentity(refresh = refresh)
        } catch (e: Exception) {
            ShellIdentity(android.os.Process.myUid(), "", "app-uid")
        }
        val measuredAt = if (lastIdentityProbeAt > 0) lastIdentityProbeAt else System.currentTimeMillis()
        // D3：降级状态以「实测身份」为准；最近一次执行被判定为提权失效时，
        // 原因必须随状态一起外传，不能只说「现在是 app-uid」而不讲为什么。
        val degraded = lastPrivilegeDegraded != null || (privilegedEver && identity.backend == "app-uid")
        val degradedReason = lastPrivilegeDegraded
            ?: if (privilegedEver && identity.backend == "app-uid") lastAdbError else null
        return JSONObject()
            .put("shellBackend", identity.backend)
            .put("uid", identity.uid)
            .put("privileged", identity.privileged)
            .put("selinuxContext", identity.context)
            .put("measuredAtMs", measuredAt)
            .put("lastExecBackend", lastExecBackend.ifBlank { identity.backend })
            .put("lastExecUid", if (lastExecUid >= 0) lastExecUid else identity.uid)
            .put("lastExecAtMs", if (lastExecAtMs > 0) lastExecAtMs else measuredAt)
            .put("degraded", degraded)
            .put("degradedReason", degradedReason)
            .put("degradedCode", if (degraded) PRIVILEGE_DEGRADED else null)
    }

    init {
        // 宿主在构造时即持有唯一的 shell；引擎的 host.describe 走 mux 时拿不到注入的
        // backend provider，改从进程内最近创建的 shell 取真实后端，避免硬编码 app-uid。
        latestBackend = backend()
        latest = this
        // 预热 app-uid 原生运行时（后台解压 + 建链），首条命令即可用。
        AppNativeRuntime.init(context)
    }

    /**
     * 建立无线调试提权通道：mDNS 发现端口 → ADB 握手。
     *
     * 需要用户先在「开发者选项 → 无线调试」里打开开关。
     * 返回 true 表示已建立可用通道。
     */
    fun enableWirelessPrivileges(timeoutMs: Int = 10_000): Boolean {
        val port = discoverPort(AdbMdns.TLS_CONNECT, timeoutMs.toLong())
        if (port <= 0) {
            Log.i(TAG, "wireless adb service not found (is wireless debugging enabled?)")
            return false
        }
        return tryConnect(port, timeoutMs).also {
            if (it) Log.i(TAG, "wireless adb privileged channel ready on port $port")
        }
    }

    /**
     * 无线调试六位配对码流程：发现 `_adb-tls-pairing._tcp` → TLS → SPAKE2 →
     * 把本应用 RSA 公钥作为 PeerInfo 交给 adbd，使其信任该公钥；随后立即尝试
     * 走 `_adb-tls-connect._tcp` 的 connect 流程建立 shell 通道。
     *
     * 返回 `Pair(是否成功, 面向用户的原因/下一步)`。
     *
     * 重要限制：adbd 的配对握手必须做 SPAKE2，本项目当前未打包 libadb.so，
     * BouncyCastle 1.77 也没有 SPAKE2 实现，因此原生配对会返回 false 并说明原因。
     * 系统设置里的「使用配对码配对设备」配对的是电脑上 adb 的 key，不是本应用 key，
     * 不能代替本流程（详见 adb/WIRELESS_PAIRING_REPORT.md）。
     */
    fun pairWireless(pairCode: String, timeoutMs: Long = 30_000): Pair<Boolean, String> {
        if (pairCode.length != 6 || pairCode.any { it !in '0'..'9' }) {
            return false to "配对码必须是 6 位数字"
        }
        val port = discoverPort(AdbMdns.TLS_PAIRING, timeoutMs)
        if (port <= 0) {
            return false to "未发现配对服务：请先在「开发者选项 → 无线调试」中开启开关并打开「使用配对码配对设备」，" +
                "确认手机与电脑处于同一网络后重试"
        }
        if (!AdbPairingClient.spake2Available()) {
            return false to (
                (AdbSpake2UnavailableException().message ?: "缺少 SPAKE2 实现") +
                    "。替代方案：用 [exportAdbKeyForPcPairing()] 导出的 key 文件放到电脑 ~/.android/adbkey，" +
                    "电脑执行 `adb pair <设备IP:$port> $pairCode`，授权的就是本应用 key；" +
                    "配对成功后直接点「启用无线调试提权」。"
                )
        }
        val paired = try {
            AdbPairingClient("127.0.0.1", port, pairCode, adbKey, timeoutMs).use { it.start() }
        } catch (e: AdbInvalidPairingCodeException) {
            return false to (e.message ?: "配对码错误")
        } catch (e: AdbTlsExportException) {
            return false to "TLS 密钥导出失败（需要 Android 11+ 的 TLS exporter）：${e.message}"
        } catch (e: AdbPairingException) {
            return false to "配对失败：${e.message}"
        } catch (e: Exception) {
            Log.w(TAG, "wireless pairing failed", e)
            return false to "配对失败：${e.message ?: e.javaClass.simpleName}"
        } catch (e: Throwable) {
            // JNI 未注册或 native 库损坏时抛的是 Error，不能让它穿透到调用线程。
            Log.w(TAG, "wireless pairing native failure", e)
            return false to "配对失败（native）：${e.message ?: e.javaClass.simpleName}"
        }
        if (!paired) return false to "配对被 adbd 拒绝，请检查配对码是否为本机当前显示的 6 位码"

        pairingPort = port
        Log.i(TAG, "wireless pairing succeeded on port $port (app public key now trusted by adbd)")
        // 配对成功后 adbd 通常需要片刻才发布/重启 connect 服务，这里尽力立即建立通道。
        val connectPort = discoverPort(AdbMdns.TLS_CONNECT, timeoutMs.coerceAtMost(10_000))
        if (connectPort > 0 && tryConnect(connectPort)) {
            wirelessPort = connectPort
            return true to "配对成功，无线调试提权通道已建立（端口 $connectPort）"
        }
        return true to "应用公钥已被 adbd 信任，但连接服务尚未就绪，请稍后重试「启用无线调试提权」。"
    }

    /**
     * 一次性替代方案：导出「本应用正在使用的 ADB 密钥」，供电脑上的 adb pair 使用。
     *
     * 电脑侧步骤（需 adb 已安装）：
     *   1. 把返回的 PRIVATE KEY 保存为 `~/.android/adbkey`（权限 600）；
     *   2. 把返回的 PUBLIC KEY 保存为 `~/.android/adbkey.pub`；
     *   3. 手机开启「开发者选项 → 无线调试 → 使用配对码配对设备」；
     *   4. 电脑执行 `adb pair <手机IP>:<pairing端口> <6位码>`。
     * 这样 adbd 写入信任列表的是本应用公钥，应用随后可直接走 connect 流程。
     *
     * 注意：私钥属于敏感数据，应由用户显式触发并妥善保管，不要写入日志。
     */
    fun exportAdbKeyForPcPairing(): Pair<String, String> = adbKey.exportPrivateKeyPem() to adbKey.exportPublicKey()

    /** 最近一次发现的配对服务端口（供 UI 展示给电脑 adb pair 使用）。 */
    fun lastPairingPort(): Int = pairingPort

    /** mDNS 发现指定本机服务，返回端口；失败返回 0。 */
    private fun discoverPort(serviceType: String, timeoutMs: Long): Int {
        val latch = CountDownLatch(1)
        val portHolder = AtomicInteger(0)
        val mdns = AdbMdns(context, serviceType) { port ->
            if (port > 0) {
                portHolder.set(port)
                latch.countDown()
            }
        }
        mdns.start()
        val found = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        mdns.stop()
        return if (found) portHolder.get() else 0
    }

    /**
     * 对已发现的本机端口完成 ADB 握手；只有收到 A_CNXN 才算成功。
     *
     * 无线调试开关抖动 / mdns 端口陈旧时，adbd 经常在 STLS 切换瞬间断连，
     * 单次握手失败不能判定公钥被拒——这里做小规模重试（指数退避）再放弃。
     */
    private fun tryConnect(port: Int, timeoutMs: Int = 10_000): Boolean {
        synchronized(adbLock) {
            var lastError: String? = null
            for (attempt in 0 until HANDSHAKE_ATTEMPTS) {
                if (attempt > 0) {
                    runCatching { adbSession?.close() }
                    adbSession = null
                    try { Thread.sleep(250L * attempt) } catch (_: InterruptedException) {}
                }
                try {
                    runCatching { adbSession?.close() }
                    adbSession = null
                    val client = AdbClient("127.0.0.1", port, adbKey, 60_000)
                    client.connect()
                    adbSession = client
                    wirelessPort = port
                    return true
                } catch (e: Exception) {
                    lastError = e.message
                    Log.w(TAG, "wireless adb handshake failed (attempt ${attempt + 1}): ${e.message}")
                }
            }
            wirelessPort = 0
            Log.w(TAG, "wireless adb handshake abandoned after $HANDSHAKE_ATTEMPTS attempts: $lastError")
            return false
        }
    }

    // ---- 无线 ADB（uid 2000） ----

    /**
     * One authorized session reused across commands. Re-handshaking on every
     * exec repeatedly proves the public key to adbd, which makes a dropped
     * channel look like a rejected key and costs a TLS handshake per command.
     */
    private var adbSession: AdbClient? = null
    private val adbLock = Any()

    /**
     * 身份探针前缀：与被测命令在**同一条 shell 流**里执行。
     *
     * 两条硬约束决定了必须这么做：
     *  1. 探针必须与命令同流——只有这样拿到的 uid 才是「真正执行这条命令的那个
     *     shell」的 uid，而不是另起一条流探测出来的。
     *  2. **一条命令只能开一条 adb 流**。MIUI adbd 会把上一条流的残帧投递给下一条流，
     *     表现为新流收到 A_CLSE 而非 A_OKAY，即「adbd refused shell stream
     *     (CLSE before OKAY)」——命令被误判为拒流并回落到 app-uid。
     *     因此不能「先探针再执行」（那是两条流），只能把探针内联进同一条流。
     *
     * 门禁也放在 shell 内：uid 不是 2000/0 时 shell 直接 exit 126，
     * **命令不会被执行**，Kotlin 侧据此返回显式的 PRIVILEGE_DEGRADED 错误。
     *
     * 探针只取 uid（不取 SELinux context）：context 用命令替换读取会把结尾的 NUL
     * 字节带进 mksh 的命令替换，触发「ignored null byte」告警并污染 stdout。
     * context 由独立的身份探测命令获取（见 [probeIdentity]）。
     */
    private val PROBE_PREFIX: String =
        "__dsh_uid=\$(id -u 2>/dev/null || /system/bin/id -u 2>/dev/null); " +
            "printf 'DSH_PROBE:%s\\n' \"\$__dsh_uid\"; " +
            "if [ \"\$__dsh_uid\" != 2000 ] && [ \"\$__dsh_uid\" != 0 ]; then exit 126; fi; "

    private data class ProbeResult(val found: Boolean, val uid: Int?, val rest: String)

    /**
     * 剥离探针行。探针行必须位于 stdout 首位（探针先于命令执行），
     * 找不到时 found=false —— 说明 shell 根本没跑起来，按通道异常处理。
     */
    private fun extractProbe(stdout: String): ProbeResult {
        val marker = "DSH_PROBE:"
        if (!stdout.startsWith(marker)) return ProbeResult(false, null, stdout)
        val lineEnd = stdout.indexOf('\n')
        val line = if (lineEnd < 0) stdout.substring(marker.length) else stdout.substring(marker.length, lineEnd)
        // 探针行之后才是命令自身的 stdout；探针行之前的内容（理论上为空）原样保留。
        val rest = if (lineEnd < 0) "" else stdout.substring(lineEnd + 1)
        return ProbeResult(true, line.trim().toIntOrNull(), rest)
    }

    /** uid 2000 是标准 adb shell；uid 0 是 adbd 以 root 运行，同样是提权。 */
    private fun isPrivilegedUid(uid: Int): Boolean = uid == 2000 || uid == 0

    /**
     * @param gated true=执行前用内联探针校验提权身份（普通命令用）；
     *   false=原样执行并由调用方自己解析输出（身份探测命令用：它要测的就是
     *   「当前到底是不是提权身份」，不能被提权门禁提前挡掉）。
     */
    private fun adbShellCommand(
        command: String,
        cwd: String?,
        timeoutMs: Int,
        gated: Boolean = true,
    ): Result? {
        if (wirelessPort <= 0) {
            // 系统无线调试开关明确关闭时不可能发现 adbd：跳过 5s mDNS 等待，
            // 直接走 app-uid。开关重新打开后下一条命令会再次尝试发现。
            val enabled = runCatching {
                ai.deepseek.dsh.android.bridge.CapabilityManager.isWirelessDebuggingEnabled(context)
            }.getOrDefault(true)
            if (!enabled) {
                lastAdbError = "无线调试未开启"
                return null
            }
            // adbd rotates its listening port when wireless debugging restarts,
            // so a dead channel is re-discovered instead of staying disabled.
            if (!enableWirelessPrivileges(5_000)) {
                lastAdbError = "无线调试通道建立失败（mDNS 未发现 adbd 或握手被拒）"
                return null
            }
        }
        // D3：执行前在同一条流里实测身份。实测 uid 不是 2000/0 就直接报错，
        // 既不执行这条命令，也不悄悄改走 app-uid 冒充成功。
        val inner = if (cwd.isNullOrBlank()) command else "cd ${quote(cwd)} && $command"
        val full = if (gated) PROBE_PREFIX + inner else inner
        synchronized(adbLock) {
            for (attempt in 0 until 3) {
                if (attempt > 0) {
                    // Second and third attempts re-discover the port and rebuild
                    // the session so a restarted adbd is picked up.
                    runCatching { adbSession?.close() }
                    adbSession = null
                    if (!enableWirelessPrivileges(5_000)) return null
                }
                try {
                    val client = adbSession ?: AdbClient("127.0.0.1", wirelessPort, adbKey, 60_000)
                        .also { it.connect(); adbSession = it }
                    val out = StringBuilder()
                    val err = StringBuilder()
                    val code = client.shellCommand(
                        full,
                        { chunk -> out.append(String(chunk)) },
                        { chunk -> err.append(String(chunk)) },
                        timeoutMs + 3_000,
                    )
                    // 剥离身份探针行：调用方看到的 stdout 必须与未加探针时一致。
                    // ungated（身份探测命令）没有探针行，stdout 原样返回。
                    val probe = if (gated) extractProbe(out.toString()) else ProbeResult(false, null, out.toString())
                    if (gated && !probe.found) {
                        // 探针没出现 = shell 根本没执行这条命令：按通道异常重试，
                        // 绝不能在没有实测身份的情况下假设有提权。
                        throw IllegalStateException("身份探针未出现在输出中（shell 未执行该命令）")
                    }
                    val stdoutText = probe.rest
                    val observedUid = probe.uid
                    val privileged = observedUid != null && isPrivilegedUid(observedUid)
                    if (observedUid != null) {
                        // 实测 uid 覆盖旧缓存：通道还在不代表还是提权身份。
                        verifiedIdentity = ShellIdentity(
                            observedUid,
                            verifiedIdentity?.context.orEmpty(),
                            if (privileged) "adb-wireless" else "app-uid",
                        )
                        lastIdentityProbeAt = System.currentTimeMillis()
                    }
                    // shell,v2 拿到真实退出码；v1 拿不到（-1），保持旧语义按 0 上报。
                    lastAdbError = null
                    privilegedEver = true
                    // D3：实测身份无法证明提权时明确报错，不允许继续以 adb-wireless 冒充提权。
                    if (gated && !privileged) {
                        val message = "PRIVILEGE_DEGRADED: 提权通道实测 uid=" +
                            (observedUid?.toString() ?: "未知（身份探针无输出）") +
                            "（期望 2000），本次命令未执行；" +
                            "请确认开发者选项中的无线调试会话仍为 shell 权限。"
                        Log.w(TAG, message)
                        lastPrivilegeDegraded = message
                        return Result(126, stdoutText, err.toString() + "\n" + message, "adb-unprivileged")
                            .copy(degraded = message, degradedCode = PRIVILEGE_DEGRADED)
                    }
                    lastPrivilegeDegraded = null
                    lastAdbFailureKind = null
                    recordActual("adb-wireless", observedUid ?: 2000, lastIdentityProbeAt)
                    return Result(if (code >= 0) code else 0, stdoutText, err.toString(), "adb-wireless")
                } catch (e: java.net.SocketTimeoutException) {
                    // F1：命令超时 ≠ 提权通道失效。长命令（pip install / 源码编译）可能
                    // 超过读超时；此时**不重试**（避免重复副作用）也不静默降级成 app-uid，
                    // 而是明确报 COMMAND_TIMEOUT 交给调用方决定是否延长 timeoutMs。
                    lastAdbFailureKind = "TIMEOUT"
                    lastAdbError = "命令执行超时（${timeoutMs}ms）"
                    runCatching { adbSession?.close() }
                    adbSession = null
                    Log.w(TAG, "adb command timed out after ${timeoutMs}ms (not a privilege degradation)")
                    return Result(-1, "", "COMMAND_TIMEOUT: 命令在 ${timeoutMs}ms 内未返回；" +
                        "提权通道未判定为降级，未改走 app-uid，也未重试。可增大 timeoutMs 后重试。",
                        "adb-wireless").copy(degradedCode = "COMMAND_TIMEOUT")
                } catch (e: Exception) {
                    lastAdbFailureKind = "CHANNEL"
                    lastAdbError = e.message ?: e.javaClass.simpleName
                    verifiedIdentity = null
                    Log.w(TAG, "adb exec failed (attempt ${attempt + 1}): ${e.message}")
                    runCatching { adbSession?.close() }
                    adbSession = null
                }
            }
            wirelessPort = 0
            verifiedIdentity = null
            return null
        }
    }

    /** Verify the cached session still works; re-establish when adbd dropped it. */
    fun ensureChannel(): Boolean = synchronized(adbLock) {
        if (wirelessPort > 0 && adbSession != null) {
            if (adbShellCommand("true", null, 5_000) != null) return true
        }
        adbSession?.let { runCatching { it.close() } }
        adbSession = null
        return enableWirelessPrivileges(8_000)
    }

    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** 唯一的身份探测命令；adb 与 app-uid 两个后端都用它实测身份。 */
    private val IDENTITY_PROBE = "id -u 2>/dev/null; cat /proc/self/attr/current 2>/dev/null"

    // ---- 应用自身 UID（永远可用的退路） ----

    private fun appUidCommand(command: String, cwd: String?, timeoutMs: Int, runtimeEnv: Boolean = true): Result {
        val builder = ProcessBuilder("/system/bin/sh", "-c", command)
        if (cwd != null) builder.directory(java.io.File(cwd))
        // F5/F10：只有命令确实调用运行时（node/python/pip/npm）时才注入
        // PATH/LD_LIBRARY_PATH；bash 调 curl、screencap 等系统二进制保持干净环境，
        // 否则 shimlib 里运行时的旧 libcrypto/libunwindstack 会让系统二进制链接失败。
        if (runtimeEnv) AppNativeRuntime.applyEnv(builder.environment())
        val process = builder.start()
        val stdout = StringBuilder()
        val stderr = StringBuilder()
        val out = Thread {
            BufferedReader(InputStreamReader(process.inputStream)).use { r ->
                r.forEachLine { stdout.append(it).append('\n') }
            }
        }
        val err = Thread {
            BufferedReader(InputStreamReader(process.errorStream)).use { r ->
                r.forEachLine { stderr.append(it).append('\n') }
            }
        }
        out.start(); err.start()
        val finished = process.waitFor(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroy()
            if (!process.waitFor(500, TimeUnit.MILLISECONDS)) process.destroyForcibly()
            out.join(500); err.join(500)
            return Result(-1, stdout.toString(), "timeout after ${timeoutMs}ms", "app-uid")
        }
        out.join(500); err.join(500)
        return Result(process.exitValue(), stdout.toString(), stderr.toString(), "app-uid")
    }

    /** 当前应用的沙箱目录，供 DSH 解析相对路径。 */
    fun appHome(): String = context.filesDir.parent ?: context.filesDir.absolutePath

    /** 列出目录，供 DSH 的文件浏览能力使用。 */
    fun listDir(path: String): JSONArray {
        val out = JSONArray()
        val dir = java.io.File(path)
        if (!dir.isDirectory) return out
        dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
            out.put(JSONObject()
                .put("name", f.name)
                .put("path", f.absolutePath)
                .put("directory", f.isDirectory)
                .put("size", if (f.isFile) f.length() else 0L)
            )
        }
        return out
    }

    companion object {
        private const val TAG = "DeviceShell"
        /** 提权通道实测身份与期望不符时使用的机器可读错误码。 */
        const val PRIVILEGE_DEGRADED = "PRIVILEGE_DEGRADED"
        /** 单端口握手重试次数：STLS 切换瞬间的偶发断连不应直接判定通道失败。 */
        private const val HANDSHAKE_ATTEMPTS = 3
        /** status 接口复用最近一次实测身份的窗口，避免每次状态查询都跑一次 shell。 */
        private const val IDENTITY_TTL_MS = 30_000L
        @Volatile private var latestBackend: String = "app-uid"
        @Volatile private var latest: DeviceShell? = null

        /** 进程内最近创建的 shell 实例的后端；仅用于无法注入宿主引用的状态查询。 */
        fun currentBackend(): String = latest?.backend() ?: latestBackend
    }
}
