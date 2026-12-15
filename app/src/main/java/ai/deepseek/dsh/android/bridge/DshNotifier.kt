package ai.deepseek.dsh.android.bridge

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 通知栏气泡（高优先级 heads-up 通知）的同步实现。
 *
 * 设计目标：把「发布带动作按钮 / RemoteInput 回复框的通知」做成可被桥层直接包装的纯同步 API，
 * 所有调用都返回 `{ok:true,...}` 或 `{ok:false,error:{code,message}}` 信封，不抛异常、不伪造成功。
 *
 * 用户回复或点击动作后：
 * 1. [NotifyReplyReceiver] 把结构化事件写入 [pending] 队列（`notifier.pending` / `notifier.drain` 可查询）；
 * 2. 同时通过 [setEventSink] 投递给宿主（宿主可转成 `emit("notifier.event", event)` 给 AI）。
 *
 * 线程模型：所有方法都可在任意线程同步调用；可变状态由 [lock] 保护。事件回调在锁外执行，
 * 避免宿主回调里再次查询 pending 时死锁。
 */
object DshNotifier {

    const val CHANNEL_ID = "dsh_agent_bubble"
    /** 通知正文被点击（不是某个动作按钮）时记录的动作名。 */
    const val CONTENT_ACTION = "_content"

    private const val TAG = "DshNotifier"
    private const val MAX_PENDING = 128
    private const val MAX_SEEN = 128
    /** 静态 receiver + 动态 receiver 同时收到同一广播时用于去重的窗口。 */
    private const val DEDUPE_WINDOW_MS = 1500L

    /** 一个动作按钮；replyLabel 非空表示附带 RemoteInput 回复框。 */
    data class Action(val title: String, val key: String, val replyLabel: String?) {
        fun toJson(): JSONObject = JSONObject()
            .put("title", title)
            .put("key", key)
            .put("replyLabel", replyLabel ?: JSONObject.NULL)

        companion object {
            fun from(json: JSONObject): Action? {
                val title = json.optString("title").ifBlank { json.optString("label") }.trim()
                val key = json.optString("key").ifBlank { json.optString("id") }.trim()
                if (title.isEmpty() || key.isEmpty()) return null
                val label = json.optString("replyLabel", json.optString("replyHint")).trim()
                return Action(title, key, label.ifEmpty { null })
            }
        }
    }

    /** 回复/点击事件。key 是发布时生成的稳定字符串，进程重启后依然可用于关联（id 是进程内通知 id）。 */
    data class Event(
        val seq: Long,
        val nonce: String,
        val key: String,
        val id: Int,
        val action: String,
        val reply: String?,
        val atMs: Long,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("type", EVENT_TYPE)
            .put("seq", seq)
            .put("key", key)
            .put("id", id)
            .put("action", action)
            .put("reply", reply ?: JSONObject.NULL)
            .put("hasReply", reply != null)
            .put("atMs", atMs)

        companion object {
            const val EVENT_TYPE = "notifier.event"
        }
    }

    private data class Spec(
        val key: String,
        val id: Int,
        val title: String,
        val body: String,
        val actions: List<Action>,
        val ongoing: Boolean,
        val autoCancel: Boolean,
        val postedAtMs: Long,
    )

    private val lock = Any()
    private val specs = LinkedHashMap<String, Spec>()
    private val ids = HashMap<Int, String>()
    private val pending = ArrayDeque<Event>()
    /** 去重窗口内已接收的 (nonce:action, 时间)。 */
    private val seen = ArrayDeque<Pair<String, Long>>()
    private val nextId = AtomicInteger(2000)
    private val nextSeq = AtomicLong(1L)

    @Volatile private var appContext: Context? = null
    @Volatile private var eventSink: ((JSONObject) -> Unit)? = null
    @Volatile private var dynamicReceiver: BroadcastReceiver? = null
    /** D16：最近一次解析 actions 时被丢弃的条目标题，供 publish/update 在信封里显式回报。 */
    @Volatile private var lastInvalidActions: List<String> = emptyList()
    /**
     * D17：最近一次「通知动作/回复广播没有成功入队」的原因。
     * 为空表示没有发生过失败；status 会把它放进 pendingError，AI 才能知道回复为什么没进来。
     */
    @Volatile private var pendingError: String? = null

    /** 必须在进程存在时调用一次（Application/MainActivity/宿主均可）。重复调用安全。 */
    fun bind(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        registerDynamicReceiver(ctx)
    }

    /**
     * 设置结构化事件回调。宿主可以把它接到 WebView：
     * `DshNotifier.setEventSink { event -> bridge.emit("notifier.event", event) }`。
     * 传 null 可取消。回调在 synchronized 块之外执行。
     */
    fun setEventSink(sink: ((JSONObject) -> Unit)?) {
        eventSink = sink
    }

    // ------------------------------------------------------------------
    // 同步 API：可直接映射到桥 type（notifier.publish/update/cancel/pending）
    // ------------------------------------------------------------------

    /**
     * 发布通知。payload:
     * - title: 标题（默认 "DeepSeek Harness"）
     * - body / text: 正文
     * - key: 稳定关联键（可选，默认自动生成）
     * - id: 进程内通知 id（可选，默认自增，可用于 update/cancel）
     * - actions: [{key,title,replyLabel?}]，replyLabel 非空即带 RemoteInput 回复框
     * - replyLabel: 简写形式，只生成一个 key="reply" 的回复动作
     * - ongoing / autoCancel: 可选，默认按是否含回复动作决定
     * 成功返回 {ok:true,key,id,title,body,actions:[...],postedAtMs}。
     */
    fun publish(payload: JSONObject): JSONObject {
        return try {
        val ctx = requireContext() ?: return requireError()
        permissionError(ctx)?.let { return fail("NOT_PERMITTED", it) }

        val title = payload.optString("title", "DeepSeek Harness").ifBlank { "DeepSeek Harness" }
        val body = payload.optString("body", payload.optString("text", ""))
        val key = payload.optString("key").ifBlank { "n-" + UUID.randomUUID().toString() }
        val id = if (payload.has("id")) payload.optInt("id") else nextId.getAndIncrement()

        val actions = parseActions(payload)
        val droppedActions = lastInvalidActions
        lastInvalidActions = emptyList()
        val hasReply = actions.any { it.replyLabel != null }
        val spec = Spec(
            key = key,
            id = id,
            title = title,
            body = body,
            actions = actions,
            ongoing = payload.optBoolean("ongoing", hasReply),
            autoCancel = payload.optBoolean("autoCancel", !hasReply),
            postedAtMs = System.currentTimeMillis(),
        )
        buildAndPost(ctx, spec, UUID.randomUUID().toString())
        synchronized(lock) {
            // 同一个 id 被复用时，移除旧的 key 映射，避免 cancel/update 指向过期通知。
            ids[id]?.let { oldKey -> if (oldKey != key) specs.remove(oldKey) }
            specs[key] = spec
            ids[id] = key
        }
        ok(
            "key" to key, "id" to id, "title" to title, "body" to body,
            "actions" to JSONArray().also { arr -> spec.actions.forEach { arr.put(it.toJson()) } },
            "actionCount" to spec.actions.size,
            "droppedActions" to JSONArray().also { arr -> droppedActions.forEach { arr.put(it) } },
            "ongoing" to spec.ongoing, "autoCancel" to spec.autoCancel,
            "postedAtMs" to spec.postedAtMs,
        )
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "发布通知失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 更新已发布的通知。用 key 或 id 定位；未提供的字段沿用旧值。
     * actions 传空数组表示移除全部动作；不传则保留原动作。
     */
    fun update(payload: JSONObject): JSONObject {
        return try {
        val ctx = requireContext() ?: return requireError()
        permissionError(ctx)?.let { return fail("NOT_PERMITTED", it) }
        val old = findSpec(payload)
            ?: return fail("NOT_FOUND", "找不到要更新的通知：请提供发布时返回的 key 或 id")
        val newActions = if (payload.has("actions")) parseActions(payload) else old.actions
        val droppedActions = lastInvalidActions
        lastInvalidActions = emptyList()
        val hasReply = newActions.any { it.replyLabel != null }
        val spec = old.copy(
            title = if (payload.has("title")) payload.optString("title").ifBlank { "DeepSeek Harness" } else old.title,
            body = if (payload.has("body") || payload.has("text")) payload.optString("body", payload.optString("text", "")) else old.body,
            actions = newActions,
            ongoing = if (payload.has("ongoing")) payload.optBoolean("ongoing") else if (payload.has("actions")) hasReply else old.ongoing,
            autoCancel = if (payload.has("autoCancel")) payload.optBoolean("autoCancel") else if (payload.has("actions")) !hasReply else old.autoCancel,
        )
        buildAndPost(ctx, spec, UUID.randomUUID().toString())
        synchronized(lock) {
            if (spec.id != old.id) ids.remove(old.id)
            specs[spec.key] = spec
            ids[spec.id] = spec.key
        }
        ok(
            "key" to spec.key, "id" to spec.id, "title" to spec.title, "body" to spec.body,
            "actions" to JSONArray().also { arr -> spec.actions.forEach { arr.put(it.toJson()) } },
            "actionCount" to spec.actions.size,
            "droppedActions" to JSONArray().also { arr -> droppedActions.forEach { arr.put(it) } },
            "updated" to true,
        )
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "更新通知失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 撤销通知。payload: {key|id} 或 {all:true}。即使 id 不在内部表里，也会调用 manager.cancel(id)。 */
    fun cancel(payload: JSONObject): JSONObject {
        return try {
        val ctx = requireContext() ?: return requireError()
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return fail("NOTIFICATION_SERVICE_UNAVAILABLE", "通知服务不可用")
        if (payload.optBoolean("all", false)) {
            var count = 0
            synchronized(lock) {
                specs.keys.toList().forEach { key -> manager.cancel(specs[key]!!.id); count++ }
                specs.clear(); ids.clear()
            }
            return ok("cancelled" to count, "all" to true)
        }
        val spec = findSpec(payload)
        val id = spec?.id ?: if (payload.has("id")) payload.optInt("id") else -1
        if (id < 0) return fail("INVALID_ARGUMENT", "撤销通知需要 key 或 id（正整数）")
        manager.cancel(id)
        synchronized(lock) {
            val key = spec?.key ?: ids.remove(id)
            if (key != null) specs.remove(key)
            ids.remove(id)
        }
        ok("cancelled" to 1, "id" to id, "key" to (spec?.key ?: JSONObject.NULL))
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "撤销通知失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * 查询回复/点击事件。默认只看不清（consume=false）；consume=true 会把返回的事件取走。
     * payload: {consume:boolean, limit:int}。返回 {ok:true,events:[...],count,remaining}。
     */
    fun pending(payload: JSONObject = JSONObject()): JSONObject {
        val consume = payload.optBoolean("consume", false)
        val limit = payload.optInt("limit", 50).coerceIn(1, 200)
        val snapshot: List<Event>
        val remaining: Int
        synchronized(lock) {
            snapshot = pending.take(limit)
            if (consume) repeat(snapshot.size) { pending.removeFirst() }
            remaining = pending.size
        }
        return ok(
            "events" to JSONArray().also { arr -> snapshot.forEach { arr.put(it.toJson()) } },
            "count" to snapshot.size,
            "remaining" to remaining,
            "consumed" to consume,
        )
    }

    /** [pending] 的取走版本，便于桥层直接包装。 */
    fun drain(payload: JSONObject = JSONObject()): JSONObject {
        val copy = JSONObject().put("consume", true)
        val keys = payload.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k != "consume") copy.put(k, payload.get(k))
        }
        return pending(copy)
    }

    /** 确认某个事件已被取走，避免重复消费。payload: {seq:long}。 */
    fun ack(payload: JSONObject): JSONObject {
        val seq = payload.optLong("seq", -1L)
        if (seq < 0) return fail("INVALID_ARGUMENT", "ack 需要事件 seq")
        var removed = false
        synchronized(lock) {
            val it = pending.iterator()
            while (it.hasNext()) {
                if (it.next().seq == seq) { it.remove(); removed = true; break }
            }
        }
        return ok("seq" to seq, "removed" to removed)
    }

    fun status(payload: JSONObject = JSONObject()): JSONObject {
        return try {
        val ctx = requireContext() ?: return requireError()
        val error = permissionError(ctx)
        val snapshot: JSONArray
        val pendingCount: Int
        synchronized(lock) {
            pendingCount = pending.size
            snapshot = JSONArray().also { arr ->
                specs.values.forEach { s ->
                    arr.put(JSONObject()
                        .put("key", s.key).put("id", s.id)
                        .put("title", s.title).put("body", s.body)
                        .put("postedAtMs", s.postedAtMs)
                        .put("actionCount", s.actions.size))
                }
            }
        }
        // publish/update 在同样的 permissionError 下会返回 NOT_PERMITTED；status 的
        // ok 必须与之同源，否则「ok=true + permissionGranted=false」会让 AI 误以为可发通知。
        val granted = error == null
        val out = ok(
            "initialized" to true,
            "permissionGranted" to granted,
            "permissionError" to error,
            "channelId" to CHANNEL_ID,
            "activeCount" to snapshot.length(),
            "pendingCount" to pendingCount,
            // D17：回复/点击广播没有入队时，这里必须能看出原因，而不是「pendingCount 一直是 0」。
            "pendingError" to pendingError,
            "notifications" to snapshot,
        )
        if (!granted) {
            out.put("ok", false)
            out.put("error", JSONObject()
                .put("code", "NOT_PERMITTED")
                .put("message", error ?: "通知权限不可用"))
        }
        out
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "查询通知状态失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 桥层可直接把 `notifier.xxx` 去掉前缀后转到这里。 */
    fun call(op: String, payload: JSONObject = JSONObject()): JSONObject = when (op.lowercase()) {
        "publish", "post", "show" -> publish(payload)
        "update" -> update(payload)
        "cancel", "dismiss" -> cancel(payload)
        "pending", "poll" -> pending(payload)
        "drain" -> drain(payload)
        "ack" -> ack(payload)
        "status" -> status(payload)
        else -> fail(
            "UNSUPPORTED_OPERATION",
            "不支持的通知操作：$op（支持 publish/update/cancel/pending/drain/ack/status）",
        )
    }

    // ------------------------------------------------------------------
    // 由 NotifyReplyReceiver 调用
    // ------------------------------------------------------------------

    /**
     * 记录一次回复/点击事件。返回 null 表示被去重窗口过滤（静态 + 动态 receiver 都收到同一广播）。
     */
    fun recordEvent(
        key: String,
        id: Int,
        action: String,
        reply: String?,
        nonce: String,
    ): Event? {
        val event = Event(nextSeq.getAndIncrement(), nonce, key, id, action, reply, System.currentTimeMillis())
        val token = "$nonce:$action"
        val now = event.atMs
        synchronized(lock) {
            if (seen.any { it.first == token && now - it.second < DEDUPE_WINDOW_MS }) return null
            seen.addLast(token to now)
            while (seen.isNotEmpty() && (now - seen.first().second > DEDUPE_WINDOW_MS || seen.size > MAX_SEEN)) {
                seen.removeFirst()
            }
            pending.addLast(event)
            while (pending.size > MAX_PENDING) pending.removeFirst()
        }
        pendingError = null // 成功入队，清掉上一次失败原因
        eventSink?.let { sink ->
            try { sink(event.toJson()) }
            catch (e: Exception) { Log.w(TAG, "event sink failed: ${e.message}") }
        }
        return event
    }

    /**
     * D17：广播收到了但没能变成一条 pending 事件时，把原因记下来。
     * status() 会把它放进 pendingError，AI 才能区分「用户还没回复」和「回复丢了」。
     */
    fun reportPendingError(message: String) {
        pendingError = message
        Log.w(TAG, "pending error: $message")
    }

    /** 把通知正文改成「已收到回复：…」并移除动作，给用户一个可见的确认。失败时静默（事件已经入队）。 */
    fun showReplyConfirmation(key: String, action: String, reply: String?) {
        val ctx = appContext ?: return
        val spec = synchronized(lock) { specs[key] }
        if (spec == null) {
            // 进程重启后内存里的通知表已空，事件仍入队，但正文确认做不了。
            reportPendingError("通知事件已入队，但通知 $key 已不在当前进程的通知表里（进程可能已重启）")
            return
        }
        val label = if (reply.isNullOrBlank()) "已触发动作：$action" else "已收到回复：$reply"
        val confirmed = spec.copy(
            body = label,
            actions = emptyList(),
            ongoing = false,
            autoCancel = true,
        )
        try { buildAndPost(ctx, confirmed, UUID.randomUUID().toString()) }
        catch (e: Exception) { Log.w(TAG, "showReplyConfirmation failed: ${e.message}") }
    }

    // ------------------------------------------------------------------
    // 内部实现
    // ------------------------------------------------------------------

    private fun requireContext(): Context? = appContext

    private fun requireError(): JSONObject =
        fail("NOT_INITIALIZED", "通知组件未初始化：请先调用 DshNotifier.bind(context)")

    /** 权限检查失败时返回可直接展示给用户的中文原因；成功返回 null。 */
    private fun permissionError(ctx: Context): String? {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return "通知权限未开启（Android 13+ 需要 POST_NOTIFICATIONS）：请到 设置 → 应用 → 权限 → 通知 允许，" +
                "或调用 device.permissions.request(permission=notifications) 后重试。"
        }
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return "通知服务不可用，无法发布通知"
        if (!manager.areNotificationsEnabled()) {
            return "通知被系统/用户关闭：请到 设置 → 应用 → 通知 打开本应用的通知开关后重试。"
        }
        return null
    }

    /**
     * 解析自定义动作按钮。
     *
     * D16：旧实现只接受 `actions` 数组里的**对象**，字符串数组（`["确认","忽略"]`）
     * 会被 `optJSONObject(i) ?: continue` 整条丢弃，用户自定义动作全部消失。
     * 现在同时接受三种写法：
     * - 字符串：`"确认"` → 标题即标题，key 自动派生；
     * - 对象：`{title|key|label|id, replyLabel|replyHint}`，缺 key 时按标题派生；
     * - 对象里只有 `replyLabel` 的动作会被忽略（它只是回复框提示，不是按钮）。
     * 任何写法都不能被静默丢弃：无法解析的条目会记入 [invalidActions]，在 publish/update
     * 的返回信封里显式暴露，让调用方知道少了哪几个动作。
     */
    private fun parseActions(payload: JSONObject): List<Action> {
        val result = LinkedHashMap<String, Action>()
        val invalid = mutableListOf<String>()
        payload.optJSONArray("actions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val raw = arr.opt(i)
                when (raw) {
                    is JSONObject -> {
                        val title = raw.optString("title").ifBlank { raw.optString("label") }.trim()
                        if (title.isEmpty()) {
                            invalid.add("#$i")
                        } else {
                            val explicitKey = raw.optString("key").ifBlank { raw.optString("id") }.trim()
                            val key = if (explicitKey.isEmpty()) deriveActionKey(title, result.keys)
                            else explicitKey
                            val replyLabel = raw.optString("replyLabel", raw.optString("replyHint")).trim()
                            result[key] = Action(title, key, replyLabel.ifEmpty { null })
                        }
                    }
                    is String -> {
                        val title = raw.trim()
                        if (title.isEmpty()) {
                            invalid.add("#$i")
                        } else {
                            val key = deriveActionKey(title, result.keys)
                            result[key] = Action(title, key, null)
                        }
                    }
                    else -> invalid.add("#$i")
                }
            }
        }
        payload.optString("replyLabel").trim().takeIf { it.isNotEmpty() }?.let { label ->
            if (!result.containsKey("reply")) result["reply"] = Action("回复", "reply", label)
        }
        if (invalid.isNotEmpty()) lastInvalidActions = invalid
        return result.values.toList()
    }

    /** 由标题派生稳定且唯一的动作 key（同名按钮自动加序号后缀）。 */
    private fun deriveActionKey(title: String, existing: Set<String>): String {
        val base = title.lowercase()
            .replace(Regex("[^a-z0-9\\u4e00-\\u9fa5]+"), "_")
            .trim('_')
            .ifEmpty { "action" }
        var key = base
        var n = 2
        while (existing.contains(key)) {
            key = "${base}_$n"
            n++
        }
        return key
    }

    private fun findSpec(payload: JSONObject): Spec? {
        val key = payload.optString("key").trim()
        val id = if (payload.has("id")) payload.optInt("id") else -1
        return synchronized(lock) {
            when {
                key.isNotEmpty() -> specs[key]
                id >= 0 -> ids[id]?.let { specs[it] }
                else -> null
            }
        }
    }

    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(CHANNEL_ID) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "DSH 通知气泡", NotificationManager.IMPORTANCE_HIGH).apply {
                    description = "Agent 发布的通知；可带动作按钮与内联回复框"
                    enableVibration(true)
                },
            )
        }
    }

    /** 同一通知的动作共用 nonce；dedupe 以 (nonce:action) 为键，重复点击仍能产生独立事件。 */
    private fun actionIntent(ctx: Context, spec: Spec, action: String, nonce: String): PendingIntent {
        val intent = Intent(ctx, NotifyReplyReceiver::class.java)
            .setAction(NotifyReplyReceiver.ACTION)
            .putExtra(NotifyReplyReceiver.EXTRA_NOTIFICATION_KEY, spec.key)
            .putExtra(NotifyReplyReceiver.EXTRA_NOTIFICATION_ID, spec.id)
            .putExtra(NotifyReplyReceiver.EXTRA_ACTION_KEY, action)
            .putExtra(NotifyReplyReceiver.EXTRA_EVENT_NONCE, nonce)
        // RemoteInput 会把用户输入写回这个 Intent 的 extras，因此必须是 MUTABLE；
        // 用 IMMUTABLE 会静默丢弃回复内容。FLAG_UPDATE_CURRENT 保证 update 后 extras 不叠加旧值。
        return PendingIntent.getBroadcast(
            ctx,
            (spec.key.hashCode() xor action.hashCode()) and 0x3fffffff,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
    }

    /** 只负责真正构建并 notify；调用方负责维护 specs/ids。 */
    private fun buildAndPost(ctx: Context, spec: Spec, nonce: String) {
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: throw IllegalStateException("通知服务不可用")
        ensureChannel(manager)
        val builder = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(spec.title)
            .setContentText(spec.body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(spec.body))
            .setContentIntent(actionIntent(ctx, spec, CONTENT_ACTION, nonce))
            .setOngoing(spec.ongoing)
            .setAutoCancel(spec.autoCancel)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        for (a in spec.actions) {
            val pendingIntent = actionIntent(ctx, spec, a.key, nonce)
            val actionBuilder = NotificationCompat.Action.Builder(
                android.R.drawable.ic_input_add, a.title, pendingIntent,
            )
            if (a.replyLabel != null) {
                actionBuilder.addRemoteInput(
                    RemoteInput.Builder(NotifyReplyReceiver.KEY_REPLY)
                        .setLabel(a.replyLabel)
                        .build(),
                )
            }
            builder.addAction(actionBuilder.build())
        }
        manager.notify(spec.id, builder.build())
    }

    /**
     * 未改 Manifest 时的兜底：进程内动态注册 receiver，保证通知动作就能工作。
     * 若宿主随后在 Manifest 静态注册了同一个 receiver，两者都会收到广播，recordEvent 会去重。
     */
    private fun registerDynamicReceiver(ctx: Context) {
        synchronized(lock) {
            if (dynamicReceiver != null) return
            val receiver = NotifyReplyReceiver()
            try {
                ContextCompat.registerReceiver(
                    ctx, receiver, IntentFilter(NotifyReplyReceiver.ACTION),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
                dynamicReceiver = receiver
            } catch (e: Exception) {
                Log.w(TAG, "动态注册回复接收器失败：${e.message}（建议在 Manifest 静态注册）")
            }
        }
    }

    private fun ok(vararg fields: Pair<String, Any?>): JSONObject {
        val out = JSONObject().put("ok", true)
        for ((key, value) in fields) out.put(key, value ?: JSONObject.NULL)
        return out
    }

    private fun fail(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))
}
