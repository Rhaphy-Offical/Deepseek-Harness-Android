package ai.deepseek.dsh.android.host

import org.json.JSONObject

/**
 * DSHA 设备端真正的 Python 执行器（CPython 3.14 编译为 WebAssembly / Pyodide）。
 *
 * 唯一执行出口是 WebView 页面世界里的 `window.__DSH_PYTHON__.run`，
 * 而页面脚本由 [PythonRuntimeScript] 提供；本类复用 [JsRuntime] 的 evaluator
 * （即 MainActivity 注入的 `WebView.evaluateJavascript`），不下载、不伪造结果。
 *
 * 所有出口都是 `{ok:true,value:{stdout,stderr,result}}` 或
 * `{ok:false,error:{code,message}}`；未就绪、超时、语法错误、micropip 安装失败
 * 一律显式失败并带上原始 stderr 尾部，绝不把失败说成成功。
 *
 * dev_run / DevRuntime 不经过本类，保持完全不变。
 */
class PythonCompat(private val js: JsRuntime) {

    /** 供 LocalDshHost 的 `python.*` RPC 分发使用。 */
    fun supports(type: String): Boolean = type.startsWith("python.")

    /** RPC 入口：与 devRuntime.handle 同样接收 payload.args 或裸 payload。 */
    fun handle(type: String, args: JSONObject): Any = when (type) {
        "python.run" -> run(args.optString("code"), args.optLong("timeoutMs", DEFAULT_TIMEOUT_MS))
        else -> failure("UNKNOWN_PYTHON_TYPE", "unknown python bridge type $type")
    }

    /**
     * 在页面里执行一段 Python 源码（支持顶层 await）。
     * @param code Python 源码，`import micropip; await micropip.install('包名')` 可用。
     * @param timeoutMs 毫秒超时，统一夹到 1000..300000。
     * @return 统一成功/失败信封。
     */
    fun run(code: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): Any {
        if (code.isBlank()) return failure("CODE_REQUIRED", "python.run 需要非空 code，未执行")
        if (!js.available()) {
            return failure("JS_RUNTIME_UNAVAILABLE", "JS 运行时未就绪（WebView 未完成注入），Python 未执行")
        }
        val timeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        // evaluator 已把返回值包进外层信封并 JSON 序列化；这里直接返回对象，
        // 不再 JSON.stringify，否则内层会被当成 JSON 字符串而不是结构对象。
        val source = "if (!window.__DSH_PYTHON__ || typeof window.__DSH_PYTHON__.run !== 'function') {\n" +
            "  return {ok:false,error:{code:'PYTHON_BRIDGE_UNAVAILABLE'," +
            "message:'页面未注入 PythonRuntimeScript'}};\n" +
            "}\n" +
            "return await window.__DSH_PYTHON__.run(" +
            JSONObject.quote(code) + ", " + timeout + ");"
        // 页面侧 budget 与桥接 latch 都超时时给出明确错误；给桥额外 10s 余量。
        val raw = try {
            js.run(source, (timeout + 10_000L).coerceAtMost(MAX_TIMEOUT_MS + 10_000L))
        } catch (e: Exception) {
            return failure("EVALUATOR_ERROR", e.message ?: "JS 执行器异常")
        }
        return when {
            raw.startsWith("JS 执行超时") -> failure("TIMEOUT", raw)
            raw.startsWith("JS 运行时未连接") -> failure("JS_RUNTIME_UNAVAILABLE", raw)
            raw.startsWith("JS 执行器异常") -> failure("EVALUATOR_ERROR", raw)
            else -> decode(raw)
        }
    }

    private fun decode(raw: String): Any {
        val outer = try {
            JSONObject(raw)
        } catch (_: Exception) {
            return failure("EVAL_RESULT_INVALID", "JS 返回值不是合法 JSON：${raw.take(300)}")
        }
        if (!outer.optBoolean("ok", true)) {
            val err = outer.optJSONObject("error")
            val code = err?.optString("code")?.ifBlank { null } ?: "EXECUTION_ERROR"
            val message = err?.optString("message")?.ifBlank { null } ?: raw.take(500)
            return failure(code, message)
        }
        var inner = when (val value = outer.opt("value")) {
            is JSONObject -> value
            is String -> try { JSONObject(value) } catch (_: Exception) { null }
            else -> null
        } ?: return failure("EVAL_RESULT_INVALID", "Python 桥返回结果缺少内核信封")

        // evaluator 把 __DSH_RUN_CODE__ 的结果 {ok,value:{ok,stdout,...},logs} 再包一层，
        // Python 真正的输出在里面那一层；兼容两种形状：直接信封或多包一层的 value。
        val nested = inner.opt("value")
        if (nested is JSONObject && (nested.has("stdout") || nested.has("stderr"))) {
            inner = nested
        } else if (nested is String) {
            val parsed = runCatching { JSONObject(nested) }.getOrNull()
            if (parsed != null && (parsed.has("stdout") || parsed.has("stderr"))) inner = parsed
        }

        if (!inner.optBoolean("ok")) {
            val err = inner.optJSONObject("error")
            val code = err?.optString("code")?.ifBlank { null } ?: "PYTHON_ERROR"
            val message = err?.optString("message")?.ifBlank { null } ?: "Python 执行失败"
            // 页面已把 stderr 尾部并入 message；这里只保真透传，不改写失败原因。
            return failure(code, message)
        }
        val stdout = inner.optString("stdout", "")
        val stderr = inner.optString("stderr", "")
        return JSONObject()
            .put("ok", true)
            .put(
                "value", JSONObject()
                    .put("stdout", stdout)
                    .put("stderr", stderr)
                    .put("result", inner.opt("result") ?: JSONObject.NULL)
            )
    }

    private fun failure(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 60_000L
        const val MIN_TIMEOUT_MS = 1_000L
        const val MAX_TIMEOUT_MS = 300_000L
    }
}
