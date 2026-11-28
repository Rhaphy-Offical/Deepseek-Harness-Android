package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * MCP（Model Context Protocol）外部工具能力的 Android 最小适配。
 *
 * 用 JDK 自带的 [HttpURLConnection] 实现最小 JSON-RPC 2.0 客户端：initialize →
 * tools/list → tools/call。配置只保存在内存中；工具列表按需懒加载并缓存，
 * 模型侧工具名统一前缀为 `mcp_<server>_<tool>`，避免与本地工具重名。
 *
 * 传输支持 `http`（MCP Streamable HTTP，默认）与 `sse`（经典 SSE：读取首条
 * endpoint 事件取得消息地址，再在同一条 GET 流上读取响应）。所有网络调用都带
 * 连接 15s / 读取 30s 超时。
 *
 * ## 宿主接入（P0-3）
 *
 * 1. 在 `DshHostEngine` 构造 `mcpBridge` 后调用 [configureFromPrefs]（或直接用
 *    [configure] 传入 `{name,url,transport,headers}` 数组）完成配置；
 *    随后调用 [refreshToolsAsync] 在后台拉取 tools/list，[schemas] 会随缓存实时更新。
 * 2. 工具分发时引擎原本传 `server = args.optString("server")`，但注入的 schema
 *    不含该字段。本类现在会从工具名 `mcp_<server>_<tool>` 按已配置 server 列表
 *    做最长前缀匹配自行解析 server（server 名允许含下划线），engine 传空串也能工作。
 * 3. [schemas] 把远端 inputSchema 包进 `arguments` 属性，使引擎现有的
 *    `args.optJSONObject("arguments")` 能拿到真实参数；[callTool] 同时兼容
 *    平铺参数与 `{"arguments":{...}}` 包装（若 engine 改为整包转发也可工作）。
 *
 * 所有面向模型的失败都返回结构化 JSON 字符串 `{"ok":false,"error":{"code",...,
 * "message",...}}`，不返回空成功，便于宿主把 `ok:false` 映射为 `isError=true`。
 */
class McpBridge {

    private class Tool(
        val rawName: String,
        val publicName: String,
        val description: String,
        val inputSchema: JSONObject,
    )

    private inner class Session(
        val name: String,
        val url: String,
        val transport: String,
        val headers: Map<String, String>,
    ) {
        var initialized = false
        var toolsLoaded = false
        var tools: List<Tool> = emptyList()
        var sessionId: String? = null
        var nextId = 1
        var endpoint: String? = null
        var sseConnection: HttpURLConnection? = null
        var sseReader: BufferedReader? = null
    }

    private class McpException(message: String) : Exception(message)

    private val sessions = LinkedHashMap<String, Session>()

    // ---- 配置入口 ----

    /**
     * 覆盖当前配置；条目形状为 `{name, url, transport:"sse"|"http", headers?}`。
     * `streamable-http` 作为 `http` 的别名接受；无效条目被忽略，不做网络请求。
     * 配置变化会使工具缓存失效；调用方应随后调用 [refreshToolsAsync] 或 [refreshTools]。
     */
    @Synchronized
    fun configure(servers: JSONArray) {
        closeAll()
        sessions.clear()
        for (i in 0 until servers.length()) {
            val entry = servers.optJSONObject(i) ?: continue
            val name = entry.optString("name").trim()
            val url = entry.optString("url").trim()
            if (name.isEmpty() || !(url.startsWith("http://") || url.startsWith("https://"))) continue
            val input = entry.optString("transport", "http").lowercase()
            val transport: String
            if (input == "sse") {
                transport = "sse"
            } else if (input == "http" || input == "streamable-http" || input.isEmpty()) {
                transport = "http"
            } else {
                continue
            }
            val headers = LinkedHashMap<String, String>()
            entry.optJSONObject("headers")?.let { h ->
                for (key in h.keys()) headers[key] = h.optString(key)
            }
            sessions[name] = Session(name, url, transport, headers)
        }
    }

    /**
     * 从应用私有 SharedPreferences 读取 MCP 服务器配置并接入，供 DshHostEngine 直接调用。
     *
     * - [prefsName] 默认 `dsh_android`，[key] 默认 `mcp_servers`。
     * - 值可以是数组 `[{name,url,...}]`，也可以是含 `mcpServers` / `servers` /
     *   `mcp_servers` 数组字段的对象；与 ACP/DSH 的 `mcpServers` 形状兼容。
     * - 配置成功后自动在后台调用 [refreshToolsAsync]，[schemas] 随后实时包含新工具。
     * @return 是否至少配置了一台有效服务器（无配置/解析失败返回 false 并清空会话）。
     */
    fun configureFromPrefs(
        context: Context,
        key: String = DEFAULT_PREFS_KEY,
        prefsName: String = DEFAULT_PREFS,
    ): Boolean {
        val raw = try {
            context.applicationContext
                .getSharedPreferences(prefsName, Context.MODE_PRIVATE)
                .getString(key, null)
        } catch (_: Exception) {
            null
        }
        return configureFromJson(raw)
    }

    /** [configureFromPrefs] 的无 Context 版本：直接解析偏好值文本。 */
    @Synchronized
    fun configureFromJson(raw: String?): Boolean {
        if (raw.isNullOrBlank()) {
            configure(JSONArray())
            return false
        }
        val parsed = try {
            val trimmed = raw.trim()
            when {
                trimmed.startsWith("[") -> JSONArray(trimmed)
                trimmed.startsWith("{") -> {
                    val obj = JSONObject(trimmed)
                    obj.optJSONArray("mcpServers")
                        ?: obj.optJSONArray("servers")
                        ?: obj.optJSONArray("mcp_servers")
                        ?: JSONArray()
                }
                else -> JSONArray()
            }
        } catch (_: Exception) {
            return false
        }
        configure(parsed)
        refreshToolsAsync()
        return parsed.length() > 0
    }

    /** 返回当前已配置的服务器列表（不暴露 headers 中的凭据）。 */
    @Synchronized
    fun listServers(): JSONArray {
        val out = JSONArray()
        for (s in sessions.values) {
            out.put(JSONObject()
                .put("name", s.name)
                .put("url", s.url)
                .put("transport", s.transport))
        }
        return out
    }

    /**
     * 列出某个服务器的原始工具定义，附带 [Tool.publicName]。
     * 服务器不存在或请求失败时返回空数组（本方法只用于内省，非模型工具入口）。
     */
    @Synchronized
    fun listTools(server: String): JSONArray {
        val session = sessions[server] ?: return JSONArray()
        return try {
            ensureReady(session)
            val out = JSONArray()
            for (t in session.tools) {
                out.put(JSONObject()
                    .put("name", t.rawName)
                    .put("publicName", t.publicName)
                    .put("description", t.description)
                    .put("inputSchema", t.inputSchema))
            }
            out
        } catch (_: Exception) {
            JSONArray()
        }
    }

    // ---- 模型工具入口 ----

    /**
     * 调用工具并返回给模型的文本。名称可以是前缀名（含/不含 `mcp_`）、原始名或
     * 已被引擎去掉 `mcp_` 前缀的 `<server>_<tool>`。server 为空时会从名称按
     * 已配置服务器列表做最长前缀匹配解析（支持服务器名含下划线）。
     *
     * 参数支持两种形状：远端参数平铺，或包在 `arguments` 对象里（本类 [schemas]
     * 注入的形状）；路由字段 `server` / `tool` 不会转发给远端工具。
     */
    @Synchronized
    fun callTool(server: String, name: String, arguments: JSONObject): String {
        val toolName = name.trim()
        val effectiveServer = resolveServer(server, toolName)
            ?: return failure(
                "server_not_configured",
                "MCP 调用失败：未配置服务器 '${server.ifBlank { "<空>" }}'" +
                    if (toolName.isEmpty()) "" else "（工具名 '$toolName'）" + availableServersHint(),
            )
        val session = sessions[effectiveServer]
            ?: return failure("server_not_configured", "MCP 调用失败：未配置服务器 '$effectiveServer'")
        return try {
            ensureReady(session)
            val rawName = resolveRawToolName(session, toolName)
            val result = rpc(session, "tools/call", JSONObject()
                .put("name", rawName)
                .put("arguments", unwrapArguments(arguments)))
            renderResult(result)
        } catch (e: Exception) {
            failure(
                if (e is McpException) "jsonrpc_error" else "tool_call_failed",
                "MCP 调用失败 [${session.name}/$toolName]：${describe(e)}",
            )
        }
    }

    /**
     * 当前工具定义（OpenAI function calling 数组）。只读取缓存，不在 agent 线程做网络；
     * 配置后调用 [refreshToolsAsync] / [refreshTools] 即实时更新，未配置时返回稳定空数组。
     */
    @Synchronized
    fun schemas(): JSONArray {
        val out = JSONArray()
        for (session in sessions.values) {
            for (t in session.tools) out.put(functionSchema(session.name, t))
        }
        return out
    }

    /**
     * 同步拉取所有已配置服务器的 initialize + tools/list 并刷新 [schemas] 缓存。
     * 含网络 IO，应在配置变更时调用，不建议放在每步 `toolSchemas()` 中。
     */
    @Synchronized
    fun refreshTools(): JSONArray {
        for (session in sessions.values) {
            try {
                ensureReady(session)
            } catch (_: Exception) {
                // 单台服务器失败不影响其它服务器；错误在真正调用时由 callTool 报告。
            }
        }
        return schemas()
    }

    /** 后台刷新工具缓存，避免阻塞 agent 线程；失败静默，由调用路径报告。 */
    fun refreshToolsAsync() {
        Thread({
            try {
                refreshTools()
            } catch (_: Exception) {
                // 后台预热失败无需向模型报告。
            }
        }, "mcp-tools-refresh").apply { isDaemon = true }.start()
    }

    /**
     * 通用 MCP JSON-RPC 入口（P2-21）：复用 [McpBridge] 的 session 管理，
     * 带正确自增 id、自定义 headers、Mcp-Session-Id 与 initialize 握手。
     *
     * 返回结构化字符串：成功 `{"ok":true,"result":{...}}`；失败
     * `{"ok":false,"error":{"code","message"}}`。可直接作为 `McpResources` 的
     * `callRpc` lambda 使用，例如 `McpResources(mcpBridge)`。
     */
    @Synchronized
    fun sendRequest(server: String, method: String, params: JSONObject): String {
        val name = server.trim()
        val session = sessions[name]
            ?: return failure("server_not_configured", "MCP 请求失败：未配置服务器 '$name'${availableServersHint()}")
        return try {
            ensureReady(session)
            JSONObject()
                .put("ok", true)
                .put("result", rpc(session, method, params))
                .toString()
        } catch (e: McpException) {
            failure("jsonrpc_error", "MCP 请求失败 [${session.name}/$method]：${describe(e)}")
        } catch (e: Exception) {
            failure("rpc_failed", "MCP 请求失败 [${session.name}/$method]：${describe(e)}")
        }
    }

    /**
     * 从工具名解析 server：依次尝试显式名、完整 `mcp_<server>_<tool>`、引擎已
     * 去掉 `mcp_` 的 `<server>_<tool>`，按已配置 server 名长度降序做最长前缀匹配，
     * 因此 `svc` 与 `svc_ext` 不会互相误判，server 名中的下划线也能正确处理。
     */
    @Synchronized
    fun serverForTool(name: String): String? {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return null
        if (sessions.containsKey(trimmed)) return trimmed
        val sorted = sessions.keys.sortedByDescending { it.length }
        for (server in sorted) {
            val prefixes = LinkedHashSet<String>()
            prefixes.add("$server" + "_")
            prefixes.add("mcp_$server" + "_")
            val normalized = normalizeFragment(server)
            if (normalized != server) {
                prefixes.add("$normalized" + "_")
                prefixes.add("mcp_$normalized" + "_")
            }
            if (prefixes.any { trimmed.startsWith(it) }) return server
        }
        return null
    }

    // ---- 会话生命周期 ----

    private fun ensureReady(session: Session) {
        if (!session.initialized) {
            val params = JSONObject()
                .put("protocolVersion", "2024-11-05")
                .put("capabilities", JSONObject())
                .put("clientInfo", JSONObject().put("name", "dsh-android").put("version", "1.0"))
            try {
                rpc(session, "initialize", params)
            } catch (e: Exception) {
                reset(session)
                throw e
            }
            session.initialized = true
            // 部分服务器要求收到 initialized 通知后才接受 tools/list。
            try {
                sendNotification(session, "notifications/initialized", JSONObject())
            } catch (_: Exception) {
                // 通知无响应体；失败不否定已经成功的 initialize。
            }
        }
        if (!session.toolsLoaded) loadTools(session)
    }

    private fun loadTools(session: Session) {
        val result = try {
            rpc(session, "tools/list", JSONObject())
        } catch (e: Exception) {
            reset(session)
            throw e
        }
        val listed = result.optJSONArray("tools") ?: JSONArray()
        val tools = ArrayList<Tool>()
        for (i in 0 until listed.length()) {
            val t = listed.optJSONObject(i) ?: continue
            val raw = t.optString("name").trim()
            if (raw.isEmpty()) continue
            val original = t.optString("description")
            val description = if (original.isBlank()) {
                "MCP tool '$raw' on server '${session.name}'."
            } else {
                "[MCP server: ${session.name}] $original"
            }
            val schema = t.optJSONObject("inputSchema")
                ?: JSONObject().put("type", "object").put("properties", JSONObject())
            tools.add(Tool(raw, publicName(session.name, raw), description, schema))
        }
        session.tools = tools
        session.toolsLoaded = true
    }

    private fun reset(session: Session) {
        session.initialized = false
        session.toolsLoaded = false
        session.tools = emptyList()
        session.sessionId = null
        session.endpoint = null
        closeStream(session)
    }

    private fun closeStream(session: Session) {
        try {
            session.sseReader?.close()
        } catch (_: Exception) {
            // 关闭失败无需向模型报告。
        }
        try {
            session.sseConnection?.disconnect()
        } catch (_: Exception) {
            // 关闭失败无需向模型报告。
        }
        session.sseReader = null
        session.sseConnection = null
    }

    private fun closeAll() {
        for (session in sessions.values) closeStream(session)
    }

    // ---- JSON-RPC 2.0 / HTTP ----

    private fun rpc(session: Session, method: String, params: JSONObject): JSONObject {
        val id = session.nextId++
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("method", method)
            .put("params", params)
        val response = post(session, payload, true) ?: throw McpException("服务器未返回 JSON-RPC 响应")
        val error = response.optJSONObject("error")
        if (error != null) {
            throw McpException("JSON-RPC ${error.optInt("code")}: ${error.optString("message")}")
        }
        return response.optJSONObject("result") ?: JSONObject()
    }

    private fun sendNotification(session: Session, method: String, params: JSONObject) {
        val payload = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", method)
            .put("params", params)
        post(session, payload, false)
    }

    private fun post(session: Session, payload: JSONObject, expectResponse: Boolean): JSONObject? {
        val endpoint = if (session.transport == "sse") {
            session.endpoint ?: openSse(session)
        } else {
            session.url
        }
        val conn = URL(endpoint).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json, text/event-stream")
            for ((key, value) in session.headers) conn.setRequestProperty(key, value)
            session.sessionId?.let { conn.setRequestProperty("Mcp-Session-Id", it) }

            val bytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
            conn.setFixedLengthStreamingMode(bytes.size)
            conn.outputStream.use { it.write(bytes) }

            val code = conn.responseCode
            conn.getHeaderField("Mcp-Session-Id")?.let { session.sessionId = it }
            val raw = (if (code < 400) conn.inputStream else conn.errorStream)
                ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() } ?: ""
            if (code >= 400) throw McpException("HTTP $code: ${raw.take(400)}")
            if (!expectResponse) return null

            val id = payload.optInt("id", -1)
            return when {
                raw.isNotBlank() && conn.contentType?.contains("text/event-stream", true) == true ->
                    eventData(raw, id)
                raw.isNotBlank() -> JSONObject(raw)
                session.transport == "sse" -> {
                    val reader = session.sseReader ?: throw McpException("SSE 响应流不可用")
                    readEventData(reader, id)
                }
                else -> throw McpException("服务器返回空响应")
            }
        } finally {
            conn.disconnect()
        }
    }

    /** 经典 SSE：读取首条事件取得消息 endpoint，PUT/POST 均发往该地址。 */
    private fun openSse(session: Session): String {
        val conn = URL(session.url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "GET"
            conn.doInput = true
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.setRequestProperty("Accept", "text/event-stream")
            for ((key, value) in session.headers) conn.setRequestProperty(key, value)
            val reader = conn.inputStream.bufferedReader(StandardCharsets.UTF_8)

            var endpoint: String? = null
            var event = ""
            var lines = 0
            while (endpoint == null && lines++ < 200) {
                val line = reader.readLine() ?: break
                if (line.startsWith("event:")) {
                    event = line.removePrefix("event:").trim()
                } else if (line.startsWith("data:")) {
                    val data = line.removePrefix("data:").trim()
                    if (data.isNotEmpty() && (event == "endpoint" || !data.startsWith("{"))) {
                        endpoint = resolveEndpoint(session.url, data)
                    } else {
                        event = ""
                    }
                } else if (line.isEmpty()) {
                    event = ""
                }
            }
            if (endpoint == null) {
                try {
                    reader.close()
                } catch (_: Exception) {
                    // 关闭失败无需向模型报告。
                }
                throw McpException("SSE 连接未提供 endpoint 事件")
            }
            session.sseConnection = conn
            session.sseReader = reader
            session.endpoint = endpoint!!
            return endpoint!!
        } catch (e: Exception) {
            try {
                conn.disconnect()
            } catch (_: Exception) {
                // 关闭失败无需向模型报告。
            }
            throw e
        }
    }

    private fun resolveEndpoint(base: String, data: String): String =
        try {
            URL(URL(base), data).toString()
        } catch (_: Exception) {
            base
        }

    private fun eventData(body: String, id: Int): JSONObject {
        for (line in body.lineSequence()) {
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (!data.startsWith("{")) continue
            val obj = JSONObject(data)
            if (id < 0 || obj.optInt("id", -1) == id) return obj
        }
        throw McpException("SSE 响应中未找到匹配的 JSON-RPC 消息")
    }

    private fun readEventData(reader: BufferedReader, id: Int): JSONObject {
        var lines = 0
        while (true) {
            val line = reader.readLine() ?: throw McpException("SSE 流已关闭")
            if (++lines > 2000) throw McpException("SSE 响应过长")
            if (!line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (!data.startsWith("{")) continue
            val obj = JSONObject(data)
            if (id < 0 || obj.optInt("id", -1) == id) return obj
        }
    }

    // ---- 结果投影与命名 ----

    private fun renderResult(result: JSONObject): String {
        val parts = ArrayList<String>()
        val content = result.optJSONArray("content")
        if (content != null) {
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                when (block.optString("type")) {
                    "text" -> parts.add(block.optString("text"))
                    "image" -> parts.add("[图片：${block.optString("mimeType", "image")}，base64 数据已省略]")
                    "audio" -> parts.add("[音频：${block.optString("mimeType", "audio")}，base64 数据已省略]")
                    "resource" -> parts.add("[内嵌资源：${block.optJSONObject("resource")?.optString("uri") ?: ""}]")
                    "resource_link" -> parts.add("[资源链接：${block.optString("name")} (${block.optString("uri")})]")
                    else -> parts.add("[MCP 内容块：${block.optString("type")}]")
                }
            }
        }
        if (parts.isEmpty()) {
            val structured = result.opt("structuredContent")
            if (structured != null && structured !== JSONObject.NULL) parts.add(structured.toString())
        }
        if (parts.isEmpty()) return failure("empty_result", "MCP 工具未返回任何内容")
        val text = parts.joinToString("\n").take(MAX_RESULT_CHARS)
        if (result.optBoolean("isError")) return failure("tool_error", "MCP 工具返回错误：$text")
        return text
    }

    /** 与 DSH 原版一致的前缀命名；字符替换或截断时附身份哈希避免碰撞。 */
    private fun publicName(server: String, raw: String): String {
        val joined = "mcp_${server}_${raw}"
        val normalized = normalizeFragment(joined)
        if (normalized == joined && normalized.length <= MAX_NAME_LENGTH) return normalized
        val hash = try {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$server\u0000$raw".toByteArray(StandardCharsets.UTF_8))
            digest.take(4).joinToString("") { Integer.toHexString(it.toInt() and 0xff).padStart(2, '0') }
        } catch (_: Exception) {
            "00000000"
        }
        val keep = (MAX_NAME_LENGTH - hash.length - 1).coerceAtLeast(0)
        return "${normalized.take(keep)}_$hash"
    }

    private fun normalizeFragment(value: String): String = value.replace(Regex("[^A-Za-z0-9_-]"), "_")

    private fun resolveServer(provided: String, name: String): String? {
        val explicit = provided.trim()
        if (explicit.isNotEmpty() && sessions.containsKey(explicit)) return explicit
        val parsed = serverForTool(name)
        if (parsed != null) return parsed
        // 兜底：名称过长被 publicName 截断时，用已缓存的工具定义反查。
        for (session in sessions.values) {
            if (session.tools.any { it.publicName == name || it.rawName == name }) return session.name
        }
        return null
    }

    private fun resolveRawToolName(session: Session, name: String): String {
        session.tools.firstOrNull { it.publicName == name || it.rawName == name }?.let { return it.rawName }
        var raw = if (name.startsWith("mcp_")) name.removePrefix("mcp_") else name
        val prefix = session.name + "_"
        if (raw.startsWith(prefix)) raw = raw.removePrefix(prefix)
        val normalizedPrefix = normalizeFragment(session.name) + "_"
        if (raw.startsWith(normalizedPrefix)) raw = raw.removePrefix(normalizedPrefix)
        return raw
    }

    /** 兼容平铺参数与 `arguments` 包装；路由字段不转发给远端工具。 */
    private fun unwrapArguments(args: JSONObject): JSONObject {
        val inner = args.optJSONObject("arguments") ?: return args
        val out = JSONObject()
        for (key in inner.keys()) out.put(key, inner.opt(key))
        return out
    }

    /**
     * 注入给模型的 schema：远端 inputSchema 放进 `arguments`，因为引擎分发读取的是
     * `args.optJSONObject("arguments")`。[callTool] 也接受平铺参数，便于 engine 改用整包转发。
     */
    private fun functionSchema(server: String, tool: Tool): JSONObject {
        val remote = normalizeSchema(tool.inputSchema)
        val argsSchema = JSONObject()
            .put("type", "object")
            .put("properties", remote.optJSONObject("properties") ?: JSONObject())
            .put("description", "Arguments for MCP tool '${tool.rawName}' on server '$server'.")
        val required = remote.optJSONArray("required") ?: JSONArray()
        if (required.length() > 0) argsSchema.put("required", required)
        val parameters = JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("arguments", argsSchema)
                .put("server", JSONObject().put("type", "string")
                    .put("description", "Optional MCP server name; normally inferred from the tool name."))
                .put("tool", JSONObject().put("type", "string")
                    .put("description", "Optional remote tool name; normally inferred from the tool name.")))
            .put("required", JSONArray().put("arguments"))
        return JSONObject()
            .put("type", "function")
            .put("function", JSONObject()
                .put("name", tool.publicName)
                .put("description", tool.description)
                .put("parameters", parameters))
    }

    private fun normalizeSchema(schema: JSONObject): JSONObject {
        val obj = if (schema.optString("type") == "object") schema else JSONObject()
        if (!obj.has("type")) obj.put("type", "object")
        if (!obj.has("properties")) obj.put("properties", JSONObject())
        return obj
    }

    private fun availableServersHint(): String {
        val names = ArrayList<String>()
        for (s in sessions.values) names.add(s.name)
        return "；可用服务器：${names.sorted().joinToString(", ").ifBlank { "(无)" }}"
    }

    /** 统一结构化失败，便于宿主 `ok:false` → `isError=true`（P0-4）。 */
    private fun failure(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))
        .put("message", message)
        .toString()

    private fun describe(e: Exception): String =
        e.message?.take(400)?.ifBlank { e.javaClass.simpleName } ?: e.javaClass.simpleName

    companion object {
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_NAME_LENGTH = 64
        private const val MAX_RESULT_CHARS = 50_000

        const val DEFAULT_PREFS = "dsh_android"
        const val DEFAULT_PREFS_KEY = "mcp_servers"
    }
}
