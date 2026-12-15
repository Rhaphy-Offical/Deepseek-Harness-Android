package ai.deepseek.dsh.android.bridge

import android.content.Context
import org.json.JSONObject
import java.util.UUID

/**
 * 悬浮窗 → 设备内宿主的回环 RPC。
 *
 * token 只从宿主进程内读取，绝不写日志或回传调用方；
 * 所有失败都以 (false, {error}) 返回，不抛异常、不把「已请求」说成「已生效」。
 */
internal object FloatHostRpc {

    private const val PORT = 3080

    fun call(context: Context, method: String, payload: JSONObject): Pair<Boolean, JSONObject> = try {
        val host = (context.applicationContext as? ai.deepseek.dsh.android.DshApplication)?.localHost
            ?: return false to JSONObject().put("error", "宿主未初始化")
        val body = JSONObject()
            .put("type", "client-request")
            .put("rpcId", UUID.randomUUID().toString())
            .put("method", method)
            .put("payload", payload)
            .toString()
        val conn = java.net.URL("http://127.0.0.1:$PORT/api/$method").openConnection()
            as java.net.HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 1_500
        conn.readTimeout = 6_000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("X-Dsh-Local-Token", host.localToken())
        conn.doOutput = true
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (code !in 200..299) {
            false to JSONObject().put("error", "HTTP $code: ${text.take(400)}")
        } else {
            val envelope = JSONObject(text)
            val result = envelope.optJSONObject("result")
                ?: return false to JSONObject().put("error", "响应缺少 result")
            if (!result.optBoolean("ok")) {
                false to result
            } else {
                true to (result.optJSONObject("value") ?: JSONObject())
            }
        }
    } catch (e: Exception) {
        false to JSONObject().put("error", e.message ?: e.javaClass.simpleName)
    }
}
