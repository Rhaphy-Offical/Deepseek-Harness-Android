package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * `window.__dsh.*` 的 Kotlin 实现。DesktopBridge 只需把 type 以 "js." 开头的消息
 * 转交给本类，即可让 run_code 生成的脚本调用网络、子进程、文件、图像与文档能力。
 *
 * 两条硬约束（对应审计 P0-2 / P1-17 / P0-4）：
 * 1. 所有会改变设备或工作区状态的子调用——shell 执行、文件写、dshctl——必须先过
 *    [authorize]；拒绝时统一返回 APPROVAL_REJECTED，绝不静默执行。
 * 2. shell 的任务控制必须读真实的 [jobs] 注册表：background 会登记任务，
 *    jobs/output/kill 读取同一实例；不存在/已结束时明确 ok:false，不再假成功。
 */
class JsBridgeHandlers(
    private val host: LocalDshHost?,
    private val capabilities: DeviceCapabilities?,
    private val media: MediaTools,
    private val workspacePath: () -> String,
    private val skillLoader: (String) -> String? = { null },
    private val npm: NpmProvider? = null,
    private val dshctl: ((String) -> String?)? = null,
    /**
     * 后台任务注册表。注入引擎持有的同一实例后，脚本启动的任务与 job_list/job_output/job_kill
     * 工具看到的是同一批任务。未注入时回退到基于宿主 shell 的私有实例，保证不是假成功。
     */
    private val jobs: DshBackgroundJobs? = null,
    /**
     * 审批门禁：在执行敏感子调用前判定。
     *
     * op 为完整的桥类型字符串（如 "js.shell.run"、"js.fs.write"、"js.dshctl"），
     * args 为原始 payload，调用方可据此做更细判定（例如 js.dshctl 的 command 可能是
     * `perm preset set` / `wireless pair` / `admin activate`，这些同样先过本门禁）。
     * 默认放行仅为兼容旧调用方；主调用方应注入基于 ApprovalPolicy 的实现。
     */
    private val authorize: (op: String, args: JSONObject) -> Boolean = { _, _ -> true },
    /** 完全权限时放宽 js.webFetch 的 URL scheme 白名单。 */
    private val fullAccess: () -> Boolean = { false },
) {

    /** 未注入 jobs 时的回退注册表：仍由真实 shell 后端执行，任务状态/output 都是真的。 */
    private val fallbackJobs: DshBackgroundJobs by lazy {
        DshBackgroundJobs(
            exec = { command, cwd ->
                host?.execShell(command, cwd)
                    ?: DeviceShell.Result(-1, "", "shell unavailable", "app-uid")
            },
            // 与主注册表共用同一落盘目录，重启后仍能查到真实历史任务。
            persistDir = java.io.File(workspacePath(), ".dsh-jobs"),
        )
    }
    private val backgroundJobs: DshBackgroundJobs get() = jobs ?: fallbackJobs

    /**
     * dev.* 动作接口（run/test/install/list/automate/status）复用同一个执行器。
     *
     * 门禁映射说明：现有 ApprovalPolicy 只把 "bash" 及 js.shell.* 等少数 op 视为敏感，
     * 直接传 "dev.install" 等新名字会在 strict/standard 下静默放行。这里在调用注入的
     * authorize 时统一使用已纳入敏感集合的代理 op（js.shell.run），并在 payload 里用
     * `_devOp` 标记真实动作名，确保「敏感操作需要审批提示」是真的弹窗而不是空判断。
     */
    private val devRuntime: DevRuntime by lazy {
        DevRuntime(
            js = host?.jsRuntime(),
            npm = npm,
            workspacePath = workspacePath,
            authorize = { realOp, args ->
                try {
                    authorize(OP_SHELL_RUN, JSONObject(args.toString()).put("_devOp", realOp))
                } catch (_: Exception) {
                    false
                }
            },
        )
    }

    fun supports(type: String): Boolean = type.startsWith("js.") || type.startsWith("dev.")

    fun handle(type: String, payload: JSONObject): Any = when (type) {
        "js.web.fetch" -> webFetch(payload)
        "js.web.search" -> webSearch(payload.optString("query"))
        "js.web.fetchMany" -> fetchMany(payload.optJSONArray("urls") ?: JSONArray())
        // ---- 敏感入口：先 authorize，拒绝直接返回错误对象，绝不进入下游执行 ----
        "js.shell.run" -> requireAuth(type, payload) ?: shellUnchecked(payload, false)
        "js.shell.background" -> requireAuth(type, payload) ?: shellBackground(payload)
        "js.shell.runMany" -> requireAuth(type, payload)
            ?: shellManyUnchecked(payload.optJSONArray("commands") ?: JSONArray())
        "js.fs.write" -> requireAuth(type, payload) ?: fsWriteUnchecked(payload)
        "js.fs.writeMany" -> requireAuth(type, payload)
            ?: fsWriteManyUnchecked(payload.optJSONArray("files") ?: JSONArray())
        "js.dshctl" -> requireAuth(type, payload) ?: dshctlUnchecked(payload)
        // ---- 任务控制：读取真实注册表，不再假成功 ----
        "js.shell.jobs" -> shellJobs()
        "js.shell.output" -> shellOutput(payload)
        "js.shell.kill" -> shellKill(payload)
        // ---- 其它能力 ----
        "js.fs.read" -> fsRead(payload)
        "js.fs.list" -> fsList(payload)
        "js.fs.readMany" -> fsReadMany(payload.optJSONArray("paths") ?: JSONArray())
        "js.image.info" -> media.imageInfo(payload.optString("source")).put("ok", true)
        "js.image.transform" -> imageTransform(payload)
        "js.document.text" -> JSONObject().put("ok", true).put("text", media.documentText(payload.optString("path")))
        "js.capability.status" -> capabilities?.status()?.put("ok", true)
            ?: failure("CAPABILITY_UNAVAILABLE", "设备能力未接入")
        "js.capability.request" -> capabilities?.request(payload.optString("key"))
            ?: failure("CAPABILITY_UNAVAILABLE", "设备能力未接入：${payload.optString("key")}")
        "js.skill.load" -> skillLoad(payload)
        "js.npm.install" -> npm?.let {
            JSONObject().put("ok", true).put("text", it.install(
                payload.optString("name"), payload.optString("version").ifBlank { null }))
        } ?: failure("NPM_UNAVAILABLE", "npm provider 未接入")
        "js.npm.list" -> npm?.list() ?: JSONArray()
        "js.npm.require" -> npmRequire(payload)
        "js.npm.remove" -> npm?.let {
            JSONObject().put("ok", true).put("removed", it.remove(payload.optString("name")))
        } ?: failure("NPM_UNAVAILABLE", "npm provider 未接入")
        // ---- 开发运行时：真正的代码执行 / 测试 / 依赖安装 / 自动化 ----
        // 统一交给 DevRuntime，内部再做敏感动作审批与 {ok,error} 信封。
        "dev.run", "dev.test", "dev.automate", "dev.install", "dev.list", "dev.status" ->
            devRuntime.handle(type, payload)
        else -> failure("UNKNOWN_JS_TYPE", "unknown bridge type $type")
    }

    // ---------------------------------------------------------------------
    // 统一错误契约：所有失败/不可用都是 {ok:false, error:{code,message}}。
    // ---------------------------------------------------------------------

    private fun failure(code: String, message: String): JSONObject = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))

    /**
     * 跑审批门禁。返回非 null 表示已拒绝，调用方必须立即把它返回，不得执行任何副作用。
     * authorize 自身抛异常时按拒绝处理（fail-closed），避免门禁故障时静默放行。
     */
    private fun requireAuth(op: String, args: JSONObject): JSONObject? {
        val allowed = try {
            authorize(op, args)
        } catch (_: Exception) {
            false
        }
        return if (allowed) null
        else failure("APPROVAL_REJECTED", "操作 $op 已被审批策略拒绝，未执行")
    }

    // ---------------------------------------------------------------------
    // shell：同步执行 / 后台任务 / 任务控制
    // ---------------------------------------------------------------------

    private fun shellFailure(code: String, message: String): JSONObject = failure(code, message)
        .put("stdout", "")
        .put("stderr", message)
        .put("exitCode", -1)

    /** 真正执行命令；调用前必须已通过 [requireAuth]。 */
    private fun shellUnchecked(payload: JSONObject, background: Boolean): JSONObject {
        val command = payload.optString("command")
        if (command.isBlank()) return shellFailure("EMPTY_COMMAND", "empty command")
        val cwd = cleanCwd(payload)
        val r = host?.execShell(command, cwd)
            ?: return shellFailure("SHELL_UNAVAILABLE", "shell unavailable")
        return JSONObject()
            .put("ok", r.exitCode == 0)
            .put("stdout", r.stdout.take(100_000))
            .put("stderr", r.stderr.take(100_000))
            .put("exitCode", r.exitCode)
            .put("backend", r.backend)
            .put("background", background)
    }

    /** 后台执行：登记到 [backgroundJobs]，返回可查询的 job id。 */
    private fun shellBackground(payload: JSONObject): JSONObject {
        val command = payload.optString("command")
        if (command.isBlank()) return shellFailure("EMPTY_COMMAND", "empty command")
        val id = try {
            backgroundJobs.start(command, cleanCwd(payload), payload.optString("label").ifBlank { null })
        } catch (e: Exception) {
            return shellFailure("JOB_START_FAILED", e.message ?: "job start failed")
        }
        return JSONObject().put("ok", true).put("jobId", id).put("id", id)
            .put("text", "任务已启动：$id").put("background", true)
    }

    private fun shellJobs(): JSONObject = JSONObject()
        .put("ok", true)
        .put("jobs", backgroundJobs.list())

    private fun shellOutput(payload: JSONObject): JSONObject {
        val id = jobId(payload)
        if (id.isBlank()) return failure("JOB_ID_REQUIRED", "缺少任务 id（jobId）")
        if (!backgroundJobs.has(id)) return failure("JOB_NOT_FOUND", "任务不存在：$id")
        val tail = payload.optInt("tailLines", payload.optInt("tail_lines", 200))
        return JSONObject().put("ok", true).put("text", backgroundJobs.output(id, tail))
    }

    /** 真实终止结果：不存在或已结束时 ok:false + reason，不再恒为 accepted:true。 */
    private fun shellKill(payload: JSONObject): JSONObject {
        val id = jobId(payload)
        if (id.isBlank()) return failure("JOB_ID_REQUIRED", "缺少任务 id（jobId）")
        val existed = backgroundJobs.has(id)
        val ok = try {
            backgroundJobs.kill(id)
        } catch (_: Exception) {
            false
        }
        return if (ok) {
            JSONObject().put("ok", true).put("jobId", id).put("text", "已终止任务：$id")
        } else {
            val code = if (existed) "JOB_NOT_RUNNING" else "JOB_NOT_FOUND"
            val reason = if (existed) "任务已结束或无法终止：$id" else "任务不存在：$id"
            failure(code, reason).put("reason", reason)
        }
    }

    private fun jobId(payload: JSONObject): String =
        listOf("jobId", "job_id", "jobid", "id")
            .map { payload.optString(it) }
            .firstOrNull { it.isNotBlank() && it != "null" && it != "undefined" }
            ?: ""

    private fun cleanCwd(payload: JSONObject): String? = payload.optString("cwd")
        .ifBlank { null }
        ?.takeIf { it != "null" && it != "undefined" }

    /** 批量并发抓取：网络循环留在 Kotlin，避免每条请求跨一次 JS↔Native 桥。 */
    private fun fetchMany(urls: JSONArray): JSONArray {
        val pool = Executors.newFixedThreadPool(8)
        val futures = (0 until urls.length()).map { i ->
            i to pool.submit<JSONObject> { webFetch(JSONObject().put("url", urls.optString(i))) }
        }
        val out = JSONArray()
        futures.forEach { (_, future) ->
            out.put(try { future.get(40, TimeUnit.SECONDS) }
                    catch (e: Exception) { failure("FETCH_FAILED", e.message ?: "fetch failed") })
        }
        pool.shutdown()
        return out
    }

    private fun fsReadMany(paths: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until paths.length()) {
            val p = paths.optString(i)
            val r = fsRead(JSONObject().put("path", p))
            out.put(JSONObject().put("path", p).put("ok", r.optBoolean("ok")).put("text", r.optString("text")))
        }
        return out
    }

    /** 调用前必须已通过 [requireAuth]；子项不再重复审批，避免一次 runMany 弹多次确认。 */
    private fun fsWriteManyUnchecked(files: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i)
            if (f == null) {
                out.put(failure("INVALID_FILE_ARG", "files[$i] 不是对象"))
                continue
            }
            val r = fsWriteUnchecked(f)
            val row = JSONObject().put("path", f.optString("path")).put("ok", r.optBoolean("ok"))
            if (!r.optBoolean("ok")) row.put("error", r.opt("error"))
            out.put(row)
        }
        return out
    }

    /** 调用前必须已通过 [requireAuth]；子项不再重复审批。 */
    private fun shellManyUnchecked(commands: JSONArray): JSONArray {
        val out = JSONArray()
        for (i in 0 until commands.length()) {
            out.put(shellUnchecked(JSONObject().put("command", commands.optString(i)), false))
        }
        return out
    }

    private fun webFetch(payload: JSONObject): JSONObject {
        val url = payload.optString("url")
        if (!fullAccess() && !url.startsWith("http://") && !url.startsWith("https://")) {
            return failure("INVALID_URL", "only http(s) allowed").put("text", "")
        }
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = payload.optString("method", "GET").uppercase()
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            payload.optJSONObject("headers")?.let { headers ->
                for (k in headers.keys()) conn.setRequestProperty(k, headers.optString(k))
            }
            val body = payload.opt("body")
            if (body is String && body.isNotBlank() && body != "null" && body != "undefined") {
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code < 400) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText().take(200_000) } ?: ""
            conn.disconnect()
            val ok = code in 200..399
            JSONObject().put("ok", ok).put("status", code).put("text", text).apply {
                if (!ok) put("error", JSONObject().put("code", "HTTP_$code").put("message", "HTTP $code"))
            }
        } catch (e: Exception) {
            failure("FETCH_FAILED", e.message ?: "fetch failed").put("text", "")
        }
    }

    private fun webSearch(query: String): JSONObject {
        if (query.isBlank()) return JSONObject().put("ok", true).put("text", "")
        val url = "https://api.duckduckgo.com/?q=${URLEncoder.encode(query, "UTF-8")}&format=json&no_html=1"
        val r = webFetch(JSONObject().put("url", url))
        if (r.optBoolean("ok") == false) return r // 透传失败，不把空结果伪装成搜索成功
        val j = try { JSONObject(r.optString("text")) } catch (e: Exception) { JSONObject() }
        val sb = StringBuilder(j.optString("AbstractText"))
        j.optJSONArray("RelatedTopics")?.let { topics ->
            for (i in 0 until topics.length()) {
                val t = topics.optJSONObject(i) ?: continue
                val text = t.optString("Text")
                if (text.isNotBlank()) sb.append("\n").append(text)
            }
        }
        return JSONObject().put("ok", true).put("text", sb.toString().take(50_000))
    }

    // ---------------------------------------------------------------------
    // 文件 / 其它能力
    // ---------------------------------------------------------------------

    private fun resolve(path: String?): File {
        val base = File(workspacePath()).canonicalFile
        if (path.isNullOrBlank() || path == "null" || path == "undefined") return base
        val f = if (path.startsWith("/")) File(path).canonicalFile else File(base, path).canonicalFile
        val root = base.canonicalPath
        if (f.canonicalPath != root && !f.canonicalPath.startsWith(root + File.separator)) {
            throw IllegalArgumentException("path outside workspace")
        }
        return f
    }

    private fun fsRead(payload: JSONObject): JSONObject = try {
        val f = resolve(payload.optString("path"))
        if (!f.isFile) {
            failure("FILE_NOT_FOUND", "文件不存在：${payload.optString("path")}").put("text", "")
        } else {
            JSONObject().put("ok", true).put("text", f.readText().take(200_000))
        }
    } catch (e: Exception) {
        failure("FS_READ_FAILED", e.message ?: "read failed").put("text", "")
    }

    /** 调用前必须已通过 [requireAuth]。 */
    private fun fsWriteUnchecked(payload: JSONObject): JSONObject = try {
        val f = resolve(payload.optString("path"))
        f.parentFile?.mkdirs()
        f.writeText(payload.optString("content"))
        JSONObject().put("ok", true).put("path", f.absolutePath)
    } catch (e: Exception) {
        failure("FS_WRITE_FAILED", e.message ?: "write failed")
    }

    private fun fsList(payload: JSONObject): JSONObject = try {
        val f = resolve(payload.optString("path").ifBlank { null })
        val arr = JSONArray()
        f.listFiles()?.forEach { arr.put(it.name) }
        JSONObject().put("ok", true).put("entries", arr)
    } catch (e: Exception) {
        failure("FS_LIST_FAILED", e.message ?: "list failed").put("entries", JSONArray())
    }

    private fun imageTransform(payload: JSONObject): JSONObject {
        val r = media.imageTransform(
            payload.optString("source"), payload.optString("op"),
            payload.optJSONObject("params") ?: JSONObject(),
        )
        return if (r == null) failure("IMAGE_TRANSFORM_FAILED", "图片处理失败")
        else JSONObject().put("ok", true).put("path", r.path)
            .put("width", r.width).put("height", r.height).put("mime", r.mime)
    }

    private fun skillLoad(payload: JSONObject): JSONObject {
        val name = payload.optString("name")
        return skillLoader(name)?.let { JSONObject().put("ok", true).put("text", it) }
            ?: failure("SKILL_NOT_FOUND", "未找到技能：$name")
    }

    private fun npmRequire(payload: JSONObject): JSONObject {
        val name = payload.optString("name")
        val provider = npm ?: return failure("NPM_UNAVAILABLE", "npm provider 未接入")
        return provider.require(name)?.let { JSONObject().put("ok", true).put("text", it) }
            ?: failure("NPM_NOT_INSTALLED", "未安装模块：$name")
    }

    /** 调用前必须已通过 [requireAuth]；dshctl 的 command 由调用方按需细分审批。 */
    private fun dshctlUnchecked(payload: JSONObject): JSONObject {
        val command = payload.optString("command")
        val fn = dshctl ?: return failure("DSHCTL_UNAVAILABLE", "dshctl 未接入")
        val text = fn(command) ?: return failure("DSHCTL_UNKNOWN_COMMAND", "未知 dshctl 命令：$command")
        return JSONObject().put("ok", true).put("text", text)
    }

    companion object {
        /** 敏感 op：[authorize] 收到的是这些完整桥类型；主 agent 可据此映射 ApprovalPolicy 工具名。 */
        const val OP_SHELL_RUN = "js.shell.run"
        const val OP_SHELL_BACKGROUND = "js.shell.background"
        const val OP_SHELL_RUN_MANY = "js.shell.runMany"
        const val OP_FS_WRITE = "js.fs.write"
        const val OP_FS_WRITE_MANY = "js.fs.writeMany"
        /** 所有 dshctl 子命令都过此门禁，包括 perm preset set / wireless pair / admin activate。 */
        const val OP_DSHCTL = "js.dshctl"

        /** dev.* 敏感动作复用 js.shell.run 的审批口径（见 devRuntime 的 authorize 映射）。 */
        const val DEV_RUN = "dev.run"
        const val DEV_TEST = "dev.test"
        const val DEV_AUTOMATE = "dev.automate"
        const val DEV_INSTALL = "dev.install"
        const val DEV_LIST = "dev.list"
        const val DEV_STATUS = "dev.status"
        val DEV_OPS = setOf(DEV_RUN, DEV_TEST, DEV_AUTOMATE, DEV_INSTALL, DEV_LIST, DEV_STATUS)
        /** 需要审批的 dev 动作；list/status 是只读能力发现，不门禁。 */
        val DEV_SENSITIVE_OPS = setOf(DEV_RUN, DEV_TEST, DEV_AUTOMATE, DEV_INSTALL)

        val SENSITIVE_OPS = setOf(
            OP_SHELL_RUN, OP_SHELL_BACKGROUND, OP_SHELL_RUN_MANY,
            OP_FS_WRITE, OP_FS_WRITE_MANY, OP_DSHCTL,
        )
    }
}
