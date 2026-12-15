package ai.deepseek.dsh.android.bridge

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import java.lang.ref.WeakReference

object CapabilityManager {

    /**
     * 最近前台 Activity 的弱引用。设备管理员激活页（Settings 的 DeviceAdminAdd）
     * 明确拒绝带 FLAG_ACTIVITY_NEW_TASK 的 intent，因此必须用 Activity 上下文发起。
     * 未绑定时走 [DeviceAdminLauncherActivity] 透明代理，避免调用方持有 Application context。
     */
    private var activityRef: WeakReference<Activity>? = null

    fun bindActivity(activity: Activity) {
        activityRef = WeakReference(activity)
    }

    private fun usableActivity(context: Context): Activity? {
        (context as? Activity)?.let { return it }
        return activityRef?.get()?.takeIf { !it.isFinishing && !it.isDestroyed }
    }

    /**
     * 在浏览器打开登录授权页。返回可直接展示的中文错误；null 表示已成功发起 intent。
     *
     * - 优先用已绑定的前台 Activity（[bindActivity]）发起，规避 MIUI / Android 10+ 的后台启动限制；
     *   未绑定时退回 Application context + FLAG_ACTIVITY_NEW_TASK。
     * - 显式加 CATEGORY_BROWSABLE：部分 ROM 的 VIEW 解析依赖该 category。
     * - 不把 resolveActivity() 当硬门禁：targetSdk 35 且 Manifest 未声明 <queries> 时，
     *   第三方浏览器对查询不可见，但 startActivity 仍可成功；真正的失败以 startActivity 抛异常为准。
     * - 默认浏览器已选时直接打开；无默认或多候选时回退 chooser，让用户自己选浏览器。
     */
    fun openBrowser(context: Context, url: String): String? {
        val uri = try {
            Uri.parse(url).takeIf { it.scheme.equals("http", true) || it.scheme.equals("https", true) }
                ?: return "登录地址无效，请稍后重试"
        } catch (_: Exception) {
            return "登录地址无效，请稍后重试"
        }
        val view = Intent(Intent.ACTION_VIEW, uri)
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = usableActivity(context)
        val attempts = listOf(
            view,
            Intent.createChooser(view, "选择浏览器完成登录").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        var lastFailure: Exception? = null
        // MIUI/Android 10+ 会拦截后台线程发起的 Activity 启动。必须在主线程 startActivity。
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            val done = java.util.concurrent.CountDownLatch(1)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                try {
                    for (intent in attempts) {
                        try {
                            if (intent === view && activity != null) activity.startActivity(intent)
                            else context.startActivity(intent)
                            lastFailure = null
                            break
                        } catch (e: Exception) {
                            lastFailure = e
                        }
                    }
                } finally {
                    done.countDown()
                }
            }
            done.await(5, java.util.concurrent.TimeUnit.SECONDS)
            if (lastFailure == null) return null
        } else {
            for (intent in attempts) {
                try {
                    if (intent === view && activity != null) activity.startActivity(intent)
                    else context.startActivity(intent)
                    return null
                } catch (e: Exception) {
                    lastFailure = e
                }
            }
        }
        // 最后兜底：把授权链接复制到剪贴板。后台 clipboard 写入可能被系统拒绝，失败时只省略该提示。
        val copied = try {
            val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            if (manager != null) {
                manager.setPrimaryClip(ClipData.newPlainText("dsh-login", url))
                true
            } else false
        } catch (_: Exception) {
            false
        }
        return "无法自动打开系统浏览器（${lastFailure?.javaClass?.simpleName ?: "未找到可用浏览器"}）。" +
            "请安装或启用浏览器，并到「设置 → 应用 → 默认应用 → 浏览器」指定默认浏览器后重试。" +
            if (copied) "登录链接已复制到剪贴板，可粘贴到浏览器地址栏手动完成登录。" else ""
    }

    fun openAccessibilitySettings(context: Context) {
        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /**
     * 拉起设备管理员激活确认页。
     *
     * Android 强制要求用户手动确认，代码无法静默提权。注意：系统 Settings 的
     * DeviceAdminAdd 会检查 intent 是否带 FLAG_ACTIVITY_NEW_TASK，带该 flag 时
     * 直接 `finish()`（logcat: "Cannot start ADD_DEVICE_ADMIN as a new task"），
     * 所以这里绝不能加 NEW_TASK。没有 Activity 上下文时通过透明代理 Activity 发起。
     */
    fun requestDeviceAdmin(context: Context) {
        val activity = usableActivity(context)
        if (activity == null) {
            val proxy = Intent(context, DeviceAdminLauncherActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(proxy)
            return
        }
        val component = ComponentName(activity, DshDeviceAdminReceiver::class.java)
        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
            putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, component)
            putExtra(
                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                "DSH 移动端需要设备管理员权限来提供锁屏与设备策略能力。",
            )
            // 不要 addFlags(FLAG_ACTIVITY_NEW_TASK)，否则系统会立刻关闭激活页。
        }
        activity.startActivity(intent)
    }

    /** 已激活时打开系统设备管理器列表，供用户查看/撤销。 */
    fun openDeviceAdminSettings(context: Context) {
        if (isDeviceAdminActive(context)) {
            context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            requestDeviceAdmin(context)
        }
    }

    fun isDeviceAdminActive(context: Context): Boolean {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        return dpm.isAdminActive(ComponentName(context, DshDeviceAdminReceiver::class.java))
    }

    /** 开发者选项是否已打开（adb_wifi_enabled 的前置条件）。 */
    fun isDeveloperOptionsEnabled(context: Context): Boolean = globalInt(context, "development_settings_enabled") == 1

    /** 系统「无线调试」开关状态：Android 11+ 使用 adb_wifi_enabled，部分厂商用 adb_wireless_enabled。 */
    fun isWirelessDebuggingEnabled(context: Context): Boolean =
        globalInt(context, "adb_wifi_enabled") == 1 || globalInt(context, "adb_wireless_enabled") == 1

    /**
     * 无线调试提权失败时给出可操作的原因，供 UI 直接展示。
     * 注意：即使开关已打开，首次连接仍需在设备上确认「允许 USB 调试」（或先用配对码配对）。
     */
    fun wirelessAdbDiagnostic(context: Context): String = when {
        !isDeveloperOptionsEnabled(context) ->
            "开发者选项未开启：请先到「设置 → 关于手机」连续点按版本号 7 次。"
        !isWirelessDebuggingEnabled(context) ->
            "无线调试未开启：请到「开发者选项 → 无线调试」打开开关。"
        else ->
            "无线调试已开启，但通道建立失败：未发现本机 _adb-tls-connect._tcp 服务，" +
                "或本应用公钥尚未被 adbd 信任。首次使用必须完成配对码流程（SPAKE2）；" +
                "系统设置里的「使用配对码配对设备」配对的是电脑 key，不能授权本应用 key。"
    }

    private fun globalInt(context: Context, key: String): Int = try {
        Settings.Global.getInt(context.contentResolver, key, 0)
    } catch (e: Exception) {
        0
    }

    /** 打开开发者选项（无线调试入口）；某些 OEM  ROM 不处理该 action，回退到系统设置首页。 */
    fun openWirelessDebuggingSettings(context: Context): Boolean {
        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val target = intent.resolveActivity(context.packageManager)
        return try {
            if (target != null) {
                context.startActivity(intent)
            } else {
                context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            true
        } catch (e: Exception) {
            Log.w("CapabilityManager", "openWirelessDebuggingSettings failed: ${e.message}")
            false
        }
    }

    /**
     * 打开「开发者选项 → 无线调试 → 使用配对码配对设备」入口。
     *
     * AOSP Settings 没有公开的「配对码」action，Shizuku 的做法是带
     * `:settings:fragment_args_key = toggle_adb_wireless` 直达无线调试开关，
     * 再由用户点击「使用配对码配对设备」。OEM ROM 可能忽略 extra 或整个 action，
     * 因此依次回退到开发者选项首页、设置首页。
     *
     * 注意：该入口只能让系统 adbd 与「电脑上 adb」配对，配对结果写入电脑 key；
     * 应用自身的 RSA 公钥仍需走 SPAKE2 配对流程才会被 adbd 信任。
     */
    fun openWirelessPairing(context: Context): Boolean {
        val candidates = listOf(
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            },
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (intent in candidates) {
            try {
                if (intent.resolveActivity(context.packageManager) == null) continue
                context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (e: Exception) {
                Log.w("CapabilityManager", "openWirelessPairing failed: ${e.message}")
            }
        }
        return false
    }

    /** 打开悬浮窗授权列表；package: URI 是 Android 10+ 的官方格式。 */
    fun openOverlaySettings(context: Context): Boolean = try {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        true
    } catch (e: Exception) {
        Log.w("CapabilityManager", "openOverlaySettings failed: ${e.message}")
        false
    }

    /** 按权限项拉起对应的系统设置/授权入口。运行时权限由 MainActivity 负责弹窗。 */
    fun requestPermission(context: Context, which: String): Boolean =
        requestPermissionDetailed(context, which).first

    /**
     * D15：与 [requestPermission] 同行为，但带回失败原因。
     *
     * 旧实现只 `startActivity` 就返回 true，从不确认设置页是否真的被拉起；
     * 失败时上层只能拿到一个没有原因的 false，AI 无法判断是「没有前台 Activity」
     * 还是「系统拒绝跳转」。这里把异常原文带出来，由调用层放进 error.message。
     */
    fun requestPermissionDetailed(context: Context, which: String): Pair<Boolean, String> {
        val intent = when (which) {
            "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            "deviceAdmin" -> return try {
                requestDeviceAdmin(context)
                true to ""
            } catch (e: Exception) {
                Log.w("CapabilityManager", "requestDeviceAdmin failed: ${e.message}")
                false to "拉起设备管理员授权页失败：${e.message ?: e.javaClass.simpleName}"
            }
            "storage" -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:${context.packageName}"))
            } else Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            "notifications" -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            }
            "overlay" -> return openOverlaySettings(context).let {
                it to if (it) "" else "拉起悬浮窗权限设置页失败：系统未允许本应用跳转设置页"
            }
            "installUnknown" -> Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            "wirelessAdb" -> return openWirelessDebuggingSettings(context).let {
                it to if (it) "" else "拉起无线调试设置页失败：系统未允许本应用跳转设置页"
            }
            "wirelessPairing" -> return openWirelessPairing(context).let {
                it to if (it) "" else "拉起无线调试配对页失败：系统未允许本应用跳转设置页"
            }
            "camera", "microphone", "runtime" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        }
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true to ""
        } catch (e: Exception) {
            Log.w("CapabilityManager", "requestPermission($which) failed: ${e.message}")
            false to "拉起系统授权页失败（$which）：${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun openAppDetails(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }
}

/**
 * 透明代理 Activity：仅用于从 Application/Service 上下文拉起设备管理员激活页。
 * 自己不带 NEW_TASK 启动 DeviceAdminAdd，系统才不会立刻关闭激活页。
 */
class DeviceAdminLauncherActivity : Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            CapabilityManager.requestDeviceAdmin(this)
        } catch (e: Exception) {
            Log.w("CapabilityManager", "launch device admin failed: ${e.message}")
        }
        finish()
    }
}
