package ai.deepseek.dsh.android

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.os.Message
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import ai.deepseek.dsh.android.bridge.DesktopBridge
import ai.deepseek.dsh.android.bridge.FloatWindowService
import ai.deepseek.dsh.android.bridge.KeepAliveService
import ai.deepseek.dsh.android.databinding.ActivityMainBinding
import ai.deepseek.dsh.android.host.PreviewBootstrapScript
import ai.deepseek.dsh.android.host.PreviewCredentialBridge

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var bridge: DesktopBridge
    private var filePathCallback: ValueCallback<Array<Uri>>? = null

    /** 与 LocalDshHost.isPreviewMode() 读同一偏好：preview 是主路径，classic 是回退。 */
    private val usePreviewHost: Boolean by lazy {
        getSharedPreferences("dsh_android", android.content.Context.MODE_PRIVATE)
            .getBoolean("use_preview_host", true)
    }

    /** 只读凭据来源；密钥只在本类内部拼进一次性 JS 表达式。 */
    private val previewCredentialBridge by lazy { PreviewCredentialBridge(this) }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 异步 JS 求值结果表：__DSH_EVAL_RUN__ 通过 @JavascriptInterface 回写，避免轮询。 */
    private val evalSlots = java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.CountDownLatch>()
    private val evalResults = java.util.concurrent.ConcurrentHashMap<String, String>()

    inner class EvalBridge {
        @android.webkit.JavascriptInterface
        fun resolve(id: String, json: String) {
            evalResults[id] = json
            evalSlots[id]?.countDown()
        }

    }
    private var previewCredentialInFlight = false

    private val fileChooser = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val urisArray = uris.toTypedArray()
        // 页面侧的宿主路径桥按文件名回查真实路径；必须等登记表达式执行完再把文件交给页面，
        // 否则页面读到空路径会把工作区内的文件降级成纯附件上传，AI 只拿到字节拿不到真实目录。
        deliverChooserAfterPaths(urisArray)
    }

    /**
     * 先把本次选择的真实路径登记进页面（__DSH_PICKED_PATHS__），登记完成（或 300ms 兜底超时）
     * 后才调用 filePathCallback。onReceiveValue 保证只被调用一次。
     */
    private fun deliverChooserAfterPaths(uris: Array<Uri>) {
        val callback = filePathCallback ?: return
        var delivered = false
        val deliver = {
            if (!delivered) {
                delivered = true
                filePathCallback = null
                callback.onReceiveValue(uris)
            }
        }
        publishPickedPaths(uris) { deliver() }
        binding.webView.postDelayed({ deliver() }, 300)
    }

    /**
     * 把系统文件选择器返回的 Uri 换算成可用的文件路径，交给页面的宿主路径桥。
     *
     * 只登记「工具真的能读到」的路径：必须是任一已授权工作区之下的普通文件
     * （与工具侧的多根包含检查同口径，只认当前工作区会让其它工作区里的文件查不到路径）。
     * 工作区之外的文件不登记（页面按空路径处理，走上传通道），这样既不会伪造一个
     * 读不出来的路径，也不会让工具侧收到必然被 PATH_OUTSIDE_WORKSPACE 拒绝的绝对路径。
     * 完成后必须回调 onDone（登记为空时直接回调），供交付时序使用。
     */
    private fun publishPickedPaths(uris: Array<Uri>, onDone: () -> Unit) {
        val roots = ai.deepseek.dsh.android.host.DirectoryPicker.authorizedPaths()
            .mapNotNull { path ->
                path.takeIf { it.isNotBlank() && !it.startsWith("content://") }
                    ?.let { runCatching { java.io.File(it).canonicalPath }.getOrNull() }
            }
        val map = JSONObject()
        for (uri in uris) {
            val name = queryDisplayName(uri) ?: continue
            val path = resolvePickedFilePath(uri) ?: continue
            val canonical = runCatching { java.io.File(path).canonicalPath }.getOrNull() ?: continue
            val inside = roots.any { root ->
                canonical == root || canonical.startsWith(root + java.io.File.separator)
            }
            if (!inside) continue
            if (!runCatching { java.io.File(canonical).isFile }.getOrDefault(false)) continue
            map.put(name, canonical)
        }
        if (map.length() == 0) {
            onDone()
            return
        }
        val expression = "(function(){window.__DSH_PICKED_PATHS__=Object.assign({},window.__DSH_PICKED_PATHS__||{}," +
            map.toString() + ");})()"
        runCatching {
            binding.webView.evaluateJavascript(expression) { onDone() }
        }.onFailure { onDone() }
    }

    /** 通过 DocumentsProvider 读出被选文件的显示名；失败返回 null。 */
    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
            ?.takeIf { it.isNotBlank() }
    } catch (e: Exception) {
        null
    }

    /**
     * 把被选文件解析成绝对路径。
     *
     * 主存储（externalstorage documents provider）下 document id 就是相对路径，
     * 可以还原成 /storage/emulated/0/... 的真实文件路径；其它 provider 保留 Uri 形式，
     * 页面据此知道该文件只能走上传通道而不能当宿主路径引用。
     */
    private fun resolvePickedFilePath(uri: Uri): String? = try {
        val authority = uri.authority.orEmpty()
        if (authority == "com.android.externalstorage.documents") {
            val docId = android.provider.DocumentsContract.getDocumentId(uri) ?: return null
            if (docId.startsWith("primary:")) {
                "/storage/emulated/0/" + docId.removePrefix("primary:").trimStart('/')
            } else null
        } else null
    } catch (e: Exception) {
        null
    }

    /** Android 工作区：系统文件夹选择器（SAF），结果交给 DirectoryPicker 持久化。 */
    private val workspacePicker = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        ai.deepseek.dsh.android.host.DirectoryPicker.complete(uri)
    }

    /**
     * 「另存为」：SAF CREATE_DOCUMENT。MIME 在注册时固定为通配类型，具体文件名由
     * FileActions 的 suggestedName 传入；系统返回的目标 Uri 交回 FileActions 写字节。
     */
    private val saveAsPicker = registerForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        ai.deepseek.dsh.android.host.FileActions.completeSaveAs(uri)
    }

    /** 每次拍照请求独占一个 latch/结果，避免并发调用互相串扰。 */
    private class CameraRequest(
        val captureFile: java.io.File,
        val latch: java.util.concurrent.CountDownLatch,
    ) {
        @Volatile var result: String? = null
    }

    @Volatile private var pendingCameraRequest: CameraRequest? = null

    /** SAF tree 不能当普通 File 写；写入失败就保留应用私有原图并如实回报。 */
    private fun copyCameraToSaf(treeUri: String, src: java.io.File): Boolean = try {
        val out = contentResolver.openOutputStream(android.net.Uri.parse(treeUri), "w")
        if (out == null) false else out.use { stream ->
            java.io.FileInputStream(src).use { it.copyTo(stream) }
            true
        }
    } catch (e: Exception) {
        false
    }

    /** 系统相机直接写全尺寸 JPEG 到 FileProvider 可见的私有文件，再复制到工作区。 */
    private val cameraLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        val req = pendingCameraRequest
        pendingCameraRequest = null
        if (req == null) return@registerForActivityResult
        req.result = if (!success) {
            "已取消拍照或相机未返回照片"
        } else {
            try {
                val selected = ai.deepseek.dsh.android.host.DirectoryPicker.selectedPath()
                val dir = if (!selected.isNullOrBlank() && !selected.startsWith("content://")) {
                    java.io.File(selected).takeIf { it.isDirectory || it.mkdirs() }
                } else null
                when {
                    dir != null -> {
                        val target = java.io.File(dir, req.captureFile.name)
                        java.io.FileInputStream(req.captureFile).use { input ->
                            java.io.FileOutputStream(target).use { input.copyTo(it) }
                        }
                        "已拍照并保存到工作区：${target.absolutePath}（${target.length()} 字节）"
                    }
                    !selected.isNullOrBlank() && copyCameraToSaf(selected, req.captureFile) ->
                        "已拍照并通过 ContentResolver 写入 SAF 工作区：${req.captureFile.name}（${req.captureFile.length()} 字节）"
                    else ->
                        "已拍照（全尺寸）保存到应用私有目录：${req.captureFile.absolutePath}（${req.captureFile.length()} 字节）；SAF 工作区不可直接写入"
                }
            } catch (e: Exception) {
                "拍照保存失败：${e.message ?: e.javaClass.simpleName}；原图仍在 ${req.captureFile.absolutePath}"
            }
        }
        req.latch.countDown()
    }

    private fun prepareCameraCapture(): java.io.File {
        val dir = java.io.File(filesDir, "camera")
        if (!dir.isDirectory) dir.mkdirs()
        return java.io.File(dir, "photo-${System.currentTimeMillis()}.jpg").apply {
            if (!exists()) createNewFile()
        }
    }

    /** 运行时权限结果：回填 WebView 待授权请求，并通知设置面板刷新。 */
    private var pendingWebPermission: PermissionRequest? = null
    private var pendingWebPermissionNeeded: Array<String> = emptyArray()

    private val runtimePermissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
        val allGranted = results.values.all { it }
        val detail = JSONObject()
        results.forEach { (k, v) -> detail.put(k, v) }
        bridge.emit("device.permission.result", JSONObject().put("granted", allGranted).put("results", detail))
        pendingWebPermission?.let { req ->
            val ok = pendingWebPermissionNeeded.all { results[it] == true }
            runCatching { if (ok) req.grant(req.resources) else req.deny() }
            pendingWebPermission = null
            pendingWebPermissionNeeded = emptyArray()
        }
    }

    private fun granted(permission: String): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(this, permission) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        // 仅调试包开放 WebView 远程调试：便于在无屏设备上用 CDP 读取控制台与 DOM。
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.webView.addJavascriptInterface(EvalBridge(), "DshEvalBridge")
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 全屏沉浸模式下系统不会为 WebView 预留输入法空间；手动把 IME 高度作为
        // 根布局底部 padding，使 match_parent 的 WebView 变矮，固定在底部的输入框
        // 随之上移到输入法上方，避免被遮挡。
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val bottom = maxOf(imeBottom, navBottom)
            if (view.paddingBottom != bottom) {
                view.setPadding(view.paddingLeft, view.paddingTop, view.paddingRight, bottom)
            }
            insets
        }
        hideSystemUi()
        startService(Intent(this, KeepAliveService::class.java))

        val dshApp = application as DshApplication
        dshApp.localHost.directoryPicker = {
            runOnUiThread { workspacePicker.launch(null) }
        }
        // 「另存为」的 SAF 对话框必须从 Activity 启动；FileActions 只保留一个名称参数。
        ai.deepseek.dsh.android.host.FileActions.saveLauncher = { name ->
            runOnUiThread { saveAsPicker.launch(name) }
        }
        // OAuth 浏览器跳转需要真实的 Activity context 才能在主线程外可靠启动 Intent。
        ai.deepseek.dsh.android.bridge.CapabilityManager.bindActivity(this)
        bridge = DesktopBridge(this, binding.webView, host = dshApp.localHost)
        // 悬浮窗在后台发消息时主动唤醒页面 tracker（WebView 定时器会被系统节流）。
        FloatWindowService.setPageWaker { expression ->
            runOnUiThread { binding.webView.evaluateJavascript(expression, null) }
        }
        // ActivityResultLauncher / 权限请求只能在主线程启动；宿主可能从后台线程回调。
        bridge.runtimePermissionRequester = { perms -> runOnUiThread { runtimePermissions.launch(perms) } }
        dshApp.localHost.permissionRequester = { perms -> runOnUiThread { runtimePermissions.launch(perms) } }
        // 拍照由 DeviceCamera 通过 Camera2 静默抓拍，不拉起系统相机 UI、不需要用户按快门。
        dshApp.localHost.setJsEvaluator { expression, callback ->
            // evaluateJavascript 不 await Promise：把表达式交给页面的 __DSH_EVAL_RUN__，
            // 结果经 @JavascriptInterface(DshEvalBridge) 直接回写 latch，不轮询、不碰主线程回调死锁。
            val id = "eval-" + java.util.UUID.randomUUID()
            val latch = java.util.concurrent.CountDownLatch(1)
            evalSlots[id] = latch
            val kickoff = "window.__DSH_EVAL_RUN__(${org.json.JSONObject.quote(id)}, ${org.json.JSONObject.quote(expression)});"
            if (Looper.myLooper() == Looper.getMainLooper()) {
                binding.webView.evaluateJavascript(kickoff, null)
            } else {
                mainHandler.post { binding.webView.evaluateJavascript(kickoff, null) }
            }
            val ok = latch.await(120, java.util.concurrent.TimeUnit.SECONDS)
            val raw = evalResults.remove(id)
            evalSlots.remove(id)
            if (!ok || raw == null) {
                callback("JS 执行超时（120000ms）")
                return@setJsEvaluator
            }
            val obj = runCatching { org.json.JSONObject(raw) }.getOrDefault(org.json.JSONObject())
            val payload = if (!obj.optBoolean("ok")) {
                org.json.JSONObject()
                    .put("ok", false)
                    .put("error", obj.optString("error").ifBlank { "JS 执行失败" })
            } else {
                when (val v = obj.opt("value")) {
                    is org.json.JSONObject -> v
                    is String -> runCatching { org.json.JSONObject(v) }.getOrDefault(v)
                    else -> v ?: org.json.JSONObject.NULL
                }
            }
            callback(
                org.json.JSONObject()
                    .put("ok", true)
                    .put("value", payload)
                    .put("logs", org.json.JSONArray())
                    .toString()
            )
        }
        // 前台服务通知在 Android 13+ 需要运行时授权；缺失时首次启动即请求。
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            !granted(android.Manifest.permission.POST_NOTIFICATIONS)
        ) {
            runtimePermissions.launch(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS))
        }
        setupWebView()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.webView.canGoBack()) binding.webView.goBack() else finish()
            }
        })

        val usePreview = usePreviewHost
        val internalUrl = if (usePreview) "http://127.0.0.1:3080/preview-app/preview.html" else BuildConfig.DEFAULT_HOST_URL
        // 安全：外部 Intent 只能指定本机宿主的 URL，绝不加载任意页面（否则桥接全局与设备能力会暴露给外部站点）。
        val incoming = intent?.dataString
        val url = if (incoming != null && isTrustedHostUrl(incoming)) incoming else internalUrl
        binding.webView.loadUrl(url)
    }

    /** 仅允许本机宿主 URL，阻断 javascript:/file:/外部站点通过 Intent 注入。 */
    private fun isTrustedHostUrl(value: String): Boolean {
        val url = runCatching { java.net.URI(value) }.getOrNull() ?: return false
        if (url.scheme != "http" && url.scheme != "https") return false
        return (url.host == "127.0.0.1" || url.host == "localhost") && url.port == 3080
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val webView = binding.webView
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.setBackgroundColor(Color.BLACK)
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = true
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = "$userAgentString DSHAndroid/1.0"
            builtInZoomControls = false
            displayZoomControls = false
            loadWithOverviewMode = true
            useWideViewPort = true
        }
        webView.addJavascriptInterface(bridge, "DshAndroidBridge")
        // 加载指示在 document-start 注入（isolated world 可操作 DOM、无需桥接），
        // 首屏 #root 有内容后自行移除；不支持该特性的 WebView 则由 onPageStarted 兜底注入。
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(
                    webView,
                    ai.deepseek.dsh.android.host.LoadingUiScript.SCRIPT + "\n" +
                        ai.deepseek.dsh.android.host.DirectoryPickerEarlyScript.SCRIPT + "\n" +
                        ai.deepseek.dsh.android.host.WorkspaceUiSyncScript.SCRIPT + "\n" +
                        ai.deepseek.dsh.android.host.PreviewAutoStartScript.SCRIPT,
                    setOf("*"),
                )
            }
        }
        // 注意：桥接脚本若放 document-start 的 isolated world，拿不到 DshAndroidBridge
        // 的响应分发，会让主世界的 Promise 永久挂起，因此它们只在主世界 onPageFinished 注入一次。
        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url.startsWith("http://127.0.0.1:3080/preview-app/preview.html")) {
                    previewCredentialInFlight = false
                }
                if (!isTrustedHostUrl(url)) return
                // 桥接全局必须在 DSH 模块求值前进入主世界，否则 dshDesktop 缺失会被判定为普通浏览器。
                view.evaluateJavascript((application as DshApplication).localHost.localTokenScript(), null)
                // 模式标记必须先于桥脚本：preview 下不能暴露 dshDesktopBoot，
                // 否则 apps/web/src/main.ts 会走桌面分支并抢先 resolve 启动门闩、覆盖 Worker transport。
                view.evaluateJavascript(PreviewBootstrapScript.hostModeExpression(usePreviewHost), null)
                view.evaluateJavascript(ai.deepseek.dsh.android.host.InjectedScripts.ALL, null)
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view.evaluateJavascript(ai.deepseek.dsh.android.host.LoadingUiScript.SCRIPT, null)
                    view.evaluateJavascript(ai.deepseek.dsh.android.host.WorkspaceUiSyncScript.SCRIPT, null)
                }
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                val scheme = uri.scheme ?: return false
                // 安全：只有本机宿主页面留在 WebView；外部 http(s) 一律交给系统浏览器。
                // 原实现把平台授权链接写在 blob/data/about 分支里，外层已先拦掉 https，是死代码，
                // 导致登录链接在 WebView 内打开并丢掉回环回调。
                if ((scheme == "http" || scheme == "https") && isTrustedHostUrl(uri.toString())) {
                    return false
                }
                if (scheme == "http" || scheme == "https") {
                    val error = ai.deepseek.dsh.android.bridge.CapabilityManager.openBrowser(this@MainActivity, uri.toString())
                    if (error != null) {
                        android.widget.Toast.makeText(this@MainActivity, error, android.widget.Toast.LENGTH_LONG).show()
                    }
                    return error == null
                }
                if (scheme in setOf("blob", "data", "about")) return false
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                // 安全：只在可信的本机宿主页面处理凭据注入，外部页面一律不注入。
                if (!isTrustedHostUrl(url)) return
                if (usePreviewHost && url.startsWith("http://127.0.0.1:3080/preview-app/preview.html") &&
                    !previewCredentialInFlight
                ) {
                    previewCredentialInFlight = true
                    injectPreviewCredential()
                }
            }
        }
        // 支持 window.open：插件 OAuth 用 window.open("", "_blank") 开占位窗口再导航到
        // 外部授权 URL。必须创建独立 WebView 并让它的外部导航走系统浏览器，否则会在
        // 主 WebView 内加载外部站点、丢掉本机回环凭据，甚至让应用失去主界面。
        webView.settings.setSupportMultipleWindows(true)
        webView.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
                val popup = WebView(this@MainActivity)
                popup.settings.javaScriptEnabled = true
                popup.settings.domStorageEnabled = true
                popup.webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(v: WebView, request: WebResourceRequest): Boolean {
                        val uri = request.url
                        val scheme = uri.scheme ?: return false
                        if ((scheme == "http" || scheme == "https") && isTrustedHostUrl(uri.toString())) return false
                        if (scheme == "http" || scheme == "https") {
                            val error = ai.deepseek.dsh.android.bridge.CapabilityManager.openBrowser(this@MainActivity, uri.toString())
                            if (error != null) android.widget.Toast.makeText(this@MainActivity, error, android.widget.Toast.LENGTH_LONG).show()
                            v.stopLoading()
                            v.destroy()
                            return true
                        }
                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                        v.stopLoading()
                        v.destroy()
                        return true
                    }
                }
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                transport.webView = popup
                resultMsg.sendToTarget()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest) {
                val res = request.resources
                val needed = mutableListOf<String>()
                if (res.any { it.contains("VIDEO_CAPTURE", ignoreCase = true) } &&
                    !granted(android.Manifest.permission.CAMERA)
                ) needed.add(android.Manifest.permission.CAMERA)
                if (res.any { it.contains("AUDIO_CAPTURE", ignoreCase = true) } &&
                    !granted(android.Manifest.permission.RECORD_AUDIO)
                ) needed.add(android.Manifest.permission.RECORD_AUDIO)
                if (needed.isEmpty()) {
                    runOnUiThread { runCatching { request.grant(res) } }
                } else {
                    // WebView 的授权必须建立在 App 已拿到对应运行时权限之上。
                    pendingWebPermission = request
                    pendingWebPermissionNeeded = needed.toTypedArray()
                    runtimePermissions.launch(needed.toTypedArray())
                }
            }

            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                fileChooserParams: FileChooserParams,
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                fileChooser.launch(arrayOf("*/*"))
                return true
            }
        }
    }

    /**
     * Worker 就绪后把 Kotlin 私有偏好里的 API Key 经 DSH RPC 注入 Worker。
     *
     * 密钥只存在于 Kotlin 局部变量与一次性 evaluateJavascript 表达式中；回调只回
     * `{ok, configured, reason}`，不会把密钥、RPC 响应体或 JS 全局留在页面上。
     * Worker 尚未起来时按固定间隔重试；超过上限后提示用户在设置中检查配置。
     */
    private fun injectPreviewCredential(attempt: Int = 0) {
        if (!usePreviewHost) return
        if (attempt > 40) {
            previewCredentialInFlight = false
            binding.webView.evaluateJavascript(PreviewBootstrapScript.toastExpression(false), null)
            return
        }
        val key = previewCredentialBridge.apiKeyForRpc()
        if (key.isNullOrBlank()) {
            mainHandler.postDelayed({ injectPreviewCredential(attempt + 1) }, 1_000)
            return
        }
        val expression = PreviewBootstrapScript.credentialInjectionExpression(key)
        binding.webView.evaluateJavascript(expression, null)
        // 注入表达式内部是异步 RPC，结果写入 window.__DSH_CRED_RESULT__；轮询读取而不是把 Promise 当返回值。
        mainHandler.postDelayed({
            binding.webView.evaluateJavascript("window.__DSH_CRED_RESULT__ || '{}'") { value ->
                val result = runCatching { JSONObject(value ?: "{}") }.getOrDefault(JSONObject())
                // credentials.set 成功响应可能不含 configured 字段，不能因此无限重试。
                if (result.optBoolean("ok") && !result.has("error")) {
                    previewCredentialInFlight = false
                    binding.webView.evaluateJavascript(PreviewBootstrapScript.toastExpression(true), null)
                } else {
                    mainHandler.postDelayed({ injectPreviewCredential(attempt + 1) }, 750)
                }
            }
        }, 300)
    }

    private fun hideSystemUi() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemUi()
    }

    companion object {
        // const：供 InjectedScripts 在编译期拼进单次注入脚本；去掉 trimIndent 不影响 JS 语义。
        // 拆成两段再在运行时拼接：Kotlin 会把单个超长 const 折成 JVM 64KB UTF-8
        // 常量字段，编译期直接失败。内容与注入顺序与拆分前完全一致。
        private const val INJECT_BRIDGE_JS_A = """
            (function(){
              // Promise.withResolvers 在 Chrome 119 才可用；旧 WebView 缺失时
              // __DSH_BOOT_READY__ 会建不出来，boot 失败恢复层静默不挂载，
              // 页面只剩 "Failed to load plugins"（探测报告的静默降级点）。
              if (!Promise.withResolvers) {
                Promise.withResolvers = function () {
                  var resolve, reject;
                  var promise = new Promise(function (res, rej) { resolve = res; reject = rej; });
                  return { promise: promise, resolve: resolve, reject: reject };
                };
              }
              // 设置页注入开关：__DSH_DISABLE_SETTINGS_PANELS__ === true 时禁用本脚本的
              // 权限/内置插件/关于三个内嵌面板；未设置（默认）即按原生 tab + 注入面板工作。
              // 不在此处写标记，外部 document-start 设置的 true 才能作为 kill switch 生效。
              if (window.__DSH_ANDROID_BRIDGE_INSTALLED__) return;
              window.__DSH_ANDROID_BRIDGE_INSTALLED__ = true;
              const pending = new Map();
              let seq = 0;
              function post(type, payload){
                const id = 'android-' + (++seq);
                const msg = JSON.stringify({id, type, payload: payload || {}});
                return new Promise((resolve, reject) => {
                  pending.set(id, {resolve, reject});
                  if (window.DshAndroidBridge && window.DshAndroidBridge.postMessage) window.DshAndroidBridge.postMessage(msg);
                  else reject(new Error('bridge unavailable'));
                });
              }
              // 同步桥：evaluateJavascript 不会 await Promise，异步执行入口把结果存这里，
              // Kotlin 侧按 token 轮询取回，避免拿到 "[object Promise]"。
              window.__DSH_EVAL_RUN__ = function (id, expression) {
                function ok(v) {
                  try { window.DshEvalBridge.resolve(id, JSON.stringify({ ok: true, value: v })); }
                  catch (e) { window.DshEvalBridge.resolve(id, JSON.stringify({ ok: false, error: 'serialize: ' + e })); }
                }
                function bad(e) {
                  window.DshEvalBridge.resolve(id, JSON.stringify({ ok: false, error: String(e && e.message || e) }));
                }
                try { Promise.resolve(eval(expression)).then(ok, bad); }
                catch (e) { bad(e); }
              };
              // 供 run_code 注入的 __dsh 桥使用（网络/子进程/文件/图片/文档/npm）。
              window.__DSH_POST__ = post;
              // 悬浮窗会话/对话通道：preview 模式下页面会话在 Worker VFS 里，Kotlin 引擎看不到。
              // 这里把 UI 语义上的"当前会话"与历史消息推给原生悬浮窗，并取走悬浮窗输入，
              // 经同一条 Worker 通道调用 session.prompt，保证两端看到同一份会话。
              (function () {
                var activeSid = null;
                var lastTitle = '';
                var lastSignature = '';
                var lastPushAt = 0;
                var inFlight = false;
                // 流式跟踪：DOM 快循环自己的签名、尾部最近变化时间与循环句柄。
                var lastDomSignature = '';
                var lastDomRunning = false;
                var lastTailChangeAt = 0;
                var lastDomChangeAt = 0;
                var fastTimer = null;
                var MAX_MESSAGES = 40;
                var MAX_CHARS = 1200;
                // ---- MessageChannel 调度器（后台不被节流）----
                // WebView 一切后台就节流/暂停 setTimeout/setInterval，旧实现的全量轮询、
                // DOM 快循环、发送重试、确认时序全部停摆。这里用 MessageChannel 端口消息
                // 驱动任务（端口消息不受定时器节流）：delay=0 立即执行；delay>0 用 setTimeout
                // 做粗等待，但任何事件帧/原生唤醒都会 kick() 提前推进到期任务，后台也不停。
                var __tasks = [];
                var __mc = new MessageChannel();
                function __runDue() {
                  var now = Date.now();
                  var keep = [];
                  for (var i = 0; i < __tasks.length; i++) {
                    var t = __tasks[i];
                    if (t.cancelled) continue;
                    if (t.at <= now) { try { t.fn(); } catch (e) {} }
                    else keep.push(t);
                  }
                  __tasks = keep;
                }
                __mc.port1.onmessage = __runDue;
                function kick() { try { __mc.port2.postMessage(0); } catch (e) {} }
                function sched(fn, delay) {
                  var t = { at: Date.now() + (delay || 0), fn: fn, cancelled: false };
                  __tasks.push(t);
                  if (!delay) kick(); else setTimeout(kick, delay);
                  return function () { t.cancelled = true; };
                }
                function every(fn, interval) {
                  var stopped = false;
                  function loop() { if (stopped) return; try { fn(); } catch (e) {} sched(loop, interval); }
                  sched(loop, interval);
                  return function () { stopped = true; };
                }
                function rpc(method, payload) {
                  // floatwindow.* 是原生悬浮窗功能：直连 DesktopBridge。
                  // Worker 的 /api/ 没有注册这些方法（实测 404 not found），
                  // 走 Worker 会导致待发消息永远无人取走。
                  if (method.indexOf('floatwindow.') === 0) {
                    return post(method, payload || {});
                  }
                  var t = window.__DSH_TRANSPORT__;
                  if (!t || typeof t.fetch !== 'function') return Promise.resolve(null);
                  return t.fetch('/api/' + method, {
                    method: 'POST', headers: { 'content-type': 'application/json' },
                    body: JSON.stringify({ type: 'client-request', rpcId: 'fw-' + (++seq), method: method, payload: payload || {} })
                  }).then(function (r) { return r.ok ? r.json() : null; }).catch(function () { return null; });
                }
                function wrapTransport() {
                  var t = window.__DSH_TRANSPORT__;
                  if (!t || t.__dshFloatWrapped) return;
                  if (typeof t.fetch === 'function') {
                    var orig = t.fetch;
                    t.fetch = function (input, init) {
                      try {
                        var u = typeof input === 'string' ? input : (input && (input.url || input.href)) || '';
                        var body = init && init.body;
                        if (/\/api\/(session\.create|session\.history|session\.prompt)/.test(u) && typeof body === 'string') {
                          var p = JSON.parse(body);
                          var sid = (p.payload && (p.payload.sessionId || (p.payload.args && p.payload.args.sessionId))) || null;
                          if (sid) activeSid = sid;
                          if (/\/session\.create/.test(u)) {
                            var req = orig.apply(this, arguments);
                            return Promise.resolve(req).then(function (r) {
                              try { r.clone().json().then(function (j) { var v = j && j.result && j.result.value; if (v && v.sessionId) activeSid = v.sessionId; }).catch(function () {}); } catch (e) {}
                              return r;
                            });
                          }
                        }
                      } catch (e) {}
                      return orig.apply(this, arguments);
                    };
                  }
                  // 事件流驱动：包住 openStream，会话事件帧一到就立刻推一帧 DOM 快照。
                  // 帧经 Worker postMessage 到达（不受后台定时器节流），这是后台实时流式的源头。
                  if (typeof t.openStream === 'function') {
                    var origOpen = t.openStream;
                    t.openStream = function (endpoint, payload, signal, uplink) {
                      var gen = origOpen.call(this, endpoint, payload, signal, uplink);
                      if (!/events/.test(String(endpoint || ''))) return gen;
                      return (async function* () {
                        for await (var frame of gen) {
                          try { onEventFrame(frame); } catch (e) {}
                          yield frame;
                        }
                      })();
                    };
                  }
                  t.__dshFloatWrapped = true;
                }
                // 事件帧 → 合并推送：让 React 先渲染（其调度器同样走 MessageChannel），
                // 下一拍再读 DOM 推给原生；连续帧只推一次，避免桥过载。
                var framePushPending = false;
                function onEventFrame(frame) {
                  kick();
                  if (framePushPending) return;
                  framePushPending = true;
                  sched(function () {
                    framePushPending = false;
                    try { pushDomOnly(); } catch (e) {}
                  }, 50);
                }
                // ---- 上游逐字流式：接收 Worker 经 BroadcastChannel 广播的 LLM 增量 ----
                // Worker 把 /chat/completions 的 text_delta/thinking_delta 旁路广播过来，
                // 这里累积成「live 覆盖层」叠在 DOM 消息上推给悬浮窗，逐字可见；
                // 待 DOM 提交完整消息（长度追上）后自动撤销覆盖层，回到 DOM 权威。
                var liveText = '', liveThink = '', liveActive = false, liveDoneAt = 0;
                var livePushPending = false;
                function applyLiveOverlay(messages) {
                  if (!liveActive || (!liveText && !liveThink)) return;
                  var last = messages.length ? messages[messages.length - 1] : null;
                  if (!last || last.role !== 'assistant') {
                    messages.push({ role: 'assistant', text: liveText, thinking: liveThink || undefined });
                  } else {
                    if (liveText.length >= (last.text || '').length) last.text = liveText;
                    if (liveThink && liveThink.length >= (last.thinking || '').length) last.thinking = liveThink;
                  }
                }
                function clearLiveIfCaughtUp(messages) {
                  if (!liveActive || !liveDoneAt) return;
                  var last = messages.length ? messages[messages.length - 1] : null;
                  var domText = last && last.role === 'assistant' ? (last.text || '') : '';
                  if (domText.length >= liveText.length) {
                    liveActive = false; liveText = ''; liveThink = ''; liveDoneAt = 0;
                  }
                }
                function scheduleLivePush() {
                  if (livePushPending) return;
                  livePushPending = true;
                  sched(function () { livePushPending = false; try { pushDomOnly(); } catch (e) {} }, 60);
                }
                try {
                  var liveBc = new BroadcastChannel('dsh-live-delta');
                  liveBc.onmessage = function (ev) {
                    var m = ev.data || {};
                    if (m.t === 'start') { liveText = ''; liveThink = ''; liveActive = true; liveDoneAt = 0; }
                    else if (m.t === 'text') { if (liveDoneAt) { liveText = ''; liveThink = ''; liveDoneAt = 0; } liveText += m.d; liveActive = true; }
                    else if (m.t === 'think') { if (liveDoneAt) { liveText = ''; liveThink = ''; liveDoneAt = 0; } liveThink += m.d; liveActive = true; }
                    else if (m.t === 'done') { liveDoneAt = Date.now(); }
                    kick();
                    scheduleLivePush();
                  };
                } catch (e) {}
                // 读取页面真实 DSH 设计 token（不是系统色）：直接取主对话气泡/按钮的
                // computed style，悬浮窗与 App 主界面保持同一套颜色与圆角。
                function hexColor(v) {
                  var m = String(v || '').match(/rgba?\(([^)]+)\)/);
                  if (!m) return null;
                  var p = m[1].split(/[,\s\/]+/).filter(function (x) { return x !== ''; }).map(Number);
                  if (p.length < 3) return null;
                  function c(x) { return Math.max(0, Math.min(255, Math.round(x))); }
                  var r = c(p[0]), g = c(p[1]), b = c(p[2]);
                  var a = p.length > 3 ? Math.max(0, Math.min(1, p[3])) : 1;
                  if (a === 0) return null;
                  if (a === 1) {
                    function h(x) { return ('0' + x.toString(16)).slice(-2); }
                    return '#' + h(r) + h(g) + h(b);
                  }
                  return 'rgba(' + r + ',' + g + ',' + b + ',' + a.toFixed(3) + ')';
                }
                function colorLuminance(hex) {
                  var m = String(hex || '').match(/^#([0-9a-f]{6})$/i);
                  if (!m) return 1;
                  var n = parseInt(m[1], 16);
                  var r = (n >> 16) & 255, g = (n >> 8) & 255, b = n & 255;
                  return (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255;
                }
                function readStyleTokens() {
                  var bodyEl = document.body;
                  var body = getComputedStyle(bodyEl);
                  var bg = hexColor(body.backgroundColor);
                  var bodyText = hexColor(body.color) || '#0F1115';
                  var isDark = bodyEl.hasAttribute('data-ds-dark-theme') ||
                    document.documentElement.hasAttribute('data-ds-dark-theme');
                  if (!bg) {
                    var main = document.querySelector('main') ||
                      document.querySelector('[class*="conversation"]') ||
                      document.querySelector('[class*="chat"]');
                    if (main) bg = hexColor(getComputedStyle(main).backgroundColor);
                  }
                  if (bg && colorLuminance(bg) < 0.42) isDark = true;
                  if (!isDark && colorLuminance(bodyText) > 0.72) isDark = true;
                  var panel = bg || (isDark ? '#1B1B1C' : '#FFFFFF');
                  var u = document.querySelector('[data-chat-flow-kind="user"] div[class*="bubble"]');
                  var uc = u ? getComputedStyle(u) : null;
                  var send = Array.from(document.querySelectorAll('button'))
                    .find(function (x) { return (x.getAttribute('aria-label') || '').includes('发送消息'); });
                  var sc = send ? getComputedStyle(send) : null;
                  var radius = parseInt((uc && uc.borderRadius) || '20', 10) || 20;
                  return {
                    dark: isDark,
                    primary: isDark ? (hexColor(body.color) || '#EBEEF2') : (hexColor(body.color) || '#0F1115'),
                    panel: panel,
                    userBubble: hexColor(uc && uc.backgroundColor) || (isDark ? '#2A2D34' : '#EDF3FE'),
                    userText: hexColor(uc && uc.color) || (isDark ? '#EBEEF2' : '#0F1115'),
                    sendBg: hexColor(sc && sc.backgroundColor) || (isDark ? '#5686FE' : '#4176E6'),
                    sendText: hexColor(sc && sc.color) || '#FFFFFF',
                    radius: radius,
                  };
                }
                // 会话块：text/output_text 是正文；reasoning/thinking 是思维链，单独折到 thinking 字段。
                function contentParts(content) {
                  var out = { text: '', thinking: '' };
                  if (!Array.isArray(content)) return out;
                  for (var i = 0; i < content.length; i++) {
                    var c = content[i];
                    if (!c || typeof c !== 'object') continue;
                    var kind = c.type || '';
                    var value = typeof c.text === 'string' ? c.text
                      : (typeof c.content === 'string' ? c.content
                      : (typeof c.thinking === 'string' ? c.thinking : ''));
                    if (!value) continue;
                    if (kind === 'reasoning' || kind === 'thinking' || kind === 'redacted_thinking') out.thinking += value;
                    else if (kind === 'text' || kind === 'output_text' || !kind) out.text += value;
                  }
                  out.text = out.text.trim();
                  out.thinking = out.thinking.trim();
                  return out;
                }
                function contentText(content) { return contentParts(content).text; }
                function foldMessages(events) {
                  var out = [];
                  for (var i = 0; i < events.length; i++) {
                    var wrapper = events[i] || {};
                    var ev = wrapper.event || wrapper;
                    var data = ev.data || {};
                    if (ev.type === 'user/message') {
                      var ut = contentText(data.content);
                      if (ut && ut !== 'null') out.push({ role: 'user', text: ut.slice(0, MAX_CHARS) });
                    } else if (ev.type === 'assistant/message') {
                      var m = data.message || {};
                      var parts = contentParts(m.content);
                      if ((parts.text && parts.text !== 'null') || (parts.thinking && parts.thinking !== 'null')) {
                        out.push({
                          role: 'assistant',
                          text: parts.text.slice(0, MAX_CHARS),
                          thinking: parts.thinking.slice(0, MAX_CHARS)
                        });
                      }
                    }
                  }
                  return out.slice(-MAX_MESSAGES);
                }
                function currentUiSessionId() {
                  try {
                    return JSON.parse(localStorage.getItem('dsh.sessions.current') || '{}').sessionId || null;
                  } catch (e) { return null; }
                }
                // UI 会话在前端以 session-<uuid> 标识，Worker 的 session.history 只认自己的
                // uuid；页面 DOM 是实时会话的权威视图，作为 RPC 不可用时的可靠回退。
                // UI 会话的思维链是 Think 折叠行（data-variant=think）；展开时正文在
                // class 含 thinkBody 的节点，折叠时至少能拿到摘要行。
                function readDomThinking(node) {
                  var out = '';
                  var rows = node.querySelectorAll('[data-variant="think"]');
                  for (var i = 0; i < rows.length; i++) {
                    var body = rows[i].querySelector('[class*="thinkBody"]');
                    var value = body ? (body.textContent || '').trim() : '';
                    if (!value) {
                      var summary = rows[i].querySelector('[class*="summary"]');
                      value = summary ? (summary.textContent || '').trim() : '';
                    }
                    if (value) out += (out ? '\n' : '') + value;
                  }
                  return out;
                }
                function readDomMessages(tailCap) {
                  var out = [];
                  var nodes = document.querySelectorAll('[data-chat-flow-kind]');
                  for (var i = 0; i < nodes.length; i++) {
                    var n = nodes[i];
                    var kind = n.getAttribute('data-chat-flow-kind');
                    var part = n.getAttribute('data-chat-group-part');
                    var role = null;
                    var text = '';
                    var thinking = '';
                    if (kind === 'user') {
                      role = 'user';
                      var u = n.querySelector('[data-slot="conversation.user.text.node"]');
                      text = u ? (u.textContent || '').trim() : (n.textContent || '').replace(/\d{1,2}月\d{1,2}日.*$/, '').trim();
                    } else if (kind === 'assistant-step' && part === 'reasoning') {
                      // 思维链是独立的 assistant-step（data-chat-group-part="reasoning"），
                      // 之前只读 "response" 分组，于是 Think 行永远进不了悬浮窗。
                      role = 'assistant';
                      thinking = readDomThinking(n);
                      // 折叠状态下只有摘要行；摘要本身也是思维链内容。
                      if (!thinking) {
                        var sum = n.querySelector('[class*="summary"]');
                        thinking = sum ? (sum.textContent || '').trim() : '';
                      }
                    } else if (kind === 'assistant-step' && part === 'response') {
                      role = 'assistant';
                      text = (n.textContent || '').trim();
                    } else if (kind === 'turn-error') {
                      role = 'assistant';
                      text = (n.textContent || '').trim().slice(0, 300);
                    }
                    if (role && (text || thinking)) {
                      out.push({ role: role, text: text, thinking: thinking });
                    }
                  }
                  // 截断放在读取之后：末条消息用 tailCap（流式快循环传大值，长回复
                  // 增长期间签名持续变化），其余消息维持常规上限控制桥负载。
                  for (var j = 0; j < out.length; j++) {
                    var cap = j === out.length - 1 ? (tailCap || MAX_CHARS) : MAX_CHARS;
                    out[j].text = out[j].text.slice(0, cap);
                    out[j].thinking = out[j].thinking.slice(0, cap);
                  }
                  return out.slice(-MAX_MESSAGES);
                }
                // 待用户确认的卡片（审批 / 选择框）：
                // - 审批卡：data-approval-key（dsh-client-ui-conversation ApprovalPanel）
                // - 选择卡：data-question-key（dsh-client-ui-user-questions）
                // 卡片里的真实按钮被原样读出（标题即用户看到的选项），
                // 悬浮窗按下标回传时点的就是同一个按钮，不会出现「选项对不上」。
                function readPendingPrompts() {
                  var out = [];
                  // 审批卡：动作按钮在 [data-approval-scroll] 详情区之外。
                  var approvalNodes = document.querySelectorAll('[data-approval-key]');
                  for (var i = 0; i < approvalNodes.length; i++) {
                    var card = approvalNodes[i];
                    var key = card.getAttribute('data-approval-key') || '';
                    if (!key) continue;
                    var detail = card.querySelector('[data-approval-scroll]');
                    var body = detail ? (detail.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 400) : '';
                    var buttons = Array.prototype.slice.call(card.querySelectorAll('button'))
                      .filter(function (x) { return !detail || !detail.contains(x); });
                    var options = [];
                    for (var b = 0; b < buttons.length; b++) {
                      var label = (buttons[b].textContent || '').trim() ||
                        (buttons[b].getAttribute('aria-label') || '').trim();
                      if (!label) continue;
                      options.push({ label: label });
                    }
                    if (!options.length) continue;
                    out.push({
                      id: 'approval:' + key,
                      kind: 'approval',
                      title: '需要确认',
                      body: body,
                      options: options,
                      multiSelect: false,
                      allowText: false
                    });
                  }
                  // 选择卡（ask_user_question）：
                  // 选项容器 role=group 表示多选，radiogroup 表示单选；卡片里始终有自由文本输入框。
                  var questionNodes = document.querySelectorAll('[data-question-key]');
                  for (var q = 0; q < questionNodes.length; q++) {
                    var qcard = questionNodes[q];
                    var qkey = qcard.getAttribute('data-question-key') || '';
                    if (!qkey) continue;
                    var optsBox = qcard.querySelector('[role="group"], [role="radiogroup"]');
                    var multi = !!(optsBox && optsBox.getAttribute('role') === 'group');
                    var qbuttons = optsBox ? Array.prototype.slice.call(optsBox.querySelectorAll('button')) : [];
                    var qoptions = [];
                    for (var b2 = 0; b2 < qbuttons.length; b2++) {
                      var lbl = (qbuttons[b2].textContent || '').trim();
                      if (!lbl) continue;
                      qoptions.push({ label: lbl });
                    }
                    if (!qoptions.length) continue;
                    var titleEl = qcard.querySelector('[class*="title"]');
                    var qtitle = titleEl ? (titleEl.textContent || '').trim() : '';
                    if (!qtitle) {
                      var clone = qcard.cloneNode(true);
                      var cb = Array.prototype.slice.call(clone.querySelectorAll('button'));
                      for (var c = 0; c < cb.length; c++) cb[c].remove();
                      qtitle = (clone.textContent || '').replace(/\s+/g, ' ').trim().slice(0, 120);
                    }
                    var allowText = !!qcard.querySelector('textarea, input[type="text"], [contenteditable="true"]');
                    out.push({
                      id: 'question:' + qkey,
                      kind: 'question',
                      title: qtitle || '请选择',
                      body: '',
                      options: qoptions,
                      multiSelect: multi,
                      allowText: allowText
                    });
                  }
                  return out;
                }
                // 必须投递到 DSHA 前台当前会话：直接用页面自己的输入框与发送按钮，
                // 不调用 session.create / session.prompt（后者会写进另一个会话）。
                // 编辑器是受控富文本框架（Lexical/Slate 类），不读 DOM textContent——
                // 手塞内容会在 React 重渲染时被清空；必须走原生编辑命令
                // execCommand('insertText') 触发 beforeinput/input 完整输入管道。
                // 回执在发送按钮真正点下（或确认失败）后才发，绝不虚报已发送。
                function domSend(text, onDone) {
                  var ed = null;
                  try {
                    ed = document.querySelector('[role="textbox"]') || document.querySelector('[contenteditable="true"]');
                  } catch (e) {}
                  if (!ed) { if (onDone) onDone(false); return; }
                  try { ed.focus(); } catch (e) {}
                  try {
                    var sel = window.getSelection();
                    var range = document.createRange();
                    range.selectNodeContents(ed);
                    sel.removeAllRanges();
                    sel.addRange(range);
                    document.execCommand('insertText', false, text);
                  } catch (e) {}
                  // 编辑器更新内部 state 后发送按钮才可用；用调度器轮询等待而不是盲等固定
                  // 毫秒数（后台 setInterval 会被节流停摆）。按钮一直不可点说明内容未被
                  // 编辑器接受，如实回执失败。
                  var tries = 0;
                  function attempt() {
                    tries++;
                    var b = null;
                    try {
                      b = Array.from(document.querySelectorAll('button'))
                        .find(function (x) { return (x.getAttribute('aria-label') || '').includes('发送消息'); });
                    } catch (e) {}
                    if (b && !b.disabled) {
                      try { b.click(); } catch (e) {}
                      if (onDone) onDone(true);
                    } else if (tries >= 20) {
                      if (onDone) onDone(false);
                    } else {
                      sched(attempt, 150);
                    }
                  }
                  sched(attempt, 120);
                }
                function submitPending(pending) {
                  domSend(pending.text, function (sent) {
                    rpc('floatwindow.promptAck', { id: pending.id, sent: sent });
                  });
                }
                // 流式快循环：running 或尾部增长期间只读页面 DOM（零 RPC），~450ms
                // 一拍推送增量快照；连续 5 拍无变化（约 2.2s）即停止并做一次全量
                // 校准，空闲恢复 2s 全量节奏。
                // 是否仍在生成：发送按钮在生成期间会变成「停止生成」；辅以 DOM 尾部近期增长。
                // 不再像旧实现那样把 running 写死 true（回合结束后繁忙态会一直卡住）。
                function isRunning() {
                  try {
                    var b = Array.from(document.querySelectorAll('button')).find(function (x) {
                      var a = x.getAttribute('aria-label') || '';
                      return a.indexOf('停止生成') >= 0 || a.indexOf('停止') >= 0;
                    });
                    if (b) return true;
                  } catch (e) {}
                  return false;
                }
                function pushDomOnly() {
                  activeSid = currentUiSessionId() || activeSid;
                  if (!activeSid) return false;
                  var messages = readDomMessages(4000);
                  clearLiveIfCaughtUp(messages);
                  applyLiveOverlay(messages);
                  if (!messages.length) return false;
                  var now = Date.now();
                  var tail = messages[messages.length - 1];
                  var sig = messages.length + '|' + tail.role + '|' +
                    tail.text.slice(-100) + '|' + (tail.thinking || '').slice(-100);
                  var running = isRunning() || liveActive || (lastDomChangeAt > 0 && now - lastDomChangeAt < 1500);
                  if (sig === lastDomSignature && running === lastDomRunning) return false;
                  var changed = sig !== lastDomSignature;
                  lastDomSignature = sig;
                  lastDomRunning = running;
                  if (changed) lastDomChangeAt = now;
                  post('floatwindow.session', {
                    sessionId: activeSid, title: lastTitle, running: running,
                    messages: messages, prompts: readPendingPrompts(), ts: now,
                  }).catch(function () {});
                  return changed;
                }
                function startFastLoop() {
                  if (fastTimer) return;
                  var idleBeats = 0;
                  fastTimer = every(function () {
                    if (pushDomOnly()) idleBeats = 0; else idleBeats++;
                    if (idleBeats >= 5) {
                      fastTimer();
                      fastTimer = null;
                      pushSnapshot();
                    }
                  }, 450);
                }
                function pushSnapshot() {
                  // 会话归属以 DSHA 页面当前会话为准，绝不自行创建会话。
                  activeSid = currentUiSessionId() || activeSid;
                  if (!activeSid) {
                    // 前台空白态：明确告知原生显示空态，不创建任何会话。
                    post('floatwindow.session', {
                      sessionId: '', title: '', running: false, messages: [],
                      prompts: readPendingPrompts(), ts: Date.now(),
                    }).catch(function () {});
                    return;
                  }
                  if (inFlight) return;
                  inFlight = true;
                  Promise.all([
                    rpc('session.list', {}),
                    rpc('session.history', { sessionId: activeSid }),
                    rpc('floatwindow.pendingPrompt', {}),
                  ]).then(function (results) {
                    inFlight = false;
                    var listValue = results[0] && results[0].result && results[0].result.value;
                    var list = (listValue && (listValue.items || listValue.sessions || listValue.entries)) || [];
                    var s = null;
                    for (var i = 0; i < list.length; i++) {
                      if (list[i].sessionId === activeSid || list[i].id === activeSid) { s = list[i]; break; }
                    }
                    if (!s && list.length) s = list[0];
                    var title = (s && (s.title || s.name)) || lastTitle;
                    if (!title || title === 'null') title = '会话 ' + activeSid.slice(0, 8);
                    lastTitle = title;
                    var running = !!(s && (s.running || s.phase === 'running'));
                    var hv = results[1] && results[1].result && results[1].result.value;
                    var events = (hv && hv.events) || [];
                    // 页面 DOM 是思维链 + 正文的权威来源（Worker 历史事件可能不含 reasoning）。
                    // 优先用 DOM 消息（含 reasoning/thinking），历史事件仅作 DOM 尚未渲染时的回退。
                    var domMessages = readDomMessages();
                    var messages = domMessages.length ? domMessages : foldMessages(events);
                    var tailSeq = events.length ? (events[events.length - 1].event || {}).seq || 0 : 0;
                    var tail = messages.length ? messages[messages.length - 1] : null;
                    // 签名取尾部后缀而非前缀：流式增长发生在末尾，前缀在超过
                    // 60 字符后就冻结，会导致推送被误判为无变化。
                    var tailText = tail ? tail.text.slice(-60) : '';
                    var tailThinking = tail && tail.thinking ? tail.thinking.slice(-60) : '';
                    // 思维链流式增长也要触发推送，否则悬浮窗只在最终答案落库后刷新。
                    var prompts = readPendingPrompts();
                    var promptSig = prompts.map(function (p) { return p.id + ':' + p.body.length; }).join('~');
                    var signature = activeSid + '|' + tailSeq + '|' + messages.length + '|' + tailText + '|' + tailThinking + '|' + promptSig;
                    var now = Date.now();
                    // DOM 增量刚推过时，即使 session.list 的 running 标志滞后，也保持
                    // running=true，避免全量快照每 2s 把流式状态短暂压回空闲导致「思考中」闪烁。
                    var domStreaming = lastDomChangeAt > 0 && (now - lastDomChangeAt < 1500);
                    running = running || domStreaming;
                    if (signature !== lastSignature) lastTailChangeAt = now;
                    if (signature !== lastSignature || now - lastPushAt > 6000) {
                      lastSignature = signature;
                      lastPushAt = now;
                      post('floatwindow.session', {
                        sessionId: activeSid, title: title, running: running,
                        messages: messages, style: readStyleTokens(), prompts: prompts, ts: now,
                      }).catch(function () {});
                    }
                    // 流式中启动 DOM 快循环：running 标志不可靠时，尾部 8s 内
                    // 变过也视为仍在流式；两条循环互不干扰（快循环零 RPC）。
                    if (running || now - lastTailChangeAt < 8000) startFastLoop();
                    // floatwindow.* 直连 DesktopBridge，resolve 的是裸 payload；
                    // session.* 走 Worker，包在 {result:{value}} 信封里。两种都兼容。
                    var pendingRaw = results[2];
                    var pending = (pendingRaw && pendingRaw.result && pendingRaw.result.value)
                      ? pendingRaw.result.value : pendingRaw;
                    if (pending && pending.pending && pending.text) submitPending(pending);
                  }).catch(function () { inFlight = false; });
                }
                window.__DSH_FLOAT_SESSION_TRACKER__ = true;
                // 原生在后台主动调用此 pulse，规避 WebView 后台定时器节流。
                window.__DSH_FLOAT_PULSE__ = function () {
                  kick();
                  wrapTransport();
                  pushSnapshot();
                };
                // 原生在展开/繁忙时每 ~250ms 调一次：只读页面 DOM 的零 RPC 增量推送。
                // 后台 WebView 的定时器会被系统节流，靠页面自己的快循环会停流，
                // 所以由原生线程主动驱动，保证悬浮窗输出框跟着真实增量走。
                // 同时顺带取一次待发消息：后台节流时页面 2s 的全量轮询可能很久才跑，
                // 悬浮窗/通知回复排队的消息不能等它。
                var streamPendingInFlight = false;
                function consumePendingPrompt() {
                  if (streamPendingInFlight) return;
                  streamPendingInFlight = true;
                  rpc('floatwindow.pendingPrompt', {}).then(function (raw) {
                    streamPendingInFlight = false;
                    var pending = (raw && raw.result && raw.result.value) ? raw.result.value : raw;
                    if (pending && pending.pending && pending.text) submitPending(pending);
                  }).catch(function () { streamPendingInFlight = false; });
                }
                window.__DSH_FLOAT_STREAM__ = function () {
                  kick();
                  try { wrapTransport(); } catch (e) {}
                  try { consumePendingPrompt(); } catch (e) {}
                  try { return pushDomOnly(); } catch (e) { return false; }
                };
                // 作答结果如实回传悬浮窗（成功才清空输入）。
                function answerAck(id, ok) {
                  try { rpc('floatwindow.answerAck', { id: id, ok: !!ok }).catch(function () {}); } catch (e) {}
                }
                // 卡片动作按钮列表：与 readPendingPrompts 的选项口径完全一致，
                // 保证「选项下标」与「实际点击的按钮」不会错位。
                function cardActionButtons(card, kind) {
                  if (kind === 'question') {
                    var box = card.querySelector('[role="group"], [role="radiogroup"]');
                    return box ? Array.prototype.slice.call(box.querySelectorAll('button')) : [];
                  }
                  var detail = card.querySelector('[data-approval-scroll]');
                  return Array.prototype.slice.call(card.querySelectorAll('button'))
                    .filter(function (x) { return !detail || !detail.contains(x); });
                }
                function findCard(id) {
                  var sep = String(id).indexOf(':');
                  if (sep <= 0) return null;
                  var kind = String(id).slice(0, sep);
                  var key = String(id).slice(sep + 1);
                  var attr = kind === 'question' ? 'data-question-key' : 'data-approval-key';
                  var card = null;
                  try { card = document.querySelector('[' + attr + '="' + CSS.escape(key) + '"]'); }
                  catch (e) { card = document.querySelector('[' + attr + ']'); }
                  return card ? { card: card, kind: kind } : null;
                }
                // 悬浮窗里点了确认框的某个选项 → 在页面里点同一个按钮。
                // 真正作答必须发生在 DSH 主对话的卡片上，宿主不做任何伪造。
                // 回答区提交：勾选选项 → 填自由文本 → 点提交。
                window.__DSH_FLOAT_ANSWER__ = function (id, labelsRaw, text) {
                  try {
                    if (!id) return false;
                    var labels = String(labelsRaw || '').split('\u0001').filter(function (x) { return !!x; });
                    var found = findCard(id);
                    if (!found) { answerAck(id, false); return false; }
                    var card = found.card, kind = found.kind;

                    if (kind === 'approval') {
                      // 审批：点动作按钮本身就是回答，没有单独的提交按钮。
                      var abtns = cardActionButtons(card, kind);
                      for (var i = 0; i < abtns.length; i++) {
                        var al = (abtns[i].textContent || '').trim();
                        if (labels.indexOf(al) >= 0) {
                          try { abtns[i].click(); answerAck(id, true); } catch (e2) { answerAck(id, false); }
                          return true;
                        }
                      }
                      answerAck(id, false);
                      return false;
                    }

                    // 选择卡：先勾选项（React 状态异步更新，提交必须等一拍；用调度器，后台不停）。
                    var optsBox = card.querySelector('[role="group"], [role="radiogroup"]');
                    var btns = optsBox ? Array.prototype.slice.call(optsBox.querySelectorAll('button')) : [];
                    for (var j = 0; j < btns.length; j++) {
                      var lb = (btns[j].textContent || '').trim();
                      if (labels.indexOf(lb) >= 0) { try { btns[j].click(); } catch (e3) {} }
                    }
                    sched(function () {
                      if (text) {
                        var field = card.querySelector('textarea, input[type="text"], [contenteditable="true"]');
                        if (field) {
                          try { field.focus(); } catch (e4) {}
                          try {
                            var sel = window.getSelection();
                            var range = document.createRange();
                            range.selectNodeContents(field);
                            sel.removeAllRanges();
                            sel.addRange(range);
                            document.execCommand('insertText', false, text);
                          } catch (e5) {}
                        }
                      }
                      sched(function () {
                        // 提交按钮：卡片里最后一个不在选项容器内的按钮。
                        var all = Array.prototype.slice.call(card.querySelectorAll('button'));
                        var submit = null;
                        for (var k = all.length - 1; k >= 0; k--) {
                          if (!optsBox || !optsBox.contains(all[k])) { submit = all[k]; break; }
                        }
                        var ok = false;
                        if (submit && !submit.disabled) { try { submit.click(); ok = true; } catch (e6) {} }
                        answerAck(id, ok);
                      }, 220);
                    }, 220);
                    return true;
                  } catch (e) { answerAck(id, false); return false; }
                };
                window.__DSH_FLOAT_RESPOND__ = function (id, index) {
                  try {
                    if (!id) return false;
                    var found = findCard(id);
                    if (!found) { answerAck(id, false); return false; }
                    // 与选项列表同口径取按钮，杜绝下标错位点错按钮。
                    var buttons = cardActionButtons(found.card, found.kind);
                    var btn = buttons[index];
                    if (!btn || btn.disabled) { answerAck(id, false); return false; }
                    btn.click();
                    answerAck(id, true);
                    return true;
                  } catch (e) { answerAck(id, false); return false; }
                };
                // ---- 插件 API v1：window.DSHFloatWindow ----
                // DSH 插件（页面上下文）可通过该对象控制悬浮窗、发送消息、显示临时提示并订阅事件。
                // 所有调用都走 floatwindow.* 桥 → DesktopBridge → FloatWindowService.call，
                // 与 dshctl float 及 Worker RPC 共用同一套原生实现和权限边界。
                window.DSHFloatWindow = (function () {
                  var listeners = [];
                  var since = 0;
                  var pollTimer = null;
                  var statusSynced = false;
                  function unwrap(res) {
                    if (res && res.result && res.result.value) return res.result.value;
                    return res || { ok: false, error: { code: 'NO_RESPONSE', message: '宿主无响应' } };
                  }
                  function invoke(op, args) {
                    return rpc('floatwindow.' + op, args || {}).then(unwrap).catch(function (e) {
                      return { ok: false, error: { code: 'BRIDGE_ERROR', message: String((e && e.message) || e) } };
                    });
                  }
                  function emit(evt) {
                    var copy = listeners.slice();
                    for (var i = 0; i < copy.length; i++) {
                      try { copy[i](evt); } catch (e) {}
                    }
                  }
                  function poll() {
                    if (!listeners.length) return;
                    invoke('events', { since: since }).then(function (r) {
                      if (!r || !r.ok) return;
                      if (typeof r.seq === 'number') since = Math.max(since, r.seq);
                      var list = r.events || [];
                      for (var i = 0; i < list.length; i++) emit(list[i]);
                    });
                  }
                  function ensurePolling() {
                    if (pollTimer || !listeners.length) return;
                    pollTimer = setInterval(poll, 1200);
                    if (!statusSynced) {
                      statusSynced = true;
                      invoke('status', {}).then(function (r) {
                        if (r && r.ok && typeof r.revision === 'number') since = Math.max(since, r.revision);
                      }).then(poll, poll);
                    } else {
                      poll();
                    }
                  }
                  function off(fn) {
                    var idx = listeners.indexOf(fn);
                    if (idx >= 0) listeners.splice(idx, 1);
                    if (!listeners.length && pollTimer) {
                      clearInterval(pollTimer);
                      pollTimer = null;
                    }
                  }
                  function on(fn) {
                    if (typeof fn !== 'function') return function () {};
                    listeners.push(fn);
                    ensurePolling();
                    return function () { off(fn); };
                  }
                  return {
                    version: 1,
                    capabilities: function () { return invoke('capabilities'); },
                    status: function () { return invoke('status'); },
                    show: function () { return invoke('show'); },
                    hide: function () { return invoke('hide'); },
                    toggle: function () { return invoke('toggle'); },
                    expand: function () { return invoke('expand'); },
                    collapse: function () { return invoke('collapse'); },
                    send: function (text) { return invoke('send', { text: String(text == null ? '' : text) }); },
                    notify: function (text, ttlMs) {
                      return invoke('notify', { text: String(text == null ? '' : text), ttlMs: ttlMs || 4000 });
                    },
                    clearNotice: function () { return invoke('clearNotice'); },
                    events: function (fromSeq) { return invoke('events', { since: fromSeq || 0 }); },
                    on: on,
                    off: off,
                    onEvent: on,
                    offEvent: off
                  };
                })();
                // transport 在 boot 完成后才就绪，持续探测直到包装成功；包装后推会话与消息。
                // 探测保持 1s（启动阶段尽快包装），全量快照降为 2s 一次：每次 3 个 RPC，
                // 稳态由 3 个/秒降到约 1.5 个/秒；原生 pulse 仍可随时立即刷新会话与待审批提示。
                var floatPollTick = 0;
                every(function () {
                  wrapTransport();
                  if (++floatPollTick % 2 !== 0) return;
                  if (window.__DSH_TRANSPORT__ && window.__DSH_TRANSPORT__.__dshFloatWrapped) {
                    pushSnapshot();
                  }
                }, 1000);
              })();
              window.__DSH_NATIVE_DISPATCH__ = function(raw){
                try {
                  const msg = JSON.parse(raw);
                  if (msg.type === 'device.permission.result') {
                    if (window.__DSH_DISABLE_SETTINGS_PANELS__) return;
                    var pp = document.querySelector('[data-dsh-permissions-panel]');
                    if (pp) permPanelRefresh(pp);
                    return;
                  }
                  if (msg.type === 'plugin.install.progress') {
                    var handler = window.__DSHA_PLUGIN_PROGRESS__;
                    if (typeof handler === 'function') {
                      try { handler((msg.payload && msg.payload.line) || ''); } catch (e) { console.error(e); }
                    }
                    return;
                  }
                  if (msg.type === 'plugin.recovery.disabled') {
                    try { if (typeof window.__DSH_PLUGIN_RECOVERY_REFRESH__ === 'function') window.__DSH_PLUGIN_RECOVERY_REFRESH__(); } catch (e) { console.error(e); }
                    return;
                  }
                  if (msg.type === 'oauth.result') {
                    var oauthPayload = (msg.payload && msg.payload.payload) || msg.payload || {};
                    document.body.setAttribute('data-oauth-result', oauthPayload.ok ? 'ok' : 'fail');
                    var toast = document.createElement('div');
                    toast.setAttribute('data-dsh-oauth-toast', '1');
                    toast.style.cssText = 'position:fixed;left:16px;bottom:16px;z-index:2147483000;max-width:420px;background:' +
                      (oauthPayload.ok ? '#1b7f4b' : '#9b2c2c') + ';color:#fff;padding:10px 14px;border-radius:8px;font-size:13px;box-shadow:0 4px 16px rgba(0,0,0,.25);';
                    toast.textContent = oauthPayload.ok ? ('登录成功' + (oauthPayload.user && oauthPayload.user.name ? '：' + oauthPayload.user.name : '')) : ('登录失败：' + (oauthPayload.message || oauthPayload.reason || '未知原因'));
                    document.body.appendChild(toast);
                    setTimeout(function(){ if (toast.parentNode) toast.parentNode.removeChild(toast); }, 7000);
                    return;
                  }
                  if (msg.type !== 'bridge.response') return;
                  // DesktopBridge.resolve() 把 id/ok/payload 放在 payload 内层信封里。
                  const env = msg.payload || {};
                  const id = msg.id || env.id;
                  const p = pending.get(id);
                  if (!p) return;
                  pending.delete(id);
                  env.ok ? p.resolve(env.payload) : p.reject(new Error((env.error && env.error.message) || 'bridge error'));
                } catch(e) { console.error(e); }
              };
              // 页面重载窗口内原生侧发出的事件先暂存在 window 上，注入完成后补投，
              // 避免权限结果等一次性事件丢失。
              try {
                var queued = window.__DSH_NATIVE_EVENT_QUEUE__ || [];
                window.__DSH_NATIVE_EVENT_QUEUE__ = [];
                for (var qi = 0; qi < queued.length; qi++) window.__DSH_NATIVE_DISPATCH__(queued[qi]);
              } catch (e) { console.error(e); }

        """

        /**
         * 桥接脚本第二段：dshDesktop 契约（fileActions / browser / keyboard / updates ...）。
         * 拆成三段在运行时拼接：Kotlin 会把单个超长 const 折成 JVM 64KB UTF-8 常量字段，
         * 编译期直接失败（ByteVector.encodeUtf8）。内容与注入顺序与拆分前完全一致。
         */
        private const val INJECT_BRIDGE_JS_A2 = """
              function unsupported(name, value){ return async () => (value !== undefined ? value : { unsupported: true, name }); }
              const listeners = { shortcuts: new Set(), updates: new Set(), channel: new Set() };
              window.dshDesktop = {
                protocolVersion: 1,
                fileActions: {
                  // DSH 原生文件菜单（长按文件/图片 → 另存为…、下载）最终落到这里。
                  // 上游 BrowserFileActions 在 source.read 存在时给的是 blob: URL，
                  // 原生 DownloadManager 只认 http/https，data: 之外的协议会直接抛
                  // Java 异常 —— 表现为「另存为点了没反应」。这里按来源分流：
                  //   blob:/data: → 页面读出字节，以 base64 交给原生（原生再走 SAF 另存为）；
                  //   http(s)     → 原生自己取（同源时带本机 token），避免页面 CORS 与大文件 base64。
                  save: async (request) => {
                    const req = request || {};
                    const mode = req.mode === 'saveAs' ? 'saveAs' : 'download';
                    const url = String(req.url || '');
                    const base = { mode: mode, url: url };
                    if (req.name !== undefined) base.name = req.name;
                    if (req.mediaType !== undefined) base.mediaType = req.mediaType;
                    if (url.startsWith('blob:') || url.startsWith('data:')) {
                      const response = await fetch(url);
                      if (!response.ok) throw new Error('Original file unavailable');
                      const bytes = new Uint8Array(await response.arrayBuffer());
                      if (bytes.byteLength > 96 * 1024 * 1024) throw new Error('File too large to save on device');
                      let binary = '';
                      const CHUNK = 0x8000;
                      for (let i = 0; i < bytes.length; i += CHUNK) {
                        binary += String.fromCharCode.apply(null, bytes.subarray(i, i + CHUNK));
                      }
                      base.bytesBase64 = btoa(binary);
                      return post('file.save', base);
                    }
                    const headers = {};
                    try {
                      if (new URL(url).origin === location.origin && window.__DSH_LOCAL_TOKEN__) {
                        headers['X-Dsh-Local-Token'] = window.__DSH_LOCAL_TOKEN__;
                      }
                    } catch (e) {}
                    base.headers = headers;
                    return post('file.save', base);
                  },
                  readClipboardImage: (url) => post('clipboard.readImage', {url}).then(r => {
                    if (!r || !r.bytesBase64) return { bytes: new Uint8Array(), mediaType: '' };
                    const bin = atob(r.bytesBase64); const bytes = new Uint8Array(bin.length);
                    for (let i=0;i<bin.length;i++) bytes[i]=bin.charCodeAt(i);
                    return { bytes, mediaType: r.mediaType || 'image/*' };
                  })
                },
                browser: { acquire: async()=>({ lease: 'android', partition: 'android' }), release: async()=>{}, onOpenRequested: ()=>()=>{} },
                fileDrag: { prepare: async()=>undefined, cancel: ()=>{}, start: async()=>false, release: ()=>{} },
                keyboard: { closeWindow: (rev)=>post('window.close',{rev}), subscribe: (fn)=>{ listeners.shortcuts.add(fn); return ()=>listeners.shortcuts.delete(fn); } },
                // 上游 DesktopShortcutsApi 期望 ShortcutConfigSnapshot {revision,sequence,document,status,error,usingDefaults}；
                // 旧 stub 返回 {definitions,bindings,revision} 会让 snapshot.sequence 为 undefined（配置永不生效），
                // 且 edit 结果缺 snapshot 字段导致 result.snapshot.sequence 直接 TypeError。Android 无桌面快捷键持久化：
                // 读返回「就绪 + 全默认」快照，写如实返回 write-failed（形状与上游 ShortcutSaveResult 一致）。
                shortcuts: {
                  snapshot: () => ({ revision: 'android-no-preference', sequence: 0, document: { schemaVersion: 1, profiles: {} }, status: 'ready', error: null, usingDefaults: true }),
                  get: async (defs) => window.dshDesktop.shortcuts.snapshot(),
                  edit: async (edit, rev) => ({ status: 'write-failed', snapshot: window.dshDesktop.shortcuts.snapshot() }),
                  recording: async () => {},
                  subscribe: (fn)=>{ listeners.shortcuts.add(fn); return ()=>listeners.shortcuts.delete(fn); }
                },
                deviceInfo: () => post('device.info').then(r=>r && r.value ? r.value : ''),
                updates: {
                  // 上游 DesktopChannelState 要求 {channel, packagedChannel, changing}；DesktopChannelChangeResult
                  // 要求 {kind:'applied'|'unchanged'|'failed', state, reason?}。旧 stub 的 {channel:'stable'} 与
                  // {ok:false,...} 形状都会让 UI 状态机拿到 undefined 字段。Android 无应用内更新通道：
                  // 读恒为 stable 且不在切换中，选另一通道时如实返回 failed/apply。
                  channels: {
                    get: async()=>({ channel:'stable', packagedChannel:'stable', changing:false }),
                    set: async(c)=>({ kind:'failed', state:{ channel:'stable', packagedChannel:'stable', changing:false }, reason:'apply' }),
                    subscribe: (fn)=>{ listeners.channel.add(fn); return ()=>listeners.channel.delete(fn); }
                  },
                  status: async()=>({phase:'idle'}),
                  open: async()=>post('settings.openAppDetails',{}),
                  subscribe: (fn)=>{ listeners.updates.add(fn); return ()=>listeners.updates.delete(fn); }
                },
                // 系统浏览器入口：DSH 原生登录按桌面模式走 <a href>；授权页必须离开
                // WebView 打开，否则回环回调打不到 127.0.0.1:3080 的宿主路由。
                openExternal: (url)=>post('open.external',{url:String(url)})
              };
              window.__DSH_DIRECTORY_PICKER__ = { pick: () => post('directory.pick',{}).then(r => r && r.path ? r.path : null) };
              // 宿主路径桥：把「用户在系统文件选择器里选中的那个文件」的真实路径交回页面。
              // 之前这里恒定返回 /storage/emulated/0，导致任何被选中的文件都被当成
              // 共享存储根目录本身：relativizeToCwd 得到空相对路径，引用变成目录名，
              // 侧栏文件/会话标题出现 "@/storage/emulated/0"，工具再按该路径读文件必然 not found。
              // 现在由原生把本次选择的确切文件路径登记进来，页面按 name 查回。
              window.__DSH_HOST_PATHS__ = { pathFor: (file) => (file && file.name ? window.__DSH_PICKED_PATHS__ && window.__DSH_PICKED_PATHS__[file.name] : '') || '' };
              window.__DSH_LOCALE__ = {
                read: () => post('boot.ready.get',{}).then(r => ({
                  languages: (r && Array.isArray(r.languages) && r.languages.length) ? r.languages : [navigator.language || 'zh-CN'],
                  preference: (r && r.preference) ? r.preference : null
                })),
                onChange: (locale) => post('locale.changed',{locale})
              };
              window.__DSH_DEVICE_ADMIN__ = {
                status: async()=>post('device.admin.status',{}),
                request: async()=>post('settings.openDeviceAdmin',{})
              };
              window.__DSH_WIRELESS_ADB__ = {
                enable: async()=>post('device.wirelessAdb.enable',{}),
                status: async()=>post('device.wirelessAdb.status',{})
              };
              // 模型配置完全走 DSH 原生设置（settings.* / credentials.*），不注入任何面板或全局对象。
              window.dshOnboarding = { hasApiKey: async()=>false, setActive: async()=>{} };
              window.dshPlatform = { open: async()=>post('settings.openAppDetails',{}), setBounds: async()=>{}, close: async()=>{} };
              window.__DSH_HOST_MODE__ = { usePreview: (on) => post('host.usePreview',{on:!!on}) };
              window.__DSH_ACCOUNT__ = {
                status: () => post('account.status',{}),
                signIn: (email, password) => post('account.signIn',{email,password}),
                startDeviceCode: () => post('account.startDeviceCode',{}),
                pollDeviceCode: (code) => post('account.pollDeviceCode',{deviceCode:code}),
                signOut: () => post('account.signOut',{}),
                setApiKey: (key) => post('account.setApiKey',{key}),
                oauthStart: () => post('account.oauthStart',{}),
                oauthStatus: () => post('account.oauthStatus',{}),
                oauthCancel: () => post('account.oauthCancel',{}),
                oauthSignOut: () => post('account.oauthSignOut',{})
              };
              if (!window.__DSH_BOOT_READY__) window.__DSH_BOOT_READY__ = Promise.withResolvers ? Promise.withResolvers() : null;
              // ---- 插件加载失败恢复层 ----
              // Worker boot 失败时 connectWorkerHost 会 reject __DSH_BOOT_READY__，
              // 页面只剩 "Failed to load plugins"，没有 DSH UI 可操作。这里在桥注入
              // 阶段就挂上恢复层：只用 DshAndroidBridge / 同源带 token RPC，不依赖
              // Worker、客户端 bundle 或 DSH 的 React 界面。
              function dshRecoveryRpc(type, payload) {
                try {
                  if (window.DshAndroidBridge && window.DshAndroidBridge.postMessage) return post(type, payload);
                } catch (e) {}
                var token = window.__DSH_LOCAL_TOKEN__ || '';
                var rpcId = 'recover-' + Date.now() + '-' + Math.random();
                return fetch('/api/' + type, {
                  method: 'POST',
                  headers: { 'content-type': 'application/json', 'X-Dsh-Local-Token': token },
                  body: JSON.stringify({ type: 'client-request', rpcId: rpcId, method: type, payload: payload || {} })
                }).then(function (r) { return r.json(); }).then(function (env) {
                  var result = env && env.result;
                  if (!result || result.ok === false) {
                    throw new Error((result && result.error && result.error.message) || ('RPC ' + type + ' 失败'));
                  }
                  return result;
                });
              }
              function dshRecoveryEl(tag, css, text) {
                var e = document.createElement(tag);
                if (css) e.style.cssText = css;
                if (text !== undefined && text !== null) e.textContent = String(text);
                return e;
              }
              function dshRecoveryStatus(card, text) {
                var node = card.querySelector('[data-dsh-recovery-status]');
                if (node) node.textContent = text;
              }
              function dshRecoveryHide() {
                var box = document.querySelector('[data-dsh-plugin-recovery]');
                if (box && box.parentNode) box.parentNode.removeChild(box);
                var chip = document.querySelector('[data-dsh-plugin-recovery-chip]');
                if (!chip) {
                  chip = dshRecoveryEl('button', 'position:fixed;right:12px;bottom:12px;z-index:2147483100;background:#9b2c2c;color:#fff;border:0;border-radius:18px;padding:8px 14px;font-size:13px;box-shadow:0 3px 12px rgba(0,0,0,.3);', '插件恢复');
                  chip.setAttribute('data-dsh-plugin-recovery-chip', '1');
                  chip.onclick = function () { window.__DSH_PLUGIN_RECOVER__.show(); };
                  document.body && document.body.appendChild(chip);
                }
                chip.style.display = '';
              }
              function dshRecoveryNotice(disabled) {
                if (!document.body) return;
                var names = disabled.map(function (d) { return d.name || d.id; }).join('、');
                var bar = dshRecoveryEl('div', 'position:fixed;left:12px;right:12px;top:12px;z-index:2147483400;max-width:560px;margin:auto;background:#14532d;color:#fff;padding:12px 14px;border-radius:10px;font-size:13px;line-height:20px;box-shadow:0 4px 18px rgba(0,0,0,.3);',
                  '已停用：' + names + '，已恢复。');
                bar.setAttribute('data-dsh-recovery-notice', '1');
                var close = dshRecoveryEl('button', 'float:right;border:0;background:transparent;color:#fff;font-size:16px;cursor:pointer;', '×');
                close.onclick = function () { if (bar.parentNode) bar.parentNode.removeChild(bar); };
                bar.insertBefore(close, bar.firstChild);
                document.body.appendChild(bar);
                setTimeout(function () { if (bar.parentNode) bar.parentNode.removeChild(bar); }, 12000);
              }
              function dshRecoveryDisable(card, id, reason) {
                dshRecoveryStatus(card, '正在停用…');
                dshRecoveryRpc('plugin.disable', { id: id, reason: reason }).then(function (r) {
                  dshRecoveryStatus(card, '已停用，正在恢复');
                  setTimeout(function () { location.reload(); }, 500);
                }, function (e) {
                  dshRecoveryStatus(card, '停用失败，请重试');
                });
              }
              function dshRecoveryAuto(card, info) {
                var items = (info && info.items) || [];
                var suspects = (info && info.suspectIds) || [];
                var byTime = items.slice().sort(function (a, b) {
                  return (b.installedAt || 0) - (a.installedAt || 0);
                }).map(function (x) { return x.id; });
                var ordered = suspects.concat(byTime);
                var seen = {};
                var candidates = [];
                for (var i = 0; i < ordered.length; i++) {
                  var id = typeof ordered[i] === 'string' ? ordered[i] : ordered[i].id;
                  if (id && !seen[id]) { seen[id] = 1; candidates.push(id); }
                }
                candidates = candidates.slice(0, 3);
                var tries = 0;
                try { tries = parseInt(sessionStorage.getItem('dshRecoveryAutoTries') || '0', 10) || 0; } catch (e) {}
                if (tries >= candidates.length) {
                  dshRecoveryStatus(card, '请手动停用剩余插件');
                  return;
                }
                var target = candidates[tries];
                try { sessionStorage.setItem('dshRecoveryAutoTries', String(tries + 1)); } catch (e) {}
                dshRecoveryDisable(card, target, '自动恢复第 ' + (tries + 1) + ' 次（最多 3 次）');
              }
              function dshRecoveryShow(info, errorText) {
                if (!document.body) {
                  document.addEventListener('DOMContentLoaded', function () { dshRecoveryShow(info, errorText); }, { once: true });
                  return;
                }
                var old = document.querySelector('[data-dsh-plugin-recovery]');
                if (old && old.parentNode) old.parentNode.removeChild(old);
                var chip = document.querySelector('[data-dsh-plugin-recovery-chip]');
                if (chip && chip.parentNode) chip.parentNode.removeChild(chip);
                var items = (info && info.items) || [];
                var suspects = {};
                var suspectIds = (info && info.suspectIds) || [];
                for (var s = 0; s < suspectIds.length; s++) suspects[suspectIds[s]] = true;
                var confidence = (info && info.confidence) || 'none';
                var hint = (info && info.hint) || '';
                var box = dshRecoveryEl('div', 'position:fixed;inset:0;z-index:2147483200;display:flex;align-items:center;justify-content:center;padding:16px;box-sizing:border-box;overflow:auto;background:rgba(8,10,14,.78);');
                box.setAttribute('data-dsh-plugin-recovery', '1');
                var card = dshRecoveryEl('div', 'width:100%;max-width:600px;max-height:92vh;overflow:auto;box-sizing:border-box;background:#fff;color:#111;padding:20px;border-radius:14px;box-shadow:0 10px 40px rgba(0,0,0,.4);font-family:system-ui,sans-serif;');
                card.appendChild(dshRecoveryEl('div', 'font-size:18px;font-weight:600;margin-bottom:10px;', '插件加载失败'));
                card.appendChild(dshRecoveryEl('div', 'font-size:13px;line-height:20px;margin-bottom:10px;color:#555;', '可停用问题插件后恢复。'));
                var list = dshRecoveryEl('div', 'border-top:1px solid #eee;margin-top:8px;');
                if (!items.length) list.appendChild(dshRecoveryEl('div', 'font-size:13px;color:#666;padding:12px 0;', '没有可停用的插件。'));
                for (var k = 0; k < items.length; k++) {
                  (function (item) {
                    var row = dshRecoveryEl('div', 'display:flex;align-items:center;gap:10px;padding:10px 0;border-bottom:1px solid #f0f0f0;');
                    var infoBox = dshRecoveryEl('div', 'flex:1;min-width:0;');
                    infoBox.appendChild(dshRecoveryEl('div', 'font-size:13px;font-weight:500;word-break:break-all;', (item.name || item.id) + (suspects[item.id] ? '  [可疑]' : '')));
                    infoBox.appendChild(dshRecoveryEl('div', 'font-size:11px;color:#777;word-break:break-all;', item.id));
                    var btn = dshRecoveryEl('button', 'flex:none;border:1px solid #c62828;background:#c62828;color:#fff;border-radius:16px;padding:6px 12px;font-size:12px;cursor:pointer;', '停用');
                    btn.setAttribute('type', 'button');
                    btn.onclick = function () { dshRecoveryDisable(card, item.id, '用户通过恢复面板停用'); };
                    row.appendChild(infoBox); row.appendChild(btn);
                    list.appendChild(row);
                  })(items[k]);
                }
                card.appendChild(list);
                var status = dshRecoveryEl('div', 'font-size:12px;color:#444;min-height:18px;margin:10px 0;');
                status.setAttribute('data-dsh-recovery-status', '1');
                card.appendChild(status);
                var actions = dshRecoveryEl('div', 'display:flex;flex-wrap:wrap;gap:8px;margin-top:4px;');
                function action(label, css, fn) {
                  var b = dshRecoveryEl('button', 'border-radius:18px;padding:8px 14px;font-size:13px;cursor:pointer;' + css, label);
                  b.setAttribute('type', 'button'); b.onclick = fn; actions.appendChild(b);
                }
                action('自动恢复', 'border:1px solid #1565c0;background:#1565c0;color:#fff;', function () { dshRecoveryAuto(card, info); });
                action('停用全部', 'border:1px solid #c62828;background:transparent;color:#c62828;', function () {
                  dshRecoveryStatus(card, '正在停用…');
                  dshRecoveryRpc('plugin.recover', { all: true, reason: '恢复中心：停用全部插件', maxAttempts: 50 }).then(function () {
                    dshRecoveryStatus(card, '已停用，正在恢复');
                    setTimeout(function () { location.reload(); }, 500);
                  }, function (e) { dshRecoveryStatus(card, '停用失败，请重试'); });
                });
                action('重新加载', 'border:1px solid #888;background:transparent;color:#333;', function () { location.reload(); });
                action('收起', 'border:1px solid #ccc;background:transparent;color:#555;', dshRecoveryHide);
                card.appendChild(actions);
                box.appendChild(card);
                document.body.appendChild(box);
                window.__DSH_PLUGIN_RECOVERY_REFRESH__ = function () { dshRecoveryShow(info, errorText); };
              }
              window.__DSH_PLUGIN_RECOVER__ = {
                show: function () {
                  dshRecoveryRpc('plugin.recovery.status', {}).then(function (info) {
                    dshRecoveryShow(info, (info && info.lastFailure) || '手动打开插件恢复中心');
                  }, function () { dshRecoveryShow({}, '手动打开插件恢复中心'); });
                },
                list: function () { return dshRecoveryRpc('plugin.overlay.list', {}); },
                disable: function (id, reason) { return dshRecoveryRpc('plugin.disable', { id: id, reason: reason || 'JS 恢复接口停用' }); },
                recover: function (args) { return dshRecoveryRpc('plugin.recover', args || {}); },
                status: function () { return dshRecoveryRpc('plugin.recovery.status', {}); },
                reload: function () { location.reload(); }
              };
              function dshAttachBootRecovery() {
                var gate = window.__DSH_BOOT_READY__;
                if (!gate || !gate.promise || gate.__dshRecoveryHooked) return false;
                gate.__dshRecoveryHooked = true;
                gate.promise.then(function () {
                  try { sessionStorage.removeItem('dshRecoveryAutoTries'); } catch (e) {}
                  dshRecoveryRpc('boot.ok', {}).then(function (r) {
                    var disabled = (r && r.disabled) || [];
                    if (disabled.length) dshRecoveryNotice(disabled);
                  }).catch(function () {});
                }, function (err) {
                  var message = (err && err.message) || String(err);
                  window.__DSH_BOOT_ERROR__ = message;
                  dshRecoveryRpc('boot.failed', { message: message }).then(function (info) {
                    dshRecoveryShow(info && info.ok !== false ? info : {}, message);
                  }, function () { dshRecoveryShow({}, message); });
                });
                return true;
              }
              if (!dshAttachBootRecovery()) {
                var dshAttachTries = 0;
                var dshAttachTimer = setInterval(function () {
                  if (dshAttachBootRecovery() || ++dshAttachTries >= 200) clearInterval(dshAttachTimer);
                }, 50);
              }
              // dshDesktopBoot 是桌面宿主启动协议：apps/web/src/main.ts 用它判定是否为桌面宿主。
              // preview 走 Worker tunnel，若此时暴露会让 index 模块走桌面分支、覆盖 __DSH_TRANSPORT__
              // 并提前 resolve 启动门闩（bootstrap 注册尚未入队），直接卡在 Loading plugins。
              if (!(window.__DSH_HOST_MODE_INFO__ && window.__DSH_HOST_MODE_INFO__.preview)) {
                window.dshDesktopBoot = {
                  ready: () => post('boot.ready.get',{}).then(r => ({ injections: [], streamBaseUrl: (r && r.streamBaseUrl) ? r.streamBaseUrl : location.origin })),
                  failed: (m) => post('boot.failed',{message:String(m)})
                };
              }
              // onPageStarted 时 documentElement 可能尚未创建；DOM 相关注入延后到 DOMContentLoaded。
              function installAndroidChrome() {
                var root = document.documentElement;
                if (!root) return false;
                root.dataset.platform = 'android';
                root.dataset.androidLandscape = 'true';
                var style = document.createElement('style');
                style.textContent = 'html[data-platform="android"],html[data-platform="android"] body{background:var(--dsw-alias-bg-base,#fff)!important;overscroll-behavior:none;} html[data-platform="android"] *{-webkit-tap-highlight-color:transparent;}';
                document.head && document.head.appendChild(style);
                // 插件面板「停用/启用」-> 开关。仅作用于 Android 主世界的注入面板，
                // 颜色/圆角/边框全部复用 DSH 设置页 token，不走 Material 原生外观。
                var swStyle = document.createElement('style');
                swStyle.setAttribute('data-dsh-plugin-switch-style', '1');
                swStyle.textContent =
                  'html[data-platform="android"] [data-dsh-plugin-switch]{' +
                    '-webkit-appearance:none;appearance:none;box-sizing:border-box;position:relative;' +
                    'display:inline-block;flex:0 0 auto;width:34px;height:20px;padding:0;margin:0;' +
                    'border:1px solid var(--dsw-alias-border-l3,rgba(128,128,128,.35));' +
                    'border-radius:10px;background:var(--dsw-alias-bg-layer-2,rgba(128,128,128,.28));' +
                    'cursor:pointer;transition:background-color .16s ease,border-color .16s ease;}' +
                  'html[data-platform="android"] [data-dsh-plugin-switch]::after{' +
                    'content:"";position:absolute;top:2px;left:2px;width:14px;height:14px;' +
                    'border-radius:50%;background:var(--dsw-alias-bg-base,#fff);' +
                    'box-shadow:0 1px 2px rgba(0,0,0,.22);transition:transform .16s ease;}' +
                  'html[data-platform="android"] [data-dsh-plugin-switch][aria-checked="true"]{' +
                    'background:var(--dsw-alias-state-brand-primary,#8aa0ff);' +
                    'border-color:var(--dsw-alias-state-brand-primary,#8aa0ff);}' +
                  'html[data-platform="android"] [data-dsh-plugin-switch][aria-checked="true"]::after{' +
                    'transform:translateX(14px);}' +
                  'html[data-platform="android"] [data-dsh-plugin-switch]:disabled{opacity:.55;cursor:default;}' +
                  'html[data-platform="android"] [data-dsh-plugin-switch]:focus-visible{' +
                    'outline:2px solid var(--dsw-alias-state-brand-primary,#8aa0ff);outline-offset:2px;}';
                document.head && document.head.appendChild(swStyle);
                return true;
              }
              if (!installAndroidChrome()) document.addEventListener('DOMContentLoaded', installAndroidChrome, { once: true });

              // ---- Android 设备权限 / 内置插件桥能力 ----
              // __DSH_DISABLE_SETTINGS_PANELS__ === true 时下面所有 DOM 注入逻辑直接 return，
              // 设置对话框完全交给 DSH 原生实现；未设置时注入「设备权限」「内置插件」「关于」
              // 三个内嵌面板，分别用注入 nav / 拦截原生插件条目 / 注入「关于」入口。
              window.__DSH_PERMISSIONS__ = {
                status: () => post('device.permissions.status', {}),
                request: (key) => post('device.permissions.request', { permission: key })
              };
              // 下面几个正则在 observer 的每次设置页扫描中都会用到；提到 IIFE 顶层复用，
              // 无 g 标志、无 lastIndex 状态，匹配语义与原字面量完全一致。
              var RE_OPTIONS = /(^|\s)[^\s]*[-_]options(\s|$)/;
              var RE_HEADER = /(^|\s)[^\s]*[-_](navTitle|header)(\s|$)/;
              var RE_PLUGINS = /^(plugins|plug-ins)$/i;
              var RE_OPTIONS_LOOSE = /[_-]options/;
              var PERM_ROWS = [
                ['accessibility', '无障碍服务'],
                ['deviceAdmin', '设备管理员'],
                ['storage', '文件与存储'],
                ['notifications', '通知'],
                ['camera', '相机'],
                ['microphone', '麦克风'],
                ['media', '媒体文件'],
                ['overlay', '悬浮窗'],
                ['installUnknown', '安装未知应用'],
                ['wirelessAdb', '无线调试提权']
              ];
              function permPanelRender(panel, status) {
                if (window.__DSH_DISABLE_SETTINGS_PANELS__) return;
                var list = panel.querySelector('[data-dsh-perm-list]');
                if (!list) return;
                list.innerHTML = '';
                PERM_ROWS.forEach(function (row) {
                  var key = row[0], label = row[1];
                  var on = !!(status && status[key]);
                  var line = document.createElement('div');
                  line.style.cssText = 'display:flex;align-items:center;gap:8px;padding:7px 0;border-top:1px solid var(--dsw-alias-border-l3,rgba(128,128,128,.2));';
                  var name = document.createElement('span');
                  name.textContent = label;
                  name.style.cssText = 'flex:1;font-size:13px;';
                  var flag = document.createElement('span');
                  flag.textContent = on ? '已开启' : '未开启';
                  flag.style.cssText = 'font-size:12px;color:' + (on ? 'var(--dsw-alias-state-success-primary,#16a34a)' : 'var(--dsw-alias-label-tertiary,#888)') + ';';
                  var btn = document.createElement('button');
                  btn.textContent = on ? '查看' : '去开启';
                  btn.setAttribute('type', 'button');
                  btn.style.cssText = 'height:30px;padding:0 12px;border-radius:15px;border:1px solid var(--dsw-alias-border-l3,#888);background:transparent;color:inherit;cursor:pointer;font-size:12px;';
                  btn.onclick = function () {
                    window.__DSH_PERMISSIONS__.request(key).then(function () {
                      if (key === 'wirelessAdb') {
                        var tip = document.createElement('div');
                        tip.textContent = '配对通知已发出：请下拉通知栏，点击「DSH 无线调试配对」输入六位码；成功后通知会自动消失。';
                        tip.style.cssText = 'position:fixed;left:50%;top:24px;transform:translateX(-50%);z-index:2147483500;max-width:520px;background:#0f1115;color:#fff;padding:10px 16px;border-radius:10px;font-size:13px;box-shadow:0 6px 20px rgba(0,0,0,.3);';
                        document.body.appendChild(tip);
                        setTimeout(function () { if (tip.parentNode) tip.parentNode.removeChild(tip); }, 6000);
                      }
                      setTimeout(function () { permPanelRefresh(panel); }, 800);
                    }, function () { /* 授权被取消：保留当前状态 */ });
                  };
                  line.appendChild(name); line.appendChild(flag); line.appendChild(btn);
                  list.appendChild(line);
                  if (key === 'overlay') {
                    var note = document.createElement('div');
                    note.setAttribute('data-dsh-float-permission-note', '1');
                    note.textContent = '悬浮窗运行依赖此权限。未开启时不会尝试显示悬浮窗。';
                    note.style.cssText = 'font-size:11px;color:var(--dsw-alias-label-tertiary,#888);padding:0 0 8px;';
                    list.appendChild(note);
                  }
                });
              }
              function permPanelRefresh(panel) {
                if (window.__DSH_DISABLE_SETTINGS_PANELS__) return;
                if (!panel || !panel.isConnected) return;
                window.__DSH_PERMISSIONS__.status().then(function (s) { permPanelRender(panel, s); }, function () { permPanelRender(panel, {}); });
              }
              // 按文案定位设置对话框；不依赖客户端 bundle 带 hash 的 class 名。
              function dshSettingsDialog() {
                var dialogs = Array.prototype.filter.call(document.querySelectorAll('[role="dialog"]'), function (d) {
                  // DSH 的设置对话框带 data-shortcut-modal="settings"；文案匹配是本地化/旧版兜底。
                  if (d.getAttribute('data-shortcut-modal') === 'settings') return true;
                  var t = d.textContent || '';
                  return t.indexOf('通用设置') >= 0 && t.indexOf('插件') >= 0;
                });
                return dialogs.length ? dialogs[dialogs.length - 1] : null;
              }
              function dshNavList(dialog) {
                var nav = dialog.querySelector('nav');
                return nav ? (nav.querySelector('[class*="navList"]') || nav.firstElementChild) : null;
              }
              /** 原生内容区每次切换都重新求值：React 重建节点后旧引用会失效。两个注入面板都不算原生内容。 */
              function dshNativeContents(dialog) {
                var nav = dialog.querySelector('nav');
                var all = Array.prototype.filter.call(dialog.children || [], function (el) {
                  return el !== nav && !el.hasAttribute('data-dsh-permissions-panel') &&
                    !el.hasAttribute('data-dsh-plugin-panel') && !el.hasAttribute('data-dsh-about-panel');
                });
                // 真正的设置内容区 class 形如 xxx_options；标题/header 的 class 是 xxx_navTitle，
                // 用后者会让注入面板样式完全错位。优先选 options，找不到再回退并排除 header。
                var options = all.filter(function (el) {
                  return RE_OPTIONS.test(String(el.className || ''));
                });
                if (options.length) return options;
                return all.filter(function (el) {
                  return !RE_HEADER.test(String(el.className || '')) &&
                    !el.querySelector('[data-slot="settings.header"]');
                });
              }
              function dshTokens(el) { return (el && el.className || '').toString().split(/\s+/).filter(Boolean); }
              /** 从当前 nav 推导 DSH 的 base/active class；nav 重建后也能重新取值。 */
              function dshNavClasses(navList) {
                var buttons = navList ? Array.prototype.slice.call(navList.querySelectorAll('button')) : [];
                var native = buttons.filter(function (b) { return !b.hasAttribute('data-dsh-perm-nav'); });
                var active = native.filter(function (b) { return b.getAttribute('aria-current') === 'true'; })[0] || null;
                var inactive = native.filter(function (b) { return b !== active; })[0] || null;
                var at = dshTokens(active), it = dshTokens(inactive);
                var activeCls = at.filter(function (t) { return it.indexOf(t) < 0; });
                var baseCls = (inactive ? it : at).filter(function (t) { return activeCls.indexOf(t) < 0; });
                return { baseCls: baseCls.join(' ') || 'VOzbGW_navCell', activeCls: activeCls.join(' ') };
              }
              /** 复用 DSH 原生插件 nav 按钮，不新增 tab、也不触发它的 close()+openPlugins()。 */
              function dshPluginNavButton(navList) {
                var buttons = navList ? Array.prototype.slice.call(navList.querySelectorAll('button:not([data-dsh-perm-nav])')) : [];
                return buttons.filter(function (b) {
                  var t = (b.textContent || '').trim();
                  return t === '内置插件' || t === '插件管理' || t === '插件' || t.indexOf('插件管理') >= 0 ||
                    t === 'プラグイン管理' || RE_PLUGINS.test(t);
                })[0] || null;
              }
              /** 把原生条目的文案改成官方「内置插件」；只改标签 span，不碰图标 span。 */
              function dshRelabelPluginNav(navList) {
                var btn = dshPluginNavButton(navList);
                if (!btn) return;
                var labels = Array.prototype.slice.call(btn.querySelectorAll('span'));
                // 清理旧版 relabel 误写进图标 span 的文案（热替换/重复注入时会出现）。
                labels.forEach(function (s) {
                  if ((s.className || '').toString().indexOf('navIcon') >= 0 && (s.textContent || '').trim() === '内置插件') s.textContent = '';
                });
                // DSH 的 navCell 结构是 <span class="...navIcon">图标</span><span class="...navLabel">文案</span>
                var label = labels.filter(function (s) {
                  var t = (s.textContent || '').trim();
                  return t === '插件管理' || t === '插件' || t === 'プラグイン管理' || t === 'Plugins';
                })[0] || labels.filter(function (s) { return (s.className || '').toString().indexOf('navLabel') >= 0; })[0];
                if (label) {
                  if (label.textContent !== '内置插件') label.textContent = '内置插件';
                  return;
                }
                // 少数版本把文案直接放在按钮的文本节点中。
                if (btn.textContent !== '内置插件') btn.textContent = '内置插件';
              }
              /** 面板显示时隐藏全部当前原生内容，退出时恢复原先的 inline display。 */
              function dshSetPanel(state, which, skipRefresh) {
                var dialog = state && state.perm && state.perm.parentElement;
                if (!dialog || !dialog.isConnected) return;
                var on = !!which;
                state.active = on ? which : null;
                // React 会重建 nav/content，必须每次重新求值，不能持有旧节点引用。
                var liveNav = dshNavList(dialog);
                if (liveNav) state.navList = liveNav;
                [['perm', state.perm], ['plugin', state.plugin], ['about', state.about]].forEach(function (pair) {
                  if (pair[1]) pair[1].style.display = (which === pair[0]) ? '' : 'none';
                });
                var navList = state.navList;
                var entries = navList ? navList.querySelectorAll('button[data-dsh-perm-nav],button[data-dsh-about-nav]') : [];
                Array.prototype.forEach.call(entries, function (entry) {
                  var key = entry.hasAttribute('data-dsh-perm-nav') ? 'perm' : 'about';
                  var selected = which === key;
                  entry.className = selected ? (state.baseCls + (state.activeCls ? ' ' + state.activeCls : '')) : state.baseCls;
                  if (selected) entry.setAttribute('aria-current', 'true'); else entry.removeAttribute('aria-current');
                  entry.style.outline = 'none';
                  try { if (selected) entry.blur(); } catch (e) {}
                });
                var natives = navList ? Array.prototype.slice.call(navList.querySelectorAll('button:not([data-dsh-perm-nav]):not([data-dsh-about-nav])')) : [];
                if (on) {
                  // 先取原生选中项的视觉样本，再清掉它的选中态。
                  var sample = natives.filter(function (b) { return b.getAttribute('aria-current') === 'true'; })[0] || null;
                  var sampleBg = sample ? getComputedStyle(sample).backgroundColor : 'rgb(235, 238, 242)';
                  var sampleRadius = sample ? getComputedStyle(sample).borderRadius : '12px';
                  // perm ↔ plugin 直接切换时不重复记录上一个原生选中项。
                  if (!state.nativeActive) {
                    var previous = sample;
                    state.nativeActive = previous;
                    state.nativeActiveClass = previous ? (previous.className || '').toString() : '';
                  }
                  natives.forEach(function (b) {
                    b.removeAttribute('aria-current');
                    b.className = dshTokens(b).filter(function (t) { return t !== state.activeCls; }).join(' ');
                    b.style.background = '';
                  });
                  var target = which === 'plugin' ? dshPluginNavButton(navList) : null;
                  if (target) {
                    // React 重建会把我们改过的 className 覆盖成只剩 active，
                    // 导致丢掉 navCell 基类、出现浏览器默认边框与直角。这里强制补全并复制原生选中样式。
                    var fullCls = (state.baseCls + ' ' + state.activeCls).trim();
                    target.setAttribute('aria-current', 'true');
                    target.className = fullCls;
                    target.style.background = sampleBg;
                    target.style.border = 'none';
                    target.style.borderRadius = sampleRadius;
                    target.style.outline = 'none';
                    try { target.blur(); } catch (e) {}
                    state.pluginNav = target;
                    requestAnimationFrame(function () {
                      var live = dshPluginNavButton(dshNavList(dialog));
                      if (!live) return;
        """

        private const val INJECT_BRIDGE_JS_B = """
                      live.className = fullCls;
                      live.style.background = sampleBg;
                      live.style.border = 'none';
                      live.style.borderRadius = sampleRadius;
                      live.style.outline = 'none';
                    });
                  }
                } else {
                  if (state.pluginNav && state.pluginNav.isConnected) {
                    state.pluginNav.className = state.baseCls;
                    state.pluginNav.style.background = '';
                    state.pluginNav.style.border = '';
                    state.pluginNav.style.borderRadius = '';
                    state.pluginNav.style.outline = '';
                    state.pluginNav.removeAttribute('aria-current');
                    state.pluginNav = null;
                  }
                  if (state.nativeActive && state.nativeActive.isConnected) {
                    state.nativeActive.setAttribute('aria-current', 'true');
                    state.nativeActive.className = state.nativeActiveClass;
                    state.nativeActive = null;
                  }
                }
                dshNativeContents(dialog).forEach(function (el) {
                  if (on) {
                    if (!state.saved.has(el)) state.saved.set(el, el.style.display);
                    el.style.display = 'none';
                  } else if (state.saved.has(el)) {
                    el.style.display = state.saved.get(el);
                    state.saved.delete(el);
                  }
                });
                // MutationObserver 触发的"仅同步可见性"调用不能重绘卡片：
                // 重绘 → childList 变更 → 再次触发 observer，形成 ~90ms 死循环。
                if (!skipRefresh) {
                  if (which === 'perm') permPanelRefresh(state.perm);
                  if (which === 'plugin') pluginPanelRefresh(state.plugin);
                }
              }
              /** React 在面板打开期间重建内容区时，MutationObserver 微任务里同步隐藏新节点，避免同帧双显。 */
              function dshHideNewNativeContents(dialog) {
                var st = dialog && dialog.__dshAndroidSettings;
                if (!st || !st.active || window.__DSH_DISABLE_SETTINGS_PANELS__) return;
                dshNativeContents(dialog).forEach(function (el) {
                  if (!st.saved.has(el)) st.saved.set(el, el.style.display);
                  if (el.style.display !== 'none') el.style.display = 'none';
                });
              }
              function dshMakePermPanel(contentClass) {
                var panel = document.createElement('section');
                panel.setAttribute('data-dsh-permissions-panel', '1');
                panel.className = contentClass;
                panel.style.cssText = 'max-width:720px;display:none;';
                var title = document.createElement('div');
                title.textContent = '设备权限（Android）';
                title.style.cssText = 'font-weight:600;font-size:14px;margin:0 0 6px;';
                var refresh = document.createElement('button');
                refresh.type = 'button';
                refresh.textContent = '刷新权限状态';
                refresh.style.cssText = 'height:30px;padding:0 12px;border-radius:15px;border:1px solid var(--dsw-alias-border-l3,#888);background:transparent;color:inherit;cursor:pointer;font-size:12px;margin:0 0 6px;';
                refresh.onclick = function () { permPanelRefresh(panel); };
                var list = document.createElement('div');
                list.setAttribute('data-dsh-perm-list', '');
                panel.appendChild(title); panel.appendChild(refresh); panel.appendChild(list);
                return panel;
              }
              // ---- 设置页内嵌「内置插件」面板（截图同款：会话插件 + 全局插件两个独立分组）----
              // 当前 DSH 0.2.2-rc.5 源码里官方的「设置 → 内置插件」页已随 rc.3 删除
              // （ui-settings-plugins / ui-settings-plugin-inventory），现存 ui-plugin-manager 是 bundle
              // 管理页且点击设置条目会 close()+openPlugins() 跳出设置。御主要求留在弹窗内，故这里
              // 按官方卡片形态复刻；文案逐字取自 packages/*/locale/zh.json，条目按 preset 层
              // （会话插件，29 项）与 host/repository 层（全局插件）严格分组，不合并。
              var SESSION_PLUGINS = [
                ['智能体角色设定', '为当前智能体提供组合中定义的角色与行为说明。', 'persona', ''],
                ['工作区指令加载', '读取 AGENTS.md、CLAUDE.md 等文件，为 AI 提供工作区规则。', 'agent-instructions', ''],
                ['时间感知', '每一步把当前时间、浏览器时区和距上一条消息的时长告诉模型。', 'time-context', ''],
                ['Bash 命令工具', '让 AI 执行 Bash 命令，并按配置管理后台运行和权限申请。', 'tool-bash', '已停用'],
                ['PowerShell 命令工具', '让 AI 执行 PowerShell 命令。', 'tool-pwsh', ''],
                ['文件读写工具', '让 AI 读取、创建和编辑工作文件。', 'tool-fs', ''],
                ['文件搜索工具', '让 AI 按文件名或文本内容搜索本地文件。', 'tool-fs-search', ''],
                ['后台任务工具', '让 AI 查看后台任务、读取输出或停止任务。', 'tool-jobs', ''],
                ['tool-schedule', 'Model-facing reminder management tools (schedule_create, schedule_list, schedule_update, schedule_delete) over the Host ctx.schedule service', 'tool-schedule', ''],
                ['本地技能加载', '从本地目录发现和读取技能。', 'skill-filesystem', ''],
                ['技能加载工具', '让 AI 按需加载技能说明。', 'tool-skill', ''],
                ['目标管理命令', '通过用户命令设置和管理当前会话目标。', 'command-goal', ''],
                ['目标管理工具', '让 AI 设置、查看和更新当前会话目标。', 'tool-goal', ''],
                ['向用户提问工具', '让 AI 在需要补充信息或选择时向用户提问。', 'tool-ask-user', ''],
                ['待办清单工具', '让 AI 创建和更新任务待办清单。', 'tool-todo', ''],
                ['网页搜索与读取工具', '让 AI 搜索网页并读取页面内容。', 'tool-web', ''],
                ['文件交付工具', '让 AI 将工作区文件明确标记为本轮交付内容。', 'present', ''],
                ['插件管理工具', '', 'tool-plugin-manager', '已停用'],
                ['plugin-market/tools', '', 'plugin-market/tools', '已停用'],
                ['计划模式', '让 AI 先制定计划，并在用户审阅后切换到执行。', 'plan-mode', ''],
                ['上下文压缩', '在上下文达到阈值时，使用模型总结历史内容。', 'compaction-basic', ''],
                ['上下文压缩命令', '让用户通过命令主动压缩当前会话上下文。', 'command-compact', ''],
                ['工具结果精简', '在上下文压力较大时，精简过长的工具输出并保留首尾内容。', 'tool-result-pruner', ''],
                ['子智能体控制工具', '让 AI 向子智能体发送消息或中断其运行。', 'tool-subagent-control', ''],
                ['子智能体列表工具', '', 'tool-subagent-list-agents', ''],
                ['子智能体委派工具', '让 AI 将任务交给子智能体，并获取运行结果。', 'tool-subagent', ''],
                ['子智能体委派工具', '让 AI 将任务交给子智能体，并获取运行结果。', 'tool-subagent-fork', ''],
                ['工作流执行引擎', '使用共享的 PTC 运行时执行工作流编排代码。', 'workflow-ptc', ''],
                ['工作流工具', '让 AI 编写并运行 JavaScript 脚本，编排多项工具操作。', 'tool-workflow', '']
              ];
              // 全局插件 = host/repository 层；当前 DSH 源码没有该分组的条目，原样呈现空态，
              // 不把上面的会话插件复制进这一组。
              var GLOBAL_PLUGINS = [];
              var PLUGIN_STATE = {
                query: '', expanded: {}, renderedSig: '',
                // 开关状态：uiStates=会话插件卡片快照（预设层 id）；assets=APK 打包插件（PluginManager entryId）
                uiStates: {}, assets: [], installed: [], dataLoaded: false, dataVersion: 0, status: ''
              };
              // 像素级对齐：所有排版/颜色/控件表面都从同一个 dialog 的原生设置元素读取，
              // 不在 JS 里写死字号、字重、行高、颜色、圆角或边框值。原生内容由 React 重建，
              // 因此每次 panel render 都重新采样并复制一次。
              var DS_TYPO = ['font-family', 'font-size', 'font-weight', 'line-height', 'letter-spacing', 'color'];
              var DS_SURFACE = ['background-color', 'border-top-left-radius', 'border-top-right-radius',
                'border-bottom-left-radius', 'border-bottom-right-radius', 'border-top-width', 'border-right-width',
                'border-bottom-width', 'border-left-width', 'border-top-style', 'border-right-style',
                'border-bottom-style', 'border-left-style', 'border-top-color', 'border-right-color',
                'border-bottom-color', 'border-left-color', 'padding-top', 'padding-right', 'padding-bottom',
                'padding-left', 'height'];
              // 两个数组在注入后不再变化，避免每次重采样样式都重新 concat 出一个数组。
              var DS_FIELD = DS_TYPO.concat(DS_SURFACE);
              function dshNativeStyleSamples(dialog) {
                var content = Array.prototype.filter.call(dialog.children, function (el) {
                  return RE_OPTIONS_LOOSE.test(String(el.className || '')) &&
                    !el.hasAttribute('data-dsh-plugin-panel') && !el.hasAttribute('data-dsh-permissions-panel') &&
                    !el.hasAttribute('data-dsh-about-panel');
                })[0] || null;
                var q = function (selector, root) { return (root || dialog).querySelector(selector); };
                return {
                  content: content,
                  navTitle: q('[class*="navTitle"]', dialog),
                  title: q('[class*="_title"]', content),
                  desc: q('[class*="_desc"]', content),
                  selector: q('button[class*="_selector"]', content),
                  stepper: q('[class*="_stepper"]', content),
                  unit: q('[class*="_unit"]', content),
                  expander: q('[class*="_expander"]', content),
                  row: q('[class*="_row"]', content)
                };
              }
              function dshCopyComputedStyle(from, to, props) {
                if (!from || !to) return;
                var cs = getComputedStyle(from);
                props.forEach(function (prop) { to.style.setProperty(prop, cs.getPropertyValue(prop)); });
              }
              function pluginPanelApplyNativeStyles(panel) {
                if (!panel || !panel.isConnected) return;
                var dialog = panel.parentElement;
                if (!dialog) return;
                var s = dshNativeStyleSamples(dialog);
                if (!s.content) return;
                // 内容区 padding 直接复用原生设置内容区，避免 12px/14px 的硬编码缩进。
                dshCopyComputedStyle(s.content, panel, ['padding-top', 'padding-right', 'padding-bottom', 'padding-left']);
                dshCopyComputedStyle(s.navTitle, panel.querySelector('[data-dsh-plugin-title]'), DS_TYPO);
                Array.prototype.forEach.call(panel.querySelectorAll('[data-dsh-plugin-subtitle],[data-dsh-plugin-group-desc],[data-dsh-plugin-count],[data-dsh-plugin-empty],[data-dsh-plugin-detail],[data-dsh-plugin-card-desc]'),
                  function (el) { dshCopyComputedStyle(s.desc, el, DS_TYPO); });
                Array.prototype.forEach.call(panel.querySelectorAll('[data-dsh-plugin-group-title],[data-dsh-plugin-card-title]'),
                  function (el) { dshCopyComputedStyle(s.title, el, DS_TYPO); });
                // 搜索框、模式下拉复用原生 selector 的字号/行高/背景/圆角/边框/高度。
                Array.prototype.forEach.call(panel.querySelectorAll('[data-dsh-plugin-search],[data-dsh-plugin-mode]'),
                  function (el) { dshCopyComputedStyle(s.selector, el, DS_FIELD); });
                // 卡片表面复用原生 stepper，卡片内边距取原生 row + selector，卡片间距取原生 row 的 gap。
                Array.prototype.forEach.call(panel.querySelectorAll('[data-dsh-plugin-row],[data-dsh-plugin-panel-row]'), function (card) {
                  dshCopyComputedStyle(s.stepper, card, ['background-color', 'border-top-left-radius', 'border-top-right-radius',
                    'border-bottom-left-radius', 'border-bottom-right-radius', 'border-top-width', 'border-right-width',
                    'border-bottom-width', 'border-left-width', 'border-top-style', 'border-right-style',
                    'border-bottom-style', 'border-left-style', 'border-top-color', 'border-right-color',
                    'border-bottom-color', 'border-left-color']);
                  dshCopyComputedStyle(s.row, card, ['padding-top', 'padding-bottom']);
                  dshCopyComputedStyle(s.selector, card, ['padding-left', 'padding-right']);
                  var gap = s.row ? getComputedStyle(s.row).columnGap : '';
                  if (gap && gap !== 'normal') card.style.setProperty('margin-bottom', gap);
                });
                Array.prototype.forEach.call(panel.querySelectorAll('[data-dsh-plugin-chip]'), function (chip) {
                  dshCopyComputedStyle(s.unit, chip, DS_TYPO);
                  dshCopyComputedStyle(s.stepper, chip, ['background-color', 'border-top-left-radius', 'border-top-right-radius',
                    'border-bottom-left-radius', 'border-bottom-right-radius']);
                });
                Array.prototype.forEach.call(panel.querySelectorAll('[data-dsh-plugin-expand],[data-dsh-plugin-action]'),
                  function (el) { dshCopyComputedStyle(s.expander, el, DS_TYPO); });
              }
              function pluginPanelCard(item) {
                var card = document.createElement('div');
                card.setAttribute('data-dsh-plugin-row', item[2]);
                card.style.cssText = 'position:relative;';
                var head = document.createElement('div');
                head.style.cssText = 'display:flex;align-items:center;gap:8px;';
                var name = document.createElement('div');
                name.textContent = item[0];
                name.setAttribute('data-dsh-plugin-card-title', '1');
                name.style.cssText = 'flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;';
                head.appendChild(name);
                var arrow = document.createElement('span');
                arrow.textContent = '⌄';
                arrow.style.cssText = 'cursor:pointer;';
                arrow.setAttribute('data-dsh-plugin-expand', '1');
                head.appendChild(arrow);
                card.appendChild(head);
                if (item[1]) {
                  var desc = document.createElement('div');
                  desc.textContent = item[1];
                  desc.setAttribute('data-dsh-plugin-card-desc', '1');
                  desc.style.cssText = 'margin:4px 0 6px;';
                  card.appendChild(desc);
                }
                var chips = document.createElement('div');
                chips.style.cssText = 'display:flex;flex-wrap:wrap;gap:6px;';
                var chip = document.createElement('span');
                chip.textContent = item[2];
                chip.setAttribute('data-dsh-plugin-chip', '1');
                chip.style.cssText = 'padding:2px 8px;';
                chips.appendChild(chip);
                var id = item[2];
                var enabled = pluginCardEnabled(item);
                // 状态完全由开关（aria-checked + 轨道/滑块视觉）表达，不再显示冗余的
                // 「已停用」文字 chip；快照里标「已停用」的条目只用于设定开关初始态。
                var status = null;
                // 会话插件卡片与 APK 资产卡片统一改成开关形态（语义/样式与
                // pluginPanelActionRow 的非删除分支一致），点击链路仍走 pluginToggle。
                var toggle = document.createElement('button');
                toggle.type = 'button';
                toggle.setAttribute('role', 'switch');
                toggle.setAttribute('aria-checked', enabled ? 'true' : 'false');
                toggle.setAttribute('aria-label', (enabled ? '停用' : '启用') + '插件：' + id);
                toggle.setAttribute('data-dsh-plugin-switch', '1');
                toggle.setAttribute('data-dsh-plugin-toggle', '1');
                toggle.setAttribute('data-scope', 'ui');
                toggle.setAttribute('data-id', id);
                toggle.onclick = function () {
                  var p = card.closest ? card.closest('[data-dsh-plugin-panel]') : null;
                  // 从开关的实时 aria-checked 读当前状态再翻转；不能用闭包里的 enabled
                  // （它固定在建卡时的值，多次点击会一直传同一个目标状态，状态不翻转）。
                  var current = toggle.getAttribute('aria-checked') === 'true';
                  if (toggle.disabled) return;
                  pluginToggle(p, 'ui', id, !current, toggle, null);
                };
                chips.appendChild(toggle);
                var toggleHint = document.createElement('span');
                toggleHint.textContent = '仅本地状态；重载/重启生效';
                toggleHint.setAttribute('data-dsh-plugin-card-desc', '1');
                toggleHint.style.cssText = 'font-size:11px;opacity:.75;';
                toggleHint.id = 'dsh-plugin-hint-ui-' + String(id).replace(/[^A-Za-z0-9_-]/g, '_');
                toggle.setAttribute('aria-describedby', toggleHint.id);
                chips.appendChild(toggleHint);
                card.appendChild(chips);
                var detail = document.createElement('div');
                detail.setAttribute('data-dsh-plugin-detail', '1');
                detail.textContent = '标识：' + id;
                // 展开态保存在共享状态里：卡片被重绘（tab 切回 / React 重建 / 搜索过滤）
                // 时必须恢复，否则「标识：」一闪就被新节点带回 display:none。
                detail.style.cssText = (PLUGIN_STATE.expanded[id] ? '' : 'display:none;') + 'margin-top:6px;';
                card.appendChild(detail);
                arrow.onclick = function () {
                  var open = detail.style.display !== 'none';
                  if (open) delete PLUGIN_STATE.expanded[id];
                  else PLUGIN_STATE.expanded[id] = 1;
                  detail.style.display = open ? 'none' : '';
                };
                return card;
              }
              function pluginPanelMatches(item, q) {
                if (!q) return true;
                var hay = (item[0] + ' ' + item[1] + ' ' + item[2] + ' ' + item[3] +
                  (pluginCardEnabled(item) ? '' : ' 已停用')).toLowerCase();
                return hay.indexOf(q.toLowerCase()) >= 0;
              }
              function pluginCardEnabled(item) {
                var id = item[2];
                if (Object.prototype.hasOwnProperty.call(PLUGIN_STATE.uiStates, id)) {
                  return !!PLUGIN_STATE.uiStates[id];
                }
                return !(item[3] && item[3].indexOf('已停用') >= 0);
              }
              function pluginStatus(panel, text) {
                var el = panel && panel.querySelector('[data-dsh-plugin-status]');
                if (el) el.textContent = text || '';
                PLUGIN_STATE.status = text || '';
              }
              /** 一次性读取卡片状态 + APK assets 清单 + 用户安装插件；失败时面板保持可用但开关会报错。 */
              function pluginPanelData(panel, force) {
                if (!panel || !panel.isConnected) return;
                if (PLUGIN_STATE.dataLoaded && !force) { pluginPanelRender(panel); return; }
                if (typeof window.__DSH_POST__ !== 'function') {
                  pluginStatus(panel, '插件桥接未就绪，开关暂不可用');
                  return;
                }
                var ids = [];
                SESSION_PLUGINS.concat(GLOBAL_PLUGINS).forEach(function (item) {
                  if (ids.indexOf(item[2]) < 0) ids.push(item[2]);
                });
                pluginStatus(panel, '正在加载插件状态…');
                Promise.resolve().then(function () {
                  return window.__DSH_POST__('plugin.panel.data', { ids: ids });
                }).then(function (r) {
                  if (!panel.isConnected) return;
                  if (!r || r.ok !== true) {
                    pluginStatus(panel, '插件状态加载失败：' + ((r && r.message) || '未知错误'));
                    return;
                  }
                  var states = (r.uiStates && typeof r.uiStates === 'object') ? r.uiStates : {};
                  PLUGIN_STATE.uiStates = states;
                  PLUGIN_STATE.assets = Array.isArray(r.assets) ? r.assets : [];
                  PLUGIN_STATE.installed = r.installed && Array.isArray(r.installed.items)
                    ? r.installed.items : (Array.isArray(r.installed) ? r.installed : []);
                  PLUGIN_STATE.dataLoaded = true;
                  PLUGIN_STATE.dataVersion++;
                  pluginStatus(panel, '');
                  pluginPanelRender(panel);
                }, function (e) {
                  if (!panel.isConnected) return;
                  pluginStatus(panel, '插件状态加载失败：' + String((e && e.message) || e));
                });
              }
              /** 统一开关：scope=ui 是会话插件卡片快照；scope=asset 是 APK assets 插件的本地 enabled。 */
              function pluginToggle(panel, scope, id, enabled, btn, chip) {
                if (!id) { pluginStatus(panel, '缺少插件 id，无法保存状态'); return; }
                if (btn) btn.disabled = true;
                pluginStatus(panel, '正在保存插件状态…');
                Promise.resolve().then(function () {
                  return window.__DSH_POST__('plugin.panel.toggle',
                    { scope: scope, id: id, enabled: !!enabled });
                }).then(function (r) {
                  if (btn) btn.disabled = false;
                  if (!panel.isConnected) return;
                  if (!r || r.ok === false) {
                    pluginStatus(panel, '保存失败：' + ((r && (r.error || r.message)) || '未知错误'));
                    return;
                  }
                  if (scope === 'ui') {
                    PLUGIN_STATE.uiStates[id] = !!enabled;
                  } else {
                    for (var i = 0; i < PLUGIN_STATE.assets.length; i++) {
                      if (PLUGIN_STATE.assets[i] && PLUGIN_STATE.assets[i].entryId === id) {
                        PLUGIN_STATE.assets[i].enabled = !!enabled;
                        break;
                      }
                    }
                  }
                  if (chip) {
                    chip.textContent = enabled ? (scope === 'ui' ? '' : '启用中') : (scope === 'ui' ? '已停用' : '已禁用');
                    chip.style.display = chip.textContent ? '' : 'none';
                  }
                  if (btn) {
                    if (btn.hasAttribute('data-dsh-plugin-switch')) {
                      // 开关形态：状态走 aria-checked，CSS 据此切换轨道/滑块视觉；
                      // 不写 textContent，否则会把开关的可访问名称覆盖成「停用/启用」文字。
                      btn.setAttribute('aria-checked', enabled ? 'true' : 'false');
                      btn.setAttribute('aria-label', (enabled ? '停用' : '启用') + '插件：' + id);
                    } else {
                      btn.textContent = enabled ? '停用' : '启用';
                    }
                  }
                  var what = scope === 'ui' ? '会话插件' : 'APK 内置插件';
                  pluginStatus(panel, '已' + (enabled ? '启用' : '停用') + what + '：' + id +
                    '（本地状态，重载/重启生效；APK 内置文件不可删除）');
                }, function (e) {
                  if (btn) btn.disabled = false;
                  if (!panel.isConnected) return;
                  pluginStatus(panel, '保存失败：' + String((e && e.message) || e));
                });
              }
              /** 用户安装的 overlay 插件：真正从 overlay store 与启用列表移除。 */
              function pluginRemove(panel, id) {
                if (!id) { pluginStatus(panel, '缺少插件 id，无法删除'); return; }
                pluginStatus(panel, '正在删除插件…');
                Promise.resolve().then(function () {
                  return window.__DSH_POST__('plugin.overlay.remove', { id: id });
                }).then(function (r) {
                  if (!panel.isConnected) return;
                  if (!r || r.ok === false) {
                    pluginStatus(panel, '删除失败：' + ((r && r.error) || '未知错误'));
                    return;
                  }
                  pluginStatus(panel, '已删除：' + id + '，请重载页面后验证');
                  pluginPanelData(panel, true);
                }, function (e) {
                  if (!panel.isConnected) return;
                  pluginStatus(panel, '删除失败：' + String((e && e.message) || e));
                });
              }
              function pluginPanelActionRow(panel, title, desc, id, scope, enabled, removable) {
                var row = document.createElement('div');
                // 不用 data-dsh-plugin-row：既有审计脚本按该属性统计 29 张会话卡片。
                row.setAttribute('data-dsh-plugin-panel-row', id);
                row.style.cssText = 'position:relative;';
                var head = document.createElement('div');
                head.style.cssText = 'display:flex;align-items:center;gap:8px;';
                var name = document.createElement('div');
                name.textContent = title;
                name.setAttribute('data-dsh-plugin-card-title', '1');
                name.style.cssText = 'flex:1;overflow:hidden;text-overflow:ellipsis;white-space:nowrap;';
                head.appendChild(name);
                var chip = document.createElement('span');
                chip.setAttribute('data-dsh-plugin-chip', '1');
                chip.setAttribute('data-dsh-plugin-state-chip', '1');
                chip.style.cssText = 'padding:2px 8px;';
                // 用「启用中/已禁用」避免与会话快照的「已停用」chip 计数混淆。
                chip.textContent = enabled ? '启用中' : '已禁用';
                head.appendChild(chip);
                row.appendChild(head);
                if (desc) {
                  var d = document.createElement('div');
                  d.textContent = desc;
                  d.setAttribute('data-dsh-plugin-card-desc', '1');
                  d.style.cssText = 'margin:4px 0 6px;';
                  row.appendChild(d);
                }
                var actions = document.createElement('div');
                actions.style.cssText = 'display:flex;gap:8px;align-items:center;margin-top:6px;';
                var btn = document.createElement('button');
                btn.type = 'button';
                if (removable) {
                  // 删除入口形态保持不变：用户只要求把「停用/启用」改成开关。
                  btn.textContent = '删除';
                  btn.style.cssText = 'font:inherit;font-size:11px;padding:2px 8px;cursor:pointer;';
                } else {
                  // 开关：语义用 role=switch + aria-checked，滑块由 CSS ::after 绘制，
                  // 所以这里不能写 textContent（会盖住轨道/滑块）。
                  btn.setAttribute('role', 'switch');
                  btn.setAttribute('aria-checked', enabled ? 'true' : 'false');
                  btn.setAttribute('aria-label', (enabled ? '停用' : '启用') + '插件：' + id);
                  btn.setAttribute('data-dsh-plugin-switch', '1');
                }
                btn.setAttribute('data-dsh-plugin-action', '1');
                btn.setAttribute(removable ? 'data-dsh-plugin-remove' : 'data-dsh-plugin-toggle', '1');
                btn.setAttribute('data-scope', scope);
                btn.setAttribute('data-id', id);
                btn.onclick = function () {
                  if (removable) pluginRemove(panel, id);
                  else pluginToggle(panel, scope, id, !enabled, btn, chip);
                };
                actions.appendChild(btn);
                var hint = document.createElement('span');
                hint.textContent = removable ? '删除后需重载；不可恢复' : '仅本地状态；APK 内置不可删除';
                hint.setAttribute('data-dsh-plugin-card-desc', '1');
                hint.style.cssText = 'font-size:11px;opacity:.75;';
                if (!removable) {
                  hint.id = 'dsh-plugin-hint-' + scope + '-' + String(id).replace(/[^A-Za-z0-9_-]/g, '_');
                  btn.setAttribute('aria-describedby', hint.id);
                }
                actions.appendChild(hint);
                row.appendChild(actions);
                return row;
              }
              function pluginPanelRenderAssets(panel, q) {
                var list = panel.querySelector('[data-dsh-plugin-asset-list]');
                if (!list) return;
                list.innerHTML = '';
                var rows = PLUGIN_STATE.assets.filter(function (it) {
                  return !q || String((it && (it.moduleName || it.name || it.entryId)) || '').toLowerCase().indexOf(q) >= 0 ||
                    String((it && it.entryId) || '').toLowerCase().indexOf(q) >= 0;
                });
                if (!rows.length) {
                  var empty = document.createElement('div');
                  empty.textContent = q ? '没有匹配的插件。' : '未读取到 APK 内置插件清单。';
                  empty.setAttribute('data-dsh-plugin-empty', '1');
                  list.appendChild(empty);
                  return;
                }
                rows.forEach(function (it) {
                  var id = String((it && it.entryId) || '');
                  var title = String((it && (it.moduleName || it.name || it.entryId)) || '未命名插件');
                  var desc = String((it && it.assetPath) || '');
                  list.appendChild(pluginPanelActionRow(panel, title, desc, id, 'asset', !!it.enabled, false));
                });
              }
              function pluginPanelRenderInstalled(panel, q) {
                var list = panel.querySelector('[data-dsh-plugin-installed-list]');
                if (!list) return;
                list.innerHTML = '';
                var rows = PLUGIN_STATE.installed.filter(function (it) {
                  return !q || String((it && (it.name || it.id)) || '').toLowerCase().indexOf(q) >= 0 ||
                    String((it && it.id) || '').toLowerCase().indexOf(q) >= 0;
                });
                if (!rows.length) {
                  var empty = document.createElement('div');
                  empty.textContent = q ? '没有匹配的插件。' : '暂无用户安装的插件。';
                  empty.setAttribute('data-dsh-plugin-empty', '1');
                  list.appendChild(empty);
                  return;
                }
                rows.forEach(function (it) {
                  var id = String((it && it.id) || '');
                  var title = String((it && (it.name || it.id)) || '未命名插件');
                  var bits = [];
                  if (it && it.path) bits.push(String(it.path));
                  if (it && it.size) bits.push(String(it.size) + ' B');
                  list.appendChild(pluginPanelActionRow(panel, title, bits.join(' · '), id, 'installed', true, true));
                });
              }
              function pluginPanelRender(panel) {
                var sessionList = panel.querySelector('[data-dsh-plugin-session-list]');
                var globalList = panel.querySelector('[data-dsh-plugin-global-list]');
                var count = panel.querySelector('[data-dsh-plugin-count]');
                if (!sessionList || !globalList) return;
                var q = (PLUGIN_STATE.query || '').trim();
                // 查询与条目数未变时只重采样样式，不再 innerHTML 重建卡片。
                // 重建会产生 childList 变更，触发设置页 MutationObserver →
                // dshInstallSettingsPanels → dshSetPanel → 再次重建的死循环，
                // 每 ~90ms 把展开的「标识：」节点清掉并让卡片闪烁错位。
                var sig = q + '|' + SESSION_PLUGINS.length + '|' + GLOBAL_PLUGINS.length + '|' + PLUGIN_STATE.dataVersion;
                if (panel.__dshPluginRenderSig === sig) {
                  pluginPanelApplyNativeStyles(panel);
                  return;
                }
                panel.__dshPluginRenderSig = sig;
                if (count) count.textContent = q ? ('搜索「' + q + '」') : '共 ' + SESSION_PLUGINS.length + ' 个会话插件';
                sessionList.innerHTML = '';
                SESSION_PLUGINS.filter(function (item) { return pluginPanelMatches(item, q); })
                  .forEach(function (item) { sessionList.appendChild(pluginPanelCard(item)); });
                if (!sessionList.children.length) {
                  var empty = document.createElement('div');
                  empty.textContent = '没有匹配的插件。';
                  empty.setAttribute('data-dsh-plugin-empty', '1');
                  empty.style.cssText = 'padding:8px 0;';
                  sessionList.appendChild(empty);
                }
                globalList.innerHTML = '';
                GLOBAL_PLUGINS.filter(function (item) { return pluginPanelMatches(item, q); })
                  .forEach(function (item) { globalList.appendChild(pluginPanelCard(item)); });
                if (!globalList.children.length) {
                  var gempty = document.createElement('div');
                  gempty.textContent = q ? '没有匹配的全局插件。' : '该部署没有全局插件。';
                  gempty.setAttribute('data-dsh-plugin-empty', '1');
                  gempty.style.cssText = 'padding:8px 0;';
                  globalList.appendChild(gempty);
                }
                pluginPanelRenderAssets(panel, q);
                pluginPanelRenderInstalled(panel, q);
                pluginPanelApplyNativeStyles(panel);
                pluginStatus(panel, PLUGIN_STATE.status);
              }
              function pluginPanelRefresh(panel, force) {
                if (!panel || !panel.isConnected) return;
                pluginPanelRender(panel);
                pluginPanelData(panel, !!force);
              }
              function dshMakePluginPanel(contentClass) {
                var panel = document.createElement('section');
                panel.setAttribute('data-dsh-plugin-panel', '1');
                panel.className = contentClass;
                panel.style.cssText = 'max-width:720px;display:none;';
                function textNode(value, css, marker) {
                  var el = document.createElement('div');
                  el.textContent = value;
                  el.style.cssText = css;
                  if (marker) el.setAttribute(marker, '1');
                  return el;
                }
                panel.appendChild(textNode('内置插件', 'margin:0 0 4px;', 'data-dsh-plugin-title'));
                panel.appendChild(textNode('查看内置部署的插件列表', 'margin-bottom:10px;', 'data-dsh-plugin-subtitle'));
                var topSearch = document.createElement('input');
                topSearch.type = 'search';
                topSearch.placeholder = '搜索插件';
                topSearch.setAttribute('aria-label', '搜索插件');
                topSearch.setAttribute('data-dsh-plugin-search', 'top');
                topSearch.style.cssText = 'width:100%;box-sizing:border-box;margin-bottom:12px;';
                panel.appendChild(topSearch);
                var status = textNode('', 'font-size:12px;line-height:18px;min-height:18px;margin:0 0 10px;',
                  'data-dsh-plugin-status');
                panel.appendChild(status);
                var groups = document.createElement('div');
                groups.style.cssText = 'display:flex;flex-direction:column;gap:16px;';
                // 分组 1：会话插件
                var session = document.createElement('div');
                session.setAttribute('data-dsh-plugin-group', 'session');
                var sessionHead = document.createElement('div');
                sessionHead.style.cssText = 'display:flex;align-items:center;gap:8px;margin-bottom:4px;';
                sessionHead.appendChild(textNode('会话插件', 'flex:1;', 'data-dsh-plugin-group-title'));
                var mode = document.createElement('select');
                mode.setAttribute('data-dsh-plugin-mode', '1');
                var option = document.createElement('option');
                option.textContent = '标准模式（默认）';
                mode.appendChild(option);
                sessionHead.appendChild(mode);
                session.appendChild(sessionHead);
                session.appendChild(textNode('由 Agent 预设按会话组成', 'margin-bottom:8px;', 'data-dsh-plugin-group-desc'));
                var groupSearch = document.createElement('input');
                groupSearch.type = 'search';
                groupSearch.placeholder = '搜索插件';
                groupSearch.setAttribute('aria-label', '搜索插件');
                groupSearch.setAttribute('data-dsh-plugin-search', 'group');
                groupSearch.style.cssText = 'width:100%;box-sizing:border-box;margin-bottom:8px;';
                // 输入状态随面板重建回填，避免搜索框为空但列表仍被旧查询过滤。
                topSearch.value = groupSearch.value = PLUGIN_STATE.query;
                session.appendChild(groupSearch);
                var count = document.createElement('div');
                count.setAttribute('data-dsh-plugin-count', '');
                count.style.cssText = 'margin-bottom:6px;';
                session.appendChild(count);
                var sessionList = document.createElement('div');
                sessionList.setAttribute('data-dsh-plugin-session-list', '');
                session.appendChild(sessionList);
                groups.appendChild(session);
                // 分组 2：全局插件（与会话插件独立）
                var global = document.createElement('div');
                global.setAttribute('data-dsh-plugin-group', 'global');
                global.appendChild(textNode('全局插件', 'margin-bottom:8px;', 'data-dsh-plugin-group-title'));
                var globalList = document.createElement('div');
                globalList.setAttribute('data-dsh-plugin-global-list', '');
                global.appendChild(globalList);
                groups.appendChild(global);
                // 分组 3：APK assets 打包插件。与会话插件快照分开，不合并、不冒充 fiber 状态。
                var assets = document.createElement('div');
                assets.setAttribute('data-dsh-plugin-group', 'assets');
                assets.appendChild(textNode('APK 内置插件', 'margin-bottom:8px;', 'data-dsh-plugin-group-title'));
                assets.appendChild(textNode('停用仅保存本地状态；APK 内置文件不可删除。',
                  'margin-bottom:8px;', 'data-dsh-plugin-group-desc'));
                var assetList = document.createElement('div');
                assetList.setAttribute('data-dsh-plugin-asset-list', '');
                assets.appendChild(assetList);
                groups.appendChild(assets);
                // 分组 4（DOM 顺序；视觉顺序见 order）：用户安装的 VFS overlay 插件，
                // 这里提供真正的删除入口。真机实测该组按 DOM 顺序排在 29 张会话卡 +
                // 42 张 APK 卡之后（y≈8800，需滚动 ~8300px 才可见），用户因此反馈
                // 「没有删除入口」。groups 是 flex 列容器，用 order 把它提到视觉首位；
                // DOM 顺序保持不变，不影响按 [data-dsh-plugin-group] 取值/统计的审计
                // 脚本与原生样式采样。
                var installed = document.createElement('div');
                installed.setAttribute('data-dsh-plugin-group', 'installed');
                installed.style.order = '-1';
                installed.appendChild(textNode('已安装的插件', 'margin-bottom:8px;', 'data-dsh-plugin-group-title'));
                installed.appendChild(textNode('从 VFS overlay 安装；删除后需重载页面，且不可恢复。',
                  'margin-bottom:8px;', 'data-dsh-plugin-group-desc'));
                var installedList = document.createElement('div');
                installedList.setAttribute('data-dsh-plugin-installed-list', '');
                installed.appendChild(installedList);
                groups.appendChild(installed);
                panel.appendChild(groups);
                // 两个搜索框共享同一个查询状态，输入时同步另一框并过滤两组卡片。
                [topSearch, groupSearch].forEach(function (input) {
                  input.addEventListener('input', function () {
                    PLUGIN_STATE.query = input.value;
                    [topSearch, groupSearch].forEach(function (other) {
                      if (other !== input && other.value !== input.value) other.value = input.value;
                    });
                    pluginPanelRender(panel);
                  });
                });
                return panel;
              }

              /** 关于页：复用插件面板的原生样式采样标记，保证字体/卡片与其他设置一致。 */
              function dshMakeAboutPanel(contentClass) {
                var panel = document.createElement('section');
                panel.setAttribute('data-dsh-about-panel', '1');
                panel.className = contentClass;
                panel.style.cssText = 'max-width:720px;display:none;';
                function textNode(value, css, marker) {
                  var el = document.createElement('div');
                  el.textContent = value;
                  el.style.cssText = css;
                  if (marker) el.setAttribute(marker, '1');
                  return el;
                }
                panel.appendChild(textNode('关于', 'margin:0 0 4px;', 'data-dsh-plugin-title'));
                panel.appendChild(textNode('Deepseek Harness Android 的版本与致谢', 'margin-bottom:10px;', 'data-dsh-plugin-subtitle'));
                var rows = [
                  ['Deepseek Harness Android', '简称 DSHA · 在 Android 设备内自托管的 DeepSeek Harness 运行时', '本项目'],
                  ['Rhaphy', '本项目作者与 Android 适配维护者', '作者'],
                  ['DeepSeek Harness', '基于原仓库 github.com/deepseek-ai/deepseek-harness（0.2.2-rc.5）移植', '上游项目'],
                  ['运行环境', 'Android WebView + 本机 Loopback Host；设备能力经 shell 统一调度', 'runtime'],
                ];
                rows.forEach(function (row) {
                  var card = document.createElement('div');
                  card.setAttribute('data-dsh-plugin-row', row[0]);
                  card.style.cssText = 'position:relative;';
                  card.appendChild(textNode(row[0], 'margin:0;', 'data-dsh-plugin-card-title'));
                  card.appendChild(textNode(row[1], 'margin:4px 0 6px;', 'data-dsh-plugin-card-desc'));
                  card.appendChild(textNode(row[2], 'padding:2px 8px;', 'data-dsh-plugin-chip'));
                  panel.appendChild(card);
                });
                pluginPanelApplyNativeStyles(panel);
                return panel;
              }

              function dshInstallSettingsPanels() {
                if (window.__DSH_DISABLE_SETTINGS_PANELS__) return;
                var dialog = dshSettingsDialog();
                if (!dialog) return;
                // 旧版「模型接入」残留一律清掉：模型配置只走 DSH 原生设置。
                Array.prototype.forEach.call(dialog.querySelectorAll('[data-dsh-llm-panel],[data-dsh-llm-nav]'), function (el) { el.remove(); });
                var state = dialog.__dshAndroidSettings;
                var natives = dshNativeContents(dialog);
                var perm = state && state.perm && dialog.contains(state.perm)
                  ? state.perm
                  : natives.filter(function (el) { return el.hasAttribute('data-dsh-permissions-panel'); })[0];
                var plugin = state && state.plugin && dialog.contains(state.plugin)
                  ? state.plugin
                  : natives.filter(function (el) { return el.hasAttribute('data-dsh-plugin-panel'); })[0];
                var about = state && state.about && dialog.contains(state.about)
                  ? state.about
                  : natives.filter(function (el) { return el.hasAttribute('data-dsh-about-panel'); })[0];
                var native = natives[0];
                if (!perm) {
                  perm = dshMakePermPanel(native ? (native.className || '').toString() : '');
                  if (native) dialog.insertBefore(perm, native); else dialog.appendChild(perm);
                  // 与插件/关于面板共用同一套原生 padding 采样，不再硬编码缩进。
                  pluginPanelApplyNativeStyles(perm);
                  permPanelRefresh(perm);
                }
                if (!plugin) {
                  plugin = dshMakePluginPanel(native ? (native.className || '').toString() : '');
                  if (native) dialog.insertBefore(plugin, native); else dialog.appendChild(plugin);
                  pluginPanelRefresh(plugin);
                }
                if (!about) {
                  about = dshMakeAboutPanel(native ? (native.className || '').toString() : '');
                  if (native) dialog.insertBefore(about, native); else dialog.appendChild(about);
                  pluginPanelApplyNativeStyles(about);
                }
                var navList = dshNavList(dialog);
                if (!navList || !navList.isConnected) return;
                if (!state) {
                  state = dialog.__dshAndroidSettings = {
                    perm: perm, plugin: plugin, about: about, navList: navList, active: null, saved: new Map(),
                    baseCls: 'VOzbGW_navCell', activeCls: '', nativeActive: null, nativeActiveClass: ''
                  };
                }
                state.perm = perm;
                state.plugin = plugin;
                state.about = about;
                state.navList = navList;
                var style = dshNavClasses(navList);
                if (style.baseCls) state.baseCls = style.baseCls;
                if (style.activeCls) state.activeCls = style.activeCls;
                // 原生条目文案改为官方「内置插件」；React 重建 nav 后扫描会再次套用。
                dshRelabelPluginNav(navList);
                // 重复注入防护：只保留一个入口；React 重建 nav 后若丢失则补回。
                var entries = navList.querySelectorAll('button[data-dsh-perm-nav]');
                for (var i = 1; i < entries.length; i++) entries[i].remove();
                var entry = entries[0];
                if (!entry) {
                  entry = document.createElement('button');
                  entry.type = 'button';
                  entry.setAttribute('data-dsh-perm-nav', '1');
                  entry.className = state.baseCls;
                  entry.innerHTML = '<svg width="16" height="16" viewBox="0 0 16 16" fill="none" xmlns="http://www.w3.org/2000/svg"><path d="M8 1.2L13.6 3.6V7.4C13.6 10.7 11.3 13.3 8 14.8C4.7 13.3 2.4 10.7 2.4 7.4V3.6L8 1.2Z" stroke="currentColor" stroke-width="1.2"/><path d="M5.4 7.9L7.2 9.7L10.6 6.3" stroke="currentColor" stroke-width="1.2"/></svg><span>设备权限</span>';
                  navList.appendChild(entry);
                }
                var aboutEntries = navList.querySelectorAll('button[data-dsh-about-nav]');
                for (var a = 1; a < aboutEntries.length; a++) aboutEntries[a].remove();
                if (!aboutEntries[0]) {
                  var aboutEntry = document.createElement('button');
                  aboutEntry.type = 'button';
                  aboutEntry.setAttribute('data-dsh-about-nav', '1');
                  aboutEntry.className = state.baseCls;
                  aboutEntry.innerHTML = '<svg width="16" height="16" viewBox="0 0 16 16" fill="none" xmlns="http://www.w3.org/2000/svg"><circle cx="8" cy="8" r="6.4" stroke="currentColor" stroke-width="1.2"/><path d="M8 7.2v4M8 4.8v.2" stroke="currentColor" stroke-width="1.4" stroke-linecap="round"/></svg><span>关于</span>';
                  navList.appendChild(aboutEntry);
                }
                // 事件委托挂在 dialog 而非具体按钮：nav 延迟渲染/重建后仍能捕获任意原生 tab 的点击。
                // 必须用捕获阶段：DSH 的 onClick 通过 React 在 body 上冒泡分发，捕获阶段
                // stopImmediatePropagation 才能真正阻止 PluginsSettingsLink 挂载后的 close()+openPlugins()。
                if (!dialog.__dshAndroidNavDelegate) {
                  dialog.__dshAndroidNavDelegate = true;
                  dialog.addEventListener('click', function (e) {
                    var st = dialog.__dshAndroidSettings;
                    if (!st) return;
                    var btn = e.target && e.target.closest ? e.target.closest('button,[role="tab"],[role="button"]') : null;
                    if (!btn) return;
                    // 实时取 nav，避免 React 重建后旧引用导致点击漏捕。
                    var liveNav = dshNavList(dialog);
                    if (!liveNav || !liveNav.contains(btn)) return;
                    st.navList = liveNav;
                    if (btn.hasAttribute('data-dsh-perm-nav')) {
                      e.preventDefault(); e.stopImmediatePropagation();
                      dshSetPanel(st, 'perm');
                    } else if (btn.hasAttribute('data-dsh-about-nav')) {
                      e.preventDefault(); e.stopImmediatePropagation();
                      dshSetPanel(st, 'about');
                    } else if (dshPluginNavButton(liveNav) === btn) {
                      e.preventDefault(); e.stopImmediatePropagation();
                      dshSetPanel(st, 'plugin');
                    } else if (st.active) {
                      dshSetPanel(st, null);
                      // DSH 点击后可能重建内容区，下一帧再兜底恢复一次。
                      requestAnimationFrame(function () { dshSetPanel(dialog.__dshAndroidSettings, null); });
                    }
                  }, true);
                }
                // 面板打开期间内容区被 React 重建时，MutationObserver 扫描会重新隐藏新节点。
                if (state.active) dshSetPanel(state, state.active, true);
              }
              var dshScanScheduled = false;
              function dshScheduleSettingsScan() {
                if (window.__DSH_DISABLE_SETTINGS_PANELS__) return;
                if (dshScanScheduled) return;
                dshScanScheduled = true;
                setTimeout(function () { dshScanScheduled = false; dshInstallSettingsPanels(); }, 0);
              }
              if (!window.__DSH_DISABLE_SETTINGS_PANELS__) {
                if (typeof MutationObserver !== 'undefined') {
                  new MutationObserver(function () {
                    // 同步路径：在微任务（绘制前）隐藏 React 重建出的新原生内容，避免同帧双显。
                    var live = dshSettingsDialog();
                    if (live) dshHideNewNativeContents(live);
                    // 面板/nav 的完整重建仍走去重后的 setTimeout，避免 observer 风暴。
                    dshScheduleSettingsScan();
                  }).observe(document, { childList: true, subtree: true });
                }
                setTimeout(dshInstallSettingsPanels, 800);
              }
            })();
        """

        val INJECT_BRIDGE_JS: String by lazy { INJECT_BRIDGE_JS_A + INJECT_BRIDGE_JS_A2 + INJECT_BRIDGE_JS_B }
    }
}
