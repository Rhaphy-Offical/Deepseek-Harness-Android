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
    )

    /**
     * 执行一条命令。
     *
     * @param command 完整命令行，由调用方拼装；这里不做 shell 解析，避免引号歧义。
     * @param cwd 工作目录，null 表示应用私有目录。
     */
    fun exec(command: String, cwd: String? = null, timeoutMs: Int = 30_000): Result {
        val trimmed = command.trim()
        if (trimmed.startsWith("dshctl", ignoreCase = true) &&
            (trimmed.length == 6 || trimmed[6].isWhitespace())
        ) {
            val output = builtinHandler?.invoke(trimmed)
                ?: return Result(127, "", "dshctl: 宿主调度器未就绪", backend())
            return Result(0, if (output.endsWith("\n")) output else "$output\n", "", "dshctl")
        }
        val compatible = androidCommands.handle(trimmed)
        if (compatible != null) {
            return Result(compatible.exitCode, compatible.stdout, compatible.stderr, "android-api")
        }
        val adb = adbShellCommand(command, cwd, timeoutMs)
        if (adb != null) return adb
        return appUidCommand(command, cwd, timeoutMs)
    }

    /** 当前可用后端描述，供 DSH 的 host.describe 之类的接口上报。 */
    fun backend(): String {
        val value = if (wirelessPort > 0) "adb-wireless" else "app-uid"
        latestBackend = value
        return value
    }

    init {
        // 宿主在构造时即持有唯一的 shell；引擎的 host.describe 走 mux 时拿不到注入的
        // backend provider，改从进程内最近创建的 shell 取真实后端，避免硬编码 app-uid。
        latestBackend = backend()
        latest = this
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

    /** 对已发现的本机端口完成 ADB 握手；只有收到 A_CNXN 才算成功。 */
    private fun tryConnect(port: Int, timeoutMs: Int = 10_000): Boolean = try {
        AdbClient("127.0.0.1", port, adbKey, timeoutMs).use { client ->
            client.connect()
        }
        wirelessPort = port
        true
    } catch (e: Exception) {
        Log.w(TAG, "wireless adb handshake failed: ${e.message}")
        wirelessPort = 0
        false
    }

    // ---- 无线 ADB（uid 2000） ----

    private fun adbShellCommand(command: String, cwd: String?, timeoutMs: Int): Result? {
        if (wirelessPort <= 0) return null
        return try {
            AdbClient("127.0.0.1", wirelessPort, adbKey, timeoutMs).use { client ->
                client.connect()
                val full = if (cwd.isNullOrBlank()) command else "cd ${quote(cwd)} && $command"
                val out = StringBuilder()
                client.shellCommand(full) { chunk -> out.append(String(chunk)) }
                Result(0, out.toString(), "", "adb-wireless")
            }
        } catch (e: Exception) {
            Log.w(TAG, "adb exec failed: ${e.message}")
            wirelessPort = 0
            null
        }
    }

    private fun quote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    // ---- 应用自身 UID（永远可用的退路） ----

    private fun appUidCommand(command: String, cwd: String?, timeoutMs: Int): Result {
        val builder = ProcessBuilder("/system/bin/sh", "-c", command)
        if (cwd != null) builder.directory(java.io.File(cwd))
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
        @Volatile private var latestBackend: String = "app-uid"
        @Volatile private var latest: DeviceShell? = null

        /** 进程内最近创建的 shell 实例的后端；仅用于无法注入宿主引用的状态查询。 */
        fun currentBackend(): String = latest?.backend() ?: latestBackend
    }
}
