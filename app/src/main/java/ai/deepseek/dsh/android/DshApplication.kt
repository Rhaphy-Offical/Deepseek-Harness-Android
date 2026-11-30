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
}
