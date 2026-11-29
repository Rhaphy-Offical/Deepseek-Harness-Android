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
 * 悬浮窗的轻量对话渲染器：把页面推来的 {role, text, thinking} 数组渲染成气泡。
 *
 * 只做显示，不触碰会话引擎；消息数组来自 Worker 的 session.history（或 UI 会话的 DOM 回退），
 * 其中 assistant/message 的 `reasoning` 内容块被折叠为 thinking 字段。
 * 思维链气泡默认折叠为一行「Think · 展开」，点击展开灰色小字；展开态按消息下标保留，
 * 流式刷新重建列表时不会突然收起。重复渲染由签名比对跳过，避免轮询时列表闪烁。
 */
internal class FloatChatAdapter(
    private val context: Context,
    private val container: LinearLayout,
    private val scrollView: ScrollView,
) {
    private data class ChatItem(val role: String, val text: String, val thinking: String)

    private val inflater = LayoutInflater.from(context)
    private var theme: FloatTheme? = null
    private var style: JSONObject? = null
    private var lastSignature: String? = null
    private var lastItems: List<ChatItem> = emptyList()
    private val roles = mutableListOf<String>()
    private val expandedThinking = mutableSetOf<Int>()

    /** 页面主对话的真实 token；设置后气泡按同一套颜色/圆角重绘。 */
    fun setStyle(style: JSONObject?) {
        if (this.style?.toString() == style?.toString()) return
        this.style = style
        lastSignature = null
    }

    fun applyTheme(theme: FloatTheme) {
        this.theme = theme
        rebuild(lastItems)
    }

    /** 相同内容不重建视图；新消息到达时滚动到底部。 */
    fun render(messages: JSONArray, optimistic: String? = null) {
        val items = mutableListOf<ChatItem>()
        for (i in 0 until messages.length()) {
            val item = messages.optJSONObject(i) ?: continue
            val role = if (item.optString("role") == "user") "user" else "assistant"
            val text = item.optString("text")
            val thinking = item.optString("thinking")
            if (text.isNotBlank() || thinking.isNotBlank()) {
                items.add(ChatItem(role, text, thinking))
            }
        }
        if (!optimistic.isNullOrBlank() &&
            items.none { it.role == "user" && it.text == optimistic }
        ) {
            items.add(ChatItem("user", optimistic, ""))
        }
        val signature = buildString {
            for (item in items) {
                append(item.role[0]).append(':')
                    .append(item.text.take(160)).append('\u0001')
                    .append(item.thinking.take(160)).append('\u0000')
            }
        }
        if (signature == lastSignature) return
        lastSignature = signature
        lastItems = items
        rebuild(items)
    }

    private fun rebuild(items: List<ChatItem>) {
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
        for ((index, item) in items.withIndex()) {
            val row = inflater.inflate(R.layout.float_chat_item, container, false) as LinearLayout
            val bubble = row.findViewById<TextView>(R.id.floatBubble)
            bubble.text = item.text
            styleBubble(bubble, item.role)

            val block = row.findViewById<View>(R.id.floatThinkingBlock)
            val header = row.findViewById<TextView>(R.id.floatThinkingHeader)
            val body = row.findViewById<TextView>(R.id.floatThinkingBody)
            if (item.thinking.isNotBlank()) {
                styleThinking(block, header, body)
                body.text = item.thinking
                val expanded = index in expandedThinking
                body.visibility = if (expanded) View.VISIBLE else View.GONE
                header.text = if (expanded) "Think · 收起" else "Think · 展开"
                header.setOnClickListener {
                    if (!expandedThinking.add(index)) expandedThinking.remove(index)
                    val nowExpanded = index in expandedThinking
                    body.visibility = if (nowExpanded) View.VISIBLE else View.GONE
                    header.text = if (nowExpanded) "Think · 收起" else "Think · 展开"
                }
            } else {
                block.visibility = View.GONE
            }

            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.gravity = if (item.role == "user") Gravity.END else Gravity.START
            if (item.role == "user") lp.marginStart = dp(44) else lp.marginEnd = dp(44)
            row.layoutParams = lp
            container.addView(row)
            roles.add(item.role)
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

    /** 思维链区域：DSH 的次级/三级文字色 + 细边框，不使用 Material 强调色。 */
    private fun styleThinking(block: View, header: TextView, body: TextView) {
        val t = theme ?: return
        val density = context.resources.displayMetrics.density
        val radiusPx = ((style?.optInt("radius", 20) ?: 20).toFloat() * 0.5f)
            .coerceIn(8f, 12f) * density
        val fill = if (t.dark) Color.parseColor("#2F3033") else Color.parseColor("#F1F3F7")
        block.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fill)
            setStroke(1, t.border)
        }
        header.setTextColor(t.secondary)
        body.setTextColor(t.tertiary)
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()
}
