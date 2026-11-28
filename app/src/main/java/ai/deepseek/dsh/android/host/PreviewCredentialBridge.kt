package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONObject

/**
 * preview Worker 凭据注入的 Kotlin 侧只读来源。
 *
 * Worker（Web Worker 内的 DSH Host）的 VFS 是内存态，进程/页面重启后
 * `credentials.describe(DEEPSEEK_API_KEY)` 会退回 `configured:false`，真实对话报
 * `MISSING_CREDENTIAL`。经典宿主的凭据保存在应用私有 SharedPreferences，本类把
 * 那份凭据提供给启动期的单次注入脚本，不写日志、不写源码、不回传页面全局。
 */
class PreviewCredentialBridge(context: Context) {

    companion object {
        private const val PREFS_NAME = "dsh_android"

        /** 与 AccountBridge.API_KEY_REF / DshHostEngine 的默认引用一致。 */
        const val CREDENTIAL_REF: String = "DEEPSEEK_API_KEY"

        /** DshHostEngine.credentialsWrite 与 AccountBridge.keyName() 使用的键名。 */
        private const val CREDENTIAL_PREFIX = "credential."

        /** 历史版本曾直接以引用名作键；兼容读取，避免升级后丢失凭据。 */
        private const val LEGACY_KEY = CREDENTIAL_REF
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 只回配置状态与引用名，绝不回密钥文本。供诊断与 bridge type 使用。
     */
    fun describe(): JSONObject = JSONObject()
        .put("configured", apiKeyForRpc() != null)
        .put("ref", CREDENTIAL_REF)

    /**
     * 仅供 Kotlin 内部调用：读取应用私有偏好中的 API Key。
     *
     * 调用方只能把返回值拼进一次性的 `evaluateJavascript` 表达式；不要写入日志、
     * JS 全局、HTTP 路由返回值或 any 持久化到 VFS 的位置。
     */
    fun apiKeyForRpc(): String? =
        read(CREDENTIAL_PREFIX + CREDENTIAL_REF) ?: read(LEGACY_KEY)

    private fun read(key: String): String? = try {
        prefs.getString(key, "")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }
}
