package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject

/**
 * 补齐 DSH 已有、但设备宿主尚未实现的三个 MCP resource 工具。
 *
 * 与 DSH 的 `@deepseek-ai/dsh-mcp-resources` 保持一致：工具名为
 * `list_mcp_resources`、`list_mcp_resource_templates`、`read_mcp_resource`，
 * 分别对应 JSON-RPC 方法 `resources/list`、`resources/templates/list`、`resources/read`。
 * 本类不自己发网络请求：优先用 [McpBridge.sendRequest] 复用其 session（正确的自增 id、
 * 自定义 headers、Mcp-Session-Id、initialize 握手），也可由宿主注入等价的 [callRpc]。
 * [listServers] 返回 `[{"name":...}]`，仅用于校验 server 并给出可读的可用服务器列表。
 *
 * 所有失败都返回结构化 JSON `{"ok":false,"error":{"code","message"}}`，
 * 便于宿主按 `ok:false` 设置 `isError=true`（P0-4）；成功仍返回可读文本。
 * [schemas] 返回的 OpenAI function calling 数组可直接追加到 DshHostEngine.toolSchemas()。
 */
class McpResources(
    private val listServers: () -> JSONArray,
    private val callRpc: (String, String, JSONObject) -> String,
) {

    /** 推荐接入方式：`McpResources(mcpBridge)`，RPC 直接复用 bridge 的会话管理。 */
    constructor(bridge: McpBridge) : this(
        { bridge.listServers() },
        { server, method, params -> bridge.sendRequest(server, method, params) },
    ) {
        boundBridge = bridge
    }

    /**
     * 兼容现有 `McpResources({...}, {...})` 构造：主 agent 只需在构造后调用一次
     * `mcpResources.bindBridge(mcpBridge)`，即可让 RPC 改走 bridge 的 session，
     * 不必依赖旧引擎里自建连接、固定 id=1 的转发实现。
     */
    private var boundBridge: McpBridge? = null

    fun bindBridge(bridge: McpBridge) {
        boundBridge = bridge
    }

    /** 三个工具完整定义；参数名/描述/required 与 DSH tool-catalog 一致。 */
    fun schemas(): JSONArray {
        val listProps = JSONObject()
            .put("server", str("Configured MCP server name."))
            .put("cursor", str("Continuation cursor returned by this server."))
        val readProps = JSONObject()
            .put("server", str("Configured MCP server name."))
            .put("uri", str("Resource URI to read."))
        return JSONArray()
            .put(fn("list_mcp_resources", "List resources available from an MCP server.",
                listProps, req("server")))
            .put(fn("list_mcp_resource_templates", "List parameterized resource URI templates from an MCP server.",
                listProps, req("server")))
            .put(fn("read_mcp_resource",
                "Read an MCP resource by URI from the named server. Use a listed URI or an expanded resource template.",
                readProps, req("server", "uri")))
    }

    /** 执行入口：未知工具、参数缺失、服务器未配置或 RPC 失败都返回结构化失败。 */
    fun handle(name: String, args: JSONObject): String = try {
        when (name) {
            "list_mcp_resources" -> list(name, "resources/list", args)
            "list_mcp_resource_templates" -> list(name, "resources/templates/list", args)
            "read_mcp_resource" -> read(name, args)
            else -> failure("unknown_tool", "MCP 资源工具失败：未知工具 $name" +
                "（可用：list_mcp_resources、list_mcp_resource_templates、read_mcp_resource）")
        }
    } catch (e: Exception) {
        failure("handle_failed", "MCP 资源工具失败 [$name]：${describe(e)}")
    }

    private fun list(tool: String, method: String, args: JSONObject): String {
        val server = args.optString("server").trim()
        if (server.isEmpty()) {
            return failure("missing_server", "$tool 失败：缺少 server（已配置的 MCP 服务器名称）")
        }
        unavailable(tool, server)?.let { return it }
        val params = JSONObject()
        val cursor = args.optString("cursor")
        if (cursor.isNotBlank()) params.put("cursor", cursor)
        return invoke(server, method, params)
    }

    private fun read(tool: String, args: JSONObject): String {
        val server = args.optString("server").trim()
        if (server.isEmpty()) {
            return failure("missing_server", "$tool 失败：缺少 server（已配置的 MCP 服务器名称）")
        }
        unavailable(tool, server)?.let { return it }
        val uri = args.optString("uri").trim()
        if (uri.isEmpty()) {
            return failure("missing_uri", "$tool 失败：缺少 uri（可用 list_mcp_resources 或资源模板展开得到）")
        }
        return invoke(server, "resources/read", JSONObject().put("uri", uri))
    }

    /** listServers() 失败时不阻断调用，交由 callRpc 报告具体错误。 */
    private fun unavailable(tool: String, server: String): String? {
        val servers = try {
            boundBridge?.listServers() ?: listServers()
        } catch (_: Exception) {
            return null
        }
        val names = ArrayList<String>()
        for (i in 0 until servers.length()) {
            val entry = servers.optJSONObject(i) ?: continue
            val n = entry.optString("name").trim()
            if (n == server) return null
            if (n.isNotEmpty()) names.add(n)
        }
        val available = names.sorted().joinToString(", ").ifBlank { "(无)" }
        return failure("server_not_configured", "$tool 失败：未配置 MCP 服务器 '$server'；可用服务器：$available")
    }

    /** [params] 只含该 RPC 方法的参数（cursor / uri），server 由 [callRpc] 的第一个参数传入。 */
    private fun invoke(server: String, method: String, params: JSONObject): String {
        val raw = boundBridge?.sendRequest(server, method, params) ?: callRpc(server, method, params)
        if (raw.isBlank()) return failure("empty_response", "MCP 服务器 $server 未返回内容")
        return render(server, raw)
    }

    /** 同时识别 `{ok:true,result}`（McpBridge.sendRequest）、原生 JSON-RPC 与纯文本。 */
    private fun render(server: String, raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) return failure("empty_response", "MCP 服务器 $server 未返回内容")
        return try {
            val parsed: Any? = when {
                text.startsWith("{") -> JSONObject(text)
                text.startsWith("[") -> JSONArray(text)
                else -> null
            }
            if (parsed is JSONObject) {
                // McpBridge.sendRequest 的结构化信封。
                if (parsed.has("ok") && !parsed.optBoolean("ok")) {
                    val error = parsed.optJSONObject("error")
                    val code = error?.optString("code").takeUnless { it.isNullOrBlank() } ?: "rpc_failed"
                    val message = error?.optString("message")
                        ?.takeUnless { it.isNullOrBlank() }
                        ?: parsed.optString("message").takeUnless { it.isBlank() }
                        ?: "未知错误"
                    return failure(code, "MCP 资源请求失败 [$server]：${message}")
                }
                if (parsed.has("ok") && parsed.optBoolean("ok")) {
                    val result = parsed.opt("result")
                    if (result == null || result === JSONObject.NULL || result == "") {
                        return failure("empty_result", "MCP 服务器 $server 的响应缺少 result")
                    }
                    return renderPayload(server, result)
                }
                // 兼容旧适配器的原生 JSON-RPC 响应。
                val error = parsed.optJSONObject("error")
                if (error != null) {
                    return failure("jsonrpc_error",
                        "MCP 资源请求失败 [$server]：JSON-RPC ${error.optInt("code")}：${error.optString("message")}")
                }
                if (parsed.has("result")) {
                    val result = parsed.opt("result")
                    if (result == null || result === JSONObject.NULL) {
                        return failure("empty_result", "MCP 服务器 $server 的响应缺少 result")
                    }
                    return renderPayload(server, result)
                }
            }
            if (parsed != null) return renderPayload(server, parsed)
            // 纯文本：旧适配器把 HTTP/传输错误渲染成文本，按失败处理，避免空成功。
            if (text.contains("失败") || text.contains("错误") || text.startsWith("MCP ")) {
                failure("rpc_failed", text.take(MAX_RESULT_CHARS))
            } else {
                ("MCP server: $server\n" + text).take(MAX_RESULT_CHARS)
            }
        } catch (e: Exception) {
            failure("render_failed", "MCP 资源结果解析失败 [$server]：${describe(e)}")
        }
    }

    /** 把 RPC 结果投影成可读文本：JSON 美化、二进制 blob 打码、附加 server 标识并限长。 */
    private fun renderPayload(server: String, value: Any): String {
        redactBlobs(value)
        return ("MCP server: $server\n" + pretty(value)).take(MAX_RESULT_CHARS)
    }

    /** 与 DSH renderResourceResult 一致：保留二进制长度描述，不把 base64 塞进模型历史。 */
    private fun redactBlobs(value: Any?) {
        when (value) {
            is JSONObject -> for (key in value.keys()) {
                val item = value.opt(key)
                if (key == "blob" && item is String) {
                    value.put(key, "[binary resource: ${item.length} base64 characters; available to programmatic callers]")
                } else {
                    redactBlobs(item)
                }
            }
            is JSONArray -> for (i in 0 until value.length()) redactBlobs(value.opt(i))
        }
    }

    private fun pretty(value: Any): String = when (value) {
        is JSONObject -> value.toString(2)
        is JSONArray -> value.toString(2)
        else -> value.toString()
    }

    private fun fn(name: String, desc: String, properties: JSONObject, required: JSONArray): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", properties).put("required", required)))

    private fun req(vararg names: String): JSONArray = JSONArray().apply { names.forEach { put(it) } }

    private fun str(desc: String): JSONObject =
        JSONObject().put("type", "string").put("description", desc)

    /** 统一结构化失败，与 McpBridge.callTool/sendRequest 同一形状（P0-4）。 */
    private fun failure(code: String, message: String): String = JSONObject()
        .put("ok", false)
        .put("error", JSONObject().put("code", code).put("message", message))
        .put("message", message)
        .toString()

    private fun describe(e: Exception): String =
        e.message?.take(200)?.ifBlank { e.javaClass.simpleName } ?: e.javaClass.simpleName

    companion object {
        private const val MAX_RESULT_CHARS = 50_000
    }
}
