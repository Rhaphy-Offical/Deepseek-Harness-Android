package ai.deepseek.dsh.android.bridge

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import android.widget.Toast

/**
 * 设备管理员接收器。
 *
 * 注意：Android 不允许应用静默获得设备管理员权限，用户必须在系统设置里确认激活。
 * 这个组件提供完整的策略声明与激活回调，激活后可让 DSH 的移动端能力覆盖锁屏、
 * 相机策略等桌面端等价操作；[CapabilityManager.requestDeviceAdmin] 负责拉起确认页。
 */
class DshDeviceAdminReceiver : DeviceAdminReceiver() {

    companion object {
        private const val TAG = "DshDeviceAdmin"

        /** 最近一次系统回调的 action，便于排查激活/撤销是否真正发生。 */
        @Volatile
        var lastEvent: String? = null
            private set
    }

    override fun onReceive(context: Context, intent: Intent) {
        lastEvent = intent.action
        Log.i(TAG, "onReceive: ${intent.action}")
        super.onReceive(context, intent)
    }

    override fun onEnabled(context: Context, intent: Intent) {
        super.onEnabled(context, intent)
        Log.i(TAG, "onEnabled")
        Toast.makeText(context, "设备管理员已激活", Toast.LENGTH_SHORT).show()
    }

    override fun onDisabled(context: Context, intent: Intent) {
        super.onDisabled(context, intent)
        Log.i(TAG, "onDisabled")
        Toast.makeText(context, "设备管理员已停用", Toast.LENGTH_SHORT).show()
    }
}
