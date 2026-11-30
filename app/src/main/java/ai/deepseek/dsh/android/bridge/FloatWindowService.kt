package ai.deepseek.dsh.android.bridge

import android.animation.ValueAnimator
import android.app.Activity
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
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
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

    /** 拖动松手后的边缘吸附动画；再次按下或窗口 detach 时取消。 */
    private var snapAnimator: ValueAnimator? = null

    /** 默认折叠：只有 Logo。展开后才显示完整面板。 */
    internal var collapsed = true
    private var currentTheme: FloatTheme? = null
    private var lastThemeCheckMs = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pollThread: HandlerThread? = null
    private var pollHandler: Handler? = null
    private var chatAdapter: FloatChatAdapter? = null
    private var lastHistoryFetchMs = 0L
    private var lastWakeMs = 0L

    private val pollRunnable = object : Runnable {
        override fun run() {
            val (ok, value) = rpc(this@FloatWindowService, "ui.progress.get", JSONObject())
            var title: String
            var busy: Boolean
            if (ok) {
                val sid = value.optString("sessionId").ifBlank { null }
                if (sid != null) lastSessionId = sid
                title = value.optString("title")
                busy = value.optBoolean("busy")
                // preview 模式下 Worker 会话与 Kotlin 引擎会话是两份存储；用页面推送的
                // 当前会话快照覆盖，悬浮窗才显示用户实际在用的最新会话。
                val preview = isPreviewMode()
                if (preview) {
                    freshPageSession()?.let { p ->
                        val pageSid = p.optString("sessionId").ifBlank { null }
                        if (pageSid != null) {
                            lastSessionId = pageSid
                            title = p.optString("title").ifBlank { title }
                            busy = p.optBoolean("running", busy)
                        }
                    }
                }
                val phase = value.optString("phase")
                val detail = value.optString("detail")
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
                busy = false
                lastProgress = "进度读取失败：$message"
                lastStatus = "连接宿主失败：$message"
            }

            // 对话数据：preview 走页面 Worker 推送；classic 走本机 RPC。
            var messages: JSONArray = JSONArray()
            if (isPreviewMode()) {
                freshPageMessages()?.let { messages = it }
            } else if (System.currentTimeMillis() - lastHistoryFetchMs >= HISTORY_FETCH_MS) {
                lastHistoryFetchMs = System.currentTimeMillis()
                val sid = lastSessionId ?: value.optString("sessionId").ifBlank { null }
                if (!sid.isNullOrBlank()) {
                    val (hOk, hValue) = rpc(this@FloatWindowService, "session.history",
                        JSONObject().put("sessionId", sid))
                    if (hOk) {
                        classicMessages = parseHistory(hValue)
                        messages = classicMessages
                    }
                }
            } else {
                messages = classicMessages
            }
            val optimistic = if (isPreviewMode()) pendingPromptText() else null

            // 后台 WebView 的 setInterval 会被节流；展开面板时由原生主动唤醒页面脚本，
            // 让历史与排队消息仍在秒级更新（只触发已有 pulse，不新建会话）。
            if (!collapsed && isPreviewMode() && System.currentTimeMillis() - lastWakeMs >= 3_000L) {
                lastWakeMs = System.currentTimeMillis()
                wakePage()
            }

            windowView?.post {
                val view = windowView ?: return@post
                view.findViewById<TextView>(R.id.floatSessionTitle).text = title.ifBlank { "当前会话" }
                view.findViewById<TextView>(R.id.floatState).text = if (busy) "繁忙" else "空闲"
                view.findViewById<TextView>(R.id.floatStatus).text = lastStatus
                view.findViewById<View>(R.id.floatOpenApp).visibility =
                    if (messages.length() == 0 && optimistic.isNullOrBlank()) View.VISIBLE else View.GONE
                chatAdapter?.setStyle(currentPageStyle())
                applyPageStyle(view)
                chatAdapter?.render(messages, optimistic)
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
            // 与 PAUSE 异步到达时：若本 App 已有 resumed Activity，绝不把悬浮窗挂回来
            // （否则会盖在自己界面/系统弹窗之上，表现为「与系统冲突」）。
            if (foregroundCount > 0) {
                Log.i(TAG, "onStartCommand resume skipped: activity in foreground")
                return START_STICKY
            }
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
        if (!promoteToForeground()) {
            // 前台服务没起来就绝不 addView：后台窗口会被系统随时回收，表现为闪现/崩溃。
            lastError = "前台服务启动失败：${lastError ?: "未知错误"}，未挂载悬浮窗"
            Log.w(TAG, lastError.orEmpty())
            stopSelf()
            return START_NOT_STICKY
        }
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
        snapAnimator?.cancel()
        snapAnimator = null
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

    /** 返回是否真正进入前台；失败时调用方不得挂载 overlay。 */
    private fun promoteToForeground(): Boolean {
        val notification = buildNotification("DSH 悬浮窗启动中")
        return if (Build.VERSION.SDK_INT >= 34) {
            val typed = runCatching {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }.onFailure {
                lastError = it.message ?: it.javaClass.simpleName
                Log.w(TAG, "startForeground(specialUse) failed: ${it.message}")
            }.isSuccess
            if (typed) {
                true
            } else {
                @Suppress("DEPRECATION")
                runCatching { startForeground(NOTIFICATION_ID, notification) }
                    .onFailure { lastError = "fallback: ${it.message ?: it.javaClass.simpleName}" }
                    .isSuccess
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startForeground(NOTIFICATION_ID, notification) }
                .onFailure { lastError = it.message ?: it.javaClass.simpleName }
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

    /** 只从 WindowManager 移除视图，服务/轮询保持，切后台可毫秒级恢复。 */
    private fun detachWindow() {
        snapAnimator?.cancel()
        snapAnimator = null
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
                    // Logo 态必须不可聚焦：否则 overlay 抢走前台 App 的按键焦点，
                    // 系统 BACK 事件只会发给这个不会处理它的窗口，表现为「返回键被吞」。
                    // 展开面板时由 setExpanded() 临时清掉该 flag 来接管 BACK。
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT,
            )
            params.gravity = Gravity.TOP or Gravity.START
            params.x = 48
            params.y = 180
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
            // 仅在展开态（窗口可聚焦）收到 BACK；收起面板并把按键交还系统。
            // Logo 态窗口 NOT_FOCUSABLE，这里不会收到任何按键，BACK 直达前台 Activity。
            view.setOnKeyListener { _, keyCode, event ->
                if (keyCode == KeyEvent.KEYCODE_BACK &&
                    event.action == KeyEvent.ACTION_UP && !collapsed
                ) {
                    setExpanded(false)
                    true
                } else {
                    false
                }
            }
            // 展开态需要根布局可持有按键焦点；Logo 态窗口本身 NOT_FOCUSABLE，不影响系统。
            view.isFocusable = true
            view.isFocusableInTouchMode = true
            wm.addView(view, params)
            windowManager = wm
            windowView = view
            layoutParams = params
            windowAttached = true
            chatAdapter = FloatChatAdapter(
                this,
                view.findViewById<LinearLayout>(R.id.floatChatContainer),
                view.findViewById<ScrollView>(R.id.floatChatScroll),
            )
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
        // 与系统按键焦点共存：Logo 态窗口始终 NOT_FOCUSABLE（BACK/手势直接交给前台 App）；
        // 只有用户主动展开聊天面板时才临时可聚焦，用于接收 BACK 收起面板。
        if (expanded) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            view.findFocus()?.clearFocus()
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
        if (expanded) {
            // 窗口已切为可聚焦，让根布局拿到焦点，BACK 才能稳定分发到 OnKeyListener。
            view.requestFocus()
            refreshNow()
        }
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
        view.findViewById<TextView>(R.id.floatSessionTitle).setTextColor(theme.primary)
        val state = view.findViewById<TextView>(R.id.floatState)
        state.setTextColor(theme.secondary)
        state.background = round(theme.pillFill, 11f * density, theme.border, density)
        view.findViewById<TextView>(R.id.floatStatus).setTextColor(theme.tertiary)
        view.findViewById<View>(R.id.floatDivider).setBackgroundColor(theme.inputBorder)
        view.findViewById<TextView>(R.id.floatOpenApp).apply {
            setTextColor(theme.primary)
            background = pressablePill(theme, density)
        }
        chatAdapter?.applyTheme(theme)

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

    /** 把页面主对话的 DSH token 盖到输入框/按钮上，避免 Material 系统控件观感。 */
    private fun applyPageStyle(view: View) {
        val style = currentPageStyle() ?: return
        val density = resources.displayMetrics.density
        val radius = (currentTheme?.pillRadiusDp ?: 15f) * density
        parseColor(style.optString("sendBg"))?.let { fill ->
            val send = view.findViewById<TextView>(R.id.floatSend)
            send.background = round(fill, radius, currentTheme?.border ?: Color.LTGRAY, density)
            parseColor(style.optString("sendText"))?.let { send.setTextColor(it) }
        }
        parseColor(style.optString("primary"))?.let { view.findViewById<EditText>(R.id.floatInput).setTextColor(it) }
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
        view.findViewById<View>(R.id.floatOpenApp).setOnClickListener { bringAppToFront() }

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
                    // 取消上一次边缘吸附动画，避免动画与手指争抢 params.x。
                    snapAnimator?.cancel()
                    snapAnimator = null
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
                        // 与系统栏共存：拖动全程夹在屏幕内，避免窗口跑到屏幕外或盖住状态栏。
                        clampToScreen(params, screenBounds())
                        try { wm.updateViewLayout(windowView, params) }
                        catch (e: Exception) { Log.w(TAG, "updateViewLayout(drag) failed: ${e.message}") }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onClick() else snapToEdge()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (moved) snapToEdge()
                    true
                }
                else -> false
            }
        }
    }

    /** 松手后按 x 中点吸附到最近左右边缘（保留 12dp 边距），用短缓动动画平滑过去。 */
    private fun snapToEdge() {
        val view = windowView ?: return
        val params = layoutParams ?: return
        val wm = windowManager ?: return
        val bounds = screenBounds()
        val margin = dp(12)
        val w = if (params.width > 0) params.width else dp(LOGO_SIZE_DP)
        val leftX = margin
        val rightX = maxOf(margin, bounds.first - w - margin)
        val target = if (params.x <= (leftX + rightX) / 2) leftX else rightX
        // 展开态拖动后的落点成为新锚点：× / BACK 收起时回到吸附位置，而不是旧坐标。
        if (anchorX != null) {
            anchorX = target
            anchorY = params.y
        }
        snapAnimator?.cancel()
        if (target == params.x) return
        val from = params.x
        ValueAnimator.ofInt(from, target).apply {
            duration = SNAP_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val p = layoutParams ?: return@addUpdateListener
                p.x = anim.animatedValue as Int
                try { wm.updateViewLayout(view, p) }
                catch (e: Exception) { anim.cancel() }
                if (anim.animatedFraction >= 1f) snapAnimator = null
            }
            snapAnimator = this
            start()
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
        private const val HISTORY_FETCH_MS = 2_000L
        private const val THEME_REFRESH_MS = 30_000L
        private const val RPC_PORT = 3080
        private const val LOGO_SIZE_DP = 52
        private const val PANEL_WIDTH_DP = 300
        /** 松手吸附动画时长，足够平滑又不拖沓。 */
        private const val SNAP_DURATION_MS = 220L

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
        private const val PAGE_MESSAGES_TTL_MS = 8_000L
        private const val PENDING_PROMPT_TTL_MS = 120_000L

        /** 页面/Worker 会话的历史消息（{role,text} 数组），由注入脚本从 session.history 折叠。 */
        @Volatile private var pageMessages: JSONArray = JSONArray()
        @Volatile private var classicMessages: JSONArray = JSONArray()
        /** 页面主对话的真实 DSH 设计 token（computed style），用于悬浮窗统一风格。 */
        @Volatile private var pageStyle: JSONObject? = null

        /** 悬浮窗输入框排队的消息；由页面脚本经 floatwindow.pendingPrompt RPC 取走。 */
        private val pendingLock = Any()
        @Volatile private var pendingPrompt: JSONObject? = null

        /** preview 模式：Worker 持有真实会话，Kotlin 引擎看不到。 */
        private fun isPreviewMode(): Boolean = try {
            val ctx = appContext ?: return true
            ctx.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
                .getBoolean("use_preview_host", true)
        } catch (_: Exception) { true }

        /**
         * 页面经桥推送当前会话快照（含聊天消息）；只更新 companion 状态，不碰会话引擎。
         */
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

        private fun parseColor(value: String?): Int? = try {
            if (value.isNullOrBlank()) null else Color.parseColor(value)
        } catch (_: Exception) { null }

        @Volatile private var pageMessagesTs = 0L

        /** 当前快照是否新鲜（preview 且 3 秒内有页面推送）。 */
        private fun freshPageSession(): JSONObject? {
            val p = pageSession ?: return null
            val ts = p.optLong("ts", 0L)
            if (System.currentTimeMillis() - ts >= PAGE_SESSION_TTL_MS) return null
            return p
        }

        private fun freshPageMessages(): JSONArray? {
            if (System.currentTimeMillis() - pageMessagesTs >= PAGE_MESSAGES_TTL_MS) return null
            return pageMessages
        }

        /** 页面脚本轮询取走待发送消息；过期条目直接丢弃，不伪装成已发送。 */
        fun takePendingPrompt(): JSONObject? = synchronized(pendingLock) {
            val p = pendingPrompt ?: return@synchronized null
            if (System.currentTimeMillis() - p.optLong("ts", 0L) >= PENDING_PROMPT_TTL_MS) {
                pendingPrompt = null
                null
            } else {
                p
            }
        }

        fun ackPendingPrompt(id: String): Boolean = synchronized(pendingLock) {
            val p = pendingPrompt ?: return@synchronized false
            if (p.optString("id") != id) return@synchronized false
            pendingPrompt = null
            true
        }

        fun pendingPromptText(): String? = takePendingPrompt()?.optString("text")?.ifBlank { null }

        /**
         * 把 session.history 的 events 折叠成 {role,text,thinking?} 数组。
         * wire：`{events:[{event:{type,seq,data}}]}`；user/message 的文本在
         * data.content，assistant/message 的文本在 data.message.content。
         * 思维链不是独立事件，而是 assistant/message 的 content 中 type=reasoning
         * （或 thinking）的 block；单独折叠到 thinking 字段供悬浮窗展示。
         */
        private fun parseHistory(value: JSONObject): JSONArray {
            val out = JSONArray()
            val events = value.optJSONArray("events") ?: value.optJSONObject("value")?.optJSONArray("events") ?: return out
            for (i in 0 until events.length()) {
                val wrapper = events.optJSONObject(i) ?: continue
                val event = wrapper.optJSONObject("event") ?: wrapper
                val data = event.optJSONObject("data") ?: continue
                val role = when (event.optString("type")) {
                    "user/message" -> "user"
                    "assistant/message" -> "assistant"
                    else -> continue
                }
                val content = if (role == "user") data.optJSONArray("content")
                else data.optJSONObject("message")?.optJSONArray("content") ?: continue
                val answer = StringBuilder()
                val reasoning = StringBuilder()
                for (j in 0 until content.length()) {
                    val part = content.optJSONObject(j) ?: continue
                    val raw = part.optString("text").ifBlank { part.optString("content") }
                        .ifBlank { part.optString("thinking") }
                    if (raw.isBlank()) continue
                    when (part.optString("type")) {
                        "reasoning", "thinking", "redacted_thinking" -> reasoning.append(raw)
                        "text", "output_text", "" -> answer.append(raw)
                    }
                }
                val text = answer.toString().trim()
                val thinking = reasoning.toString().trim()
                if ((text.isNotBlank() && text != "null") ||
                    (thinking.isNotBlank() && thinking != "null")
                ) {
                    val item = JSONObject().put("role", role).put("text", text.take(1_200))
                    if (thinking.isNotBlank()) item.put("thinking", thinking.take(1_600))
                    out.put(item)
                }
                if (out.length() > 60) out.remove(0)
            }
            return out
        }

        /** 展开/恢复时立即请求一次轮询刷新，避免首帧闪旧标题。 */
        fun refreshNow() {
            instance?.pollHandler?.post(instance?.pollRunnable ?: return)
        }

        /**
         * 由 MainActivity 注入 WebView 执行器：后台时主动唤醒页面里的悬浮窗 pulse，
         * 避免 WebView 定时器被节流导致排队消息无人取走。
         */
        @Volatile private var pageWaker: ((String) -> Unit)? = null
        fun setPageWaker(waker: (String) -> Unit) { pageWaker = waker }

        private fun wakePage() {
            pageWaker?.invoke(
                "if(window.__DSH_FLOAT_PULSE__){try{window.__DSH_FLOAT_PULSE__()}catch(e){}}",
            )
        }

        /** 空态时把 DSHA 切回前台；只复用已有 open-app 入口，绝不新建会话。 */
        fun bringAppToFront() {
            val ctx = appContext ?: return
            val intent = ctx.packageManager.getLaunchIntentForPackage(ctx.packageName)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                ?: return
            runCatching { ctx.startActivity(intent) }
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
                // 页面脚本轮询取走悬浮窗输入框的消息（preview 模式必须走 Worker 会话）。
                "pendingprompt" -> {
                    val p = takePendingPrompt()
                    if (p == null) ok("pending" to false)
                    else ok("pending" to true, "id" to p.optString("id"),
                        "text" to p.optString("text"), "sessionId" to (p.optString("sessionId").ifBlank { null } ?: JSONObject.NULL))
                }
                "promptack" -> ok("acked" to ackPendingPrompt(args.optString("id")))
                else -> fail(
                    "UNSUPPORTED_OPERATION",
                    "不支持的悬浮窗操作：$op（支持 show/hide/status/progress/send/permission/pendingprompt/promptack）",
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

        fun onActivityPaused(activity: Activity? = null) {
            if (foregroundCount > 0) foregroundCount -= 1
            if (foregroundCount != 0 || userDisabled || permissionMissing) return
            // 旋转/配置变更会立刻 resumed 同一个 Activity；此时显示悬浮窗只会闪一下并
            // 与自己的界面抢焦点，直接跳过这一轮（count 已归零，下一次 resume 会再 +1）。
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
            if (isPreviewMode()) {
                // preview：Worker 会话与 Kotlin 引擎是两份存储，直接调用 session.prompt
                // 会写进错误会话。把消息排队，由页面脚本从 Worker 通道取走并提交。
                val id = UUID.randomUUID().toString()
                synchronized(pendingLock) {
                    pendingPrompt = JSONObject()
                        .put("id", id)
                        .put("text", text)
                        .put("sessionId", sid.orEmpty())
                        .put("ts", System.currentTimeMillis())
                }
                refreshNow()
                wakePage()
                return ok("sent" to true, "queued" to true,
                    "sessionId" to (sid ?: JSONObject.NULL), "text" to text)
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
