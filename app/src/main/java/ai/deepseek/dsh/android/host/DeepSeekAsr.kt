package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONObject
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.Locale
import java.util.UUID

/**
 * 宿主侧的 DeepSeek 官方远程 ASR 桥，供 Worker 里的语音插件通过同源 RPC 调用。
 *
 * - 唯一入口 [METHOD]：`dsha.asr.transcribe`。入参可以是工作区音频文件 `path`，
 *   也可以是插件在内存中已经编码好的 `audioBase64`（`client-ui-voice-input` 产出的
 *   16 kHz 单声道 PCM16 WAV 属于后者）。base64 输入写入应用私有缓存，不落仓库。
 * - 网络走宿主 `HttpURLConnection` 的 HTTPS，凭证只从应用私有偏好
 *   `credential.DEEPSEEK_API_KEY` 读取，绝不写入源码、日志或返回给页面。
 * - 只接受 16-bit PCM WAV 或 Ogg Opus，先本地校验 8 MiB / 120 秒，再调用 API。
 * - 所有失败返回 `{ok:false,error:{code,message}}`，不伪造成功。
 */
class DeepSeekAsr(private val context: Context) {

    fun supports(method: String): Boolean = method == METHOD

    /** 供 LocalDshHost 的 RPC 分发调用；返回值自带 ok/error 信封。 */
    fun handle(method: String, args: JSONObject): JSONObject =
        if (method == METHOD) transcribe(args)
        else failure("UNSUPPORTED", "未知的语音识别桥方法：$method")

    /**
     * args: {path?, audioBase64?, filename?} →
     * {ok:true, text, duration_ms, request_id, provider} 或 {ok:false,error:{code,message}}。
     */
    fun transcribe(args: JSONObject): JSONObject {
        val key = apiKey()
            ?: return failure("CREDENTIAL_MISSING", "尚未配置 DeepSeek 凭据，请在 设置 → 模型接入 填写 DEEPSEEK_API_KEY")
        val requested = args.optString("path", "").trim()
        val encoded = args.optString("audioBase64", "").trim()
        if (requested.isEmpty() && encoded.isEmpty()) {
            return failure("AUDIO_REQUIRED", "缺少录音，请提供工作区音频文件路径或 audioBase64")
        }

        var temporary: File? = null
        try {
            val source = if (requested.isNotEmpty()) {
                resolveWithin(requested)
            } else {
                val bytes = try {
                    Base64.getDecoder().decode(encoded)
                } catch (e: IllegalArgumentException) {
                    return failure("INVALID_BASE64", "录音数据不是合法的 base64")
                }
                if (bytes.isEmpty()) return failure("EMPTY_AUDIO", "录音数据为空")
                val dir = File(context.cacheDir, "dsh-asr").also { it.mkdirs() }
                val file = File(dir, "asr-${UUID.randomUUID()}.wav").also { it.writeBytes(bytes) }
                temporary = file
                file
            }
            if (!source.isFile) return failure("FILE_NOT_FOUND", "音频文件不存在：${source.name}")
            val size = source.length()
            if (size > MAX_BYTES) {
                return failure("AUDIO_TOO_LARGE", "音频 ${size} 字节，超过 8 MiB 上限，请缩短录音")
            }
            val info = inspect(source)
            if (!info.supported) {
                return failure("UNSUPPORTED_FORMAT", "仅支持 16-bit PCM WAV 或 Ogg Opus 录音，当前格式不被接受")
            }
            if (info.durationSeconds > MAX_DURATION_SECONDS) {
                return failure("AUDIO_TOO_LONG", "音频约 ${info.durationSeconds.toInt()} 秒，超过 120 秒上限，请缩短录音")
            }
            val bytes = FileInputStream(source).use { it.readBytes() }
            val name = safeName(args.optString("filename", ""), info.mime)
            return post(bytes, name, info.mime, key)
        } catch (e: AsrException) {
            return failure(e.code, e.message ?: "语音识别失败")
        } catch (e: Exception) {
            // 不打印异常文本：可能包含请求 URL 或头部；只回类型名。
            return failure("ASR_PREPARE_FAILED", "准备录音失败：${e.javaClass.simpleName}")
        } finally {
            temporary?.delete()
        }
    }

    /** 只从应用私有偏好读取凭据；与 DshHostEngine/AccountBridge 同一通道。 */
    private fun apiKey(): String? = try {
        context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
            .getString("credential.DEEPSEEK_API_KEY", "")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    /** 工作区文件必须落在 SAF 选定的文件目录内；content:// 工作区不支持直接读文件。 */
    private fun resolveWithin(raw: String): File {
        if (raw.contains('\u0000')) throw AsrException("PATH_INVALID", "路径含非法字符")
        val selected = DirectoryPicker.selectedPath()?.trim()
            ?: throw AsrException("WORKSPACE_NOT_SELECTED", "尚未选择工作区，无法读取录音文件")
        if (selected.startsWith("content://", ignoreCase = true)) {
            throw AsrException("WORKSPACE_NOT_FILE_BACKED", "当前工作区是 SAF URI，无法直接读取录音文件")
        }
        val root = try { File(selected).canonicalFile } catch (e: Exception) {
            throw AsrException("PATH_INVALID", "无法解析工作区路径：${e.javaClass.simpleName}")
        }
        val candidate = try {
            if (raw.startsWith("/") || WINDOWS_DRIVE.matches(raw)) File(raw).canonicalFile else File(root, raw).canonicalFile
        } catch (e: Exception) {
            throw AsrException("PATH_INVALID", "无法解析录音路径：${e.javaClass.simpleName}")
        }
        val base = root.path.trimEnd(File.separatorChar)
        val path = candidate.path.trimEnd(File.separatorChar)
        if (path != base && !path.startsWith(base + File.separator)) {
            throw AsrException("PATH_OUTSIDE_WORKSPACE", "录音路径越出工作区：$raw")
        }
        if (!candidate.isFile) throw AsrException("FILE_NOT_FOUND", "音频文件不存在：${candidate.name}")
        return candidate
    }

    private data class AudioInfo(val supported: Boolean, val mime: String, val durationSeconds: Double)

    /** WAV 从 RIFF chunk 读取实际采样参数，Ogg Opus 仅识别魔数（时长由 API 回报）。 */
    private fun inspect(file: File): AudioInfo {
        val head = ByteArray(minOf(file.length(), 64 * 1024L).toInt())
        FileInputStream(file).use { it.read(head) }
        if (head.size >= 4 && String(head, 0, 4, Charsets.US_ASCII) == "OggS") {
            return AudioInfo(true, "audio/ogg", 0.0)
        }
        if (head.size < 44 || String(head, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(head, 8, 4, Charsets.US_ASCII) != "WAVE"
        ) return AudioInfo(false, "", 0.0)

        var format = 0
        var channels = 0
        var sampleRate = 0
        var bits = 0
        var dataBytes = 0
        var pos = 12
        while (pos + 8 <= head.size) {
            val id = String(head, pos, 4, Charsets.US_ASCII)
            val length = u32(head, pos + 4)
            if (id == "fmt " && length >= 16 && pos + 24 <= head.size) {
                format = u16(head, pos + 8)
                channels = u16(head, pos + 10)
                sampleRate = u32(head, pos + 12)
                bits = u16(head, pos + 22)
            }
            if (id == "data") {
                dataBytes = length
                break
            }
            pos += 8 + length + (length and 1)
        }
        if (format != 1 || sampleRate !in SUPPORTED_RATES || channels !in 1..2 || bits != 16) {
            return AudioInfo(false, "", 0.0)
        }
        val seconds = if (dataBytes > 0) dataBytes.toDouble() / (sampleRate * channels * 2.0) else 0.0
        return AudioInfo(true, "audio/wav", seconds)
    }

    private fun u16(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8)

    private fun u32(bytes: ByteArray, at: Int): Int =
        (bytes[at].toInt() and 0xff) or ((bytes[at + 1].toInt() and 0xff) shl 8) or
            ((bytes[at + 2].toInt() and 0xff) shl 16) or ((bytes[at + 3].toInt() and 0xff) shl 24)

    private fun safeName(hint: String, mime: String): String {
        val extension = if (mime == "audio/ogg") ".ogg" else ".wav"
        val clean = hint.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9_.-]"), "_").take(72)
        val base = clean.ifBlank { "voice" }.trimEnd('.')
        return if (base.endsWith(".wav") || base.endsWith(".ogg")) base else base + extension
    }

    /** 同一条宿主 HTTPS 通道；密钥只放进请求头，日志只记状态码。 */
    private fun post(bytes: ByteArray, filename: String, mime: String, key: String): JSONObject {
        var connection: HttpURLConnection? = null
        try {
            val boundary = "----DshAsr" + UUID.randomUUID().toString().replace("-", "")
            connection = URL(ENDPOINT).openConnection() as HttpURLConnection
            connection.requestMethod = "POST"
            connection.connectTimeout = 15_000
            connection.readTimeout = 60_000
            connection.doOutput = true
            connection.doInput = true
            connection.setRequestProperty("Authorization", "Bearer $key")
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            DataOutputStream(connection.outputStream).use { out ->
                out.writeBytes("--$boundary\r\n")
                out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\"$filename\"\r\n")
                out.writeBytes("Content-Type: $mime\r\n\r\n")
                out.write(bytes)
                out.writeBytes("\r\n--$boundary--\r\n")
                out.flush()
            }
            val status = connection.responseCode
            if (status !in 200..299) return failure(httpCode(status), httpMessage(status))
            val body = connection.inputStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(8_192) }.orEmpty()
            val json = try { JSONObject(body) } catch (_: Exception) {
                return failure("INVALID_RESPONSE", "远程识别返回了无法解析的结果")
            }
            val text = json.optString("text", "")
            if (text.isEmpty()) return failure("EMPTY_TRANSCRIPT", "远程识别未返回文字")
            return JSONObject()
                .put("ok", true)
                .put("text", text)
                .put("duration_ms", json.optLong("duration_ms", 0L))
                .put("request_id", json.optString("request_id", ""))
                .put("provider", "deepseek-asr")
        } catch (_: Exception) {
            return failure("ASR_TRANSPORT", "连接远程识别服务失败，请检查网络后重试")
        } finally {
            connection?.disconnect()
        }
    }

    private fun httpCode(status: Int): String = when (status) {
        400 -> "ASR_BAD_AUDIO"
        401, 403 -> "CREDENTIAL_INVALID"
        408 -> "ASR_UPLOAD_TIMEOUT"
        413 -> "AUDIO_TOO_LARGE"
        429 -> "ASR_RATE_LIMITED"
        503 -> "ASR_BUSY"
        504 -> "ASR_TIMEOUT"
        else -> "ASR_HTTP_$status"
    }

    private fun httpMessage(status: Int): String = when (status) {
        400 -> "音频格式错误或缺少文件，请使用 16-bit PCM WAV 或 Ogg Opus"
        401, 403 -> "DeepSeek 凭据无效，请在 设置 → 模型接入 检查 DEEPSEEK_API_KEY"
        408 -> "上传超时，请检查网络后重试"
        413 -> "音频超过 8 MiB，请缩短录音"
        429 -> "请求过于频繁，请稍后再试"
        503 -> "识别服务繁忙，请稍后再试"
        504 -> "识别超时，请重试或缩短录音"
        else -> "远程识别失败（HTTP $status）"
    }

    private class AsrException(val code: String, message: String) : Exception(message)

    private fun failure(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))

    companion object {
        /** Worker 侧通过同源 `/api/dsha.asr.transcribe` 调用。 */
        const val METHOD = "dsha.asr.transcribe"
        private const val ENDPOINT = "https://api.deepseek.com/v1/tools/asr"
        private const val MAX_BYTES = 8 * 1024 * 1024
        private const val MAX_DURATION_SECONDS = 120
        private val SUPPORTED_RATES = setOf(8000, 16000, 22050, 24000, 32000, 44100, 48000)
        private val WINDOWS_DRIVE = Regex("^[A-Za-z]:[\\\\/].*")
    }
}
