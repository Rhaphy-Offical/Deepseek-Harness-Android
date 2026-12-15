package ai.deepseek.dsh.android.host.adb

import android.util.Log
import ai.deepseek.dsh.android.host.adb.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import ai.deepseek.dsh.android.host.adb.AdbProtocol.ADB_AUTH_SIGNATURE
import ai.deepseek.dsh.android.host.adb.AdbProtocol.ADB_AUTH_TOKEN
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_AUTH
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_CLSE
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_CNXN
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_MAXDATA
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_OKAY
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_OPEN
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_STLS
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_STLS_VERSION
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_VERSION
import ai.deepseek.dsh.android.host.adb.AdbProtocol.A_WRTE
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket

private const val TAG = "AdbClient"

class AdbClient(
    private val host: String,
    private val port: Int,
    private val key: AdbKey,
    /** 连接与读取超时（毫秒）；0 表示不限时，仅用于显式需要长等待的调用。 */
    private val timeoutMs: Int = 0,
) : Closeable {

    private lateinit var socket: Socket
    private lateinit var plainInputStream: DataInputStream
    private lateinit var plainOutputStream: DataOutputStream

    private var useTls = false

    private lateinit var tlsSocket: SSLSocket
    private lateinit var tlsInputStream: DataInputStream
    private lateinit var tlsOutputStream: DataOutputStream

    private val inputStream get() = if (useTls) tlsInputStream else plainInputStream
    private val outputStream get() = if (useTls) tlsOutputStream else plainOutputStream

    /** adbd 在 A_CNXN 载荷里通告的特性串（含 features=shell_v2,...），connect() 时填充。 */
    var advertisedFeatures: String = ""
        private set

    /**
     * 本连接内自增的 stream local id。实测 MIUI adbd 在每条流都用同一 localId 时会
     * 把上一条流的残帧（陈旧 A_CLSE / 幻影 A_OKAY）投递给新流，表现为 stdout 偶发
     * 全空或两条命令输出串台；每条流用唯一 id 后，残帧可按 id 过滤。
     */
    private val localIdCounter = AtomicInteger(0)

    fun connect() {
        socket = Socket()
        socket.tcpNoDelay = true
        if (timeoutMs > 0) {
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.soTimeout = timeoutMs
        } else {
            socket.connect(InetSocketAddress(host, port))
        }
        plainInputStream = DataInputStream(socket.getInputStream())
        plainOutputStream = DataOutputStream(socket.getOutputStream())

        write(A_CNXN, A_VERSION, A_MAXDATA, "host::")

        var message = read()
        if (message.command == A_STLS) {
            if (!BuildUtils.atLeast29()) {
                error("Connect to adb with TLS is not supported before Android 9")
            }
            write(A_STLS, A_STLS_VERSION, 0)

            val sslContext = key.sslContext
            tlsSocket = sslContext.socketFactory.createSocket(socket, host, port, true) as SSLSocket
            if (timeoutMs > 0) tlsSocket.soTimeout = timeoutMs
            tlsSocket.startHandshake()
            // 这只表示 TLS 传输层握手完成；adbd 仍可能因为公钥未授权而拒绝后续认证，
            // 真正的成功标志是收到 A_CNXN。
            Log.d(TAG, "TLS transport handshake done, awaiting A_CNXN")

            tlsInputStream = DataInputStream(tlsSocket.inputStream)
            tlsOutputStream = DataOutputStream(tlsSocket.outputStream)
            useTls = true

            message = read()
        }
        // 明文与 TLS 通道内的认证流程相同：adbd 先发 A_AUTH token 挑战（TLS 下公钥
        // 未授权时也一样，不能只期待 A_CNXN），签名通过才回 A_CNXN。
        message = completeAuthChallenge(message)
        if (message.command != A_CNXN) error("ADB authentication rejected (no A_CNXN); public key may not be trusted by adbd")
        advertisedFeatures = String(message.data ?: ByteArray(0), Charsets.UTF_8)
        Log.d(TAG, "ADB connection established (features=${advertisedFeatures.take(200)})")
    }

    /**
     * 完成 A_AUTH 挑战：先交签名；被拒（adbd 再次发 token）则上交公钥并等待
     * 用户在系统弹窗里允许。公钥已交出后仍收到 token 视为被拒，终止而不是死等。
     */
    private fun completeAuthChallenge(initial: AdbMessage): AdbMessage {
        var message = initial
        var publicKeySent = false
        while (message.command == A_AUTH) {
            if (message.arg0 != ADB_AUTH_TOKEN) error("not A_AUTH ADB_AUTH_TOKEN")
            write(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(message.data))
            message = read()
            if (message.command == A_AUTH && !publicKeySent) {
                publicKeySent = true
                write(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                message = read()
            }
        }
        return message
    }

    /**
     * 打开 `shell:` / `shell,v2:` 流执行一条命令。
     *
     * @param stdout stdout（v1 下 stderr 也混在这里，adbd v1 不分流）。
     * @param stderr stderr，仅 shell_v2 可用；v1 下不会回调。
     * @return 退出码；v1 协议拿不到退出码，返回 -1（由调用方决定兜底语义）。
     *
     * 协议层自证：只消费属于本流（arg1==localId 且 WRTE/CLSE 的 arg0==remoteId）的帧；
     * 同连接上其它/历史流的残帧一律丢弃，绝不当作本流的输出或关闭信号。
     * OPEN 后未收到 OKAY 就收到 CLSE，视为 adbd 拒流（抛错交由上层换会话重试），
     * 而不是返回一次「空输出成功」——那是 stdout 丢失被静默吞掉的根因。
     */
    fun shellCommand(
        command: String,
        stdout: ((ByteArray) -> Unit)?,
        stderr: ((ByteArray) -> Unit)?,
        readTimeoutMs: Int = 0,
    ): Int {
        // 每次命令按调用方给的整体超时设置读超时：长命令（pip install / 源码编译）不应
        // 被建连时的 60s 固定读超时切断（F1：命令超时被误判为通道断开→降级）。
        if (readTimeoutMs > 0) {
            try {
                (if (useTls) tlsSocket else socket).soTimeout = readTimeoutMs
            } catch (_: Exception) {
            }
        }
        val useV2 = advertisedFeatures.contains("shell_v2")
        val localId = localIdCounter.incrementAndGet()
        write(A_OPEN, localId, 0, (if (useV2) "shell,v2:" else "shell:") + command)

        var message = read()
        if (message.command == A_CLSE) error("adbd refused shell stream (CLSE before OKAY)")
        if (message.command != A_OKAY) error("not A_OKAY (got ${message.toStringShort()})")
        val remoteId = message.arg0
        return if (useV2) readShellV2(localId, remoteId, stdout, stderr)
        else readShellV1(localId, remoteId, stdout)
    }

    /** shell v1：无帧结构，stdout/stderr 合流，退出码未知（-1）。 */
    private fun readShellV1(localId: Int, remoteId: Int, stdout: ((ByteArray) -> Unit)?): Int {
        while (true) {
            val message = read()
            when (message.command) {
                A_WRTE -> {
                    if (message.arg1 == localId && message.arg0 == remoteId) {
                        if (message.data_length > 0) stdout?.invoke(message.data!!)
                    }
                    write(A_OKAY, localId, message.arg0)
                }
                A_CLSE -> {
                    if (message.arg1 == localId && message.arg0 == remoteId) {
                        write(A_CLSE, localId, remoteId)
                        return -1
                    }
                    // 其它流的陈旧 CLSE：忽略，继续等本流的真帧。
                }
                A_OKAY -> {
                    // 重复/异流 OKAY：流控无害，忽略。
                }
                else -> error("not A_WRTE or A_CLSE (got ${message.toStringShort()})")
            }
        }
    }

    /**
     * shell v2（AOSP ShellProtocol）：WRTE 载荷是 1 字节 id + 4 字节 LE 长度 + 数据的
     * 连续包流，可能跨 WRTE 切分，因此先累积再按包解析。
     * id: 0=stdin 1=stdout 2=stderr 3=exit(uint32) 4=close。
     */
    private fun readShellV2(localId: Int, remoteId: Int, stdout: ((ByteArray) -> Unit)?, stderr: ((ByteArray) -> Unit)?): Int {
        val buffer = ByteArrayOutputStream()
        var exitCode = -1
        while (true) {
            val message = read()
            when (message.command) {
                A_WRTE -> {
                    buffer.write(message.data ?: ByteArray(0))
                    val bytes = buffer.toByteArray()
                    var offset = 0
                    while (offset + 5 <= bytes.size) {
                        val id = bytes[offset].toInt() and 0xff
                        var length = 0
                        for (i in 1..4) length = length or ((bytes[offset + i].toInt() and 0xff) shl (8 * (i - 1)))
                        if (offset + 5 + length > bytes.size) break
                        val payload = bytes.copyOfRange(offset + 5, offset + 5 + length)
                        offset += 5 + length
                        when (id) {
                            1 -> if (payload.isNotEmpty()) stdout?.invoke(payload)
                            2 -> if (payload.isNotEmpty()) stderr?.invoke(payload)
                            3 -> if (payload.isNotEmpty()) exitCode = payload[0].toInt() and 0xff
                            4 -> { /* close：等 adbd 的 A_CLSE 收尾 */ }
                        }
                    }
                    buffer.reset()
                    buffer.write(bytes, offset, bytes.size - offset)
                    write(A_OKAY, localId, message.arg0)
                }
                A_CLSE -> {
                    if (message.arg1 == localId) {
                        write(A_CLSE, localId, message.arg0)
                        return exitCode
                    }
                }
                A_OKAY -> { /* 忽略异流/重复 OKAY */ }
                else -> error("not A_WRTE or A_CLSE (got ${message.toStringShort()})")
            }
        }
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) = write(AdbMessage(command, arg0, arg1, data))

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) = write(AdbMessage(command, arg0, arg1, data))

    private fun write(message: AdbMessage) {
        outputStream.write(message.toByteArray())
        outputStream.flush()
        Log.d(TAG, "write ${message.toStringShort()}")
    }

    private fun read(): AdbMessage {
        val buffer = ByteBuffer.allocate(AdbMessage.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN)

        inputStream.readFully(buffer.array(), 0, 24)

        val command = buffer.int
        val arg0 = buffer.int
        val arg1 = buffer.int
        val dataLength = buffer.int
        val checksum = buffer.int
        val magic = buffer.int
        val data: ByteArray?
        if (dataLength >= 0) {
            data = ByteArray(dataLength)
            inputStream.readFully(data, 0, dataLength)
        } else {
            data = null
        }
        val message = AdbMessage(command, arg0, arg1, dataLength, checksum, magic, data)
        message.validateOrThrow()
        Log.d(TAG, "read ${message.toStringShort()}")
        return message
    }

    override fun close() {
        try {
            plainInputStream.close()
        } catch (e: Throwable) {
        }
        try {
            plainOutputStream.close()
        } catch (e: Throwable) {
        }
        try {
            socket.close()
        } catch (e: Exception) {
        }

        if (useTls) {
            try {
                tlsInputStream.close()
            } catch (e: Throwable) {
            }
            try {
                tlsOutputStream.close()
            } catch (e: Throwable) {
            }
            try {
                tlsSocket.close()
            } catch (e: Exception) {
            }
        }
    }
}
