package ai.deepseek.dsh.android.host

import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * run_code 的脚本运行时：复用 WebView 内置的 JavaScript 引擎，无需下载任何依赖。
 *
 * 页面侧需提供 `window.__DSH_RUN_CODE__(code) => Promise<string>`；
 * Kotlin 侧注入 Evaluator（由 WebView.evaluateJavascript 实现），这里做同步桥接。
 */
class JsRuntime {

    fun interface Evaluator {
        fun evaluate(expression: String, callback: (String?) -> Unit)
    }

    @Volatile
    private var evaluator: Evaluator? = null

    fun setEvaluator(evaluator: Evaluator?) {
        this.evaluator = evaluator
    }

    fun available(): Boolean = evaluator != null

    /** 同步执行一段 JS/TS 代码，返回序列化结果字符串（JSON）。 */
    fun run(code: String, timeoutMs: Long = 15_000): String {
        val ev = evaluator ?: return "JS 运行时未连接（WebView 未就绪）"
        val latch = CountDownLatch(1)
        val result = AtomicReference<String?>(null)
        val expression = "window.__DSH_RUN_CODE__(${JSONObject.quote(code)})"
        try {
            ev.evaluate(expression) { value ->
                result.set(value)
                latch.countDown()
            }
        } catch (e: Exception) {
            return "JS 执行器异常：${e.message}"
        }
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return "JS 执行超时（${timeoutMs}ms）"
        return result.get()?.trim()?.take(200_000) ?: "JS 执行无返回值"
    }
}
