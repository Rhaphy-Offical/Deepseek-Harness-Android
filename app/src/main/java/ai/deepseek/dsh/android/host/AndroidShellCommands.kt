package ai.deepseek.dsh.android.host

import ai.deepseek.dsh.android.bridge.DshAccessibilityService
import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.InvocationTargetException
import java.net.URI
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Android CLI 兼容层：把 `pm/am/wm/input/settings/content/dumpsys/getprop/logcat/ps/top`
 * 映射为应用 UID 可调用的 Android framework API，返回**真实结果或明确失败**。
 *
 * 设计原则：
 * 1. 只读操作尽量给出真实数据；无法读取时返回非 0 退出码和 stderr，绝不伪造成功。
 * 2. 破坏性/写操作（pm clear、settings put、wm size 修改、content 写入、logcat -c）一律
 *    拒绝或要求宿主审批令牌；[handle] 本身绝不静默写入全局状态。
 * 3. `am start|broadcast -d` 复用 MainActivity 的 WebView Intent 安全边界：javascript: URI
 *    和任意外部 http(s) URL 一律拒绝，避免把宿主页面能力暴露给外部站点。
 * 4. [handle] 返回 `null` 表示命令不属于本兼容层，调用方应继续自己的回退链；返回非 null
 *    表示命令已处理（包括拒绝和失败），调用方不得再把它交给 adb/app-uid 后端重放。
 *
 * 这里不修改 DeviceShell/DshCtl/LocalDshHost/MainActivity；接入点由宿主自行选择。
 */
class AndroidShellCommands(
    private val context: Context,
    /**
     * 用户确认后由宿主提供的 `pm clear` 执行器。未提供时 `pm clear` 一律拒绝；
     * 提供后也必须先经 [confirm] 审批令牌才会调用。宿主有责任保证回调只在
     * 真实用户确认后触发，本类不自行判定“用户已同意”。
     */
    private val clearUserData: ((String) -> Pair<Boolean, String>)? = null,
    /** 完全权限时跳过外部 http(s) URL 白名单；javascript: 永不跳过。 */
    private val fullAccess: () -> Boolean = { false },
    /**
     * 宿主审批回调：登记一次性令牌后同步询问，只有明确返回 true 才 [confirm] 执行。
     * 未注入 / 抛异常 / 拒绝一律 fail-closed（令牌作废），本类绝不自行判定用户已同意。
     */
    private val confirmationGate: ((kind: String, description: String, token: String) -> Boolean)? = null,
) {

    /** 与 DeviceShell.Result 对齐的纯文本结果；handled 恒为 true（返回 null 表示未处理）。 */
    data class ShellCommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val handled: Boolean,
    )

    private data class Pending(
        val kind: String,
        val description: String,
        val perform: () -> ShellCommandResult,
    )

    private val pending = ConcurrentHashMap<String, Pending>()
    private val resolver get() = context.contentResolver
    private val packageManager get() = context.packageManager

    /**
     * 处理一行 Android CLI 命令。
     *
     * @return null = 不是本层支持的命令（调用方继续回退链）；非 null = 已处理，
     * 其中 exitCode==0 才是成功，非 0 时原因写在 stderr。
     */
    fun handle(line: String): ShellCommandResult? {
        val tokens = tokenize(line.trim()) ?: return fail(EXIT_USAGE, "命令解析失败：引号未闭合")
        if (tokens.isEmpty()) return null
        val args = tokens.drop(1)
        // With a privileged adb-wireless backend these commands are real on the
        // device shell. Let that backend handle them instead of refusing here.
        if (DeviceShell.currentBackend() == "adb-wireless") {
            val sub = args.firstOrNull()?.lowercase()
            if (tokens[0].lowercase() == "input" && sub in setOf("tap", "swipe", "keyevent")) return null
            if (tokens[0].lowercase() == "wm" && sub in setOf("size", "density") && args.size > 1) return null
            // D8：settings 在 uid 2000 下是真实设备命令；Android API 层没有
            // WRITE_SECURE_SETTINGS 权限，只能读不能写，且写还要过审批门禁。
            // 提权通道可用时一律交给设备 shell 执行（settings get/put 都一样），
            // 否则宿主连自己的无障碍启用项都读/写不了。
            if (tokens[0].lowercase() == "settings") return null
        }
        return when (tokens[0].lowercase()) {
            "pm" -> pm(args)
            "am" -> am(args)
            "wm" -> wm(args)
            "input" -> input(args)
            "settings" -> settings(args)
            "content" -> content(args)
            "dumpsys" -> dumpsys(args)
            "getprop" -> getprop(args)
            "logcat" -> logcat(args)
            "ps", "top" -> ps(args, tokens[0].lowercase())
            else -> null
        }
    }

    /**
     * 宿主审批门禁通过后调用：真正执行 `settings put` 或 `pm clear` 的待确认操作。
     * approved=false 只取消，令牌一次性、不能重放。
     */
    fun confirm(token: String, approved: Boolean): ShellCommandResult {
        val item = pending.remove(token)
            ?: return fail(EXIT_ERROR, "确认令牌无效或已使用（禁止重放）：$token")
        if (!approved) return ok("已取消：${item.description}（未执行，未改变设备状态）")
        return try {
            item.perform()
        } catch (e: Exception) {
            fail(EXIT_ERROR, "执行失败：${e.message ?: e.javaClass.simpleName}；未确认生效")
        }
    }

    /**
     * 令牌登记后立刻走宿主审批。只有宿主明确批准才调用 [confirm] 真正执行；
     * 未接入门禁、异常或拒绝时令牌作废并返回「未执行」，绝不因为 token 出现就当作成功。
     */
    private fun gatePending(
        token: String,
        kind: String,
        description: String,
        pendingText: String,
    ): ShellCommandResult {
        val approved = confirmationGate?.let { gate ->
            try {
                gate(kind, description, token)
            } catch (_: Exception) {
                false
            }
        } ?: false
        if (approved) return confirm(token, true)
        pending.remove(token)
        return ok("$pendingText\n宿主审批未通过或不可用；未执行，令牌已作废（禁止重放）。")
    }

    // ---- 命令行解析与结果工具 ----

    /** 轻量分词：支持单/双引号与反斜杠转义；不执行 shell、不做通配符展开。 */
    private fun tokenize(line: String): List<String>? {
        val out = ArrayList<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaped = false
        var started = false
        for (ch in line) {
            if (escaped) {
                current.append(ch)
                escaped = false
                started = true
                continue
            }
            when {
                ch == '\\' && quote != '"' -> {
                    escaped = true
                    started = true
                }
                quote != null -> {
                    if (ch == quote) quote = null else current.append(ch)
                }
                ch == '\'' || ch == '"' -> {
                    quote = ch
                    started = true
                }
                ch.isWhitespace() -> {
                    if (started) {
                        out.add(current.toString())
                        current.setLength(0)
                        started = false
                    }
                }
                else -> {
                    current.append(ch)
                    started = true
                }
            }
        }
        if (escaped) current.append('\\')
        if (quote != null) return null
        if (started) out.add(current.toString())
        return out
    }

    private fun ok(text: String): ShellCommandResult =
        ShellCommandResult(EXIT_OK, text.withNewline(), "", true)

    private fun fail(code: Int, message: String): ShellCommandResult =
        ShellCommandResult(code, "", message.withNewline(), true)

    private fun denied(message: String): ShellCommandResult = fail(EXIT_DENIED, message)

    private fun unavailable(message: String): ShellCommandResult = fail(EXIT_UNAVAILABLE, message)

    private fun String.withNewline(): String = if (isEmpty() || endsWith('\n')) this else "$this\n"

    private fun String.isPackageName(): Boolean = matches(PACKAGE_NAME_PATTERN)

    // ---- pm ----

    private fun pm(args: List<String>): ShellCommandResult = when (args.firstOrNull()?.lowercase()) {
        "list" -> pmList(args.drop(1))
        "path" -> pmPath(args.drop(1))
        "dump" -> pmDump(args.drop(1))
        "clear" -> pmClear(args.drop(1))
        else -> fail(
            EXIT_USAGE,
            "用法：pm list packages [-3|-s|-f] [filter] | pm path <pkg> | pm dump <pkg> | pm clear <pkg>（需确认）",
        )
    }

    private fun pmList(args: List<String>): ShellCommandResult {
        if (args.firstOrNull()?.lowercase() != "packages") {
            return fail(EXIT_USAGE, "用法：pm list packages [-3|-s|-f] [filter]")
        }
        var thirdPartyOnly = false
        var systemOnly = false
        var showSource = false
        val rest = ArrayList<String>()
        for (arg in args.drop(1)) {
            when (arg) {
                "-3" -> thirdPartyOnly = true
                "-s" -> systemOnly = true
                "-f" -> showSource = true
                else -> rest.add(arg)
            }
        }
        if (rest.size > 1) return fail(EXIT_USAGE, "pm list packages 只接受一个过滤词")
        val filter = rest.firstOrNull().orEmpty()
        val installed = packageManager.getInstalledPackages(0)
            .filter { info ->
                val app = info.applicationInfo ?: return@filter false
                val system = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                (!thirdPartyOnly || !system) && (!systemOnly || system) &&
                    (filter.isEmpty() || info.packageName.contains(filter, ignoreCase = true))
            }
            .sortedBy { it.packageName }
        val body = installed.joinToString("\n") { info ->
            val line = "package:${info.packageName}"
            if (showSource) "$line  ${info.applicationInfo?.sourceDir.orEmpty()}" else line
        }
        return ok(body)
    }

    private fun pmPath(args: List<String>): ShellCommandResult {
        val pkg = args.firstOrNull() ?: return fail(EXIT_USAGE, "用法：pm path <pkg>")
        if (!pkg.isPackageName()) return fail(EXIT_USAGE, "包名不合法：$pkg")
        val info = try {
            packageManager.getApplicationInfo(pkg, 0)
        } catch (e: PackageManager.NameNotFoundException) {
            return fail(EXIT_ERROR, "未找到包：$pkg")
        }
        val paths = LinkedHashSet<String>()
        if (info.sourceDir.isNotBlank()) paths.add(info.sourceDir)
        info.splitSourceDirs?.forEach { if (it.isNotBlank()) paths.add(it) }
        if (paths.isEmpty()) return fail(EXIT_ERROR, "包 $pkg 没有可读的 APK 路径")
        return ok(paths.joinToString("\n") { "package:$it" })
    }

    /** 真实 PackageManager 数据的精简视图；不是 system_server 的 `pm dump` 逐字输出。 */
    private fun pmDump(args: List<String>): ShellCommandResult {
        val pkg = args.firstOrNull() ?: return fail(EXIT_USAGE, "用法：pm dump <pkg>")
        if (!pkg.isPackageName()) return fail(EXIT_USAGE, "包名不合法：$pkg")
        val info: PackageInfo = try {
            packageManager.getPackageInfo(pkg, PackageManager.GET_PERMISSIONS)
        } catch (e: PackageManager.NameNotFoundException) {
            return fail(EXIT_ERROR, "未找到包：$pkg")
        }
        val app = info.applicationInfo
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION") info.versionCode.toLong()
        }
        val out = StringBuilder()
        out.appendLine("Package [$pkg] ${info.versionName.orEmpty()} (versionCode=$versionCode)")
        if (app != null) {
            out.appendLine("  dataDir=${app.dataDir.orEmpty()}")
            out.appendLine("  sourceDir=${app.sourceDir.orEmpty()}")
            out.appendLine("  targetSdk=${app.targetSdkVersion}")
            out.appendLine("  enabled=${app.enabled}")
            out.appendLine("  system=${(app.flags and ApplicationInfo.FLAG_SYSTEM) != 0}")
            out.appendLine("  debuggable=${(app.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0}")
        }
        val perms = info.requestedPermissions.orEmpty()
        out.appendLine("  requestedPermissions=${perms.size}")
        for (perm in perms) {
            val granted = packageManager.checkPermission(perm, pkg) == PackageManager.PERMISSION_GRANTED
            out.appendLine("    $perm: ${if (granted) "granted" else "denied"}")
        }
        out.appendLine("# 精简视图：数据来自 PackageManager，非 dumpsys package 全文")
        return ok(out.toString())
    }

    /** 破坏性操作：没有宿主注入的确认执行器就拒绝；有则登记一次性令牌，等待 confirm。 */
    private fun pmClear(args: List<String>): ShellCommandResult {
        val pkg = args.firstOrNull() ?: return fail(EXIT_USAGE, "用法：pm clear <pkg>（需用户确认）")
        if (!pkg.isPackageName()) return fail(EXIT_USAGE, "包名不合法：$pkg")
        val executor = clearUserData ?: return denied(
            "pm clear $pkg 会永久删除应用数据且不可撤销；当前未提供用户确认后的执行通道，未执行。",
        )
        val token = UUID.randomUUID().toString()
        pending[token] = Pending("pm-clear", "pm clear $pkg") {
            val (success, message) = executor(pkg)
            if (success) ok("pm clear $pkg 已执行：$message（请重新检查包状态，勿假定已生效）")
            else fail(EXIT_ERROR, "pm clear $pkg 执行失败：$message")
        }
        return gatePending(
            token,
            "pm-clear",
            "pm clear $pkg",
            "status=pendingConfirmation\noperation=pm-clear\npackage=$pkg\ntoken=$token\n未删除任何数据。",
        )
    }

    // ---- am ----

    private fun am(args: List<String>): ShellCommandResult = when (args.firstOrNull()?.lowercase()) {
        "start" -> amStart(args.drop(1))
        "force-stop" -> amForceStop(args.drop(1))
        "broadcast" -> amBroadcast(args.drop(1))
        else -> fail(
            EXIT_USAGE,
            "用法：am start -n <component>|-a <action> [-d <uri>] | am force-stop <pkg> | am broadcast -a <action> [-p <pkg>] [-d <uri>]",
        )
    }

    private data class AmArgs(
        val component: String? = null,
        val action: String? = null,
        val data: String? = null,
        val targetPackage: String? = null,
        val unknown: String? = null,
    )

    private fun parseAmArgs(args: List<String>): AmArgs {
        var component: String? = null
        var action: String? = null
        var data: String? = null
        var targetPackage: String? = null
        var i = 0
        while (i < args.size) {
            val value = args.getOrNull(i + 1) ?: return AmArgs(unknown = "参数 ${args[i]} 缺少值")
            when (args[i]) {
                "-n" -> component = value
                "-a" -> action = value
                "-d" -> data = value
                "-p" -> targetPackage = value
                else -> return AmArgs(unknown = "不支持的参数：${args[i]}")
            }
            i += 2
        }
        return AmArgs(component, action, data, targetPackage, null)
    }

    /** 保留 MainActivity.isTrustedHostUrl 的安全边界：仅本机 3080 宿主页面被视为可信。 */
    private fun isTrustedHostUrl(value: String): Boolean {
        val url = runCatching { URI(value) }.getOrNull() ?: return false
        val scheme = url.scheme?.lowercase() ?: return false
        if (scheme != "http" && scheme != "https") return false
        return (url.host == "127.0.0.1" || url.host == "localhost") && url.port == 3080
    }

    /** javascript: 是 WebView 注入面，外部 http(s) 会把宿主能力带到外部站点，均拒绝。 */
    private fun validateUri(value: String?): ShellCommandResult? {
        if (value.isNullOrEmpty()) return null
        val scheme = runCatching { URI(value).scheme?.lowercase() }.getOrNull()
        if (scheme == "javascript") {
            return denied("am: 拒绝 javascript: URI（会绕过 WebView 安全边界），未发送 Intent")
        }
        // 完全权限下不再施加 URL 白名单；javascript: 属 WebView 注入面，永不短路。
        if (fullAccess()) return null
        if ((scheme == "http" || scheme == "https") && !isTrustedHostUrl(value)) {
            return denied(
                "am: 拒绝外部 http(s) URL ($value)。WebView 只允许 127.0.0.1:3080/localhost:3080 留在宿主内，未发送 Intent。",
            )
        }
        return null
    }

    private fun amStart(args: List<String>): ShellCommandResult {
        val parsed = parseAmArgs(args)
        if (parsed.unknown != null) return fail(EXIT_USAGE, "am start: ${parsed.unknown}")
        if (parsed.component == null && parsed.action == null) {
            return fail(EXIT_USAGE, "am start 需要 -n <component> 或 -a <action>")
        }
        validateUri(parsed.data)?.let { return it }
        val intent = Intent()
        if (parsed.component != null) {
            val component = ComponentName.unflattenFromString(parsed.component)
                ?: return fail(EXIT_USAGE, "am start: 组件名不合法：${parsed.component}")
            intent.component = component
        }
        if (parsed.action != null) intent.action = parsed.action
        if (parsed.data != null) intent.data = Uri.parse(parsed.data)
        if (parsed.targetPackage != null) intent.setPackage(parsed.targetPackage)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            ok("startActivity 调用成功返回：$intent（系统已接受；前台是否显示需另行复查）")
        } catch (e: Exception) {
            fail(EXIT_ERROR, "startActivity 失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** forceStopPackage 是非公开 API；反射只做真实尝试，失败如实报告，绝不宣称成功。 */
    private fun amForceStop(args: List<String>): ShellCommandResult {
        val pkg = args.firstOrNull() ?: return fail(EXIT_USAGE, "用法：am force-stop <pkg>")
        if (!pkg.isPackageName()) return fail(EXIT_USAGE, "包名不合法：$pkg")
        if (pkg == context.packageName) {
            return denied("am force-stop: 拒绝停止宿主自身进程（会中断当前会话与 WebView）")
        }
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return unavailable("am force-stop: ActivityManager 不可用，未执行")
        val method = runCatching { am.javaClass.getMethod("forceStopPackage", String::class.java) }.getOrNull()
            ?: return unavailable(
                "am force-stop $pkg: 公开 API 不提供强制停止其他应用（forceStopPackage 为隐藏 API），未执行。",
            )
        return try {
            method.invoke(am, pkg)
            ok("已调用 ActivityManager.forceStopPackage($pkg)；调用未抛异常，实际生效需复查进程列表")
        } catch (e: Exception) {
            val cause = (e as? InvocationTargetException)?.targetException ?: e
            fail(EXIT_DENIED, "am force-stop 被系统拒绝：${cause.message ?: cause.javaClass.simpleName}；未确认生效")
        }
    }

    private fun amBroadcast(args: List<String>): ShellCommandResult {
        val parsed = parseAmArgs(args)
        if (parsed.unknown != null) return fail(EXIT_USAGE, "am broadcast: ${parsed.unknown}")
        if (parsed.action == null && parsed.component == null) {
            return fail(EXIT_USAGE, "am broadcast 需要 -a <action> 或 -n <component>")
        }
        validateUri(parsed.data)?.let { return it }
        val intent = Intent()
        if (parsed.component != null) {
            intent.component = ComponentName.unflattenFromString(parsed.component)
                ?: return fail(EXIT_USAGE, "am broadcast: 组件名不合法：${parsed.component}")
        }
        if (parsed.action != null) intent.action = parsed.action
        if (parsed.data != null) intent.data = Uri.parse(parsed.data)
        if (parsed.targetPackage != null) intent.setPackage(parsed.targetPackage)
        return try {
            context.sendBroadcast(intent)
            ok("sendBroadcast 调用成功返回：$intent（接收方是否处理不可知）")
        } catch (e: Exception) {
            fail(EXIT_ERROR, "sendBroadcast 失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    // ---- wm ----

    private fun wm(args: List<String>): ShellCommandResult = when (args.firstOrNull()?.lowercase()) {
        "size" -> if (args.size == 1) wmSize() else wmWriteDenied("size")
        "density" -> if (args.size == 1) wmDensity() else wmWriteDenied("density")
        "reset" -> wmWriteDenied("reset")
        else -> fail(EXIT_USAGE, "用法：wm size | wm density（只支持查询）")
    }

    private fun wmSize(): ShellCommandResult {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return unavailable("wm size: WindowManager 不可用")
        val (width, height) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
            metrics.widthPixels to metrics.heightPixels
        }
        return ok("Physical size: ${width}x${height}\nOverride size: none")
    }

    private fun wmDensity(): ShellCommandResult {
        val dpi = context.resources.displayMetrics.densityDpi
        val density = context.resources.displayMetrics.density
        return ok("Physical density: $dpi (density=${String.format("%.2f", density)})\nOverride density: none")
    }

    private fun wmWriteDenied(what: String): ShellCommandResult = denied(
        "wm $what: 修改显示尺寸/密度需要 WRITE_SECURE_SETTINGS 或系统权限，且影响全局显示；本兼容层只提供查询。adb-wireless 提权通道也不绕过此门禁；未执行修改，显示参数未改变。",
    )

    // ---- input ----

    private fun input(args: List<String>): ShellCommandResult {
        if (!AccessibilityState.isUsable(context) || DshAccessibilityService.instance == null) {
            return unavailable(
                "input: DSH 无障碍服务未启用或未连接（computer_use 不可用）；未模拟任何输入。请先在设备权限中开启无障碍服务。",
            )
        }
        val service = DshAccessibilityService.instance
            ?: return unavailable("input: 无障碍服务实例不可用，未执行")
        return when (args.firstOrNull()?.lowercase()) {
            "text" -> {
                val text = args.drop(1).joinToString(" ")
                if (text.isEmpty()) {
                    fail(EXIT_USAGE, "用法：input text <text>（支持引号包裹空格）")
                } else if (service.inputText(text)) {
                    ok("已通过无障碍服务向当前焦点输入框写入文本（长度=${text.length}）")
                } else {
                    fail(EXIT_ERROR, "无障碍服务未找到可编辑焦点或写入失败；文本未输入")
                }
            }
            "tap" -> {
                val x = args.getOrNull(1)?.toIntOrNull()
                val y = args.getOrNull(2)?.toIntOrNull()
                if (x == null || y == null) fail(EXIT_USAGE, "用法：input tap <x> <y>")
                else {
                    val r = service.tapXY(x, y)
                    if (r.ok) ok("已通过无障碍服务坐标点击 ($x,$y)")
                    else fail(EXIT_ERROR, "input tap 失败：${r.message ?: r.code}；未点击")
                }
            }
            "swipe" -> {
                val nums = args.drop(1).mapNotNull { it.toIntOrNull() }
                if (nums.size < 4) fail(EXIT_USAGE, "用法：input swipe <x1> <y1> <x2> <y2> [duration]")
                else {
                    val duration = nums.getOrNull(4)?.toLong() ?: 300L
                    val r = service.swipeXY(nums[0], nums[1], nums[2], nums[3], duration)
                    if (r.ok) ok("已通过无障碍服务坐标滑动 (${nums[0]},${nums[1]})→(${nums[2]},${nums[3]})")
                    else fail(EXIT_ERROR, "input swipe 失败：${r.message ?: r.code}；未滑动")
                }
            }
            "keyevent" -> inputKeyevent(service, args.drop(1))
            else -> fail(EXIT_USAGE, "用法：input text <text> | input tap <x> <y> | input keyevent <code> | input swipe ...")
        }
    }

    private fun inputKeyevent(service: DshAccessibilityService, args: List<String>): ShellCommandResult {
        val code = args.firstOrNull()?.uppercase()
            ?: return fail(EXIT_USAGE, "用法：input keyevent <KEYCODE|数字>")
        val globalAction: Int? = when (code) {
            "3", "KEYCODE_HOME" -> AccessibilityService.GLOBAL_ACTION_HOME
            "4", "KEYCODE_BACK" -> AccessibilityService.GLOBAL_ACTION_BACK
            "187", "KEYCODE_APP_SWITCH", "KEYCODE_RECENT_APPS" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            "26", "KEYCODE_POWER" -> AccessibilityService.GLOBAL_ACTION_POWER_DIALOG
            else -> null
        }
        if (globalAction == null) {
            return unavailable(
                "input keyevent $code: 无障碍通道仅映射 HOME/BACK/RECENTS/POWER 全局动作；" +
                    "其余 KEYCODE 需要 InputManager 注入，当前不可用，未发送按键。",
            )
        }
        return if (service.globalAction(globalAction)) {
            ok("已通过无障碍服务执行全局动作：$code")
        } else {
            fail(EXIT_ERROR, "无障碍服务拒绝全局动作：$code；未确认生效")
        }
    }

    // ---- settings ----

    private fun settings(args: List<String>): ShellCommandResult {
        val sub = args.firstOrNull()?.lowercase()
            ?: return fail(EXIT_USAGE, "用法：settings get|put system|secure|global <key> [value]")
        val namespace = args.getOrNull(1)?.lowercase()
            ?: return fail(EXIT_USAGE, "settings 缺少命名空间 system|secure|global")
        if (namespace !in SETTINGS_NAMESPACES) {
            return fail(EXIT_USAGE, "未知 settings 命名空间：$namespace（仅支持 system|secure|global）")
        }
        val key = args.getOrNull(2) ?: return fail(EXIT_USAGE, "settings 缺少 key")
        if (key.isBlank() || key.any { it == '\n' || it == '\r' }) {
            return fail(EXIT_USAGE, "settings key 不合法")
        }
        return when (sub) {
            "get" -> {
                val value = try {
                    getSetting(namespace, key)
                } catch (e: SecurityException) {
                    return fail(EXIT_DENIED, "settings get $namespace $key 被系统拒绝：${e.message}")
                } catch (e: Exception) {
                    return fail(EXIT_ERROR, "settings get 失败：${e.message ?: e.javaClass.simpleName}")
                }
                ok(value ?: "null")
            }
            "put" -> {
                val value = args.getOrNull(3) ?: return fail(EXIT_USAGE, "settings put 缺少 value")
                if (args.size > 4) return fail(EXIT_USAGE, "settings put 只接受一个 value（含空格请用引号）")
                val token = UUID.randomUUID().toString()
                pending[token] = Pending("settings-put", "settings put $namespace $key <value hidden>") {
                    try {
                        putSetting(namespace, key, value)
                        ok("已写入 Settings.$namespace/$key（值长度=${value.length}，不回显值；请重新 get 复查）")
                    } catch (e: SecurityException) {
                        fail(EXIT_DENIED, "settings put 被系统拒绝：${e.message ?: "权限不足"}；未写入")
                    } catch (e: Exception) {
                        fail(EXIT_ERROR, "settings put 失败：${e.message ?: e.javaClass.simpleName}；未确认写入")
                    }
                }
                gatePending(
                    token,
                    "settings-put",
                    "settings put $namespace $key <value hidden>",
                    "status=pendingConfirmation\noperation=settings-put\nnamespace=$namespace\nkey=$key\ntoken=$token\n未写入任何设置。",
                )
            }
            else -> fail(EXIT_USAGE, "用法：settings get|put system|secure|global <key> [value]")
        }
    }

    private fun getSetting(namespace: String, key: String): String? = when (namespace) {
        "system" -> Settings.System.getString(resolver, key)
        "secure" -> Settings.Secure.getString(resolver, key)
        else -> Settings.Global.getString(resolver, key)
    }

    private fun putSetting(namespace: String, key: String, value: String) {
        when (namespace) {
            "system" -> Settings.System.putString(resolver, key, value)
            "secure" -> Settings.Secure.putString(resolver, key, value)
            else -> Settings.Global.putString(resolver, key, value)
        }
    }

    // ---- content（只读） ----

    private fun content(args: List<String>): ShellCommandResult {
        val sub = args.firstOrNull()?.lowercase()
            ?: return fail(EXIT_USAGE, "用法：content query --uri <content://...> [--projection a,b] [--where expr] [--sort col]")
        if (sub != "query") {
            return denied("content $sub 是写操作；本兼容层只提供 ContentResolver 只读查询，未执行。")
        }
        var uri: String? = null
        var projection: Array<String>? = null
        var where: String? = null
        var sort: String? = null
        var i = 1
        while (i < args.size) {
            val value = args.getOrNull(i + 1) ?: return fail(EXIT_USAGE, "content query: ${args[i]} 缺少值")
            when (args[i]) {
                "--uri" -> uri = value
                "--projection" -> projection = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toTypedArray()
                "--where" -> where = value
                "--sort" -> sort = value
                else -> return fail(EXIT_USAGE, "content query: 不支持的参数 ${args[i]}")
            }
            i += 2
        }
        val rawUri = uri ?: return fail(EXIT_USAGE, "content query 需要 --uri <content://...>")
        if (!rawUri.startsWith("content://", ignoreCase = true)) {
            return denied("content query: 只允许 content:// URI（收到 $rawUri），未查询。")
        }
        val parsed = try {
            Uri.parse(rawUri)
        } catch (e: Exception) {
            return fail(EXIT_USAGE, "content query: URI 解析失败：${e.message}")
        }
        val cursor = try {
            resolver.query(parsed, projection, where, null, sort)
        } catch (e: SecurityException) {
            return fail(EXIT_DENIED, "content query 被系统拒绝（Provider 权限或导出限制）：${e.message}")
        } catch (e: Exception) {
            return fail(EXIT_ERROR, "content query 失败：${e.message ?: e.javaClass.simpleName}")
        } ?: return fail(EXIT_ERROR, "ContentResolver 返回 null：Provider 不可用或 URI 不受支持")

        return cursor.use { c ->
            val columns = c.columnNames
            val out = StringBuilder(columns.joinToString("\t") { cell(it) })
            var rows = 0
            while (rows < MAX_CONTENT_ROWS && c.moveToNext()) {
                out.append('\n')
                for (i in columns.indices) {
                    if (i > 0) out.append('\t')
                    val value = try {
                        c.getString(i)
                    } catch (e: Exception) {
                        "<unreadable>"
                    }
                    out.append(cell(value.orEmpty()))
                }
                rows++
            }
            if (rows == MAX_CONTENT_ROWS && c.moveToNext()) {
                out.append("\n# 输出已截断至 $MAX_CONTENT_ROWS 行")
            }
            ok("${out}\n# 行数=$rows")
        }
    }

    /** 保持一行一条记录：转义制表符、CR/LF，避免破坏纯文本表格。 */
    private fun cell(value: String): String =
        value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').take(MAX_CONTENT_CELL)

    // ---- dumpsys / getprop / logcat（受控进程） ----

    private fun dumpsys(args: List<String>): ShellCommandResult {
        val service = args.firstOrNull() ?: return fail(EXIT_USAGE, "用法：dumpsys <service>")
        if (!service.matches(SERVICE_NAME_PATTERN)) return fail(EXIT_USAGE, "dumpsys 服务名不合法：$service")
        if (service !in ALLOWED_DUMPSYS_SERVICES) {
            return denied(
                "dumpsys $service 不在允许列表 ${ALLOWED_DUMPSYS_SERVICES.sorted()} 中；" +
                    "为避免泄露其他应用状态，本兼容层未执行。",
            )
        }
        val result = runProcess(listOf("/system/bin/dumpsys", service), timeoutMs = 8_000L, maxChars = MAX_DUMPSYS_CHARS)
        return processResult("dumpsys $service", result)
    }

    private fun getprop(args: List<String>): ShellCommandResult {
        val key = args.firstOrNull() ?: return fail(EXIT_USAGE, "用法：getprop <key>")
        if (!key.matches(SERVICE_NAME_PATTERN)) return fail(EXIT_USAGE, "属性名不合法：$key")
        val known = readKnownProperty(key)
        if (known != null) return ok(known)
        val result = runProcess(listOf("/system/bin/getprop", key), timeoutMs = 3_000L, maxChars = 8_192)
        return processResult("getprop $key", result)
    }

    /** 公开 Build API 可读取的属性，无需启动进程；未知属性走 /system/bin/getprop。 */
    private fun readKnownProperty(key: String): String? = when (key) {
        "ro.product.model" -> Build.MODEL
        "ro.product.brand" -> Build.BRAND
        "ro.product.manufacturer" -> Build.MANUFACTURER
        "ro.product.device" -> Build.DEVICE
        "ro.product.board" -> Build.BOARD
        "ro.product.name" -> Build.PRODUCT
        "ro.build.id" -> Build.ID
        "ro.build.display.id" -> Build.DISPLAY
        "ro.build.fingerprint" -> Build.FINGERPRINT
        "ro.build.type" -> Build.TYPE
        "ro.build.tags" -> Build.TAGS
        "ro.build.version.release" -> Build.VERSION.RELEASE
        "ro.build.version.sdk" -> Build.VERSION.SDK_INT.toString()
        "ro.build.version.incremental" -> Build.VERSION.INCREMENTAL
        "ro.bootloader" -> Build.BOOTLOADER
        "ro.hardware" -> Build.HARDWARE
        "ro.product.cpu.abi" -> Build.SUPPORTED_ABIS.firstOrNull()
        else -> null
    }

    private fun logcat(args: List<String>): ShellCommandResult {
        var tail = 100
        var dump = false
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "-d" -> dump = true
                "-c" -> return denied("logcat -c 会清空全局日志缓冲区；本兼容层拒绝破坏性操作，未执行。")
                "-t" -> {
                    val raw = args.getOrNull(i + 1) ?: return fail(EXIT_USAGE, "logcat -t 缺少行数")
                    tail = raw.toIntOrNull()?.coerceIn(1, MAX_LOGCAT_LINES)
                        ?: return fail(EXIT_USAGE, "logcat -t 需要整数：$raw")
                    i++
                }
                else -> return fail(EXIT_USAGE, "logcat 仅支持 -d 和 -t <N>（不支持 ${args[i]}）")
            }
            i++
        }
        if (!dump) return fail(EXIT_USAGE, "用法：logcat -d -t <N>（必须带 -d 以读取后退出）")
        val command = listOf("/system/bin/logcat", "-d", "-t", tail.toString())
        val result = runProcess(command, timeoutMs = 10_000L, maxChars = MAX_LOGCAT_CHARS)
        return processResult("logcat -d -t $tail", result)
    }

    private data class ProcessOutcome(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
        val timedOut: Boolean,
    )

    /** 不使用 shell 解析；参数按列表直接传给可执行文件，带超时和输出上限。 */
    private fun runProcess(command: List<String>, timeoutMs: Long, maxChars: Int): ProcessOutcome = try {
        val process = ProcessBuilder(command).start()
        val out = StringBuilder()
        val err = StringBuilder()
        val outThread = Thread {
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)).use { reader ->
                reader.forEachLine { if (out.length < maxChars) out.append(it).append('\n') }
            }
        }
        val errThread = Thread {
            BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).use { reader ->
                reader.forEachLine { if (err.length < maxChars) err.append(it).append('\n') }
            }
        }
        outThread.start()
        errThread.start()
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) {
            process.destroyForcibly()
            outThread.join(500)
            errThread.join(500)
            ProcessOutcome(-1, out.toString(), "timeout after ${timeoutMs}ms", true)
        } else {
            outThread.join(1_000)
            errThread.join(1_000)
            ProcessOutcome(process.exitValue(), out.toString(), err.toString(), false)
        }
    } catch (e: Exception) {
        ProcessOutcome(-1, "", e.message ?: e.javaClass.simpleName, false)
    }

    private fun processResult(label: String, result: ProcessOutcome): ShellCommandResult {
        if (result.timedOut) return fail(EXIT_ERROR, "$label: ${result.stderr}；未返回完整结果")
        if (result.exitCode != 0) {
            return fail(
                EXIT_ERROR,
                "$label: 进程退出码 ${result.exitCode}。${result.stderr.ifBlank { "无 stderr 输出" }}",
            )
        }
        return ok(result.stdout)
    }

    // ---- ps / top ----

    /**
     * Android 5+ 的 getRunningAppProcesses() 只返回调用方自己的进程信息。
     * 这里如实报告，不伪造“全量进程列表”，也不声称 CPU 占用（需要 PACKAGE_USAGE_STATS）。
     */
    private fun ps(args: List<String>, name: String): ShellCommandResult {
        if (args.isNotEmpty()) {
            return fail(EXIT_USAGE, "用法：$name（本兼容层不解析 ps/top 的额外参数）")
        }
        val processes = try {
            (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)?.runningAppProcesses
        } catch (e: Exception) {
            null
        }
        if (processes.isNullOrEmpty()) {
            return ok(
                "PID\tUID\tPROCESS\tIMPORTANCE\n# Android 5+ 限制：getRunningAppProcesses() 未返回可见进程，" +
                    "非 root 应用无法枚举其他进程；此处没有伪造列表。",
            )
        }
        val out = StringBuilder("PID\tUID\tPROCESS\tIMPORTANCE\n")
        for (p in processes.sortedBy { it.processName }) {
            out.appendLine("${p.pid}\t${p.uid}\t${p.processName}\t${p.importance}")
        }
        out.appendLine("# 来源：ActivityManager.getRunningAppProcesses()；不含 CPU 占用率")
        return ok(out.toString())
    }

    companion object {
        private const val EXIT_OK = 0
        private const val EXIT_ERROR = 1
        private const val EXIT_USAGE = 2
        private const val EXIT_DENIED = 126
        private const val EXIT_UNAVAILABLE = 127

        private const val MAX_CONTENT_ROWS = 200
        private const val MAX_CONTENT_CELL = 200
        private const val MAX_DUMPSYS_CHARS = 200_000
        private const val MAX_LOGCAT_CHARS = 200_000
        private const val MAX_LOGCAT_LINES = 1_000

        private val ALLOWED_DUMPSYS_SERVICES = setOf(
            "activity", "package", "window", "display", "input", "power", "battery", "wifi",
        )
        // 原来每次 pm/dumpsys/getprop/settings 调用都新建正则或集合；这些是进程内常量，
        // 内容/匹配语义不变，只把构造次数从“每次调用”降到“每次类加载”。
        private val PACKAGE_NAME_PATTERN = Regex("[A-Za-z0-9_.$]+")
        private val SERVICE_NAME_PATTERN = Regex("[A-Za-z0-9_.-]+")
        private val SETTINGS_NAMESPACES = setOf("system", "secure", "global")
    }
}
