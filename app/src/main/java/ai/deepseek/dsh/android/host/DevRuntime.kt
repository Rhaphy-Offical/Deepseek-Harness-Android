package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 设备端「开发运行时」：把已有的 run_code / NpmProvider / 工作区文件包装成
 * AI 可直接调用的 `dev.*` 桥动作。
 *
 * 设计要点（对应审计 P0-4：不许把没执行的事情说成成功）：
 * 1. 共用同一个执行器 [execute] 与同一段程序包装 [program]：run / test / automate
 *    都走 WebView 内的 `window.__DSH_RUN_CODE__`，console、返回值、异常统一捕获。
 * 2. 所有出口都是 `{ok:true,...}` 或 `{ok:false,error:{code,message}}`；
 *    安装失败、超时、语法错误、文件缺失、零测试等一律显式失败，不伪造成功。
 * 3. 工作区路径统一 [resolve] 校验，绝对路径 / 相对路径都不允许逃出 SAF 选定目录。
 * 4. 敏感动作（run/test/automate/install）在 [handle] 入口过 [authorize]；
 *    拒绝时立即返回 APPROVAL_REJECTED，绝不进入下游。list/status 是只读动作，不门禁。
 *
 * 本类不依赖 DshHostEngine / DshHostEngine 的工具表；JsBridgeHandlers 只要把
 * `dev.*` 类型转交 [handle] 即可，DesktopBridge 又会原样把 postMessage 的
 * `dev.*` 转给 JsBridgeHandlers，因此脚本内 `window.__DSH_POST__('dev.test', {...})`
 * 与未来注册的函数工具调用走的是同一条真执行路径。
 */
class DevRuntime(
    private val js: JsRuntime?,
    private val npm: NpmProvider?,
    private val workspacePath: () -> String,
    /** 敏感动作审批门禁；默认放行仅为单元测试/兼容，主调用方必须注入真实门禁。 */
    private val authorize: (op: String, args: JSONObject) -> Boolean = { _, _ -> true },
    /** 单次脚本默认超时；调用方可用 timeoutMs 覆盖。 */
    private val defaultTimeoutMs: Long = 20_000L,
) {

    fun supports(type: String): Boolean = type.startsWith("dev.")

    /** 桥入口：统一信封 + 统一门禁 + 动作分发。 */
    fun handle(type: String, payload: JSONObject): Any = when (type) {
        "dev.run" -> guarded(type, payload) { run(payload) }
        "dev.test" -> guarded(type, payload) { test(payload) }
        "dev.automate" -> guarded(type, payload) { automate(payload) }
        "dev.install" -> guarded(type, payload) { install(payload) }
        "dev.list" -> list(payload)
        "dev.status" -> status()
        else -> failure("UNKNOWN_DEV_TYPE", "unknown dev bridge type $type")
    }

    private fun guarded(type: String, args: JSONObject, body: () -> JSONObject): JSONObject {
        val allowed = try {
            authorize(type, args)
        } catch (_: Exception) {
            false // fail-closed：门禁自身异常按拒绝处理
        }
        return if (allowed) body()
        else failure("APPROVAL_REJECTED", "操作 $type 已被审批策略拒绝，未执行")
    }

    // ---------------------------------------------------------------------
    // 统一错误信封
    // ---------------------------------------------------------------------

    private fun failure(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))

    // ---------------------------------------------------------------------
    // dev.run —— 指定源码或工作区脚本，落盘（可选）后执行
    // ---------------------------------------------------------------------

    fun run(args: JSONObject): JSONObject {
        val inline = clean(args.optString("code"))
        val pathArg = clean(args.optString("path").ifBlank { args.optString("file") })
        if (inline == null && pathArg == null) {
            return failure("CODE_REQUIRED", "dev.run 需要 code 或 path（工作区脚本文件）")
        }

        var source = inline ?: ""
        var resolvedPath: File? = null
        if (pathArg != null) {
            resolvedPath = try {
                resolve(pathArg)
            } catch (e: Exception) {
                return failure("PATH_OUTSIDE_WORKSPACE", e.message ?: "路径超出工作区")
            }
            if (!resolvedPath.isFile) {
                return failure("FILE_NOT_FOUND", "脚本不存在：$pathArg")
            }
            source = try {
                resolvedPath.readText().take(2_000_000)
            } catch (e: Exception) {
                return failure("FS_READ_FAILED", e.message ?: "读取脚本失败")
            }
        }
        if (source.isBlank()) return failure("EMPTY_CODE", "代码为空，未执行")

        // saveAs：先写盘再执行；写失败就不执行，避免「说保存了其实没保存」。
        var savedPath: String? = null
        val saveAs = clean(args.optString("saveAs"))
        if (saveAs != null) {
            val target = try {
                resolve(saveAs)
            } catch (e: Exception) {
                return failure("PATH_OUTSIDE_WORKSPACE", e.message ?: "保存路径超出工作区")
            }
            savedPath = try {
                target.parentFile?.mkdirs()
                target.writeText(source)
                target.absolutePath
            } catch (e: Exception) {
                return failure("FS_WRITE_FAILED", e.message ?: "保存脚本失败，代码未执行")
            }
        }

        val language = args.optString("language").ifBlank { resolvedPath?.extension ?: "js" }
        val prepared = try {
            prepareSource(source, language)
        } catch (e: Exception) {
            return failure("SOURCE_PREPARE_FAILED", e.message ?: "源码预处理失败")
        }
        val timeout = args.optLong("timeoutMs", defaultTimeoutMs).coerceIn(1_000L, 180_000L)
        val exec = execute(program(prepared, args, Mode.RUN), timeout)

        return execOutcome(exec) {
            put("value", exec.envelope?.opt("value") ?: JSONObject.NULL)
            if (resolvedPath != null) put("path", resolvedPath.absolutePath)
            if (savedPath != null) put("savedPath", savedPath)
            put("language", if (language.equals("ts", true) || language.equals("typescript", true)) "ts" else "js")
        }
    }

    // ---------------------------------------------------------------------
    // dev.test —— 极简测试框架 + 报告（通过数/失败数/失败详情）
    // ---------------------------------------------------------------------

    fun test(args: JSONObject): JSONObject {
        val explicit = jsonArray(args, "files", "paths")
        val files = if (explicit != null) {
            val out = mutableListOf<File>()
            for (i in 0 until explicit.length()) {
                val raw = explicit.optString(i)
                try {
                    val f = resolve(raw)
                    if (!f.isFile) {
                        return failure("FILE_NOT_FOUND", "测试文件不存在：$raw")
                    }
                    out.add(f)
                } catch (e: Exception) {
                    return failure("PATH_OUTSIDE_WORKSPACE", e.message ?: "测试路径超出工作区：$raw")
                }
            }
            out
        } else {
            discoverTests()
        }
        if (files.isEmpty()) {
            return failure("NO_TEST_FILES", "未发现 *.test.js / *.spec.js（含 .ts）测试文件，也未指定 files；未运行任何测试")
        }

        val timeout = args.optLong("timeoutMs", defaultTimeoutMs).coerceIn(1_000L, 180_000L)
        val started = System.currentTimeMillis()
        val failures = JSONArray()
        val perFile = JSONArray()
        val allLogs = JSONArray()
        var passed = 0
        var failed = 0

        for (file in files) {
            val source = try {
                file.readText().take(2_000_000)
            } catch (e: Exception) {
                failed++
                failures.put(JSONObject().put("file", relative(file)).put("name", "<read>")
                    .put("error", e.message ?: "读取失败"))
                perFile.put(JSONObject().put("file", relative(file)).put("ok", false)
                    .put("passed", 0).put("failed", 1).put("error", "FILE_READ_FAILED"))
                continue
            }
            val prepared = try {
                prepareSource(source, file.extension)
            } catch (e: Exception) {
                failed++
                failures.put(JSONObject().put("file", relative(file)).put("name", "<prepare>")
                    .put("error", e.message ?: "源码预处理失败"))
                perFile.put(JSONObject().put("file", relative(file)).put("ok", false)
                    .put("passed", 0).put("failed", 1).put("error", "SOURCE_PREPARE_FAILED"))
                continue
            }
            val exec = execute(program(prepared, args, Mode.TEST), timeout)
            mergeInto(allLogs, exec.logs)

            var filePassed = 0
            var fileFailed = 0
            if (!exec.ok) {
                fileFailed++
                failures.put(JSONObject().put("file", relative(file)).put("name", "<execution>")
                    .put("error", exec.message ?: exec.code ?: "执行失败")
                    .put("code", exec.code ?: "EXECUTION_ERROR"))
            } else {
                val results = exec.envelope?.optJSONArray("results") ?: JSONArray()
                if (results.length() == 0) {
                    // 零测试绝不记作通过：不能把「什么都没测」伪装成绿色。
                    fileFailed++
                    failures.put(JSONObject().put("file", relative(file)).put("name", "<no tests>")
                        .put("error", "该测试文件没有调用 test()/it()，结果不可信"))
                }
                for (i in 0 until results.length()) {
                    val row = results.optJSONObject(i) ?: continue
                    val name = row.optString("name", "test#$i")
                    if (row.optBoolean("ok")) {
                        filePassed++
                    } else {
                        fileFailed++
                        failures.put(JSONObject()
                            .put("file", relative(file))
                            .put("name", name)
                            .put("error", row.optString("error").ifBlank { "断言失败" }))
                    }
                }
            }
            passed += filePassed
            failed += fileFailed
            perFile.put(JSONObject()
                .put("file", relative(file))
                .put("ok", fileFailed == 0 && filePassed > 0)
                .put("passed", filePassed)
                .put("failed", fileFailed)
                .put("durationMs", exec.durationMs))
        }

        val total = passed + failed
        val out = JSONObject()
            .put("ok", failed == 0 && total > 0)
            .put("passed", passed)
            .put("failed", failed)
            .put("total", total)
            .put("files", perFile)
            .put("failures", failures)
            .put("logs", allLogs)
            .put("durationMs", System.currentTimeMillis() - started)
        if (failed > 0) {
            out.put("error", JSONObject()
                .put("code", "TEST_FAILED")
                .put("message", "$failed / $total 个断言或文件失败，详见 failures"))
        }
        return out
    }

    /** 自动发现工作区中的测试文件，跳过 node_modules / 隐藏目录，深度与数量都设上限。 */
    private fun discoverTests(): MutableList<File> {
        val root = try {
            File(workspacePath()).canonicalFile
        } catch (_: Exception) {
            return mutableListOf()
        }
        val out = mutableListOf<File>()
        fun walk(dir: File, depth: Int) {
            if (depth > 6 || out.size >= 200 || !dir.isDirectory) return
            val entries = dir.listFiles()?.sortedBy { it.name } ?: return
            for (f in entries) {
                if (f.name.startsWith(".") || f.name == "node_modules" || f.name == "npm") continue
                if (f.isDirectory) {
                    walk(f, depth + 1)
                } else if (f.isFile && isTestName(f.name)) {
                    out.add(f)
                }
            }
        }
        walk(root, 0)
        return out
    }

    private fun isTestName(name: String): Boolean =
        name.endsWith(".test.js", true) || name.endsWith(".spec.js", true) ||
            name.endsWith(".test.ts", true) || name.endsWith(".spec.ts", true)

    // ---------------------------------------------------------------------
    // dev.install / dev.list —— 复用 NpmProvider，失败不伪造
    // ---------------------------------------------------------------------

    fun install(args: JSONObject): JSONObject {
        val provider = npm ?: return failure("NPM_UNAVAILABLE", "npm provider 未接入，未安装任何包")
        val namesArg = jsonArray(args, "names", "packages")
        val names = if (namesArg != null) {
            (0 until namesArg.length()).map { clean(namesArg.optString(it)) }.filterNotNull()
        } else {
            listOfNotNull(clean(args.optString("name").ifBlank { args.optString("package") }))
        }
        if (names.isEmpty()) return failure("PACKAGE_REQUIRED", "dev.install 需要 name 或 names")

        val version = clean(args.optString("version"))
        val results = JSONArray()
        var okAll = true
        var installed = 0
        for (name in names) {
            val useVersion = if (names.size == 1) version else null
            val message = try {
                provider.install(name, useVersion)
            } catch (e: Exception) {
                "安装失败 $name：${e.message ?: e.javaClass.simpleName}"
            }
            val entry = registryEntry(provider, name)
            val lookedFailed = !provider.isInstalled(name) ||
                message.contains("安装失败") || message.contains("无法解析") ||
                message.contains("非法包名") || message.contains("包缺少")
            if (lookedFailed) {
                okAll = false
                results.put(failure("INSTALL_FAILED", message)
                    .put("name", name)
                    .put("version", useVersion ?: JSONObject.NULL))
            } else {
                installed++
                results.put(JSONObject()
                    .put("ok", true)
                    .put("name", name)
                    .put("version", entry?.optString("version") ?: useVersion ?: "latest")
                    .put("entry", entry?.optString("entry") ?: JSONObject.NULL)
                    .put("message", message)
                    .put("installed", true))
            }
        }
        val out = JSONObject()
            .put("ok", okAll)
            .put("requested", names.size)
            .put("installed", installed)
            .put("results", results)
        if (!okAll) {
            out.put("error", JSONObject()
                .put("code", "INSTALL_FAILED")
                .put("message", "${names.size - installed} / ${names.size} 个包安装失败，详见 results"))
        }
        return out
    }

    fun list(args: JSONObject): JSONObject {
        val provider = npm ?: return failure("NPM_UNAVAILABLE", "npm provider 未接入")
        val raw = try {
            provider.list()
        } catch (e: Exception) {
            return failure("NPM_LIST_FAILED", e.message ?: "读取依赖列表失败")
        }
        val packages = JSONArray()
        for (i in 0 until raw.length()) {
            val row = raw.optJSONObject(i) ?: continue
            packages.put(JSONObject()
                .put("name", row.optString("name"))
                .put("version", row.optString("version"))
                .put("entry", row.optString("entry"))
                .put("installedAt", row.optLong("installedAt", 0L)))
        }
        return JSONObject().put("ok", true).put("packages", packages).put("count", packages.length())
    }

    private fun registryEntry(provider: NpmProvider, name: String): JSONObject? {
        val all = try {
            provider.list()
        } catch (_: Exception) {
            return null
        }
        for (i in 0 until all.length()) {
            val row = all.optJSONObject(i) ?: continue
            if (row.optString("name") == name) return row
        }
        return null
    }

    /**
     * 能力自证：AI 可先调用它确认 JS 运行时、npm、工作区是否真的可用。
     *
     * ok 必须反映「dev.run/test/automate 是否真的能执行」：唯一出口是 JsRuntime，
     * 它未连接时 execute() 会返回 JS_RUNTIME_UNAVAILABLE 且代码一行都不执行，
     * 旧实现无条件 ok=true 会让 AI 误以为可运行。npm 只影响 install/list，故单独
     * 用 npmAvailable 表达，不拉低 ok。
     */
    fun status(): JSONObject {
        val jsAvailable = js?.available() == true
        val out = JSONObject()
            .put("ok", jsAvailable)
            .put("runtime", "android-webview-js")
            .put("jsAvailable", jsAvailable)
            .put("npmAvailable", npm != null)
            .put("workspace", workspacePath())
            .put("consoleCapture", true)
            .put("testHarness", true)
            .put("actions", JSONArray().put("dev.run").put("dev.test").put("dev.install")
                .put("dev.list").put("dev.automate").put("dev.status"))
        if (!jsAvailable) {
            out.put("error", JSONObject()
                .put("code", "JS_RUNTIME_UNAVAILABLE")
                .put("message", "JS 运行时未连接（WebView 注入未完成），dev.run/test/automate 不会执行"))
        }
        return out
    }

    // ---------------------------------------------------------------------
    // dev.automate —— 与 dev.run 共用执行器，按序跑工作区脚本（多步/循环/批量）
    // ---------------------------------------------------------------------

    fun automate(args: JSONObject): JSONObject {
        val filesArg = jsonArray(args, "files", "scripts", "paths")
        val paths = mutableListOf<String>()
        if (filesArg != null) {
            for (i in 0 until filesArg.length()) {
                clean(filesArg.optString(i))?.let(paths::add)
            }
        } else {
            clean(args.optString("path").ifBlank { args.optString("file") })?.let(paths::add)
        }
        val inline = clean(args.optString("code", "script"))
        if (paths.isEmpty() && inline == null) {
            return failure("SCRIPT_REQUIRED", "dev.automate 需要 path / files（工作区脚本）或 code")
        }

        val timeout = args.optLong("timeoutMs", defaultTimeoutMs).coerceIn(1_000L, 180_000L)
        val stopOnError = args.optBoolean("stopOnError", true)
        val results = JSONArray()
        var failed = 0
        var executed = 0

        val steps: List<Pair<String, String>> = mutableListOf<Pair<String, String>>().apply {
            for (raw in paths) {
                val f = try {
                    resolve(raw)
                } catch (e: Exception) {
                    return failure("PATH_OUTSIDE_WORKSPACE", e.message ?: "脚本路径超出工作区：$raw")
                }
                if (!f.isFile) return failure("FILE_NOT_FOUND", "自动化脚本不存在：$raw")
                add(raw to (try { f.readText().take(2_000_000) } catch (e: Exception) {
                    return failure("FS_READ_FAILED", e.message ?: "读取脚本失败：$raw")
                }))
            }
            if (inline != null) add("<inline>" to inline)
        }

        for ((label, source) in steps) {
            val prepared = try {
                prepareSource(source, if (label == "<inline>") "js" else File(label).extension)
            } catch (e: Exception) {
                failed++
                results.put(failure("SOURCE_PREPARE_FAILED", e.message ?: "源码预处理失败").put("file", label))
                if (stopOnError) break
                continue
            }
            val exec = execute(program(prepared, args, Mode.RUN), timeout)
            executed++
            val row = execOutcome(exec) {
                put("file", label)
                put("step", executed)
            }
            results.put(row)
            if (!row.optBoolean("ok")) {
                failed++
                if (stopOnError) break
            }
        }

        val out = JSONObject()
            .put("ok", failed == 0 && executed > 0)
            .put("executed", executed)
            .put("failed", failed)
            .put("results", results)
        if (failed > 0 || executed == 0) {
            out.put("error", JSONObject()
                .put("code", "AUTOMATION_FAILED")
                .put("message", "$failed / $executed 个步骤失败或未执行任何步骤，详见 results"))
        }
        return out
    }

    // ---------------------------------------------------------------------
    // 共用执行器：程序包装 → JsRuntime → 信封归一化
    // ---------------------------------------------------------------------

    private enum class Mode { RUN, TEST }

    /**
     * 把用户源码包进一段自洽的程序：
     * - 注入 __DEV_ARGS__（结构化参数）；
     * - 用原始 console 为基线重装 log/info/warn/error 捕获，避免嵌套调用叠加包装；
     * - 用户代码放进 async IIFE，顶层 return 语义保持不变；
     * - 尾部把 {ok,value,logs,results} 作为返回值交给 __DSH_RUN_CODE__ 序列化。
     */
    private fun program(userCode: String, args: JSONObject, mode: Mode): String {
        val argLiteral = JSONObject.quote(args.toString())
        val harness = if (mode == Mode.TEST) TEST_HARNESS else ""
        val tail = if (mode == Mode.TEST) TEST_TAIL else RUN_TAIL
        return """
globalThis.__DEV_ARGS__ = JSON.parse($argLiteral);
(function(){
  if (!globalThis.__DEV_CONSOLE_ORIG__) globalThis.__DEV_CONSOLE_ORIG__ = {
    log: console.log, info: console.info, warn: console.warn, error: console.error
  };
  var O = globalThis.__DEV_CONSOLE_ORIG__;
  var L = globalThis.__DEV_LOGS__ = [];
  ['log','info','warn','error'].forEach(function(level){
    console[level] = function(){
      L.push({level:level, text:Array.prototype.map.call(arguments, String).join(' ')});
      return O[level].apply(console, arguments);
    };
  });
})();
$harness
var __devRuntimeValue__;
try { __devRuntimeValue__ = (async function(){
$userCode
})(); } catch(e){ __devRuntimeValue__ = Promise.reject(e); }
$tail
""".trimIndent()
    }

    private class ExecResult {
        var transportOk: Boolean = false
        var code: String? = null
        var message: String? = null
        var envelope: JSONObject? = null
        var logs: JSONArray = JSONArray()
        var durationMs: Long = 0L
        val ok: Boolean get() = transportOk && envelope?.optBoolean("ok") == true
    }

    /** 真正执行：JsRuntime 是唯一出口，超时/未连接/异常/语法错误全部转成结构化失败。 */
    private fun execute(source: String, timeoutMs: Long): ExecResult {
        val runtime = js
        if (runtime == null || !runtime.available()) {
            return ExecResult().apply {
                code = "JS_RUNTIME_UNAVAILABLE"
                message = "JS 运行时未就绪（WebView 未完成注入），代码未执行"
            }
        }
        val started = System.currentTimeMillis()
        val raw = try {
            runtime.run(source, timeoutMs)
        } catch (e: Exception) {
            return ExecResult().apply {
                code = "EVALUATOR_ERROR"
                message = e.message ?: "JS 执行器异常"
                durationMs = System.currentTimeMillis() - started
            }
        }
        val r = ExecResult().apply { durationMs = System.currentTimeMillis() - started }
        when {
            raw.startsWith("JS 执行超时") -> {
                r.code = "TIMEOUT"
                r.message = raw
                return r
            }
            raw.startsWith("JS 运行时未连接") -> {
                r.code = "JS_RUNTIME_UNAVAILABLE"
                r.message = raw
                return r
            }
            raw.startsWith("JS 执行器异常") -> {
                r.code = "EVALUATOR_ERROR"
                r.message = raw
                return r
            }
        }
        val outer = try {
            JSONObject(raw)
        } catch (_: Exception) {
            r.code = "EVAL_RESULT_INVALID"
            r.message = "JS 返回值不是合法 JSON：${raw.take(300)}"
            return r
        }
        r.transportOk = outer.optBoolean("ok", true)
        val rawLogs = outer.optJSONArray("logs") ?: JSONArray()
        val inner = outer.opt("value")
        val envelope = when (inner) {
            is JSONObject -> inner
            is String -> try { JSONObject(inner) } catch (_: Exception) { null }
            else -> null
        }
        if (envelope == null) {
            if (!r.transportOk) {
                val err = outer.optJSONObject("error")
                r.code = err?.optString("code")?.ifBlank { null } ?: "EXECUTION_ERROR"
                r.message = err?.optString("message")?.ifBlank { null } ?: raw.take(500)
                r.logs = mergeLogs(rawLogs, null)
            } else {
                r.code = "EVAL_RESULT_INVALID"
                r.message = "JS 执行结果缺少内核信封（ok/value/logs）"
                r.logs = mergeLogs(rawLogs, null)
            }
            return r
        }
        r.envelope = envelope
        r.logs = mergeLogs(rawLogs, envelope.optJSONArray("logs"))
        if (!envelope.optBoolean("ok")) {
            r.code = "EXECUTION_ERROR"
            r.message = envelope.optString("error").ifBlank { "JS 执行抛出异常" }
        }
        return r
    }

    /** 把一次执行结果转成统一信封；extra 仅在成功时附加业务字段。 */
    private fun execOutcome(exec: ExecResult, extra: JSONObject.() -> Unit): JSONObject {
        if (!exec.ok) {
            return failure(exec.code ?: "EXECUTION_ERROR", exec.message ?: "执行失败")
                .put("logs", exec.logs)
                .put("durationMs", exec.durationMs)
                .apply(extra)
        }
        return JSONObject()
            .put("ok", true)
            .put("value", exec.envelope?.opt("value") ?: JSONObject.NULL)
            .put("logs", exec.logs)
            .put("durationMs", exec.durationMs)
            .apply(extra)
    }

    private fun mergeLogs(raw: JSONArray, structured: JSONArray?): JSONArray {
        val out = JSONArray()
        if (structured != null && structured.length() > 0) {
            for (i in 0 until structured.length()) {
                val row = structured.opt(i)
                if (row is JSONObject) out.put(row)
                else out.put(JSONObject().put("level", "log").put("text", row?.toString() ?: ""))
            }
        } else {
            for (i in 0 until raw.length()) {
                out.put(JSONObject().put("level", "log").put("text", raw.optString(i)))
            }
        }
        return out
    }

    private fun mergeInto(target: JSONArray, source: JSONArray) {
        for (i in 0 until source.length()) target.put(source.opt(i))
    }

    // ---------------------------------------------------------------------
    // 工作区路径与参数
    // ---------------------------------------------------------------------

    private fun resolve(path: String?): File {
        val base = File(workspacePath()).canonicalFile
        if (path.isNullOrBlank() || path == "null" || path == "undefined") return base
        val f = if (path.startsWith("/")) File(path).canonicalFile else File(base, path).canonicalFile
        val root = base.canonicalPath
        if (f.canonicalPath != root && !f.canonicalPath.startsWith(root + File.separator)) {
            throw IllegalArgumentException("path outside workspace: $path")
        }
        return f
    }

    private fun relative(file: File): String {
        val root = try { File(workspacePath()).canonicalPath } catch (_: Exception) { return file.absolutePath }
        return if (file.absolutePath.startsWith(root + File.separator)) file.absolutePath.removePrefix(root + File.separator)
        else file.absolutePath
    }

    private fun clean(value: String?): String? = value
        ?.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
        ?.trim()

    private fun jsonArray(args: JSONObject, vararg keys: String): JSONArray? {
        for (key in keys) {
            val arr = args.optJSONArray(key)
            if (arr != null) return arr
        }
        return null
    }

    // ---------------------------------------------------------------------
    // TypeScript：轻量类型剥离（不是完整 tsc）
    // ---------------------------------------------------------------------

    /**
     * 只处理最常见的 TS 语法：interface / type / enum 声明、变量类型注解、函数参数与返回类型。
     * 泛型、装饰器、namespace、import/export 不在范围内；这类源码请先编译为 JS，
     * 否则 [execute] 会如实返回 EXECUTION_ERROR，不会假装支持完整 TypeScript。
     */
    private fun prepareSource(source: String, language: String): String {
        val isTs = language.equals("ts", true) || language.equals("typescript", true) ||
            language.equals("tsx", true)
        return if (isTs) stripTypes(source) else source
    }

    private fun stripTypes(src: String): String {
        val out = StringBuilder()
        var i = 0
        val interfaceStart = Regex("""^[ \t]*(?:export\s+)?interface\s+[A-Za-z_][\w]*(?:\s*<[^>{}]*>)?\s*\{""")
        val typeAlias = Regex("""^[ \t]*(?:export\s+)?type\s+[A-Za-z_][\w]*(?:\s*<[^>{}]*>)?\s*=\s*[^;\n]+;?[ \t]*(?:\n|$)""")
        val enumStart = Regex("""^[ \t]*(?:export\s+)?(?:const\s+)?enum\s+([A-Za-z_][\w]*)\s*\{""")
        while (i < src.length) {
            if (i == 0 || src[i - 1] == '\n') {
                val rest = src.substring(i)
                val m = interfaceStart.find(rest)
                if (m != null) {
                    val open = i + m.value.length - 1
                    val close = matchingBrace(src, open)
                    if (close > open) {
                        i = close + 1
                        continue
                    }
                }
                val t = typeAlias.find(rest)
                if (t != null) {
                    i += t.value.length
                    continue
                }
                // enum Foo { A, B = 2, C } → const Foo = {A:0,B:2,C:3};
                val e = enumStart.find(rest)
                if (e != null) {
                    val open = i + e.value.length - 1
                    val close = matchingBrace(src, open)
                    if (close > open) {
                        val name = e.groupValues[1]
                        out.append("var $name = ").append(enumObject(src.substring(open + 1, close))).append(';')
                        i = close + 1
                        if (i < src.length && src[i] == ';') i++
                        continue
                    }
                }
            }
            out.append(src[i])
            i++
        }
        var s = out.toString()
        // const x: T = ... / let y: T;  —— 只匹配紧跟变量名的注解，不碰对象字面量。
        s = Regex("""\b(const|let|var)\s+([A-Za-z_][\w]*)\s*:\s*[^=;,\n]+(?=\s*[=;,\n])""")
            .replace(s) { "${it.groupValues[1]} ${it.groupValues[2]}" }
        // function foo(a: T, b?: U = 1): R {
        s = Regex("""\bfunction\s+[A-Za-z_][\w]*\s*\(([^()\n]*)\)""")
            .replace(s) { "function ${it.groupValues[0].substringAfter("function ").substringBefore("(").trim()}(${stripParamList(it.groupValues[1])})" }
        // (a: T, b: U) => ...
        s = Regex("""\(([A-Za-z_][\w]*\??\s*:[^()\n]*)\)\s*=>""")
            .replace(s) { "(${stripParamList(it.groupValues[1])}) =>" }
        // ): T {  —— 返回类型
        s = Regex("""\)\s*:\s*[^ {\n;]+(?=\s*\{)""").replace(s, ") ")
        return s
    }

    /**
     * 把 TS enum 的成员体转成 JS 对象字面量。支持隐式自增、数字/字符串显式值、
     * 成员间注释与尾逗号；无法解析的表达式原样写为字符串值，不假装成功。
     */
    private fun enumObject(body: String): String {
        var next = 0
        val entries = mutableListOf<Pair<String, String>>()
        for (raw in body.split(',')) {
            val part = raw.trim().lines().firstOrNull { it.isNotBlank() }?.trim() ?: continue
            if (part.startsWith("//") || part.startsWith("/*")) continue
            val eq = part.indexOf('=')
            val name = (if (eq >= 0) part.substring(0, eq) else part).trim()
                .trim('"', '\'').removeSuffix(";").trim()
            if (name.isEmpty()) continue
            val value = if (eq >= 0) {
                val v = part.substring(eq + 1).trim().trim(';')
                if (v.toIntOrNull() != null) { next = v.toInt() + 1; v }
                else { JSONObject.quote(v.trim('"', '\'')) }
            } else {
                val v = next.toString(); next++; v
            }
            entries += name to value
        }
        return entries.joinToString(",", "{", "}") { (k, v) -> JSONObject.quote(k) + ":" + v }
    }

    private fun matchingBrace(src: String, open: Int): Int {
        var depth = 0
        var quote: Char? = null
        var escaped = false
        for (i in open until src.length) {
            val c = src[i]
            if (quote != null) {
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == quote) quote = null
                continue
            }
            when (c) {
                '\'', '"', '`' -> quote = c
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i
                }
            }
        }
        return -1
    }

    private fun stripParamList(list: String): String = list.split(',').joinToString(",") { part ->
        val idx = part.indexOf(':')
        if (idx < 0) {
            part
        } else {
            val name = part.substring(0, idx).trim().trimEnd('?')
            val after = part.substring(idx + 1)
            val eq = after.indexOf('=')
            if (eq >= 0) "$name = ${after.substring(eq + 1).trim()}" else name
        }
    }

    // ---------------------------------------------------------------------
    // 注入到 WebView 主世界的极简测试框架（无 $ 字面量，避免 Kotlin 模板冲突）
    // ---------------------------------------------------------------------

    private companion object {
        const val TEST_HARNESS = """
(function(){
  var R = globalThis.__DEV_TESTS__ = [];
  var P = globalThis.__DEV_PENDING__ = [];
  function rec(name, ok, err){
    var row = {name:String(name), ok:!!ok};
    if (err != null) row.error = String(err && err.message || err);
    R.push(row);
  }
  globalThis.test = function(name, fn){
    var p;
    try { p = fn(); } catch(e){ rec(name, false, e); return; }
    if (p && typeof p.then === 'function') {
      var wrapped = p.then(function(){ rec(name, true); }, function(e){ rec(name, false, e); });
      P.push(wrapped);
      return wrapped;
    }
    rec(name, true);
  };
  globalThis.it = globalThis.test;
  globalThis.describe = function(name, fn){
    if (typeof fn !== 'function') { rec(name + ':suite', false, 'describe 需要函数'); return; }
    try { fn(); } catch(e){ rec(name + ':suite', false, e); }
  };
  function bad(msg){ throw new Error(msg || 'assertion failed'); }
  function eq(a,b){ return a === b || (a !== a && b !== b); }
  function deep(a,b){ try { return JSON.stringify(a) === JSON.stringify(b); } catch(e){ return a === b; } }
  globalThis.assert = function(cond,msg){ if(!cond) bad(msg); };
  globalThis.assert.ok = function(v,msg){ if(!v) bad(msg || 'expected truthy value'); };
  globalThis.assert.equal = function(a,b,msg){ if(!eq(a,b)) bad(msg || ('expected ' + String(b) + ' got ' + String(a))); };
  globalThis.assert.strictEqual = globalThis.assert.equal;
  globalThis.assert.notEqual = function(a,b,msg){ if(eq(a,b)) bad(msg || 'expected values to differ'); };
  globalThis.assert.deepEqual = function(a,b,msg){ if(!deep(a,b)) bad(msg || 'expected deep equal'); };
  globalThis.assert.throws = function(fn,msg){ var t=false; try{ fn(); }catch(e){ t=true; } if(!t) bad(msg || 'expected throw'); };
})();
"""

        const val RUN_TAIL = """
return (async function(){
  var logs = (globalThis.__DEV_LOGS__ || []).slice();
  try {
    var v = await __devRuntimeValue__;
    return {ok:true, value:{ok:true, value:(v === undefined ? null : v), logs:logs}};
  } catch(e) {
    return {ok:true, value:{ok:false, error:String(e && e.message || e), logs:logs}};
  }
})();
"""

        const val TEST_TAIL = """
return (async function(){
  var logs = (globalThis.__DEV_LOGS__ || []).slice();
  var pending = (globalThis.__DEV_PENDING__ || []).slice();
  var results = (globalThis.__DEV_TESTS__ || []).slice();
  try { await __devRuntimeValue__; }
  catch(e){ results.push({name:'<file>', ok:false, error:String(e && e.message || e)}); }
  try { await Promise.all(pending); }
  catch(e){ results.push({name:'<async>', ok:false, error:String(e && e.message || e)}); }
  return {ok:true, value:{ok:true, results:results, logs:logs}};
})();
"""
    }
}
