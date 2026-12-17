package ai.deepseek.dsh.android.host

import ai.deepseek.dsh.android.bridge.CapabilityManager
import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * `dshctl` — 设备权限命令行调度器。
 *
 * 让 AI 能像操作桌面命令行一样调度 Android 权限：在 bash 或交互式 shell 里执行
 * `dshctl perm status` / `dshctl perm request accessibility` / `dshctl wireless pair 123456` 等。
 * 权限无法由代码静默授予：request 只拉起系统页面，结果必须用 status 复查。
 *
 * 安全约束（P0-1）：所有**改变全局权限/策略**的子命令不再就地生效。`run()` 只登记一个
 * 一次性令牌并返回 `{"pendingConfirmation":true,"token":...}` 标记；实际执行必须等
 * DshHostEngine 的审批门禁通过后调用 [confirm]。只读子命令（status/get/list/clipboard 等）
 * 仍可直接返回。令牌用后即删，不能重放。
 */
class DshCtl(
    private val context: Context,
    private val capabilities: () -> DeviceCapabilities?,
    private val pairWireless: ((String) -> Pair<Boolean, String>)? = null,
    /** 可选：由宿主注入引擎持有的同一份预设，避免多实例缓存漂移。 */
    private val presetGet: (() -> String)? = null,
    private val presetSet: ((String) -> Boolean)? = null,
    /** 可选：调用系统相机拍照，把照片保存到工作区并返回路径。 */
    private val cameraCapture: (() -> String)? = null,
    /** 可选：当前 shell 后端描述，用于查询是否具备 uid 2000 的系统文件访问能力。 */
    private val shellBackend: (() -> String)? = null,
    /** 可选：在工作区 shell 中执行文件命令（新建/执行脚本等）。 */
    private val fsShell: ((String) -> String)? = null,
    /** 可选：Shizuku 风格通知栏配对入口；无配对码时弹出输入框。 */
    private val wirelessPairPrompt: (() -> String)? = null,
) {

    /** 审批预设与应用内其它入口共用同一份偏好，避免 dshctl 与桥接层口径不一致。 */
    private val approvalPolicy by lazy { ApprovalPolicy(context) }

    private data class Pending(
        val kind: String,
        val command: String,
        val reason: String,
        val createdAt: Long,
        val perform: () -> String,
    )

    private val pending = ConcurrentHashMap<String, Pending>()
    private val notificationIds = AtomicInteger(4000)

    fun run(line: String): String? {
        val command = line.trim()
        if (!command.startsWith("dshctl", ignoreCase = true) ||
            (command.length > 6 && !command[6].isWhitespace())
        ) return null
        val parts = command.split(WHITESPACE_PATTERN)
        val top = parts.getOrNull(1)?.lowercase()
        // 每个权限键都是 shell 的一等命令：dshctl <key> status|request。
        if (top != null && top in PERMISSION_KEYS && top !in SPECIAL_TOP_LEVELS) {
            return permissionKey(canonicalKey(top), parts.getOrNull(2)?.lowercase(), command)
        }
        return when (top) {
            null, "help", "-h", "--help" -> HELP
            "perm", "permission", "permissions" -> permission(parts, command)
            "admin", "deviceadmin" -> admin(parts, command)
            "wireless", "adb" -> wireless(parts, command)
            "clipboard" -> capabilities()?.clipboardText() ?: "(剪贴板为空或不可用)"
            "notify" -> notify(parts)
            "float", "floatwindow", "overlay" -> floatWindow(parts)
            "camera", "photo" -> camera(parts)
            "fs" -> fileScope(parts)
            "appdetails" -> {
                capabilities()?.appDetails() ?: CapabilityManager.openAppDetails(context)
                "已打开应用详情设置页"
            }
            null, "status" -> {
                val json = capabilities()?.status() ?: return "设备能力 provider 未就绪"
                // shell 身份必须来自实测（DeviceCapabilities 已查 probeIdentity）。
                val backend = json.optString("shellBackend", shellBackend?.invoke() ?: "unknown")
                val uid = if (json.has("shellUid")) json.optInt("shellUid") else null
                val degraded = json.optBoolean("shellDegraded", false)
                buildString {
                    append(json.toString(2))
                    append("\n\nshell 实测：backend=").append(backend)
                    if (uid != null) append(" uid=").append(uid)
                    if (degraded) {
                        append("\n⚠ 提权通道已降级为 app-uid；以上 wirelessAdb=false 才是真实状态。")
                        json.optString("shellDegradedReason").takeIf { it.isNotBlank() }?.let {
                            append(" 原因：").append(it)
                        }
                    }
                }
            }
            else -> "未知命令：${parts[1]}。输入 dshctl help 查看可用命令。"
        }
    }

    /**
     * 宿主审批门禁通过（approved=true）后调用，真正执行一次待确认操作；
     * approved=false 只取消，不产生任何副作用。令牌一次性，重复调用返回无效提示。
     */
    fun confirm(token: String, approved: Boolean): String? {
        val item = pending.remove(token) ?: return "确认令牌无效或已使用：$token"
        if (System.currentTimeMillis() - item.createdAt > PENDING_TTL_MS) {
            return "确认令牌已过期：${item.command}（未执行）"
        }
        if (!approved) return "已取消：${item.command}（未执行，未改变任何偏好或设备权限）"
        return try {
            item.perform()
        } catch (e: Exception) {
            "执行失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** 登记待确认操作并返回结构化标记；标记只描述意图，不产生副作用。 */
    private fun pendingMarker(kind: String, reason: String, command: String, perform: () -> String): String {
        // 清理过期令牌并限制总量：反复执行 dshctl perm request 不能无限堆积闭包。
        val now = System.currentTimeMillis()
        pending.entries.removeIf { now - it.value.createdAt > PENDING_TTL_MS }
        if (pending.size >= MAX_PENDING_TOKENS) {
            val oldest = pending.entries.minByOrNull { it.value.createdAt }?.key
            if (oldest != null) pending.remove(oldest)
        }
        val token = UUID.randomUUID().toString()
        pending[token] = Pending(kind, command, reason, now, perform)
        return JSONObject()
            .put("pendingConfirmation", true)
            .put("token", token)
            .put("kind", kind)
            .put("command", command)
            .put("reason", reason)
            .put("hint", "此操作会改变全局权限/策略，未确认前不会执行。宿主审批门禁通过后调用 dshCtl.confirm(token, true)。")
            .toString()
    }

    private fun permission(parts: List<String>, command: String): String {
        val sub = parts.getOrNull(2)?.lowercase()
        if (sub == "preset" || sub == "policy") return preset(parts, command)
        if (sub != null && sub.lowercase() in PERMISSION_KEYS) {
            return permissionKey(canonicalKey(sub), parts.getOrNull(3)?.lowercase(), command)
        }
        val cap = capabilities() ?: return "设备能力 provider 未就绪"
        return when (sub) {
            null, "status", "list", "ls" -> cap.status().toString(2)
            "request", "grant", "ask" -> {
                val key = parts.getOrNull(3) ?: return "用法：dshctl perm request <key>"
                pendingMarker(
                    "permission-request", "允许请求设备权限：$key？", command,
                ) {
                    val result = cap.request(key)
                    "请求已发出：${result.optString("key")}，pending=${result.optBoolean("pending")}。" +
                        "用户需在系统设置中确认；请用 dshctl perm status 复查。"
                }
            }
            else -> "用法：dshctl perm status | dshctl perm request <key> | dshctl perm preset [get|list|set]"
        }
    }

    /** 单个权限键的 shell 入口：状态查询与请求都走设备能力层。 */
    private fun permissionKey(key: String, sub: String?, command: String): String {
        val cap = capabilities() ?: return "设备能力 provider 未就绪"
        return when (sub ?: "status") {
            "status", "get", "show", "ls", "list" -> "$key=" + cap.status().optBoolean(key)
            "request", "grant", "ask" -> pendingMarker(
                "permission-request", "允许请求设备权限：$key？", command,
            ) {
                val result = cap.request(key)
                "请求已发出：${result.optString("key")}，pending=${result.optBoolean("pending")}。" +
                    "用户需在系统设置中确认；请用 dshctl status 复查。"
            }
            else -> "用法：dshctl $key status | dshctl $key request"
        }
    }

    /** `dshctl perm preset`：get/list 只读；set 走一次性确认令牌，不在此处写偏好。 */
    private fun preset(parts: List<String>, command: String): String {
        val current = presetGet?.invoke() ?: approvalPolicy.preset()
        val options = "可选：strict（只读） | standard（工作区可写，敏感操作需审批） | permissive（完全访问，不审批）\n" +
            "用法：dshctl perm preset [get|list|set] <strict|standard|permissive>"
        return when (val sub = parts.getOrNull(3)?.lowercase()) {
            null, "get", "show", "status" -> "当前权限预设：$current（沙箱：${sandboxOf(current)}）\n$options"
            "list", "ls" -> "权限预设：$options"
            "set", "change", "update" -> {
                val value = parts.getOrNull(4) ?: return "用法：dshctl perm preset set <strict|standard|permissive>"
                confirmPresetChange(value, command, options)
            }
            else -> confirmPresetChange(sub ?: "", command, options)
        }
    }

    private fun confirmPresetChange(value: String, command: String, options: String): String {
        val normalized = value.trim().lowercase()
        if (normalized !in PRESET_VALUES) {
            return "未知权限预设：$value。$options"
        }
        return pendingMarker("policy-change", "允许把全局审批预设切换为 $normalized（对所有会话生效）？", command) {
            applyPreset(normalized)
        }
    }

    private fun applyPreset(value: String): String {
        val ok = presetSet?.invoke(value) ?: approvalPolicy.setPreset(value)
        if (!ok) {
            return "未知权限预设：$value。可选：strict | standard | permissive"
        }
        val next = presetGet?.invoke() ?: approvalPolicy.preset()
        return "权限预设已切换为 $next（沙箱：${sandboxOf(next)}）。对所有会话生效。"
    }

    private fun sandboxOf(preset: String): String = when (preset) {
        "strict" -> "read-only"
        "standard" -> "workspace-write"
        "permissive" -> "danger-full-access"
        else -> "workspace-write"
    }

    private fun admin(parts: List<String>, command: String): String {
        val cap = capabilities() ?: return "设备能力 provider 未就绪"
        return when (parts.getOrNull(2)?.lowercase()) {
            null, "status" -> "deviceAdmin=" + cap.status().optBoolean("deviceAdmin")
            "activate", "request", "enable" ->
                pendingMarker("admin-activate", "允许拉起设备管理员激活页（用户需手动勾选风险并确认）？", command) {
                    CapabilityManager.openDeviceAdminSettings(context)
                    "已拉起设备管理员激活页；用户需手动勾选风险并确认，之后用 dshctl admin status 复查。"
                }
            else -> "用法：dshctl admin status | dshctl admin activate"
        }
    }

    private fun wireless(parts: List<String>, command: String): String {
        val cap = capabilities() ?: return "设备能力 provider 未就绪"
        return when (parts.getOrNull(2)?.lowercase()) {
            null, "status" -> {
                val s = cap.status()
                "wirelessAdb=" + s.optBoolean("wirelessAdb") +
                    ", developerOptions=" + s.optBoolean("developerOptions") +
                    ", wirelessDebugging=" + s.optBoolean("wirelessAdbEnabled") +
                    (s.optString("wirelessAdbReason").takeIf { it.isNotBlank() }?.let { ", reason=$it" } ?: "")
            }
            "enable", "connect" ->
                pendingMarker("wireless-toggle", "允许开启无线调试通道（改变设备调试状态）？", command) {
                    val ok = cap.wirelessAdbEnable()
                    if (ok) "无线调试通道已建立" else "未建立：请确认开发者选项/无线调试已开启，且公钥已配对"
                }
            "pair" -> {
                val supplied = parts.getOrNull(3)?.trim()
                if (supplied.isNullOrEmpty()) {
                    if (wirelessPairPrompt == null) {
                        return "用法：dshctl wireless pair <6位配对码>（当前宿主未注册通知栏配对入口）"
                    }
                    // 弹通知同样是改变设备状态的副作用，必须等审批确认。
                    return pendingMarker("wireless-pair-prompt", "允许发出无线调试配对通知（需用户输入六位码）？", command) {
                        wirelessPairPrompt?.invoke()
                            ?: "通知栏配对入口不可用"
                    }
                }
                val code = supplied
                val handler = pairWireless ?: return "配对功能尚未就绪（等待配对模块接入）"
                val masked = if (code.length <= 2) "**" else "**${code.takeLast(2)}"
                pendingMarker("wireless-pair", "允许执行无线 ADB 配对（配对码 $masked）？", command) {
                    val (ok, reason) = handler(code.trim())
                    if (ok) "配对成功，公钥已获 adbd 信任" else "配对失败：$reason"
                }
            }
            "settings" -> {
                try {
                    context.startActivity(
                        android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    "已拉起开发者选项；进入「无线调试」可查看六位配对码。"
                } catch (e: Exception) {
                    "拉起开发者选项失败：${e.message}"
                }
            }
            else -> "用法：dshctl wireless status|enable|pair <code>|settings"
        }
    }

    /** 相机：拍照是用户亲手完成的动作，不需要静默授予权限；照片落到工作区后交给图像工具分析。 */
    private fun camera(parts: List<String>): String {
        val cap = capabilities() ?: return "设备能力 provider 未就绪"
        return when (parts.getOrNull(2)?.lowercase()) {
            null, "status" -> "camera=" + cap.status().optBoolean("camera")
            "capture", "photo", "take" -> {
                if (!cap.status().optBoolean("camera")) {
                    return "相机权限未开启：请到 设置 → 设备权限 → 相机 开启，或用 dshctl perm request camera 拉起授权页。"
                }
                val handler = cameraCapture ?: return "相机捕获尚未就绪：宿主未注册拍照通道。"
                try {
                    handler()
                } catch (e: Exception) {
                    "拍照失败：${e.message ?: e.javaClass.simpleName}"
                }
            }
            else -> "用法：dshctl camera status | dshctl camera capture"
        }
    }

    /**
     * 文件访问范围：区分「应用自身 UID」与「无线调试 uid 2000（adb shell）」。
     * 设备管理员激活本身不授予跨应用文件读取；只有后者才能访问系统路径。
     */
    private fun fileScope(parts: List<String>): String {
        return when (parts.getOrNull(2)?.lowercase()) {
            "write" -> {
                val runner = fsShell ?: return "工作区 shell 未就绪"
                val rawPath = parts.getOrNull(3) ?: return "用法：dshctl fs write <相对路径> <文本>"
                val target = workspaceFile(rawPath)
                    ?: return "路径越界或工作区不可用：$rawPath"
                val text = unquote(parts.drop(4).joinToString(" "))
                runner("printf '%s' ${shellQuote(text)} > ${shellQuote(target.absolutePath)}")
            }
            "exec" -> {
                val runner = fsShell ?: return "工作区 shell 未就绪"
                val rawPath = parts.getOrNull(3) ?: return "用法：dshctl fs exec <脚本相对路径> [参数]"
                val target = workspaceFile(rawPath)
                    ?: return "路径越界或工作区不可用：$rawPath"
                // 逐个参数加引号：原先直接拼接参数会让 `;` / `$()` 在被 exec 的 shell 里执行。
                val args = parts.drop(4).joinToString(" ") { shellQuote(unquote(it)) }
                runner("sh ${shellQuote(target.absolutePath)} $args")
            }
            "list", "ls" -> {
                val runner = fsShell ?: return "工作区 shell 未就绪"
                val rawPath = parts.getOrNull(3) ?: "."
                val target = workspaceFile(rawPath)
                    ?: return "路径越界或工作区不可用：$rawPath"
                runner("ls -la ${shellQuote(target.absolutePath)}")
            }
            null, "scope", "status" -> {
                val backend = shellBackend?.invoke() ?: "unknown"
                buildString {
                    append("当前 shell 后端：$backend\n")
                    append("文件工具（read/write/glob/grep）限定在所选工作区。\n")
                    append("bash 走设备 shell：app-uid 只能访问本应用和公开目录；adb-wireless 为 uid 2000，等价于 adb shell，可访问系统文件。\n")
                    append("设备管理员（deviceAdmin）本身不授予跨应用文件读取；若要读取系统路径，请先开启开发者选项 → 无线调试，再用 dshctl wireless status 复查后端。\n")
                    append("新建/执行文件：dshctl fs write <path> <text> | dshctl fs exec <path> [args]（也可直接用 bash）。\n")
                    append("查看后端：dshctl status（返回 shellBackend 字段）。")
                }
            }
            else -> "用法：dshctl fs scope|list [path]|write <path> <text>|exec <path> [args]"
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /** 去掉分词后残留的一对引号，避免把 `"hello world"` 写成带引号的字面量。 */
    private fun unquote(value: String): String {
        if (value.length >= 2 &&
            ((value.first() == '"' && value.last() == '"') ||
                (value.first() == '\'' && value.last() == '\''))
        ) return value.substring(1, value.length - 1)
        return value
    }

    /** fs 子命令必须与 device.fs.* 使用同一条工作区边界（canonical + 分段前缀）。 */
    private fun workspaceFile(raw: String): File? {
        if (raw.contains('\u0000')) return null
        val selected = DirectoryPicker.selectedPath()?.trim()
            ?.takeIf { it.isNotBlank() && !it.startsWith("content://") }
            ?: return null
        val root = try { File(selected).canonicalFile } catch (e: Exception) { return null }
        if (!root.isDirectory) return null
        val candidate = if (raw.startsWith("/")) File(raw) else File(root, raw)
        val target = try { candidate.canonicalFile } catch (e: Exception) { return null }
        val base = root.path.trimEnd(File.separatorChar)
        val path = target.path.trimEnd(File.separatorChar)
        return if (path == base || path.startsWith(base + File.separator)) target else null
    }

    /** 通知：需要 POST_NOTIFICATIONS 权限；只做用户可见的提示，不读取他人通知内容。 */
    private fun notify(parts: List<String>): String {
        val cap = capabilities() ?: return "设备能力 provider 未就绪"
        if (!cap.status().optBoolean("notifications")) {
            return "通知权限未开启：请到 设置 → 设备权限 → 通知 开启，或 dshctl notifications request。"
        }
        val message = parts.drop(2).joinToString(" ").trim()
        if (message.isEmpty()) return "用法：dshctl notify <提示文本>"
        return try {
            val channelId = "dsh_agent_notice"
            val manager = context.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                val channel = android.app.NotificationChannel(channelId, "DSH Agent", android.app.NotificationManager.IMPORTANCE_DEFAULT)
                manager.createNotificationChannel(channel)
            }
            val notification = android.app.Notification.Builder(context, channelId)
                .setContentTitle("DeepSeek Harness")
                .setContentText(message)
                .setSmallIcon(android.R.drawable.stat_notify_chat)
                .setAutoCancel(true)
                .build()
            manager.notify(notificationIds.getAndIncrement(), notification)
            "已发送通知：$message"
        } catch (e: Exception) {
            "发送通知失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** 悬浮窗：show/hide 只改变 UI 层状态；send 仍走 session.prompt RPC，不改会话文件。 */
    private fun floatWindow(parts: List<String>): String {
        val bridge = ai.deepseek.dsh.android.bridge.FloatWindowService
        return when (parts.getOrNull(2)?.lowercase() ?: "status") {
            "status" -> bridge.status(context).toString(2)
            "permission" -> when (parts.getOrNull(3)?.lowercase()) {
                "request" -> bridge.permission(context, JSONObject().put("request", true)).toString(2)
                else -> bridge.permission(context, JSONObject()).toString(2)
            }
            "show", "start", "open" -> bridgeResult(bridge.show(context), "悬浮窗已开启")
            "hide", "close", "stop" -> bridgeResult(bridge.hide(context), "悬浮窗已关闭")
            "toggle" -> bridgeResult(bridge.toggle(context), "悬浮窗已切换")
            "expand" -> bridgeResult(bridge.setExpanded(context, true), "悬浮窗已展开")
            "collapse" -> bridgeResult(bridge.setExpanded(context, false), "悬浮窗已收起")
            "capabilities", "api" -> bridge.capabilities().toString(2)
            "events" -> {
                val since = parts.getOrNull(3)?.toLongOrNull() ?: 0L
                bridge.call(context, "events", JSONObject().put("since", since)).toString(2)
            }
            "notify", "notice" -> {
                val text = parts.drop(3).joinToString(" ").trim()
                if (text.isEmpty()) "用法：dshctl float notify <提示文本>"
                else bridgeResult(bridge.notify(context, JSONObject().put("text", text)), "提示已显示")
            }
            "clearnotice", "clearnotify" -> bridgeResult(bridge.call(context, "clearNotice", JSONObject()), "提示已清除")
            "progress" -> bridgeResult(bridge.progress(context), "")
            "send", "prompt" -> {
                val text = parts.drop(3).joinToString(" ").trim()
                if (text.isEmpty()) "用法：dshctl float send <消息文本>"
                else bridgeResult(bridge.send(context, JSONObject().put("text", text)), "已发送消息")
            }
            else -> "用法：dshctl float status|permission [request]|show|hide|toggle|expand|collapse|progress|send <文本>|notify <文本>|events [since]|capabilities"
        }
    }

    private fun bridgeResult(result: JSONObject, successPrefix: String): String {
        if (result.optBoolean("ok")) {
            return if (successPrefix.isEmpty()) result.toString(2) else "$successPrefix：$result"
        }
        val error = result.optJSONObject("error")
        return "操作失败：${error?.optString("code", "ERROR")} - ${error?.optString("message", "未知错误")}"
    }

    companion object {
        private const val PENDING_TTL_MS = 10 * 60 * 1000L
        private const val MAX_PENDING_TOKENS = 64
        private val PERMISSION_KEYS = setOf(
            "accessibility", "deviceadmin", "storage", "notifications", "camera", "microphone",
            "media", "overlay", "installunknown", "wirelessadb", "wirelesspairing", "developeroptions",
        )
        // 与原来逐命令新建的集合/正则逐字等价；只减少无意义的重复分配。
        private val SPECIAL_TOP_LEVELS = setOf("camera", "admin", "wireless")
        private val PRESET_VALUES = setOf("strict", "standard", "permissive")
        private val WHITESPACE_PATTERN = Regex("\\s+")

        /** shell 分词会小写化；这里还原 DshCtl 与 DeviceCapabilities 使用的驼峰键。 */
        private fun canonicalKey(key: String): String = when (key.lowercase()) {
            "deviceadmin" -> "deviceAdmin"
            "installunknown" -> "installUnknown"
            "wirelessadb" -> "wirelessAdb"
            "wirelesspairing" -> "wirelessPairing"
            "developeroptions" -> "developerOptions"
            else -> key.lowercase()
        }

        const val HELP = """dshctl — 设备权限命令行（AI 可直接调用）
  注意：perm preset set / perm request / admin activate / wireless pair|enable 等
        改变全局权限或策略的命令返回 pendingConfirmation 标记，必须经宿主审批确认后才会执行。
  dshctl status                          查看全部权限状态
  dshctl perm status                     权限总览
  dshctl perm request <key>              请求权限（需确认；用户确认后需用 status 复查）
  dshctl <key> status|request            任一权限键的一等 shell 命令（等价于 perm 形式）
       key: accessibility, deviceAdmin, storage, notifications, camera,
            microphone, overlay, installUnknown, wirelessAdb, developerOptions
  dshctl notify <文本>                    发送一条用户可见通知（需通知权限）
  dshctl float status|show|hide|toggle|expand|collapse|progress|send <文本>
       dshctl float permission [request]  查看/请求悬浮窗权限；show 前检查真实授权状态
       dshctl float notify <文本>|events [since]|capabilities  插件 API：提示/事件/能力
   dshctl perm preset [get|list]          只读查看权限预设 strict|standard|permissive
  dshctl perm preset set <preset>        切换预设（需确认；审批策略 + 沙箱基线，对所有会话生效）
  dshctl admin status|activate           设备管理员状态 / 拉起激活页（activate 需确认）
  dshctl wireless status|enable|pair|settings
       dshctl wireless pair（不带码）会发出通知栏配对对话框，由用户输入六位码
       dshctl wirelessPairing request 同样弹出通知栏配对对话框
  dshctl clipboard                       读取剪贴板文本
  dshctl camera status|capture           相机状态 / 调用系统相机拍照并保存到工作区
  dshctl fs scope                        查看 shell 后端与系统文件访问范围
  dshctl fs list [路径]                   列出工作区目录（shell 直读）
  dshctl fs write <相对路径> <文本>        新建/覆盖工作区文件（shell 直写）
  dshctl fs exec <脚本相对路径> [参数]     执行工作区脚本（sh）
  dshctl appdetails                      打开应用详情设置页"""
    }
}
