package ai.deepseek.dsh.android.bridge

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ai.deepseek.dsh.android.BuildConfig
import ai.deepseek.dsh.android.R
import ai.deepseek.dsh.android.host.AccessibilityState
import org.json.JSONObject

/**
 * 本地 DSH 宿主的保活前台服务。
 *
 * 机制（三层，按可靠性从高到低）：
 *  1. 前台服务 + ongoing 通知：提升进程优先级，使系统尽量不回收。
 *  2. START_STICKY：进程被回收后由系统在资源允许时重建服务。
 *  3. AlarmManager 看门狗 / onTaskRemoved 重启替补：服务或进程消失后，
 *     由系统闹钟重新拉起本服务；闹钟随进程死亡仍存在（除非被用户强制停止）。
 *
 * 明确保持不了的事：不能对抗用户「强制停止」、系统级清理、Doze 极端策略或 OEM 自启限制；
 * 不声明任何「永生」能力。详见 _tools/android-core/REPORT.md。
 */
class KeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        Log.i(TAG, "onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: "(sticky restart)"
        noteStart(action)
        promoteToForeground()
        scheduleWatchdog()
        Log.i(TAG, "onStartCommand action=$action startId=$startId")
        if (action == ACTION_WATCHDOG) {
            // 看门狗只保证本服务被拉起；无障碍服务由 system_server 绑定，闹钟无法替它重绑。
            // 每次看门狗打印一次 a11y 诊断，便于从 logcat 直接判断"进程活着但 a11y 掉线"。
            val hint = runCatching {
                DshAccessibilityService.diagnosticsJsonStatic().optString("recommendation")
            }.getOrDefault("diagnostics unavailable")
            Log.i(TAG, "watchdog a11y: $hint")
            notifyIfA11yDropped()
        }
        return START_STICKY
    }

    /**
     * 用户从「最近任务」划掉应用时调用。此时进程尚未死亡，
     * 先尝试直接重启服务，再安排一个短延时闹钟作为兜底（直接启动失败时仍能恢复）。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "onTaskRemoved: scheduling restart")
        noteTaskRemoved()
        try {
            ContextCompat.startForegroundService(this, serviceIntent(ACTION_RESTART))
        } catch (e: Exception) {
            lastFgsError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "direct restart failed: ${e.message}")
        }
        // 1 秒兜底可能被 Doze/OEM 合并或延后；再排一个 5 秒替补。
        // onStartCommand 本身是幂等的（重复 startForeground + 重排同一个 repeating 闹钟），
        // 两个闹钟都命中也只是多一次 onStartCommand，不会叠加闹钟。
        scheduleRestart(delayMs = RESTART_DELAY_MS)
        scheduleRestart(delayMs = RESTART_FALLBACK_DELAY_MS, requestCode = REQUEST_RESTART_FALLBACK)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // 不在这里取消闹钟：服务被销毁后仍需看门狗把它拉回来。
        running = false
        Log.i(TAG, "onDestroy")
        super.onDestroy()
    }

    /**
     * a11y 在系统设置里仍是开启态但绑定已断（重开无线调试 / 进程被杀后 system_server
     * 迟迟不重绑）时，发一条可点击直达无障碍设置的提醒。重绑只能由用户重新开关触发，
     * 这里的机制是把「静默掉线」变成「10 分钟内必有一次可见提醒」。
     *
     * D8 补充：还有一种更隐蔽的掉线 —— 服务被系统从 `enabled_accessibility_services`
     * 里**摘掉**（此时 enabled=false，而不是 enabled=true 且未连接）。旧逻辑
     * `if (!enabled || connected) return` 把这种情况直接跳过了，用户既收不到提醒，
     * 状态里也只看到「未开启」，完全看不出是「被系统摘掉」造成的。这里分开处理：
     *  - 已连接 → 无事；
     *  - 仍标记为开启但未连接 → 原有提醒（提示去重新开启）；
     *  - 已被系统摘掉（曾连接过，现在不在启用列表里）→ 另一条提醒，文案直说
     *    「已被系统关闭」并给出开启入口，而不是含糊的「已断开」。
     */
    private fun notifyIfA11yDropped() {
        val enabled = runCatching { AccessibilityState.isEnabledInSettings(this) }.getOrDefault(false)
        val connected = runCatching { AccessibilityState.isConnected() }.getOrDefault(true)
        if (connected) return
        val wasEverConnected = runCatching { DshAccessibilityService.wasEverConnected(this) }.getOrDefault(false)
        if (!enabled && !wasEverConnected) return
        val removedBySystem = !enabled && wasEverConnected
        val prefs = getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(PREF_A11Y_NOTIFY_AT, 0L) < A11Y_NOTIFY_INTERVAL_MS) return
        try {
            prefs.edit().putLong(PREF_A11Y_NOTIFY_AT, now).apply()
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_A11Y_ID,
                    "无障碍连接提醒",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = "DSH 无障碍能力掉线时提醒重新开启" }
                manager.createNotificationChannel(channel)
            }
            val openSettings = PendingIntent.getActivity(
                this,
                REQUEST_A11Y_SETTINGS,
                Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            manager.notify(
                NOTIFICATION_ID_A11Y,
                NotificationCompat.Builder(this, CHANNEL_A11Y_ID)
                    .setSmallIcon(android.R.drawable.stat_notify_error)
                    .setContentTitle(
                        if (removedBySystem) "DSH 无障碍服务已被系统关闭" else "DSH 无障碍服务已断开",
                    )
                    .setContentText(
                        if (removedBySystem) {
                            "系统已把 DSH 无障碍服务从启用列表中移除，点击重新开启后点按/输入等屏幕操作能力恢复"
                        } else {
                            "点击重新开启后，点按/输入等屏幕操作能力恢复"
                        },
                    )
                    .setAutoCancel(true)
                    .setContentIntent(openSettings)
                    .build(),
            )
            Log.w(TAG, "a11y dropped: removedBySystem=$removedBySystem enabled=$enabled")
        } catch (e: Exception) {
            Log.w(TAG, "a11y reminder failed: ${e.message}")
        }
    }

    private fun promoteToForeground() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            val typed = runCatching {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            }.onFailure {
                lastFgsError = it.message ?: it.javaClass.simpleName
                Log.w(TAG, "startForeground(specialUse) failed: ${it.message}")
            }.isSuccess
            if (!typed) {
                // 某些 ROM 对 specialUse 类型的校验更严格；降级调用仍比服务直接崩溃好。
                @Suppress("DEPRECATION")
                runCatching { startForeground(NOTIFICATION_ID, notification) }
                    .onFailure { lastFgsError = "fallback: ${it.message ?: it.javaClass.simpleName}" }
            }
        } else {
            @Suppress("DEPRECATION")
            runCatching { startForeground(NOTIFICATION_ID, notification) }
                .onFailure { lastFgsError = it.message ?: it.javaClass.simpleName }
        }
    }

    private fun buildNotification(): Notification {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "DSH Bridge",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "DSH 本地桥保持运行，供设备内 agent 调用真实设备能力"
                    setSound(null, null)
                    enableVibration(false)
                    setShowBadge(false)
                }
                manager.createNotificationChannel(channel)
            }
        }

        // 通知被划掉时再次拉起服务：ongoing 标志在多数 ROM 上已阻止滑动，
        // deleteIntent 是额外兜底，不保证在所有 ROM 上生效。
        val deleteIntent = servicePendingIntent(this, ACTION_RESTART, REQUEST_NOTIFICATION_DELETE)
        val contentIntent = launchIntent()?.let { intent ->
            PendingIntent.getActivity(
                this,
                REQUEST_OPEN_APP,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("DSH 设备桥运行中")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setAutoCancel(false)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setDeleteIntent(deleteIntent)
            .apply { if (contentIntent != null) setContentIntent(contentIntent) }
            .build()
    }

    private fun launchIntent(): Intent? = try {
        packageManager.getLaunchIntentForPackage(packageName)
    } catch (e: Exception) {
        Log.w(TAG, "launch intent unavailable: ${e.message}")
        null
    }

    /** 周期性看门狗：即使服务被静默杀死，闹钟仍会重新拉起它。 */
    private fun scheduleWatchdog() {
        val alarm = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: run {
            Log.w(TAG, "AlarmManager unavailable")
            return
        }
        try {
            // 首次触发必须在 60 秒后。若传 elapsedRealtime()（=现在），闹钟会立即触发 →
            // onStartCommand → 再次注册"立即触发"的闹钟 → 无限快速重启循环（耗电且刷屏）。
            val now = SystemClock.elapsedRealtime()
            alarm.setInexactRepeating(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                now + WATCHDOG_INTERVAL_MS,
                WATCHDOG_INTERVAL_MS,
                servicePendingIntent(this, ACTION_WATCHDOG, REQUEST_WATCHDOG),
            )
            watchdogScheduledCount++
            lastWatchdogScheduleAtMs = System.currentTimeMillis()
            nextWatchdogDueAtMs = lastWatchdogScheduleAtMs + WATCHDOG_INTERVAL_MS
        } catch (e: Exception) {
            Log.w(TAG, "scheduleWatchdog failed: ${e.message}")
        }
    }

    /** 任务被移除后的短延时重启；setExactAndAllowWhileIdle 不需要精确闹钟权限。 */
    private fun scheduleRestart(delayMs: Long, requestCode: Int = REQUEST_RESTART) {
        val alarm = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: run {
            Log.w(TAG, "AlarmManager unavailable")
            return
        }
        try {
            alarm.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + delayMs,
                servicePendingIntent(this, ACTION_RESTART, requestCode),
            )
            restartScheduledCount++
            lastRestartScheduledAtMs = System.currentTimeMillis()
        } catch (e: Exception) {
            lastFgsError = e.message ?: e.javaClass.simpleName
            Log.w(TAG, "scheduleRestart failed: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "DshKeepAlive"
        private const val CHANNEL_ID = "dsh_keep_alive"
        private const val CHANNEL_A11Y_ID = "dsh_a11y_watchdog"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_ID_A11Y = 1010
        private const val PREF_A11Y_NOTIFY_AT = "a11y_notify_last_at"
        private const val A11Y_NOTIFY_INTERVAL_MS = 10 * 60_000L
        private const val REQUEST_A11Y_SETTINGS = 2006
        private const val ACTION_WATCHDOG = "ai.deepseek.dsh.android.keepalive.WATCHDOG"
        private const val ACTION_RESTART = "ai.deepseek.dsh.android.keepalive.RESTART"
        private const val REQUEST_WATCHDOG = 2002
        private const val REQUEST_RESTART = 2001
        private const val REQUEST_OPEN_APP = 2003
        private const val REQUEST_NOTIFICATION_DELETE = 2004
        private const val REQUEST_RESTART_FALLBACK = 2005
        private const val RESTART_DELAY_MS = 1_000L
        private const val RESTART_FALLBACK_DELAY_MS = 5_000L
        private const val WATCHDOG_INTERVAL_MS = 60_000L

        // 保活自身的可诊断状态（进程内存级；进程被杀后重新计数）。
        @Volatile
        private var running: Boolean = false

        @Volatile
        private var startCount: Int = 0

        @Volatile
        private var lastStartAction: String = "none"

        @Volatile
        private var lastStartAtMs: Long = 0L

        @Volatile
        private var taskRemovedCount: Int = 0

        @Volatile
        private var lastTaskRemovedAtMs: Long = 0L

        @Volatile
        private var watchdogScheduledCount: Int = 0

        @Volatile
        private var lastWatchdogScheduleAtMs: Long = 0L

        @Volatile
        private var nextWatchdogDueAtMs: Long = 0L

        @Volatile
        private var restartScheduledCount: Int = 0

        @Volatile
        private var lastRestartScheduledAtMs: Long = 0L

        @Volatile
        private var lastFgsError: String? = null

        private fun noteStart(action: String) {
            startCount++
            lastStartAction = action
            lastStartAtMs = System.currentTimeMillis()
        }

        private fun noteTaskRemoved() {
            taskRemovedCount++
            lastTaskRemovedAtMs = System.currentTimeMillis()
        }

        /** 供 AI/诊断脚本读取：保活是否在跑、闹钟是否被排、划掉任务是否触发过。 */
        fun diagnosticsJson(): JSONObject = JSONObject()
            .put("running", running)
            .put("startCount", startCount)
            .put("lastStartAction", lastStartAction)
            .put("lastStartAtMs", lastStartAtMs)
            .put("taskRemovedCount", taskRemovedCount)
            .put("lastTaskRemovedAtMs", lastTaskRemovedAtMs)
            .put("watchdogScheduledCount", watchdogScheduledCount)
            .put("lastWatchdogScheduleAtMs", lastWatchdogScheduleAtMs)
            .put("nextWatchdogDueAtMs", nextWatchdogDueAtMs)
            .put("watchdogIntervalMs", WATCHDOG_INTERVAL_MS)
            .put("restartScheduledCount", restartScheduledCount)
            .put("lastRestartScheduledAtMs", lastRestartScheduledAtMs)
            .put("lastForegroundStartError", lastFgsError ?: JSONObject.NULL)
            .put("a11y", runCatching {
                DshAccessibilityService.diagnosticsJsonStatic()
            }.getOrDefault(JSONObject().put("error", "unavailable")))

        // 显式组件更可靠：隐式 action 可能被其他应用或 OEM 拦截。
        private fun serviceIntent(action: String): Intent =
            Intent().setClassName(BuildConfig.APPLICATION_ID, KeepAliveService::class.java.name)
                .setAction(action)

        private fun servicePendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
            val intent = serviceIntent(action)
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                PendingIntent.getForegroundService(
                    context,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            } else {
                PendingIntent.getService(
                    context,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
            }
        }

        /** 供 MainActivity 或 receiver 调用；从后台拉起需使用 startForegroundService。 */
        fun start(context: Context) {
            ContextCompat.startForegroundService(context, serviceIntent(ACTION_WATCHDOG))
        }

        /** 用户主动关闭保活时调用：取消闹钟后再停止服务。强制停止后的系统行为不受本方法控制。 */
        fun stop(context: Context) {
            val alarm = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            listOf(REQUEST_WATCHDOG, REQUEST_RESTART, REQUEST_RESTART_FALLBACK).forEach { requestCode ->
                alarm?.cancel(
                    PendingIntent.getForegroundService(
                        context,
                        requestCode,
                        serviceIntent(if (requestCode == REQUEST_WATCHDOG) ACTION_WATCHDOG else ACTION_RESTART),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
            }
            context.stopService(serviceIntent(ACTION_WATCHDOG))
        }
    }
}
