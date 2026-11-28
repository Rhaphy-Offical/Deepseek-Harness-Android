package ai.deepseek.dsh.android.host.adb

/**
 * Shizuku 协议栈移植所需的最小兼容层。
 *
 * Shizuku 原本依赖 `rikka.core`（BuildUtils / unsafeLazy / logd）与
 * `androidx.core`（SharedPreferences.edit）、`androidx.lifecycle`（Observer）。
 * 本工程不引入这些库，这里提供行为等价的最小实现，
 * 以便**逐行保留**上游协议代码不被改写。
 */

import android.os.Build
import android.util.Log

/** rikka.core.util.BuildUtils 等价物。 */
object BuildUtils {
    fun atLeast29(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
}

/** rikka.core.ktx.unsafeLazy 等价物：延迟初始化且线程安全。 */
public inline fun <T> unsafeLazy(crossinline initializer: () -> T): Lazy<T> =
    lazy(LazyThreadSafetyMode.SYNCHRONIZED) { initializer() }

/** rikka.core.ktx.logd 等价物。 */
fun Any.logd(message: String) {
    Log.d(this.javaClass.simpleName, message)
}

/** androidx.core.content.edit 等价物。 */
inline fun android.content.SharedPreferences.edit(
    crossinline block: android.content.SharedPreferences.Editor.() -> Unit,
) {
    val editor = edit()
    editor.block()
    editor.apply()
}
