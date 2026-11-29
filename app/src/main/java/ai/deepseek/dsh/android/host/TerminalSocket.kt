package ai.deepseek.dsh.android.host

import org.json.JSONObject
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/**
 * `/api/terminal.ws` 的 RFC 6455 文本帧端点（帧编解码与 [MuxSocket] 同款）。
 *
 * 客户端 → 宿主：
 *   {"type":"open"} / {"type":"input","data":"..."} / {"type":"close"} / {"type":"ping"}
 * 宿主 → 客户端：
 *   {"type":"ready","sid":"..."} / {"type":"output","data":"..."} /
 *   {"type":"ended"} / {"type":"error","message":"..."} / {"type":"pong"}
 *
 * 鉴权在 LocalDshHost 的 WS 握手阶段完成（?token=<localToken> + Origin 白名单），
 * 这里只负责会话生命周期与字节流搬运。
 */
internal class TerminalSocket(
    private val socket: Socket,
    private val input: InputStream,
    private val output: OutputStream,
    private val streams: TerminalStreamService,
) : Runnable {

    @Volatile private var sid: String? = null
    @Volatile private var closed = false
    private val writeLock = Any()

    override fun run() {
        try {
            socket.soTimeout = 0 // 终端是长连接，不做读超时
            while (!closed) {
                val frame = readFrame() ?: break
                when (frame.opcode) {
                    OPCODE_CLOSE -> break
                    OPCODE_PING -> writeFrame(OPCODE_PONG, frame.payload)
                    OPCODE_TEXT -> handleText(String(frame.payload, Charsets.UTF_8))
                }
            }
        } catch (e: Exception) {
            // 连接断开属正常路径，不记 error 级别日志。
        } finally {
            cleanup()
        }
    }

    private fun handleText(text: String) {
        val msg = try { JSONObject(text) } catch (e: Exception) { return }
        when (msg.optString("type")) {
            "open" -> {
                if (sid != null) return
                val id = streams.open(msg.optString("cwd").ifBlank { null })
                sid = id
                val onData: (String) -> Unit = { data ->
                    send(JSONObject().put("type", "output").put("data", data))
                }
                val onEnd: () -> Unit = {
                    send(JSONObject().put("type", "ended"))
                }
                if (!streams.subscribe(id, onData, onEnd)) {
                    send(JSONObject().put("type", "error").put("message", "会话不存在：$id"))
                    cleanup()
                    return
                }
                send(JSONObject().put("type", "ready").put("sid", id))
            }
            "input" -> {
                val id = sid
                if (id == null) {
                    send(JSONObject().put("type", "error").put("message", "尚未 open 终端会话"))
                } else if (!streams.write(id, msg.optString("data"))) {
                    send(JSONObject().put("type", "error").put("message", "写入 stdin 失败：会话已关闭"))
                }
            }
            "close" -> {
                closed = true
            }
            "ping" -> send(JSONObject().put("type", "pong"))
        }
    }

    private fun send(obj: JSONObject) {
        if (closed) return
        try {
            writeFrame(OPCODE_TEXT, obj.toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            closed = true
        }
    }

    private fun cleanup() {
        if (closed && sid == null) {
            try { socket.close() } catch (_: Exception) {}
            return
        }
        closed = true
        sid?.let { streams.close(it) }
        sid = null
        try { socket.close() } catch (_: Exception) {}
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

    private fun writeFrame(opcode: Int, payload: ByteArray) = synchronized(writeLock) {
        val out = java.io.ByteArrayOutputStream()
        out.write(0x80 or opcode)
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
        output.write(out.toByteArray())
        output.flush()
    }

    companion object {
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA
    }
}
