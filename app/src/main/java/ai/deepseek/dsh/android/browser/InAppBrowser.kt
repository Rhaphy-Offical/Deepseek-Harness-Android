package ai.deepseek.dsh.android.browser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * 设备内建浏览器：一个不加入当前视图树的后台 WebView，供 AI 读取网页文本/DOM 与截图。
 *
 * 约束：
 * - WebView 只在主线程创建和操作；页面加载有超时与错误回调，失败一律回结构化错误。
 * - 不调用 `addJavascriptInterface`，也不注入任何 token/凭据；只接受 http/https。
 * - 不 attach 到当前 Activity 的视图树，不抢焦点、不改布局，因此不打断用户会话。
 * - 未 attach 的 View 不会自行 measure/layout，截图前必须显式 measure + layout。
 */
class InAppBrowser(
    private val context: Context,
    /** 截图优先写入的 SAF 工作区；返回 null 时退到应用私有目录并明确标注 inWorkspace=false。 */
    private val workspaceDir: () -> File?,
    /** 完全权限时放宽 URL 白名单；由持有 ApprovalPolicy 的宿主注入。 */
    private val fullAccess: () -> Boolean = { false },
) {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { Thread(it, "dsh-browser-io") }

    @Volatile private var web: WebView? = null
    @Volatile private var hasPage = false
    @Volatile private var currentTitle = ""
    /**
     * 主线程更新的状态快照。status() 会在 RPC/JS 桥线程被调用，直接读 WebView.url
     * 会抛「A WebView method was called on thread ...」，把「浏览器可用」误报成失败。
     * 这里只暴露普通字段，读侧无需碰 WebView 对象。
     */
    @Volatile private var webViewCreated = false
    @Volatile private var currentUrl: String? = null

    private val loadGuard = AtomicBoolean(false)
    private var pendingTimeout: Runnable? = null
    private var pendingCallback: ((JSONObject) -> Unit)? = null

    /** 操作分发：桥接层与引擎工具共用同一入口。所有回调都在主线程发出。 */
    fun call(op: String, args: JSONObject, cb: (JSONObject) -> Unit) {
        when (op) {
            "open" -> open(
                args.optString("url"),
                args.optLong("timeoutMs", DEFAULT_TIMEOUT_MS),
                cb,
            )
            "dom" -> dom(cb)
            "screenshot" -> screenshot(args.optString("name").ifBlank { null }, cb)
            "click" -> click(
                args.optString("text").ifBlank { null },
                args.optInt("index", -1),
                cb,
            )
            "status" -> cb(status())
            "close" -> { close(); cb(BrowserResult.ok("closed" to true)) }
            else -> cb(BrowserResult.fail("UNKNOWN_OP", "未知浏览器操作：$op"))
        }
    }

    /**
     * 引擎工具的同步入口（与 screenOps 同形）。调用方必须在后台线程；
     * WebView 工作被投递到主线程执行，这里只等待结果，不在主线程阻塞。
     */
    fun callSync(op: String, args: JSONObject): String {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return BrowserResult.fail("MAIN_THREAD", "浏览器工具不可在主线程同步调用").toString()
        }
        val latch = CountDownLatch(1)
        val out = AtomicReference<JSONObject>()
        val cb: (JSONObject) -> Unit = { result -> out.set(result); latch.countDown() }
        try {
            call(op, args, cb)
        } catch (e: Exception) {
            return BrowserResult.fail("BROWSER_CALL_FAILED", e.message ?: e.javaClass.simpleName).toString()
        }
        val done = latch.await(MAX_CALL_WAIT_MS, TimeUnit.MILLISECONDS)
        if (!done) {
            return BrowserResult.fail("CALL_TIMEOUT", "浏览器操作等待结果超时").toString()
        }
        return out.get()?.toString()
            ?: BrowserResult.fail("NO_RESULT", "浏览器操作没有返回结果").toString()
    }

    /** 只读快照，可在任意线程调用；绝不触碰 WebView 实例本身。 */
    fun status(): JSONObject = BrowserResult.ok(
        "webViewCreated" to webViewCreated,
        "pageLoaded" to hasPage,
        "url" to (currentUrl ?: JSONObject.NULL),
        "title" to currentTitle,
        "allowedSchemes" to "http,https",
    )

    fun open(url: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS, cb: (JSONObject) -> Unit) {
        val safe = BrowserUrlPolicy.validate(url, fullAccess())
        if (safe == null) {
            cb(BrowserResult.fail("INVALID_URL", "仅允许带有效主机名的 http/https 地址；javascript:/file: 等一律拒绝"))
            return
        }
        main.post {
            try {
                abortPending("SUPERSEDED", "新的页面加载已开始，本次加载被取消")
                val w = ensureWebView()
                loadGuard.set(true)
                pendingCallback = cb
                val ms = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
                val timeout = Runnable {
                    if (loadGuard.compareAndSet(true, false)) {
                        pendingTimeout = null
                        val c = pendingCallback
                        pendingCallback = null
                        c?.invoke(BrowserResult.fail("LOAD_TIMEOUT", "页面加载超时（${ms}ms）：$safe"))
                    }
                }
                pendingTimeout = timeout
                main.postDelayed(timeout, ms)
                w.stopLoading()
                w.loadUrl(safe)
            } catch (e: Exception) {
                clearPending()
                cb(BrowserResult.fail(
                    "WEBVIEW_UNAVAILABLE",
                    "无法创建内建 WebView：${e.message ?: e.javaClass.simpleName}",
                ))
            }
        }
    }

    fun dom(cb: (JSONObject) -> Unit) {
        main.post {
            val w = web
            if (w == null || !hasPage) {
                cb(BrowserResult.fail("NO_PAGE", "尚未加载网页，请先调用 browser.open"))
                return@post
            }
            try {
                w.evaluateJavascript(BrowserJs.DOM) { raw -> cb(BrowserResult.fromJs(raw)) }
            } catch (e: Exception) {
                cb(BrowserResult.fail("DOM_READ_FAILED", e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun screenshot(name: String?, cb: (JSONObject) -> Unit) {
        main.post {
            val w = web
            if (w == null || !hasPage) {
                cb(BrowserResult.fail("NO_PAGE", "尚未加载网页，请先调用 browser.open"))
                return@post
            }
            try {
                @Suppress("DEPRECATION")
                w.buildDrawingCache()
                val width = w.width.coerceAtLeast(SHOT_W)
                val height = w.height.coerceAtLeast(SHOT_H)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
                bitmap.eraseColor(Color.WHITE)
                w.draw(Canvas(bitmap))

                val dir = workspaceDir()
                val inWorkspace = dir != null
                val targetDir = dir ?: File(context.filesDir, "browser-screenshots")
                val file = File(targetDir, sanitize(name ?: "browser-${System.currentTimeMillis()}.png"))
                val url = w.url
                io.execute {
                    try {
                        if (!targetDir.isDirectory && !targetDir.mkdirs()) {
                            throw java.io.IOException("无法创建目录：${targetDir.absolutePath}")
                        }
                        FileOutputStream(file).use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                        val bytes = file.length()
                        main.post {
                            cb(BrowserResult.ok(
                                "path" to file.absolutePath,
                                "width" to width,
                                "height" to height,
                                "bytes" to bytes,
                                "inWorkspace" to inWorkspace,
                                "url" to url,
                            ))
                        }
                    } catch (e: Exception) {
                        main.post {
                            cb(BrowserResult.fail(
                                "SCREENSHOT_SAVE_FAILED",
                                "截图写入失败：${e.message ?: e.javaClass.simpleName}",
                            ))
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
            } catch (e: Exception) {
                cb(BrowserResult.fail("SCREENSHOT_FAILED", e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun click(text: String?, index: Int, cb: (JSONObject) -> Unit) {
        main.post {
            val w = web
            if (w == null || !hasPage) {
                cb(BrowserResult.fail("NO_PAGE", "尚未加载网页，请先调用 browser.open"))
                return@post
            }
            if (text.isNullOrBlank() && index < 0) {
                cb(BrowserResult.fail("INVALID_ARGUMENT", "browser.click 需要 text 或 index"))
                return@post
            }
            try {
                w.evaluateJavascript(BrowserJs.click(text, index)) { raw -> cb(BrowserResult.fromJs(raw)) }
            } catch (e: Exception) {
                cb(BrowserResult.fail("CLICK_FAILED", e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun close() {
        // 状态快照同步复位，保证紧接着的 status() 立刻反映「已关闭」。
        webViewCreated = false
        hasPage = false
        currentUrl = null
        currentTitle = ""
        main.post {
            abortPending("CLOSED", "浏览器已关闭，加载被取消")
            web?.let { w ->
                w.stopLoading()
                @Suppress("DEPRECATION")
                w.destroyDrawingCache()
                w.destroy()
            }
            web = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView {
        web?.let { return it }
        check(Looper.myLooper() == Looper.getMainLooper()) { "WebView 必须在主线程创建" }
        val w = WebView(context)
        @Suppress("DEPRECATION")
        w.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            // 外部页面：禁用 file/content 读取与跨源文件访问，不注入任何凭据。
            allowFileAccess = false
            allowContentAccess = false
            setAllowFileAccessFromFileURLs(false)
            setAllowUniversalAccessFromFileURLs(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            mediaPlaybackRequiresUserGesture = true
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        w.setBackgroundColor(Color.WHITE)
        w.isFocusable = false
        w.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO

        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                hasPage = true
                currentUrl = url
            }

            override fun onPageFinished(view: WebView, url: String) {
                super.onPageFinished(view, url)
                currentUrl = view.url ?: url
                currentTitle = view.title ?: ""
                settle(BrowserResult.ok("url" to url, "title" to currentTitle))
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                super.onReceivedError(view, request, error)
                if (request.isForMainFrame) {
                    settle(BrowserResult.fail(
                        "PAGE_LOAD_FAILED",
                        "页面加载失败（${error.errorCode}）：${error.description}",
                    ))
                }
            }

            /** 二次防线：即使页面用 JS 跳转，也只放行 http/https。 */
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url?.toString() ?: return true
                return BrowserUrlPolicy.validate(url, fullAccess()) == null
            }
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                currentTitle = title ?: ""
            }
        }

        // 未 attach 到视图树的 View 不会自动布局；显式给出固定尺寸才能 draw() 出整页。
        w.measure(
            View.MeasureSpec.makeMeasureSpec(SHOT_W, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(SHOT_H, View.MeasureSpec.EXACTLY),
        )
        w.layout(0, 0, w.measuredWidth, w.measuredHeight)
        web = w
        webViewCreated = true
        return w
    }

    /** 主框架加载完成/失败时只结算一次；超时与重复回调都被 loadGuard 吞掉。 */
    private fun settle(result: JSONObject) {
        if (!loadGuard.compareAndSet(true, false)) return
        pendingTimeout?.let { main.removeCallbacks(it) }
        pendingTimeout = null
        val cb = pendingCallback
        pendingCallback = null
        if (cb == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) cb(result) else main.post { cb(result) }
    }

    private fun abortPending(code: String, message: String) {
        if (!loadGuard.compareAndSet(true, false)) return
        pendingTimeout?.let { main.removeCallbacks(it) }
        pendingTimeout = null
        val cb = pendingCallback
        pendingCallback = null
        if (cb != null) main.post { cb(BrowserResult.fail(code, message)) }
    }

    private fun clearPending() {
        loadGuard.set(false)
        pendingTimeout?.let { main.removeCallbacks(it) }
        pendingTimeout = null
        pendingCallback = null
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\u0000-\u001f]"), "_").take(80).ifBlank { "browser-shot.png" }

    companion object {
        const val DEFAULT_TIMEOUT_MS = 15_000L
        private const val MIN_TIMEOUT_MS = 5_000L
        private const val MAX_TIMEOUT_MS = 60_000L
        private const val MAX_CALL_WAIT_MS = MAX_TIMEOUT_MS + 5_000L
        private const val SHOT_W = 1080
        private const val SHOT_H = 1920
    }
}
