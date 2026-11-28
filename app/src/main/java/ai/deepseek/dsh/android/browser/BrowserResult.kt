package ai.deepseek.dsh.android.browser

import org.json.JSONObject

/**
 * 内建浏览器所有 RPC 的统一结果信封。
 *
 * 成功为 `{ok:true, ...}`，失败为 `{ok:false, error:{code,message}}`。
 * 任何不可用、超时、无工作区等情况都必须走 [fail]，绝不返回伪装成功的空结果。
 */
object BrowserResult {
    fun ok(vararg fields: Pair<String, Any?>): JSONObject {
        val out = JSONObject().put("ok", true)
        for ((key, value) in fields) {
            out.put(key, value ?: JSONObject.NULL)
        }
        return out
    }

    fun fail(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))

    /**
     * 解析 `evaluateJavascript` 的返回值。JS 侧返回的是 JSON 字符串，
     * WebView 会把它再编码一次（带引号），因此先放进一个临时对象解包。
     * 非法/空结果一律按失败处理，不让模型把 `undefined` 当成页面内容。
     */
    fun fromJs(raw: String?): JSONObject {
        if (raw.isNullOrBlank()) return fail("EMPTY_RESULT", "页面脚本没有返回结果")
        return try {
            val holder = JSONObject("{\"v\":$raw}")
            val value = holder.opt("v")
            if (value == null || value === JSONObject.NULL) {
                fail("EMPTY_RESULT", "页面脚本返回空值")
            } else {
                JSONObject(value.toString())
            }
        } catch (e: Exception) {
            fail("BAD_RESULT", "页面脚本返回了无法解析的结果：${e.javaClass.simpleName}")
        }
    }
}
