package ai.deepseek.dsh.android.browser

import android.net.Uri

/**
 * 内建浏览器的 URL 白名单，沿用 DesktopBridge.openExternal 的思路：
 * 只接受带主机名的 http/https，拒绝 javascript:/file:/content:/intent:/data: 等。
 *
 * 额外拒绝 userinfo（`http://user:pass@host`）：本浏览器不向外部页面注入任何凭据，
 * 也不允许把凭据藏进 URL 造成钓鱼/混淆。
 */
object BrowserUrlPolicy {
    fun validate(raw: String, allowAll: Boolean = false): String? {
        val value = raw.trim()
        if (value.isEmpty() || value.any { it.isISOControl() }) return null
        // 完全权限只要求非空白字符串，能否加载由 WebView 自己判定。
        if (allowAll) return value
        val uri = runCatching { Uri.parse(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (uri.host.isNullOrBlank() || uri.userInfo != null) return null
        return value
    }
}
