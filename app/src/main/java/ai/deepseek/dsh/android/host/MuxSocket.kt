package ai.deepseek.dsh.android.host

import android.util.Log
import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.MessageDigest
import android.util.Base64

/**
 * 设备内宿主的 WebSocket 端点（RFC 6455 + DSH 的 remote mux 协议）。
 *
 * DSH 客户端用 `new WebSocket('/api/remote.mux')` 建立长连接，随后以
 * JSON 文本帧交换：
 *   客户端 → 宿主：{"type":"open","streamId","endpoint","payload"}
 *                {"type":"item"|"end"|"cancel", ...}
 *   宿主 → 客户端：{"type":"item","streamId","value"}
 *                {"type":"error","streamId","error":{...}}
 *                {"type":"end","streamId"}
 *
 * 设备内没有真实的 host 事件源，这里把 open 请求转成本地 RPC
 * （与 api 目录下的黄金契约一致），把结果按 item/end 回给客户端，
 * 让前端的连接保持稳定、交互能拿到响应。
 */
internal class MuxSocket(
    private val socket: Socket,
    private val input: InputStream,
    private val output: OutputStream,
    private val rpcResolver: (method: String, payload: JSONObject) -> Pair<Boolean, Any?>,
) : Runnable {

    override fun run() {
        try {
            socket.soTimeout = 0 // 长连接：不做读超时
            while (true) {
                val frame = readFrame() ?: break
                when (frame.opcode) {
                    OPCODE_CLOSE -> break
                    OPCODE_PING -> writeFrame(OPCODE_PONG, frame.payload)
                    OPCODE_TEXT -> handleText(String(frame.payload, Charsets.UTF_8))
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "mux socket closed: ${e.message}")
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleText(text: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        when (msg.optString("type")) {
            "open" -> {
                val streamId = msg.optString("streamId")
                val endpoint = msg.optString("endpoint")
                val payload = msg.optJSONObject("payload") ?: JSONObject()
                val (ok, value) = rpcResolver(endpoint, payload)
                if (ok) {
                    if (value != null) {
                        writeText(JSONObject()
                            .put("type", "item").put("streamId", streamId).put("value", value))
                    }
                    writeText(JSONObject().put("type", "end").put("streamId", streamId))
                } else {
                    writeText(JSONObject()
                        .put("type", "error").put("streamId", streamId)
                        .put("error", JSONObject()
                            .put("code", "UNSUPPORTED")
                            .put("message", "no local host for $endpoint")
                            .put("details", JSONObject())))
                }
            }
            "item", "end", "cancel" -> {
                // 单向流在本机宿主没有对端，收到即回 end，避免客户端悬挂。
                val streamId = msg.optString("streamId")
                if (streamId.isNotEmpty()) {
                    writeText(JSONObject().put("type", "end").put("streamId", streamId))
                }
            }
        }
    }

    private fun writeText(obj: JSONObject) {
        writeFrame(OPCODE_TEXT, obj.toString().toByteArray(Charsets.UTF_8))
    }

    // ---- RFC 6455 帧 ----

    private data class Frame(val opcode: Int, val payload: ByteArray)

    private fun readFrame(): Frame? {
        val b0 = input.read()
        if (b0 < 0) return null
        val opcode = b0 and 0x0F
        val b1 = input.read()
        if (b1 < 0) return null
        val masked = (b1 and 0x80) != 0
        var length = (b1 and 0x7F).toLong()
        when (length) {
            126L -> {
                val hi = input.read(); val lo = input.read()
                if (hi < 0 || lo < 0) return null
                length = ((hi shl 8) or lo).toLong()
            }
            127L -> {
                var v = 0L
                repeat(8) {
                    val b = input.read()
                    if (b < 0) return null
                    v = (v shl 8) or b.toLong()
                }
                length = v
            }
        }
        val mask = if (masked) ByteArray(4).also { readFully(it) } else null
        val payload = ByteArray(length.toInt())
        readFully(payload)
        if (mask != null) {
            for (i in payload.indices) {
                payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            }
        }
        return Frame(opcode, payload)
    }

    private fun readFully(buf: ByteArray) {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) throw java.io.IOException("eof")
            read += n
        }
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        val out = java.io.ByteArrayOutputStream()
        out.write(0x80 or opcode)
        // 服务端发出的帧不加掩码
        when {
            payload.size < 126 -> out.write(payload.size)
            payload.size <= 0xFFFF -> {
                out.write(126)
                out.write((payload.size shr 8) and 0xFF)
                out.write(payload.size and 0xFF)
            }
            else -> {
                out.write(127)
                for (i in 7 downTo 0) out.write((payload.size shr (i * 8)) and 0xFF)
            }
        }
        out.write(payload)
        synchronized(this) {
            output.write(out.toByteArray())
            output.flush()
        }
    }

    companion object {
        private const val TAG = "MuxSocket"
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA

        /** RFC 6455 的 Sec-WebSocket-Accept。 */
        fun acceptKey(key: String): String {
            val magic = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((key + magic).toByteArray(Charsets.ISO_8859_1))
            return Base64.encodeToString(digest, Base64.NO_WRAP)
        }
    }
}
