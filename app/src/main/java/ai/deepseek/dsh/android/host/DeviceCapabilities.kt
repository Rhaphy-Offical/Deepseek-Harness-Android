package ai.deepseek.dsh.android.host

import ai.deepseek.dsh.android.bridge.CapabilityManager
import ai.deepseek.dsh.android.bridge.DshAccessibilityService
import android.app.NotificationManager
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import org.json.JSONObject

/**
 * 无障碍服务真实状态判定，供 DeviceCapabilities 与 UI 侧共用。
 *
 * 旧实现只判断 settings 字符串是否“包含包名”，同名子串或列名相似的应用都会误报为已开启；
 * 此外服务在 settings 里仍为 enabled、但已被系统判定 crashed/未绑定时 computer_use 依然不可用。
 * 这里按组件名精确解析，并同时要求系统总开关开启、服务实例已连接。
 */
object AccessibilityState {
    private fun component(context: Context): ComponentName =
        ComponentName(context, DshAccessibilityService::class.java)

    /** 精确解析 ENABLED_ACCESSIBILITY_SERVICES（冒号分隔的组件名），不再用 contains(packageName)。 */
    fun isEnabledInSettings(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
        val short = component(context).flattenToShortString()
        val full = component(context).flattenToString()
        return enabled.split(':').any { raw ->
            val entry = raw.trim()
            entry.equals(short, ignoreCase = true) || entry.equals(full, ignoreCase = true)
        }
    }

    /** 系统无障碍总开关；部分 OEM 会在服务 crashed 后把它置 0，但保留 enabled services 列表。 */
    fun isMasterEnabled(context: Context): Boolean =
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED) != "0"

    /** 服务实例是否真正 onServiceConnected 过（settings enabled 但服务 crashed 时为 false）。 */
    fun isConnected(): Boolean = DshAccessibilityService.isConnected()

    /** 当前是否真的可以通过 computer_use 操作屏幕。 */
    fun isUsable(context: Context): Boolean = try {
        isEnabledInSettings(context) && isMasterEnabled(context) && isConnected()
    } catch (e: Exception) {
        false
    }
}

/**
 * 设备能力最小 provider：把已申请/可申请的系统权限封装成 DSH 工具可调用的接口。
 *
 * 状态查询与 DesktopBridge 的设置面板保持同源（CapabilityManager + Settings/ContextCompat），
 * 但每一项独立保护，任何单项查询失败只返回 false，不影响其余字段。
 */
class DeviceCapabilities(
    private val context: Context,
    /** 返回 true 表示运行时权限弹窗已真正发出；false 时回退到系统设置页。 */
    private val permissionRequester: ((String) -> Boolean)? = null,
    private val host: LocalDshHost? = null,
) {
    /** {accessibility,deviceAdmin,storage,notifications,camera,microphone,overlay,installUnknown,wirelessAdb} */
    fun status(): JSONObject {
        fun safe(block: () -> Boolean): Boolean = try { block() } catch (e: Exception) { false }
        // shell 身份实测一次（30s TTL 缓存）：wirelessAdb/shellBackend/uid 同源，
        // 避免「端口还在 → 声称 uid 2000，实际 exec 已是 app-uid」的静默撒谎。
        val identity = runCatching { host?.shellIdentity() }.getOrNull()
        val actualBackend = identity?.optString("shellBackend")
            ?: (if (host != null) "app-uid" else "app-uid")
        val privileged = identity?.optBoolean("privileged") ?: false
        return JSONObject()
            .put("accessibility", safe { AccessibilityState.isUsable(context) })
            .put("deviceAdmin", safe { CapabilityManager.isDeviceAdminActive(context) })
            .put("storage", safe {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    Environment.isExternalStorageManager()
                } else {
                    granted(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            })
            .put("notifications", safe {
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .areNotificationsEnabled()
            })
            .put("camera", safe { granted(android.Manifest.permission.CAMERA) })
            .put("microphone", safe { granted(android.Manifest.permission.RECORD_AUDIO) })
            // 与 DesktopBridge.permissionStatus() 同口径：媒体库读权限（Android 13+ 三项细粒度，
            // 低版本为 READ_EXTERNAL_STORAGE）。以前 agent 侧 status 缺这个键，UI 有而工具侧没有，
            // 同一权限在三套实现里对不上号；这里补齐并以实时查询为准。
            .put("media", safe {
                if (Build.VERSION.SDK_INT >= 33) {
                    listOf(
                        android.Manifest.permission.READ_MEDIA_IMAGES,
                        android.Manifest.permission.READ_MEDIA_VIDEO,
                        android.Manifest.permission.READ_MEDIA_AUDIO,
                    ).all { granted(it) }
                } else {
                    granted(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            })
            // 内建浏览器由宿主持有的后台 WebView 实现；host 存在即表示桥与工具入口已接入。
            // 这只是能力声明，不代表某次页面加载一定成功；实际结果看 browser.* 的 ok/error。
            .put("browser", safe { host != null })
            .put("browserDom", safe { host != null })
            .put("browserScreenshot", safe { host != null })
            .put("overlay", safe { Settings.canDrawOverlays(context) })
            .put("installUnknown", safe { context.packageManager.canRequestPackageInstalls() })
            .put("wirelessAdb", privileged)
            // dshctl 把 wirelessPairing 当一等权限键；没有这个字段时 status 恒为 false。
            .put("wirelessPairing", safe { CapabilityManager.isWirelessDebuggingEnabled(context) })
            .put("shellBackend", actualBackend)
            .put("shellUid", identity?.optInt("uid", android.os.Process.myUid()) ?: android.os.Process.myUid())
            .put("shellPrivileged", privileged)
            .put("shellSelinuxContext", identity?.optString("selinuxContext", "") ?: "")
            .put("shellDegraded", identity?.optBoolean("degraded", false) ?: false)
            .put("shellDegradedReason", identity?.opt("degradedReason"))
            .put("shellDegradedCode", identity?.opt("degradedCode"))
            // F1：附实测时间与「最后一次实际执行」的 backend/uid，状态不再是没有时间戳的乐观快照。
            .put("shellMeasuredAtMs", identity?.optLong("measuredAtMs", 0L) ?: 0L)
            .put("lastExecBackend", identity?.optString("lastExecBackend", actualBackend) ?: actualBackend)
            .put("lastExecUid", identity?.optInt("lastExecUid", identity?.optInt("uid", android.os.Process.myUid()) ?: android.os.Process.myUid()) ?: android.os.Process.myUid())
            .put("lastExecAtMs", identity?.optLong("lastExecAtMs", 0L) ?: 0L)
            .put("wirelessAdbConnected", actualBackend == "adb-wireless")
            // 附加诊断字段：设置面板可直接展示「为什么不可用」，且每次调用都是实时查询。
            // D8：无障碍原本只有 accessibilityEnabled / accessibilityConnected 两个含义暧昧的字段，
            // 「系统总开关关着」和「服务没在列表里」会被混为一谈。这里拆成三个独立布尔值：
            //   accessibilityMasterSwitchOn —— 系统无障碍总开关是否打开
            //   accessibilityServiceListed  —— 本服务是否出现在已启用服务列表里
            //   accessibilityServiceConnected —— 服务实例是否真正连上（enabled 但 crashed 时为 false）
            // accessibility 仍是三者的合取，表示「现在能不能用 computer_use」。
            .put("accessibilityMasterSwitchOn", safe { AccessibilityState.isMasterEnabled(context) })
            .put("accessibilityServiceListed", safe { AccessibilityState.isEnabledInSettings(context) })
            .put("accessibilityServiceConnected", safe { AccessibilityState.isConnected() })
            // 旧键名保留，语义改为「服务在列表里」，与 accessibilityServiceListed 同源。
            .put("accessibilityEnabled", safe { AccessibilityState.isEnabledInSettings(context) })
            .put("accessibilityConnected", safe { AccessibilityState.isConnected() })
            .put("wirelessAdbEnabled", safe { CapabilityManager.isWirelessDebuggingEnabled(context) })
            .put("developerOptions", safe { CapabilityManager.isDeveloperOptionsEnabled(context) })
            .put("wirelessAdbReason", if (privileged) {
                "无线调试提权通道已建立（uid 2000，adb-wireless，已实测）"
            } else {
                try { CapabilityManager.wirelessAdbDiagnostic(context) } catch (e: Exception) { "" }
            })
    }

    /**
     * 申请权限：camera/microphone 走注入的运行时权限请求器（异步，pending=true），
     * 其余权限交给 CapabilityManager 拉起系统设置/授权页面。
     * 返回 {ok, pending, key}；失败时额外带 error{code,message} 说明「为什么没进入 pending」。
     */
    fun request(key: String): JSONObject {
        if (key == "wirelessPairing" || key == "wirelessAdb") {
            // 已配对设备只需打开开关：提权通道已建立时无需配对码，撤销通知即可。
            if (host?.hasPrivilegedChannel() == true) {
                host?.dismissWirelessPairDialog()
                return JSONObject().put("ok", true).put("pending", false).put("key", key)
            }
            // 通知栏配对入口；权限被拒时宿主会给出可见 Toast，不能谎报成功。
            val ok = host?.showWirelessPairDialog() == true
            return JSONObject().put("ok", ok).put("pending", ok).put("key", key)
                .apply {
                    if (!ok) put(
                        "error", JSONObject()
                            .put("code", "PERMISSION_REQUEST_NOT_PENDING")
                            .put("message", "未能拉起无线调试配对入口：宿主拒绝了配对请求（请确认已授予通知权限与悬浮窗权限）"),
                    )
                }
        }
        if (key == "camera" || key == "microphone" || key == "media") {
            val requester = permissionRequester
            if (requester != null) {
                val ok = try {
                    requester(key)
                } catch (e: Exception) {
                    false
                }
                if (ok) return JSONObject().put("ok", true).put("pending", true).put("key", key)
                // 没有前台 Activity 或弹窗发起失败：继续执行下面的系统设置页回退。
            }
        }
        // D15：拉起系统设置页是「把用户送到授权入口」，属于 pending（等待用户在系统里确认）；
        // 真正失败（没有前台 Activity / 系统拒绝跳转）必须带明确原因，不能只回一个裸 false。
        val (ok, reason) = try {
            CapabilityManager.requestPermissionDetailed(context, key)
        } catch (e: Exception) {
            false to "申请权限时发生异常：${e.message ?: e.javaClass.simpleName}"
        }
        return JSONObject().put("ok", ok).put("pending", ok).put("key", key)
            .apply {
                if (!ok) {
                    put(
                        "error", JSONObject()
                            .put("code", "PERMISSION_REQUEST_NOT_PENDING")
                            .put(
                                "message",
                                reason.ifBlank { "未能拉起系统授权页：没有可用的前台 Activity，或系统拒绝了跳转" },
                            ),
                    )
                }
            }
    }

    /** 读取剪贴板纯文本；无内容或读取失败返回 null。 */
    fun clipboardText(): String? = try {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = cm?.primaryClip
        if (clip == null || clip.itemCount == 0) null else clip.getItemAt(0).text?.toString()
    } catch (e: Exception) {
        null
    }

    /** 尝试建立无线调试提权通道；宿主未注入或失败返回 false。 */
    fun wirelessAdbEnable(): Boolean = try {
        host?.enableWirelessPrivileges() == true
    } catch (e: Exception) {
        false
    }

    /**
     * 带失败原因的无线调试提权结果：{ok, backend, reason}。
     * 供桥接层的 device.wirelessAdb.result 事件直接展示，避免只提示「未发现服务」。
     */
    fun wirelessAdbEnableDetailed(): JSONObject {
        val ok = try {
            host?.enableWirelessPrivileges() == true
        } catch (e: Exception) {
            false
        }
        return JSONObject()
            .put("ok", ok)
            .put("backend", try { host?.shellBackend() ?: "app-uid" } catch (e: Exception) { "app-uid" })
            .put(
                "reason",
                if (ok) "无线调试提权已就绪"
                else CapabilityManager.wirelessAdbDiagnostic(context),
            )
    }

    /** 打开本应用的系统详情设置页。 */
    fun appDetails() {
        try {
            CapabilityManager.openAppDetails(context)
        } catch (e: Exception) {
            // 设置页拉起失败不影响调用方；由用户在系统设置中手动进入。
        }
    }

    private fun granted(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
}
