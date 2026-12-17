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

    // ---- 插件 API：临时通知 ----

    @Volatile
    private var pluginNotice: String? = null

    @Volatile
    private var pluginNoticeUntilMs: Long = 0L

    /** 插件通过 floatwindow.notify 发出的临时状态提示；过期自动消失。 */
    fun pluginNotice(): String? {
        val text = pluginNotice ?: return null
        if (System.currentTimeMillis() >= pluginNoticeUntilMs) {
            pluginNotice = null
            return null
        }
        return text
    }

    fun setPluginNotice(text: String?, ttlMs: Long) {
        if (text.isNullOrBlank()) {
            pluginNotice = null
            pluginNoticeUntilMs = 0L
            emitEvent("notice", JSONObject().put("text", JSONObject.NULL).put("cleared", true))
            return
        }
        val lifetime = ttlMs.coerceIn(500L, 60_000L)
        pluginNotice = text.trim().take(200)
        pluginNoticeUntilMs = System.currentTimeMillis() + lifetime
        emitEvent(
            "notice",
            JSONObject().put("text", pluginNotice).put("ttlMs", lifetime),
        )
    }

    // ---- 插件 API：单调事件流（供 RPC / JS 订阅轮询） ----

    private val eventLock = Any()
    private val eventBuffer = ArrayDeque<JSONObject>()
    private var eventSeq = 0L

    private const val EVENT_BUFFER_LIMIT = 80

    fun currentEventSeq(): Long = synchronized(eventLock) { eventSeq }

    /** 记录一条窗口事件，返回新的序号。只保留最近 80 条，避免长驻内存增长。 */
    fun emitEvent(type: String, data: JSONObject = JSONObject()): Long = synchronized(eventLock) {
        eventSeq += 1
        eventBuffer.addLast(
            JSONObject()
                .put("seq", eventSeq)
                .put("type", type)
                .put("ts", System.currentTimeMillis())
                .put("data", data),
        )
        while (eventBuffer.size > EVENT_BUFFER_LIMIT) eventBuffer.removeFirst()
        eventSeq
    }

    /** 返回 seq > since 的事件；since=0 时最多返回最近 30 条，避免首包过大。 */
    fun eventsSince(since: Long): JSONArray = synchronized(eventLock) {
        val all = eventBuffer.filter { it.optLong("seq", 0L) > since }
        val picked = if (since <= 0L && all.size > 30) all.takeLast(30) else all
        JSONArray().also { arr -> picked.forEach { arr.put(JSONObject(it.toString())) } }
    }

    // ---- preview 页面快照 ----

    /**
     * preview 模式下页面/Worker 的当前会话快照。Kotlin 引擎看不到 Worker 里
     * 用 UI 创建的会话，所以悬浮窗用它覆盖 ui.progress.get 的陈旧数据。
     */
    @Volatile
    private var pageSession: JSONObject? = null

    private const val PAGE_SESSION_TTL_MS = 3_000L
    private const val PAGE_MESSAGES_TTL_MS = 8_000L
    /**
     * 待发送消息的存活期。
     * 通知回复可能发生在 App 长时间处于后台之后（用户过很久才回消息），
     * 2 分钟太短会让回复直接过期消失，因此放宽到 30 分钟；
     * 页面取走后立即出队并 ack，不会重复投递。
     */
    private const val PENDING_PROMPT_TTL_MS = 1_800_000L

    /** 页面/Worker 会话的历史消息（{role,text,thinking} 数组）。 */
    @Volatile
    private var pageMessages: JSONArray = JSONArray()

    @Volatile
    private var pageMessagesTs: Long = 0L

    /** 页面主对话的真实 DSH 设计 token（computed style）。 */
    @Volatile
    private var pageStyle: JSONObject? = null

    /**
     * 页面快照到达时的即时回调（悬浮窗控制器注册）。
     * 推送即渲染：不再让 HUD 等下一个轮询 tick 才看到增量，
     * 这是后台实时流式的关键——页面事件一到就立刻画，零定时器依赖。
     * 回调可能在桥线程触发，注册方负责切回主线程。
     */
    @Volatile
    private var pageListener: (() -> Unit)? = null

    fun setPageListener(listener: (() -> Unit)?) {
        pageListener = listener
    }

    /** 最近一次页面快照的 running 标志（TTL 过期也保留，供繁忙态兜底）。 */
    @Volatile
    private var lastPageRunning: Boolean = false

    fun lastKnownRunning(): Boolean = lastPageRunning

    /** 页面侧待用户确认的卡片（审批 / 选择框）：[{id,kind,title,body,options:[{label}]}]。 */
    @Volatile
    private var pagePromptCards: JSONArray = JSONArray()

    /** 当前待确认卡片；空数组表示没有。 */
    fun pagePrompts(): JSONArray = pagePromptCards

    /** 页面推送时调用；只更新快照，不触碰会话引擎。 */
    fun onPageSession(p: JSONObject) {
        val ts = System.currentTimeMillis()
        val prevSid = pageSession?.optString("sessionId")
        val prevRunning = pageSession?.optBoolean("running")
        pageSession = JSONObject(p.toString()).put("ts", ts)
        if (p.has("messages")) {
            pageMessages = p.optJSONArray("messages") ?: JSONArray()
            pageMessagesTs = ts
        }
        if (p.has("style")) pageStyle = p.optJSONObject("style")
        if (p.has("prompts")) pagePromptCards = p.optJSONArray("prompts") ?: JSONArray()
        val sid = p.optString("sessionId")
        val running = p.optBoolean("running")
        lastPageRunning = running
        if (sid != prevSid || running != prevRunning) {
            emitEvent(
                "session",
                JSONObject()
                    .put("sessionId", sid)
                    .put("title", p.optString("title"))
                    .put("running", running),
            )
        }
        // 推送即渲染：立刻通知悬浮窗，不等轮询。
        pageListener?.invoke()
    }

    /** 最近一次页面会话快照（TTL 过期也返回，供标题/繁忙态兜底，避免后台闪空）。 */
    fun lastKnownPageSession(): JSONObject? = pageSession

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

    /**
     * 待发送队列。改成 FIFO 列表而不是单个槽位：
     * 通知回复、悬浮窗输入框、页面脚本排队可能同时到达，单槽会互相覆盖，
     * 表现为「某一方的消息被吞掉」。
     */
    private val pendingPrompts = java.util.ArrayDeque<JSONObject>()

    private const val PENDING_QUEUE_LIMIT = 20

    fun putPendingPrompt(text: String, sessionId: String?): String {
        val id = UUID.randomUUID().toString()
        synchronized(pendingLock) {
            pendingPrompts.addLast(
                JSONObject()
                    .put("id", id)
                    .put("text", text)
                    .put("sessionId", sessionId.orEmpty())
                    .put("ts", System.currentTimeMillis()),
            )
            while (pendingPrompts.size > PENDING_QUEUE_LIMIT) pendingPrompts.removeFirst()
        }
        return id
    }

    /**
     * 页面脚本轮询取走待发送消息；取走即消费（唯一消费方是页面 RPC）。
     * 过期条目直接丢弃，不伪装成已发送。
     */
    fun takePendingPrompt(): JSONObject? = synchronized(pendingLock) {
        val p = pendingPrompts.peekFirst() ?: return@synchronized null
        if (System.currentTimeMillis() - p.optLong("ts", 0L) >= PENDING_PROMPT_TTL_MS) {
            pendingPrompts.removeFirst()
            null
        } else {
            pendingPrompts.removeFirst()
        }
    }

    /** 只读不消费：悬浮窗乐观气泡用。此前误用 take 会把消息吃掉，
     *  页面脚本取不到 → 悬浮窗发送随机丢失，这里从机制上分离读与消费。 */
    fun peekPendingPrompt(): JSONObject? = synchronized(pendingLock) {
        val p = pendingPrompts.peekFirst() ?: return@synchronized null
        if (System.currentTimeMillis() - p.optLong("ts", 0L) >= PENDING_PROMPT_TTL_MS) null else p
    }

    /**
     * 页面回执：sent=false 时如实标记失败，而不是停留在「已发送」。
     * @return 是否匹配当前待发条目。
     */
    fun ackPendingPrompt(id: String, sent: Boolean): Boolean = synchronized(pendingLock) {
        val hit = pendingPrompts.firstOrNull { it.optString("id") == id }
            ?: return@synchronized false
        pendingPrompts.remove(hit)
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
