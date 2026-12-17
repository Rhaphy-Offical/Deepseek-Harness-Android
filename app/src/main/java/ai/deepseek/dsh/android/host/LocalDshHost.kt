package ai.deepseek.dsh.android.host

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 设备内 DSH 宿主：不依赖任何远程主机。
 *
 * 静态资源从 APK assets 读取；RPC 由 [DshHostEngine] 按部署客户端（0.1.1-rc.2）
 * 的契约实现；两条事件流使用 SSE；remote.mux 仍保留 WebSocket 实现。
 */
class LocalDshHost(private val context: Context) {

    private val shell = DeviceShell(context)
    /** 流式终端会话表：WebSocket 端点 /api/terminal.ws 使用；页面关闭浮层或宿主停止时统一清理。 */
    private val terminalStreams by lazy {
        TerminalStreamService(shell.appHome().let { java.io.File(it) }.takeIf { it.isDirectory })
    }
    /** 回环 RPC 的本地凭证：仅本机 WebView 页面通过注入脚本携带，阻断同设备其它 app 调用提权接口。 */
    private val localToken: String by lazy {
        val f = java.io.File(context.filesDir, "dsh-local-token")
        try {
            val existing = if (f.isFile) f.readText().trim() else ""
            if (existing.length >= 32) existing
            else UUID.randomUUID().toString().also { f.writeText(it) }
        } catch (e: Exception) {
            UUID.randomUUID().toString()
        }
    }
    fun localToken(): String = localToken

    /**
     * 审批凭证与 RPC token 分离：只注入页面主世界 fetch 补丁的闭包，
     * 用于 POST /api/respond。Worker 插件只能拿到 RPC token，无法自签审批。
     * 与 localToken 使用不同的私有文件，绝不回显给任何 RPC 或窗口全局。
     */
    private val approvalToken: String by lazy {
        val f = java.io.File(context.filesDir, "dsh-approval-token")
        try {
            val existing = if (f.isFile) f.readText().trim() else ""
            if (existing.length >= 32) existing
            else UUID.randomUUID().toString().also { f.writeText(it) }
        } catch (e: Exception) {
            UUID.randomUUID().toString()
        }
    }

    /**
     * 采用白名单式默认拒绝：除 PUBLIC_RPCS 中的只读/启动握手方法外，
     * 所有 POST RPC（含 device.* / js.* / workspace.* / settings.* / credentials.* 等）
     * 都必须带本机凭证。旧实现用「高危集合」枚举，每新增一个 RPC 就可能漏掉校验，
     * 例如 device.fs.read/remove/rename/mkdir 和 engine.handle 的写方法曾经是无凭证可达的。
     */
    private fun isPrivilegedRpc(method: String): Boolean = method !in PUBLIC_RPCS

    fun localTokenScript(): String = """
      (function(){
        window.__DSH_LOCAL_TOKEN__ = ${org.json.JSONObject.quote(localToken)};
        var approvalSecret = ${org.json.JSONObject.quote(approvalToken)};
        var orig = window.fetch ? window.fetch.bind(window) : null;
        if (!orig) return;
        window.fetch = function(input, init){
          try {
            var u = typeof input === 'string' ? input
              : (input && (input.url || input.href)) ||
                (input && typeof input.toString === 'function' ? String(input) : '');
            if (u.indexOf('/api/') >= 0) {
              init = init || {};
              var headers = new Headers(init.headers || {});
              headers.set('X-Dsh-Local-Token', window.__DSH_LOCAL_TOKEN__);
              if (u.indexOf('/api/respond') >= 0) headers.set('X-Dsh-Approval-Token', approvalSecret);
              init.headers = headers;
            }
          } catch (e) {}
          return orig(input, init);
        };
      })();
    """.trimIndent()

    private val exportRoutes = ExportRoutes(context)
    /** DeepSeek 官方远程 ASR：Worker 语音插件通过同源 RPC 调用，凭据留在宿主。 */
    private val asr by lazy { DeepSeekAsr(context) }
    private val pluginOverlays = PluginOverlayStore(context)
    /** 防止 profile patch 与 overlay 重复挂载同一个插件（重复挂载会让 boot fail-fast）。 */
    private val pluginPatchGuard by lazy { PluginPatchGuard(context) }

    /**
     * Worker 启动失败时的插件定位/恢复中心。只依赖本地 overlay 注册表，
     * 因此即使 Worker 与 DSH 页面 UI 完全不可用也仍然可以停用坏插件。
     */
    private val pluginBootRecovery by lazy {
        PluginBootRecovery(context, pluginOverlays).also { recovery ->
            recovery.onRecoveryEvent = { event -> recoveryEventSink?.invoke(event) }
        }
    }

    /** 由 DesktopBridge 注入：把恢复动作以页面事件投递（无需 Worker）。 */
    @Volatile
    var recoveryEventSink: ((JSONObject) -> Unit)? = null

    /** AI 在工作区自写的插件 → VFS overlay；与 UI 的 plugin.add 使用同一套适配规则。 */
    private val pluginAdapter by lazy { PluginAutoAdapter(context) }

    /**
     * 页面重载钩子，由 DesktopBridge 注入（它持有 WebView）。plugin.reload 触发后
     * Worker 会在启动时重新读取 /api/plugin-overlays，从而挂载新装插件。
     */
    @Volatile
    var reloadRequest: (() -> Unit)? = null

    /** 审批预设：strict|standard|permissive，dshctl 与桌面桥共用这一份实例。 */
    private val approvalPolicy by lazy { ApprovalPolicy(context) }

    /** 斜杠命令实现；与审批预设一样复用引擎和当前工作区。 */
    private val dshCommands by lazy {
        // 运行期加载失败时降级为 TypertRoutes 的内置最小命令表。
        runCatching {
            DshCommands(engine) {
                DirectoryPicker.selectedPath()?.takeIf { it.isNotBlank() } ?: shell.appHome()
            }
        }.getOrNull()
    }

    /**
     * OAuth 登录结果出口。由 DesktopBridge 注入（把事件投递到 WebView），
     * 也可由主 agent 覆盖；事件只含 {ok,message,user?,reason?}，绝不含 token。
     */
    @Volatile
    var oauthEventSink: ((JSONObject) -> Unit)? = null

    /** OAuth 成功回调只登记 token；引擎初始化完成后再同步，避免初始化期前向引用。 */
    @Volatile
    private var pendingOAuthToken: String? = null
    @Volatile
    private var engineReady = false

    private val account = AccountBridge(context).also { bridge ->
        bridge.oauthEventSink = { event -> oauthEventSink?.invoke(event) }
        bridge.oauth = DeepSeekOAuth(context) { _ ->
            // token 已由 DeepSeekOAuth 存入私有偏好，不外泄到 WebView。
        }.also { oauth ->
            oauth.eventSink = { event -> bridge.oauthEventSink?.invoke(event) }
            oauth.onGrantCommitted = {
                pendingOAuthToken = context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
                    .getString("account.oauth.token", null)?.takeIf { it.isNotBlank() }
                // init 阶段 callback 不会触发；真实 OAuth 回调时引擎已就绪，立即消费。
                if (engineReady) flushPendingOAuthToken()
            }
        }
    }

    /**
     * 把浏览器 OAuth 的 token 作为推理凭据，但绝不覆盖用户已有的 API Key。
     *
     * DSH 用同一个 `DEEPSEEK_API_KEY` 引用承载两类凭据；之前无条件写入 token，
     * 会把用户填的 sk-... 密钥永久替换成 base64 token，退出登录后报「API 密钥无效」。
     * 只有在该引用未配置时才写入 token，并记录标记以便退出登录时清理。
     */
    private fun flushPendingOAuthToken() {
        val token = pendingOAuthToken ?: return
        pendingOAuthToken = null
        val prefs = context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
        if (!prefs.getString("credential.DEEPSEEK_API_KEY", "").isNullOrBlank()) return
        runCatching {
            engine.handle("credentials.set", JSONObject().put("ref", "DEEPSEEK_API_KEY").put("value", token))
            prefs.edit().putBoolean(OAUTH_CREDENTIAL_INSTALLED, true).apply()
            account.onCredentialChanged?.invoke()
        }
    }

    /** 设备端开发运行时（脚本/测试/依赖/自动化），走本机 token 校验的 HTTP RPC。 */
    private val devRuntime by lazy {
        DevRuntime(
            engine.exposedJsRuntime(),
            NpmProvider(context),
            { DirectoryPicker.selectedPath()?.takeIf { it.isNotBlank() } ?: shell.appHome() },
            // 与页面桥共用同一审批判定。dev.run/test 在 standard/permissive 下保持
            // 免弹窗（已验证主路径），install/automate 与 strict 下全部走门禁；
            // 门禁异常或拿不到会话一律 fail-closed。
            authorize = { op, args ->
                try {
                    engine.authorizeDevRuntime(op, args)
                } catch (_: Exception) {
                    false
                }
            },
        )
    }

    /** 真正 CPython/WASM 运行时；JS/dev_run 路径不变。 */
    private val pythonRuntime by lazy { PythonCompat(engine.exposedJsRuntime()) }

    private val scheduleStore get() = engine.exposedScheduleStore()
    private val typert by lazy { TypertRoutes(context, engine, dshCommands) }
    private val typertExtra by lazy { TypertExtra(this, engine) }
    private val deviceTypert by lazy { DeviceTypertBridge(context) }

    /** 由 Activity 注入的系统相机通道：拍照由用户亲手完成，结果落到工作区。 */
    @Volatile
    var cameraCapture: (() -> String)? = null

    /**
     * 内建浏览器：宿主持有唯一一个后台 WebView，DesktopBridge 的 browser.* 桥与
     * 引擎的 browser_* 工具共用它。截图写入 SAF 选中的工作区；未选工作区时退到应用
     * 私有目录，并在结果里明确标注 inWorkspace=false，绝不伪造工作区路径。
     */
    val browser: ai.deepseek.dsh.android.browser.InAppBrowser by lazy {
        ai.deepseek.dsh.android.browser.InAppBrowser(
            context,
            workspaceDir = {
                val selected = DirectoryPicker.selectedPath()
                if (!selected.isNullOrBlank() && !selected.startsWith("content://")) File(selected) else null
            },
            fullAccess = { approvalPolicy.isFullAccess() },
        )
    }

    /**
     * 引擎侧浏览器工具入口，形状与 screenOps 一致，便于 DshHostEngine 的
     * browser_open / browser_dom / browser_screenshot / browser_click 工具直接转调。
     * 返回 JSON 文本，调用方必须按 ok/error 判定成功失败。
     */
    val browserOps: (String, JSONObject) -> String = { op, args -> browser.callSync(op, args) }

    /** 上次尝试无障碍自愈的时刻（毫秒），用于限流。 */
    @Volatile
    private var lastA11yHealAtMs: Long = 0L

    /**
     * 设备内建 shell 命令：`dshctl` 不是系统二进制，但在设备 shell 入口拦截后
     * 统一走这里，使 AI 能用 bash 调度所有设备能力。
     */
    private val dshCtl by lazy {        DshCtl(
            context,
            { DeviceCapabilities(context, { key ->
                val perms = when (key) {
                    "camera" -> arrayOf(android.Manifest.permission.CAMERA)
                    "microphone" -> arrayOf(android.Manifest.permission.RECORD_AUDIO)
                    "notifications" -> if (android.os.Build.VERSION.SDK_INT >= 33)
                        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
                    else -> emptyArray()
                }
                if (perms.isEmpty()) false
                else {
                    val requester = permissionRequester
                    if (requester == null) false else { requester(perms); true }
                }
            }, this) },
            pairWireless = { code ->
                shell.pairWireless(code).also { if (it.first) dismissWirelessPairDialog() }
            },
            cameraCapture = {
                val selected = DirectoryPicker.selectedPath()
                val dir = if (!selected.isNullOrBlank() && !selected.startsWith("content://")) {
                    java.io.File(selected)
                } else context.filesDir
                if (!dir.isDirectory) dir.mkdirs()
                DeviceCamera.capture(context, java.io.File(dir, "photo-${System.currentTimeMillis()}.jpg"))
            },
            shellBackend = { shell.backend() },
            fsShell = { line ->
                val root = DirectoryPicker.selectedPath()?.takeIf { it.isNotBlank() } ?: shell.appHome()
                val result = shell.exec(line, root)
                "backend=${result.backend} exitCode=${result.exitCode}\nstdout=${result.stdout}\nstderr=${result.stderr}"
            },
            wirelessPairPrompt = {
                showWirelessPairDialog()
                "已发出通知栏配对对话框：请下拉通知栏，点击「DSH 无线调试配对」，输入开发者选项里显示的六位配对码。" +
                    "配对完成后执行 dshctl wireless status 复查（adb-wireless 表示提权通道已建立）。"
            },
        )
    }

    init {
        ai.deepseek.dsh.android.bridge.DshNotifier.bind(context)
        MediaCapture.bind(context)
        // 启动即清理历史遗留的重复挂载行，避免 Worker 一启动就 fail-fast。
        pluginPatchGuard.guardFile()
        // 修复旧版本 overlay 里硬编码的 /dsh/workspace/plugins/<name>/ 路径：
        // 插件实际挂载在 /dsh/node_modules/<name>/，错误路径导致 import ENOENT、
        // 装载成功却无任何新增内容。只改一次（marker 守卫）。
        try { pluginAdapter.migrateInstalledOverlays() } catch (e: Exception) {
            android.util.Log.w("LocalDshHost", "overlay migration skipped: ${e.message}")
        }
        shell.fullAccessProvider = { approvalPolicy.isFullAccess() }
        // pm clear / settings put 等破坏性命令的令牌必须由宿主钉到当前工具会话审批；
        // 无会话（例如插件直连 RPC）一律拒绝，confirm() 才会真正执行已批准的操作。
        shell.confirmationGate = { kind, description, token ->
            engine.requestShellConfirmation(kind, description, token)
        }
        shell.builtinHandler = { line -> dispatchBuiltin(line) }
        // device.shell.exec 走 DeviceTypertBridge；复用同一个 DeviceShell 实例，
        // 否则两套 shell 会各自做 mDNS 发现/握手，后端状态也可能漂移。
        deviceTypert.attachHost(this)
        deviceTypert.attachShell(shell)
        // engine 在本 init 块之后才赋值，因此这里用 lambda 延迟取用：
        // provider 被调用时 engine 早已就绪。
        deviceTypert.attachJobs { engine.jobListProvider()() }
        deviceTypert.attachJobStarter { command, label -> engine.jobStarter()(command, label) }
        deviceTypert.setShellBuiltinHandler { line -> dispatchBuiltin(line) }
        // 配对信任的 adb key 持久化在私有偏好里，但 shell 通道是进程内状态：
        // 重启后后台自动重建 uid 2000 通道，避免回退到 app-uid。只在这里做一次，
        // DeviceTypertBridge 不再另起线程重复发现。
        Thread {
            try {
                if (ai.deepseek.dsh.android.bridge.CapabilityManager.isWirelessDebuggingEnabled(context)) {
                    if (shell.enableWirelessPrivileges(15_000)) {
                        ApkBuildToolchain.ensureInstalled(context, shell)
                    }
                }
            } catch (_: Exception) {}
        }.start()
        // 用户打开开关后提权通道可能由其他路径建立；持续检查并在已提权时撤销配对通知。
        Thread({
            while (!Thread.currentThread().isInterrupted) {
                try {
                    if (hasPrivilegedChannel()) {
                        dismissWirelessPairDialog()
                        // 提权通道也可能由用户稍后开启；此时补装 APK 编译工具链。
                        if (!ApkBuildToolchain.isInstalled()) {
                            ApkBuildToolchain.ensureInstalled(context, shell)
                        }
                        // 提权可用时顺带自愈被系统清掉的无障碍开关（见 healAccessibilityIfDropped）。
                        healAccessibilityIfDropped()
                    }
                    Thread.sleep(3_000)
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {}
            }
        }, "dsh-wireless-pair-reaper").apply { isDaemon = true }.start()
    }

    /**
     * 无障碍掉权限自愈。
     *
     * 现象：系统提示「无障碍服务出现异常」后，DSH 的无障碍服务会被系统从
     * `enabled_accessibility_services` 里摘掉（实测该值变成 null），此后
     * computer_use 全部不可用，用户在系统设置里看到的是「未开启」。
     *
     * 平台侧证据：system_server 在扫描绑定时打印
     * `AccessibilityManagerService: Ignoring non-encryption-aware service
     * ComponentInfo{ai.deepseek.dsh.android/...DshAccessibilityService}` ——
     * 系统主动忽略了我们的服务（设备重启后用户未解锁时尤其明显），随后启用项被清空。
     *
     * 自愈机制：DSH 已有 uid 2000 的提权通道，`settings put secure
     * enabled_accessibility_services` 在该身份下可写。因此这里在检测到
     * 「我们自己的服务曾连接过、但现在不在启用列表里」时，用提权通道把组件名
     * 重新写回启用列表（**合并**已有项，不覆盖别人的服务），并恢复总开关。
     *
     * 边界：只恢复**本应用自己的**无障碍服务，且必须有历史连接记录
     * （用户确实开过）；从未开过的不擅自开启——那是用户的选择权。
     */
    private fun healAccessibilityIfDropped() {
        if (ai.deepseek.dsh.android.host.AccessibilityState.isEnabledInSettings(context)) return
        // 从未连接过 = 用户没开过，不擅自开启。
        if (!ai.deepseek.dsh.android.bridge.DshAccessibilityService.wasEverConnected(context)) return
        val now = System.currentTimeMillis()
        if (now - lastA11yHealAtMs < A11Y_HEAL_INTERVAL_MS) return
        lastA11yHealAtMs = now
        val target = ai.deepseek.dsh.android.bridge.DshAccessibilityService.serviceComponentShort(context)
        if (target.isBlank()) return
        // 合并写入：读出当前列表（可能包含别的应用的服务），只追加自己这一项。
        // 必须走提权直通（execPrivilegedRaw）：API 层没有 WRITE_SECURE_SETTINGS 权限，
        // 且 `settings put` 在 API 层只会挂起等审批，永远写不进去。
        val current = shell.execPrivilegedRaw("settings get secure enabled_accessibility_services", 15_000)
        val existing = current.stdout.trim()
        if (existing.split(':').any { it.equals(target, ignoreCase = true) }) return
        val merged = if (existing.isBlank() || existing.equals("null", ignoreCase = true)) {
            target
        } else {
            "$existing:$target"
        }
        val cmd = "settings put secure enabled_accessibility_services '$merged'; " +
            "settings put secure accessibility_enabled 1"
        val result = shell.execPrivilegedRaw(cmd, 20_000)
        if (result.exitCode == 0) {
            android.util.Log.i("DshHost", "a11y self-heal: re-enabled $target via privileged shell")
        } else {
            android.util.Log.w(
                "DshHost",
                "a11y self-heal failed for $target: exit=${result.exitCode} ${result.stderr.take(120)}",
            )
        }
    }

    /**
     * shell 内建命令出口：绝不在这里替用户确认令牌。
     * DshCtl 的 pendingConfirmation 是审批门禁的一部分；引擎的 dshctl 工具会走
     * requestApproval → confirm，shell 直通路径只能把标记原样交给调用方。
     */
    private fun dispatchBuiltin(line: String): String {
        val output = dshCtl.run(line) ?: "未知 dshctl 命令：$line"
        return try {
            val json = JSONObject(output)
            if (json.optBoolean("pendingConfirmation")) {
                "$output\n此操作尚未执行；必须由宿主审批门禁在用户确认后调用 dshctl.confirm(token, true)。"
            } else output
        } catch (_: Exception) {
            output
        }
    }

    /** 配对成功后撤销 ongoing 通知，避免「已提权」后仍残留可点击的配对入口。 */
    fun dismissWirelessPairDialog() {
        try {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                .cancel(WIRELESS_NOTIFICATION_ID)
        } catch (_: Exception) {}
    }

    private val engine = DshHostEngine(context).also { e ->
        e.directoryPicker = { pickDirectorySync() }
        e.shellExec = { command, cwd -> shell.exec(command, cwd) }
        e.jsShellHost = this
        e.pairWireless = { code -> shell.pairWireless(code) }
        account.onCredentialChanged = { e.refreshCredentials() }
        account.isConfiguredOverride = { e.llmConfigView().optBoolean("hasApiKey") }
        e.capabilities = DeviceCapabilities(context, { key ->
            val perms = when (key) {
                "camera" -> arrayOf(android.Manifest.permission.CAMERA)
                "microphone" -> arrayOf(android.Manifest.permission.RECORD_AUDIO)
                "notifications" -> if (android.os.Build.VERSION.SDK_INT >= 33)
                    arrayOf(android.Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
                else -> emptyArray()
            }
            if (perms.isEmpty()) false
            else {
                val requester = permissionRequester
                if (requester == null) false else { requester(perms); true }
            }
        }, this)
        e.screenOps = { op, args ->
            // 结构化结果以 JSON 文本回传；engine 目前只看是否为 null 判定 isError，
            // 因此这里绝不把失败伪装成「未找到」之类的一句话成功文案。
            fun failure(code: String, message: String) = JSONObject()
                .put("ok", false)
                .put("code", code)
                .put("message", message)
                .put("error", JSONObject().put("code", code).put("message", message))
                .put("action", op)
                .toString()
            val svc = ai.deepseek.dsh.android.bridge.DshAccessibilityService.instance
            if (svc == null || !AccessibilityState.isUsable(context)) {
                failure("SERVICE_UNAVAILABLE", "无障碍服务未启用或未连接，请在「设备权限」中开启")
            } else {
                // 统一入口：describe/click/input/home/back + tap_xy/swipe_xy 坐标点击，
                // 以及跨 App 多窗口 describe。结果结构化，失败不伪装成功。
                svc.performScreenAction(op, args).toJson().put("action", op).toString()
            }
        }
    }

    init {
        engineReady = true
        // 引擎初始化完成后再落 OAuth token，避免初始化期访问未赋值的 engine。
        flushPendingOAuthToken()
    }

    fun oauthStart(): org.json.JSONObject = account.oauthStart()
    fun oauthStatus(): org.json.JSONObject = account.oauthStatus()
    fun oauthCancel(): Boolean = account.oauthCancel()
    fun oauthSignOut(): Boolean {
        val removed = account.oauthSignOut()
        val prefs = context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
        if (prefs.getBoolean(OAUTH_CREDENTIAL_INSTALLED, false)) {
            prefs.edit()
                .remove("credential.DEEPSEEK_API_KEY")
                .remove(OAUTH_CREDENTIAL_INSTALLED)
                .apply()
            runCatching { engine.handle("credentials.unset", JSONObject().put("ref", "DEEPSEEK_API_KEY")) }
            account.onCredentialChanged?.invoke()
        }
        return removed
    }
    fun oauthHandleCallback(code: String, state: String): String = account.oauthHandleCallback(code, state)

    /** 供宿主内其它组件投递 OAuth 结果事件；只转发，不附加机密字段。 */
    fun emitOAuthResult(event: JSONObject) = oauthEventSink?.invoke(event)

    fun accountStatus(): org.json.JSONObject = account.status()

    fun accountSignOut(): Boolean = account.signOut()

    fun accountSetApiKey(key: String): Boolean = account.setApiKey(key)

    /** preview 是主路径，classic 是回退；与 MainActivity 读取同一偏好。 */
    fun isPreviewMode(): Boolean = try {
        context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
            .getBoolean("use_preview_host", true)
    } catch (_: Exception) {
        true
    }

    /** 只回状态，不回密钥文本；供页面诊断与宿主桥使用。 */
    fun previewCredentialStatus(): org.json.JSONObject =
        PreviewCredentialBridge(context).describe()

    /**
     * 当前审批预设（strict|standard|permissive）。优先用引擎持有的同一实例，
     * 避免两个 ApprovalPolicy 各自缓存导致切换后判定口径不一致。
     */
    /** 完全权限（permissive）下不再施加 URL / 外链白名单。 */
    fun isFullAccess(): Boolean = approvalPolicy.isFullAccess()

    fun approvalPresetGet(): String =
        runCatching { engine.approvalPreset() }.getOrElse { approvalPolicy.preset() }

    /** 切换审批预设；非法值不改写偏好，并让引擎向会话注入策略变更事件。 */
    fun approvalPresetSet(value: String): Boolean =
        runCatching { engine.switchApprovalPreset(value) }.getOrElse { approvalPolicy.setPreset(value) }

    /** 可选审批预设清单，供桥接层返回给 UI。 */
    fun approvalPresetList(): org.json.JSONArray =
        org.json.JSONArray().put("strict").put("standard").put("permissive")

    fun pluginOverlayList(): org.json.JSONArray = pluginOverlays.list()

    fun pluginOverlayInstall(url: String, name: String?): String = pluginOverlays.installFromUrl(url, name)

    fun pluginOverlayRemove(id: String): Boolean = pluginOverlays.remove(id)

    // ---- 设置页「内置插件」面板：读状态 + 持久化开关，不触碰工具执行 ----

    /** APK assets 内打包插件清单（含 SharedPreferences 中持久化的 enabled）。 */
    fun pluginBuiltinInventory(): org.json.JSONArray = engine.pluginManagerInventory()

    /** 内置 asset 插件的本地启用状态；不启动/停止 fiber，仅 inventory/describe 可见。 */
    fun pluginBuiltinSetEnabled(id: String, enabled: Boolean): org.json.JSONObject =
        engine.pluginSetEnabled(id, enabled)

    /** 会话插件卡片快照（预设层 id）的启用状态；未持久化的 id 不返回。 */
    fun pluginCardStates(ids: org.json.JSONArray): org.json.JSONObject = engine.pluginUiStates(ids)

    /** 持久化一张会话插件卡片的开关；只影响 UI 快照。 */
    fun pluginCardSetEnabled(id: String, enabled: Boolean): org.json.JSONObject =
        engine.pluginSetUiState(id, enabled)

    // ---- 插件启动失败恢复：页面与 Worker 都不可用时仍可调用 ----

    /** 记录一次 boot 失败，并从错误文本推断可疑 overlay。 */
    fun pluginBootFailed(message: String): JSONObject = pluginBootRecovery.reportFailure(message)

    /** 记录 boot 成功，并返回最近被恢复机制停用的插件清单（页面据此提示用户）。 */
    fun pluginBootOk(): JSONObject = pluginBootRecovery.reportSuccess()

    fun pluginDisable(id: String, reason: String = "用户停用"): JSONObject =
        pluginBootRecovery.disable(id, reason)

    fun pluginRecover(args: JSONObject): JSONObject = pluginBootRecovery.recover(args)

    fun pluginRecoveryStatus(): JSONObject = pluginBootRecovery.status()

    /** 安装 AI 在工作区自写的插件；返回结构化 {ok,id,name,activated:false,...}。 */
    fun pluginInstallLocal(path: String, name: String? = null): JSONObject =
        pluginAdapter.installFromWorkspace(path, JSONObject().put("name", name.orEmpty()))

    /**
     * 触发页面重载以激活新装 overlay。没有 WebView 钩子时如实报告未触发，
     * 绝不把「注册表已写入」冒充「插件已重载生效」。
     */
    fun pluginReload(): JSONObject {
        // 用户点「重载」前先自愈冲突补丁，保证重载后插件入口不会因重复挂载消失。
        val normalized = pluginPatchGuard.guardFile()
        val hook = reloadRequest
        hook?.invoke()
        return JSONObject()
            .put("ok", true)
            .put("restartRequired", true)
            .put("reloadTriggered", hook != null)
            .put("normalized", normalized)
            .put(
                "message",
                if (hook != null) "页面重载已触发；请用 window.__DSH_BOOT__.entries 验证插件激活"
                else "未找到页面重载通道，请手动重载 preview.html 后再验证",
            )
    }

    fun execShell(command: String, cwd: String?): DeviceShell.Result = shell.exec(command, cwd)

    fun shellBackend(): String = shell.probeIdentity(refresh = false).backend
    fun hasPrivilegedChannel(): Boolean = shell.probeIdentity(refresh = false).privileged
    fun shellIdentity(): JSONObject = shell.identityStatus(refresh = true)

    /** 用户在设置页点「无线调试提权」时直接弹出配对对话框。 */
    fun openWirelessPairDialog() {
        val intent = Intent(context, ai.deepseek.dsh.android.bridge.WirelessPairActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /**
     * Shizuku 风格的配对入口：通知栏弹出可输入六位配对码的对话框。
     * 返回 false 表示通知没有真正发出（权限被拒或系统拒绝），调用方不能当作已成功。
     */
    fun showWirelessPairDialog(message: String? = null): Boolean {
        // 已配对且提权通道已建立时不需要六位码；撤销残留的配对输入框，不发布新通知。
        if (hasPrivilegedChannel()) {
            dismissWirelessPairDialog()
            return true
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            android.widget.Toast.makeText(
                context,
                "通知权限未开启：请到 设置 → 设备权限 → 通知 开启后再使用无线调试配对",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            return false
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                android.app.NotificationChannel(
                    WIRELESS_CHANNEL_ID, "DSH 无线调试配对", android.app.NotificationManager.IMPORTANCE_HIGH,
                ).apply { description = "点击输入开发者选项显示的六位配对码" }
            )
        }
        // 配对码直接在通知栏输入（RemoteInput），不打开应用内部页面：
        // 否则系统「使用配对码配对设备」页面一旦失焦就会取消配对。
        val remoteInput = androidx.core.app.RemoteInput.Builder(ai.deepseek.dsh.android.bridge.WirelessPairReceiver.KEY_PAIR_CODE)
            .setLabel("六位配对码")
            .build()
        val pairIntent = Intent(context, ai.deepseek.dsh.android.bridge.WirelessPairReceiver::class.java)
            .setAction(ai.deepseek.dsh.android.bridge.WirelessPairReceiver.ACTION)
        val pairPending = PendingIntent.getBroadcast(
            context, WIRELESS_REQUEST_CODE, pairIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val pairAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_input_add, "输入配对码", pairPending,
        ).addRemoteInput(remoteInput).build()
        val notification = NotificationCompat.Builder(context, WIRELESS_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("DSH 无线调试配对")
            .setContentText(message ?: "点「输入配对码」在通知栏填写六位配对码")
            .addAction(pairAction)
            .setOngoing(true)
            .setCategory(android.app.Notification.CATEGORY_SYSTEM)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        return try {
            manager.notify(WIRELESS_NOTIFICATION_ID, notification)
            true
        } catch (e: Exception) {
            android.widget.Toast.makeText(
                context,
                "配对通知发出失败：${e.message ?: e.javaClass.simpleName}",
                android.widget.Toast.LENGTH_LONG,
            ).show()
            false
        }
    }

    /**
     * 输入配对码后执行完整流程：mDNS 配对 → 建立 adb shell 通道。
     * 必须在后台线程调用（mDNS 等待最长 30 秒）。
     */
    fun pairAndEnableWireless(code: String): Pair<Boolean, String> {
        val trimmed = code.trim()
        if (trimmed.length != 6 || trimmed.any { it !in '0'..'9' }) {
            return false to "配对码必须是 6 位数字"
        }
        val (paired, reason) = shell.pairWireless(trimmed)
        // ok 表示「配对成功」，而不是「恰好这次连接也成功」。
        // 配对成功但 adbd 尚未发布 connect 服务不是失败，文案必须区分。
        if (!paired) return false to "配对失败：$reason"
        val enabled = shell.enableWirelessPrivileges()
        if (enabled) {
            // 提权成功：通知栏配对入口自动消失。
            dismissWirelessPairDialog()
            return true to "配对成功，无线调试提权通道已建立（uid 2000）"
        }
        return true to "配对成功（应用公钥已获 adbd 信任），但提权通道尚未就绪；" +
            "请稍后执行 dshctl wireless enable，当前后端仍为 ${shell.backend()}。"
    }


    fun enableWirelessPrivileges(): Boolean = shell.enableWirelessPrivileges()

    fun jsRuntime(): JsRuntime = engine.exposedJsRuntime()
    fun jsBridgeHandlers(): JsBridgeHandlers = engine.exposedJsBridgeHandlers()
    fun attachmentFromUri(uri: String) = engine.exposedAttachmentFromUri(uri)
    fun setJsEvaluator(evaluator: JsRuntime.Evaluator) = jsRuntime().setEvaluator(evaluator)

    fun llmConfigView(): org.json.JSONObject = engine.llmConfigView()
    fun setLlmConfig(baseURL: String?, apiKey: String?, model: String?) =
        engine.setLlmConfig(baseURL, apiKey, model)

    /** 把 latest_reminder 开关同步进 Worker 可读的 llm-deepseek settings 命名空间。 */
    fun syncLatestReminderSetting(enabled: Boolean) = engine.syncLatestReminderSetting(enabled)

    /** 由 MainActivity 注入：在系统 SAF 选择器中挑选工作区文件夹。 */
    @Volatile
    var directoryPicker: (() -> Unit)? = null

    /** 由 MainActivity 注入：运行时权限弹窗（相机/ microphone / 通知）。 */
    @Volatile
    var permissionRequester: ((Array<String>) -> Unit)? = null

    /** 拉起系统目录选择器并同步等待结果；调用方需放在非主线程。 */
    fun pickDirectorySync(): String? = DirectoryPicker.pickSync({
        directoryPicker?.invoke()
        Unit
    })

    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    private var server: ServerSocket? = null
    private val sseSockets = CopyOnWriteArrayList<Socket>()

    /**
     * APK assets 是只读且进程内不变的；启动期 WebView 会重复取同一批 html/js/css。
     * 原路径每次请求都 open() 探测候选再 open().readBytes()，这里缓存“小资源”的
     * 解析结果与字节，命中后不再触碰 assets。
     *
     * 大归档（vfs-image.tar.gz.bin，约 13.66 MB）超过普通单文件上限，单独走一个
     * “单槽”缓存：只保留最近读取的一条大资源，命中后不再从 assets 重复读 13 MB；
     * 条目绑定 APK 版本指纹，升级后自动失效。用双检锁保证页面与 Worker 几乎同时
     * 请求时只读一次 assets。HTTP 响应仍由 [send] 统一带 Cache-Control: no-store，
     * 浏览器侧缓存语义不变。
     */
    private class CachedAsset(val bytes: ByteArray, val contentType: String)
    /** 大资源单槽条目；stamp 变化即失效（APK 升级 / assets 变更）。 */
    private class LargeAssetEntry(val stamp: String, val path: String, val asset: CachedAsset)
    private val staticAssetCache = ConcurrentHashMap<String, CachedAsset>()
    private val cachedAssetBytes = AtomicLong(0)
    @Volatile private var largeAssetCache: LargeAssetEntry? = null
    private val largeAssetLock = Any()

    /** 进程内不变的 APK 指纹；进程重启（含升级）后自然重建。 */
    private val apkStamp: String by lazy {
        try {
            val pi = context.packageManager.getPackageInfo(context.packageName, 0)
            "${pi.longVersionCode}@${pi.lastUpdateTime}"
        } catch (e: Exception) {
            "unknown"
        }
    }

    /** 只有已知大归档走单槽缓存；index-*.js 由提高后的普通单文件上限覆盖。 */
    private fun isLargeAssetPath(path: String): Boolean = path.contains("vfs-image.tar.gz")

    private fun loadStaticAsset(path: String): CachedAsset? {
        staticAssetCache[path]?.let { return it }
        largeAssetCache?.let { if (it.stamp == apkStamp && it.path == path) return it.asset }

        // 大资源双检锁：页面与 Worker 几乎同时取 13 MB 镜像时，避免两次 assets 读取。
        if (isLargeAssetPath(path)) {
            return synchronized(largeAssetLock) {
                largeAssetCache?.let { if (it.stamp == apkStamp && it.path == path) it.asset else null }
                    ?: readStaticAsset(path, large = true)
            }
        }
        return readStaticAsset(path, large = false)
    }

    /** 真正从 assets 读取（探测优先级、字节与 MIME 判定不变），按容量决定是否入缓存。 */
    private fun readStaticAsset(path: String, large: Boolean): CachedAsset? {
        val assetPath = if (path == "/" || path.isEmpty()) "index.html" else path.trimStart('/')
        // 拒绝 .. / 反斜杠 / NUL 段：静态资源只能来自 APK assets 自身。
        if (assetPath.contains('\u0000') || assetPath.contains('\\') ||
            assetPath.split('/').any { it == "." || it == ".." }) return null
        // VFS 镜像以 .bin 存放，避免 aapt 把 .tar.gz 解压成 .tar；同时兼容旧命名。
        val candidates = mutableListOf(assetPath)
        if (!assetPath.endsWith(".bin")) candidates.add("$assetPath.bin")
        if (assetPath.endsWith(".gz")) candidates.add(assetPath.removeSuffix(".gz"))
        // 原来先 open()+close() 探测候选、再 open() 一次读内容；这里直接保留探测成功的
        // stream 读取，候选优先级、字节与 MIME 判定完全不变，只是少一次 asset 打开/关闭。
        var actual = ""
        var opened: java.io.InputStream? = null
        for (candidate in candidates) {
            val stream = try { context.assets.open(candidate) } catch (e: Exception) { null }
            if (stream != null) {
                actual = candidate
                opened = stream
                break
            }
        }
        val stream = opened ?: return null
        val raw = stream.use { it.readBytes() }
        // 逐字流式透传：给 preview Worker 顶部拼接 LLM 增量旁路脚本（资产文件本身不变）。
        val bytes = if (actual.contains("/preview/worker-") && actual.endsWith(".js")) {
            WorkerLiveDeltaPreamble.bytes + raw
        } else {
            raw
        }
        val entry = CachedAsset(bytes, mimeOf(actual))
        if (large) {
            if (bytes.size <= MAX_LARGE_ASSET_BYTES) {
                largeAssetCache = LargeAssetEntry(apkStamp, path, entry)
            }
        } else if (bytes.size <= MAX_CACHED_ASSET_BYTES &&
            cachedAssetBytes.get() + bytes.size <= MAX_CACHED_ASSET_TOTAL_BYTES
        ) {
            if (staticAssetCache.putIfAbsent(path, entry) == null) {
                cachedAssetBytes.addAndGet(bytes.size.toLong())
            }
        }
        return entry
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        pool.execute {
            try {
                while (running.get()) {
                    Thread.sleep(5_000)
                    runCatching {
                        scheduleStore.due().let { due ->
                            for (i in 0 until due.length()) {
                                val item = due.optJSONObject(i) ?: continue
                                val content = org.json.JSONArray().put(org.json.JSONObject()
                                    .put("type", "text").put("text", item.optString("prompt")))
                                engine.handle("session.prompt", org.json.JSONObject()
                                    .put("sessionId", item.optString("sessionId"))
                                    .put("mode", "queue").put("content", content))
                            }
                        }
                    }.onFailure { Log.w(TAG, "schedule tick failed: ${it.message}") }
                }
            } catch (e: Exception) {
                Log.w(TAG, "scheduler stopped: ${e.message}")
            }
        }
        pool.execute {
            try {
                val srv = ServerSocket()
                srv.bind(InetSocketAddress("127.0.0.1", PORT), 64)
                server = srv
                Log.i(TAG, "local dsh host listening on 127.0.0.1:$PORT")
                while (running.get()) {
                    try {
                        val socket = srv.accept()
                        pool.execute { handle(socket) }
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "accept failed: ${e.message}")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "failed to start local host: ${e.message}", e)
                running.set(false)
            }
        }
    }

    fun stop() {
        running.set(false)
        try { server?.close() } catch (_: Exception) {}
        sseSockets.forEach { try { it.close() } catch (_: Exception) {} }
        terminalStreams.closeAll()
        // 合并写的后台线程不在 pool 内；退出前把最后一批状态落盘，避免丢事件。
        engine.flushState()
        pool.shutdownNow()
    }

    /** WebSocket Origin 白名单：只允许本机页面，拒绝任意外部来源的跨站建链。 */
    private fun isAllowedWsOrigin(origin: String): Boolean = try {
        val uri = java.net.URI(origin)
        val host = uri.host?.lowercase()
        (uri.scheme == "http" || uri.scheme == "https") &&
            (host == "127.0.0.1" || host == "localhost" || host == "[::1]" || host == "::1") &&
            (uri.port == -1 || uri.port == PORT)
    } catch (_: Exception) {
        false
    }

    // ---- preview 平台 API 同源反向代理（严格白名单，不做任意 URL 转发） ----

    private data class UpstreamRequest(val url: String, val method: String, val streaming: Boolean = false)

    /** 只映射列出的平台端点；任何未在白名单内的路径都返回 null，由后续 RPC/静态路由处理。 */
    private fun proxyTarget(method: String, path: String, rawPath: String): UpstreamRequest? {
        if (!isPreviewMode()) return null
        val query = rawPath.substringAfter("?", "").let { if (it.isEmpty()) "" else "?$it" }
        fun upstream(origin: String, upstreamPath: String) =
            UpstreamRequest(origin + upstreamPath + query, method)
        return when {
            method == "POST" && path in PLATFORM_POST_PATHS ->
                upstream("https://platform.deepseek.com", path.removePrefix("/api/platform"))
            method == "GET" && path in PLATFORM_GET_PATHS ->
                upstream("https://platform.deepseek.com", path.removePrefix("/api/platform"))
            (method == "GET" || method == "POST") && path.startsWith(HARNESS_NOTIFICATIONS) -> {
                val tail = path.removePrefix(HARNESS_NOTIFICATIONS)
                if (tail.matches(HARNESS_TAIL_PATTERN))
                    upstream("https://harness.deepseek.com", path.removePrefix("/api/harness"))
                else null
            }
            // WorkBuddy 插件的 OAuth 在浏览器/Worker 里直连 codebuddy.cn 会被 CORS 拒绝
            // （上游不返回 Access-Control-Allow-Origin）。插件 overlay 已把 CN base 指向
            // 这里的同源前缀；只透传 /v2/plugin/* 到那一个品牌域。
            (method == "GET" || method == "POST") && path.startsWith(WORKBUDDY_PROXY_PREFIX) -> {
                val upstreamPath = path.removePrefix("/api/workbuddy")
                if (upstreamPath.startsWith("/v2/plugin/"))
                    upstream("https://www.codebuddy.cn", upstreamPath)
                else null
            }
            (method == "GET" || method == "POST") && path.startsWith(WORKBUDDY_GLOBAL_PROXY_PREFIX) -> {
                val upstreamPath = path.removePrefix("/api/workbuddy-global")
                if (upstreamPath.startsWith("/v2/plugin/"))
                    upstream("https://www.workbuddy.ai", upstreamPath)
                else null
            }
            // WorkBuddy 全量上游代理：Worker 里跨源 fetch 会被 CORS 拒绝（codebuddy.cn /
            // copilot.tencent.com / workbuddy.ai 都不回 Access-Control-Allow-Origin），
            // 而对话、目录、计费都要直连这些主机。主机名走白名单，路径原样透传，
            // 响应**流式**回传（SSE 不能整包缓冲）。
            (method == "GET" || method == "POST") && path.startsWith(WB_UPSTREAM_PREFIX) -> {
                val rest = path.removePrefix(WB_UPSTREAM_PREFIX)
                val host = rest.substringBefore('/').lowercase()
                if (host in WB_UPSTREAM_HOSTS) {
                    UpstreamRequest("https://$host/" + rest.substringAfter('/', "") + query, method, streaming = true)
                } else null
            }
            else -> null
        }
    }

    /** micropip 的 PyPI 下载走同源白名单代理；只放 pypi.org/simple 与 files.pythonhosted.org/packages。 */
    private fun servePypiProxy(socket: Socket, rawUrl: String?, accept: String?) {
        var current = try { java.net.URL(rawUrl ?: "") } catch (_: Exception) { null }
        fun allowed(u: java.net.URL?): Boolean {
            val h = u?.host?.lowercase() ?: return false
            return u.protocol == "https" &&
                ((h == "pypi.org" && u.path.startsWith("/simple/")) ||
                 (h == "files.pythonhosted.org" && u.path.startsWith("/packages/")))
        }
        if (!allowed(current)) {
            send(socket, 400, "application/json",
                JSONObject().put("ok", false).put("error", "invalid-pypi-url").toString().toByteArray(Charsets.UTF_8))
            return
        }
        var conn: java.net.HttpURLConnection? = null
        try {
            repeat(4) {
                conn = (current!!.openConnection() as java.net.HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", accept?.takeIf { it.isNotBlank() } ?: "*/*")
                }
                val code = conn!!.responseCode
                if (code in 300..399) {
                    val next = conn!!.getHeaderField("Location")
                        ?.let { loc -> runCatching { java.net.URL(current, loc) }.getOrNull() }
                    conn!!.disconnect()
                    conn = null
                    if (next == null || !allowed(next)) throw IllegalArgumentException("redirect outside PyPI allowlist")
                    current = next
                    return@repeat
                }
                val bytes = (if (code in 200..299) conn!!.inputStream else conn!!.errorStream)
                    ?.use { it.readBytes() } ?: ByteArray(0)
                val ct = conn!!.contentType ?: "application/octet-stream"
                send(socket, code, ct, bytes) // wheel 是二进制，禁止转 String
                return
            }
            send(socket, 502, "application/json",
                JSONObject().put("ok", false).put("error", "pypi redirect limit").toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            send(socket, 502, "application/json",
                JSONObject().put("ok", false).put("error", "pypi proxy failed").toString().toByteArray(Charsets.UTF_8))
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 插件外部 API 的同源代理。WebView 的 fetch 受 CORS 限制而桌面 Node 不受，
     * 因此把 query 里的 url 交给宿主 HttpURLConnection，原样转发方法/请求头/请求体
     * 与响应状态/头/体。只允许 https 公网地址，拒绝本地/环回/内网以防 SSRF。
     */
    private fun serveHttpProxy(
        socket: Socket,
        method: String,
        rawUrl: String?,
        body: ByteArray,
        requestLines: List<String>,
    ) {
        val target = try { java.net.URL(rawUrl ?: "") } catch (_: Exception) { null }
        fun allowed(u: java.net.URL?): Boolean {
            if (u == null || u.protocol.lowercase() != "https") return false
            val host = u.host.lowercase()
            if (host == "localhost" || host.endsWith(".localhost") || host == "127.0.0.1" || host == "::1") return false
            val addr = try { java.net.InetAddress.getByName(host) } catch (_: Exception) { return false }
            if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isAnyLocalAddress) return false
            return true
        }
        if (!allowed(target)) {
            send(socket, 400, "application/json",
                JSONObject().put("ok", false).put("error", "invalid-proxy-url").toString().toByteArray(Charsets.UTF_8))
            return
        }
        var conn: java.net.HttpURLConnection? = null
        try {
            var current = target!!
            repeat(3) {
                conn = (current.openConnection() as java.net.HttpURLConnection).apply {
                    this.requestMethod = method
                    connectTimeout = 15_000
                    readTimeout = 90_000
                    instanceFollowRedirects = false
                    doInput = true
                    // Forward safe, CORS-relevant request headers; skip hop-by-hop and host.
                    val skip = setOf("host", "connection", "content-length", "accept-encoding", "origin", "referer")
                    for (line in requestLines) {
                        val i = line.indexOf(':')
                        if (i <= 0) continue
                        val name = line.substring(0, i).trim()
                        val value = line.substring(i + 1).trim()
                        if (name.equals("X-Dsh-Local-Token", true) || name.lowercase() in skip) continue
                        setRequestProperty(name, value)
                    }
                    if (body.isNotEmpty() && method !in setOf("GET", "HEAD")) {
                        doOutput = true
                        outputStream.use { it.write(body) }
                    }
                }
                val code = conn!!.responseCode
                if (code in 300..399) {
                    val next = conn!!.getHeaderField("Location")
                        ?.let { loc -> runCatching { java.net.URL(current, loc) }.getOrNull() }
                    conn!!.disconnect()
                    conn = null
                    if (next == null || !allowed(next)) throw IllegalArgumentException("redirect outside allowlist")
                    current = next
                    return@repeat
                }
                val out = (if (code in 200..299) conn!!.inputStream else runCatching { conn!!.errorStream }.getOrNull())
                    ?.use { it.readBytes() } ?: ByteArray(0)
                val ct = conn!!.contentType ?: "application/octet-stream"
                send(socket, code, if (ct.contains("charset")) ct else "$ct; charset=utf-8", out)
                return
            }
            send(socket, 502, "application/json",
                JSONObject().put("ok", false).put("error", "proxy redirect limit").toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            send(socket, 502, "application/json",
                JSONObject().put("ok", false).put("error", "proxy failed: ${e.message ?: e.javaClass.simpleName}")
                    .toString().toByteArray(Charsets.UTF_8))
        } finally {
            conn?.disconnect()
        }
    }

    /** Worker 的全局 fetch 受 CORS 限制；同源 web_fetch 由宿主服务器端取回。 */
    private fun serveWebFetch(
        socket: Socket, rawUrl: String?, sandboxMode: String? = null, requestedMaxBytes: String? = null,
    ) {
        // 默认保持原有 256 KiB；调用方可显式提高以读取完整的结构化索引，但服务端硬上限固定为 8 MiB。
        val limit = requestedMaxBytes?.toLongOrNull()
            ?.coerceIn(1L, WEBFETCH_MAX_BYTES.toLong())?.toInt()
            ?: WEBFETCH_DEFAULT_MAX_BYTES
        val unrestricted = approvalPolicy.isFullAccess() || sandboxMode == "danger-full-access"
        val target = try {
            java.net.URL(rawUrl ?: "")
        } catch (_: Exception) { null }
        if (target == null || (!unrestricted && target.protocol !in setOf("http", "https"))) {
            send(socket, 400, "application/json",
                JSONObject().put("ok", false).put("error", "invalid-url").toString().toByteArray(Charsets.UTF_8))
            return
        }
        var conn: java.net.HttpURLConnection? = null
        try {
            conn = target.openConnection() as java.net.HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("Accept", "text/html,text/plain,*/*")
            conn.instanceFollowRedirects = false
            conn.connect()
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val buffer = java.io.ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var total = 0
            var truncated = false
            stream?.use { input ->
                while (total < limit) {
                    val n = input.read(chunk, 0, minOf(chunk.size, limit - total))
                    if (n < 0) break
                    buffer.write(chunk, 0, n)
                    total += n
                }
                // 超过上限时不返回半截 JSON，让调用方明确知道源过大而不是格式无效。
                truncated = total >= limit && input.read() != -1
            }
            if (truncated) {
                val resp = JSONObject()
                    .put("ok", false)
                    .put("status", code)
                    .put("url", target.toString())
                    .put("error", "too-large")
                    .put("bytes", total)
                    .put("maxBytes", limit)
                send(socket, 200, "application/json", resp.toString().toByteArray(Charsets.UTF_8))
                return
            }
            val body = String(buffer.toByteArray(), Charsets.UTF_8)
            val resp = JSONObject()
                .put("ok", code in 200..299)
                .put("status", code)
                .put("url", target.toString())
                .put("body", body)
            send(socket, 200, "application/json", resp.toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            val resp = JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)
            send(socket, 200, "application/json", resp.toString().toByteArray(Charsets.UTF_8))
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 透传 method / 请求头 / body，回传上游 status 与 body。
     * 只记录 method/path/字节数；绝不记录 token、authorization code、请求体或响应体。
     */
    private fun serveProxy(socket: Socket, lines: List<String>, bodyBytes: ByteArray, target: UpstreamRequest) {
        try {
            val conn = java.net.URL(target.url).openConnection() as java.net.HttpURLConnection
            conn.requestMethod = target.method
            conn.connectTimeout = 15_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = false
            val hopByHop = setOf(
                "host", "connection", "content-length", "transfer-encoding", "accept-encoding",
                "proxy-connection", "keep-alive", "upgrade", "te", "trailer",
            )
            // 浏览器/Worker 的 fetch 禁止设置 User-Agent（会被静默丢弃），WorkBuddy 上游
            // 又按 UA 校验客户端身份（例如 /v3/config 报 get coding copilot version error）。
            // Worker 侧包装器把原本的 UA 放进 X-Dsh-Upstream-UA，这里还原成真正的 User-Agent。
            var upstreamUa: String? = null
            lines.drop(1).forEach { line ->
                val i = line.indexOf(':')
                if (i <= 0) return@forEach
                val name = line.substring(0, i).trim()
                val value = line.substring(i + 1).trim()
                if (name.equals("X-Dsh-Upstream-UA", ignoreCase = true)) {
                    upstreamUa = value
                    return@forEach
                }
                if (name.equals("user-agent", ignoreCase = true)) return@forEach
                if (name.lowercase() !in hopByHop && value.isNotEmpty()) {
                    conn.setRequestProperty(name, value)
                }
            }
            if (!upstreamUa.isNullOrEmpty()) conn.setRequestProperty("User-Agent", upstreamUa)
            if (target.method in setOf("POST", "PUT", "PATCH")) {
                conn.doOutput = true
                conn.outputStream.use { it.write(bodyBytes) }
            }
            val status = conn.responseCode
            val bytes = (if (status < 400) conn.inputStream else conn.errorStream)
                ?.use { it.readBytes() } ?: ByteArray(0)
            val contentType = conn.contentType?.let {
                if (it.contains("charset", ignoreCase = true)) it else "$it; charset=utf-8"
            } ?: "application/json; charset=utf-8"
            send(socket, status, contentType, bytes)
        } catch (e: java.net.SocketTimeoutException) {
            sendProxyError(socket, "platform proxy timed out")
        } catch (e: Exception) {
            // 不回显异常文本：其中可能带 URL query 或上游响应片段。
            sendProxyError(socket, "platform proxy failed")
        }
    }

    /**
     * 流式上游代理：头一旦发出就逐块回传，绝不整包缓冲。
     * 对话是 SSE（一次生成可持续数十秒），缓冲会让客户端拿不到增量，
     * 30 秒读超时也会把长生成切断。
     */
    private fun serveStreamingProxy(socket: Socket, lines: List<String>, bodyBytes: ByteArray, target: UpstreamRequest) {
        var conn: java.net.HttpURLConnection? = null
        var headersSent = false
        try {
            conn = (java.net.URL(target.url).openConnection() as java.net.HttpURLConnection).apply {
                requestMethod = target.method
                connectTimeout = 15_000
                readTimeout = 180_000
                instanceFollowRedirects = false
            }
            val hopByHop = setOf(
                "host", "connection", "content-length", "transfer-encoding", "accept-encoding",
                "proxy-connection", "keep-alive", "upgrade", "te", "trailer",
            )
            // 同 serveProxy：还原被 Worker fetch 丢弃的 User-Agent。
            var upstreamUa: String? = null
            lines.drop(1).forEach { line ->
                val i = line.indexOf(':')
                if (i <= 0) return@forEach
                val name = line.substring(0, i).trim()
                val value = line.substring(i + 1).trim()
                if (name.equals("X-Dsh-Upstream-UA", ignoreCase = true)) {
                    upstreamUa = value
                    return@forEach
                }
                if (name.equals("user-agent", ignoreCase = true)) return@forEach
                if (name.lowercase() !in hopByHop && value.isNotEmpty()) {
                    conn!!.setRequestProperty(name, value)
                }
            }
            if (!upstreamUa.isNullOrEmpty()) conn!!.setRequestProperty("User-Agent", upstreamUa)
            if (target.method in setOf("POST", "PUT", "PATCH")) {
                conn!!.doOutput = true
                conn!!.outputStream.use { it.write(bodyBytes) }
            }
            val status = conn!!.responseCode
            val contentType = conn!!.contentType ?: "application/octet-stream"
            val header = buildString {
                append("HTTP/1.1 $status OK\r\n")
                append("Content-Type: $contentType\r\n")
                append("Cache-Control: no-store\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                // 不写 Content-Length：close-delimited，客户端读到 EOF 即结束。
                append("Connection: close\r\n\r\n")
            }.toByteArray()
            val out = socket.getOutputStream()
            out.write(header)
            out.flush()
            headersSent = true
            val input = if (status < 400) conn!!.inputStream else conn!!.errorStream
            if (input != null) {
                val buffer = ByteArray(8 * 1024)
                input.use { stream ->
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        out.flush()
                    }
                }
            }
            out.flush()
        } catch (e: java.net.SocketTimeoutException) {
            if (!headersSent) sendProxyError(socket, "platform proxy timed out") else runCatching { socket.close() }
        } catch (e: Exception) {
            if (!headersSent) sendProxyError(socket, "platform proxy failed") else runCatching { socket.close() }
        } finally {
            runCatching { conn?.disconnect() }
            runCatching { socket.close() }
        }
    }

    private fun sendProxyError(socket: Socket, message: String) {
        val body = JSONObject()
            .put("ok", false)
            .put("error", JSONObject().put("code", "PROXY_FAILED").put("message", message))
            .toString().toByteArray()
        send(socket, 502, "application/json; charset=utf-8", body)
    }

    // ---- preview VFS 持久化：JS 侧以 base64 整文件镜像，Kotlin 只做安全文件路由 ----

    private fun vfsOverlayRoot(): File = File(context.filesDir, "preview-vfs-overlay")

    /** 设备 shell 可见的附件镜像根：external files 对 app-uid 与 adb shell 都可见。 */
    private fun attachmentsMirrorRoot(): File? {
        val base = runCatching { context.getExternalFilesDir(null) }.getOrNull() ?: return null
        return File(base, ".dsh-attachments")
    }

    /** 把 overlay 中 home/attachments/<rel> 的单文件同步到设备可见镜像（失败不影响 VFS 保存）。 */
    private fun mirrorAttachmentFromOverlay(overlayFile: File) {
        try {
            val root = vfsOverlayRoot()
            val rel = overlayFile.relativeTo(root).path.replace(File.separatorChar, '/')
            val prefix = "home/attachments/"
            if (!rel.startsWith(prefix)) return
            val mirror = attachmentsMirrorRoot() ?: return
            val mirrorCanonical = mirror.canonicalPath
            val dst = File(mirror, rel.removePrefix(prefix))
            if (!dst.canonicalPath.startsWith(mirrorCanonical + File.separator)) return
            dst.parentFile?.mkdirs()
            overlayFile.copyTo(dst, overwrite = true)
            dst.setLastModified(overlayFile.lastModified())
        } catch (e: Exception) {
            Log.w("LocalDshHost", "mirror attachment failed: ${e.message}")
        }
    }

    private fun removeMirroredAttachment(path: String) {
        try {
            val prefix = "home/attachments/"
            if (!path.startsWith(prefix)) return
            val mirror = attachmentsMirrorRoot() ?: return
            val dst = File(mirror, path.removePrefix(prefix))
            if (!dst.canonicalPath.startsWith(mirror.canonicalPath + File.separator)) return
            if (dst.exists()) dst.delete()
        } catch (_: Exception) {}
    }

    /** 启动恢复时把已有附件补到镜像目录（已存在且大小一致则跳过）。 */
    private fun syncAttachmentsToMirror() {
        try {
            val attachments = File(vfsOverlayRoot(), "home/attachments")
            if (!attachments.isDirectory) return
            val mirror = attachmentsMirrorRoot() ?: return
            val mirrorCanonical = mirror.canonicalPath
            attachments.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val rel = file.relativeTo(attachments).path.replace(File.separatorChar, '/')
                val dst = File(mirror, rel)
                if (!dst.canonicalPath.startsWith(mirrorCanonical + File.separator)) return@forEach
                if (!dst.isFile || dst.length() != file.length()) {
                    try {
                        dst.parentFile?.mkdirs()
                        file.copyTo(dst, overwrite = true)
                        dst.setLastModified(file.lastModified())
                    } catch (e: Exception) {
                        Log.w("LocalDshHost", "sync attachment failed: $rel: ${e.message}")
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("LocalDshHost", "sync attachments failed: ${e.message}")
        }
    }

    /** 只接受 home 与 workspace 两个首段的相对路径；拒绝绝对、穿越、空段与 NUL。 */
    private fun validatedVfsPath(raw: String): String? {
        if (raw.isEmpty() || raw.startsWith("/") || raw.startsWith("\\")) return null
        val parts = raw.replace('\\', '/').split('/')
        if (parts.size < 2 || parts[0] !in setOf("home", "workspace")) return null
        if (parts.any { it.isEmpty() || it == "." || it == ".." || it.indexOf('\u0000') >= 0 }) return null
        return parts.joinToString("/")
    }

    /** 二次校验：规范路径必须仍在 overlay 根目录内，杜绝符号链接逃逸。 */
    private fun safeVfsFile(path: String?): File? = safeVfsFile(path, vfsOverlayRoot().canonicalPath)

    /**
     * manifest / save 会在一个请求里校验几十到几千个文件，根目录的 canonicalPath 是不变的；
     * 传入同一请求内已算好的根路径，避免每个文件都重复一次 realpath 系统调用。
     * 校验逻辑（含 path==null 与 canonical 失败时返回 null）与原重载逐字一致。
     */
    private fun safeVfsFile(path: String?, rootCanonical: String): File? {
        if (path == null) return null
        val file = File(rootCanonical, path)
        val canonical = try { file.canonicalPath } catch (_: Exception) { return null }
        return if (canonical == rootCanonical || !canonical.startsWith(rootCanonical + File.separator)) null else file
    }

    private fun vfsSaveError(socket: Socket, message: String) {
        send(
            socket, 400, "application/json; charset=utf-8",
            JSONObject().put("ok", false).put("error", message).toString().toByteArray(),
        )
    }

    private fun serveVfsSave(socket: Socket, body: String) {
        try {
            val files = JSONObject(body).optJSONArray("files")
                ?: return vfsSaveError(socket, "missing files")
            val rootCanonical = lazy { vfsOverlayRoot().canonicalPath }
            var saved = 0
            for (i in 0 until files.length()) {
                val item = files.optJSONObject(i) ?: return vfsSaveError(socket, "invalid file entry")
                val path = validatedVfsPath(item.optString("path"))
                    ?: return vfsSaveError(socket, "invalid path")
                val target = safeVfsFile(path, rootCanonical.value)
                    ?: return vfsSaveError(socket, "path escapes overlay")
                // 凭据文件由 credentials-local 以 0600 创建；页面侧 overlay 打包器统一写 0644，
                // 重启后会被 assertOwnerOnly 拒绝，导致 credentials 服务缺席。这里不镜像该密钥文件，
                // API Key 改由 PreviewCredentialBridge 在启动时经 DSH RPC 注入。
                if (path == "home/.credentials.yaml" && !item.optBoolean("remove")) {
                    saved++
                    continue
                }
                // 会话列表元数据与 workspace 身份一旦被 overlay 同步的 remove 项删掉，
                // 历史会话就会从侧栏「莫名消失」。这些文件由 DSH 自己管理，禁止
                // VFS 保存流程删除；会话正文目录仍按正常 remove 处理。
                if (item.optBoolean("remove") && (
                        path == "home/workspace.json" ||
                        path == "home/storages/workspace.json" ||
                        path == "home/storages/session_projcache.json" ||
                        path.startsWith("home/storages/session_projcache/")
                    )) {
                    saved++
                    continue
                }
                if (item.optBoolean("remove")) {
                    if (target.exists() && !target.delete()) return vfsSaveError(socket, "delete failed")
                    removeMirroredAttachment(path)
                    var parent = target.parentFile
                    while (parent != null && parent != vfsOverlayRoot() && parent.list()?.isEmpty() == true) {
                        if (!parent.delete()) break
                        parent = parent.parentFile
                    }
                } else {
                    val bytes = try {
                        android.util.Base64.decode(item.optString("data", ""), android.util.Base64.DEFAULT)
                    } catch (_: Exception) {
                        return vfsSaveError(socket, "invalid base64 data")
                    }
                    // 页面写 profile patch 时同样去重：与已装 overlay 重复的 insert 行
                    // 会造成 Cordis 重复挂载，重载后插件从界面消失。
                    val finalBytes = if (path == "home/profiles/web/cordis.patch.yml") {
                        val (fixed, removed) = pluginPatchGuard.guard(bytes)
                        if (removed.isNotEmpty()) {
                            Log.i("LocalDshHost", "normalized duplicate plugin mounts: $removed")
                        }
                        fixed
                    } else bytes
                    target.parentFile?.mkdirs()
                    val tmp = File(target.parentFile, "${target.name}.tmp-${UUID.randomUUID()}")
                    try {
                        FileOutputStream(tmp).use { it.write(finalBytes) }
                        if (target.exists() && !target.delete()) return vfsSaveError(socket, "replace failed")
                        if (!tmp.renameTo(target)) {
                            tmp.delete()
                            return vfsSaveError(socket, "rename failed")
                        }
                        if (path.startsWith("home/attachments/")) mirrorAttachmentFromOverlay(target)
                    } catch (_: Exception) {
                        try { tmp.delete() } catch (_: Exception) {}
                        return vfsSaveError(socket, "write failed")
                    }
                }
                saved++
            }
            send(
                socket, 200, "application/json; charset=utf-8",
                JSONObject().put("ok", true).put("saved", saved).toString().toByteArray(),
            )
        } catch (_: Exception) {
            vfsSaveError(socket, "invalid request")
        }
    }

    private fun serveVfsManifest(socket: Socket) {
        // 保持 /dsh/home/attachments 的设备镜像与 overlay 一致，供设备 shell 直接读取。
        syncAttachmentsToMirror()
        val list = org.json.JSONArray()
        val root = vfsOverlayRoot()
        if (root.isDirectory) {
            val rootCanonical = lazy { root.canonicalPath }
            root.walkTopDown().forEach { file ->
                if (!file.isFile) return@forEach
                val rel = file.relativeTo(root).path.replace(File.separatorChar, '/')
                if (validatedVfsPath(rel) == null || safeVfsFile(rel, rootCanonical.value) == null) return@forEach
                list.put(JSONObject()
                    .put("path", rel)
                    .put("size", file.length())
                    .put("mtimeMs", file.lastModified()))
            }
        }
        val body = JSONObject().put("ok", true).put("version", 1).put("files", list).toString()
        send(socket, 200, "application/json; charset=utf-8", body.toByteArray())
    }

    private fun serveVfsFile(socket: Socket, rawPath: String) {
        val encoded = rawPath.substringAfter("?", "")
            .split("&").firstOrNull { it.startsWith("path=") }
            ?.substringAfter("=")
        val requested = encoded?.let {
            runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it)
        }
        val file = safeVfsFile(validatedVfsPath(requested ?: ""))
        if (file == null || !file.isFile) {
            send(socket, 404, "text/plain", "not found".toByteArray())
            return
        }
        val bytes = try { file.readBytes() } catch (_: Exception) {
            send(socket, 404, "text/plain", "not found".toByteArray())
            return
        }
        send(socket, 200, "application/octet-stream", bytes)
    }

    /**
     * 一条 TCP 连接可依次处理多个普通请求（HTTP/1.1 keep-alive），从而与
     * Executors.newCachedThreadPool 一起省掉“每请求新建连接 + 新线程”的固定开销。
     * 长连接（SSE / WebSocket / proxy / 导出）保持原有单请求后独占的行为。
     */
    private fun handle(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = SOCKET_IDLE_TIMEOUT_MS
                // readHeader 逐字节读；不缓冲会让每个请求头产生上百次 read syscall。
                val input = java.io.BufferedInputStream(s.getInputStream())
                while (running.get()) {
                    val headerBytes = try {
                        readHeader(input)
                    } catch (e: java.net.SocketTimeoutException) {
                        break // keep-alive 空闲到期：释放线程，不记异常日志
                    } ?: break
                    val header = String(headerBytes, Charsets.ISO_8859_1)
                    val lines = header.split("\r\n")
                    val parts = lines.firstOrNull()?.split(" ") ?: break
                    if (parts.size < 2) break
                    val method = parts[0]
                    val rawPath = parts[1]

                    fun headerValue(name: String): String? =
                        lines.drop(1).firstOrNull { it.startsWith("$name:", ignoreCase = true) }
                            ?.substringAfter(":")?.trim()

                    val contentLength = headerValue("Content-Length")?.toIntOrNull() ?: 0
                    val bodyBytes = if (contentLength > 0) {
                        val buf = ByteArray(contentLength)
                        var read = 0
                        while (read < contentLength) {
                            val n = input.read(buf, read, contentLength - read)
                            if (n < 0) break
                            read += n
                        }
                        buf.copyOf(read)
                    } else ByteArray(0)
                    val body = String(bodyBytes, Charsets.UTF_8)

                    val path = rawPath.substringBefore("?")
                    // 尊重客户端的 Connection: close（以及 HTTP/1.0），避免对方等 EOF 超时。
                    val useKeepAlive = headerValue("Connection")?.lowercase()?.contains("close") != true &&
                        parts.getOrNull(2) != "HTTP/1.0"
                    // 只记 method/path/size，绝不记 query、请求体或 Cookie。
                    Log.d(TAG, "request method=$method path=$path bodyBytes=$contentLength")
                    val upgrade = headerValue("Upgrade")?.lowercase()
                    val sidebar = sidebarRoute(path)
                    val proxy = proxyTarget(method, path, rawPath)
                    // 只有走 send() 的普通响应才允许复用连接；长连接/流式路由一律 return。
                    var reusable = false
                    when {
                        method == "GET" && upgrade == "websocket" -> {
                            val key = headerValue("Sec-WebSocket-Key")
                            val origin = headerValue("Origin")
                            if (key.isNullOrBlank()) {
                                send(s, 400, "text/plain", "missing Sec-WebSocket-Key".toByteArray())
                            } else if (origin != null && !isAllowedWsOrigin(origin)) {
                                // 浏览器会带 Origin；同设备其它 app 的原生 socket 可以省略，
                                // 但提权 RPC 仍需 token，见下面的 resolve 包装。
                                send(s, 403, "text/plain", "forbidden origin".toByteArray())
                            } else {
                                // WebSocket 握手不能带自定义请求头，流式终端改用 ?token= 门禁；
                                // 必须在 101 之前拒绝，否则等于先升级再补 401。
                                if (path == "/api/terminal.ws" && parseQuery(rawPath)["token"] != localToken) {
                                    send(s, 401, "text/plain", "unauthorized".toByteArray())
                                    return
                                }
                                val out = s.getOutputStream()
                                val response = buildString {
                                    append("HTTP/1.1 101 Switching Protocols\r\n")
                                    append("Upgrade: websocket\r\n")
                                    append("Connection: Upgrade\r\n")
                                    append("Sec-WebSocket-Accept: ${MuxSocket.acceptKey(key)}\r\n\r\n")
                                }
                                out.apply {
                                    write(response.toByteArray())
                                    flush()
                                }
                                when (path) {
                                    // 0.1.1 Web 客户端实际用 WebSocket 接收两条事件流。
                                    "/api/events.mux" -> serveEventWebSocket(s, out, "mux")
                                    "/api/events.host" -> serveEventWebSocket(s, out, "host")
                                    "/api/terminal.ws" -> TerminalSocket(s, input, out, terminalStreams).run()
                                    else -> {
                                        // WebSocket 握手不能自定义头部；旧实现让任意
                                        // 127.0.0.1 连接绕过 token 直接调 device.shell.exec。
                                        val wsToken = rawPath.substringAfter("?", "")
                                            .split("&").firstOrNull { it.startsWith("token=") }
                                            ?.substringAfter("=")
                                            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                                        MuxSocket(s, input, out) { method, payload ->
                                            if (isPrivilegedRpc(method) && wsToken != localToken) {
                                                false to null
                                            } else resolveMuxRpc(method, payload)
                                        }.run()
                                    }
                                }
                            }
                            return
                        }
                        method == "GET" && path == "/api/events.mux" -> {
                            serveSse(s, "mux")
                            return
                        }
                        method == "GET" && path == "/api/events.host" -> {
                            serveSse(s, "host")
                            return
                        }
                        proxy != null -> {
                            if (proxy.streaming) serveStreamingProxy(s, lines, bodyBytes, proxy)
                            else serveProxy(s, lines, bodyBytes, proxy)
                            return
                        }
                        method == "POST" && path == "/api/vfs/save" -> {
                            if (!requireLocalToken(s, headerValue("X-Dsh-Local-Token"))) return
                            serveVfsSave(s, body)
                            return
                        }
                        method == "POST" && path.startsWith("/api/") -> {
                            // token 校验仍在 respondRpc 内逐请求执行，不因复用连接而跳过。
                            // /api/respond 额外校验独立审批凭证（见 respondRpc）。
                            if (!respondRpc(s, body, headerValue("X-Dsh-Local-Token"),
                                    headerValue("X-Dsh-Approval-Token"), keepAlive = useKeepAlive)) return
                            reusable = true
                        }
                        method == "GET" && path == "/oauth/callback" -> {
                            val query = rawPath.substringAfter("?", "")
                            val pairs = query.split("&").mapNotNull { part ->
                                val key = part.substringBefore("=")
                                if (key != "code" && key != "state") return@mapNotNull null
                                val value = part.substringAfter("=", "")
                                key to runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value)
                            }
                            val codes = pairs.filter { it.first == "code" }.map { it.second }
                            val states = pairs.filter { it.first == "state" }.map { it.second }
                            if (codes.size != 1 || states.size != 1) {
                                send(s, 400, "text/plain", "invalid oauth callback".toByteArray())
                            } else {
                                val html = oauthHandleCallback(codes[0], states[0])
                                if (html.contains("登录成功")) {
                                    // 只在 App WebView 里提示并刷新常驻状态徽标；绝不 reload，
                                    // 否则会退回 "Choose Preview data" 页面丢失会话。
                                    // LoginScript 的 4s 轮询会从 oauthStatus 读取新登录态。
                                    Thread {
                                        runCatching {
                                            jsRuntime().run(
                                                "(function(){var acc=window.__DSH_ACCOUNT__||{};" +
                                                    "Promise.resolve(acc.oauthStatus?acc.oauthStatus():{signedIn:false}).then(function(s){" +
                                                    "var t=document.createElement('div');" +
                                                    "t.textContent=s&&s.signedIn?'登录成功，账号授权已同步。':'登录完成，正在同步状态…';" +
                                                    "t.style.cssText='position:fixed;left:16px;bottom:16px;z-index:99999;background:#1b7f4b;color:#fff;padding:10px 14px;border-radius:8px;font-size:13px';" +
                                                    "document.body.appendChild(t);setTimeout(function(){if(t.parentNode)t.parentNode.removeChild(t)},6000)})})();'ok'",
                                            )
                                        }
                                    }.start()
                                }
                                send(s, 200, "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                            }
                            return
                        }
                        method == "GET" && path == "/api/plugin-overlays" -> {
                            // 诊断模式（?diagnose=<boot 错误文本>）额外返回可疑 id 与置信度；
                            // 默认响应仍是 URL 数组，preview.ts 的 connectWorkerHost 契约不变。
                            val diagnose = parseQuery(rawPath)["diagnose"]
                            if (!diagnose.isNullOrBlank()) {
                                val report = pluginBootRecovery.reportFailure(diagnose)
                                val items = report.optJSONArray("items") ?: org.json.JSONArray()
                                val urls = org.json.JSONArray()
                                for (i in 0 until items.length()) {
                                    val id = items.optJSONObject(i)?.optString("id") ?: continue
                                    pluginOverlays.overlayUrl(id)?.let { urls.put(it) }
                                }
                                report.put("urls", urls)
                                send(s, 200, "application/json; charset=utf-8",
                                    report.toString().toByteArray(Charsets.UTF_8))
                                return
                            }
                            val items = pluginOverlays.list()
                            val urls = org.json.JSONArray()
                            for (i in 0 until items.length()) {
                                val id = items.optJSONObject(i)?.optString("id") ?: continue
                                pluginOverlays.overlayUrl(id)?.let { urls.put(it) }
                            }
                            send(s, 200, "application/json", urls.toString().toByteArray())
                            return
                        }
                        method == "GET" && path == "/api/vfs/manifest" -> {
                            serveVfsManifest(s)
                            return
                        }
                        method == "GET" && path == "/api/vfs/file" -> {
                            serveVfsFile(s, rawPath)
                            return
                        }
                        method == "GET" && path == "/api/plugin-overlay" -> {
                            val name = rawPath.substringAfter("?", "")
                                .split("&").firstOrNull { it.startsWith("name=") }
                                ?.substringAfter("=")
                                ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
                            val bytes = name?.let { pluginOverlays.readOverlay(it) }
                            if (bytes == null) send(s, 404, "text/plain", "overlay not found".toByteArray())
                            else send(s, 200, "application/octet-stream", bytes)
                            return
                        }
                        // 插件以 document.baseURI 拼路由时会带 /preview-app/preview.html 前缀；
                        // 归一化后交给设备内宿主的最小 /sidebar 实现，避免一律 405。
                        sidebar != null -> {
                            if (method == "POST" && !requireLocalToken(s, headerValue("X-Dsh-Local-Token"))) return
                            serveSidebar(s, method, sidebar, rawPath, bodyBytes)
                            return
                        }
                        method == "GET" && path == "/api/webfetch" -> {
                            if (!requireLocalToken(s, headerValue("X-Dsh-Local-Token"))) return
                            val q = parseQuery(rawPath)
                            serveWebFetch(s, q["url"], q["sandboxMode"], q["maxBytes"])
                            return
                        }
                        method == "GET" && path == "/api/pypi/raw" -> {
                            if (!requireLocalToken(s, headerValue("X-Dsh-Local-Token"))) return
                            servePypiProxy(s, parseQuery(rawPath)["url"], headerValue("Accept"))
                            return
                        }
                        // 通用同源外部请求代理暂不启用（bundle 加载 401 待定位）。
                        // serveHttpProxy 保留在文件中，待确认 boot 不受影响后再挂接。
                        // 收尾 turn 的 DeliverablesTail 会请求该只读路由；设备端没有
                        // 桌面文件管理器，返回明确的不可用元数据，避免页面报
                        // "无法读取主机桌面信息"。同源请求，不带本地 token。
                        method == "GET" && path == "/api/present.host" -> {
                            val info = org.json.JSONObject()
                                .put("name", "dsh-android-local")
                                .put("available", false)
                                .put("fileManager", org.json.JSONObject.NULL)
                            send(s, 200, "application/json; charset=utf-8",
                                info.toString().toByteArray(Charsets.UTF_8))
                            return
                        }
                        method == "GET" || method == "HEAD" -> {
                            if (path == "/api/session.export") {
                                serveExport(s, rawPath, method == "HEAD")
                                return
                            }
                            if (isFileRoute(path)) {
                                serveFile(s, rawPath, method == "HEAD")
                                return
                            }
                            reusable = respondStatic(s, path, method == "HEAD", keepAlive = useKeepAlive)
                        }
                        else -> {
                            send(s, 405, "text/plain", "method not allowed".toByteArray())
                            return
                        }
                    }
                    if (!reusable) return
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "connection closed: ${e.message}")
        }
    }

    // ---- 插件 /sidebar/* 最小实现 ----

    /**
     * 预览页的 document.baseURI 是 `/preview-app/preview.html`，插件按它拼出的
     * 路由实际落在 `/preview-app/preview.html/sidebar/...`。只取 `/sidebar/` 起的后缀。
     */
    private fun sidebarRoute(path: String): String? {
        val i = path.lastIndexOf("/sidebar/")
        return if (i >= 0) path.substring(i) else null
    }

    private fun parseQuery(rawPath: String): Map<String, String> = buildMap {
        rawPath.substringAfter("?", "").split("&").forEach { part ->
            if (part.isEmpty()) return@forEach
            val key = part.substringBefore("=")
            val value = part.substringAfter("=", "")
            put(key, runCatching { java.net.URLDecoder.decode(value, "UTF-8") }.getOrDefault(value))
        }
    }

    /** DSH 插件统一信封：`{ok:true,value}` / `{ok:false,error:{code,message}}`。 */
    private fun sendSidebarError(socket: Socket, status: Int, code: String, message: String) {
        val payload = JSONObject().put("ok", false)
            .put("error", JSONObject().put("code", code).put("message", message))
        send(socket, status, "application/json; charset=utf-8", payload.toString().toByteArray(Charsets.UTF_8))
    }

    private fun serveSidebar(socket: Socket, method: String, route: String, rawPath: String, body: ByteArray) {
        val query = parseQuery(rawPath)
        when {
            method == "POST" && route == "/sidebar/write" -> {
                val sessionId = query["sessionId"]
                val path = query["path"]
                if (sessionId.isNullOrBlank() || path.isNullOrBlank()) {
                    sendSidebarError(socket, 400, "bad-request", "sessionId and path are required")
                    return
                }
                writeSidebarFile(socket, path, query["cwd"], query["expectedMtimeMs"], body)
            }
            method == "POST" && route == "/sidebar/upload" -> {
                val dir = query["dir"]?.takeIf { it.isNotBlank() }
                val relative = query["relativePath"]?.takeIf { it.isNotBlank() }
                if (dir == null || relative == null) {
                    sendSidebarError(socket, 400, "bad-request", "dir and relativePath are required")
                    return
                }
                writeSidebarFile(socket, "$dir/$relative", query["cwd"], null, body)
            }
            route.startsWith("/sidebar/api/") -> {
                // 设备内宿主没有 Worker 的 DSH webServer 路由表；不伪造 settings/fs 等结果。
                sendSidebarError(socket, 404, "UNSUPPORTED", "设备内宿主未实现 $route")
            }
            else -> sendSidebarError(socket, 404, "not-found", "unknown sidebar route: $route")
        }
    }

    /** 文本/二进制写入落在 SAF 选中的工作区内；越界路径与 mtime 冲突都按 DSH 错误码返回。 */
    private fun writeSidebarFile(
        socket: Socket,
        requested: String,
        cwd: String?,
        expectedMtimeMs: String?,
        body: ByteArray,
    ) {
        val root = DirectoryPicker.selectedPath()
        if (root.isNullOrBlank() || root.startsWith("content://")) {
            sendSidebarError(socket, 400, "NO_WORKSPACE", "未选择文件系统工作区（content:// 工作区暂不支持写入）")
            return
        }
        val rootFile = runCatching { File(root).canonicalFile }.getOrNull()
        if (rootFile == null || !rootFile.isDirectory) {
            sendSidebarError(socket, 400, "NO_WORKSPACE", "工作区目录不可用：$root")
            return
        }
        val base = if (cwd.isNullOrBlank()) rootFile else resolveInside(rootFile, cwd)
        if (base == null || !base.isDirectory) {
            sendSidebarError(socket, 400, "NOT_A_DIRECTORY", "cwd 不是工作区内的目录")
            return
        }
        // 绝对路径保持原样；相对路径相对 cwd 解析（cwd 已限定在 root 内）。
        val target = resolveInside(
            rootFile,
            if (requested.startsWith("/")) requested else File(base, requested).absolutePath,
        )
        if (target == null) {
            sendSidebarError(socket, 400, "PATH_OUTSIDE_WORKSPACE", "路径越出 SAF 工作区：$requested")
            return
        }
        if (!expectedMtimeMs.isNullOrBlank()) {
            val expected = expectedMtimeMs.toLongOrNull()
            val current = if (target.isFile) target.lastModified() else null
            if (expected == null || current != expected) {
                sendSidebarError(socket, 409, "fs-conflict", "文件在磁盘上已变化，保存已取消")
                return
            }
        }
        val tmp = File(target.parentFile, ".${target.name}.dsh-sidebar-${UUID.randomUUID()}.tmp")
        try {
            target.parentFile?.mkdirs()
            FileOutputStream(tmp).use { it.write(body) }
            if (!tmp.renameTo(target)) throw java.io.IOException("rename failed")
            val value = JSONObject().put("ok", true).put("mtimeMs", target.lastModified())
            val payload = JSONObject().put("ok", true).put("value", value)
            send(socket, 200, "application/json; charset=utf-8", payload.toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            runCatching { if (tmp.exists()) tmp.delete() }
            sendSidebarError(socket, 400, "fs-error", "写入工作区失败：${e.javaClass.simpleName}")
        }
    }

    /** VFS 别名、相对路径、绝对路径都按 root 解析；用 canonical 路径防 .. 穿越与软链逃逸。 */
    private fun resolveInside(root: File, raw: String): File? {
        val mapped = DeviceWorkspacePaths.workspaceRelative(raw) ?: raw
        val candidate = if (mapped.isEmpty() || mapped == ".") root
                        else if (mapped.startsWith("/")) File(mapped) else File(root, mapped)
        val canonical = runCatching { candidate.canonicalFile }.getOrNull() ?: return null
        val rootPath = root.absolutePath.trimEnd('/') + "/"
        val inside = canonical.absolutePath == root.absolutePath || canonical.absolutePath.startsWith(rootPath)
        return if (inside) canonical else null
    }

    /**
     * 事件流 WebSocket：0.1.1 Web 客户端的 WebApiClient 用 WebSocket 接收
     * /api/events.mux 与 /api/events.host，帧体是 server-request 信封。
     */
    private fun serveEventWebSocket(socket: Socket, out: java.io.OutputStream, kind: String) {
        val writer = WsTextWriter(out)
        val unsubscribe = if (kind == "mux") engine.subscribeMux { writer.write(it) }
        else engine.subscribeHost { writer.write(it) }
        sseSockets.add(socket)
        try {
            if (kind == "mux") engine.primeMux() else engine.primeHost()
            var ticks = 0
            while (running.get() && !socket.isClosed) {
                Thread.sleep(5_000)
                if (ticks++ % 6 == 5) writer.ping()
            }
        } catch (e: Exception) {
            Log.d(TAG, "event ws $kind closed: ${e.message}")
        } finally {
            unsubscribe()
            sseSockets.remove(socket)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    /** 服务端 WebSocket 文本帧写入器（服务端帧不加掩码）。 */
    private class WsTextWriter(private val out: java.io.OutputStream) {
        fun write(obj: JSONObject) = synchronized(out) {
            val payload = obj.toString().toByteArray(Charsets.UTF_8)
            out.write(0x81)
            writeLength(payload.size)
            out.write(payload)
            out.flush()
        }

        fun ping() = synchronized(out) {
            out.write(0x89)
            out.write(0)
            out.flush()
        }

        private fun writeLength(n: Int) {
            when {
                n < 126 -> out.write(n)
                n <= 0xFFFF -> {
                    out.write(126)
                    out.write((n shr 8) and 0xFF)
                    out.write(n and 0xFF)
                }
                else -> {
                    out.write(127)
                    for (i in 7 downTo 0) out.write((n shr (i * 8)) and 0xFF)
                }
            }
        }
    }

    /** SSE 长连接：SSE 帧用 server-request 信封承载 mux/host 帧（兼容旧载体）。 */
    private fun serveSse(socket: Socket, kind: String) {
        val out = socket.getOutputStream()
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache, no-transform\r\n")
            append("Connection: keep-alive\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("X-Accel-Buffering: no\r\n\r\n")
        }.toByteArray()
        out.write(header)
        out.flush()

        fun writeFrame(obj: JSONObject) {
            if (socket.isClosed) return
            out.write(("data: " + obj.toString() + "\n\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }

        val unsubscribe = if (kind == "mux") {
            engine.subscribeMux { writeFrame(it) }
        } else {
            engine.subscribeHost { writeFrame(it) }
        }
        sseSockets.add(socket)
        try {
            if (kind == "mux") engine.primeMux() else engine.primeHost()
            var ticks = 0
            while (running.get() && !socket.isClosed) {
                Thread.sleep(10_000)
                // 每 30 秒写一次注释行保持链路活跃。
                if (ticks++ % 3 == 2) {
                    out.write(": keepalive\n\n".toByteArray())
                    out.flush()
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "sse $kind closed: ${e.message}")
        } finally {
            unsubscribe()
            sseSockets.remove(socket)
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun resolveMuxRpc(method: String, payload: JSONObject): Pair<Boolean, Any?> {
        return try {
            if (method == "device.shell.exec") {
                val r = shell.exec(payload.optString("command", ""), payload.optString("cwd", "").ifBlank { null })
                true to JSONObject()
                    .put("exitCode", r.exitCode).put("stdout", r.stdout)
                    .put("stderr", r.stderr).put("backend", r.backend)
            } else if (method == "device.fs.list") {
                val path = payload.optString("path", "").ifBlank { shell.appHome() }
                true to JSONObject().put("entries", shell.listDir(path))
            } else {
                true to engine.handle(method, payload)
            }
        } catch (e: Exception) {
            Log.w(TAG, "mux rpc failed for $method: ${e.message}")
            false to null
        }
    }

    private fun readHeader(input: java.io.InputStream): ByteArray? {
        val buf = java.io.ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) return buf.toByteArray() else 0
                else -> state
            }
            if (buf.size() > 16 * 1024) return null
        }
    }

    /** 返回 true 表示该响应已按 keep-alive 发出、连接可复用；鉴权失败等一律关闭连接。 */
    private fun respondRpc(
        socket: Socket,
        body: String,
        tokenHeader: String?,
        approvalHeader: String?,
        keepAlive: Boolean = false,
    ): Boolean {
        var rpcId = ""
        try {
            val req = JSONObject(body)
            rpcId = req.optString("rpcId", "")
            val rpcMethod = req.optString("method", "")
            // client-response 直接驱动审批门禁（respondToClient），不能让攻击者用公开
            // method 名绕过 token 伪造批准。这里要求「RPC token + 独立审批凭证」双凭证：
            // approvalToken 只注入页面主世界 fetch 补丁的闭包；Worker 插件拿不到，无法自签。
            val isClientResponse = req.optString("type") == "client-response"
            val authorized = tokenHeader == localToken &&
                (!isClientResponse || approvalHeader == approvalToken)
            if ((isClientResponse || isPrivilegedRpc(rpcMethod)) && !authorized) {
                val detail = if (isClientResponse && tokenHeader == localToken)
                    "审批凭证无效：/api/respond 需要页面宿主注入的独立审批凭证"
                else "本机 RPC 需要合法凭证"
                val resp = JSONObject().put("type", "server-response")
                    .put("rpcId", rpcId)
                    .put("result", JSONObject().put("ok", false)
                        .put("error", JSONObject().put("code", "UNAUTHORIZED")
                            .put("message", detail)))
                send(socket, 401, "application/json", resp.toString().toByteArray())
                return false
            }
            if (isClientResponse) {
                val accepted = engine.respondToClient(
                    rpcId,
                    req.optJSONObject("result") ?: JSONObject().put("ok", false),
                )
                val resp = if (accepted) JSONObject().put("accepted", true)
                else JSONObject().put("accepted", false).put("reason", "not-pending")
                send(socket, 200, "application/json", resp.toString().toByteArray(), keepAlive)
                return keepAlive
            }
            val payload = req.optJSONObject("payload") ?: JSONObject()
            // 内建浏览器 RPC：browser.open|dom|screenshot|click|status|close。
            // 不是 PUBLIC_RPCS，因此上面的 token 门禁已生效；结果字符串自带 ok/error。
            if (rpcMethod.startsWith("browser.")) {
                val args = payload.optJSONObject("args") ?: payload
                val value = JSONObject(browser.callSync(rpcMethod.removePrefix("browser."), args))
                return respondOk(socket, rpcId, value, keepAlive)
            }
            // 通知气泡与音视频：供 Worker 侧 device-tools 工具通过同源 RPC 调用。
            val capabilityArgs = payload.optJSONObject("args") ?: payload
            if (rpcMethod.startsWith("notifier.")) {
                return respondOk(socket, rpcId,
                    ai.deepseek.dsh.android.bridge.DshNotifier.call(rpcMethod.removePrefix("notifier."), capabilityArgs), keepAlive)
            }
            if (rpcMethod.startsWith("media.")) {
                return respondOk(socket, rpcId, MediaCapture.call(rpcMethod.removePrefix("media."), capabilityArgs), keepAlive)
            }
            // 语音识别的远程降级：不是本地 SenseVoice，而是宿主代发 DeepSeek 官方 ASR。
            // 结果自带 ok/error；错误提升为 RPC 级失败信封，与 device.* 通道一致。
            if (rpcMethod == DeepSeekAsr.METHOD) {
                val value = asr.handle(rpcMethod, capabilityArgs)
                if (value.optBoolean("ok") == false && value.has("error")) {
                    val resp = JSONObject().put("type", "server-response").put("rpcId", rpcId)
                        .put("result", JSONObject().put("ok", false).put("error", value.getJSONObject("error")))
                    send(socket, 200, "application/json", resp.toString().toByteArray())
                    return false
                }
                return respondOk(socket, rpcId, value, keepAlive)
            }
            // 悬浮窗开关/发送：与页面走同一条带本机凭证的 RPC 通道，会话写入仍由 session.prompt 完成。
            if (rpcMethod.startsWith("floatwindow.")) {
                return respondOk(socket, rpcId,
                    ai.deepseek.dsh.android.bridge.FloatWindowService.call(
                        context, rpcMethod.removePrefix("floatwindow."), capabilityArgs),
                    keepAlive)
            }
            // 真正 CPython（Pyodide/WASM）：python.run。与 dev.* 分开，JS 方案不变。
            if (rpcMethod.startsWith("python.")) {
                val args = payload.optJSONObject("args") ?: payload
                return respondOk(socket, rpcId, pythonRuntime.handle(rpcMethod, args), keepAlive)
            }
            // 设备端开发运行时：dev.run|test|install|list|automate|status。
            if (rpcMethod.startsWith("dev.")) {
                val args = payload.optJSONObject("args") ?: payload
                return respondOk(socket, rpcId, devRuntime.handle(rpcMethod, args), keepAlive)
            }
            // 插件恢复通道：Worker/页面 UI 完全不可用时，AI 或本机脚本仍可
            // 列出、停用、批量恢复 overlay。均需本机凭证，且结果如实反映删除情况。
            if (rpcMethod in RECOVERY_RPCS) {
                val args = payload.optJSONObject("args") ?: payload
                val value = when (rpcMethod) {
                    "boot.failed" -> pluginBootFailed(
                        args.optString("message").ifBlank { payload.optString("message") })
                    "boot.ok" -> pluginBootOk()
                    "plugin.disable" -> pluginDisable(
                        args.optString("id").ifBlank { payload.optString("id") },
                        args.optString("reason").ifBlank { "本机 RPC 停用" },
                    )
                    "plugin.recover", "plugin.overlay.removeAll" -> pluginRecover(args)
                    "plugin.recovery.status" -> pluginRecoveryStatus()
                    "plugin.overlay.list" -> JSONObject().put("items", pluginOverlayList())
                    "plugin.overlay.remove" -> JSONObject().put("ok", pluginOverlayRemove(
                        args.optString("id").ifBlank { payload.optString("id") }))
                    else -> JSONObject().put("ok", false).put("message", "未知恢复 RPC：$rpcMethod")
                }
                return respondOk(socket, rpcId, value, keepAlive)
            }
            // AI 自写插件的本地安装与重载：均需本机凭证（不在 PUBLIC_RPCS 中）。
            // 返回值自带 ok/error，失败不伪造成功；activated 恒为 false 直到页面侧验证。
            if (rpcMethod == "plugin.install.local" || rpcMethod == "plugin.reload") {
                val args = payload.optJSONObject("args") ?: payload
                val value = if (rpcMethod == "plugin.install.local") {
                    pluginAdapter.installFromWorkspace(
                        args.optString("path").ifBlank { args.optString("pluginDir") },
                        JSONObject().put("name", args.optString("name")),
                    )
                } else pluginReload()
                return respondOk(socket, rpcId, value, keepAlive)
            }
            // DSH 原生 plugin-manager 的两个 RPC：Worker 里没有 pnpm / git / execa，npm、Git 与
            // 本地目录三种 spec 全部由设备端适配器接管（Git 走 HTTP 归档，目录走工作区安装）。
            // 返回值是 DSH 的 PluginSpecInspection / ChangeResult 形状，Worker 侧会校验。
            if (rpcMethod == "pluginManager/inspect" || rpcMethod == "pluginManager/installBundle") {
                val args = payload.optJSONObject("args") ?: payload
                val spec = args.optString("spec").ifBlank { args.optString("packageName") }
                return respondOk(socket, rpcId, pluginAdapter.deviceManagerRpc(rpcMethod, spec, args), keepAlive)
            }
            if (deviceTypert.supports(rpcMethod)) {
                val args = payload.optJSONObject("args") ?: payload
                val value = deviceTypert.handle(rpcMethod, args)
                if (value is JSONObject && value.optBoolean("ok") == false && value.has("error")) {
                    val resp = JSONObject().put("type", "server-response").put("rpcId", rpcId)
                        .put("result", JSONObject().put("ok", false).put("error", value.getJSONObject("error")))
                    send(socket, 200, "application/json", resp.toString().toByteArray())
                    return false
                }
                return respondOk(socket, rpcId, value, keepAlive)
            }
            if (typert.supports(rpcMethod) || typertExtra.supports(rpcMethod)) {
                val args = payload.optJSONObject("args") ?: payload
                val result = if (typert.supports(rpcMethod)) typert.handle(rpcMethod, args)
                             else typertExtra.handle(rpcMethod, args)
                return respondOk(socket, rpcId, result, keepAlive)
            }
            val value = when (rpcMethod) {
                "host.pickDirectory" -> {
                    // 真正拉起 Android 系统文件夹选择器，同步等待用户选择。
                    val path = DirectoryPicker.pickSync({ directoryPicker?.invoke() })
                    JSONObject().put("path", path ?: JSONObject.NULL)
                }
                "device.shell.exec" -> {
                    val r = shell.exec(payload.optString("command", ""), payload.optString("cwd", "").ifBlank { null })
                    JSONObject().put("exitCode", r.exitCode).put("stdout", r.stdout)
                        .put("stderr", r.stderr).put("backend", r.backend)
                }
                "device.fs.list" -> {
                    val path = payload.optString("path", "").ifBlank { shell.appHome() }
                    JSONObject().put("entries", shell.listDir(path))
                }
                else -> engine.handle(rpcMethod, capabilityArgs)
            }
            return respondOk(socket, rpcId, value, keepAlive)
        } catch (e: DshHostEngine.RpcException) {
            val resp = JSONObject().put("type", "server-response")
                .put("rpcId", rpcId)
                .put("result", JSONObject().put("ok", false)
                    .put("error", JSONObject().put("code", e.code).put("message", e.message ?: "rpc error")))
            send(socket, 200, "application/json", resp.toString().toByteArray())
        } catch (e: Exception) {
            val resp = JSONObject().put("type", "server-response")
                .put("rpcId", rpcId)
                .put("result", JSONObject().put("ok", false)
                    .put("error", JSONObject().put("message", e.message ?: "bad request")))
            send(socket, 400, "application/json", resp.toString().toByteArray())
        }
        return false
    }

    private fun respondOk(socket: Socket, rpcId: String, value: Any?, keepAlive: Boolean = false): Boolean {
        val result = JSONObject().put("ok", true)
        if (value != null) result.put("value", value)
        val resp = JSONObject().put("type", "server-response").put("rpcId", rpcId).put("result", result)
        send(socket, 200, "application/json", resp.toString().toByteArray(), keepAlive)
        return keepAlive
    }

    /** 前端会话日志下载按钮：HEAD 探活 + GET 取 ZIP。 */
    private fun serveExport(socket: Socket, rawPath: String, headOnly: Boolean) {
        val query = rawPath.substringAfter("?", "")
        val sid = query.split("&")
            .firstOrNull { it.startsWith("sessionId=") }
            ?.substringAfter("=")
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrDefault(it) }
        val descendants = query.contains("includeDescendants=true")
        val bytes = if (sid.isNullOrBlank()) null else exportRoutes.zip(sid, descendants)
        if (bytes == null) {
            send(socket, 404, "text/plain", "session export not found".toByteArray())
            return
        }
        val body = if (headOnly) ByteArray(0) else bytes
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/zip\r\n")
            append("Content-Disposition: attachment; filename=\"session-${sid}.zip\"\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray()
        socket.getOutputStream().apply {
            write(header)
            if (body.isNotEmpty()) write(body)
            flush()
        }
    }

    /**
     * 判断请求路径是否是文件读取路由。
     *
     * 预览页的 document.baseURI 是 `/preview-app/preview.html`，页面按 base 拼出的
     * 相对地址会落成 `/preview-app/preview.html/api/file?path=...`；插件同源请求
     * 也可能带页面前缀。两种拼写都归到同一条路由。
     */
    private fun isFileRoute(path: String): Boolean {
        if (path == "/api/file") return true
        val at = path.lastIndexOf("/api/file")
        if (at <= 0) return false
        return path.substring(at) == "/api/file"
    }

    /**
     * `GET/HEAD /api/file?path=<绝对路径>[&v=<版本>]`：设备工作区文件的读取端点。
     *
     * DSH 客户端的「文件展示 / 文档预览 / 附件下载」都走这条路由（见
     * `packages/util/workspace-path` 的 fileMediaUrl）。设备内宿主此前没有这条路由，
     * 静态兜底一律回 204，于是所有文档预览与图片渲染都变成空白。
     *
     * 路径解析必须与工具侧同一套边界：VFS 工作区别名（/dsh/workspace、/dsh/<name>）
     * 先折成工作区相对路径，绝对路径则必须在任一已授权 SAF 根之下。
     */
    private fun serveFile(socket: Socket, rawPath: String, headOnly: Boolean) {
        val query = parseQuery(rawPath)
        val requested = query["path"]?.trim().orEmpty()
        if (requested.isEmpty()) {
            send(socket, 400, "text/plain", "missing path".toByteArray())
            return
        }
        if (requested.contains('\u0000')) {
            send(socket, 400, "text/plain", "absolute path required".toByteArray())
            return
        }
        val file = resolveReadableFile(requested)
        if (file == null) {
            send(socket, 404, "text/plain", "not found".toByteArray())
            return
        }
        if (!file.isFile) {
            send(socket, 403, "text/plain", "not a regular file".toByteArray())
            return
        }
        val size = file.length()
        if (size > MAX_FILE_BYTES) {
            send(socket, 413, "text/plain", "file exceeds byte limit".toByteArray())
            return
        }
        val bytes = try {
            if (headOnly) ByteArray(0) else file.readBytes()
        } catch (e: Exception) {
            send(socket, 404, "text/plain", "not found".toByteArray())
            return
        }
        send(socket, 200, mimeOfFile(file), bytes)
    }

    /**
     * 把请求路径解析成真实可读文件；越界或不存在返回 null。
     *
     * 三种拼写都接受：VFS 工作区别名（/dsh/workspace/x、/dsh/<name>/x）、
     * 工作区相对路径（x）、以及工作区内的绝对路径（/storage/emulated/0/mods/x）。
     * 绝对路径必须落在某个已授权 SAF 根之下，否则一律拒绝。
     */
    private fun resolveReadableFile(requested: String): File? {
        val relative = DeviceWorkspacePaths.workspaceRelative(requested)
        if (relative != null) {
            val root = DirectoryPicker.selectedPath()?.takeIf { it.isNotBlank() && !it.startsWith("content://") }
                ?: return null
            val base = runCatching { File(root).canonicalFile }.getOrNull() ?: return null
            val target = if (relative == ".") base else File(base, relative)
            val canonical = runCatching { target.canonicalFile }.getOrNull() ?: return null
            return canonical.takeIf { it.path == base.path || it.path.startsWith(base.path + File.separator) }
        }
        if (!requested.startsWith("/")) {
            // 相对路径按当前工作区解析。
            val root = DirectoryPicker.selectedPath()?.takeIf { it.isNotBlank() && !it.startsWith("content://") }
                ?: return null
            val base = runCatching { File(root).canonicalFile }.getOrNull() ?: return null
            val target = File(base, requested)
            val canonical = runCatching { target.canonicalFile }.getOrNull() ?: return null
            return canonical.takeIf { it.path == base.path || it.path.startsWith(base.path + File.separator) }
        }
        // 绝对路径：必须位于某个已授权工作区根之下（canonical 判定，防符号链接逃逸）。
        val roots = DirectoryPicker.authorizedPaths()
            .filter { it.isNotBlank() && !it.startsWith("content://") }
            .mapNotNull { runCatching { File(it).canonicalPath }.getOrNull() }
        if (roots.isEmpty()) return null
        val canonical = runCatching { File(requested).canonicalFile }.getOrNull() ?: return null
        val inside = roots.any { canonical.path == it || canonical.path.startsWith(it + File.separator) }
        return canonical.takeIf { inside }
    }

    /** 依据扩展名判定 MIME；未知扩展名按二进制流处理。 */
    private fun mimeOfFile(file: File): String {
        val ext = file.extension.lowercase()
        if (ext.isEmpty()) return "application/octet-stream"
        val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        return mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
    }

    /** 返回 true 表示响应已按 keep-alive 发出，调用方可在同一 socket 上继续读取下一请求。 */
    private fun respondStatic(socket: Socket, path: String, headOnly: Boolean, keepAlive: Boolean = false): Boolean {
        val asset = try { loadStaticAsset(path) } catch (e: Exception) { null }
        if (asset == null) {
            send(socket, 204, "text/plain", ByteArray(0), keepAlive)
            return keepAlive
        }
        send(socket, 200, asset.contentType, if (headOnly) ByteArray(0) else asset.bytes, keepAlive)
        return keepAlive
    }

    /** 非 RPC 的写入型路由同样要求本机凭证；页面 fetch 与 Worker route/stream 均会携带。 */
    private fun requireLocalToken(socket: Socket, tokenHeader: String?): Boolean {
        if (tokenHeader == localToken) return true
        val body = JSONObject()
            .put("ok", false)
            .put("error", JSONObject().put("code", "UNAUTHORIZED").put("message", "本机写入需要合法凭证"))
            .toString()
        send(socket, 401, "application/json", body.toByteArray(Charsets.UTF_8))
        return false
    }

    private fun send(
        socket: Socket, status: Int, contentType: String, body: ByteArray,
        keepAlive: Boolean = false,
    ) {
        if (socket.isClosed) return
        val reason = when (status) {
            200 -> "OK"
            204 -> "No Content"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            403 -> "Forbidden"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            409 -> "Conflict"
            503 -> "Service Unavailable"
            else -> "OK"
        }
        val header = buildString {
            append("HTTP/1.1 $status $reason\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Cache-Control: no-store\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            if (keepAlive) {
                append("Connection: keep-alive\r\n")
                append("Keep-Alive: timeout=${SOCKET_IDLE_TIMEOUT_MS / 1000}\r\n\r\n")
            } else {
                append("Connection: close\r\n\r\n")
            }
        }.toByteArray()
        // 小响应头体合写：避免两次小包触发 Nagle / delayed-ACK 的 ~40ms 停顿；
        // 大归档（VFS 文件可达十几 MB）仍分开写，避免额外复制整份 body 造成内存峰值。
        socket.getOutputStream().apply {
            when {
                body.isEmpty() -> write(header)
                body.size <= COMBINE_WRITE_BYTES -> write(header + body)
                else -> { write(header); write(body) }
            }
            flush()
        }
    }

    private fun mimeOf(path: String): String = when {
        path.endsWith(".html") -> "text/html; charset=utf-8"
        path.endsWith(".js") || path.endsWith(".mjs") -> "text/javascript; charset=utf-8"
        path.endsWith(".wasm") -> "application/wasm"
        path.endsWith(".css") -> "text/css; charset=utf-8"
        path.endsWith(".json") || path.endsWith(".webmanifest") -> "application/json; charset=utf-8"
        path.endsWith(".svg") -> "image/svg+xml"
        path.endsWith(".woff2") -> "font/woff2"
        path.endsWith(".woff") -> "font/woff"
        path.endsWith(".ttf") -> "font/ttf"
        path.endsWith(".png") -> "image/png"
        path.endsWith(".ico") -> "image/x-icon"
        else -> "application/octet-stream"
    }

    companion object {
        private const val OAUTH_CREDENTIAL_INSTALLED = "credential.oauth_token_installed"
        private const val WIRELESS_CHANNEL_ID = "dsh_wireless_pair"
        private const val WIRELESS_NOTIFICATION_ID = 2002
        private const val WIRELESS_REQUEST_CODE = 2003
        private const val WIRELESS_SETTINGS_REQUEST_CODE = 2004
        private const val TAG = "LocalDshHost"
        private const val PORT = 3080
        /** 无障碍自愈的最小间隔：10 分钟一次，避免在系统确实拒绝时反复写设置。 */
        private const val A11Y_HEAL_INTERVAL_MS = 10 * 60_000L
        /** keep-alive 空闲超时：到期释放被占住的线程，避免 cachedThreadPool 无限膨胀。 */
        private const val SOCKET_IDLE_TIMEOUT_MS = 30_000
        /**
         * 普通小资源缓存：单文件上限提到 1.5 MiB 以覆盖 index-*.js（1.21 MB），
         * 总量仍保持 8 MiB。大归档不进此缓存，改走 largeAssetCache 单槽。
         */
        private const val MAX_CACHED_ASSET_BYTES = 1536 * 1024
        private const val MAX_CACHED_ASSET_TOTAL_BYTES = 8 * 1024 * 1024
        /** 大资源单槽上限：vfs-image.tar.gz.bin 约 13.66 MB，16 MiB 可覆盖。 */
        private const val MAX_LARGE_ASSET_BYTES = 16 * 1024 * 1024
        private const val COMBINE_WRITE_BYTES = 64 * 1024
        /** webfetch 默认仍只回 256 KiB；结构化索引源可显式提高，但上限固定为 8 MiB。 */
        private const val WEBFETCH_DEFAULT_MAX_BYTES = 256 * 1024
        private const val WEBFETCH_MAX_BYTES = 8 * 1024 * 1024
        /**
         * /api/file 单文件读取上限：与 DSH 附件的 maxImageBytes 默认值（32 MiB）同量级，
         * 覆盖文档预览与图片渲染，超出时明确回 413 而不是把内存读满。
         */
        private const val MAX_FILE_BYTES = 32 * 1024 * 1024

        /** 无需本机凭证的最小只读集合；其余一律视为提权 RPC。 */
        private val PUBLIC_RPCS = setOf(
            "host.describe", "device.info", "device.permission.status",
            "device.admin.status", "device.wirelessAdb.status",
        )

        /** 插件恢复 RPC：全部要求本机凭证，避免在坏插件锁死页面时被任意来源滥用。 */
        private val RECOVERY_RPCS = setOf(
            "boot.failed", "boot.ok", "plugin.disable", "plugin.recover",
            "plugin.recovery.status", "plugin.overlay.list", "plugin.overlay.remove",
            "plugin.overlay.removeAll",
        )

        private val PLATFORM_POST_PATHS = setOf(
            "/api/platform/auth-api/v0/dsh/auth_init",
            "/api/platform/auth-api/v0/dsh/auth_exchange",
            "/api/platform/auth-api/v0/dsh/auth_cancel",
            "/api/platform/auth-api/v0/users/logout",
        )
        private val PLATFORM_GET_PATHS = setOf(
            "/api/platform/auth-api/v0/users/current",
            "/api/platform/auth-api/v0/users/get_user_summary",
        )
        private const val HARNESS_NOTIFICATIONS = "/api/harness/api/v0/users/notifications/"
        /** WorkBuddy 插件 OAuth 的同源代理前缀，只放行插件 API 路径到 codebuddy.cn。 */
        private const val WORKBUDDY_PROXY_PREFIX = "/api/workbuddy/v2/plugin/"
        private const val WORKBUDDY_GLOBAL_PROXY_PREFIX = "/api/workbuddy-global/v2/plugin/"
        /** WorkBuddy 全量上游代理前缀：/api/wb-upstream/<host>/<path>。 */
        private const val WB_UPSTREAM_PREFIX = "/api/wb-upstream/"
        /** 允许经代理访问的 WorkBuddy 上游主机；其余一律不转发。 */
        private val WB_UPSTREAM_HOSTS = setOf(
            "www.codebuddy.cn", "codebuddy.cn", "copilot.tencent.com",
            "www.workbuddy.ai", "workbuddy.ai", "codebuddy.ai", "wb.tencentbuddy.com",
        )
        /** 代理白名单校验：原实现每次请求新建，正则本身是进程内常量。 */
        private val HARNESS_TAIL_PATTERN = Regex("[A-Za-z0-9_-]{1,64}")
    }
}
