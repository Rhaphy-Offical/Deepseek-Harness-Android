package ai.deepseek.dsh.android.bridge

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import ai.deepseek.dsh.android.R
import org.json.JSONArray
import org.json.JSONObject

/**
 * 悬浮窗的轻量对话渲染器：把页面推来的 {role, text} 数组渲染成气泡。
 *
 * 只做显示，不触碰会话引擎；消息数组来自页面 Worker 的 session.history，
 * 由 FloatWindowService 的 companion 快照提供。重复渲染由签名比对跳过，
 * 避免流式轮询时列表闪烁。
 */
internal class FloatChatAdapter(
    private val context: Context,
    private val container: LinearLayout,
    private val scrollView: ScrollView,
) {
    private val inflater = LayoutInflater.from(context)
    private var theme: FloatTheme? = null
    private var style: JSONObject? = null
    private var lastSignature: String? = null
    private val roles = mutableListOf<String>()

    /** 页面主对话的真实 token；设置后气泡按同一套颜色/圆角重绘。 */
    fun setStyle(style: JSONObject?) {
        if (this.style?.toString() == style?.toString()) return
        this.style = style
        lastSignature = null
    }

    fun applyTheme(theme: FloatTheme) {
        this.theme = theme
        for (i in 0 until container.childCount) {
            val view = container.getChildAt(i) as? TextView ?: continue
            styleBubble(view, roles.getOrNull(i) ?: "assistant")
        }
    }

    /** 相同内容不重建视图；新消息到达时滚动到底部。 */
    fun render(messages: JSONArray, optimistic: String? = null) {
        val items = mutableListOf<Pair<String, String>>()
        for (i in 0 until messages.length()) {
            val item = messages.optJSONObject(i) ?: continue
            val role = if (item.optString("role") == "user") "user" else "assistant"
            val text = item.optString("text")
            if (text.isNotBlank()) items.add(role to text)
        }
        if (!optimistic.isNullOrBlank() &&
            items.none { it.first == "user" && it.second == optimistic }
        ) {
            items.add("user" to optimistic)
        }
        val signature = buildString {
            for ((role, text) in items) {
                append(role[0]).append(':').append(text.take(160)).append('\u0000')
            }
        }
        if (signature == lastSignature) return
        lastSignature = signature

        container.removeAllViews()
        roles.clear()
        if (items.isEmpty()) {
            val hint = TextView(context).apply {
                text = "暂无对话消息 · 在页面或此处发送消息"
                textSize = 12f
                gravity = Gravity.CENTER
                setTextColor(theme?.tertiary ?: Color.GRAY)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                )
                lp.topMargin = dp(24)
                layoutParams = lp
            }
            container.addView(hint)
            roles.add("hint")
            return
        }
        for ((role, text) in items) {
            val bubble = inflater.inflate(R.layout.float_chat_item, container, false) as TextView
            bubble.text = text
            styleBubble(bubble, role)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.gravity = if (role == "user") Gravity.END else Gravity.START
            if (role == "user") lp.marginStart = dp(44) else lp.marginEnd = dp(44)
            bubble.layoutParams = lp
            container.addView(bubble)
            roles.add(role)
        }
        scrollView.post { scrollView.fullScroll(View.FOCUS_DOWN) }
    }

    private fun styleBubble(view: TextView, role: String) {
        val t = theme ?: return
        val density = context.resources.displayMetrics.density
        if (role == "hint") {
            view.setTextColor(t.tertiary)
            return
        }
        val page = style
        fun colorOf(key: String, fallback: Int): Int = try {
            val raw = page?.optString(key).orEmpty()
            if (raw.isBlank()) fallback else Color.parseColor(raw)
        } catch (_: Exception) { fallback }
        val fill = when (role) {
            "user" -> colorOf("userBubble", if (t.dark) Color.parseColor("#2A3450") else Color.parseColor("#EDF3FE"))
            else -> colorOf("panel", if (t.dark) Color.parseColor("#3A3B3D") else Color.parseColor("#F7F8FA"))
        }
        val foreground = if (role == "user") colorOf("userText", t.primary) else colorOf("primary", t.primary)
        val radiusPx = (page?.optInt("radius", 20) ?: 20).toFloat().coerceIn(8f, 24f) * density
        // 单条消息限制高度，长回复仍在 ScrollView 中滚动阅读。
        view.maxLines = 16
        view.ellipsize = android.text.TextUtils.TruncateAt.END
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fill)
            setStroke(1, t.border)
        }
        view.setTextColor(foreground)
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
