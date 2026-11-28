package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 代码生成与执行（桌面端 PTC/Python 脚本的移动端等价物）。
 *
 * 设备没有 Python 解释器且不联网下载运行时，因此使用 WebView 内置 JS 引擎：
 * 模型生成 JavaScript/TypeScript → 执行 → 结果（含 stdout/异常）回灌会话；
 * 生成的代码可按需保存为工作区文件，作为可复用产物。
 */
class CodegenTools(
    private val js: JsRuntime,
    private val workspacePath: () -> String,
) {

    /** OpenAI function calling 定义，供 toolSchemas() 直接追加。 */
    fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put("function", JSONObject()
            .put("name", "run_code")
            .put("description", "Generate and execute JavaScript/TypeScript on the device (equivalent to desktop Python scripts). Inside the code you can use window.__dsh: web.fetch/fetchMany/search (crawler, no CORS), shell.run/runMany/background/jobs/output/kill (subprocess; background returns a jobId, use jobs/output/kill to inspect or stop it), fs.read/write/list, image.info/transform, document.text, capability.status/request, libs.list/load (csv, stats, html, url, date, json), libs.skill(name), and npm.install/list/require/eval (install libraries like pip). Python is NOT available. Prefer batch APIs (__dsh.web.fetchMany, __dsh.shell.runMany) for loops. Use console.log or return a value; errors are returned as text.")
            .put("parameters", JSONObject()
                .put("type", "object")
                .put("properties", JSONObject()
                    .put("code", JSONObject().put("type", "string")
                        .put("description", "JavaScript/TypeScript program. Use console.log for output; return a value as the result."))
                    .put("saveAs", JSONObject().put("type", "string")
                        .put("description", "Optional relative workspace path to save the generated code")))
                .put("required", JSONArray().put("code"))))

    /**
     * 结构化失败：既给事件流/客户端一个可判定的 ok:false，也保留给模型读的中文原因，
     * 避免把“没执行”当作成功继续下一步（审计 P0-4）。
     */
    private fun failure(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))
        .toString()

    /** 执行生成的代码；可选落盘。返回给模型的文本结果。 */
    fun execute(args: JSONObject): String {
        val code = args.optString("code")
        if (code.isBlank()) {
            return failure("EMPTY_CODE", "代码为空：run_code 需要非空的 code 参数，代码未执行。请用 console.log 输出结果。")
        }
        if (!js.available()) {
            return failure("JS_RUNTIME_UNAVAILABLE", "JS 运行时未就绪（WebView 未完成注入），代码未执行；请稍后重试。")
        }
        val output = js.run(code)
        val saveAs = args.optString("saveAs").ifBlank { null }
        if (saveAs != null) {
            val base = File(workspacePath()).canonicalFile
            val target = File(base, saveAs).canonicalFile
            if (!target.canonicalPath.startsWith(base.canonicalPath)) return "$output\n[保存失败：路径超出工作区]"
            return try {
                target.parentFile?.mkdirs()
                target.writeText(code)
                "$output\n[已保存代码：$target]"
            } catch (e: Exception) {
                "$output\n[保存失败：${e.message}]"
            }
        }
        return output
    }
}
