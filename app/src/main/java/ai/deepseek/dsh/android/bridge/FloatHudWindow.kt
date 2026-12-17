package ai.deepseek.dsh.android.bridge

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import ai.deepseek.dsh.android.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 悬浮窗窗口控制器（WebView HUD）。
 *
 * 形态（按需求重做）：
 * - 折叠态：只有一个圆形头像，异常/需要选择时右上角出现角标；
 * - 展开态：头像保持原位，**右侧**出现流式输出面板，**头像下方**出现输入框与发送按钮，
 *   AI 发来的选择/确认框同步显示在头像下方。
 *
 * 状态机（本次重做的核心）：
 * - [expanded] 是展开态的**唯一真源**，原生与页面都只从它派生；
 * - 页面就绪（[pageReady]）后才把状态推给页面，页面永远不反向决定原生状态；
 * - 历史 bug：detach/attach 重置了窗口尺寸却没有重置 collapsed 字段，
 *   页面 ready 时把这个过期状态回灌给 JS，导致 body 丢失 collapsed 类、
 *   启动器 display:none 变 0×0 —— 表现为「单击点不动 + 界面变成白方块」。
 *   现在 attach/detach 不再改动展开态，页面状态一律由原生单向下发。
 */
internal class FloatHudWindow(
    private val context: Context,
    private val host: Host,
) {
    interface Host {
        fun onWindowShapeChanged(expanded: Boolean)
        fun wakePage(expression: String)
        /** 悬浮窗里点了确认框的某个选项：转交页面去真正作答。 */
        fun respondToPrompt(id: String, index: Int)
        /** 回答区提交（多选/单选选项 + 自由文本）：转交页面去真正作答。 */
        fun answerInPrompt(id: String, labels: String, text: String)
    }

    companion object {
        private const val TAG = "DshFloatWindow"
        private const val POLL_INTERVAL_MS = 1_000L
        private const val STREAM_TICK_MS = 300L
        private const val HISTORY_FETCH_MS = 2_000L
        private const val WAKE_PAGE_MS = 3_000L
        /** 展开/繁忙时原生驱动页面增量推送的最小间隔。 */
        private const val STREAM_WAKE_MS = 250L

        /** 头像边长。 */
        private const val AVATAR_SIZE_DP = 48

        /**
         * 折叠态窗口边长：比头像大 12dp（左右各 6dp），给右上角角标留出空间
         * （窗口会裁剪越界内容，角标必须在窗口内）。
         */
        private const val COLLAPSED_SIZE_DP = 60

        /** 头像与右侧输出框之间的间距，必须与 float_hud.html 的 --gap 一致。 */
        private const val CAPSULE_GAP_DP = 8

        /** 输出框长度（横向），必须与 float_hud.html 的 --out-w 一致。 */
        private const val OUTPUT_WIDTH_DP = 216

        /** 展开态总宽 = 头像 + 间距 + 输出框。 */
        private const val PANEL_TOTAL_WIDTH_DP =
            AVATAR_SIZE_DP + CAPSULE_GAP_DP + OUTPUT_WIDTH_DP

        private const val PANEL_HEIGHT_DP = 110

        private const val SNAP_DURATION_MS = 220L
        private const val HUD_BASE_URL = "https://dsh-hud.local/"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rpcExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "DshHudRpc").apply { isDaemon = true }
    }

    private var windowManager: WindowManager? = null
    private var webView: WebView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    /** 展开态唯一真源。原生决定，页面只读。 */
    @Volatile var expanded = false
        private set

    /** 页面是否已就绪（收到 ready 回调）。未就绪时不下发状态。 */
    @Volatile private var pageReady = false

    /** 头像在屏幕上的位置（像素）；拖动只改它，窗口位置由它推导。 */
    private var avatarX = 0
    private var avatarY = 0

    /** 展开方向：right = 面板在头像右侧；left = 头像贴右缘、面板在左侧。 */
    @Volatile private var expandMode = "right"

    /**
     * 当前吸附在屏幕哪一侧（left/right）。
     *
     * 吸附判定必须以「从当前侧向内划过的距离」为准（超过 1/3 屏宽才换边），
     * 而不是一条固定在屏幕左侧 1/3 的线——旧实现从右侧往左拖必须拖到左 1/3 才生效，
     * 实际等同于「只做了左边」。
     */
    private var dockSide = "right"

    /** 页面上报的内容高度（CSS px）：窗口贴合内容，避免留下透明死区挡住壁纸点击。 */
    @Volatile private var dynamicHeightPx = 0

    private var snapAnimator: ValueAnimator? = null

    private var pendingTick: Runnable? = null
    @Volatile private var tickInFlight = false
    private var lastSnapshotJson: String? = null
    @Volatile private var lastHistoryFetchMs = 0L
    @Volatile private var lastWakeMs = 0L
    @Volatile private var lastStreamWakeMs = 0L
    @Volatile private var lastBusy = false

    @Volatile private var recentSentText: String? = null
    @Volatile private var recentSentUntilMs = 0L
    @Volatile private var classicMessages: JSONArray = JSONArray()
    @Volatile private var lastMessages: JSONArray = JSONArray()

    // ---------------------------------------------------------------- 窗口

    fun attach(): Boolean {
        return try {
        // 幂等：已挂载就直接复用，绝不重复 addView。
        // 历史 bug：windowAttached 从未被置 true，ensureAttached 每次都再 attach，
        // 叠出第二个 WebView（旧窗泄漏成幽灵窗口），status.visible 也恒为 false。
        if (webView != null && FloatWindowService.windowAttached) {
            applyWindowGeometry()
            return true
        }
        // 若有残留视图（异常路径），先清掉再建，保证同一时刻只有一个窗口。
        if (webView != null) detach()
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val view = WebView(context)
        // 初始尺寸直接用折叠尺寸（60dp）：角标需要空间，且避免 addView 后再改尺寸的竞态。
        val collapsedPx = dp(COLLAPSED_SIZE_DP)
        val insetPx = dp((COLLAPSED_SIZE_DP - AVATAR_SIZE_DP) / 2)
        val marginPx = dp(12)
        val bounds = screenBounds()
        val params = WindowManager.LayoutParams(
            collapsedPx, collapsedPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        )
        params.gravity = Gravity.TOP or Gravity.START
        // 默认停靠右侧、纵向约 1/3 处：平板横屏时更顺手，展开镜像到左侧。
        // 头像右缘距屏幕边 12dp，与 snapToEdge 的 rightX 口径一致。
        val avatarPx = dp(AVATAR_SIZE_DP)
        params.x = maxOf(marginPx, bounds.first - avatarPx - marginPx - insetPx)
        params.y = (bounds.second * 0.28f).toInt()
            .coerceIn(marginPx, maxOf(marginPx, bounds.second - collapsedPx - marginPx))
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
        avatarX = params.x + insetPx
        avatarY = params.y + insetPx
        dockSide = "right"
        configureWebView(view)
        wm.addView(view, params)
        windowManager = wm
        webView = view
        layoutParams = params
        FloatWindowService.windowAttached = true
        lastSnapshotJson = null
        pageReady = false
        // 推送即渲染：页面快照一到就立刻画（切回主线程），不等轮询 tick。
        FloatSessionState.setPageListener { mainHandler.post { renderFromPageState() } }
        // 关键：attach/detach 不再改动 expanded。前后台切换后展开态原样恢复，
        // 也不再出现「窗口尺寸与状态字段不一致」的历史 bug。
        applyWindowGeometry()
        FloatSessionState.emitEvent("attached", JSONObject().put("apiVersion", 1))
        scheduleTick(0)
        Log.i(TAG, "hud webview attached expanded=${expanded}")
        true
    } catch (e: Exception) {
        FloatSessionState.lastError = e.message ?: e.javaClass.simpleName
        Log.w(TAG, "hud addView failed: ${e.message}")
        false
        }
    }

    fun detach() {
        cancelSnap()
        FloatSessionState.setPageListener(null)
        pendingTick?.let { mainHandler.removeCallbacks(it) }
        pendingTick = null
        webView?.let { view ->
            try { view.animate().cancel() } catch (_: Exception) {}
            try { view.setOnKeyListener(null); view.removeJavascriptInterface("DSHHudBridge") } catch (_: Exception) {}
            try { windowManager?.removeViewImmediate(view) }
            catch (e: Exception) { Log.w(TAG, "hud detach failed: ${e.message}") }
            try { view.destroy() } catch (_: Exception) {}
        }
        webView = null
        layoutParams = null
        pageReady = false
        lastSnapshotJson = null
        FloatWindowService.windowAttached = false
        FloatSessionState.emitEvent("detached")
    }

    fun destroy() {
        detach()
        windowManager = null
        rpcExecutor.shutdownNow()
        expanded = false
    }

    @Suppress("SetJavaScriptEnabled")
    private fun configureWebView(view: WebView) {
        view.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = false
            databaseEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)
            mediaPlaybackRequiresUserGesture = true
            cacheMode = WebSettings.LOAD_NO_CACHE
            textZoom = 100
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
        }
        view.setBackgroundColor(Color.TRANSPARENT)
        view.overScrollMode = View.OVER_SCROLL_NEVER
        view.isVerticalScrollBarEnabled = false
        view.isHorizontalScrollBarEnabled = false
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = true
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString().orEmpty()
                if (url.startsWith(HUD_BASE_URL) || url.startsWith("data:") || url.startsWith("about:")) return null
                return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
            }
        }
        view.addJavascriptInterface(HudBridge(), "DSHHudBridge")
        view.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && expanded) {
                setExpanded(false)
                true
            } else {
                false
            }
        }
        val html = loadHudHtml()
        view.loadDataWithBaseURL(HUD_BASE_URL, html, "text/html", "utf-8", null)
    }

    private fun loadHudHtml(): String {
        val raw = context.assets.open("float_hud.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        return raw.replace("__APP_ICON__", appIconDataUri())
    }

    /** HUD 内展示的图标直接取 App 的 launcher icon（ic_launcher_round），以 PNG base64 内嵌。 */
    private fun appIconDataUri(): String {
        val res = context.resources
        val raw = BitmapFactory.decodeResource(res, R.mipmap.ic_launcher_round)
            ?: BitmapFactory.decodeResource(res, R.mipmap.ic_launcher)
        if (raw == null) return ""
        val maxSide = maxOf(raw.width, raw.height)
        val bitmap: Bitmap = if (maxSide > 192) {
            val scale = 192f / maxSide
            Bitmap.createScaledBitmap(
                raw,
                (raw.width * scale).toInt().coerceAtLeast(1),
                (raw.height * scale).toInt().coerceAtLeast(1),
                true,
            )
        } else raw
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        return "data:image/png;base64,$b64"
    }

    // ---------------------------------------------------------------- 展开态

    fun setExpanded(value: Boolean, updateNotification: Boolean = true) {
        if (expanded == value) {
            // 状态没变也要保证几何一致（例如刚 attach 完还没布局）。
            applyWindowGeometry()
            syncToPage()
            return
        }
        expanded = value
        FloatSessionState.emitEvent(if (value) "expanded" else "collapsed")
        applyWindowGeometry()
        syncToPage()
        if (updateNotification) host.onWindowShapeChanged(value)
        if (value) {
            animateIn()
            refreshNow()
        }
    }

    private fun animateIn() {
        val view = webView ?: return
        try {
            view.animate().cancel()
            view.alpha = 0f
            view.scaleX = 0.96f
            view.scaleY = 0.96f
            view.animate()
                .alpha(1f).scaleX(1f).scaleY(1f)
                .setDuration(180L)
                .setInterpolator(DecelerateInterpolator())
                .start()
        } catch (_: Exception) {}
    }

    /**
     * 几何计算：折叠 = 头像大小；展开 = 头像 + 右侧面板。
     * 头像的屏幕位置（avatarX/avatarY）是唯一位置真源，窗口矩形由它推导，
     * 因此展开/收起/拖动都不会让头像跑位。
     */
    private fun applyWindowGeometry() {
        val view = webView ?: return
        val params = layoutParams ?: return
        val bounds = screenBounds()
        val margin = dp(12)
        val avatar = dp(AVATAR_SIZE_DP)
        val collapsed = dp(COLLAPSED_SIZE_DP)
        // 折叠态头像相对窗口左上角的偏移（头像在 84dp 窗口里居中，左右各 6dp）。
        val collapsedInset = (collapsed - avatar) / 2

        if (expanded) {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
            val totalW = minOf(dp(PANEL_TOTAL_WIDTH_DP), bounds.first - margin * 2)
            val density = context.resources.displayMetrics.density
            val contentH = (dynamicHeightPx * density).toInt()
            val totalH = if (contentH > 0) {
                minOf(contentH, bounds.second - margin * 2)
            } else {
                minOf(dp(PANEL_HEIGHT_DP), bounds.second - margin * 2)
            }
            // 头像右边放不下整个面板时镜像：头像贴屏幕右缘，面板在头像左侧。
            val fitsRight = avatarX + totalW + margin <= bounds.first
            val newMode = if (fitsRight) "right" else "left"
            val modeChanged = newMode != expandMode
            expandMode = newMode
            params.width = totalW
            params.height = totalH
            // 头像在右缘模式位于窗口右上角、左缘模式位于左上角；
            // 窗口矩形严格贴合内容，窗口坐标由头像锚点反推，展开/收起头像不跳位。
            params.x = if (expandMode == "right") {
                avatarX
            } else {
                avatarX + avatar - totalW
            }
            params.y = avatarY
            // 拖动过程中跨过镜像边界时同步通知页面换列，否则头像会在窗口里换边。
            if (modeChanged && pageReady) syncToPage()
            try { view.requestFocus() } catch (_: Exception) {}
        } else {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            view.findFocus()?.clearFocus()
            hideKeyboard()
            params.width = collapsed
            params.height = collapsed
            params.x = avatarX - collapsedInset
            params.y = avatarY - collapsedInset
            expandMode = "right"
        }
        clampToScreen(params, bounds)
        try { windowManager?.updateViewLayout(view, params) }
        catch (e: Exception) { Log.w(TAG, "hud updateViewLayout failed: ${e.message}") }
    }

    /** 把当前状态单向下发给页面；页面未就绪时跳过（页面就绪后由 ready 回调补发）。 */
    private fun syncToPage() {
        if (!pageReady) return
        evaluateJs("window.__hudSetExpanded && window.__hudSetExpanded(${if (expanded) "true" else "false"}, ${JSONObject.quote(expandMode)})")
    }

    /** 供插件 API（floatwindow.answer / dshctl float answer）调用。 */
    fun answerPrompt(id: String, labels: String, text: String): Boolean {
        if (id.isBlank()) return false
        host.answerInPrompt(id, labels, text)
        return true
    }

    /** 供插件 API（floatwindow.toggle / dshctl float toggle）调用；窗口未挂载时返回 false。 */
    fun toggleExpanded(): Boolean {
        if (webView == null) return false
        setExpanded(!expanded)
        return true
    }

    /** 页面回传的真实作答结果：成功才清空输入，失败保留并提示。 */
    fun onAnswerAck(id: String, ok: Boolean) {
        mainHandler.post {
            val payload = JSONObject().put("id", id).put("ok", ok)
            evaluateJs("window.__hudOnAnswerResult && window.__hudOnAnswerResult(${payload})")
            if (!ok) {
                FloatSessionState.feedbackUntilMs = System.currentTimeMillis() + 4_000L
                FloatSessionState.lastStatus = "回答未提交：页面未找到对应确认卡"
            }
            refreshNow()
        }
    }

    private fun hideKeyboard() {
        val view = webView ?: return
        try {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {}
    }

    /** 当前屏幕宽高（像素，与屏幕当前旋转一致）。 */
    private fun screenBounds(): Pair<Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            try {
                val b = wm.currentWindowMetrics.bounds
                if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
            } catch (_: Throwable) {}
        }
        val dm = context.resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    /**
     * 窗口矩形收敛到屏幕内，然后**由窗口反推头像位置**。
     *
     * 之前这里直接把 avatarX 覆盖成窗口左边距，头像锚点与窗口矩形各算各的，
     * 结果每夹一次就漂移一点，拖动/展开/收起后图标会跑到别处。
     * 现在只有一个映射方向（头像 → 窗口），再从窗口反推回来，两者永远一致。
     */
    private fun clampToScreen(params: WindowManager.LayoutParams, bounds: Pair<Int, Int>) {
        val margin = dp(12)
        val w = if (params.width > 0) params.width else dp(COLLAPSED_SIZE_DP)
        val h = if (params.height > 0) params.height else dp(COLLAPSED_SIZE_DP)
        params.x = params.x.coerceIn(margin, maxOf(margin, bounds.first - w - margin))
        params.y = params.y.coerceIn(margin, maxOf(margin, bounds.second - h - margin))
        val avatar = dp(AVATAR_SIZE_DP)
        val collapsed = dp(COLLAPSED_SIZE_DP)
        avatarX = if (expanded) {
            if (expandMode == "right") params.x else params.x + w - avatar
        } else {
            params.x + (collapsed - avatar) / 2
        }
        avatarY = if (expanded) {
            params.y
        } else {
            params.y + (collapsed - avatar) / 2
        }
    }

    /**
     * 拖动结束：吸附到最近的左右边缘（保留该交互）。
     * 只改横向，纵向保持用户松手的位置。
     */
    private fun snapToEdge() {
        val bounds = screenBounds()
        val margin = dp(12)
        val avatar = dp(AVATAR_SIZE_DP)
        val leftX = margin
        val rightX = maxOf(margin, bounds.first - avatar - margin)
        // 吸附必须按「从当前停靠侧向内划过的距离」判定：超过 1/3 屏宽才换边。
        // 旧实现用固定在屏幕左侧 1/3 的一条线，从右侧往左拖必须拖到屏幕左 1/3
        // 才生效，等同于只做了左边吸附。
        val third = bounds.first / 3
        val fromLeft = dockSide == "left"
        val moved = if (fromLeft) avatarX - leftX else rightX - avatarX
        val switchSide = moved > third
        val target = when {
            fromLeft && switchSide -> rightX
            fromLeft -> leftX
            switchSide -> leftX
            else -> rightX
        }
        dockSide = if (target == leftX) "left" else "right"
        cancelSnap()
        if (target == avatarX) {
            applyWindowGeometry()
            return
        }
        val from = avatarX
        snapAnimator = ValueAnimator.ofInt(from, target).apply {
            duration = SNAP_DURATION_MS
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                avatarX = anim.animatedValue as Int
                applyWindowGeometry()
                if (anim.animatedFraction >= 1f) snapAnimator = null
            }
            start()
        }
    }

    private fun cancelSnap() {
        snapAnimator?.cancel()
        snapAnimator = null
    }

    // ---------------------------------------------------------------- HUD JS 桥

    inner class HudBridge {
        @JavascriptInterface
        fun ready() {
            mainHandler.post {
                pageReady = true
                // 页面就绪：用原生当前状态覆盖页面，绝不让页面的旧状态回灌原生。
                syncToPage()
                refreshNow()
            }
        }

        @JavascriptInterface
        fun expand() {
            mainHandler.post { setExpanded(true) }
        }

        @JavascriptInterface
        fun collapse() {
            mainHandler.post { setExpanded(false) }
        }

        @JavascriptInterface
        fun openApp() {
            mainHandler.post { FloatWindowService.bringAppToFront() }
        }

        @JavascriptInterface
        fun send(text: String?) {
            mainHandler.post { submitText(text) }
        }

        @JavascriptInterface
        fun respond(id: String?, index: Int) {
            mainHandler.post {
                if (id.isNullOrBlank()) return@post
                host.respondToPrompt(id, index)
            }
        }

        @JavascriptInterface
        fun requestRefresh() {
            refreshNow()
        }

        /**
         * 回答区提交：带选项（多选/单选）与自由文本。
         * 真正作答发生在 DSHA 页面里，结果由页面经 floatwindow.answerAck 如实回传，
         * 这里不再虚报成功（旧实现立即 __hudOnSendResult(ok:true) 会清空输入却丢回答）。
         */
        @JavascriptInterface
        fun answer(id: String?, labels: String?, text: String?) {
            mainHandler.post {
                if (id.isNullOrBlank()) return@post
                if (!FloatWindowService.isPageAvailable()) {
                    evaluateJs("window.__hudOnAnswerResult && window.__hudOnAnswerResult({ok:false,message:'页面未就绪，请回到 App 内作答'})")
                    return@post
                }
                host.answerInPrompt(id, labels ?: "", text ?: "")
            }
        }

        /** 页面上报内容高度：窗口贴合内容。 */
        @JavascriptInterface
        fun layoutHeight(height: Int) {
            mainHandler.post {
                if (height <= 0) return@post
                dynamicHeightPx = height
                applyWindowGeometry()
            }
        }

        @JavascriptInterface
        fun focusInput() {
            mainHandler.post {
                val view = webView ?: return@post
                view.requestFocus()
                try {
                    val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Exception) {}
            }
        }

        /** 拖动增量（CSS 像素）。 */
        @JavascriptInterface
        fun dragMove(dx: Double, dy: Double) {
            mainHandler.post {
                cancelSnap()
                val density = context.resources.displayMetrics.density
                avatarX += (dx * density).toInt()
                avatarY += (dy * density).toInt()
                applyWindowGeometry()
            }
        }

        @JavascriptInterface
        fun dragEnd() {
            mainHandler.post { snapToEdge() }
        }
    }

    private fun evaluateJs(script: String) {
        val view = webView ?: return
        try { view.evaluateJavascript(script, null) }
        catch (e: Exception) { Log.w(TAG, "evaluateJavascript failed: ${e.message}") }
    }

    // ---------------------------------------------------------------- 数据管线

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
            if (webView == null) return@Runnable
            runTick()
            scheduleTick(if (lastBusy || expanded) STREAM_TICK_MS else POLL_INTERVAL_MS)
        }
        pendingTick = tick
        mainHandler.postDelayed(tick, delayMs)
    }

    private fun runTick() {
        // 单线程执行器 + 在途守卫：上一拍 RPC 没回来就跳过本拍，
        // 否则 300ms 的 tick 会在慢 RPC 后面无限堆积，渲染越来越滞后。
        if (tickInFlight) return
        tickInFlight = true
        rpcExecutor.execute {
            try {
                val snapshot = fetchSnapshot()
                mainHandler.post { renderSnapshot(snapshot) }
            } finally {
                tickInFlight = false
            }
        }
    }

    /**
     * 推送即渲染（preview）：页面快照一到就用共享状态立刻画一帧，零 RPC、零等待。
     * 这是后台实时流式的主路径；轮询 tick 只负责进度/错误/状态行与经典模式历史。
     */
    private fun renderFromPageState() {
        if (webView == null || !pageReady) return
        if (!FloatSessionState.isPreviewMode(context)) return
        val p = FloatSessionState.lastKnownPageSession()
        val title = p?.optString("title").orEmpty()
        val busy = FloatSessionState.lastKnownRunning()
        val messages = FloatSessionState.lastKnownPageMessages()
        lastMessages = messages
        lastBusy = busy
        val now = System.currentTimeMillis()
        val notice = FloatSessionState.pluginNotice()
        renderSnapshot(
            Snapshot(
                title = title,
                busy = busy,
                messages = messages,
                optimistic = previewOptimistic(messages),
                statusLine = notice ?: if (now >= FloatSessionState.feedbackUntilMs) "进度已同步"
                else FloatSessionState.lastStatus,
                noticeActive = notice != null,
                style = FloatSessionState.currentPageStyle(),
                prompts = FloatSessionState.pagePrompts(),
                error = !FloatSessionState.lastError.isNullOrBlank(),
            ),
        )
    }

    /** 展开态乐观气泡：优先待发队列，其次刚发送但还没进历史的消息。只读不消费。 */
    private fun previewOptimistic(messages: JSONArray): String? {
        FloatSessionState.pendingPromptText()?.let { return it }
        val sent = recentSentText ?: return null
        return if (hasUserText(messages, sent) || System.currentTimeMillis() >= recentSentUntilMs) {
            recentSentText = null
            null
        } else {
            sent
        }
    }

    private fun fetchSnapshot(): Snapshot {
        val preview = FloatSessionState.isPreviewMode(context)
        // 兜底唤醒：主路径已是「页面事件驱动推送 + 推送即渲染」。
        // 仅当展开且页面推送静默超过 1.2s（页面被完全冻结等极端情况）才敲一次，
        // fire-and-forget，不再 sleep 抢读旧快照。
        if (preview && expanded) {
            val pageTs = FloatSessionState.lastKnownPageSession()?.optLong("ts", 0L) ?: 0L
            val nowMs = System.currentTimeMillis()
            if (nowMs - pageTs > 1_200L && nowMs - lastStreamWakeMs >= STREAM_WAKE_MS) {
                lastStreamWakeMs = nowMs
                host.wakePage(
                    "if(window.__DSH_FLOAT_STREAM__){try{window.__DSH_FLOAT_STREAM__()}catch(e){}}"
                )
            }
        }
        val (ok, value) = FloatHostRpc.call(context, "ui.progress.get", JSONObject())
        var title = ""
        var busy = false
        var progressError: String? = null
        if (ok) {
            value.optString("sessionId").ifBlank { null }?.let { FloatSessionState.lastSessionId = it }
            title = value.optString("title")
            busy = value.optBoolean("busy")
            if (preview) {
                // 用最近一次页面快照（含过期兜底），避免后台推送间歇时标题/繁忙态闪空。
                FloatSessionState.lastKnownPageSession()?.let { p ->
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
                append(" ·").append(title)
                append('\n')
                append(phaseLabel(phase)).append("：").append(detail)
            }
            if (System.currentTimeMillis() >= FloatSessionState.feedbackUntilMs) {
                FloatSessionState.lastStatus = "进度已同步"
            }
        } else {
            progressError = value.optString("error", "未知错误")
            FloatSessionState.lastProgress = "进度读取失败：$progressError"
            // preview 的会话在 Worker 里，Kotlin 引擎进度不可用不算 HUD 异常。
            if (!preview) FloatSessionState.lastStatus = "连接宿主失败：$progressError"
        }

        var messages = lastMessages
        if (preview) {
            messages = FloatSessionState.lastKnownPageMessages()
        } else if (!progressError.isNullOrBlank() ||
            System.currentTimeMillis() - lastHistoryFetchMs < HISTORY_FETCH_MS
        ) {
            // 缓存节流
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

        val optimistic = if (preview) previewOptimistic(messages) else null

        // 折叠态定期敲页面取走待发消息（通知回复/悬浮窗输入），后台节流时页面自身轮询会停。
        if (!expanded && preview && System.currentTimeMillis() - lastWakeMs >= WAKE_PAGE_MS) {
            lastWakeMs = System.currentTimeMillis()
            host.wakePage("if(window.__DSH_FLOAT_PULSE__){try{window.__DSH_FLOAT_PULSE__()}catch(e){}}")
        }

        val now = System.currentTimeMillis()
        val notice = FloatSessionState.pluginNotice()
        val style = if (preview) FloatSessionState.currentPageStyle() else null
        val prompts = FloatSessionState.pagePrompts()
        val lastError = FloatSessionState.lastError
        val errorActive = !lastError.isNullOrBlank() ||
            (!preview && !progressError.isNullOrBlank())
        return Snapshot(
            title = title,
            busy = busy,
            messages = messages,
            optimistic = optimistic,
            statusLine = notice ?: if (now >= FloatSessionState.feedbackUntilMs) "进度已同步"
            else FloatSessionState.lastStatus,
            noticeActive = notice != null,
            style = style,
            prompts = prompts,
            error = errorActive,
        )
    }

    private data class Snapshot(
        val title: String,
        val busy: Boolean,
        val messages: JSONArray,
        val optimistic: String?,
        val statusLine: String,
        val noticeActive: Boolean,
        val style: JSONObject?,
        val prompts: JSONArray,
        val error: Boolean,
    )

    private fun renderSnapshot(snapshot: Snapshot) {
        val obj = JSONObject()
            .put("title", snapshot.title.ifBlank { "未选择会话" })
            .put("busy", snapshot.busy)
            .put("messages", snapshot.messages)
            .put("optimistic", snapshot.optimistic ?: JSONObject.NULL)
            .put("statusLine", snapshot.statusLine)
            .put("noticeActive", snapshot.noticeActive)
            .put("style", snapshot.style ?: JSONObject.NULL)
            .put("prompts", snapshot.prompts)
            .put("error", snapshot.error)
            .put("expanded", expanded)
        val json = obj.toString()
        if (json == lastSnapshotJson) return
        lastSnapshotJson = json
        evaluateJs("window.__hudApply && window.__hudApply(JSON.parse(${JSONObject.quote(json)}))")
    }

    // ---------------------------------------------------------------- 发送

    private fun submitText(raw: String?) {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) {
            FloatSessionState.feedbackUntilMs = System.currentTimeMillis() + 3_000L
            FloatSessionState.lastStatus = "请输入要发送的内容"
            refreshNow()
            evaluateJs("window.__hudOnSendResult && window.__hudOnSendResult({ok:false,message:'请输入要发送的内容'})")
            return
        }
        FloatSessionState.feedbackUntilMs = System.currentTimeMillis() + 10_000L
        FloatSessionState.lastStatus = "发送中…"
        refreshNow()
        rpcExecutor.execute {
            val result = FloatWindowService.send(context, JSONObject().put("text", text))
            val ok = result.optBoolean("ok")
            val errMsg = result.optJSONObject("error")?.optString("message", "未知错误") ?: "未知错误"
            val message = if (ok) "已发送：$text" else "发送失败：$errMsg"
            FloatSessionState.feedbackUntilMs = System.currentTimeMillis() + 4_000L
            FloatSessionState.lastStatus = message
            mainHandler.post {
                if (ok) {
                    recentSentText = text
                    recentSentUntilMs = System.currentTimeMillis() + 6_000L
                }
                val payload = JSONObject().put("ok", ok).put("message", message)
                    .apply { if (!ok) put("error", errMsg) }
                evaluateJs("window.__hudOnSendResult && window.__hudOnSendResult(${payload})")
                refreshNow()
            }
        }
    }

    // ---------------------------------------------------------------- 工具

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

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
                val item = JSONObject().put("role", role).put("text", text)
                if (thinking.isNotBlank()) item.put("thinking", thinking)
                out.put(item)
            }
            if (out.length() > 60) out.remove(0)
        }
        return out
    }
}
