package ai.deepseek.dsh.android.bridge

import ai.deepseek.dsh.android.DshApplication
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.app.RemoteInput

/**
 * 通知栏内联配对码接收器。配对码在通知栏里输入，不会跳进应用内部页面，
 * 因此系统「使用配对码配对设备」界面始终保有焦点、不会因失焦而取消配对。
 */
class WirelessPairReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val code = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_PAIR_CODE)
            ?.toString()
            ?.trim()
            ?: intent.getStringExtra(KEY_PAIR_CODE)?.trim()
            ?: return
        val app = context.applicationContext as? DshApplication
        if (code.length != 6 || code.any { it !in '0'..'9' }) {
            // 无效码不要进入几十秒的 mDNS/SPAKE2 流程，直接把原因写回同一条通知。
            app?.localHost?.showWirelessPairDialog("配对码必须是 6 位数字，请重新查看系统配对页面上的六位码")
            return
        }
        val host = app?.localHost
        if (host == null) {
            android.util.Log.w(TAG, "host unavailable for wireless pairing")
            return
        }
        val pending = goAsync()
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        try {
            host.showWirelessPairDialog("正在发现配对服务，请保持系统配对页面打开…")
            // 长时间步骤提示：mDNS 发现 + TLS 握手 + SPAKE2 通常要几十秒，避免看起来"卡住"。
            val progress = Runnable {
                if (!done.get()) host.showWirelessPairDialog("仍在配对（最长约 60 秒），请勿关闭系统配对页面…")
            }
            handler.postDelayed(progress, 10_000)
            handler.postDelayed(progress, 25_000)
            handler.postDelayed({
                if (!done.get()) host.showWirelessPairDialog(
                    "配对已超过 60 秒仍未完成，后台流程可能仍在继续；" +
                        "若长时间无结果，请重新打开系统「使用配对码配对设备」后重试",
                )
            }, 60_000)
            Thread {
                try {
                    val (ok, message) = host.pairAndEnableWireless(code)
                    done.set(true)
                    handler.removeCallbacksAndMessages(null)
                    android.util.Log.i(TAG, "pair result ok=$ok message=$message")
                    // ok=false 也可能是"配对成功但通道未就绪"，不能笼统写"配对失败"。
                    if (!ok) {
                        host.showWirelessPairDialog("配对未完成：${message.removePrefix("配对失败：")}")
                    }
                } catch (e: Exception) {
                    done.set(true)
                    handler.removeCallbacksAndMessages(null)
                    android.util.Log.w(TAG, "pair failed: ${e.message}")
                    host.showWirelessPairDialog("配对未完成：${e.message ?: e.javaClass.simpleName}")
                }
            }.start()
        } finally {
            // 不在整个配对过程中持有 goAsync：系统对 PendingResult 的滞留时间有限，
            // 而 mDNS + TLS + SPAKE2 + 通道建立可能耗时 30–70 秒。结束广播后由
            // KeepAliveService 前台服务维持进程，结果继续写回同一条通知。
            pending.finish()
        }
    }

    companion object {
        const val ACTION = "ai.deepseek.dsh.android.WIRELESS_PAIR"
        const val KEY_PAIR_CODE = "pair_code"
        private const val TAG = "WirelessPairReceiver"
    }
}
