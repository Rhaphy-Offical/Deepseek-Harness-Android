package ai.deepseek.dsh.android.host.adb

import android.net.ssl.SSLSockets
import android.os.Build
import android.util.Log
import moe.shizuku.manager.adb.PairingContext
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.net.ssl.SSLSocket

private const val TAG = "AdbPairClient"

private const val kCurrentKeyHeaderVersion = 1.toByte()
private const val kMinSupportedKeyHeaderVersion = 1.toByte()
private const val kMaxSupportedKeyHeaderVersion = 1.toByte()
private const val kMaxPeerInfoSize = 8192
private const val kMaxPayloadSize = kMaxPeerInfoSize * 2

private const val kExportedKeyLabel = "adb-label\u0000"
private const val kExportedKeySize = 64

private const val kPairingPacketHeaderSize = 6

/**
 * adbd 配对协议所需的 SPAKE2 原语。
 *
 * Shizuku 通过 `System.loadLibrary("adb")` 加载 libadb.so，由 BoringSSL 的
 * `SPAKE2_CTX_new/generate_msg/process_msg` 与 `EVP_aead_aes_128_gcm` 实现。
 * 本项目已把 Shizuku 官方 APK 中的 libadb.so 按 ABI 打包进 app/src/main/jniLibs，
 * 并提供与其 JNI 注册类名一致的 moe.shizuku.manager.adb.PairingContext，
 * 因此 [available] 应为 true；若 native 库加载或 JNI 注册失败，pairWireless 会
 * fail-closed 并返回可读错误，绝不伪装配对成功。
 */
object NativeSpake2 {
    @Volatile
    private var loaded = false

    @Volatile
    private var failed = false

    fun available(): Boolean {
        if (loaded) return true
        if (failed) return false
        return synchronized(this) {
            if (loaded) true
            else if (failed) false
            else try {
                System.loadLibrary("adb")
                loaded = true
                true
            } catch (e: Throwable) {
                Log.i(TAG, "libadb.so unavailable: ${e.message}")
                failed = true
                false
            }
        }
    }
}

/** PairingContext 的 JNI 镜像已移到 `moe.shizuku.manager.adb.PairingContext`，与 libadb.so 注册类名一致。 */
private class PeerInfo(val type: Byte, data: ByteArray) {

    val data = ByteArray(kMaxPeerInfoSize - 1)

    init {
        data.copyInto(this.data, 0, 0, data.size.coerceAtMost(kMaxPeerInfoSize - 1))
    }

    fun writeTo(buffer: ByteBuffer) {
        buffer.put(type)
        buffer.put(data)
    }

    companion object {
        fun readFrom(buffer: ByteBuffer): PeerInfo {
            val type = buffer.get()
            val data = ByteArray(kMaxPeerInfoSize - 1)
            buffer.get(data)
            return PeerInfo(type, data)
        }
    }
}

private class PairingPacketHeader(val version: Byte, val type: Byte, val payload: Int) {

    enum class Type(val value: Byte) {
        SPAKE2_MSG(0.toByte()),
        PEER_INFO(1.toByte()),
    }

    fun writeTo(buffer: ByteBuffer) {
        buffer.put(version)
        buffer.put(type)
        buffer.putInt(payload)
    }

    companion object {
        fun readFrom(buffer: ByteBuffer): PairingPacketHeader? {
            val version = buffer.get()
            val type = buffer.get()
            val payload = buffer.int
            if (version < kMinSupportedKeyHeaderVersion || version > kMaxSupportedKeyHeaderVersion) {
                Log.e(TAG, "PairingPacketHeader version mismatch: $version")
                return null
            }
            if (type != Type.SPAKE2_MSG.value && type != Type.PEER_INFO.value) {
                Log.e(TAG, "Unknown PairingPacket type: $type")
                return null
            }
            if (payload <= 0 || payload > kMaxPayloadSize) {
                Log.e(TAG, "Unsafe pairing payload size: $payload")
                return null
            }
            return PairingPacketHeader(version, type, payload)
        }
    }
}

/**
 * 无线调试「使用配对码配对设备」流程客户端，协议逐行对齐 Shizuku 的 AdbPairingClient。
 *
 * 1. 与 `_adb-tls-pairing._tcp` 服务建立 TLS（客户端证书是本应用自签 RSA 证书）；
 * 2. 通过 TLS exporter 导出 64 字节 `adb-label\0` keyMaterial，与 6 位码拼成 SPAKE2 password；
 * 3. SPAKE2 交换 33 字节消息，用派生出的 AES-128-GCM 密钥加密 PeerInfo；
 * 4. PeerInfo 携带本应用 RSA 公钥（524 字节 ADB 结构），adbd 解密后把该公钥写入信任列表。
 *
 * 步骤 3 依赖 native SPAKE2，见 [NativeSpake2]。
 */
class AdbPairingClient(
    private val host: String,
    private val port: Int,
    private val pairCode: String,
    private val key: AdbKey,
    private val timeoutMs: Long = 30_000,
) : Closeable {

    private enum class State { Ready, ExchangingMsgs, ExchangingPeerInfo, Stopped }

    private lateinit var socket: Socket
    private lateinit var sslSocket: SSLSocket
    private lateinit var inputStream: DataInputStream
    private lateinit var outputStream: DataOutputStream
    private lateinit var pairingContext: PairingContext

    private val peerInfo = PeerInfo(0.toByte(), key.adbPublicKey)
    private var state: State = State.Ready

    fun start(): Boolean {
        setupTlsConnection()
        state = State.ExchangingMsgs
        if (!doExchangeMsgs()) {
            state = State.Stopped
            return false
        }
        state = State.ExchangingPeerInfo
        if (!doExchangePeerInfo()) {
            state = State.Stopped
            return false
        }
        state = State.Stopped
        return true
    }

    private fun setupTlsConnection() {
        if (!NativeSpake2.available()) throw AdbSpake2UnavailableException()
        socket = Socket()
        socket.tcpNoDelay = true
        socket.connect(InetSocketAddress(host, port), timeoutMs.toInt())
        socket.soTimeout = timeoutMs.toInt()

        sslSocket = key.sslContext.socketFactory.createSocket(socket, host, port, true) as SSLSocket
        // 包装后的 SSL socket 不会继承底层 socket 的超时，必须再设一次。
        sslSocket.soTimeout = timeoutMs.toInt()
        sslSocket.startHandshake()
        Log.d(TAG, "Pairing TLS handshake succeeded")

        inputStream = DataInputStream(sslSocket.inputStream)
        outputStream = DataOutputStream(sslSocket.outputStream)

        val keyMaterial = exportKeyingMaterial(sslSocket)
        val pairCodeBytes = pairCode.toByteArray(Charsets.UTF_8)
        val password = ByteArray(pairCodeBytes.size + keyMaterial.size)
        pairCodeBytes.copyInto(password)
        keyMaterial.copyInto(password, pairCodeBytes.size)

        pairingContext = PairingContext.create(password)
            ?: throw AdbPairingException("SPAKE2 上下文创建失败")
    }

    /**
     * TLS 1.3 exporter（RFC 5705）。API 31+ 有公开 API `android.net.ssl.SSLSockets`；
     * Android 11（API 30，无线调试首发版本）只能反射平台 Conscrypt 的隐藏 API。
     */
    private fun exportKeyingMaterial(sslSocket: SSLSocket): ByteArray {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SSLSockets.isSupportedSocket(sslSocket)) {
            return try {
                SSLSockets.exportKeyingMaterial(sslSocket, kExportedKeyLabel, null, kExportedKeySize)
                    ?: throw AdbTlsExportException(IllegalStateException("null keying material"))
            } catch (e: Throwable) {
                throw AdbTlsExportException(e)
            }
        }
        data class Attempt(
            val className: String,
            val parameterTypes: Array<Class<*>>,
            val target: Any?,
            val arguments: Array<Any?>,
        )

        val socketArgs = arrayOf<Any?>(sslSocket, kExportedKeyLabel, null, kExportedKeySize)
        val socketTypes = arrayOf<Class<*>>(
            SSLSocket::class.java, String::class.java, ByteArray::class.java, Int::class.javaPrimitiveType!!,
        )
        val instanceArgs = arrayOf<Any?>(kExportedKeyLabel, null, kExportedKeySize)
        val instanceTypes = arrayOf<Class<*>>(String::class.java, ByteArray::class.java, Int::class.javaPrimitiveType!!)
        val attempts = listOf(
            Attempt("com.android.org.conscrypt.Conscrypt", socketTypes, null, socketArgs),
            Attempt("android.net.ssl.SSLSockets", socketTypes, null, socketArgs),
            Attempt("javax.net.ssl.SSLSocket", instanceTypes, sslSocket, instanceArgs),
        )
        val errors = StringBuilder()
        for (attempt in attempts) {
            try {
                val method = Class.forName(attempt.className).getMethod("exportKeyingMaterial", *attempt.parameterTypes)
                val result = method.invoke(attempt.target, *attempt.arguments) as? ByteArray
                if (result != null && result.size == kExportedKeySize) return result
            } catch (e: Throwable) {
                errors.append(attempt.className).append(':').append(e.message).append(';')
            }
        }
        throw AdbTlsExportException(IllegalStateException(errors.toString()))
    }

    private fun createHeader(type: PairingPacketHeader.Type, payloadSize: Int) =
        PairingPacketHeader(kCurrentKeyHeaderVersion, type.value, payloadSize)

    private fun readHeader(): PairingPacketHeader? {
        val bytes = ByteArray(kPairingPacketHeaderSize)
        inputStream.readFully(bytes)
        return PairingPacketHeader.readFrom(ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN))
    }

    private fun writeHeader(header: PairingPacketHeader, payload: ByteArray) {
        val buffer = ByteBuffer.allocate(kPairingPacketHeaderSize).order(ByteOrder.BIG_ENDIAN)
        header.writeTo(buffer)
        outputStream.write(buffer.array())
        outputStream.write(payload)
        outputStream.flush()
        Log.d(TAG, "write pairing payload, size=${payload.size}")
    }

    private fun doExchangeMsgs(): Boolean {
        val msg = pairingContext.msg
        writeHeader(createHeader(PairingPacketHeader.Type.SPAKE2_MSG, msg.size), msg)

        val theirHeader = readHeader() ?: return false
        if (theirHeader.type != PairingPacketHeader.Type.SPAKE2_MSG.value) return false
        val theirMessage = ByteArray(theirHeader.payload)
        inputStream.readFully(theirMessage)
        return pairingContext.initCipher(theirMessage)
    }

    private fun doExchangePeerInfo(): Boolean {
        val buf = ByteBuffer.allocate(kMaxPeerInfoSize).order(ByteOrder.BIG_ENDIAN)
        peerInfo.writeTo(buf)
        val encrypted = pairingContext.encrypt(buf.array()) ?: return false
        writeHeader(createHeader(PairingPacketHeader.Type.PEER_INFO, encrypted.size), encrypted)

        val theirHeader = readHeader() ?: return false
        if (theirHeader.type != PairingPacketHeader.Type.PEER_INFO.value) return false
        val theirMessage = ByteArray(theirHeader.payload)
        inputStream.readFully(theirMessage)
        val decrypted = pairingContext.decrypt(theirMessage) ?: throw AdbInvalidPairingCodeException()
        if (decrypted.size != kMaxPeerInfoSize) {
            Log.e(TAG, "Unexpected PeerInfo size: ${decrypted.size}")
            return false
        }
        PeerInfo.readFrom(ByteBuffer.wrap(decrypted))
        return true
    }

    override fun close() {
        try { inputStream.close() } catch (e: Throwable) {}
        try { outputStream.close() } catch (e: Throwable) {}
        // 必须显式关闭 SSLSocket：只关底层 Socket 会留下 TLS 会话/缓冲区。
        if (::sslSocket.isInitialized) {
            try { sslSocket.close() } catch (e: Throwable) {}
        }
        try { socket.close() } catch (e: Throwable) {}
        // setupTlsConnection 在创建 context 之后若抛异常，state 仍是 Ready，
        // 旧实现会跳过 destroy() 造成 native 指针泄漏。
        if (::pairingContext.isInitialized) {
            try { pairingContext.destroy() } catch (e: Throwable) {}
        }
    }

    companion object {
        /** 是否已具备完成配对所需的 native SPAKE2 实现。 */
        fun spake2Available(): Boolean = NativeSpake2.available()
    }
}
