package ai.deepseek.dsh.android.bridge

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ai.deepseek.dsh.android.BuildConfig
import ai.deepseek.dsh.android.R
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 全局悬浮窗前台服务：只负责服务生命周期（前台服务、通知、START 命令），
 * 窗口与数据管线在 [FloatHudWindow]，共享状态在 [FloatSessionState]，
 * 回环 RPC 在 [FloatHostRpc]。
 *
 * 行为契约（与页面注入脚本、dshctl、模型工具 `overlay_show/hide` 对齐）：
 * - 仅后台显示：前台 detach 窗口、服务保活，切后台毫秒级 reattach；
 * - 悬浮窗权限未授予时不自动拉设置页，只返回 OVERLAY_PERMISSION_REQUIRED；
 * - 发送：preview 排队给页面脚本提交（promptAck 如实回执），classic 走
 *   带本机 token 的 session.prompt；绝不新建隐藏会话、不改会话文件。
 */
class FloatWindowService : Service(), FloatHudWindow.Host {

    private var controller: FloatHudWindow? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        controller = FloatHudWindow(applicationContext, this)
        Log.i(TAG, "onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_SHOW
        when (action) {
            ACTION_HIDE -> {
                Log.i(TAG, "onStartCommand hide")
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                // 前台/后台快速切换：只移除 window，服务不销毁，切后台立即恢复。
                controller?.detach()
                Log.i(TAG, "onStartCommand pause (window detached, service kept)")
                return START_STICKY
            }
            ACTION_RESUME -> {
                // 与 PAUSE 异步到达时：若本 App 已有 resumed Activity，绝不把悬浮窗
                // 挂回来（否则会盖在自己界面/系统弹窗之上）。
                if (foregroundCount > 0) {
                    Log.i(TAG, "onStartCommand resume skipped: activity in foreground")
                    return START_STICKY
                }
                if (!Settings.canDrawOverlays(this)) {
                    permissionMissing = true
                    stopSelf()
                    return START_NOT_STICKY
                }
                if (!ensureAttached()) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                running = true
                instance = this
                showLatch?.countDown()
                controller?.refreshNow()
                Log.i(TAG, "onStartCommand resume (window reattached)")
                return START_STICKY
            }
        }
        // ACTION_SHOW
        if (!promoteToForeground()) {
            // 前台服务没起来就绝不 addView：后台窗口会被系统随时回收。
            FloatSessionState.lastError = "前台服务启动失败：${FloatSessionState.lastError ?: "未知错误"}，未挂载悬浮窗"
            Log.w(TAG, FloatSessionState.lastError.orEmpty())
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            val reason = "悬浮窗权限未授予（SYSTEM_ALERT_WINDOW）"
            FloatSessionState.lastError = reason
            FloatSessionState.lastStatus = reason
            updateNotification(reason)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!ensureAttached()) {
            updateNotification("悬浮窗添加失败：${FloatSessionState.lastError}")
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        instance = this
        updateNotification(if (controller?.expanded == true) "DSH 悬浮窗已展开" else "DSH 悬浮图标（点击展开）")
        showLatch?.countDown()
        Log.i(TAG, "onStartCommand show startId=$startId")
        return START_STICKY
    }

    /** 服务存活期间保证窗口已挂载（attach 幂等）。 */
    private fun ensureAttached(): Boolean {
        val c = controller ?: return false
        return FloatWindowService.windowAttached || c.attach()
    }

    override fun onDestroy() {
        controller?.destroy()
        controller = null
        instance = null
        running = false
        hideLatch?.countDown()
        FloatSessionState.lastStatus = "已关闭"
        Log.i(TAG, "onDestroy")
        super.onDestroy()
    }

    // ---- FloatHudWindow.Host ----

    override fun onWindowShapeChanged(expanded: Boolean) {
        updateNotification(if (expanded) "DSH 悬浮窗已展开" else "DSH 悬浮图标（点击展开）")
    }

    override fun wakePage(expression: String) {
        pageWaker?.invoke(expression)
    }

    /**
     * 悬浮窗里点了确认框的某个选项：真正作答由页面完成
     * （页面里对应的是 DSH 主对话的审批/选择卡片，点击那里才是真回答）。
     */
    override fun respondToPrompt(id: String, index: Int) {
        if (id.isBlank()) return
        val script = "window.__DSH_FLOAT_RESPOND__ && window.__DSH_FLOAT_RESPOND__(" +
            JSONObject.quote(id) + "," + index.toString() + ")"
        pageWaker?.invoke(script)
    }

    /**
     * 回答区提交：选项（多选/单选）+ 自由文本。真正作答仍在页面里完成。
     */
    override fun answerInPrompt(id: String, labels: String, text: String) {
        if (id.isBlank()) return
        val script = "window.__DSH_FLOAT_ANSWER__ && window.__DSH_FLOAT_ANSWER__(" +
            JSONObject.quote(id) + "," + JSONObject.quote(labels) + "," + JSONObject.quote(text) + ")"
        pageWaker?.invoke(script)
    }

    // ---- 前台服务与通知 ----

    private fun promoteToForeground(): Boolean {
        val notification = buildNotification("DSH 悬浮窗启动中")
        return if (Build.VERSION.SDK_INT >= 34) {
            val typed = runCatching {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }.onFailure {
                FloatSessionState.lastError = it.message ?: it.javaClass.simpleName
                Log.w(TAG, "startForeground(specialUse) failed: ${it.message}")
            }.isSuccess
            if (typed) {
                true
            } else {
                @Suppress("DEPRECATION")
                runCatching { startForeground(NOTIFICATION_ID, notification) }
                    .onFailure { FloatSessionState.lastError = "fallback: ${it.message ?: it.javaClass.simpleName}" }
                    .isSuccess
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startForeground(NOTIFICATION_ID, notification) }
                .onFailure { FloatSessionState.lastError = it.message ?: it.javaClass.simpleName }
                .isSuccess
        }
    }

    private fun buildNotification(text: String): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "DSH 悬浮窗", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "全局进度与会话输入悬浮窗"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                },
            )
        }
        val launch = packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
            PendingIntent.getActivity(
                this, REQUEST_OPEN_APP, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .apply { if (launch != null) setContentIntent(launch) }
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        try { manager.notify(NOTIFICATION_ID, buildNotification(text)) }
        catch (e: Exception) { Log.w(TAG, "updateNotification failed: ${e.message}") }
    }

    companion object {
        private const val TAG = "DshFloatWindow"
        private const val CHANNEL_ID = "dsh_float_window"
        private const val NOTIFICATION_ID = 1007
        private const val ACTION_SHOW = "ai.deepseek.dsh.android.float.SHOW"
        private const val ACTION_HIDE = "ai.deepseek.dsh.android.float.HIDE"
        private const val ACTION_PAUSE = "ai.deepseek.dsh.android.float.PAUSE"
        private const val ACTION_RESUME = "ai.deepseek.dsh.android.float.RESUME"
        private const val REQUEST_OPEN_APP = 2007

        @Volatile private var instance: FloatWindowService? = null
        @Volatile private var running = false
        @Volatile private var appContext: Context? = null

        /** companion 可见的窗口挂载态，供 status RPC 读取（控制器维护）。 */
        @Volatile internal var windowAttached = false

        /** 在 Application.onCreate 中提前注入，确保服务首次启动前也能响应生命周期。 */
        fun init(context: Context) { appContext = context.applicationContext }

        @Volatile private var showLatch: CountDownLatch? = null
        @Volatile private var hideLatch: CountDownLatch? = null

        // ---- 页面推送 / 发送队列（委托 FloatSessionState） ----

        /** 页面经桥推送当前会话快照（含聊天消息）；只更新状态，不碰会话引擎。 */
        fun onPageSession(p: JSONObject) = FloatSessionState.onPageSession(p)

        /** 页面脚本轮询取走待发送消息。 */
        fun takePendingPrompt(): JSONObject? = FloatSessionState.takePendingPrompt()

        /** 页面回执：sent=false 时状态栏如实显示失败。 */
        fun ackPendingPrompt(id: String, sent: Boolean): Boolean = FloatSessionState.ackPendingPrompt(id, sent)

        fun currentPageStyle(): JSONObject? = FloatSessionState.currentPageStyle()

        /**
         * 由 MainActivity 注入 WebView 执行器：后台时主动唤醒页面里的悬浮窗 pulse，
         * 避免 WebView 定时器被节流导致排队消息无人取走。
         */
        @Volatile private var pageWaker: ((String) -> Unit)? = null
        fun setPageWaker(waker: (String) -> Unit) { pageWaker = waker }

        /** 页面执行器是否就绪（MainActivity 已注入）。悬浮窗作答/发送据此如实判断能否送达。 */
        fun isPageAvailable(): Boolean = pageWaker != null

        /** 展开/恢复时立即请求一次轮询刷新，避免首帧闪旧标题。 */
        fun refreshNow() {
            instance?.controller?.refreshNow()
        }

        /** 空态时把 DSHA 切回前台；只复用已有 open-app 入口，绝不新建会话。 */
        fun bringAppToFront() {
            val ctx = appContext ?: return
            val intent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                ?: return
            runCatching { ctx.startActivity(intent) }
        }

        // ---- 生命周期回调（DshApplication 注册） ----

        /** 用户/模型显式关闭：此后后台不再自动显示。 */
        fun markUserDisabled() { userDisabled = true }

        /** 用户/模型显式开启：清除关闭意愿；前台仍不显示，回到后台后显示。 */
        fun markUserEnabled() { userDisabled = false }

        /**
         * 仅当 App 在后台时显示悬浮窗：前台自动隐藏，回到后台再以 Logo 态显示。
         * [userDisabled] 为用户主动关闭的意愿，关闭后不再自动显示，直到再次显式 show。
         */
        @Volatile private var userDisabled = false
        @Volatile private var permissionMissing = false
        @Volatile private var foregroundCount = 0

        fun onActivityResumed() {
            foregroundCount += 1
            if (foregroundCount != 1 || !running) return
            val ctx = appContext ?: return
            // 前台：只 detach window，服务保留，切后台立即恢复。
            runCatching { ContextCompat.startForegroundService(ctx, serviceIntent(ACTION_PAUSE)) }
        }

        fun onActivityPaused(activity: Activity? = null) {
            if (foregroundCount > 0) foregroundCount -= 1
            if (foregroundCount != 0 || userDisabled || permissionMissing) return
            // 旋转/配置变更会立刻 resumed 同一个 Activity；此时显示悬浮窗只会闪一下
            // 并与自己的界面抢焦点，直接跳过这一轮。
            if (activity?.isChangingConfigurations == true) return
            val ctx = appContext ?: return
            if (running) {
                // 服务仍在：毫秒级重新挂上 window。
                runCatching { ContextCompat.startForegroundService(ctx, serviceIntent(ACTION_RESUME)) }
            } else {
                // 服务未启动（首次进入后台）：完整启动一次。
                runCatching { show(ctx, markEnabled = false) }
            }
        }

        // ---- 桥 / RPC 统一入口。所有失败返回 ok:false，不把「已请求」说成「已生效」。 ----

        fun call(context: Context, op: String, args: JSONObject = JSONObject()): JSONObject = try {
            when (op.lowercase()) {
                "show", "start" -> show(context)
                "hide", "close", "stop" -> hide(context)
                "status" -> status(context)
                "progress" -> progress(context)
                "send", "prompt" -> send(context, args)
                "permission" -> permission(context, args)
                // ---- 插件 API（v1） ----
                "capabilities", "api" -> capabilities()
                "state" -> status(context)
                "toggle" -> toggle(context)
                "expand" -> setExpanded(context, true)
                "collapse" -> setExpanded(context, false)
                "notify", "notice" -> notify(context, args)
                "respond" -> respond(context, args)
                "answer" -> answer(context, args)
                "clearnotice", "clearnotify" -> {
                    FloatSessionState.setPluginNotice(null, 0L)
                    refreshNow()
                    ok("cleared" to true)
                }
                "events" -> ok(
                    "events" to FloatSessionState.eventsSince(args.optLong("since", 0L)),
                    "seq" to FloatSessionState.currentEventSeq(),
                )
                // 页面脚本轮询取走悬浮窗输入框的消息（preview 模式必须走 Worker 会话）。
                "pendingprompt" -> {
                    val p = takePendingPrompt()
                    if (p == null) ok("pending" to false)
                    else ok("pending" to true, "id" to p.optString("id"),
                        "text" to p.optString("text"), "sessionId" to (p.optString("sessionId").ifBlank { null } ?: JSONObject.NULL))
                }
                "promptack" -> ok("acked" to ackPendingPrompt(args.optString("id"), args.optBoolean("sent", true)))
                // 页面真实作答结果回传：转给 HUD，成功才清空输入，失败如实提示。
                "answerack" -> {
                    instance?.controller?.onAnswerAck(args.optString("id"), args.optBoolean("ok", false))
                    ok("acked" to true)
                }
                else -> fail(
                    "UNSUPPORTED_OPERATION",
                    "不支持的悬浮窗操作：$op（支持 show/hide/toggle/expand/collapse/status/state/progress/send/notify/clearNotice/events/capabilities/permission/pendingprompt/promptack）",
                )
            }
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "悬浮窗操作失败：${e.message ?: e.javaClass.simpleName}")
        }

        fun show(context: Context): JSONObject = show(context, markEnabled = true)

        /** 插件 API：悬浮窗是否已展开；展开会先确保服务运行。 */
        fun setExpanded(context: Context, expanded: Boolean): JSONObject {
            if (expanded && !running) {
                val shown = show(context)
                if (!shown.optBoolean("ok")) return shown
            }
            if (!running || instance == null) return fail("NOT_RUNNING", "悬浮窗未运行，无法${if (expanded) "展开" else "收起"}")
            val controller = instance?.controller
                ?: return fail("NOT_RUNNING", "悬浮窗控制器未就绪")
            controller.setExpanded(expanded)
            return ok(
                "expanded" to expanded,
                "collapsed" to !controller.expanded,
                "visible" to windowAttached,
            )
        }

        /** 插件 API：未运行时显示；已运行时在折叠/展开之间切换。 */
        fun toggle(context: Context): JSONObject {
            if (!running || instance == null) {
                val shown = show(context)
                if (!shown.optBoolean("ok")) return shown
                return ok(
                    "visible" to true,
                    "expanded" to false,
                    "collapsed" to true,
                    "wasRunning" to false,
                )
            }
            val controller = instance?.controller
                ?: return fail("NOT_RUNNING", "悬浮窗控制器未就绪")
            val targetExpanded = !controller.expanded
            controller.setExpanded(targetExpanded)
            return ok(
                "visible" to windowAttached,
                "expanded" to targetExpanded,
                "collapsed" to !controller.expanded,
                "wasRunning" to true,
            )
        }

        /**
         * 插件/悬浮窗 API：对当前待确认卡片作答。
         * payload: {id:string, index:int}。真正点击发生在页面里（DSH 主对话的卡片），
         * 这里只负责把动作送到页面；页面没接住时如实返回失败。
         */
        fun respond(context: Context, args: JSONObject): JSONObject {
            val id = args.optString("id").trim()
            if (id.isEmpty()) return fail("INVALID_ARGUMENT", "id 不能为空")
            val index = args.optInt("index", -1)
            if (index < 0) return fail("INVALID_ARGUMENT", "index 必须是非负整数")
            if (pageWaker == null) {
                return fail("PAGE_UNAVAILABLE", "页面未就绪，无法提交确认；请回到 App 内处理该确认")
            }
            val service = instance ?: return fail("NOT_RUNNING", "悬浮窗服务未运行")
            service.respondToPrompt(id, index)
            return ok("responded" to true, "id" to id, "index" to index)
        }

        /**
         * 回答区提交：payload {id, labels?, text?}。
         * labels 是用 \u0001 分隔的选项文本（多选时多个，单选时一个）。
         */
        fun answer(context: Context, args: JSONObject): JSONObject {
            val id = args.optString("id").trim()
            if (id.isEmpty()) return fail("INVALID_ARGUMENT", "id 不能为空")
            val labels = args.optString("labels")
            val text = args.optString("text")
            if (labels.isBlank() && text.isBlank()) {
                return fail("INVALID_ARGUMENT", "至少要选择一个选项或输入文本")
            }
            if (pageWaker == null) {
                return fail("PAGE_UNAVAILABLE", "页面未就绪，无法提交回答；请回到 App 内处理")
            }
            val service = instance ?: return fail("NOT_RUNNING", "悬浮窗服务未运行")
            service.answerInPrompt(id, labels, text)
            return ok("answered" to true, "id" to id)
        }

        /** 插件 API：在 HUD 底部状态行显示一条临时提示（默认 4 秒，最长 60 秒）。 */
        fun notify(context: Context, args: JSONObject): JSONObject {
            val text = args.optString("text").ifBlank { args.optString("message") }.trim()
            if (text.isEmpty()) return fail("INVALID_ARGUMENT", "text 不能为空；清空提示请调用 clearNotice")
            val ttl = args.optLong("ttlMs", 4_000L)
            FloatSessionState.setPluginNotice(text, ttl)
            refreshNow()
            return ok("shown" to true, "text" to text, "ttlMs" to ttl.coerceIn(500L, 60_000L))
        }

        /** 插件 API 自描述：让插件在运行时发现可调用的方法、事件与 JS 入口。 */
        fun capabilities(): JSONObject = ok(
            "name" to "DSH Float Window",
            "apiVersion" to 1,
            "rpc" to org.json.JSONArray(listOf(
                "floatwindow.capabilities", "floatwindow.show", "floatwindow.hide",
                "floatwindow.toggle", "floatwindow.expand", "floatwindow.collapse",
                "floatwindow.status", "floatwindow.state", "floatwindow.progress",
                "floatwindow.send", "floatwindow.notify", "floatwindow.clearNotice",
                "floatwindow.events", "floatwindow.permission",
            )),
            "events" to org.json.JSONArray(listOf(
                "attached", "detached", "shown", "hidden", "expanded", "collapsed",
                "session", "send", "send-failed", "notice",
            )),
            "js" to "window.DSHFloatWindow",
            "methods" to JSONObject()
                .put("show", "显示悬浮窗（后台生效）")
                .put("hide", "关闭悬浮窗并停止服务")
                .put("toggle", "显示或在折叠/展开间切换")
                .put("expand", "展开对话面板")
                .put("collapse", "收起为 App 图标")
                .put("status", "读取 running/visible/collapsed/sessionId 等状态")
                .put("send", "{text} 向当前会话发送消息（与窗内输入同通道）")
                .put("notify", "{text, ttlMs?} 在 HUD 状态行显示临时提示")
                .put("events", "{since?} 读取 seq 之后的窗口事件，可配合轮询订阅")
                .put("permission", "{request?} 查询/跳转悬浮窗权限"),
        )

        private fun show(context: Context, markEnabled: Boolean): JSONObject {
            if (markEnabled) markUserEnabled()
            if (!Settings.canDrawOverlays(context)) {
                // 不主动拉起授权页：只在「设置 → 设备权限 → 悬浮窗」处说明依赖此权限。
                // 记录标志，避免后台生命周期反复尝试弹窗；获得权限后由显式 show 清除。
                permissionMissing = true
                FloatSessionState.lastError = "悬浮窗权限未授予"
                return fail(
                    "OVERLAY_PERMISSION_REQUIRED",
                    "悬浮窗权限未授予：请到「设置 → 设备权限 → 悬浮窗」开启后再使用；未开启时不会尝试显示悬浮窗。",
                ).put("permissionGranted", false).put("visible", false)
            }
            permissionMissing = false
            // 尊重 markEnabled：生命周期自动恢复（markEnabled=false）不得清除用户的关闭意愿，
            // 否则用户手动 hide 后一切后台又自动弹回来。
            if (markEnabled) markUserEnabled()
            if (running && instance != null) {
                return ok("visible" to true, "alreadyRunning" to true, "permissionGranted" to true)
            }
            val latch = CountDownLatch(1)
            showLatch = latch
            try {
                ContextCompat.startForegroundService(context, serviceIntent(ACTION_SHOW))
            } catch (e: Exception) {
                showLatch = null
                return fail("START_FAILED", "启动悬浮窗服务失败：${e.message ?: e.javaClass.simpleName}")
                    .put("visible", false)
            }
            val started = try { latch.await(4, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
            showLatch = null
            if (!started || !running || instance == null) {
                return fail("START_TIMEOUT", "悬浮窗服务未在 4 秒内进入运行态；请查看 logcat $TAG")
                    .put("visible", false)
            }
            FloatSessionState.emitEvent("shown")
            return ok("visible" to true, "alreadyRunning" to false, "permissionGranted" to true)
        }

        fun hide(context: Context): JSONObject {
            markUserDisabled()
            if (!running && instance == null) {
                return ok("visible" to false, "alreadyStopped" to true)
            }
            val latch = CountDownLatch(1)
            hideLatch = latch
            try { context.stopService(serviceIntent(ACTION_HIDE)) }
            catch (e: Exception) {
                hideLatch = null
                return fail("STOP_FAILED", "停止悬浮窗服务失败：${e.message ?: e.javaClass.simpleName}")
                    .put("visible", true)
            }
            val stopped = try { latch.await(4, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }
            hideLatch = null
            if (!stopped || running) {
                return fail("STOP_TIMEOUT", "悬浮窗服务未在 4 秒内停止；请查看 logcat $TAG")
                    .put("visible", true)
            }
            FloatSessionState.emitEvent("hidden")
            return ok("visible" to false, "alreadyStopped" to false)
        }

        fun status(context: Context = appContext ?: throw IllegalStateException("悬浮窗未初始化")): JSONObject {
            val ctx = appContext ?: context.applicationContext
            return ok(
                "running" to running,
                "visible" to (instance != null && windowAttached),
                "permissionGranted" to Settings.canDrawOverlays(ctx),
                "collapsed" to (instance?.controller?.expanded != true),
                "apiVersion" to 1,
                "revision" to FloatSessionState.currentEventSeq(),
                "notice" to (FloatSessionState.pluginNotice() ?: JSONObject.NULL),
                "lastProgress" to FloatSessionState.lastProgress,
                "lastStatus" to FloatSessionState.lastStatus,
                "sessionId" to (FloatSessionState.lastSessionId ?: JSONObject.NULL),
                "lastError" to (FloatSessionState.lastError ?: JSONObject.NULL),
            )
        }

        /** 真实宿主进度；不缓存推测值。失败时原样回报 RPC 错误。 */
        fun progress(context: Context): JSONObject {
            val (okValue, value) = FloatHostRpc.call(context, "ui.progress.get", JSONObject())
            if (!okValue) return fail("PROGRESS_UNAVAILABLE", value.optString("error", "读取进度失败"))
            return ok("progress" to value, "visible" to (instance != null))
        }

        /**
         * 与页面同一入口：preview 排队给页面脚本提交（promptAck 如实回执）；
         * classic 走带本机 token 的 session.prompt。会话不存在时明确失败，
         * 绝不新建隐藏会话或写会话文件。
         */
        fun send(context: Context, args: JSONObject): JSONObject {
            val text = args.optString("text").ifBlank { args.optString("message") }.trim()
            if (text.isEmpty()) return fail("INVALID_ARGUMENT", "text 不能为空")
            var sid = FloatSessionState.lastSessionId
            if (sid.isNullOrBlank()) {
                val (okValue, value) = FloatHostRpc.call(context, "ui.progress.get", JSONObject())
                if (okValue) sid = value.optString("sessionId").ifBlank { null }
            }
            if (FloatSessionState.isPreviewMode(context)) {
                // preview：Worker 会话与 Kotlin 引擎是两份存储，直接调用 session.prompt
                // 会写进错误会话。把消息排队，由页面脚本从 Worker 通道取走并提交。
                FloatSessionState.putPendingPrompt(text, sid)
                FloatSessionState.emitEvent(
                    "send",
                    JSONObject().put("text", text).put("queued", true)
                        .put("sessionId", sid ?: JSONObject.NULL),
                )
                refreshNow()
                pageWaker?.invoke("if(window.__DSH_FLOAT_PULSE__){try{window.__DSH_FLOAT_PULSE__()}catch(e){}}")
                return ok("sent" to true, "queued" to true,
                    "sessionId" to (sid ?: JSONObject.NULL), "text" to text)
            }
            if (sid.isNullOrBlank()) {
                val failResult = fail("NO_SESSION", "没有可用会话；请先在 DSH 页面新建会话后再发送")
                FloatSessionState.emitEvent("send-failed", JSONObject().put("text", text).put("error", "NO_SESSION"))
                return failResult
            }
            val content = org.json.JSONArray().put(JSONObject().put("type", "text").put("text", text))
            val payload = JSONObject()
                .put("sessionId", sid)
                .put("mode", "queue")
                .put("content", content)
            val (okValue, value) = FloatHostRpc.call(context, "session.prompt", payload)
            val accepted = okValue && value.optBoolean("accepted")
            return if (accepted) {
                FloatSessionState.emitEvent(
                    "send",
                    JSONObject().put("text", text).put("queued", false).put("sessionId", sid),
                )
                ok("sent" to true, "sessionId" to sid, "text" to text)
            } else {
                val errorText = value.optString("error", "会话未接受消息")
                FloatSessionState.emitEvent(
                    "send-failed",
                    JSONObject().put("text", text).put("error", errorText).put("sessionId", sid),
                )
                fail("SEND_FAILED", errorText).put("sessionId", sid)
            }
        }

        fun permission(context: Context, args: JSONObject): JSONObject {
            val granted = Settings.canDrawOverlays(context)
            val shouldRequest = args.optBoolean("request", false)
            val opened = if (shouldRequest && !granted) openOverlaySettings(context) else false
            return ok(
                "permission" to "overlay",
                "granted" to granted,
                "settingsOpened" to opened,
                "intentAction" to Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            )
        }

        private fun serviceIntent(action: String): Intent =
            Intent().setClassName(BuildConfig.APPLICATION_ID, FloatWindowService::class.java.name)
                .setAction(action)

        private fun openOverlaySettings(context: Context): Boolean {
            return try {
                context.startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                true
            } catch (e: Exception) {
                Log.w(TAG, "open overlay settings failed: ${e.message}")
                false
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
}
