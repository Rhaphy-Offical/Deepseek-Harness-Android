package ai.deepseek.dsh.android.bridge

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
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
import ai.deepseek.dsh.android.R
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 悬浮窗的窗口与数据控制器（从 FloatWindowService 拆出的机制核心）。
 *
 * 职责：
 * - 窗口生命周期：attach/detach、折叠 Logo / 展开面板、拖动与边缘吸附、BACK 收起；
 * - 数据管线：单链轮询（UI 进度 + preview 页面快照 + classic 会话历史），
 *   线程模型 = 主线程只做 UI，RPC 全部走单线程执行器；
 * - 发送：preview 排队给页面脚本提交，classic 直接 session.prompt。
 *
 * 明确不做：前台服务/通知（归 Service）、RPC 契约（归 companion facade）、
 * 会话文件写入（悬浮窗永不绕过会话引擎）。
 */
internal class FloatOverlayController(
    private val context: Context,
    private val host: Host,
) {

    /** 宿主回调：服务通知文案与页面唤醒执行器由 Service 注入。 */
    interface Host {
        fun onWindowShapeChanged(expanded: Boolean)
        fun wakePage(expression: String)
    }

    companion object {
        private const val TAG = "DshFloatWindow"
        private const val POLL_INTERVAL_MS = 1_000L

        /** 繁忙（流式生成中）的轮询间隔：页面 450ms 快循环推送，原生跟随渲染。 */
        private const val STREAM_TICK_MS = 500L
        private const val HISTORY_FETCH_MS = 2_000L
        private const val THEME_REFRESH_MS = 30_000L
        private const val WAKE_PAGE_MS = 3_000L
        private const val LOGO_SIZE_DP = 52
        private const val PANEL_WIDTH_DP = 300
        private const val SNAP_DURATION_MS = 220L
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rpcExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DshFloatRpc").apply { isDaemon = true }
    }

    private var windowManager: WindowManager? = null
    private var windowView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var chatAdapter: FloatChatAdapter? = null
    private var currentTheme: FloatTheme? = null

    /** 折叠态只显示 Logo；展开后才显示面板。 */
    var collapsed = true
        private set

    /** 展开前面板的锚点（像素）；收起时恢复，避免每次展开都滑到固定位置。 */
    private var anchorX: Int? = null
    private var anchorY: Int? = null

    /** 拖动松手后的边缘吸附动画；再次按下或窗口 detach 时取消。 */
    private var snapAnimator: ValueAnimator? = null

    // ---- 轮询：单链调度（pendingTick 防止 refreshNow 叠加出并行轮询链） ----
    private var pendingTick: Runnable? = null
    @Volatile private var lastHistoryFetchMs = 0L
    @Volatile private var lastThemeCheckMs = 0L
    @Volatile private var lastWakeMs = 0L

    /** 最近一次快照的繁忙态：决定下一拍走流式快轮询还是空闲慢轮询。 */
    @Volatile private var lastBusy = false

    /** 刚从悬浮窗发出的消息：保留为乐观气泡直到它真正出现在会话里，
     *  消除「已发送 → ack 清队列 → 页面推送尚无该条」之间的气泡闪烁。 */
    @Volatile private var recentSentText: String? = null
    @Volatile private var recentSentUntilMs = 0L

    /** 最近一次渲染的消息（页面推送停更时兜底，不清空对话）。 */
    @Volatile private var classicMessages: JSONArray = JSONArray()
    @Volatile private var lastMessages: JSONArray = JSONArray()

    // ---------------------------------------------------------------- 窗口

    fun attach(): Boolean = try {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = LayoutInflater.from(context).inflate(R.layout.float_window, null)
        val params = WindowManager.LayoutParams(
            dp(LOGO_SIZE_DP), WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                // Logo 态必须不可聚焦：否则 overlay 抢走前台 App 的按键焦点，
                // 系统 BACK 只会发给这个不处理它的窗口，表现为「返回键被吞」。
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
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
        FloatWindowService.windowAttached = true

        chatAdapter = FloatChatAdapter(
            context,
            view.findViewById(R.id.floatChatContainer),
            view.findViewById(R.id.floatChatScroll),
        )
        bindBackKey(view)
        val localTheme = FloatThemeResolver.local(context)
        applyTheme(view, localTheme)
        bindControls(view)
        setExpanded(false, updateNotification = false)
        scheduleTick(0)
        Log.i(TAG, "window attached")
        true
    } catch (e: Exception) {
        FloatSessionState.lastError = e.message ?: e.javaClass.simpleName
        Log.w(TAG, "addView failed: ${e.message}")
        false
    }

    /** 只从 WindowManager 移除视图；服务与轮询保活，切后台毫秒级恢复。 */
    fun detach() {
        cancelSnap()
        windowView?.let { view ->
            try { windowManager?.removeViewImmediate(view) }
            catch (e: Exception) { Log.w(TAG, "detach removeView failed: ${e.message}") }
        }
        windowView = null
        layoutParams = null
        chatAdapter = null
        FloatWindowService.windowAttached = false
    }

    fun destroy() {
        detach()
        windowManager = null
        rpcExecutor.shutdownNow()
        collapsed = true
    }

    /** 展开态（窗口可聚焦）接收 BACK 收起面板；Logo 态收不到任何按键。 */
    private fun bindBackKey(view: View) {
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
        view.isFocusable = true
        view.isFocusableInTouchMode = true
    }

    /** 卡片形态：折叠 52dp 图标 / 展开面板；无全屏模糊，按屏幕方向自适应。 */
    fun setExpanded(expanded: Boolean, updateNotification: Boolean = true) {
        collapsed = !expanded
        val view = windowView ?: return
        val params = layoutParams ?: return
        view.findViewById<View>(R.id.floatLogo).visibility = if (expanded) View.GONE else View.VISIBLE
        view.findViewById<View>(R.id.floatPanel).visibility = if (expanded) View.VISIBLE else View.GONE
        // 与系统按键焦点共存：Logo 态始终 NOT_FOCUSABLE（BACK/手势直达前台 App）；
        // 展开态临时可聚焦用于接收 BACK。
        if (expanded) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            view.findFocus()?.clearFocus()
        }
        val bounds = screenBounds()
        val margin = dp(12)
        val maxW = bounds.first - margin * 2
        val maxH = bounds.second - margin * 2
        if (expanded) {
            if (anchorX == null) {
                anchorX = params.x
                anchorY = params.y
            }
            params.width = minOf(dp(PANEL_WIDTH_DP), maxW)
        } else {
            params.width = dp(LOGO_SIZE_DP)
            anchorX?.let { x ->
                params.x = x
                anchorY?.let { params.y = it }
            }
            anchorX = null
            anchorY = null
        }
        // EXACTLY 宽 / UNSPECIFIED 高测量，避免 0 高度导致错位。
        val widthSpec = View.MeasureSpec.makeMeasureSpec(params.width, View.MeasureSpec.EXACTLY)
        val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(widthSpec, heightSpec)
        val measuredH = view.measuredHeight.coerceAtMost(maxH).coerceAtLeast(dp(LOGO_SIZE_DP))
        params.height = if (expanded) measuredH else dp(LOGO_SIZE_DP)
        clampToScreen(params, bounds)
        try { windowManager?.updateViewLayout(view, params) }
        catch (e: Exception) { Log.w(TAG, "updateViewLayout(shape) failed: ${e.message}") }
        if (updateNotification) host.onWindowShapeChanged(expanded)
        if (expanded) {
            view.requestFocus()
            refreshNow()
        }
    }

    /** 当前屏幕宽高（像素，与 LayoutParams.x/y/width 同单位）。 */
    private fun screenBounds(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val metrics = android.util.DisplayMetrics()
        @Suppress("DEPRECATION")
        wm?.defaultDisplay?.getMetrics(metrics)
        val w = if (metrics.widthPixels > 0) metrics.widthPixels else context.resources.displayMetrics.widthPixels
        val h = if (metrics.heightPixels > 0) metrics.heightPixels else context.resources.displayMetrics.heightPixels
        return w to h
    }

    private fun clampToScreen(params: WindowManager.LayoutParams, bounds: Pair<Int, Int>) {
        val margin = dp(12)
        val w = if (params.width > 0) params.width else dp(LOGO_SIZE_DP)
        val h = if (params.height > 0) params.height else dp(LOGO_SIZE_DP)
        params.x = params.x.coerceIn(margin, maxOf(margin, bounds.first - w - margin))
        params.y = params.y.coerceIn(margin, maxOf(margin, bounds.second - h - margin))
    }

    // ---------------------------------------------------------------- 手势

    private fun bindControls(view: View) {
        val input = view.findViewById<EditText>(R.id.floatInput)
        val wm = windowManager ?: return
        val params = layoutParams ?: return

        // 拖动与点击共用一套手势：移动不触发展开/收起，轻点才切换。
        attachDrag(view.findViewById(R.id.floatLogo), wm, params) { setExpanded(true) }
        view.findViewById<View>(R.id.floatLogo).setOnClickListener { if (collapsed) setExpanded(true) }
        attachDrag(view.findViewById(R.id.floatDragHandle), wm, params) { setExpanded(false) }
        view.findViewById<View>(R.id.floatClose).setOnClickListener { setExpanded(false) }
        view.findViewById<View>(R.id.floatOpenApp).setOnClickListener { FloatWindowService.bringAppToFront() }
        view.findViewById<View>(R.id.floatSend).setOnClickListener { submitInput(input) }
    }

    private fun attachDrag(handle: View, wm: WindowManager, params: WindowManager.LayoutParams, onClick: () -> Unit) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    cancelSnap()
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
                        clampToScreen(params, screenBounds())
                        windowView?.let { v ->
                            try { wm.updateViewLayout(v, params) }
                            catch (e: Exception) { Log.w(TAG, "updateViewLayout(drag) failed: ${e.message}") }
                        }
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

    /** 松手后按 x 中点吸附到最近左右边缘（12dp 边距），短缓动动画平滑过去。 */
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
        // 展开态拖动后的落点成为新锚点：× / BACK 收起时回到吸附位置。
        if (anchorX != null) {
            anchorX = target
            anchorY = params.y
        }
        cancelSnap()
        if (target == params.x) return
        val from = params.x
        snapAnimator = ValueAnimator.ofInt(from, target).apply {
            duration = SNAP_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                val p = layoutParams ?: return@addUpdateListener
                p.x = anim.animatedValue as Int
                try { wm.updateViewLayout(view, p) }
                catch (e: Exception) { anim.cancel() }
                if (anim.animatedFraction >= 1f) snapAnimator = null
            }
            start()
        }
    }

    private fun cancelSnap() {
        snapAnimator?.cancel()
        snapAnimator = null
    }

    // ---------------------------------------------------------------- 主题

    /** 把 DSH CSS token 映射成原生形状/颜色；半透明底色配合玻璃观感。 */
    private fun applyTheme(view: View, theme: FloatTheme) {
        currentTheme = theme
        val density = context.resources.displayMetrics.density
        val logo = view.findViewById<View>(R.id.floatLogo)
        logo.background = round(theme.panelGlass, 26f * density, theme.border, density)
        logo.outlineProvider = ViewOutlineProvider.BACKGROUND
        logo.elevation = theme.elevationDp * density

        val panel = view.findViewById<View>(R.id.floatPanel)
        panel.background = round(theme.panelGlass, theme.panelRadiusDp * density, theme.border, density)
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

    /** 把页面主对话的 DSH token 盖到输入框/发送按钮上，避免系统控件观感。 */
    private fun applyPageStyle(view: View) {
        val style = FloatSessionState.currentPageStyle() ?: return
        val density = context.resources.displayMetrics.density
        val radius = (currentTheme?.pillRadiusDp ?: 15f) * density
        fun colorOf(key: String): Int? = try {
            style.optString(key).takeIf { it.isNotBlank() }?.let { Color.parseColor(it) }
        } catch (_: Exception) { null }
        colorOf("sendBg")?.let { fill ->
            val send = view.findViewById<TextView>(R.id.floatSend)
            send.background = round(fill, radius, currentTheme?.border ?: Color.LTGRAY, density)
            colorOf("sendText")?.let { send.setTextColor(it) }
        }
        colorOf("primary")?.let { view.findViewById<EditText>(R.id.floatInput).setTextColor(it) }
    }

    /** 异步读取页面真实主题偏好；首帧用本地解析值，避免主线程等待与闪烁。 */
    private fun refreshThemeAsync(view: View) {
        rpcExecutor.execute {
            val (ok, value) = FloatHostRpc.call(context, "settings.describe", JSONObject())
            val theme = if (ok) {
                FloatThemeResolver.fromSettingsDescribe(value, context) ?: FloatThemeResolver.local(context)
            } else {
                FloatThemeResolver.local(context)
            }
            mainHandler.post {
                windowView?.let { applyTheme(it, theme) }
            }
        }
    }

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

    // ---------------------------------------------------------------- 数据管线

    /**
     * 立即触发一次轮询；仍是单链——把已排队的 tick 摘下来提前执行，不新增并行链。
     * 旧实现里 refreshNow 直接 post 自重排的 Runnable，每展开/发送一次就多一条
     * 并行轮询链，RPC 风暴导致状态行闪烁、消息重复渲染——这里从机制上消除。
     */
    fun refreshNow() {
        val scheduled = pendingTick
        if (scheduled == null) {
            scheduleTick(0)
            return
        }
        mainHandler.removeCallbacks(scheduled)
        mainHandler.post(scheduled)
    }

    private fun scheduleTick(delayMs: Long) {
        if (pendingTick != null) return
        val tick = Runnable {
            pendingTick = null
            if (windowView == null) return@Runnable
            runTick()
            // 前台时窗口已被 detach，windowView==null 让链路下一拍自然停止；
            // 重新 attach 时由 scheduleTick(0) 重启。
            // 繁忙（流式生成中）提速到 500ms，让 450ms 的页面快推送即时上屏。
            scheduleTick(if (lastBusy) STREAM_TICK_MS else POLL_INTERVAL_MS)
        }
        pendingTick = tick
        mainHandler.postDelayed(tick, delayMs)
    }

    private fun runTick() {
        rpcExecutor.execute {
            val snapshot = fetchSnapshot()
            mainHandler.post { renderSnapshot(snapshot) }
        }
    }

    /** 后台线程：拉取进度 + 会话消息，产出渲染快照。 */
    private fun fetchSnapshot(): Snapshot {
        val preview = FloatSessionState.isPreviewMode(context)
        val (ok, value) = FloatHostRpc.call(context, "ui.progress.get", JSONObject())
        var title = ""
        var busy = false
        var progressError: String? = null
        if (ok) {
            value.optString("sessionId").ifBlank { null }?.let { FloatSessionState.lastSessionId = it }
            title = value.optString("title")
            busy = value.optBoolean("busy")
            if (preview) {
                // preview 下 Worker 会话与 Kotlin 引擎是两份存储；页面推送的当前
                // 会话快照优先，悬浮窗才显示用户实际在用的最新会话。
                FloatSessionState.freshPageSession()?.let { p ->
                    p.optString("sessionId").ifBlank { null }?.let { sid ->
                        FloatSessionState.lastSessionId = sid
                        title = p.optString("title").ifBlank { title }
                        busy = p.optBoolean("running", busy)
                    }
                }
            }
            val phase = value.optString("phase")
            val detail = value.optString("detail")
            FloatSessionState.lastProgress = buildString {
                append(if (busy) "● 繁忙" else "○ 空闲")
                append(" · ").append(title)
                append('\n')
                append(phaseLabel(phase)).append("：").append(detail)
            }
            if (System.currentTimeMillis() >= FloatSessionState.feedbackUntilMs) {
                FloatSessionState.lastStatus = "进度已同步"
            }
        } else {
            progressError = value.optString("error", "未知错误")
            FloatSessionState.lastProgress = "进度读取失败：$progressError"
            FloatSessionState.lastStatus = "连接宿主失败：$progressError"
        }

        // 消息：preview 走页面推送（停更时用缓存兜底）；classic 走本机 session.history。
        var messages = lastMessages
        if (preview) {
            messages = FloatSessionState.freshPageMessages() ?: FloatSessionState.lastKnownPageMessages()
        } else if (!progressError.isNullOrBlank() ||
            System.currentTimeMillis() - lastHistoryFetchMs < HISTORY_FETCH_MS
        ) {
            // 进程内缓存，节流到 HISTORY_FETCH_MS。
        } else {
            val sid = FloatSessionState.lastSessionId
            if (!sid.isNullOrBlank()) {
                lastHistoryFetchMs = System.currentTimeMillis()
                val (hOk, hValue) = FloatHostRpc.call(context, "session.history", JSONObject().put("sessionId", sid))
                if (hOk) classicMessages = parseHistory(hValue)
            }
            messages = classicMessages
        }
        lastMessages = messages
        lastBusy = busy

        var optimistic = if (preview) FloatSessionState.pendingPromptText() else null
        if (preview && optimistic == null) {
            // 队列已空但消息还没出现在会话推送里：用刚发送的文本顶住气泡，
            // 直到页面推送真正包含它（或保鲜期到）才放手。
            val sent = recentSentText
            if (sent != null) {
                if (hasUserText(messages, sent) || System.currentTimeMillis() >= recentSentUntilMs) {
                    recentSentText = null
                } else {
                    optimistic = sent
                }
            }
        }

        // 后台 WebView 的定时器会被节流；展开面板时由原生主动唤醒页面脚本。
        if (!collapsed && preview && System.currentTimeMillis() - lastWakeMs >= WAKE_PAGE_MS) {
            lastWakeMs = System.currentTimeMillis()
            host.wakePage("if(window.__DSH_FLOAT_PULSE__){try{window.__DSH_FLOAT_PULSE__()}catch(e){}}")
        }

        val now = System.currentTimeMillis()
        val themeStale = now - lastThemeCheckMs >= THEME_REFRESH_MS
        if (themeStale) lastThemeCheckMs = now

        return Snapshot(
            title = title,
            busy = busy,
            messages = messages,
            optimistic = optimistic,
            statusLine = if (now >= FloatSessionState.feedbackUntilMs) "进度已同步"
            else FloatSessionState.lastStatus,
        )
    }

    private data class Snapshot(
        val title: String,
        val busy: Boolean,
        val messages: JSONArray,
        val optimistic: String?,
        val statusLine: String,
    )

    /** 主线程：渲染快照；窗口已 detach 时直接丢弃。 */
    private fun renderSnapshot(snapshot: Snapshot) {
        val view = windowView ?: return
        view.findViewById<TextView>(R.id.floatSessionTitle).text = snapshot.title.ifBlank { "当前会话" }
        view.findViewById<TextView>(R.id.floatState).text = if (snapshot.busy) "繁忙" else "空闲"
        view.findViewById<TextView>(R.id.floatStatus).text = snapshot.statusLine
        view.findViewById<View>(R.id.floatOpenApp).visibility =
            if (snapshot.messages.length() == 0 && snapshot.optimistic.isNullOrBlank()) View.VISIBLE else View.GONE
        chatAdapter?.setStyle(FloatSessionState.currentPageStyle())
        applyPageStyle(view)
        chatAdapter?.render(snapshot.messages, snapshot.optimistic)
    }

    // ---------------------------------------------------------------- 发送

    private fun submitInput(input: EditText) {
        val text = input.text?.toString()?.trim().orEmpty()
        val statusView = windowView?.findViewById<TextView>(R.id.floatStatus) ?: return
        if (text.isEmpty()) {
            FloatSessionState.feedbackUntilMs = System.currentTimeMillis() + 3_000L
            FloatSessionState.lastStatus = "请输入要发送的内容"
            statusView.setTextColor(currentTheme?.error ?: Color.parseColor("#B3261E"))
            statusView.text = FloatSessionState.lastStatus
            return
        }
        FloatSessionState.feedbackUntilMs = System.currentTimeMillis() + 10_000L
        FloatSessionState.lastStatus = "发送中…"
        statusView.setTextColor(currentTheme?.secondary ?: Color.GRAY)
        statusView.text = FloatSessionState.lastStatus
        rpcExecutor.execute {
            val result = FloatWindowService.send(context, JSONObject().put("text", text))
            val ok = result.optBoolean("ok")
            val message = if (ok) "已发送：$text"
            else "发送失败：${result.optJSONObject("error")?.optString("message", "未知错误")}"
            FloatSessionState.feedbackUntilMs = System.currentTimeMillis() + 4_000L
            FloatSessionState.lastStatus = message
            mainHandler.post {
                statusView.text = message
                statusView.setTextColor(
                    if (ok) currentTheme?.secondary ?: Color.GRAY
                    else currentTheme?.error ?: Color.parseColor("#B3261E"),
                )
                if (ok) {
                    // 页面回执成功前的空窗期由 fetchSnapshot 的乐观桥接顶住。
                    recentSentText = text
                    recentSentUntilMs = System.currentTimeMillis() + 6_000L
                    input.text?.clear()
                }
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    /** 会话里是否已有这条用户消息（乐观桥接的退出条件）。 */
    private fun hasUserText(messages: JSONArray, text: String): Boolean {
        for (i in 0 until messages.length()) {
            val o = messages.optJSONObject(i) ?: continue
            if (o.optString("role") == "user" && o.optString("text") == text) return true
        }
        return false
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

    /**
     * 把 session.history 的 events 折叠成 {role,text,thinking} 数组。
     * wire：`{events:[{event:{type,seq,data}}]}`；user/message 的文本在
     * data.content，assistant/message 的文本在 data.message.content。
     * 思维链是 assistant/message content 中 type=reasoning（或 thinking）的
     * block，单独折叠到 thinking 字段供悬浮窗展示。
     */
    private fun parseHistory(value: JSONObject): JSONArray {
        val out = JSONArray()
        val events = value.optJSONArray("events")
            ?: value.optJSONObject("value")?.optJSONArray("events")
            ?: return out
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
            if ((text.isNotBlank() && text != "null") || (thinking.isNotBlank() && thinking != "null")) {
                val item = JSONObject().put("role", role).put("text", text.take(1_200))
                if (thinking.isNotBlank()) item.put("thinking", thinking.take(1_600))
                out.put(item)
            }
            if (out.length() > 60) out.remove(0)
        }
        return out
    }
}
