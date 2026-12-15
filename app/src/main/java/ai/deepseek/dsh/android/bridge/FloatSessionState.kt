package ai.deepseek.dsh.android.bridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * 悬浮窗的进程内共享状态：页面快照、待发送队列、状态文案。
 *
 * 只存数据与一致性检查，不做 UI、不做网络；写入方是
 * - 页面注入脚本（经 `floatwindow.session` / `floatwindow.promptAck` 桥）；
 * - 悬浮窗控制器（轮询结果、发送动作）。
 * 读取方是两者。所有可变字段 @Volatile 或锁内访问，跨线程只交换不可变快照。
 */
internal object FloatSessionState {

    // ---- 会话归属与展示文案 ----

    /** 轮询管线最近一次确认的会话 id（preview 以页面推送为准）。 */
    @Volatile
    var lastSessionId: String? = null

    @Volatile
    var lastProgress: String = "未连接"

    @Volatile
    var lastStatus: String = "未启动"

    @Volatile
    var lastError: String? = null

    /** 用户提示（如「发送中…」）的保鲜期；到期后恢复轮询产出的常规状态。 */
    @Volatile
    var feedbackUntilMs: Long = 0L

    // ---- preview 页面快照 ----

    /**
     * preview 模式下页面/Worker 的当前会话快照。Kotlin 引擎看不到 Worker 里
     * 用 UI 创建的会话，所以悬浮窗用它覆盖 ui.progress.get 的陈旧数据。
     */
    @Volatile
    private var pageSession: JSONObject? = null

    private const val PAGE_SESSION_TTL_MS = 3_000L
    private const val PAGE_MESSAGES_TTL_MS = 8_000L
    private const val PENDING_PROMPT_TTL_MS = 120_000L

    /** 页面/Worker 会话的历史消息（{role,text,thinking} 数组）。 */
    @Volatile
    private var pageMessages: JSONArray = JSONArray()

    @Volatile
    private var pageMessagesTs: Long = 0L

    /** 页面主对话的真实 DSH 设计 token（computed style）。 */
    @Volatile
    private var pageStyle: JSONObject? = null

    /** 页面推送时调用；只更新快照，不触碰会话引擎。 */
    fun onPageSession(p: JSONObject) {
        val ts = System.currentTimeMillis()
        pageSession = JSONObject(p.toString()).put("ts", ts)
        if (p.has("messages")) {
            pageMessages = p.optJSONArray("messages") ?: JSONArray()
            pageMessagesTs = ts
        }
        if (p.has("style")) pageStyle = p.optJSONObject("style")
    }

    fun currentPageStyle(): JSONObject? = pageStyle

    /** 快照是否新鲜（TTL 内）。过期返回 null，但消息缓存另行保留兜底。 */
    fun freshPageSession(): JSONObject? {
        val p = pageSession ?: return null
        if (System.currentTimeMillis() - p.optLong("ts", 0L) >= PAGE_SESSION_TTL_MS) return null
        return p
    }

    fun freshPageMessages(): JSONArray? {
        if (System.currentTimeMillis() - pageMessagesTs >= PAGE_MESSAGES_TTL_MS) return null
        return pageMessages
    }

    /**
     * 页面推送的最近一次消息列表。TTL 过期也不清空：WebView 后台被节流时
     * 推送会停，清空会让已读到的对话凭空消失（旧行为的闪空 bug）。
     */
    fun lastKnownPageMessages(): JSONArray = pageMessages

    // ---- 待发送消息（preview：悬浮窗输入框 → 页面脚本提交） ----

    private val pendingLock = Any()
    private var pendingPrompt: JSONObject? = null

    fun putPendingPrompt(text: String, sessionId: String?): String {
        val id = UUID.randomUUID().toString()
        synchronized(pendingLock) {
            pendingPrompt = JSONObject()
                .put("id", id)
                .put("text", text)
                .put("sessionId", sessionId.orEmpty())
                .put("ts", System.currentTimeMillis())
        }
        return id
    }

    /**
     * 页面脚本轮询取走待发送消息；取走即消费（唯一消费方是页面 RPC）。
     * 过期条目直接丢弃，不伪装成已发送。
     */
    fun takePendingPrompt(): JSONObject? = synchronized(pendingLock) {
        val p = pendingPrompt ?: return@synchronized null
        if (System.currentTimeMillis() - p.optLong("ts", 0L) >= PENDING_PROMPT_TTL_MS) {
            pendingPrompt = null
            null
        } else {
            p
        }
    }

    /** 只读不消费：悬浮窗乐观气泡用。此前误用 take 会把消息吃掉，
     *  页面脚本取不到 → 悬浮窗发送随机丢失，这里从机制上分离读与消费。 */
    fun peekPendingPrompt(): JSONObject? = synchronized(pendingLock) {
        val p = pendingPrompt ?: return@synchronized null
        if (System.currentTimeMillis() - p.optLong("ts", 0L) >= PENDING_PROMPT_TTL_MS) null else p
    }

    /**
     * 页面回执：sent=false 时如实标记失败，而不是停留在「已发送」。
     * @return 是否匹配当前待发条目。
     */
    fun ackPendingPrompt(id: String, sent: Boolean): Boolean = synchronized(pendingLock) {
        val p = pendingPrompt ?: return@synchronized false
        if (p.optString("id") != id) return@synchronized false
        pendingPrompt = null
        true
    }.also { matched ->
        if (matched) {
            feedbackUntilMs = System.currentTimeMillis() + 4_000L
            lastStatus = if (sent) "已发送" else "发送失败：页面未能提交该消息"
        }
    }

    /** 展开态乐观气泡文本（preview）：只窥视队列，不消费。 */
    fun pendingPromptText(): String? = peekPendingPrompt()?.optString("text")?.ifBlank { null }

    // ---- 模式判定 ----

    /** preview 模式：Worker 持有真实会话，Kotlin 引擎看不到。 */
    fun isPreviewMode(context: Context?): Boolean = try {
        val ctx = context ?: return true
        ctx.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
            .getBoolean("use_preview_host", true)
    } catch (_: Exception) {
        true
    }
}
