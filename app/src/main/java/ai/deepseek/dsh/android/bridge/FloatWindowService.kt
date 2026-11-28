package ai.deepseek.dsh.android.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ai.deepseek.dsh.android.BuildConfig
import ai.deepseek.dsh.android.R
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 全局悬浮窗：前台服务 + TYPE_APPLICATION_OVERLAY，应用在后台/其它 App 之上仍可见。
 *
 * 默认只显示 52dp 应用启动图标；点击后展开为 DSH 风格的玻璃卡片。
 * 进度来自宿主只读 RPC `ui.progress.get`（由真实会话事件推导），
 * 发送走与页面相同的 `session.prompt` 回环 RPC 并携带本机 token。
 * 服务不直接改文件、不绕过会话引擎，也不在权限未授予时伪装开启成功。
 */
class FloatWindowService : Service() {

    private var windowManager: WindowManager? = null
    private var windowView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    /** 展开前面板的锚点 x（像素），收起时恢复，避免每次展开都滑到固定位置。 */
    private var anchorX: Int? = null
    private var anchorY: Int? = null

    /** 默认折叠：只有 Logo。展开后才显示完整面板。 */
    internal var collapsed = true
    private var currentTheme: FloatTheme? = null
    private var lastThemeCheckMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollThread: HandlerThread? = null
    private var pollHandler: Handler? = null

    private val pollRunnable = object : Runnable {
        override fun run() {
            val (ok, value) = rpc(this@FloatWindowService, "ui.progress.get", JSONObject())
            var title: String
            var phase: String
            var detail: String
            if (ok) {
                val sid = value.optString("sessionId").ifBlank { null }
                if (sid != null) lastSessionId = sid
                title = value.optString("title")
                phase = value.optString("phase")
                detail = value.optString("detail")
                var busy = value.optBoolean("busy")
                // preview 模式下 Worker 会话与 Kotlin 引擎会话是两份存储；用页面推送的
                // 当前会话快照覆盖，悬浮窗才显示用户实际在用的最新会话。
                val preview = try {
                    getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
                        .getBoolean("use_preview_host", true)
                } catch (_: Exception) { true }
                if (preview) {
                    freshPageSession()?.let { p ->
                        val pageSid = p.optString("sessionId").ifBlank { null }
                        if (pageSid != null) {
                            lastSessionId = pageSid
                            title = p.optString("title").ifBlank { title }
                            busy = p.optBoolean("running", busy)
                            val pp = p.optString("phase").ifBlank { "" }
                            val pd = p.optString("detail").ifBlank { "" }
                            if (pp.isNotBlank()) phase = pp
                            if (pd.isNotBlank()) detail = pd
                        }
                    }
                }
                lastProgress = buildString {
                    append(if (busy) "● 繁忙" else "○ 空闲")
                    append(" · ").append(title)
                    append('\n')
                    append(phaseLabel(phase)).append("：").append(detail)
                }
                value.put("busy", busy)
                if (System.currentTimeMillis() >= feedbackUntilMs) {
                    lastStatus = "进度已同步"
                }
            } else {
                val message = value.optString("error", "未知错误")
                title = ""
                phase = "error"
                detail = message
                lastProgress = "进度读取失败：$message"
                lastStatus = "连接宿主失败：$message"
            }
            windowView?.post {
                val view = windowView ?: return@post
                view.findViewById<TextView>(R.id.floatSessionTitle).text = title.ifBlank { "新会话" }
                view.findViewById<TextView>(R.id.floatState).text =
                    if (value.optBoolean("busy")) "繁忙" else "空闲"
                view.findViewById<TextView>(R.id.floatProgress).text = phaseLabel(phase)
                view.findViewById<TextView>(R.id.floatDetail).text = detail
                view.findViewById<TextView>(R.id.floatStatus).text = lastStatus
            }
            val now = System.currentTimeMillis()
            if (now - lastThemeCheckMs >= THEME_REFRESH_MS) {
                lastThemeCheckMs = now
                windowView?.let { refreshThemeAsync(it) }
            }
            pollHandler?.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
        Log.i(TAG, "onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: ACTION_SHOW
        if (action == ACTION_HIDE) {
            Log.i(TAG, "onStartCommand hide")
            stopSelf()
            return START_NOT_STICKY
        }
        // 前台/后台快速切换：只移除/恢复 window，服务不销毁，Logo 立即出现。
        if (action == ACTION_PAUSE) {
            detachWindow()
            Log.i(TAG, "onStartCommand pause (window detached, service kept)")
            return START_STICKY
        }
        if (action == ACTION_RESUME) {
            if (!Settings.canDrawOverlays(this)) {
                permissionMissing = true
                stopSelf()
                return START_NOT_STICKY
            }
            if (windowView == null && !attachWindow()) {
                stopSelf()
                return START_NOT_STICKY
            }
            running = true
            instance = this
            showLatch?.countDown()
            refreshNow()
            Log.i(TAG, "onStartCommand resume (window reattached)")
            return START_STICKY
        }
        promoteToForeground()
        if (!Settings.canDrawOverlays(this)) {
            val reason = "悬浮窗权限未授予（SYSTEM_ALERT_WINDOW）"
            lastError = reason
            lastStatus = reason
            openOverlaySettings(this)
            updateNotification(reason)
            stopSelf()
            return START_NOT_STICKY
        }
        if (windowView == null) {
            val attached = attachWindow()
            if (!attached) {
                updateNotification("悬浮窗添加失败：$lastError")
                stopSelf()
                return START_NOT_STICKY
            }
        }
        running = true
        instance = this
        startPolling()
        updateNotification(if (collapsed) "DSH 悬浮图标（点击展开）" else "DSH 悬浮窗已展开")
        showLatch?.countDown()
        Log.i(TAG, "onStartCommand show startId=$startId")
        return START_STICKY
    }

    override fun onDestroy() {
        pollHandler?.removeCallbacksAndMessages(null)
        pollThread?.quitSafely()
        pollThread = null
        pollHandler = null
        windowView?.let { view ->
            try { windowManager?.removeView(view) }
            catch (e: Exception) { Log.w(TAG, "removeView failed: ${e.message}") }
        }
        windowView = null
        windowManager = null
        layoutParams = null
        instance = null
        running = false
        collapsed = true
        hideLatch?.countDown()
        lastStatus = "已关闭"
        Log.i(TAG, "onDestroy")
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = buildNotification("DSH 悬浮窗启动中")
        if (Build.VERSION.SDK_INT >= 34) {
            val typed = runCatching {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }.onFailure {
                lastError = it.message ?: it.javaClass.simpleName
                Log.w(TAG, "startForeground(specialUse) failed: ${it.message}")
            }.isSuccess
            if (!typed) {
                @Suppress("DEPRECATION")
                runCatching { startForeground(NOTIFICATION_ID, notification) }
                    .onFailure { lastError = "fallback: ${it.message ?: it.javaClass.simpleName}" }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startForeground(NOTIFICATION_ID, notification) }
                .onFailure { lastError = it.message ?: it.javaClass.simpleName }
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

    /** 只从 WindowManager 移除视图，服务/轮询保持，切后台可毫秒级恢复。 */
    private fun detachWindow() {
        windowView?.let { view ->
            try { windowManager?.removeViewImmediate(view) }
            catch (e: Exception) { Log.w(TAG, "detach removeView failed: ${e.message}") }
        }
        windowView = null
        layoutParams = null
        windowAttached = false
    }

    private fun attachWindow(): Boolean {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val view = LayoutInflater.from(this).inflate(R.layout.float_window, null)
            val params = WindowManager.LayoutParams(
                dp(LOGO_SIZE_DP), WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            )
            params.gravity = Gravity.TOP or Gravity.START
            params.x = 48
            params.y = 180
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            wm.addView(view, params)
            windowManager = wm
            windowView = view
            layoutParams = params
            windowAttached = true
            val localTheme = FloatThemeResolver.local(this)
            applyTheme(view, localTheme)
            refreshThemeAsync(view)
            bindControls(view)
            setExpanded(false)
            true
        } catch (e: Exception) {
            lastError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "addView failed: ${e.message}")
            false
        }
    }

    /** 卡片形态：折叠 52dp 图标 / 展开面板；不使用全屏模糊，按屏幕方向自适应尺寸避免超出。 */
    private fun setExpanded(expanded: Boolean) {
        collapsed = !expanded
        val view = windowView ?: return
        view.findViewById<View>(R.id.floatLogo).visibility = if (expanded) View.GONE else View.VISIBLE
        view.findViewById<View>(R.id.floatPanel).visibility = if (expanded) View.VISIBLE else View.GONE
        val params = layoutParams ?: return
        // 去掉 BLUR_BEHIND：不触发全屏模糊，避免遮挡/拖影。
        if (Build.VERSION.SDK_INT >= 31) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            params.blurBehindRadius = 0
        }
        val bounds = screenBounds()
        val margin = dp(12) // 像素边距，与 params 同单位
        val maxW = bounds.first - margin * 2
        val maxH = bounds.second - margin * 2
        if (expanded) {
            // 记住 Logo 位置；展开面板优先保持在原位，空间不足时贴边，绝不滑到固定位置。
            if (anchorX == null) {
                anchorX = params.x
                anchorY = params.y
            }
            params.width = minOf(dp(PANEL_WIDTH_DP), maxW)
        } else {
            params.width = dp(LOGO_SIZE_DP)
            if (anchorX != null) {
                params.x = anchorX!!
                params.y = anchorY ?: params.y
                anchorX = null
                anchorY = null
            }
        }
        // 用正确的 EXACTLY 宽度 / UNSPECIFIED 高度测量，避免 0 高度导致错位。
        val widthSpec = View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(widthSpec, heightSpec)
        val measuredH = view.measuredHeight.coerceAtMost(maxH).coerceAtLeast(dp(LOGO_SIZE_DP))
        params.height = if (expanded) measuredH else dp(LOGO_SIZE_DP)
        // 展开后整体夹在屏幕内（右侧/底部会贴边，而不是滑到左上角）。
        clampToScreen(params, bounds)
        try { windowManager?.updateViewLayout(view, params) }
        catch (e: Exception) { Log.w(TAG, "updateViewLayout(shape) failed: ${e.message}") }
        updateNotification(if (expanded) "DSH 悬浮窗已展开" else "DSH 悬浮图标（点击展开）")
        // 展开首帧立即刷新会话，避免最多 1s 的旧标题闪现。
        if (expanded) refreshNow()
    }

    /** 当前可用屏幕宽高（像素，与 WindowManager.LayoutParams.x/y/width 同单位）。 */
    private fun screenBounds(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getMetrics(metrics)
        val w = if (metrics.widthPixels > 0) metrics.widthPixels else resources.displayMetrics.widthPixels
        val h = if (metrics.heightPixels > 0) metrics.heightPixels else resources.displayMetrics.heightPixels
        return Pair(w, h)
    }

    /** 把 (x,y) 夹到屏幕内（全部像素），保持用户拖动的位置，只在超出时最小幅调整。 */
    private fun clampToScreen(params: WindowManager.LayoutParams, bounds: Pair<Int, Int>) {
        val margin = dp(12)
        val w = if (params.width > 0) params.width else dp(LOGO_SIZE_DP)
        val h = if (params.height > 0) params.height else dp(LOGO_SIZE_DP)
        params.x = params.x.coerceIn(margin, maxOf(margin, bounds.first - w - margin))
        params.y = params.y.coerceIn(margin, maxOf(margin, bounds.second - h - margin))
    }

    /**
     * 把 DSH CSS token 映射成原生形状/颜色：28dp 面板圆角、1dp 细边框、
     * 8dp elevation 阴影；按钮 15dp 胶囊；输入框 8dp 圆角。半透明底色配合 blurBehind。
     */
    private fun applyTheme(view: View, theme: FloatTheme) {
        currentTheme = theme
        val density = resources.displayMetrics.density
        val logo = view.findViewById<View>(R.id.floatLogo)
        logo.background = card(theme.panelGlass, 26f * density, theme.border, density)
        logo.outlineProvider = ViewOutlineProvider.BACKGROUND
        logo.elevation = theme.elevationDp * density

        val panel = view.findViewById<View>(R.id.floatPanel)
        panel.background = card(theme.panelGlass, theme.panelRadiusDp * density, theme.border, density)
        panel.outlineProvider = ViewOutlineProvider.BACKGROUND
        panel.elevation = theme.elevationDp * density

        view.findViewById<TextView>(R.id.floatDragHandle).setTextColor(theme.primary)
        view.findViewById<TextView>(R.id.floatSessionLabel).setTextColor(theme.tertiary)
        view.findViewById<TextView>(R.id.floatSessionTitle).setTextColor(theme.primary)
        val state = view.findViewById<TextView>(R.id.floatState)
        state.setTextColor(theme.secondary)
        state.background = round(theme.pillFill, 11f * density, theme.border, density)
        view.findViewById<TextView>(R.id.floatProgress).setTextColor(theme.primary)
        view.findViewById<TextView>(R.id.floatDetail).setTextColor(theme.secondary)
        view.findViewById<TextView>(R.id.floatStatus).setTextColor(theme.tertiary)
        view.findViewById<View>(R.id.floatDivider).setBackgroundColor(theme.inputBorder)

        val input = view.findViewById<EditText>(R.id.floatInput)
        input.background = round(theme.inputBg, theme.inputRadiusDp * density, theme.inputBorder, density)
        input.setTextColor(theme.primary)
        input.setHintTextColor(theme.tertiary)

        for (id in listOf(R.id.floatClose, R.id.floatSend)) {
            val button = view.findViewById<View>(id) as TextView
            button.setTextColor(if (id == R.id.floatClose) theme.tertiary else theme.primary)
            button.background = pressablePill(theme, density)
            if (button is android.widget.Button) button.isAllCaps = false
        }
    }

    /** 异步读取页面真实主题偏好；首帧用本地解析值，避免主线程网络等待与闪烁。 */
    private fun refreshThemeAsync(view: View) {
        Thread {
            val (ok, value) = rpc(this, "settings.describe", JSONObject())
            val theme = if (ok) {
                FloatThemeResolver.fromSettingsDescribe(value, this) ?: FloatThemeResolver.local(this)
            } else {
                FloatThemeResolver.local(this)
            }
            view.post { applyTheme(view, theme) }
        }.start()
    }

    private fun card(fill: Int, radiusPx: Float, stroke: Int, density: Float): GradientDrawable =
        round(fill, radiusPx, stroke, density)

    private fun round(fill: Int, radiusPx: Float, stroke: Int, density: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusPx
            setColor(fill)
            setStroke(density.toInt().coerceAtLeast(1), stroke)
        }

    /** pressed / hovered 只改变同色系填充，不引入高饱和色块。 */
    private fun pressablePill(theme: FloatTheme, density: Float): StateListDrawable {
        val normal = round(theme.pillFill, theme.pillRadiusDp * density, theme.border, density)
        val active = round(theme.pressedFill, theme.pillRadiusDp * density, theme.border, density)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), active)
            addState(intArrayOf(android.R.attr.state_hovered), active)
            addState(intArrayOf(), normal)
        }
    }

    private fun bindControls(view: View) {
        val input = view.findViewById<EditText>(R.id.floatInput)

        // 拖动与点击共用一套手势：移动不触发展开/收起，轻点才切换。
        attachDrag(view.findViewById(R.id.floatLogo)) { setExpanded(true) }
        // 轻点兜底：手势未判定为拖动时也能立即展开，提升 Logo 灵敏度。
        view.findViewById<View>(R.id.floatLogo).setOnClickListener { if (collapsed) setExpanded(true) }
        attachDrag(view.findViewById(R.id.floatDragHandle)) { setExpanded(false) }

        // 删除了「−」按钮：点 × 缩回 Logo（不关闭服务），拖动手柄也可收起。
        view.findViewById<View>(R.id.floatClose).setOnClickListener { setExpanded(false) }

        view.findViewById<View>(R.id.floatSend).setOnClickListener {
            val text = input.text?.toString()?.trim().orEmpty()
            val statusView = view.findViewById<TextView>(R.id.floatStatus)
            if (text.isEmpty()) {
                lastStatus = "请输入要发送的内容"
                feedbackUntilMs = System.currentTimeMillis() + 3_000L
                statusView.setTextColor(currentTheme?.error ?: Color.parseColor("#B3261E"))
                statusView.text = lastStatus
                return@setOnClickListener
            }
            lastStatus = "发送中…"
            feedbackUntilMs = System.currentTimeMillis() + 10_000L
            statusView.setTextColor(currentTheme?.secondary ?: Color.GRAY)
            statusView.text = lastStatus
            Thread {
                val result = send(applicationContext, JSONObject().put("text", text))
                val message = if (result.optBoolean("ok")) "已发送：$text"
                else "发送失败：${result.optJSONObject("error")?.optString("message", "未知错误")}"
                lastStatus = message
                feedbackUntilMs = System.currentTimeMillis() + 4_000L
                mainHandler.post {
                    statusView.text = message
                    statusView.setTextColor(
                        if (result.optBoolean("ok")) currentTheme?.secondary ?: Color.GRAY
                        else currentTheme?.error ?: Color.parseColor("#B3261E"),
                    )
                    if (result.optBoolean("ok")) input.text?.clear()
                }
            }.start()
        }
    }

    private fun attachDrag(handle: View, onClick: () -> Unit) {
        val wm = windowManager ?: return
        val params = layoutParams ?: return
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (kotlin.math.abs(dx) > 2 || kotlin.math.abs(dy) > 2) moved = true
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY + dy
                        try { wm.updateViewLayout(windowView, params) }
                        catch (e: Exception) { Log.w(TAG, "updateViewLayout(drag) failed: ${e.message}") }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onClick()
                    true
                }
                else -> false
            }
        }
    }

    private fun startPolling() {
        if (pollHandler != null) return
        val thread = HandlerThread("DshFloatPoll").also { it.start() }
        val handler = Handler(thread.looper)
        pollThread = thread
        pollHandler = handler
        handler.post(pollRunnable)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "DshFloatWindow"
        private const val CHANNEL_ID = "dsh_float_window"
        private const val NOTIFICATION_ID = 1007
        private const val ACTION_SHOW = "ai.deepseek.dsh.android.float.SHOW"
        private const val ACTION_HIDE = "ai.deepseek.dsh.android.float.HIDE"
        private const val ACTION_PAUSE = "ai.deepseek.dsh.android.float.PAUSE"
        private const val ACTION_RESUME = "ai.deepseek.dsh.android.float.RESUME"
        private const val REQUEST_OPEN_APP = 2007
        private const val POLL_INTERVAL_MS = 1_000L
        private const val THEME_REFRESH_MS = 30_000L
        private const val RPC_PORT = 3080
        private const val LOGO_SIZE_DP = 52
        private const val PANEL_WIDTH_DP = 300

        @Volatile private var instance: FloatWindowService? = null
        @Volatile private var running = false
        @Volatile private var appContext: Context? = null

        /** 在 Application.onCreate 中提前注入，确保服务首次启动前也能响应生命周期。 */
        fun init(context: Context) { appContext = context.applicationContext }
        @Volatile private var lastSessionId: String? = null
        @Volatile private var lastProgress = "未连接"
        @Volatile private var lastStatus = "未启动"
        @Volatile private var lastError: String? = null
        @Volatile private var feedbackUntilMs = 0L
        @Volatile private var showLatch: CountDownLatch? = null
        @Volatile private var hideLatch: CountDownLatch? = null

        /**
         * preview 模式下页面/Worker 的当前会话快照。Kotlin 引擎看不到 Worker 里
         * 用 UI 创建的会话，所以悬浮窗用它覆盖 ui.progress.get 的陈旧数据。
         */
        @Volatile private var pageSession: JSONObject? = null
        private const val PAGE_SESSION_TTL_MS = 3_000L

        /** 页面经桥推送当前会话快照；只更新 companion 状态，不碰会话引擎。 */
        fun onPageSession(p: JSONObject) {
            pageSession = JSONObject(p.toString()).put("ts", System.currentTimeMillis())
        }

        /** 当前快照是否新鲜（preview 且 3 秒内有页面推送）。 */
        private fun freshPageSession(): JSONObject? {
            val p = pageSession ?: return null
            val ts = p.optLong("ts", 0L)
            if (System.currentTimeMillis() - ts >= PAGE_SESSION_TTL_MS) return null
            return p
        }

        /** 展开/恢复时立即请求一次轮询刷新，避免首帧闪旧标题。 */
        fun refreshNow() {
            instance?.pollHandler?.post(instance?.pollRunnable ?: return)
        }

        /** 桥/RPC 统一入口。所有失败返回 ok:false，不把"已请求"说成"已生效"。 */
        fun call(context: Context, op: String, args: JSONObject = JSONObject()): JSONObject = try {
            when (op.lowercase()) {
                "show", "start" -> show(context)
                "hide", "close", "stop" -> hide(context)
                "status" -> status(context)
                "progress" -> progress(context)
                "send", "prompt" -> send(context, args)
                "permission" -> permission(context, args)
                else -> fail(
                    "UNSUPPORTED_OPERATION",
                    "不支持的悬浮窗操作：$op（支持 show/hide/status/progress/send/permission）",
                )
            }
        } catch (e: Exception) {
            fail("INTERNAL_ERROR", "悬浮窗操作失败：${e.message ?: e.javaClass.simpleName}")
        }

        /**
         * 仅当 App 在后台时显示悬浮窗：前台自动隐藏，回到后台再以 Logo 态显示。
         * [userDisabled] 为用户主动关闭的意愿，关闭后不再自动显示，直到再次显式 show。
         */
        @Volatile
        private var userDisabled = false
        @Volatile
        private var permissionMissing = false
        @Volatile
        private var foregroundCount = 0
        /** companion 可见的窗口挂载态，供 status RPC 读取。 */
        @Volatile
        private var windowAttached = false

        fun onActivityResumed() {
            foregroundCount += 1
            if (foregroundCount != 1 || !running) return
            val ctx = appContext ?: return
            // 前台：只 detach window，服务保留，切后台立即恢复。
            runCatching { ContextCompat.startForegroundService(ctx, serviceIntent(ACTION_PAUSE)) }
        }

        fun onActivityPaused() {
            if (foregroundCount > 0) foregroundCount -= 1
            if (foregroundCount != 0 || userDisabled || permissionMissing) return
            val ctx = appContext ?: return
            if (running) {
                // 服务仍在：毫秒级重新挂上 window。
                runCatching { ContextCompat.startForegroundService(ctx, serviceIntent(ACTION_RESUME)) }
            } else {
                // 服务未启动（首次进入后台）：完整启动一次。
                runCatching { show(ctx, markEnabled = false) }
            }
        }

        /** 用户/模型显式关闭：此后后台不再自动显示。 */
        fun markUserDisabled() { userDisabled = true }

        /** 用户/模型显式开启：清除关闭意愿；前台仍不显示，回到后台后显示。 */
        fun markUserEnabled() { userDisabled = false }

        fun show(context: Context): JSONObject = show(context, markEnabled = true)

        private fun show(context: Context, markEnabled: Boolean): JSONObject {
            if (markEnabled) markUserEnabled()
            if (!Settings.canDrawOverlays(context)) {
                // 不主动拉起授权页：只在「设置 → 设备权限 → 悬浮窗」处说明依赖此权限。
                // 记录标志，避免后台生命周期反复尝试弹窗；获得权限后由显式 show 清除。
                permissionMissing = true
                lastError = "悬浮窗权限未授予"
                return fail(
                    "OVERLAY_PERMISSION_REQUIRED",
                    "悬浮窗权限未授予：请到「设置 → 设备权限 → 悬浮窗」开启后再使用；未开启时不会尝试显示悬浮窗。",
                ).put("permissionGranted", false).put("visible", false)
            }
            permissionMissing = false
            markUserEnabled()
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
            return ok("visible" to false, "alreadyStopped" to false)
        }

        fun status(context: Context = appContext ?: throw IllegalStateException("悬浮窗未初始化")): JSONObject {
            val ctx = appContext ?: context.applicationContext
            return ok(
                "running" to running,
                "visible" to (instance != null && windowAttached),
                "permissionGranted" to Settings.canDrawOverlays(ctx),
                "collapsed" to (instance?.collapsed ?: true),
                "lastProgress" to lastProgress,
                "lastStatus" to lastStatus,
                "sessionId" to (lastSessionId ?: JSONObject.NULL),
                "lastError" to (lastError ?: JSONObject.NULL),
            )
        }

        /** 真实宿主进度；不缓存推测值。失败时原样回报 RPC 错误。 */
        fun progress(context: Context): JSONObject {
            val (okValue, value) = rpc(context, "ui.progress.get", JSONObject())
            if (!okValue) return fail("PROGRESS_UNAVAILABLE", value.optString("error", "读取进度失败"))
            return ok("progress" to value, "visible" to (instance != null))
        }

        /**
         * 与页面同一入口：带本机 token 的 session.prompt RPC。
         * 会话不存在时明确失败，绝不新建隐藏会话或写会话文件。
         */
        fun send(context: Context, args: JSONObject): JSONObject {
            val text = args.optString("text").ifBlank { args.optString("message") }.trim()
            if (text.isEmpty()) return fail("INVALID_ARGUMENT", "text 不能为空")
            var sid = lastSessionId
            if (sid.isNullOrBlank()) {
                val (okValue, value) = rpc(context, "ui.progress.get", JSONObject())
                if (okValue) sid = value.optString("sessionId").ifBlank { null }
            }
            if (sid.isNullOrBlank()) {
                return fail("NO_SESSION", "没有可用会话；请先在 DSH 页面新建会话后再发送")
            }
            val content = JSONArray().put(JSONObject().put("type", "text").put("text", text))
            val payload = JSONObject()
                .put("sessionId", sid)
                .put("mode", "queue")
                .put("content", content)
            val (okValue, value) = rpc(context, "session.prompt", payload)
            val accepted = okValue && value.optBoolean("accepted")
            return if (accepted) {
                ok("sent" to true, "sessionId" to sid, "text" to text)
            } else {
                fail("SEND_FAILED", value.optString("error", "会话未接受消息"))
                    .put("sessionId", sid)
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

        /** 回环 RPC：token 仅从宿主进程内读取，绝不写进日志或返回给调用方。 */
        private fun rpc(context: Context, method: String, payload: JSONObject): Pair<Boolean, JSONObject> = try {
            val host = (context.applicationContext as? ai.deepseek.dsh.android.DshApplication)?.localHost
                ?: return false to JSONObject().put("error", "宿主未初始化")
            val body = JSONObject()
                .put("type", "client-request")
                .put("rpcId", UUID.randomUUID().toString())
                .put("method", method)
                .put("payload", payload)
                .toString()
            val conn = java.net.URL("http://127.0.0.1:$RPC_PORT/api/$method").openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 1_500
            conn.readTimeout = 6_000
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("X-Dsh-Local-Token", host.localToken())
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                false to JSONObject().put("error", "HTTP $code: ${text.take(400)}")
            } else {
                val envelope = JSONObject(text)
                val result = envelope.optJSONObject("result")
                    ?: return false to JSONObject().put("error", "响应缺少 result")
                if (!result.optBoolean("ok")) {
                    false to result
                } else {
                    true to (result.optJSONObject("value") ?: JSONObject())
                }
            }
        } catch (e: Exception) {
            false to JSONObject().put("error", e.message ?: e.javaClass.simpleName)
        }

        private fun phaseLabel(phase: String): String = when (phase) {
            "idle" -> "空闲"
            "working" -> "处理中"
            "thinking" -> "推理"
            "tool" -> "工具"
            "tool-result" -> "工具完成"
            "approval" -> "等待审批"
            "step-end" -> "步骤完成"
            "reply" -> "回复"
            "queued" -> "已排队"
            "error" -> "连接异常"
            else -> phase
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
