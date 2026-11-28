package ai.deepseek.dsh.android.host

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * DSH 多 provider / 模型目录的移动端实现（对应原版的 `llm.providers` /
 * `llm.models` / `llm.discoverModels` 与 `llm-pi-ai.providers` 配置）。
 *
 * 分工：本类只负责“目录 + 配置”，**不持有任何明文密钥**。
 * - [resolve] 只返回凭据引用名 `apiKeyRef`（如 `DEEPSEEK_API_KEY`），
 *   调用方（DshHostEngine）再用自己的凭据仓库取出密钥；
 * - [configureProvider] 会主动删除 `values` 中的 `apiKey`，不写明文进偏好、
 *   不回显、不写日志。明文仍由 `credentials.set` 走引擎的私有偏好。
 *
 * 返回形状严格对齐 bundle 里的 zod schema（0.1.1 / 0.2.2）：
 * `configurableProviderViewSchema`、`modelProviderGroupSchema`、
 * `modelCatalogFailureSchema`、`discoveredModelViewSchema`。
 */
class LlmProviderRegistry(private val context: Context) {

    private data class ProviderDef(
        val id: String,
        val displayName: String,
        val settingsNs: String,
        val settingsPath: List<String>,
        val baseURL: String,
        val apiKeyRef: String,
        val api: String,
        val declared: Boolean,
        val builtIn: Boolean,
        val models: List<JSONObject>,
    ) {
        /** settingsNs 中尚无可用端点时视为未激活，UI 不应将其当作可推理路由。 */
        val active: Boolean get() = baseURL.isNotBlank()
    }

    companion object {
        private const val TAG = "LlmProviderRegistry"
        private const val PREFS_NAME = "dsh_llm_providers"
        private const val KEY_CONFIGS = "configs"
        private const val MAX_BODY_CHARS = 1_000_000

        const val NS_DEEPSEEK = "llm-deepseek"
        const val NS_PI_AI = "llm-pi-ai"
        const val PROVIDER_DEEPSEEK = "deepseek-official"
        const val PROVIDER_OPENAI = "openai-compatible"
        const val DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1"
        const val DEEPSEEK_KEY_REF = "DEEPSEEK_API_KEY"
        private const val DEFAULT_API = "openai-completions"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ---- 公共 API ----

    /**
     * `llm.providers` 的行数组。调用方需包一层 `{providers: <返回值>}` 才是 wire value。
     */
    @Synchronized
    fun providers(): JSONArray {
        val arr = JSONArray()
        allProviders().forEach { p ->
            arr.put(JSONObject()
                .put("provider", p.id)
                .put("displayName", p.displayName)
                .put("settingsNs", p.settingsNs)
                .put("settingsPath", JSONArray().also { path -> p.settingsPath.forEach { path.put(it) } })
                .put("active", p.active)
                .put("declared", p.declared))
        }
        return arr
    }

    /** `llm.models` 的 value：`{groups:[...],failures:[...]}`。 */
    @Synchronized
    fun models(): JSONObject {
        val groups = JSONArray()
        val failures = JSONArray()
        allProviders().forEach { p ->
            if (!p.active) return@forEach
            if (p.models.isEmpty()) {
                failures.put(JSONObject()
                    .put("id", p.id)
                    .put("name", p.displayName)
                    .put("message", "尚未配置模型目录"))
                return@forEach
            }
            val models = JSONArray()
            p.models.forEach { models.put(JSONObject(it.toString())) }
            groups.put(JSONObject()
                .put("id", p.id)
                .put("name", p.displayName)
                .put("models", models))
        }
        return JSONObject().put("groups", groups).put("failures", failures)
    }

    /**
     * OpenAI 兼容端点探测：GET `<baseURL>/models`，15s 连接 / 30s 读取超时。
     * 任何失败都返回 `{models:[],error:"..."}`；绝不抛异常，绝不回显 apiKey。
     */
    fun discover(baseURL: String, apiKey: String): JSONObject {
        val endpoint = baseURL.trim()
        if (endpoint.isBlank()) return discoveryFailure("baseURL 为空")
        var conn: HttpURLConnection? = null
        try {
            conn = URL(endpoint.trimEnd('/') + "/models").openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("Accept", "application/json")
            if (apiKey.isNotBlank()) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim())
            }
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            val code = conn.responseCode
            if (code !in 200..299) {
                return discoveryFailure("HTTP $code${readBody(conn, code).take(160).let { if (it.isBlank()) "" else ": $it" }}")
            }
            val out = JSONArray()
            collectModels(readBody(conn, code), out)
            return JSONObject().put("models", out)
        } catch (e: Exception) {
            return discoveryFailure(e.message ?: "模型探测失败")
        } finally {
            if (conn != null) try { conn.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * 把模型 id 解析成可直接发起推理的路由。返回的 `apiKeyRef` 是引用名，
     * 调用方必须再用自己的凭据仓库换取明文；本方法永不返回密钥本身。
     * model 为空时返回 null；未知模型由已激活的自定义 provider 或内置官方路由承接。
     */
    @Synchronized
    fun resolve(model: String): JSONObject? {
        val id = model.trim()
        if (id.isBlank()) return null
        val list = allProviders()
        val target = list.firstOrNull { p -> p.models.any { it.optString("id") == id } }
            ?: list.firstOrNull { it.active && !it.builtIn }
            ?: list.firstOrNull { it.builtIn }
            ?: return null
        return JSONObject()
            .put("baseURL", target.baseURL.trimEnd('/'))
            .put("apiKeyRef", target.apiKeyRef)
            .put("model", id)
            .put("provider", target.id)
    }

    /**
     * 按 settings namespace 写入应用私有偏好。支持：
     * - [NS_DEEPSEEK]：`baseURL` / `apiKeyEnv` / `models` 覆盖内置官方路由；
     * - [NS_PI_AI]：`{providers:{<id>:{...}}}` 或单个 provider 配置对象。
     *
     * `values` 里若带 `apiKey` 会被直接丢弃：配置只保存引用名，明文由
     * `credentials.set` 负责。返回 false 仅表示写入失败。
     */
    @Synchronized
    fun configureProvider(namespace: String, values: JSONObject): Boolean {
        return try {
            when (namespace.trim()) {
                NS_DEEPSEEK -> configureDeepSeek(values)
                else -> configurePiAi(values, namespace.trim().ifBlank { NS_PI_AI })
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "configureProvider failed: ${e.message}")
            false
        }
    }

    // ---- 目录构建 ----

    private fun allProviders(): List<ProviderDef> {
        val stored = loadConfigs()
        val result = mutableListOf<ProviderDef>()

        val official = stored.optJSONObject(PROVIDER_DEEPSEEK)
        val officialModels = normalizeModels(official?.optJSONArray("models"))
        result += ProviderDef(
            id = PROVIDER_DEEPSEEK,
            displayName = "DeepSeek",
            settingsNs = NS_DEEPSEEK,
            settingsPath = emptyList(),
            baseURL = nonBlank(official?.optString("baseURL")) ?: DEEPSEEK_BASE_URL,
            apiKeyRef = nonBlank(official?.optString("apiKeyRef")) ?: DEEPSEEK_KEY_REF,
            api = DEFAULT_API,
            declared = true,
            builtIn = true,
            models = if (officialModels.isNotEmpty()) officialModels else builtinDeepSeekModels(),
        )

        val keys = stored.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (key == PROVIDER_DEEPSEEK) continue
            val cfg = stored.optJSONObject(key) ?: continue
            val id = nonBlank(cfg.optString("provider")) ?: key
            result += ProviderDef(
                id = id,
                displayName = nonBlank(cfg.optString("displayName")) ?: id,
                settingsNs = nonBlank(cfg.optString("settingsNs")) ?: NS_PI_AI,
                settingsPath = stringList(cfg.optJSONArray("settingsPath")).ifEmpty { listOf("providers", id) },
                baseURL = (nonBlank(cfg.optString("baseURL")) ?: "").trimEnd('/'),
                apiKeyRef = nonBlank(cfg.optString("apiKeyRef")) ?: defaultKeyRef(id),
                api = nonBlank(cfg.optString("api")) ?: DEFAULT_API,
                declared = cfg.optBoolean("declared", false),
                builtIn = false,
                models = normalizeModels(cfg.optJSONArray("models")),
            )
        }
        return result
    }

    /** 内置官方模型目录；reasoning 形状对齐 modelReasoningSchema。 */
    private fun builtinDeepSeekModels(): List<JSONObject> = listOf(
        JSONObject()
            .put("id", "deepseek-chat")
            .put("name", "DeepSeek Chat")
            .put("description", "通用对话模型"),
        JSONObject()
            .put("id", "deepseek-reasoner")
            .put("name", "DeepSeek Reasoner")
            .put("description", "深度推理模型")
            .put("reasoning", JSONObject()
                .put("efforts", JSONArray().put(JSONObject()
                    .put("id", "high").put("name", "高")))
                .put("defaultEffort", "high")),
    )

    // ---- 配置持久化 ----

    private fun loadConfigs(): JSONObject {
        val raw = prefs.getString(KEY_CONFIGS, "") ?: ""
        if (raw.isBlank()) return JSONObject()
        return try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
    }

    private fun saveConfigs(configs: JSONObject) {
        prefs.edit().putString(KEY_CONFIGS, configs.toString()).apply()
    }

    private fun configureDeepSeek(values: JSONObject) {
        val configs = loadConfigs()
        val current = configs.optJSONObject(PROVIDER_DEEPSEEK) ?: JSONObject()
        nonBlank(values.optString("baseURL"))?.let { current.put("baseURL", it.trim().trimEnd('/')) }
        nonBlank(values.optString("apiKeyEnv"), values.optString("apiKeyRef"))?.let { current.put("apiKeyRef", it) }
        val models = normalizeModels(values.optJSONArray("models"))
        if (models.isNotEmpty()) current.put("models", JSONArray().also { models.forEach { m -> it.put(m) } })
        current.remove("apiKey")
        configs.put(PROVIDER_DEEPSEEK, current)
        saveConfigs(configs)
    }

    private fun configurePiAi(values: JSONObject, namespace: String) {
        val configs = loadConfigs()
        var cfg: JSONObject
        val providerId: String
        val nested = values.optJSONObject("providers")
        if (nested != null) {
            val requested = nonBlank(values.optString("provider"), values.optString("id"))
            val firstKey = firstKey(nested)
            providerId = requested?.takeIf { nested.has(it) } ?: requested ?: firstKey ?: PROVIDER_OPENAI
            cfg = nested.optJSONObject(providerId)?.let { JSONObject(it.toString()) } ?: JSONObject()
        } else {
            cfg = JSONObject(values.toString())
            providerId = nonBlank(values.optString("provider"), values.optString("id")) ?: PROVIDER_OPENAI
        }
        // 明文密钥绝不入库、不回显：只保留引用名。
        cfg.remove("apiKey")
        cfg.remove("apiKeySecret")

        val keyRef = nonBlank(cfg.optString("apiKeyEnv"), cfg.optString("apiKeyRef"))
            ?: defaultKeyRef(providerId)
        val path = JSONArray().put("providers").put(providerId)
        val stored = JSONObject()
            .put("provider", providerId)
            .put("displayName", nonBlank(cfg.optString("displayName"), cfg.optString("name")) ?: providerId)
            .put("settingsNs", namespace)
            .put("settingsPath", path)
            .put("baseURL", (nonBlank(cfg.optString("baseURL")) ?: "").trim().trimEnd('/'))
            .put("api", nonBlank(cfg.optString("api")) ?: DEFAULT_API)
            .put("apiKeyRef", keyRef)
            .put("declared", cfg.optBoolean("declared", false))
            .put("models", JSONArray().also { arr ->
                normalizeModels(cfg.optJSONArray("models")).forEach { arr.put(it) }
            })
        configs.put(providerId, stored)
        saveConfigs(configs)
    }

    // ---- 模型探测解析 ----

    /** 兼容 OpenAI `{"data":[...]}`、裸数组以及 `{"models":[...]}` 三种返回。 */
    private fun collectModels(body: String, out: JSONArray) {
        val parsed: Any = try {
            JSONObject(body)
        } catch (_: Exception) {
            try { JSONArray(body) } catch (_: Exception) { return }
        }
        val rows = when (parsed) {
            is JSONObject -> parsed.optJSONArray("data") ?: parsed.optJSONArray("models") ?: JSONArray()
            is JSONArray -> parsed
            else -> JSONArray()
        }
        for (i in 0 until rows.length()) {
            val row = rows.opt(i) ?: continue
            val id: String
            val name: String
            val source: JSONObject
            if (row is String) {
                id = row.trim()
                if (id.isBlank()) continue
                name = id
                source = JSONObject().put("id", id)
            } else if (row is JSONObject) {
                source = row
                id = nonBlank(row.optString("id"), row.optString("name"))?.trim() ?: continue
                name = nonBlank(row.optString("name")) ?: id
            } else continue

            val model = JSONObject().put("id", id).put("name", name)
            positiveInt(source, "contextWindow", "context_window", "maxContextLength")?.let {
                model.put("contextWindow", it)
            }
            positiveInt(source, "maxTokens", "max_tokens", "maxOutputTokens")?.let {
                model.put("maxTokens", it)
            }
            out.put(model)
        }
    }

    private fun readBody(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream ?: return ""
        BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
            val sb = StringBuilder()
            val buf = CharArray(4096)
            while (sb.length < MAX_BODY_CHARS) {
                val n = reader.read(buf)
                if (n == -1) break
                sb.append(buf, 0, n)
            }
            return sb.toString()
        }
    }

    private fun discoveryFailure(message: String): JSONObject = JSONObject()
        .put("models", JSONArray())
        .put("error", redact(message).take(300).ifBlank { "模型探测失败" })

    /** 错误信息可能含端点回显的 Authorization 头，统一脱敏后再返回。 */
    private fun redact(message: String): String {
        var s = message.replace('\n', ' ').replace('\r', ' ').trim()
        val marker = s.indexOf("Bearer ", ignoreCase = true)
        if (marker >= 0) {
            s = s.substring(0, marker) + "Bearer <redacted>" +
                s.substring((marker + 7).coerceAtMost(s.length))
        }
        return s.replace(Regex("sk-[A-Za-z0-9_\\-]{8,}"), "<redacted>")
    }

    // ---- 小工具 ----

    /** 归一化模型目录为 modelCatalogModelSchema；过滤掉没有 id 的脏行。 */
    private fun normalizeModels(array: JSONArray?): List<JSONObject> {
        if (array == null) return emptyList()
        val out = mutableListOf<JSONObject>()
        for (i in 0 until array.length()) {
            val row = array.opt(i) ?: continue
            val id: String
            val name: String
            val source: JSONObject
            if (row is String) {
                id = row.trim()
                if (id.isBlank()) continue
                name = id
                source = JSONObject().put("id", id)
            } else if (row is JSONObject) {
                source = row
                id = nonBlank(row.optString("id"), row.optString("name"))?.trim() ?: continue
                name = nonBlank(row.optString("name")) ?: id
            } else continue

            val model = JSONObject().put("id", id).put("name", name)
            nonBlank(source.optString("description"))?.let { model.put("description", it) }
            reasoningView(source.optJSONObject("reasoning"))?.let { model.put("reasoning", it) }
            positiveInt(source, "contextWindow", "context_window")?.let { model.put("contextWindow", it) }
            positiveInt(source, "maxTokens", "max_tokens")?.let { model.put("maxTokens", it) }
            out += model
        }
        return out
    }

    private fun reasoningView(src: JSONObject?): JSONObject? {
        if (src == null) return null
        val efforts = src.optJSONArray("efforts") ?: return null
        val out = JSONArray()
        for (i in 0 until efforts.length()) {
            val e = efforts.optJSONObject(i) ?: continue
            val id = nonBlank(e.optString("id"), e.optString("name"))?.trim() ?: continue
            val row = JSONObject().put("id", id).put("name", nonBlank(e.optString("name")) ?: id)
            nonBlank(e.optString("description"))?.let { row.put("description", it) }
            out.put(row)
        }
        if (out.length() == 0) return null
        val result = JSONObject().put("efforts", out)
        nonBlank(src.optString("defaultEffort"))?.let { result.put("defaultEffort", it) }
        return result
    }

    private fun positiveInt(source: JSONObject, vararg keys: String): Int? {
        for (key in keys) {
            val value = source.opt(key) ?: continue
            val n = when (value) {
                is Number -> value.toLong()
                is String -> value.toLongOrNull() ?: continue
                else -> continue
            }
            if (n > 0 && n <= Int.MAX_VALUE) return n.toInt()
        }
        return null
    }

    private fun stringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        val out = mutableListOf<String>()
        for (i in 0 until array.length()) {
            nonBlank(array.optString(i))?.let { out += it }
        }
        return out
    }

    private fun firstKey(obj: JSONObject): String? {
        val keys = obj.keys()
        return if (keys.hasNext()) keys.next() else null
    }

    private fun nonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun defaultKeyRef(providerId: String): String =
        providerId.uppercase(java.util.Locale.US).replace(Regex("[^A-Z0-9]+"), "_")
            .trim('_').ifBlank { "CUSTOM" } + "_API_KEY"
}
