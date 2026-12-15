package ai.deepseek.dsh.android.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.RemoteInput

/**
 * 通知栏气泡的动作/回复接收器。
 *
 * 接收三条来源，统一转成一条结构化事件写入 [DshNotifier]：
 * - RemoteInput 内联回复（通知里的输入框）；
 * - 普通动作按钮点击（reply = null，action = 按钮 key）；
 * - 通知正文点击（action = [DshNotifier.CONTENT_ACTION]）。
 *
 * AI 侧不需要解析 Intent：`notifier.pending` / `notifier.drain` 查询事件，
 * 或宿主把 [DshNotifier.setEventSink] 接到 `emit("notifier.event", event)`。
 *
 * 注册方式：推荐在 Manifest 静态注册（进程被杀后仍能送达）；未改 Manifest 时
 * [DshNotifier.bind] 会做进程内动态注册兜底。两者并存时由 nonce 去重，不会重复消费。
 */
class NotifyReplyReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        // 进程被 PendingIntent 拉起时 Application 未必调用过 DshNotifier.bind，这里先补齐。
        DshNotifier.bind(context)

        val key = intent.getStringExtra(EXTRA_NOTIFICATION_KEY).orEmpty()
        val id = intent.getIntExtra(EXTRA_NOTIFICATION_ID, -1)
        if (key.isEmpty() && id < 0) {
            Log.w(TAG, "drop reply: missing notification key/id")
            DshNotifier.reportPendingError("收到通知动作广播，但缺少 notification key/id，事件已丢弃")
            return
        }

        val reply = RemoteInput.getResultsFromIntent(intent)
            ?.getCharSequence(KEY_REPLY)
            ?.toString()
            ?.takeIf { it.isNotBlank() }
        // 普通动作按钮（无 RemoteInput）没有回复文本，事件依然要返回 action，供 AI 判断用户点的是什么。
        val action = intent.getStringExtra(EXTRA_ACTION_KEY)?.takeIf { it.isNotBlank() }
            ?: DshNotifier.CONTENT_ACTION
        val nonce = intent.getStringExtra(EXTRA_EVENT_NONCE).orEmpty()

        DshNotifier.recordEvent(
            key = key,
            id = id,
            action = action,
            reply = reply,
            nonce = nonce,
        ) ?: return // 重复广播（静态 + 动态 receiver 同时命中），已去重

        DshNotifier.showReplyConfirmation(key, action, reply)
    }

    companion object {
        const val ACTION = "ai.deepseek.dsh.android.NOTIFY_REPLY"

        /** RemoteInput 的结果 key：必须与 DshNotifier 里 RemoteInput.Builder 的参数一致。 */
        const val KEY_REPLY = "dsh_notify_reply"
        const val EXTRA_NOTIFICATION_KEY = "dsh_notify_key"
        const val EXTRA_NOTIFICATION_ID = "dsh_notify_id"
        const val EXTRA_ACTION_KEY = "dsh_notify_action"
        const val EXTRA_EVENT_NONCE = "dsh_notify_nonce"

        private const val TAG = "NotifyReplyReceiver"
    }
}
