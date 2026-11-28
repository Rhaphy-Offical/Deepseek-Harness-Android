package ai.deepseek.dsh.android.bridge

import ai.deepseek.dsh.android.DshApplication
import android.app.Activity
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Shizuku 风格的无线调试配对对话框：由通知栏点击拉起。
 * 六位码来自系统「开发者选项 → 无线调试 → 使用配对码配对设备」，
 * 用户输入后由宿主完成 mDNS 配对并建立 adb shell（uid 2000）通道。
 */
class WirelessPairActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setTitle("DSH 无线调试配对")
        setFinishOnTouchOutside(false)

        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            layoutParams = ViewGroup.LayoutParams(
                (360 * density).toInt(), ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        val host = (application as DshApplication).localHost
        val hintText = TextView(this).apply {
            text = "当前后端：${host.shellBackend()}\n" +
                "请先在系统「开发者选项 → 无线调试」里打开开关，并点开「使用配对码配对设备」，" +
                "然后把屏幕上显示的六位码填到下面。"
            textSize = 14f
            setPadding(0, 0, 0, (16 * density).toInt())
        }

        val input = EditText(this).apply {
            hint = "六位配对码"
            inputType = InputType.TYPE_CLASS_NUMBER
            filters = arrayOf(InputFilter.LengthFilter(6))
            isSingleLine = true
            gravity = Gravity.CENTER_HORIZONTAL
            textSize = 20f
        }

        val result = TextView(this).apply {
            text = ""
            textSize = 14f
            setPadding(0, (14 * density).toInt(), 0, 0)
        }

        val button = Button(this).apply { text = "配对并启用提权" }
        button.setOnClickListener {
            val code = input.text.toString().trim()
            if (code.length != 6 || code.any { it !in '0'..'9' }) {
                result.text = "请输入 6 位数字配对码。"
                return@setOnClickListener
            }
            button.isEnabled = false
            result.text = "正在配对，最长约 60 秒（含通道建立）…"
            Thread {
                val (ok, message) = host.pairAndEnableWireless(code)
                runOnUiThread {
                    // Activity 可能在配对期间被系统回收或用户关闭；此时不要更新已销毁的视图，
                    // 把结果写回通知栏，用户仍能看到成功/失败原因。
                    if (isFinishing || isDestroyed) {
                        host.showWirelessPairDialog(if (ok) message else "配对未完成：${message.removePrefix("配对失败：")}")
                    } else {
                        result.text = if (ok) message else "配对未完成：${message.removePrefix("配对失败：")}"
                        button.isEnabled = true
                        if (ok) {
                            result.text = "$message\n当前后端：${host.shellBackend()}"
                            // 提权成功后对话框自动消失，不需要用户再点关闭。
                            result.postDelayed({
                                if (!isFinishing && !isDestroyed) finish()
                            }, 1200)
                        }
                    }
                }
            }.start()
        }

        val close = Button(this).apply { text = "关闭" }
        close.setOnClickListener { finish() }

        root.addView(hintText)
        root.addView(input)
        root.addView(button)
        root.addView(result)
        root.addView(close)
        setContentView(root)
    }
}
