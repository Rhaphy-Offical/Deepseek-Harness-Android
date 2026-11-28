package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONObject

/**
 * DSH「登录 / 账号」调研报告 + Android 端凭据适配（零新依赖、密钥不出 Host、无密钥日志）。
 *
 * ## 1. DSH 原版「登录」到底是什么
 *
 * 结论：**DSH 原版是「系统浏览器 OAuth（S256 PKCE）+ API Key 凭据」两条路，没有账号密码登录，也没有设备码登录。**
 *
 * - `packages/account/deepseek-account`（实际路径不是 `packages/account/deepseek`，而是
 *   `deepseek-account` 与 `deepseek-auth`）实现账号登录：`DeepSeekAccount` 先把 `state`、`code_verifier`
 *   随机化（`randomBytes(32).toString('base64url')`），`challenge = base64url(SHA256(verifier))`，
 *   在 Host 的 `webServer` 上注册 `GET /oauth/callback`，然后才调用初始化接口。
 * - 默认 `platformOrigin = https://platform.deepseek.com`；`inferenceOrigin = https://api.deepseek.com`。
 *   全部 Platform 请求信封为 `{code:0, data:{biz_code:0, biz_data:{...}}}`；非 0 的 `biz_code` 一律失败。
 *   请求体/响应体永不写日志，只允许输出路径、HTTP 状态、biz_code、阶段等非机密诊断。
 * - 端点与形状（`platformOrigin` 为前缀；源码 `src/protocol.ts`、`src/index.ts`）：
 *   1. `POST {platformOrigin}/auth-api/v0/dsh/auth_init`，body：
 *      `{ code_challenge, code_challenge_method: "S256", state, redirect_uri: "<loopbackOrigin>/oauth/callback",
 *         locale: "zh_CN" | "en_US", login_source: "web" | "desktop" }`。
 *      `biz_data`：`{ authorize_url, authorize_id, expires_in }`。`authorize_url` 强制为 origin 下 `/dsh/authorize`。
 *   2. 浏览器跳到 `authorize_url`，用户授权后回调
 *      `GET {loopbackOrigin}/oauth/callback?code=...&state=...`；Host 校验 `state` 常量时间相等、
 *      `code`/`state` 各出现一次，否则 400/410。loopback 仅支持带显式端口的 `http://localhost|127.0.0.1|[::1]`。
 *   3. `POST {platformOrigin}/auth-api/v0/dsh/auth_exchange`，body：
 *      `{ code, code_verifier, redirect_uri, device_id, device_model, os_version }`。
 *      `biz_data`：`{ token, authorized_url, user? }`；随后提交凭据记录
 *      `{version:1, token, issuer: platformOrigin}` 并跳到 `/dsh/authorized`（带 `login_source`）。
 *   4. 取消/超时：`POST {platformOrigin}/auth-api/v0/dsh/auth_cancel`，body `{authorize_id, code_verifier}`（无账号授权头）。
 *   5. 资料/余额：`GET /auth-api/v0/users/current`、`GET /api/v0/users/get_user_summary`，
 *      头 `x-dsh-auth-token: <token>`；通知在 `harnessOrigin`（默认 `https://harness.deepseek.com`）的
 *      `/api/v0/users/notifications/list|content|events`；退出 `POST /auth-api/v0/users/logout`。
 *   6. 客户端身份头：`x-client-bundle-id: ""`、`x-client-platform`（web/desktop-win/desktop-mac）、
 *      `x-client-version`、`x-client-locale`（zh_CN/en_US）、`x-client-timezone-offset`（秒）。
 *      Android 不是受支持的桌面平台，按 DSH 默认（desktopPlatform = null）使用 `web`；
 *      曾写 `android`，平台对 auth_exchange 返回 HTTP 422 `{"detail":[{"loc":"header.x-client-platform"}]}`。
 * - token 无过期/刷新流程；本地凭据记录删除后后台撤销，远程失败不恢复登录。
 *   `ctx.deepseekAuth` 在 API Key 与账号之间按 `billing` 排序，API Key 默认引用 `DEEPSEEK_API_KEY`，
 *   以 `Authorization: Bearer <key>`（或 `x-api-key`）发往 `https://api.deepseek.com`，只检查「是否配置」。
 * - 仓库中 `device_code` / `user_code` / `verificationUri` 只出现在 `pi-ai`、`oar` 等**第三方 provider** 中，
 *   用于 xAI/Copilot 等账号；DeepSeek 账号包完全没有设备码接口，也没有用户名/密码接口。
 *
 * ## 2. preview 真运行时为什么侧栏没有 Account 入口
 *
 * 不是 CSS 隐藏，而是「provider/Remote 访问未启用 + UI 自身注册条件」共同作用：
 *
 * - VFS 镜像确实包含 `@deepseek-ai/dsh-client-ui-settings-account/lib/client.js` 与
 *   `@deepseek-ai/dsh-deepseek-account`（`typert.remote-client.js` 里有 `account/watch`），
 *   `dsh-web-app/cordis.patch.yml` 也把 `ui-settings-account` 列为客户端插件。
 * - 但该客户端把**所有**账号贡献都包在 `ctx.remoteAccess.whenAccess('account/watch', ...)` 里
 *   （`settings.launcher`、`settings.notice`、`settings.models.sign-in`、`shell.quota-notice`、`settings.section`）。
 *   Android preview 的设备内宿主没有挂载 Node 版 `deepseek-account` provider，也没有授权 `account/watch`；
 *   `DshHostEngine` 的约 53 个 RPC 只有 `credentials.*` 等，没有 `account.*` 命名空间。
 * - 即使流能打开，`settings.section` 里 `id: 'account'` 的条目也只在
 *   `snapshot.view?.status === 'credential-stored'` 时注册（源码 `src/client/index.ts:322-338`）。
 *   未登录状态下账号页本来就不出现在设置导航中；登录入口放在「设置 → 模型」的
 *   `settings.models.sign-in` 槽与侧栏 launcher 小组件中，而这两者同样依赖 `account/watch`。
 * - 因此结论：**profile/宿主侧未启用 account provider（等价于没有 `account/watch` 授权）**；
 *   UI 隐藏是这一事实的下游结果，不是样式问题。不要靠伪造 bundle 或改 CSS 来「显示」它。
 *
 * ## 3. 最小可行实现（本文件）+ 浏览器 OAuth（[DeepSeekOAuth]）
 *
 * API Key 凭据适配保持原样；LocalDshHost 的回环服务已具备，浏览器 OAuth 因此单独实现于
 * [DeepSeekOAuth]（S256 PKCE + 回环回调 + 平台凭据记录）：
 *
 * - `status()` 的 `signedIn` 等价于 `credentials.describe(DEEPSEEK_API_KEY).configured`：
 *   读取与应用私有偏好 `dsh_android` 中的 `credential.DEEPSEEK_API_KEY`，与 `DshHostEngine` 的
 *   `credentials.describe/write` 使用同一文件、同一键名；`provider` 为 `api-key`/`none`。
 * - `signIn(email, password)`、`startDeviceCode()`、`pollDeviceCode(deviceCode)` 返回明确中文说明，
 *   不实现、也不伪造账密/设备码流程。
 * - `signOut()` 删除该偏好；`apiKey()` 仅从应用私有存储读；`setApiKey(key)` 写入同一偏好。
 * - **注意**：`DshHostEngine` 的 `credentialSecrets` 内存镜像优先于偏好。若已通过 `credentials.set`
 *   写过 key，单独写偏好在进程重启前不会改变引擎实际使用的 key。主 agent 应把
 *   [onCredentialChanged] 接到引擎的 `credentials.set` / `credentials.unset`，或用
 *   [isConfiguredOverride] 覆盖状态读取；不要绕过引擎直接写偏好后声称已生效。
 * - 本类的 API Key 逻辑**不发起网络请求**；OAuth 的网络调用全部在 [DeepSeekOAuth]，
 *   使用 `HttpURLConnection`（零新依赖），绝不把 token/code/verifier/key 写入源码或日志。
 *
 * ## 4. 给主 agent 的接入建议
 *
 * - 新增 bridge type：在 `DesktopBridge.postMessage()` 的 `when(type)` 增加
 *   `account.status`、`account.signIn`、`account.startDeviceCode`、`account.pollDeviceCode`、
 *   `account.signOut`、`account.setApiKey`，以及 `account.oauthStart`、`account.oauthStatus`、
 *   `account.oauthCancel`、`account.oauthSignOut`，统一回 `{ok, payload}` 信封；
 *   **不要**新增任何返回 `apiKey()` 或 OAuth token 的 type。
 *   若希望脚本可用，也可在 `JsBridgeHandlers.handle()` 里注册 `js.account.*`，但 `__dsh` 不应暴露密钥读取。
 * - 注入 JS 全局：在 `MainActivity.INJECT_BRIDGE_JS` 加
 *   `window.__DSH_ACCOUNT__ = { status, signIn, startDeviceCode, pollDeviceCode, signOut, setApiKey,
 *   oauthStart, oauthStatus, oauthCancel, oauthSignOut }`，每项 `post('account.xxx', payload)`；
 *   不要注入 `apiKey`。原生设置面板可直接引用这个全局。
 * - 设置面板入口：**需要**在 Android 原生设置面板新增「账号 / 凭据」一行（主 agent 负责），
 *   显示 `status().signedIn` 与 `oauthStatus().signedIn`，提供浏览器登录入口与
 *   「去设置 → 模型接入填写 DEEPSEEK_API_KEY」的引导；不要指望 DSH 自己的 AccountSection 出现（见第 2 节）。
 * - 账号登录走 [DeepSeekOAuth]：主 agent 注入带 `onToken` 回调的实例到 [oauth]，
 *   并在 `LocalDshHost.handle()` 把 `GET /oauth/callback?code=&state=`（各参数恰好一次）
 *   路由到 [oauthHandleCallback]，用 `text/html; charset=utf-8` 返回其 HTML。
 *   token 只在 Host 进程内流转，绝不回传 WebView 或写入日志。
 *   `oauthStart()` 只返回 `{ok,message?,reason?}`：state/authorizeUrl 不再回传 WebView，
 *   失败同时经 `oauth.result` 事件投递中文原因（见 [DeepSeekOAuth.onGrantCommitted] 的配套说明）。
 * - 仅写入偏好不足以让引擎使用账号：主 agent 须把 [DeepSeekOAuth.onGrantCommitted]
 *   接到引擎请求层（为 `https://api.deepseek.com` 注入 `x-dsh-auth-token`），否则登录成功但模型请求仍走 API Key。
 */
class AccountBridge(private val context: Context) {

    companion object {
        /** 与 DshHostEngine 完全一致的私有偏好文件名。 */
        private const val PREFS_NAME = "dsh_android"

        /** 与 DshHostEngine.credentialSecret() 一致的键前缀。 */
        private const val CREDENTIAL_PREFIX = "credential."

        /** DSH 官方 DeepSeek API Key 的凭据引用名。 */
        const val API_KEY_REF: String = "DEEPSEEK_API_KEY"

        private const val PROVIDER_API_KEY = "api-key"
        private const val PROVIDER_NONE = "none"

        private const val NO_PASSWORD_LOGIN =
            "本项目（DSH Android 移植）没有账号密码登录：DSH 原版使用系统浏览器 OAuth（S256 PKCE），不存在用户名/密码端点。请使用浏览器登录（account.oauthStart），或在「设置 → 模型接入」填写 DEEPSEEK_API_KEY。"
        private const val NO_DEVICE_CODE =
            "DSH 原版的 DeepSeek 账号没有设备码流程（device_code 仅见于 pi-ai/oar 等其他厂商 provider）。请使用浏览器 OAuth（account.oauthStart）或 API Key 凭据。"
    }

    /**
     * 覆写配置状态读取。主 agent 可接 `credentials.describe` 的结果，使 `status()` 与引擎内存镜像一致。
     * 为 null 时从应用私有偏好读取。
     */
    var isConfiguredOverride: (() -> Boolean)? = null

    /**
     * 凭据写入后的通知回调。主 agent 可在此同步 `DshHostEngine` 的内存镜像（如调用引擎的
     * `credentials.set` / `credentials.unset`）。回调只收到「已变化」信号，不传密钥文本。
     */
    var onCredentialChanged: (() -> Unit)? = null

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * 浏览器 OAuth 实现。宿主注入的实例会把 token 留在 Host 内部，并通过
     * [oauthEventSink] 把不含 token 的登录结果投递到 UI；未注入时惰性创建等价实例。
     */
    var oauth: DeepSeekOAuth? = null

    /** 惰性 OAuth 实例的结果出口；主 agent / LocalDshHost 可注入，事件绝不含 token。 */
    @Volatile
    var oauthEventSink: ((JSONObject) -> Unit)? = null

    private fun oauthOrCreate(): DeepSeekOAuth {
        oauth?.let { return it }
        val created = DeepSeekOAuth(context) { /* token 已由 DeepSeekOAuth 持久化，宿主可稍后读取 */ }
        created.eventSink = { event -> oauthEventSink?.invoke(event) }
        oauth = created
        return created
    }

    /** 发起浏览器 OAuth 登录：`{ok, message?, reason?}`，不含 state/authorizeUrl/token。须在非主线程调用。 */
    fun oauthStart(): JSONObject = oauthOrCreate().start()

    /** OAuth 登录态：`{signedIn, user?}`，永不返回 token。 */
    fun oauthStatus(): JSONObject = oauthOrCreate().status()

    /** 取消进行中的 OAuth 授权；没有进行中的登录时返回 false。 */
    fun oauthCancel(): Boolean = oauthOrCreate().cancel()

    /** 清除本地 OAuth 凭据；远程退出在后台尽力执行，失败不恢复登录态。 */
    fun oauthSignOut(): Boolean = oauthOrCreate().signOut()

    /** 供 `LocalDshHost.handle()` 的 `GET /oauth/callback` 路由调用，返回浏览器 HTML 页面。 */
    fun oauthHandleCallback(code: String, state: String): String =
        oauthOrCreate().handleCallback(code, state)

    private fun keyName(): String = CREDENTIAL_PREFIX + API_KEY_REF

    private fun storedApiKey(): String? = try {
        prefs.getString(keyName(), "")?.trim()?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    /**
     * 账号/凭据状态。
     * @returns `{signedIn:Boolean, provider:"api-key"|"none", user:null, expiresAt:null}`；
     *   读取失败时附带可读 `error`。`signedIn` 表示 API Key 已配置，不是服务端已验证的登录态。
     */
    fun status(): JSONObject {
        val configured = try {
            isConfiguredOverride?.invoke() ?: (storedApiKey() != null)
        } catch (_: Exception) {
            false
        }
        return JSONObject()
            .put("signedIn", configured)
            .put("provider", if (configured) PROVIDER_API_KEY else PROVIDER_NONE)
            .put("user", JSONObject.NULL)
            .put("expiresAt", JSONObject.NULL)
    }

    /**
     * 账号密码登录：DSH 原版不支持，本适配也不支持。
     * @param email 仅用于保持签名；不读取、不记录。
     * @param password 仅用于保持签名；不读取、不记录、不发送。
     * @returns 说明为何不可用以及如何改用 API Key 的可读文本。
     */
    @Suppress("UNUSED_PARAMETER")
    fun signIn(email: String, password: String): String = NO_PASSWORD_LOGIN

    /**
     * 启动设备码流程：DSH 原版没有设备码端点。
     * @returns 说明为何不可用以及如何改用 API Key 的可读文本。
     */
    fun startDeviceCode(): String = NO_DEVICE_CODE

    /**
     * 轮询设备码 token：没有可轮询的设备码。
     * @param deviceCode 仅用于保持签名；不读取、不记录。
     * @returns 说明为何不可用的可读文本。
     */
    @Suppress("UNUSED_PARAMETER")
    fun pollDeviceCode(deviceCode: String): String = NO_DEVICE_CODE

    /**
     * 清除本地 API Key 凭据（等价于 `credentials.unset(DEEPSEEK_API_KEY)` 的存储部分）。
     * 主 agent 须同时通过 [onCredentialChanged] 清理引擎内存镜像，否则在进程重启前引擎仍可能使用旧 key。
     * @returns 偏好提交是否成功；异常时返回 false，不抛异常、不写日志。
     */
    fun signOut(): Boolean {
        var removed = false
        try {
            removed = prefs.edit().remove(keyName()).commit()
        } catch (_: Exception) {
            removed = false
        }
        runCatching { onCredentialChanged?.invoke() }
        return removed
    }

    /**
     * 读取密钥。**仅供 Kotlin 侧调用**：绝不要通过 JS bridge、日志、崩溃报告或设置面板回显。
     * @returns 应用私有偏好中的 DEEPSEEK_API_KEY；未配置或读取失败时返回 null。
     */
    fun apiKey(): String? = storedApiKey()

    /**
     * 写入 API Key 到应用私有 SharedPreferences（与 `DshHostEngine` 的 `credential.DEEPSEEK_API_KEY` 兼容）。
     * @param key 原始密钥；前后空白会被裁剪，空白输入视为无效。
     * @returns 偏好提交是否成功；成功后通知 [onCredentialChanged]。不记录密钥、不输出异常文本。
     */
    fun setApiKey(key: String): Boolean {
        val value = key.trim()
        if (value.isEmpty()) return false
        val saved = try {
            prefs.edit().putString(keyName(), value).commit()
        } catch (_: Exception) {
            false
        }
        if (saved) runCatching { onCredentialChanged?.invoke() }
        return saved
    }
}
