package ai.deepseek.dsh.android.host

import android.content.Context
import android.os.Build
import android.util.Base64
import android.util.Log
import ai.deepseek.dsh.android.bridge.CapabilityManager
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.TimeZone
import java.util.UUID

/**
 * DeepSeek 账号登录的 Android 适配：系统浏览器 OAuth 2.0 授权码 + S256 PKCE + 回环回调。
 *
 * 协议完全对齐 DSH 原版 `packages/account/deepseek-account`：
 * `auth_init` 生成 verifier/state/challenge，浏览器打开平台返回的 `/dsh/authorize`，
 * 平台把 `code`/`state` 回投到本机 `http://127.0.0.1:3080/oauth/callback`，
 * `auth_exchange` 用一次性 code 换 token；取消/超时走 `auth_cancel`。
 *
 * 安全约束：
 * - token、code、code_verifier、state 只留在 Host 进程；token 写入应用私有 SharedPreferences，
 *   绝不回传 WebView、绝不写日志、绝不写入源码。日志只有路径、HTTP 状态、biz_code、阶段。
 * - state 用 SHA-256 摘要后 `MessageDigest.isEqual` 常量时间比较；code/state 一次性消费；
 *   授权尝试最多 5 分钟（且不超过平台 `expires_in`）。
 * - 所有网络/解析失败转为可读中文文本，不向调用方抛异常。
 *
 * 线程约束：[start] 与 [handleCallback] 内有同步网络调用，调用方必须放在非主线程
 * （例如 `LocalDshHost` 的连接池线程）。`onToken` 在 [handleCallback] 的调用线程上执行。
 *
 * UI 反馈：[eventSink] 在登录成功或每次失败时收到 `{ok,message,user?,reason?}`；
 * 事件绝不包含 token/code/state/verifier，宿主可把它原样投递到 WebView。
 */
class DeepSeekOAuth(
    private val context: Context,
    private val onToken: (JSONObject) -> Unit,
) {

    /** 登录结果通知出口，由宿主注入；在非主线程回调，实现方须自行线程安全。 */
    @Volatile
    var eventSink: ((JSONObject) -> Unit)? = null

    /**
     * token 已成功写入应用私有偏好后的宿主侧通知。Host-only：只传 issuer，不传 token/code/verifier。
     * 宿主可在此把账号授权同步到引擎请求层（例如给 `https://api.deepseek.com` 注入 `x-dsh-auth-token`）；
     * 未注入时登录仍然完成，但引擎不会自动使用账号凭据（见 `LOGIN_FLOW.md`）。
     */
    @Volatile
    var onGrantCommitted: ((issuer: String) -> Unit)? = null

    companion object {
        private const val TAG = "DeepSeekOAuth"

        private const val PLATFORM_ORIGIN = "https://platform.deepseek.com"
        private const val REDIRECT_URI = "http://127.0.0.1:3080/oauth/callback"
        private const val LOCALE = "zh_CN"
        private const val LOGIN_SOURCE = "desktop"
        // 平台仅接受 web / desktop-win / desktop-mac 三种取值；Android 不是受支持的桌面平台，
        // 按 DSH 默认（desktopPlatform = null）使用 web。写成 android 会让 auth_exchange 返回
        // HTTP 422，响应体为 {"detail":[{"loc":"header.x-client-platform"}]}。
        private const val CLIENT_PLATFORM = "web"

        private const val ATTEMPT_TIMEOUT_MS = 5 * 60 * 1000L
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_RESPONSE_BYTES = 65_536

        // 与 DshHostEngine 完全一致的私有偏好文件名。
        private const val PREFS_NAME = "dsh_android"
        private const val KEY_TOKEN = "account.oauth.token"
        private const val KEY_USER = "account.oauth.user"
        private const val KEY_DEVICE_ID = "account.oauth.deviceId"
        private const val KEY_ISSUER = "account.oauth.issuer"

        private const val AUTH_INIT = "/auth-api/v0/dsh/auth_init"
        private const val AUTH_EXCHANGE = "/auth-api/v0/dsh/auth_exchange"
        private const val AUTH_CANCEL = "/auth-api/v0/dsh/auth_cancel"
        private const val AUTH_LOGOUT = "/auth-api/v0/users/logout"
        private const val USER_CURRENT = "/auth-api/v0/users/current"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val random = SecureRandom()

    // 仅在内存中保存一次授权尝试的 PKCE 材料；进程重启后回调一律拒绝，不尝试恢复。
    @Volatile private var verifier: String? = null
    @Volatile private var expectedState: String? = null
    @Volatile private var authorizeId: String? = null
    @Volatile private var deadlineMs: Long = 0L
    @Volatile private var callbackConsumed = false
    @Volatile private var cancelled = false

    private val clientVersion: String by lazy {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } ?: "1.0.0"
    }

    /**
     * 发起 `auth_init` 并打开系统浏览器。
     *
     * @returns `{ok:Boolean, message?:String, reason?:String}`。
     *   state/verifier/authorizeUrl 只留在 Host 进程，**不回传 WebView**（authorizeUrl 查询串可能含 state）。
     *   失败时 `reason` 为可读中文，且同时通过 [eventSink] 投递 `oauth.result`，不会静默失败。
     *   若已有进行中的授权，返回失败且不覆盖旧的 PKCE 材料。
     */
    @Synchronized
    fun start(): JSONObject {
        if (verifier != null) return failWithEvent("已有登录正在进行，请先完成或取消")

        val newVerifier = base64Url(randomBytes(32))
        val newState = base64Url(randomBytes(32))
        val challenge = base64Url(sha256(newVerifier.toByteArray(Charsets.US_ASCII)))
        callbackConsumed = false
        cancelled = false

        val initBody = JSONObject()
            .put("code_challenge", challenge)
            .put("code_challenge_method", "S256")
            .put("state", newState)
            .put("redirect_uri", REDIRECT_URI)
            .put("locale", LOCALE)
            .put("login_source", LOGIN_SOURCE)

        val biz = try {
            platformPost(AUTH_INIT, initBody)
        } catch (e: CallException) {
            return failWithEvent(e.reason)
        }

        val authorizeUrl = biz.optString("authorize_url", "")
        val aid = biz.optString("authorize_id", "")
        val expiresIn = (biz.opt("expires_in") as? Number)?.toLong() ?: 0L
        if (aid.isEmpty() || !isPlatformBrowserUrl(authorizeUrl, "/dsh/authorize")) {
            diag(AUTH_INIT, 200, 0, "protocol")
            return failWithEvent("授权地址无效，请稍后重试")
        }

        val now = System.currentTimeMillis()
        verifier = newVerifier
        expectedState = newState
        authorizeId = aid
        val serverDeadline = if (expiresIn in 1..(ATTEMPT_TIMEOUT_MS / 1000))
            now + expiresIn * 1000L else Long.MAX_VALUE
        deadlineMs = minOf(now + ATTEMPT_TIMEOUT_MS, serverDeadline)

        // 不再把 state / authorizeUrl 回传 WebView：authorizeUrl 的查询串可能含 state，
        // 而 state/verifier 按设计只应留在 Host 进程。UI 只需 ok/reason，失败经 eventSink
        // （oauth.result）投递中文原因，事件绝不含授权材料。
        val browserError = CapabilityManager.openBrowser(context, authorizeUrl)
        if (browserError != null) {
            val idForCancel = authorizeId
            val verifierForCancel = verifier
            clearAttempt()
            if (idForCancel != null && verifierForCancel != null) sendCancel(idForCancel, verifierForCancel)
            return failWithEvent(browserError)
        }
        return JSONObject()
            .put("ok", true)
            .put("message", "已请求打开系统浏览器，请在浏览器中完成登录；若没有弹出，请检查默认浏览器设置。")
    }

    /**
     * 处理回环回调：校验 state、一次性兑换 token、持久化并通知宿主。
     *
     * 调用方（[LocalDshHost] 的路由）应自行确保请求是 `GET /oauth/callback`，
     * 且 `code` 与 `state` 查询参数各出现一次；本方法只消费传入值。
     *
     * @param code 平台回调的授权码；只读取一次，绝不写日志。
     * @param state 平台回调的 state；与本地期望值做常量时间比较。
     * @returns 供浏览器显示的 HTML 页面字符串（成功页可跳转到平台 `/dsh/authorized`）。
     *   任何失败都返回失败页，不抛异常、不在页面中输出 token/code/verifier。
     */
    @Synchronized
    fun handleCallback(code: String, state: String): String {
        if (callbackConsumed) return failurePage("该授权回调已被处理，请重新发起登录")
        callbackConsumed = true

        val expected = expectedState
        val currentVerifier = verifier
        val currentAuthorizeId = authorizeId
        if (expected == null || currentVerifier == null || currentAuthorizeId == null
            || cancelled || System.currentTimeMillis() > deadlineMs
        ) {
            clearAttempt()
            return failurePage("登录已失效或超时，请重新发起")
        }
        if (!constantTimeEquals(state, expected)) {
            clearAttempt()
            return failurePage("登录状态校验失败，请重新发起")
        }
        if (code.isEmpty()) {
            clearAttempt()
            return failurePage("授权码缺失，请重新发起")
        }

        val exchangeBody = JSONObject()
            .put("code", code)
            .put("code_verifier", currentVerifier)
            .put("redirect_uri", REDIRECT_URI)
            .put("device_id", deviceId())
            .put("device_model", deviceModel())
            .put("os_version", osVersion())

        val biz = try {
            platformPost(AUTH_EXCHANGE, exchangeBody)
        } catch (e: CallException) {
            clearAttempt()
            return failurePage(e.reason)
        }

        val token = biz.optString("token", "")
        if (!isPrintableToken(token)) {
            clearAttempt()
            return failurePage("登录响应异常，请重新发起")
        }
        val authorizedUrl = biz.optString("authorized_url", "").takeIf {
            isPlatformBrowserUrl(it, "/dsh/authorized")
        }
        val user = sanitizeUser(biz.optJSONObject("user")) ?: fetchUser(token)
        clearAttempt()

        if (!saveGrant(token, user)) return failurePage("本地保存登录状态失败，请重试")

        // token 只通过此回调交给 Host 内部；调用方不得记录或回传 WebView。
        val payload = JSONObject()
            .put("token", token)
            .put("issuer", PLATFORM_ORIGIN)
            .put("authorizedUrl", authorizedUrl ?: JSONObject.NULL)
            .put("user", user ?: JSONObject.NULL)
            .put("loginSource", LOGIN_SOURCE)
        try {
            onToken(payload)
        } catch (_: Exception) {
            // 宿主回调失败不改变已完成的登录结果。
        }
        // 凭据已落盘，通知宿主把账号授权同步到引擎请求层；只传 issuer，不传 token。
        try {
            onGrantCommitted?.invoke(PLATFORM_ORIGIN)
        } catch (_: Exception) {
            // 引擎同步失败不改变已完成的登录结果；宿主可按 oauth.result 的提示重试。
        }
        val name = user?.optString("name", "")?.takeIf { it.isNotBlank() }
        emitResult(
            ok = true,
            message = if (name != null) "登录成功：$name，可以返回应用" else "登录成功，可以返回应用",
            user = user,
        )
        return successPage(authorizedUrl)
    }

    /**
     * 取消进行中的授权尝试，并在后台尽力发送 `auth_cancel`。
     *
     * 本地取消具有决定权：无论远程请求成功与否都不会恢复登录。
     * @returns 是否存在被取消的授权尝试；没有进行中的登录时返回 false。
     */
    @Synchronized
    fun cancel(): Boolean {
        if (verifier == null) return false
        val idForCancel = authorizeId
        val verifierForCancel = verifier
        cancelled = true
        clearAttempt()
        if (idForCancel != null && verifierForCancel != null) sendCancel(idForCancel, verifierForCancel)
        return true
    }

    /**
     * 本地登录态。`signedIn` 表示应用私有偏好中存在 OAuth token，未做服务端校验。
     * @returns `{signedIn:Boolean, user:Object|null}`，永不返回 token。
     */
    @Synchronized
    fun status(): JSONObject {
        val token = readPref(KEY_TOKEN)
        val signedIn = !token.isNullOrBlank()
        val user = try {
            readPref(KEY_USER)?.takeIf { it.isNotBlank() }?.let { JSONObject(it) }
        } catch (_: Exception) {
            null
        }
        return JSONObject()
            .put("signedIn", signedIn)
            .put("user", user ?: JSONObject.NULL)
    }

    /**
     * 清除本地 OAuth 凭据，并在后台尽力调用 `POST /auth-api/v0/users/logout`。
     * 先删除本地授权；远程失败不恢复登录态。设备 ID 保留，保持稳定设备身份。
     * @returns 本地偏好删除是否提交成功；异常时返回 false，不抛异常、不写日志。
     */
    @Synchronized
    fun signOut(): Boolean {
        val token = readPref(KEY_TOKEN)
        val removed = try {
            prefs.edit()
                .remove(KEY_TOKEN)
                .remove(KEY_USER)
                .remove(KEY_ISSUER)
                .commit()
        } catch (_: Exception) {
            false
        }
        clearAttempt()
        if (!token.isNullOrBlank()) {
            try {
                Thread({ sendLogout(token) }, "dsh-oauth-logout").apply { isDaemon = true }.start()
            } catch (_: Exception) {
                // 后台撤销失败不影响本地退出。
            }
        }
        return removed
    }

    // ---- 授权尝试生命周期 ----

    private fun clearAttempt() {
        verifier = null
        expectedState = null
        authorizeId = null
        deadlineMs = 0L
        callbackConsumed = false
        cancelled = false
    }

    private fun sendCancel(id: String, verifierValue: String) {
        val body = JSONObject()
            .put("authorize_id", id)
            .put("code_verifier", verifierValue)
        try {
            platformPost(AUTH_CANCEL, body)
        } catch (_: CallException) {
            // 远程取消失败不改变本地取消结果，也不暴露 verifier 诊断。
        }
    }

    private fun sendLogout(token: String) {
        try {
            platformPost(AUTH_LOGOUT, null, token, expectObject = false)
        } catch (_: CallException) {
            // 远程退出失败不改变本地退出结果。
        }
    }

    // ---- 偏好存储 ----

    private fun readPref(key: String): String? = try {
        prefs.getString(key, "")
    } catch (_: Exception) {
        null
    }

    private fun deviceId(): String {
        val existing = readPref(KEY_DEVICE_ID)
        if (!existing.isNullOrBlank()) return existing
        val id = UUID.randomUUID().toString()
        try {
            prefs.edit().putString(KEY_DEVICE_ID, id).apply()
        } catch (_: Exception) {
            // 无法持久化时本次兑换仍可继续，使用临时 ID。
        }
        return id
    }

    private fun saveGrant(token: String, user: JSONObject?): Boolean = try {
        prefs.edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_USER, user?.toString().orEmpty())
            .putString(KEY_ISSUER, PLATFORM_ORIGIN)
            .commit()
    } catch (_: Exception) {
        false
    }

    /** 只保留账号 UI 需要的字段，丢弃平台 user 中的其他内容。 */
    private fun sanitizeUser(value: JSONObject?): JSONObject? {
        if (value == null) return null
        val identity = value.optJSONObject("id_profile")
        val id = value.optString("id", "").takeIf { it.isNotBlank() }
        val email = value.optString("email", "").takeIf { it.isNotBlank() }
        val name = identity?.optString("name", "")?.takeIf { it.isNotBlank() }
        val avatar = identity?.optString("picture", "")?.takeIf { it.isNotBlank() }
        val contact = value.optString("mobile", "").takeIf { it.isNotBlank() }
            ?: value.optString("mobile_number", "").takeIf { it.isNotBlank() }
            ?: email
        if (id == null && name == null && contact == null && avatar == null) return null
        return JSONObject()
            .put("id", id ?: JSONObject.NULL)
            .put("name", name ?: JSONObject.NULL)
            .put("avatarUrl", avatar ?: JSONObject.NULL)
            .put("contact", contact ?: JSONObject.NULL)
    }

    /** 兑换结果未带 user 时尽力补一次资料；失败返回 null，不影响登录。 */
    private fun fetchUser(token: String): JSONObject? = try {
        sanitizeUser(platformGet(USER_CURRENT, token))
    } catch (_: CallException) {
        null
    }

    // ---- PKCE / 校验工具 ----

    private fun randomBytes(count: Int): ByteArray = ByteArray(count).also { random.nextBytes(it) }

    private fun sha256(input: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(input)

    /** 与 Node `base64url` 一致：URL 安全字母表、无换行、无尾部 `=`。 */
    private fun base64Url(bytes: ByteArray): String {
        var value = Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP)
        while (value.endsWith("=")) value = value.dropLast(1)
        return value
    }

    /** 双方先摘要成固定 32 字节再比较，长度不同的输入也不泄漏比较位置。 */
    private fun constantTimeEquals(a: String, b: String): Boolean =
        MessageDigest.isEqual(sha256(a.toByteArray(Charsets.UTF_8)), sha256(b.toByteArray(Charsets.UTF_8)))

    /** 平台返回的浏览器地址必须固定来源与路径，防止响应被篡改后打开任意页面。 */
    private fun isPlatformBrowserUrl(value: String, path: String): Boolean = try {
        val uri = URI.create(value)
        val expectedHost = URI.create(PLATFORM_ORIGIN).host
        uri.scheme?.equals("https", ignoreCase = true) == true &&
            uri.host?.equals(expectedHost, ignoreCase = true) == true &&
            uri.path == path && uri.userInfo == null && uri.fragment == null
    } catch (_: Exception) {
        false
    }

    private fun isPrintableToken(value: String): Boolean =
        value.isNotEmpty() && value.all { it.code in 0x21..0x7E }

    private fun deviceModel(): String {
        val abi = try {
            Build.SUPPORTED_ABIS.firstOrNull()
        } catch (_: Exception) {
            null
        }
        return "android-${abi ?: "unknown"}"
    }

    private fun osVersion(): String = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    // ---- HTTP ----

    private class CallException(val reason: String) : Exception()

    private fun platformPost(
        path: String,
        body: JSONObject? = null,
        token: String? = null,
        expectObject: Boolean = true,
    ): JSONObject = execute(path, "POST", body, token, expectObject)

    private fun platformGet(path: String, token: String): JSONObject =
        execute(path, "GET", null, token, expectObject = true)

    /**
     * 读取一条平台响应：信封 `code` 与 `data.biz_code` 必须为 0，响应体上限 64 KiB。
     * 只记录路径/状态/biz_code/阶段；异常文本一律不外泄。
     */
    private fun execute(
        path: String,
        method: String,
        body: JSONObject?,
        token: String?,
        expectObject: Boolean,
    ): JSONObject {
        var connection: HttpURLConnection? = null
        var status = 0
        var bizCode: Int? = null
        var stage = "connect"
        try {
            connection = (java.net.URL(PLATFORM_ORIGIN + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                instanceFollowRedirects = false
                useCaches = false
                this@DeepSeekOAuth.applyClientHeaders(this, token)
            }
            stage = "request"
            if (body != null) {
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setFixedLengthStreamingMode(bytes.size)
                connection.outputStream.use { it.write(bytes) }
            }
            stage = "response"
            status = connection.responseCode
            if (status != HttpURLConnection.HTTP_OK) {
                diag(path, status, null, "http")
                throw CallException(
                    if (status == HttpURLConnection.HTTP_UNAUTHORIZED)
                        "登录已失效，请重新发起" else "服务暂时不可用（HTTP $status），请稍后重试",
                )
            }
            stage = "read-body"
            val payloadBytes = readBounded(connection.inputStream)
            stage = "parse-json"
            val payload = JSONObject(payloadBytes.toString(Charsets.UTF_8))
            stage = "envelope"
            if ((payload.opt("code") as? Int) != 0) {
                diag(path, status, null, "envelope")
                throw CallException("服务返回异常，请稍后重试")
            }
            val data = payload.optJSONObject("data")
            if (data == null) {
                diag(path, status, null, "envelope")
                throw CallException("服务返回异常，请稍后重试")
            }
            bizCode = data.opt("biz_code") as? Int
            if (bizCode != 0) {
                diag(path, status, bizCode, "biz")
                throw CallException(
                    if (bizCode == 1 && path == AUTH_EXCHANGE)
                        "授权码无效或已被使用（INVALID_CODE），请重新发起登录"
                    else "业务处理失败（biz_code=$bizCode），请稍后重试",
                )
            }
            stage = "biz-data"
            val bizData = data.opt("biz_data")
            if (!expectObject) {
                diag(path, status, bizCode, "ok")
                return JSONObject()
            }
            if (bizData !is JSONObject) {
                diag(path, status, bizCode, "biz-data")
                throw CallException("服务返回异常，请稍后重试")
            }
            diag(path, status, bizCode, "ok")
            return bizData
        } catch (e: CallException) {
            throw e
        } catch (_: Exception) {
            // 绝不记录异常文本：它可能包含 URL、请求体或响应片段。
            diag(path, status, bizCode, stage)
            throw CallException(
                when (stage) {
                    "read-body" -> "服务响应异常，请稍后重试"
                    "parse-json", "envelope", "biz-data" -> "服务返回异常，请稍后重试"
                    else -> "网络连接失败，请检查网络后重试"
                },
            )
        } finally {
            try {
                connection?.disconnect()
            } catch (_: Exception) {
                // 断开失败不影响已读取的结果。
            }
        }
    }

    private fun readBounded(input: java.io.InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var total = 0
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > MAX_RESPONSE_BYTES) throw IOException("response too large")
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    private fun applyClientHeaders(connection: HttpURLConnection, token: String?) {
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("x-client-bundle-id", "")
        connection.setRequestProperty("x-client-platform", CLIENT_PLATFORM)
        connection.setRequestProperty("x-client-version", clientVersion)
        connection.setRequestProperty("x-client-locale", LOCALE)
        val offsetSeconds = try {
            TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000
        } catch (_: Exception) {
            0
        }
        connection.setRequestProperty("x-client-timezone-offset", offsetSeconds.toString())
        if (!token.isNullOrBlank()) connection.setRequestProperty("x-dsh-auth-token", token)
    }

    /** 非机密诊断：路径、HTTP 状态、biz_code、阶段。 */
    private fun diag(path: String, status: Int, bizCode: Int?, stage: String) {
        Log.i(TAG, "$path status=$status bizCode=${bizCode ?: "-"} stage=$stage")
    }

    /** 投递不含机密的登录结果；通知失败不改变登录本身。 */
    private fun emitResult(
        ok: Boolean,
        message: String,
        user: JSONObject? = null,
        reason: String? = null,
    ) {
        val sink = eventSink ?: return
        val event = JSONObject()
            .put("ok", ok)
            .put("message", message)
            .put("user", user ?: JSONObject.NULL)
            .put("reason", reason ?: JSONObject.NULL)
        try {
            sink(event)
        } catch (_: Exception) {
            // UI 通知失败不改变登录结果。
        }
    }

    // ---- 浏览器页面 ----

    private fun successPage(authorizedUrl: String?): String {
        val refresh = if (authorizedUrl != null)
            "<meta http-equiv=\"refresh\" content=\"4;url=${escapeHtml(authorizedUrl)}\">" else ""
        val link = if (authorizedUrl != null)
            "<p><a href=\"${escapeHtml(authorizedUrl)}\">继续完成平台页面</a></p>" else ""
        return htmlPage("登录成功", "登录成功，可以返回应用。", refresh + link)
    }

    /** 失败必须给出可读原因，不能静默返回空页。 */
    private fun failurePage(reason: String): String {
        emitResult(ok = false, message = reason, reason = reason)
        return htmlPage("登录未完成", "登录未完成：$reason", "")
    }

    private fun htmlPage(title: String, message: String, extra: String): String = buildString {
        append("<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">")
        append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">")
        append(extra)
        append("<title>").append(escapeHtml(title)).append("</title>")
        append("<style>body{font-family:system-ui,sans-serif;max-width:32rem;margin:3rem auto;padding:0 1rem;line-height:1.6;color:#222}")
        append("button{font:inherit;padding:8px 16px;border-radius:8px;border:1px solid #888;background:#f4f4f4;cursor:pointer}")
        append(".hint{font-size:13px;color:#666;margin-top:8px}</style>")
        append("</head><body><h1>").append(escapeHtml(title)).append("</h1>")
        append("<p>").append(escapeHtml(message)).append("</p>")
        append("<div><button id=\"dsh-return\" type=\"button\">返回应用</button>")
        append("<div class=\"hint\" id=\"dsh-return-hint\">若没有自动切回，请按系统返回键或从最近任务切回 DSH。</div></div>")
        // 当前宿主未注册 dsh:// scheme；深链仅作为尝试，失败提示始终可见。
        append("<script>(function(){var b=document.getElementById('dsh-return');if(!b)return;")
        append("b.onclick=function(){try{window.close()}catch(e){}try{history.back()}catch(e){}")
        append("try{location.href='dsh://return'}catch(e){}}})();</script>")
        append("</body></html>")
    }

    private fun escapeHtml(value: String): String = buildString(value.length + 16) {
        for (ch in value) when (ch) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            '\'' -> append("&#39;")
            else -> append(ch)
        }
    }

    private fun fail(reason: String): JSONObject = JSONObject().put("ok", false).put("reason", reason)

    /** 失败同时投递中文事件，确保任何路径都不会静默失败（事件不含授权材料）。 */
    private fun failWithEvent(reason: String): JSONObject {
        emitResult(ok = false, message = reason, reason = reason)
        return fail(reason)
    }
}
