package ai.deepseek.dsh.android.bridge

import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebView
import androidx.core.content.FileProvider
import ai.deepseek.dsh.android.host.MediaCapture
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Base64
import java.util.UUID

private val NOTIFIER_OPS = setOf(
    "notifier.publish", "notifier.update", "notifier.cancel", "notifier.pending",
    "notifier.drain", "notifier.ack", "notifier.status",
)
private val MEDIA_OPS = setOf(
    "media.recordAudio", "media.recordVideo", "media.stop", "media.status",
)

class DesktopBridge(
    private val context: Context,
    private val webView: WebView,
    /** 设备内宿主：提供本机行为操作（无线调试提权、命令执行）。 */
    private val host: ai.deepseek.dsh.android.host.LocalDshHost? = null,
) {
    private val prefs = context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)

    /** 宿主未注入时仍可读写审批预设，与宿主共用同一份 SharedPreferences。 */
    private val approvalFallback by lazy { ai.deepseek.dsh.android.host.ApprovalPolicy(context) }

    /**
     * npm 包名 → overlay 的自动适配器。每一行进度同时写入工作区 progress.md，
     * 并以 plugin.install.progress 事件投递给安装 UI（与文件内容逐字一致）。
     */
    private val pluginAdapter by lazy {
        ai.deepseek.dsh.android.host.PluginAutoAdapter(context) { line ->
            emit("plugin.install.progress", JSONObject().put("line", line))
        }
    }

    init {
        // OAuth 结果由 LocalDshHost 的回环回调线程产生；emit() 用 webView.post 投递，线程安全。
        // 事件只含 {ok,message,user?,reason?}，token 始终留在 Host 进程。
        host?.oauthEventSink = { event -> emit("oauth.result", event) }
        // plugin.reload 由 LocalDshHost 的 RPC 分发；真正的 reload 必须在 WebView 主线程执行。
        host?.reloadRequest = { webView.post { webView.reload() } }
        // 插件恢复动作投递到页面：Boot 失败时 INJECT_BRIDGE_JS 的恢复层据此刷新列表。
        host?.recoveryEventSink = { event -> emit("plugin.recovery.disabled", event) }
    }

    /** 由 MainActivity 注入：请求运行时权限（相机/麦克风/通知/媒体）。 */
    var runtimePermissionRequester: ((Array<String>) -> Unit)? = null

    /** 权限键 → Android 运行时权限；空数组表示该权限只能到系统设置页开启。 */
    private fun runtimePermissionsFor(key: String): Array<String> = when (key) {
        "camera" -> arrayOf(android.Manifest.permission.CAMERA)
        "microphone" -> arrayOf(android.Manifest.permission.RECORD_AUDIO)
        "notifications" -> if (Build.VERSION.SDK_INT >= 33) arrayOf(android.Manifest.permission.POST_NOTIFICATIONS) else emptyArray()
        "media" -> if (Build.VERSION.SDK_INT >= 33) arrayOf(
            android.Manifest.permission.READ_MEDIA_IMAGES,
            android.Manifest.permission.READ_MEDIA_VIDEO,
            android.Manifest.permission.READ_MEDIA_AUDIO
        ) else arrayOf(android.Manifest.permission.READ_EXTERNAL_STORAGE)
        else -> emptyArray()
    }

    @JavascriptInterface
    fun postMessage(raw: String) {
        val msg = JSONObject(raw)
        val id = msg.getString("id")
        val type = msg.getString("type")
        val payload = msg.optJSONObject("payload") ?: JSONObject()
        // 内建浏览器：既支持 UI 直接调用的 browser.*，也兼容 run_code 的 js.browser.*
        // （后者在 JsBridgeScript 暴露 __dsh.browser.* 后即可由脚本调用）。
        if (type == "browser.open" || type == "browser.dom" || type == "browser.screenshot" ||
            type == "browser.click" || type == "browser.status" || type == "browser.close" ||
            type.startsWith("js.browser.")
        ) {
            handleBrowser(type.removePrefix("js."), payload, id)
            return
        }
        // run_code 注入的 __dsh.* 桥：网络/子进程/文件/图片/文档/npm；
        // dev.* 是同一条桥上的「开发运行时」动作（run/test/install/list/automate/status）。
        if (type.startsWith("js.") || type.startsWith("dev.")) {
            val r = runCatching { host?.jsBridgeHandlers()?.handle(type, payload) }
            val devBridge = type.startsWith("dev.")
            val value = r.getOrNull() ?: run {
                // 宿主未就绪或处理抛异常时必须失败；dev.* 一律用统一信封，绝不回 ok:true 空值。
                val (code, message) = r.exceptionOrNull()?.let { e ->
                    android.util.Log.w("DesktopBridge", "bridge $type failed: ${e.message}", e)
                    "BRIDGE_EXCEPTION" to (e.message ?: "bridge error")
                } ?: ("HOST_UNAVAILABLE" to "宿主未就绪，桥动作未执行")
                if (devBridge) JSONObject()
                    .put("ok", false)
                    .put("error", JSONObject().put("code", code).put("message", message))
                else JSONObject().put("error", message)
            }
            resolve(id, if (value is JSONObject) value else JSONObject().put("value", value ?: JSONObject.NULL))
            return
        }
        // 悬浮窗原生能力（状态/显示/切换/发送/通知/事件...）统一由 FloatWindowService 分发。
        // 页面注入脚本的 rpc('floatwindow.*') 走 post → 这里；此前只处理 session 推送，
        // 导致 pendingPrompt/promptAck 落到 unsupported，preview 窗内发送队列无人消费。
        if (type.startsWith("floatwindow.") && type != "floatwindow.session") {
            resolve(id, runCatching {
                FloatWindowService.call(context, type.removePrefix("floatwindow."), payload)
            }.getOrElse { e ->
                JSONObject().put("ok", false).put(
                    "error",
                    JSONObject().put("code", "INTERNAL_ERROR")
                        .put("message", e.message ?: e.javaClass.simpleName),
                )
            })
            return
        }
        when (type) {
            // 桌面契约要求 {languages:string[], preference:string|null}，
            // 旧版返回 {locale:string} 会让 locale fiber 抛 TypeError 直接挂掉启动。
            "boot.ready.get" -> resolve(id, localeBootstrap().put("platform", "android").put("streamBaseUrl", ""))
            // Worker boot 失败/成功都经过宿主恢复中心：失败时返回可疑插件清单供原生恢复层展示；
            // 成功时返回最近被恢复机制停用的插件，页面必须如实提示用户（不静默丢插件）。
            "boot.failed" -> resolve(id, host?.pluginBootFailed(payload.optString("message"))
                ?: JSONObject().put("ok", false).put("message", "宿主未就绪，无法记录启动失败"))
            "boot.ok" -> resolve(id, host?.pluginBootOk()
                ?: JSONObject().put("ok", false).put("message", "宿主未就绪"))
            "locale.changed" -> { prefs.edit().putString("locale", payload.getString("locale")).apply(); resolve(id, JSONObject().put("ok", true)) }
            "device.info" -> resolve(id, JSONObject().put("value", deviceInfo()))
            "clipboard.readImage" -> resolve(id, readClipboardImage())
            "file.save" -> handleFileSave(id, payload)
            // 交接文件：在文件夹中显示 / 默认应用打开 / 另存为（SAF）。
            // 结果统一为 {ok, ...}；另存为等待系统对话框返回后才 resolve 同一 id。
            "file.reveal" -> resolve(id, ai.deepseek.dsh.android.host.FileActions.revealInFolder(payload.optString("path")))
            "file.openWith" -> resolve(id, ai.deepseek.dsh.android.host.FileActions.openWithDefaultApp(payload.optString("path")))
            "file.saveAs" -> {
                val actions = ai.deepseek.dsh.android.host.FileActions
                val result = actions.requestSaveAs(payload.optString("path"))
                if (result.optBoolean("pending") == true) {
                    actions.onSaveResult = { ok, message, uri ->
                        emit("file.saveAs.result", JSONObject().put("ok", ok).put("message", message)
                            .put("path", uri ?: JSONObject.NULL))
                        resolve(id, JSONObject().put("ok", ok).put("message", message)
                            .put("path", uri ?: JSONObject.NULL))
                    }
                } else {
                    resolve(id, result)
                }
            }
            "directory.pick" -> {
                // SAF 选择必须等用户操作，放到独立线程，避免阻塞 WebView 的 JS 线程。
                val h = host
                if (h == null) resolve(id, JSONObject().put("path", JSONObject.NULL))
                else Thread {
                    val path = h.pickDirectorySync()
                    resolve(id, JSONObject().put("path", path ?: JSONObject.NULL))
                }.start()
            }
            // 内部兼容桥：UI 已改用 DSH 原生 settings.*/credentials.*，此处仅供调试与迁移使用。
            // 视图只含 baseURL/model/hasApiKey，绝不回传明文密钥。
            "llm.config.get" -> resolve(id, host?.llmConfigView() ?: JSONObject())
            "llm.config.set" -> {
                host?.setLlmConfig(
                    payload.optString("baseURL").ifBlank { null },
                    payload.optString("apiKey").ifBlank { null },
                    payload.optString("model").ifBlank { null },
                )
                resolve(id, JSONObject().put("ok", true))
            }
            "file.drag.prepare", "file.drag.cancel", "file.drag.start", "file.drag.release" -> resolve(id, JSONObject().put("unsupported", true))
            "updates.status", "updates.open", "updates.channel.get" -> resolve(id, JSONObject().put("unsupported", true))
            "shortcuts.get", "shortcuts.edit", "shortcuts.recording" -> resolve(id, JSONObject().put("unsupported", true))
            "settings.openAccessibility" -> { CapabilityManager.openAccessibilitySettings(context); resolve(id, JSONObject().put("ok", true)) }
            "settings.openDeviceAdmin" -> { CapabilityManager.openDeviceAdminSettings(context); resolve(id, JSONObject().put("ok", true)) }
            "device.admin.status" -> resolve(id, JSONObject().put("active", CapabilityManager.isDeviceAdminActive(context)))
            "approval.preset.get" -> resolve(id, JSONObject()
                .put("ok", true)
                .put("preset", presetGet())
                .put("presets", presetList()))
            "approval.preset.set" -> {
                val value = payload.optString("preset").ifBlank { payload.optString("value") }
                val ok = presetSet(value)
                resolve(id, JSONObject().put("ok", ok).put("preset", presetGet()))
            }
            "approval.preset.list" -> resolve(id, JSONObject().put("ok", true).put("presets", presetList()))
            // latest_reminder：可选的用户元信息标记。默认关闭；开启后同步给预览 Worker。
            "latestReminder.get" -> resolve(id, JSONObject()
                .put("enabled", ai.deepseek.dsh.android.host.LatestReminderPrefs.isEnabled(context)))
            "latestReminder.set" -> {
                val enabled = payload.optBoolean("enabled", false)
                ai.deepseek.dsh.android.host.LatestReminderPrefs.setEnabled(context, enabled)
                runCatching { host?.syncLatestReminderSetting(enabled) }
                resolve(id, JSONObject().put("ok", true).put("enabled", enabled))
            }
            "device.permissions.status" -> resolve(id, permissionStatus())
            "device.permissions.request" -> {
                val which = payload.optString("permission", "")
                if (which == "wirelessAdb" || which == "wirelessPairing") {
                    // 一次点击同时做两件事：发出配对通知，并跳转到系统开发者设置。
                    host?.showWirelessPairDialog()
                    CapabilityManager.openWirelessDebuggingSettings(context)
                    resolve(id, JSONObject().put("ok", true).put("permission", which).put("pending", true))
                    return
                }
                val perms = runtimePermissionsFor(which)
                if (perms.isNotEmpty() && runtimePermissionRequester != null) {
                    runtimePermissionRequester?.invoke(perms)
                    resolve(id, JSONObject().put("ok", true).put("permission", which).put("pending", true))
                } else {
                    val ok = CapabilityManager.requestPermission(context, which)
                    resolve(id, JSONObject().put("ok", ok).put("permission", which))
                }
            }
            "device.wirelessAdb.status" -> resolve(id, JSONObject()
                .put("backend", host?.shellBackend() ?: "app-uid")
                .put("privileged", host?.hasPrivilegedChannel() ?: false)
                .put("spake2", ai.deepseek.dsh.android.host.adb.AdbPairingClient.spake2Available()))
            "device.wirelessAdb.pair" -> {
                val code = payload.optString("code", "")
                val spake2 = ai.deepseek.dsh.android.host.adb.AdbPairingClient.spake2Available()
                if (!spake2) {
                    resolve(id, JSONObject().put("ok", false).put("error", "缺少 SPAKE2 实现"))
                } else {
                    val h = host
                    if (h == null) resolve(id, JSONObject().put("ok", false).put("error", "宿主未就绪"))
                    else Thread {
                        val (ok, message) = h.pairAndEnableWireless(code)
                        resolve(id, JSONObject().put("ok", ok).put("message", message).put("backend", h.shellBackend()))
                    }.start()
                }
            }
            "device.wirelessAdb.enable" -> {
                // mDNS 发现 + ADB 握手要数秒，不能阻塞 WebView 的 JS 线程。
                val h = host
                if (h == null) {
                    resolve(id, JSONObject().put("ok", false).put("message", "宿主未就绪"))
                } else {
                    resolve(id, JSONObject().put("ok", true).put("pending", true)
                        .put("message", "正在建立无线调试通道…"))
                    Thread {
                        val ok = h.enableWirelessPrivileges()
                        emit("device.wirelessAdb.result", JSONObject()
                            .put("ok", ok)
                            .put("backend", h.shellBackend())
                            .put("message", if (ok) "无线调试提权已就绪"
                            else "未发现无线调试服务，请先在开发者选项中开启「无线调试」"))
                    }.start()
                }
            }
            "account.oauthStart" -> Thread {
                val result = host?.oauthStart()
                    ?: JSONObject().put("ok", false).put("reason", "宿主未就绪")
                if (result.optBoolean("ok") == false) {
                    val reason = result.optString("reason", "未知原因")
                    emit("oauth.result", JSONObject()
                        .put("ok", false)
                        .put("message", "浏览器登录失败：$reason")
                        .put("reason", reason))
                }
                resolve(id, result)
            }.start()
            "account.oauthStatus" -> resolve(id, host?.oauthStatus() ?: org.json.JSONObject().put("signedIn", false))
            "account.oauthCancel" -> resolve(id, org.json.JSONObject().put("ok", host?.oauthCancel() ?: false))
            "account.oauthSignOut" -> resolve(id, org.json.JSONObject().put("ok", host?.oauthSignOut() ?: false))
            "account.status" -> resolve(id, host?.accountStatus() ?: org.json.JSONObject().put("signedIn", false))
            "account.signIn" -> resolve(id, org.json.JSONObject().put("text",
                ai.deepseek.dsh.android.host.AccountBridge(context).signIn(
                    payload.optString("email"), payload.optString("password"))))
            "account.startDeviceCode" -> resolve(id, org.json.JSONObject().put("text",
                ai.deepseek.dsh.android.host.AccountBridge(context).startDeviceCode()))
            "account.pollDeviceCode" -> resolve(id, org.json.JSONObject().put("text",
                ai.deepseek.dsh.android.host.AccountBridge(context).pollDeviceCode(payload.optString("deviceCode"))))
            "account.signOut" -> resolve(id, org.json.JSONObject().put("ok", host?.accountSignOut() ?: false))
            "account.setApiKey" -> resolve(id, org.json.JSONObject().put("ok",
                host?.accountSetApiKey(payload.optString("key")) ?: false))
            "plugin.overlay.list" -> {
                val items = host?.pluginOverlayList() ?: org.json.JSONArray()
                resolve(id, org.json.JSONObject().put("items", items))
            }
            "plugin.overlay.install" -> resolve(id, org.json.JSONObject().put("text",
                host?.pluginOverlayInstall(
                    payload.optString("url"),
                    payload.optString("name").ifBlank { null },
                ) ?: "宿主未就绪"))
            "plugin.overlay.remove" -> resolve(id, org.json.JSONObject().put("ok",
                host?.pluginOverlayRemove(payload.optString("id")) ?: false))
            // 设置页「内置插件」面板：一次拉取三类数据（卡片快照状态 / APK assets 清单 / 用户安装插件）。
            // 只读，不改变 Worker 启动行为；删除仍走上面的 plugin.overlay.remove。
            "plugin.panel.data" -> {
                val h = host
                val value = if (h == null) org.json.JSONObject().put("ok", false)
                    .put("message", "宿主未就绪，无法读取插件面板")
                else org.json.JSONObject()
                    .put("ok", true)
                    .put("uiStates", h.pluginCardStates(payload.optJSONArray("ids")
                        ?: org.json.JSONArray()))
                    .put("assets", h.pluginBuiltinInventory())
                    .put("installed", h.pluginOverlayList())
                resolve(id, value)
            }
            // scope=ui：会话插件卡片快照（仅 UI 状态）；scope=asset：APK assets 插件的本地 enabled。
            // 两者都写 SharedPreferences，重启后保留；都不启动/停止 fiber。
            "plugin.panel.toggle" -> {
                val h = host
                val scope = payload.optString("scope", "ui")
                val target = payload.optString("id")
                val enabled = payload.optBoolean("enabled", true)
                val value = if (h == null) org.json.JSONObject().put("ok", false)
                    .put("message", "宿主未就绪，无法保存插件状态")
                else if (target.isBlank()) org.json.JSONObject().put("ok", false)
                    .put("error", "缺少插件 id")
                else if (scope == "asset") h.pluginBuiltinSetEnabled(target, enabled)
                else h.pluginCardSetEnabled(target, enabled)
                resolve(id, value)
            }
            // 恢复入口：停用单个插件、按可疑顺序批量恢复、查看恢复日志。
            "plugin.disable" -> resolve(id, host?.pluginDisable(
                payload.optString("id"),
                payload.optString("reason").ifBlank { "用户通过页面恢复层停用" },
            ) ?: JSONObject().put("ok", false).put("message", "宿主未就绪，无法停用插件"))
            "plugin.recover" -> resolve(id, host?.pluginRecover(payload)
                ?: JSONObject().put("ok", false).put("message", "宿主未就绪，无法恢复插件"))
            "plugin.recovery.status" -> resolve(id, host?.pluginRecoveryStatus()
                ?: JSONObject().put("ok", false).put("message", "宿主未就绪"))
            // 「添加插件」在本项目闭环：接收 npm 包名，不转发到桌面 CLI。
            // 返回 {ok,plugin,activated,adaptation,error,logPath}；日志逐行同步写工作区。
            "plugin.add" -> {
                val spec = payload.optString("spec")
                    .ifBlank { payload.optString("package") }
                    .ifBlank { payload.optString("packageName") }
                Thread { resolve(id, pluginAdapter.install(spec, payload)) }.start()
            }
            "plugin.adapter.check" -> {
                val spec = payload.optString("spec")
                    .ifBlank { payload.optString("package") }
                    .ifBlank { payload.optString("packageName") }
                Thread { resolve(id, pluginAdapter.check(spec)) }.start()
            }
            // AI 在工作区自写的插件：{path | pluginDir, name?} → 结构化安装结果。
            "plugin.install.local" -> {
                val path = payload.optString("path").ifBlank { payload.optString("pluginDir") }
                val options = JSONObject().put("name", payload.optString("name"))
                Thread { resolve(id, pluginAdapter.installFromWorkspace(path, options)) }.start()
            }
            // 重载页面以挂载新 overlay；Worker 只在启动时读取 /api/plugin-overlays。
            "plugin.reload" -> resolve(id, host?.pluginReload()
                ?: JSONObject().put("ok", false).put("message", "宿主未就绪，无法重载页面"))
            // 页面/Worker 的当前会话快照 → 悬浮窗（preview 模式下 Kotlin 引擎看不到 Worker 会话）。
            "floatwindow.session" -> {
                ai.deepseek.dsh.android.bridge.FloatWindowService.onPageSession(payload)
                resolve(id, JSONObject().put("ok", true))
            }
            "host.usePreview" -> {
                // 切换 DSH 真运行时（preview）与 Kotlin 宿主（classic），下次启动生效。
                prefs.edit().putBoolean("use_preview_host", payload.optBoolean("on")).apply()
                resolve(id, JSONObject().put("ok", true).put("restart", true))
            }
            "settings.openAppDetails" -> { CapabilityManager.openAppDetails(context); resolve(id, JSONObject().put("ok", true)) }
            "window.close" -> {
                val activity = context as? android.app.Activity
                activity?.finish()
                resolve(id, JSONObject().put("ok", activity != null))
            }
            "open.external" -> {
                val ok = openExternal(payload.getString("url"))
                resolve(id, JSONObject().put("ok", ok).put(
                    "error", if (ok) JSONObject.NULL else "仅允许 http/https 外链，或当前没有可处理的浏览器",
                ))
            }
            // 内建浏览器由宿主持有的后台 WebView 实现；结果形状与 js.* 桥一致：
            // 成功 {ok:true,...}，失败 {ok:false,error:{code,message}}。
            "browser.open", "browser.dom", "browser.screenshot", "browser.click",
            "browser.status", "browser.close" -> handleBrowser(type, payload, id)
            // 通知栏气泡与音视频采集：统一 {ok,...} / {ok:false,error:{code,message}}。
            in NOTIFIER_OPS -> resolve(id, DshNotifier.call(type.removePrefix("notifier."), payload))
            in MEDIA_OPS -> resolve(id, MediaCapture.call(type.removePrefix("media."), payload))
            else -> resolve(id, JSONObject().put("unsupported", true).put("type", type))
        }
    }

    /**
     * 内建浏览器桥：postMessage 的 `browser.*`（及 `js.browser.*` 等价形式）统一落到这里。
     * 结果先经宿主浏览器实例产生结构化 JSON，再由 resolve 投递；宿主缺失时明确失败。
     */
    private fun handleBrowser(type: String, payload: JSONObject, id: String) {
        val op = type.removePrefix("browser.")
        val h = host
        if (h == null) {
            resolve(id, ai.deepseek.dsh.android.browser.BrowserResult.fail(
                "HOST_UNAVAILABLE", "宿主未就绪，无法使用内建浏览器"))
            return
        }
        try {
            h.browser.call(op, payload) { result -> resolve(id, result) }
        } catch (e: Exception) {
            resolve(id, ai.deepseek.dsh.android.browser.BrowserResult.fail(
                "BROWSER_CALL_FAILED", e.message ?: e.javaClass.simpleName))
        }
    }

    /**
     * 把原生事件投递到 WebView 主世界。
     * 页面重载期间 __DSH_NATIVE_DISPATCH__ 可能尚未注入：此时先缓存在 window 上，
     * 等 INJECT_BRIDGE_JS 执行后再补投，既避免 TypeError 也避免响应丢失。
     */
    fun emit(type: String, payload: JSONObject = JSONObject()) {
        val raw = JSONObject.quote(JSONObject().put("type", type).put("payload", payload).toString())
        val js = """
            (function(){
              var raw = $raw;
              if (typeof window.__DSH_NATIVE_DISPATCH__ === 'function') {
                window.__DSH_NATIVE_DISPATCH__(raw);
              } else {
                window.__DSH_NATIVE_EVENT_QUEUE__ = window.__DSH_NATIVE_EVENT_QUEUE__ || [];
                window.__DSH_NATIVE_EVENT_QUEUE__.push(raw);
              }
            })()
        """.trimIndent()
        webView.post { webView.evaluateJavascript(js, null) }
    }

    private fun resolve(id: String, payload: JSONObject) {
        emit("bridge.response", JSONObject().put("id", id).put("ok", true).put("payload", payload))
    }

    /**
     * DSH 桌面桥接的 locale 初始化形状，见 packages/client/locale/src/client/bootstrap.ts。
     * languages 必须是字符串数组；preference 必须是字符串或 null。
     */
    private fun localeBootstrap(): JSONObject {
        val languages = java.util.Locale.getDefault().toLanguageTag().let { tag ->
            mutableListOf<String>().apply {
                add(tag)
                add(tag.substringBefore("-"))
                if (!contains("en-US")) add("en-US")
            }
        }
        val pref = prefs.getString("locale", null)
        return JSONObject()
            .put("languages", org.json.JSONArray(languages.distinct()))
            .put("preference", if (pref.isNullOrBlank()) JSONObject.NULL else pref)
    }

    /** 审批预设读写：优先委托宿主单例，宿主缺失时退回同偏好文件上的本地实例。 */
    private fun presetGet(): String = host?.approvalPresetGet() ?: approvalFallback.preset()

    private fun presetSet(value: String): Boolean =
        host?.approvalPresetSet(value) ?: approvalFallback.setPreset(value)

    private fun presetList(): org.json.JSONArray = host?.approvalPresetList()
        ?: org.json.JSONArray().put("strict").put("standard").put("permissive")

    /** 系统权限状态快照，供设置页“设备权限”面板展示。每一项独立保护，任何查询失败都不阻塞桥接。 */
    private fun permissionStatus(): JSONObject {
        fun safe(block: () -> Boolean): Boolean = try { block() } catch (e: Exception) { false }
        val out = JSONObject()
        try {
            // 精确组件名 + 总开关 + 实际绑定状态，避免 settings 字符串包含包名造成误报。
            out.put("accessibility", safe {
                ai.deepseek.dsh.android.host.AccessibilityState.isUsable(context)
            })
            out.put("accessibilityEnabled", safe {
                ai.deepseek.dsh.android.host.AccessibilityState.isEnabledInSettings(context)
            })
            out.put("accessibilityConnected", safe {
                ai.deepseek.dsh.android.host.AccessibilityState.isConnected()
            })
            out.put("deviceAdmin", safe { CapabilityManager.isDeviceAdminActive(context) })
            out.put("storage", safe {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) android.os.Environment.isExternalStorageManager()
                else androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            })
            out.put("notifications", safe {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).areNotificationsEnabled()
            })
            out.put("camera", safe {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.CAMERA
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            })
            out.put("microphone", safe {
                androidx.core.content.ContextCompat.checkSelfPermission(
                    context, android.Manifest.permission.RECORD_AUDIO
                ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            })
            out.put("media", safe {
                if (Build.VERSION.SDK_INT >= 33) {
                    listOf(
                        android.Manifest.permission.READ_MEDIA_IMAGES,
                        android.Manifest.permission.READ_MEDIA_VIDEO,
                        android.Manifest.permission.READ_MEDIA_AUDIO
                    ).all {
                        androidx.core.content.ContextCompat.checkSelfPermission(context, it) ==
                            android.content.pm.PackageManager.PERMISSION_GRANTED
                    }
                } else {
                    androidx.core.content.ContextCompat.checkSelfPermission(
                        context, android.Manifest.permission.READ_EXTERNAL_STORAGE
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                }
            })
            out.put("overlay", safe { android.provider.Settings.canDrawOverlays(context) })
            out.put("installUnknown", safe { context.packageManager.canRequestPackageInstalls() })
            out.put("wirelessAdb", host?.hasPrivilegedChannel() ?: false)
        } catch (e: Exception) {
            android.util.Log.w("DesktopBridge", "permissionStatus failed: ${e.message}", e)
        }
        return out
    }

    private fun deviceInfo(): String = listOf(
        "platform=android",
        "release=${Build.VERSION.RELEASE}",
        "sdk=${Build.VERSION.SDK_INT}",
        "brand=${Build.BRAND}",
        "model=${Build.MODEL}",
        "device=${Build.DEVICE}",
        "abis=${Build.SUPPORTED_ABIS.joinToString(",")}",
    ).joinToString("; ")

    private fun readClipboardImage(): JSONObject {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = cm.primaryClip ?: return JSONObject().put("bytes", JSONObject.NULL)
        for (i in 0 until clip.itemCount) {
            val uri = clip.getItemAt(i).uri ?: continue
            val type = context.contentResolver.getType(uri) ?: "image/*"
            if (!type.startsWith("image/")) continue
            val bytes = context.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            return JSONObject().put("bytesBase64", Base64.getEncoder().encodeToString(bytes)).put("mediaType", type)
        }
        return JSONObject().put("bytes", JSONObject.NULL)
    }

    /**
     * DSH 原生文件菜单的保存入口（`dshDesktop.fileActions.save`）。
     *
     * 上游契约要求返回 `{status:'saved',path}` | `{status:'requested'}` | `{status:'cancelled'}`：
     * - `saveAs`：必须弹系统保存对话框（SAF），用户选完目标才 resolve；取消返回 `cancelled`；
     * - `download`：写进应用 Download 目录或交给系统下载器，返回 `requested`（已开始下载）。
     *
     * 来源三种：页面读好的字节（`bytesBase64`）、`data:` URL、`http(s)` URL（原生自己取，同源带本机 token）。
     * 旧实现只认 `data:` 与 `http(s)`，而文件菜单在 `source.read` 存在时给的是 `blob:` URL，
     * DownloadManager 遇到它直接抛 Java 异常 —— 这就是「另存为点了没反应」的根因。
     */
    private fun handleFileSave(id: String, payload: JSONObject) {
        val mode = if (payload.optString("mode") == "saveAs") "saveAs" else "download"
        val name = sanitizeName(payload.optString("name").ifBlank { "download-${UUID.randomUUID()}" })
        val url = payload.optString("url")
        val inline = payload.optString("bytesBase64")
        when {
            inline.isNotBlank() -> {
                val bytes = runCatching { Base64.getDecoder().decode(inline) }.getOrNull()
                if (bytes == null) { reject(id, "文件字节无法解码"); return }
                finishSave(id, mode, name, bytes, null)
            }
            url.startsWith("data:") -> {
                val bytes = runCatching { decodeDataUrl(url) }.getOrNull()
                if (bytes == null) { reject(id, "data URL 无法解码"); return }
                finishSave(id, mode, name, bytes, null)
            }
            url.startsWith("http://") || url.startsWith("https://") -> {
                if (mode == "download") {
                    // 下载模式沿用系统下载器：带通知，用户可在系统「下载」里查看。
                    val started = runCatching { enqueueDownload(url, name) }.getOrNull()
                    if (started == null) { reject(id, "无法开始下载：$url"); return }
                    resolve(id, started)
                } else {
                    // 另存为必须先拿到字节：原生直接取（同源带本机 token），落到缓存再走 SAF。
                    Thread {
                        val temp = runCatching { fetchToTemp(url, name, payload.optJSONObject("headers")) }.getOrNull()
                        if (temp == null) { reject(id, "无法读取文件：$url"); return@Thread }
                        finishSave(id, mode, name, null, temp)
                    }.start()
                }
            }
            else -> reject(id, "不支持的文件来源：$url")
        }
    }

    /** 字节/临时文件就绪后分流：另存为等系统对话框，下载直接落盘。 */
    private fun finishSave(id: String, mode: String, name: String, bytes: ByteArray?, source: File?) {
        val actions = ai.deepseek.dsh.android.host.FileActions
        if (mode == "saveAs") {
            val result = if (bytes != null) actions.requestSaveAsBytes(name, bytes)
            else actions.requestSaveAs(source?.path)
            if (result.optBoolean("pending") != true) {
                source?.delete()
                reject(id, result.optString("error", "无法打开保存对话框"))
                return
            }
            actions.onSaveResult = { ok, message, uri ->
                source?.delete()
                emit("file.save.result", JSONObject().put("ok", ok).put("message", message)
                    .put("path", uri ?: JSONObject.NULL))
                when {
                    ok -> resolve(id, JSONObject().put("status", "saved")
                        .put("path", uri ?: JSONObject.NULL).put("message", message))
                    // 取消不是错误：按上游契约返回 cancelled，页面静默返回。
                    uri == null && message.startsWith("已取消") ->
                        resolve(id, JSONObject().put("status", "cancelled").put("message", message))
                    else -> reject(id, message)
                }
            }
            return
        }
        if (bytes != null) {
            val file = runCatching { actions.saveBytesToDownloads(name, bytes) }.getOrNull()
            if (file == null) { reject(id, "无法写入下载目录"); return }
            resolve(id, JSONObject().put("status", "requested").put("path", file.absolutePath))
            return
        }
        resolve(id, JSONObject().put("status", "requested").put("path", source?.absolutePath ?: JSONObject.NULL))
    }

    private fun decodeDataUrl(url: String): ByteArray {
        val meta = url.substringBefore(',', "")
        val body = url.substringAfter(',', "")
        return if (meta.contains(";base64")) Base64.getDecoder().decode(body)
        else java.net.URLDecoder.decode(body, "UTF-8").toByteArray(Charsets.UTF_8)
    }

    /** 原生取 http(s) 原文到缓存文件；同源请求由页面带上本机 token。 */
    private fun fetchToTemp(url: String, name: String, headers: JSONObject?): File {
        val connection = (java.net.URL(url).openConnection() as java.net.HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "DSHAndroid/1.0")
        }
        try {
            if (headers != null) {
                headers.keys().forEach { key -> connection.setRequestProperty(key, headers.optString(key)) }
            }
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val dir = File(context.cacheDir, "saveas").apply { if (!isDirectory) mkdirs() }
            val file = File(dir, name)
            connection.inputStream.use { input -> FileOutputStream(file).use { input.copyTo(it) } }
            return file
        } finally {
            connection.disconnect()
        }
    }

    private fun enqueueDownload(url: String, name: String): JSONObject {
        val req = DownloadManager.Request(Uri.parse(url))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, name)
            .setTitle(name)
        val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        dm.enqueue(req)
        return JSONObject().put("status", "requested")
    }

    /** 桥调用失败：页面侧 Promise reject，DSH 会提示「无法保存文件」。 */
    private fun reject(id: String, message: String) {
        emit("bridge.response", JSONObject().put("id", id).put("ok", false)
            .put("error", JSONObject().put("message", message)))
    }

    private fun sanitizeName(name: String): String = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(120).ifBlank { "download" }

    /** 外链白名单：只接受 http/https，避免 intent:/file:/content: 被页面脚本用来越权启动组件。 */
    private fun openExternal(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase()
        if (host?.isFullAccess() != true && (scheme == null || scheme !in setOf("http", "https") || uri.host.isNullOrBlank())) return false
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) == null) return false
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            android.util.Log.w("DesktopBridge", "openExternal failed: ${e.message}")
            false
        }
    }
}
