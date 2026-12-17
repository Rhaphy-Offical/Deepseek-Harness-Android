package ai.deepseek.dsh.android

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.webkit.WebView
import ai.deepseek.dsh.android.host.DirectoryPicker
import ai.deepseek.dsh.android.host.FileActions
import ai.deepseek.dsh.android.host.LocalDshHost
import ai.deepseek.dsh.android.bridge.FloatWindowService

class DshApplication : Application() {
    /** 设备内 DSH 宿主，随进程生命周期启动；WebView 访问 127.0.0.1:3080 即命中它。 */
    lateinit var localHost: LocalDshHost
        private set

    override fun onCreate() {
        super.onCreate()
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        DirectoryPicker.init(this)
        FileActions.init(this)
        localHost = LocalDshHost(this).also { it.start() }
        // 悬浮窗仅在应用处于后台时显示：前台自动隐藏，回到后台再以 Logo 态显示。
        FloatWindowService.init(this)
        bindNotifierReplyToSession()
        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityResumed(activity: Activity) = FloatWindowService.onActivityResumed()
            override fun onActivityPaused(activity: Activity) = FloatWindowService.onActivityPaused(activity)
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    override fun onTerminate() {
        if (::localHost.isInitialized) localHost.stop()
        super.onTerminate()
    }

    /**
     * 通知回复直接推给 AI。
     *
     * 以前 [ai.deepseek.dsh.android.bridge.DshNotifier.setEventSink] 从未被调用，
     * 用户在通知里回复后，AI 必须自己轮询 `notifier.pending` / `notifier.drain`
     * 才知道用户说了什么——回合已经结束，AI 不会再醒来，回复事实上是「石沉大海」。
     *
     * 现在回复事件一到就写进**当前会话**（与悬浮窗输入框同一条通道：
     * 页面自己的输入框 + 发送按钮），用户消息直接进入对话并触发新的 agent turn，
     * AI 立刻就能收到。事件同时仍留在 notifier.pending 队列里，
     * 没有可用会话时 AI 仍可轮询取回，两条路都不堵。
     */
    private fun bindNotifierReplyToSession() {
        ai.deepseek.dsh.android.bridge.DshNotifier.setEventSink { event ->
            val reply = event.optString("reply").trim()
            val action = event.optString("action").trim()
            val key = event.optString("key").trim()
            val text = if (reply.isNotEmpty()) {
                "【通知回复】$reply"
            } else {
                "【通知操作】用户点击了通知动作「$action」（通知 $key）"
            }
            val result = ai.deepseek.dsh.android.bridge.FloatWindowService.send(
                this,
                org.json.JSONObject().put("text", text),
            )
            if (!result.optBoolean("ok")) {
                // 没有可用会话时不伪造送达：事件仍在 notifier.pending 里，AI 可轮询取回。
                android.util.Log.w(
                    "DshApplication",
                    "notifier reply queued but not delivered: " +
                        (result.optJSONObject("error")?.optString("message") ?: "unknown"),
                )
            }
        }
    }
}
