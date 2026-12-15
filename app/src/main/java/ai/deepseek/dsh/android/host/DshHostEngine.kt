package ai.deepseek.dsh.android.host

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 设备内 DSH 宿主的“真实”业务引擎。
 *
 * 部署的前端是 0.1.1-rc.2：52 个 unary RPC 使用点号命名（session.create 等），
 * 两条长连接是 SSE（/api/events.mux、/api/events.host）。本引擎按该契约实现
 * 会话、工作区、模型目录、目录浏览以及一个直连 OpenAI 兼容端点的轻量 agent，
 * 使“新建会话 → 输入 → 发送 → 看到回复”在设备内闭环。
 */
internal class DshHostEngine(private val context: Context) {

    class RpcException(val code: String, message: String) : Exception(message)

    data class Session(
        var id: String,
        var updatedAt: Long,
        var running: Boolean = false,
        var blank: Boolean = true,
        var cwd: String? = null,
        var agentPreset: String? = null,
        var title: String? = null,
        var seq: Int = 0,
        var turn: Int = 0,
        var summary: String? = null,
        var parentId: String? = null,
        val events: MutableList<JSONObject> = mutableListOf(),
    )

    private val stateFile = java.io.File(context.filesDir, "dsh-host-state.json")
    private val sessions = LinkedHashMap<String, Session>()

    /** 最近发生动作（创建/提问/工具调用）的会话，悬浮窗优先显示它。 */
    @Volatile
    private var activeSessionId: String? = null
    private val workspaceId = "mobile"
    /** 当前工作区目录：用户在系统文件夹选择器中选定的真实移动端目录。 */
    private fun workspacePath(): String = DirectoryPicker.selectedPath() ?: "/storage/emulated/0"
    private val workspaceCreatedAt = "2026-01-01T00:00:00.000Z"

    /**
     * 多工作区包含检查：一次调用内取全部已授权（SAF）根的 canonical 快照，
     * 路径命中任一根即通过；无授权根、越界或符号链接逃逸一律 fail-closed。
     * 与 ExtraTools.kt 的 insideWorkspaceCanonical 判定规则一致（含分隔符边界）。
     */
    private fun authorizedRootCanonicals(): List<String> =
        DirectoryPicker.authorizedPaths().mapNotNull { root ->
            try { java.io.File(root).canonicalPath } catch (_: Exception) { null }
        }

    private fun insideAnyCanonical(path: String, rootsCanonical: List<String>): Boolean {
        if (rootsCanonical.isEmpty()) return false
        val p = try { java.io.File(path).canonicalPath } catch (_: Exception) { return false }
        return rootsCanonical.any { rc -> p == rc || p.startsWith(rc + java.io.File.separator) }
    }

    private fun insideAnyWorkspace(path: String): Boolean =
        insideAnyCanonical(path, authorizedRootCanonicals())
    private val muxSubscribers = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val hostSubscribers = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    /** 由 LocalDshHost 注入：拉起系统 SAF 目录选择器并同步返回路径。 */
    var directoryPicker: (() -> String?)? = null
    /** 由 LocalDshHost 注入：复用设备命令执行器（无线 ADB / App UID）。 */
    var shellExec: ((String, String?) -> DeviceShell.Result)? = null
    /** 可选：真实 shell 后端描述；未注入时回退到进程内最近创建的 DeviceShell。 */
    var shellBackend: (() -> String)? = null
    /** 由 LocalDshHost 注入：无障碍读屏/点击/输入，作为 computer_use 工具后端。 */
    var screenOps: ((String, JSONObject) -> String)? = null
    /** 由 LocalDshHost 注入：设备权限与系统能力 provider。 */
    var capabilities: DeviceCapabilities? = null
    /** 每个会话在途的 HTTP 连接，用于 session.cancel 真正中断请求。 */
    private val activeRequests = ConcurrentHashMap<String, HttpURLConnection>()
    /** 等待客户端回答的审批/提问，按发起帧的 rpcId 关联。 */
    private val pendingRespondents = ConcurrentHashMap<String, (JSONObject) -> Unit>()
    /**
     * 每个会话在途的审批/提问等待器。session.cancel 时统一 countDown，
     * 让被 latch 阻塞的工具线程立即返回，而不是占住线程直到 5 分钟超时。
     */
    private data class SessionWaiter(val rpcId: String, val latch: CountDownLatch)
    private val sessionWaiters = ConcurrentHashMap<String, MutableSet<SessionWaiter>>()

    private fun registerWaiter(sessionId: String, rpcId: String, latch: CountDownLatch) {
        sessionWaiters.computeIfAbsent(sessionId) { ConcurrentHashMap.newKeySet<SessionWaiter>() }
            .add(SessionWaiter(rpcId, latch))
    }

    private fun unregisterWaiter(sessionId: String, rpcId: String, latch: CountDownLatch) {
        val set = sessionWaiters[sessionId] ?: return
        set.remove(SessionWaiter(rpcId, latch))
        if (set.isEmpty()) sessionWaiters.remove(sessionId)
    }

    /** 取消会话时唤醒其全部审批/提问等待器，并摘掉回调，避免迟到的回答污染已取消会话。 */
    private fun wakeSessionWaiters(sessionId: String) {
        sessionWaiters.remove(sessionId)?.forEach { w ->
            pendingRespondents.remove(w.rpcId)
            runCatching { w.latch.countDown() }
        }
    }

    /** 应用级审批策略：preset + sandbox 升级判定；所有会话（含子会话）共用。 */
    private val approvalPolicy = ApprovalPolicy(context)
    /** 多 provider / 模型目录；只保存引用名，明文密钥仍走 credentials.*。 */
    private val llmRegistry = LlmProviderRegistry(context)

    /** 注册一个等待客户端回答的请求；客户端通过 POST /api/respond 回调。 */
    fun awaitClientResponse(rpcId: String, callback: (JSONObject) -> Unit) {
        pendingRespondents[rpcId] = callback
    }

    fun respondToClient(rpcId: String, result: JSONObject): Boolean {
        val cb = pendingRespondents.remove(rpcId) ?: return false
        cb(result)
        return true
    }

    fun approvalPreset(): String = approvalPolicy.preset()

    /**
     * 切换审批 preset（strict | standard | permissive）。dshctl 的 permission preset
     * 分支由其它模块接入，最终统一走这里，以便按 DSH 的方式向会话注入策略变更事件。
     */
    fun switchApprovalPreset(preset: String): Boolean {
        if (!approvalPolicy.setPreset(preset)) return false
        val policy = approvalPolicy.approvalPolicy()
        synchronized(sessions) {
            sessions.values.forEach { s ->
                appendEvent(s, "approval/policy", JSONObject().put("policy", policy))
            }
        }
        return true
    }

    fun exposedJsRuntime(): JsRuntime = jsRuntime
    fun exposedJsBridgeHandlers(): JsBridgeHandlers = jsBridge
    fun exposedScheduleStore(): ScheduleStore = scheduleStore
    fun skillContent(name: String): String? = skills().firstOrNull { it.name == name }?.content
    fun exposedAttachmentFromUri(uri: String): AttachmentStore.Attachment? = attachmentStore.fromUri(uri)

    /** 账号桥写入偏好后调用，清掉内存镜像使新密钥立即生效。 */
    fun refreshCredentials() {
        credentialSecrets.clear()
    }

    val golden: JSONObject by lazy {
        context.assets.open("dsh-rpc.json").bufferedReader().use { JSONObject(it.readText()) }
    }

    /**
     * LLM 配置完全来自 DSH 原生 settings 结构：llm-deepseek 的 baseURL / apiKey，
     * 模型取 llm-deepseek.model（缺失时回退 web-search-deepseek.model / agent-default-model.model）。
     * 密钥只经 credentials.* 或 settings.* 写入引擎内部状态，绝不回传明文给 WebView。
     */
    data class LlmConfig(val baseURL: String, val apiKey: String, val model: String)
    private val prefs = context.getSharedPreferences("dsh_android", Context.MODE_PRIVATE)
    /** credentials.set 写入的密钥：内存镜像 + 应用私有偏好（凭据引用名作键，绝不用 llm_* 键）。 */
    private val credentialSecrets = ConcurrentHashMap<String, String>()

    private fun nonBlank(vararg values: String?): String? =
        values.firstOrNull { !it.isNullOrBlank() }?.trim()

    private fun credentialSecret(ref: String): String =
        credentialSecrets[ref]?.takeIf { it.isNotBlank() }
            ?: prefs.getString("credential.$ref", "")?.takeIf { it.isNotBlank() }
            ?: ""

    private fun llmSettingsNs(): JSONObject = settingsValues.getOrPut("llm-deepseek") {
        JSONObject(goldenNamespace("llm-deepseek")?.optJSONObject("value")?.toString() ?: "{}")
    }

    /** 历史 adb 明文文件与旧版 llm_* 偏好一次性迁移进 DSH 原生 settings 值，随后删除旧存储。 */
    private var legacyMigrated = false

    private fun migrateLegacyLlmFile() {
        if (legacyMigrated) return
        legacyMigrated = true
        var changed = false
        val file = java.io.File(context.filesDir, "dsh-llm.json")
        if (file.exists()) {
            try {
                val old = JSONObject(file.readText())
                val ns = llmSettingsNs()
                nonBlank(old.optString("baseURL"))?.let { ns.put("baseURL", it.trimEnd('/')) }
                nonBlank(old.optString("model"))?.let { ns.put("model", it) }
                nonBlank(old.optString("apiKey"))?.let { ns.put("apiKey", it) }
                changed = true
            } catch (e: Exception) {
                Log.w(TAG, "bad legacy llm config: ${e.message}")
            } finally {
                try { file.delete() } catch (_: Exception) {}
            }
        }
        // 旧版本把同一份配置放在 llm_* 偏好里；升上来后必须继续可用。
        val oldBase = prefs.getString("llm_base_url", "")?.takeIf { it.isNotBlank() }
        val oldModel = prefs.getString("llm_model", "")?.takeIf { it.isNotBlank() }
        val oldKey = prefs.getString("llm_api_key", "")?.takeIf { it.isNotBlank() }
        if (oldBase != null || oldModel != null || oldKey != null) {
            val ns = llmSettingsNs()
            oldBase?.let { ns.put("baseURL", it.trimEnd('/')) }
            oldModel?.let { ns.put("model", it) }
            oldKey?.let { ns.put("apiKey", it) }
            prefs.edit().remove("llm_base_url").remove("llm_model").remove("llm_api_key").apply()
            changed = true
        }
        if (changed) settingRevisions["llm-deepseek"] = (settingRevisions["llm-deepseek"] ?: 0) + 1
    }

    private fun llmConfig(): LlmConfig {
        migrateLegacyLlmFile()
        val ns = settingsValues["llm-deepseek"] ?: JSONObject()
        val model = nonBlank(
            ns.optString("model"),
            settingsValues["web-search-deepseek"]?.optString("model"),
            settingsValues["agent-default-model"]?.optString("model"),
        ) ?: "deepseek-chat"
        // 经 registry 解析路由：自定义 provider 的模型走其端点；官方路由继续沿用
        // settings 中显式写入的 baseURL，未写时保留已验证的 https://api.deepseek.com。
        val route = llmRegistry.resolve(model)
        val provider = route?.optString("provider").takeUnless { it.isNullOrBlank() }
            ?: LlmProviderRegistry.PROVIDER_DEEPSEEK
        val official = provider == LlmProviderRegistry.PROVIDER_DEEPSEEK
        val base = if (official) {
            nonBlank(ns.optString("baseURL")) ?: "https://api.deepseek.com"
        } else {
            route?.optString("baseURL")?.takeIf { it.isNotBlank() }
                ?: nonBlank(ns.optString("baseURL")) ?: "https://api.deepseek.com"
        }
        val ref = if (official) {
            nonBlank(ns.optString("apiKeyEnv"))
                ?: route?.optString("apiKeyRef")?.takeIf { it.isNotBlank() }
                ?: LlmProviderRegistry.DEEPSEEK_KEY_REF
        } else {
            route?.optString("apiKeyRef")?.takeIf { it.isNotBlank() }
                ?: nonBlank(ns.optString("apiKeyEnv")) ?: LlmProviderRegistry.DEEPSEEK_KEY_REF
        }
        // 旧版允许在 llm-deepseek 里直接写明文 apiKey；仅官方路由优先使用，
        // 避免把官方密钥误发给自定义端点。
        val key = if (official) {
            nonBlank(ns.optString("apiKey")) ?: credentialSecret(ref)
        } else {
            credentialSecret(ref).ifBlank { nonBlank(ns.optString("apiKey")) ?: "" }
        }
        val resolvedModel = route?.optString("model")?.takeIf { it.isNotBlank() } ?: model
        return LlmConfig(base.trimEnd('/'), key, resolvedModel)
    }

    /** 内部兼容视图（UI 不再调用）：密钥只回传是否存在。 */
    fun llmConfigView(): JSONObject = JSONObject()
        .put("baseURL", llmConfig().baseURL)
        .put("model", llmConfig().model)
        .put("hasApiKey", llmConfig().apiKey.isNotBlank())

    /**
     * 把 latest_reminder 开关同步进 DSH 的 llm-deepseek settings 命名空间。
     * 预览 Worker 通过该命名空间下的易变配置字段读取同一开关；经典宿主直接读 SharedPreferences。
     */
    fun syncLatestReminderSetting(enabled: Boolean) {
        val ns = LlmProviderRegistry.NS_DEEPSEEK
        val gold = goldenNamespace(ns)
        val current = settingsValues.getOrPut(ns) {
            val value = gold?.optJSONObject("value")
            if (value != null) JSONObject(value.toString()) else JSONObject()
        }
        current.put(LatestReminderPrefs.SETTINGS_KEY, enabled)
        settingRevisions[ns] = (settingRevisions[ns] ?: gold?.optInt("revision", 0) ?: 0) + 1
        llmRegistry.configureProvider(ns, current)
    }

    /** 内部兼容写入：等价于对 llm-deepseek 命名空间做 settings.update。 */
    fun setLlmConfig(baseURL: String?, apiKey: String?, model: String?) {
        migrateLegacyLlmFile()
        val ns = llmSettingsNs()
        nonBlank(baseURL)?.let { ns.put("baseURL", it.trimEnd('/')) }
        nonBlank(apiKey)?.let { ns.put("apiKey", it) }
        nonBlank(model)?.let { ns.put("model", it) }
        settingRevisions["llm-deepseek"] = (settingRevisions["llm-deepseek"] ?: 0) + 1
    }

    /** 应用内可写的状态：DSH 的 settings / credentials / presets / workspace / queue / goals。 */
    private val settingsValues = ConcurrentHashMap<String, JSONObject>()
    /** 每个 namespace 的 revision：写操作必须推进，否则客户端的乐观写校验永远停在 0。 */
    private val settingRevisions = ConcurrentHashMap<String, Int>()
    private val credentialRefs = ConcurrentHashMap<String, Boolean>()
    private val userPresets = ConcurrentHashMap<String, String>()

    /**
     * 经典 host 的 preset 选择：宿主级默认值 + 会话级覆盖。
     * 上游 registry 的 id 是 `ptc`，旧 golden/UI 用 `code`，两者统一归一到 `ptc`。
     * 选择结果会真实进入 buildMessages()/toolSchemas()，而不再只是回显 id。
     */
    @Volatile
    private var selectedAgentPreset: String =
        canonicalPresetId(prefs.getString("agentPreset.selected", null))

    private fun canonicalPresetId(raw: String?): String = when (val id = raw?.trim()?.lowercase()) {
        null, "" -> "standard"
        "code" -> "ptc" // 兼容旧 golden/bundle 的 code id
        else -> id
    }

    /** 会话显式 preset 优先，否则用宿主默认值；standard 不追加任何前缀。 */
    private fun effectivePreset(s: Session?): String =
        canonicalPresetId(s?.agentPreset ?: selectedAgentPreset)

    private val workspaces = LinkedHashMap<String, JSONObject>()
    private val sessionQueues = ConcurrentHashMap<String, JSONArray>()
    private val goals = ConcurrentHashMap<String, JSONObject>()

    init {
        loadState()
        synchronized(workspaces) { workspaces.putIfAbsent(workspaceId, workspaceView()) }
    }

    // ---- 订阅（SSE） ----

    fun subscribeMux(cb: (JSONObject) -> Unit): () -> Unit {
        muxSubscribers.add(cb)
        return { muxSubscribers.remove(cb) }
    }

    fun subscribeHost(cb: (JSONObject) -> Unit): () -> Unit {
        hostSubscribers.add(cb)
        return { hostSubscribers.remove(cb) }
    }

    /** 新开 mux 流时补发订阅帧与队列帧。 */
    fun primeMux() {
        synchronized(sessions) {
            sessions.values.forEach { s ->
                emitMux(frame("session/subscribed", JSONObject().put("sessionId", s.id).put("lastSeq", s.seq)))
                emitMux(frame("session/queue", JSONObject().put("sessionId", s.id).put("items", JSONArray())))
            }
        }
    }

    /** 新开 host 流时补发工作区与已有会话。 */
    fun primeHost() {
        emitHost(frame("host/workspace-changed", JSONObject().put("workspace", workspaceView())))
        synchronized(sessions) {
            sessions.values.forEach { s ->
                val added = JSONObject().put("sessionId", s.id).put("blank", s.blank)
                if (!s.cwd.isNullOrBlank()) added.put("cwd", s.cwd)
                emitHost(frame("host/session-added", added))
            }
        }
    }

    private fun frame(type: String, payload: JSONObject, rpcId: String = UUID.randomUUID().toString()): JSONObject =
        JSONObject()
            .put("type", "server-request")
            .put("rpcId", rpcId)
            .put("method", type)
            // 判别联合要求 payload 自身携带 type；复制一份避免污染调用方对象。
            .put("payload", JSONObject(payload.toString()).put("type", type))

    private fun emitMux(f: JSONObject) { muxSubscribers.forEach { runCatching { it(f) } } }
    private fun emitHost(f: JSONObject) { hostSubscribers.forEach { runCatching { it(f) } } }

    // ---- 持久化 ----

    private fun loadState() {
        try {
            if (!stateFile.exists()) return
            val root = JSONObject(stateFile.readText())
            val arr = root.optJSONArray("sessions") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val s = Session(
                    id = o.getString("id"),
                    updatedAt = o.optLong("updatedAt", System.currentTimeMillis()),
                    running = false,
                    blank = o.optBoolean("blank", true),
                    cwd = o.optString("cwd").ifBlank { null },
                    agentPreset = o.optString("agentPreset").ifBlank { null }?.let(::canonicalPresetId),
                    title = o.optString("title").ifBlank { null },
                    seq = o.optInt("seq", 0),
                    turn = o.optInt("turn", 0),
                    summary = o.optString("summary").ifBlank { null },
                    parentId = o.optString("parentId").ifBlank { null },
                )
                val ev = o.optJSONArray("events") ?: JSONArray()
                for (j in 0 until ev.length()) s.events.add(ev.getJSONObject(j))
                sessions[s.id] = s
            }
        } catch (e: Exception) {
            Log.w(TAG, "load state failed: ${e.message}")
        }
    }

    // ---- 持久化：单后台线程合并写 + 临时文件原子替换 ----
    // 原来每个事件都在调用线程做 O(n) 序列化 + writeText；现在 saveState() 只标脏，
    // 由唯一的 writer 线程把一批事件合并为一次快照，并用 rename 原子替换目标文件。
    // 目标文件仍是 stateFile，JSON 形状不变：loadState() 与 SessionQueryTools 读路径兼容。

    private val stateSignal = java.lang.Object()
    /** [已标脏代数, 已落盘代数]；writer 总是追平前者，因此不会丢事件。 */
    private val stateGenerations = longArrayOf(0L, 0L)
    private var stateWriterStarted = false

    private fun saveState() {
        synchronized(stateSignal) {
            stateGenerations[0]++
            if (!stateWriterStarted) {
                stateWriterStarted = true
                Thread({ stateWriterLoop() }, "dsh-state-writer").apply { isDaemon = true }.start()
            }
            stateSignal.notifyAll()
        }
    }

    private fun stateWriterLoop() {
        while (true) {
            val target: Long
            synchronized(stateSignal) {
                while (stateGenerations[0] == stateGenerations[1]) {
                    try { stateSignal.wait() } catch (e: InterruptedException) { return }
                }
                target = stateGenerations[0]
            }
            try {
                writeStateSnapshot()
            } catch (e: Exception) {
                Log.w(TAG, "save state failed: ${e.message}")
            } finally {
                synchronized(stateSignal) {
                    if (stateGenerations[1] < target) stateGenerations[1] = target
                    stateSignal.notifyAll()
                }
            }
        }
    }

    /** 等待此刻之前所有标脏的写入完成；用于读盘前与宿主退出前的屏障。 */
    fun flushState() {
        val target = synchronized(stateSignal) { stateGenerations[0] }
        if (target == 0L) return
        synchronized(stateSignal) {
            while (stateGenerations[1] < target) {
                try { stateSignal.wait() } catch (e: InterruptedException) { return }
            }
        }
    }

    private fun writeStateSnapshot() {
        val root = JSONObject()
        val arr = JSONArray()
        synchronized(sessions) {
            sessions.values.forEach { s ->
                val o = JSONObject()
                    .put("id", s.id).put("updatedAt", s.updatedAt).put("blank", s.blank)
                    .put("cwd", s.cwd ?: JSONObject.NULL)
                    .put("agentPreset", s.agentPreset ?: JSONObject.NULL)
                    .put("title", s.title ?: JSONObject.NULL)
                    .put("seq", s.seq)
                    .put("turn", s.turn)
                    .put("summary", s.summary ?: JSONObject.NULL)
                    .put("parentId", s.parentId ?: JSONObject.NULL)
                val ev = JSONArray()
                s.events.forEach { ev.put(it) }
                o.put("events", ev)
                arr.put(o)
            }
        }
        root.put("sessions", arr)
        val tmp = java.io.File(stateFile.parentFile, "${stateFile.name}.tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(root.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(), stateFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    // ---- RPC 分发 ----

    fun handle(method: String, payload: JSONObject): Any? {
        return when (method) {
            "host.describe" -> (goldenValue("host.describe") as JSONObject).apply {
                // 旧实现硬编码 app-uid：即使无线调试提权已建立（uid 2000），mux 路径
                // 仍向客户端报告低权限后端，与 device.permission.status / device.info
                // 和真实 shell.exec(backend) 不一致。这里实时读取真实后端。
                put("shellBackend", runCatching { shellBackend?.invoke() ?: DeviceShell.currentBackend() }
                    .getOrDefault("app-uid"))
                put("workspaceDevicePath", workspacePath())
                put("pathMapping", "/dsh/<workspace-alias> -> ${workspacePath()}；/dsh/home|tmp|config|node_modules 为镜像 VFS，设备不可见")
                put("deviceShell", true)
            }
            "host.pickDirectory" -> {
                val path = directoryPicker?.invoke() ?: workspacePath()
                JSONObject().put("path", path)
                    .put("workspaces", workspaceEntries())
                    .put("currentWorkspaceId", DirectoryPicker.currentWorkspace()?.id ?: JSONObject.NULL)
            }
            // 多工作区：列举/新增/切换/删除真实 SAF 授权目录（结构化结果，不伪造）。
            "host.workspace.list" -> hostWorkspaceList()
            "host.workspace.add" -> hostWorkspaceAdd(payload)
            "host.workspace.select" -> hostWorkspaceSelect(payload)
            "host.workspace.remove" -> hostWorkspaceRemove(payload)
            "host.listDirectory" -> listDirectory(payload)
            "host.createDirectory" -> createDirectory(payload)
            // 交接文件：目录 → 文件管理定位；文件 → 默认应用打开（FileProvider + chooser）。
            "host.openPath" -> FileActions.openPath(payload.optString("path"))

            "workspace.list" -> workspaceList()
            "workspace.create" -> workspaceCreate(payload)
            "workspace.rename" -> workspaceRename(payload)
            "workspace.delete" -> workspaceDelete(payload)
            "workspace.insertBefore" -> workspaceInsertBefore(payload)
            "workspace.insertSessionBefore" -> JSONObject().put("workspace", workspaceView())
            "workspace.archiveSession" -> JSONObject().put("archivedSessionIds", JSONArray())

            "session.list" -> sessionList()
            "session.create" -> sessionCreate(payload)
            "session.history" -> sessionHistory(payload)
            "session.search" -> sessionSearch(payload)
            "session.models" -> sessionModels()
            "session.selectModel" -> JSONObject().put("selected", JSONObject()
                .put("provider", "deepseek-official").put("model", "deepseek-chat"))
            "session.rename" -> sessionRename(payload)
            "session.fork" -> sessionFork(payload)
            "session.prompt" -> sessionPrompt(payload)
            // 只读：悬浮窗按 1s 轮询真实会话事件，不暴露凭据也不改会话状态。
            "ui.progress.get" -> uiProgress(payload)
            "session.cancel" -> sessionCancel(payload)
            "session.attachment" -> sessionAttachment(payload)
            "session.updateQueue" -> sessionUpdateQueue(payload)

            "pluginInventory/list" -> pluginInventory()
            "skill.list" -> JSONObject().put("skills", JSONArray().also { arr ->
                skills().forEach { sk ->
                    arr.put(JSONObject()
                        .put("name", sk.name)
                        .put("description", sk.description)
                        .put("modelInvocable", true))
                }
            })
            "llm.providers" -> JSONObject().put("providers", llmRegistry.providers())
            "llm.models" -> llmRegistry.models()
            "llm.discoverModels" -> {
                val cfg = llmConfig()
                val base = nonBlank(payload.optString("baseURL")) ?: cfg.baseURL
                val key = nonBlank(payload.optString("apiKey")) ?: cfg.apiKey
                val discovered = llmRegistry.discover(base, key)
                // 严格保持 {models: [...] } 的 wire 形状；探测错误不属于 value。
                JSONObject().put("models", discovered.optJSONArray("models") ?: JSONArray())
            }

            "agentPreset.list" -> agentPresetList()
            "agentPreset.select" -> agentPresetSelect(payload)
            "agentPreset.read" -> agentPresetRead(payload)
            "agentPreset.copy" -> agentPresetCopy(payload)
            "agentPreset.openDocument" -> JSONObject().put("opened", false).put("path", workspacePath())
            "agentPreset.remove" -> agentPresetRemove(payload)

            "settings.describe" -> settingsDescribe()
            "settings.openDocument" -> JSONObject().put("opened", false).put("path", workspacePath())
            "settings.update", "settings.replace", "settings.mutate" -> settingsWrite(method, payload)

            "credentials.describe" -> credentialsDescribe(payload)
            "credentials.set" -> credentialsWrite(payload, false)
            "credentials.unset" -> credentialsWrite(payload, true)

            "goal.create" -> goalCreate(payload)
            "goal.edit", "goal.pause", "goal.resume", "goal.complete" -> goalUpdate(method, payload)
            "goal.clear" -> goalClear(payload)
            "subagent.list" -> subagentList(payload)
            "subagent.history" -> subagentHistory(payload)
            "subagent.prompt" -> subagentPrompt(payload)
            "subagent.interrupt" -> subagentInterrupt(payload)

            else -> {
                val g = golden.optJSONObject(method)
                if (g != null) goldenValue(method)
                else throw RpcException("UNSUPPORTED", "no local host for $method")
            }
        }
    }

    private fun goldenValue(method: String): Any {
        val entry = golden.optJSONObject(method) ?: throw RpcException("UNSUPPORTED", "no golden for $method")
        val result = entry.getJSONObject("resp").getJSONObject("result")
        val value = if (result.has("value")) result.get("value") else JSONObject.NULL
        return when (value) {
            is JSONObject -> value
            is JSONArray -> value
            else -> JSONObject.NULL
        }
    }

    /** golden 中某个 namespace 的原始行，用于给写操作提供默认值与初始 revision。 */
    private fun goldenNamespace(ns: String): JSONObject? {
        val arr = (goldenValue("settings.describe") as? JSONObject)?.optJSONArray("namespaces") ?: return null
        for (i in 0 until arr.length()) {
            val row = arr.optJSONObject(i) ?: continue
            if (row.optString("ns") == ns) return row
        }
        return null
    }

    /** 设置写操作必须回传完整的 namespace 视图，否则客户端二次解析失败。 */
    private fun settingsNamespaceView(ns: String): JSONObject {
        val row = goldenNamespace(ns)
        if (row != null) return JSONObject(row.toString())
        // 未登记的 namespace 也必须回传请求时的 ns；否则客户端 acceptView 会写入错行。
        return JSONObject()
            .put("ns", ns.ifBlank { "general" })
            .put("schema", JSONObject())
            .put("value", JSONObject())
            .put("base", JSONObject())
            .put("user", JSONObject())
            .put("applies", "live")
            .put("secrets", JSONArray())
            .put("revision", settingRevisions[ns] ?: 0)
    }

    /** 从 APK assets 读取实际打包的插件清单，供设置页“插件”面板展示（本地、无远程市场）。 */
    private fun pluginInventory(): JSONObject {
        val entries = JSONArray()
        fun walk(prefix: String, depth: Int) {
            if (depth > 4) return
            val names = context.assets.list(prefix) ?: return
            for (name in names) {
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                val children = context.assets.list(path)
                if (children != null && children.contains("client.js")) {
                    val moduleName = if (path.startsWith("plugins/")) path.removePrefix("plugins/") else path
                    entries.put(JSONObject()
                        .put("moduleName", moduleName)
                        .put("entryId", moduleName)
                        .put("fiberPhase", "active")
                        .put("enabled", true))
                } else if (children != null) {
                    walk(path, depth + 1)
                }
            }
        }
        walk("plugins", 0)
        return JSONObject().put("entries", entries)
    }

    private fun workspaceView(): JSONObject = JSONObject()
        .put("workspaceId", workspaceId)
        .put("path", workspacePath())
        .put("title", "工作区 · " + java.io.File(workspacePath()).name.ifBlank { workspacePath() })
        .put("sessionIds", JSONArray().also { a ->
            synchronized(sessions) { sessions.keys.forEach { a.put(it) } }
        })
        .put("createdAt", workspaceCreatedAt)
        .put("updatedAt", workspaceCreatedAt)

    // ---- 会话 ----

    @Synchronized
    private fun sessionList(): JSONObject {
        val items = JSONArray()
        synchronized(sessions) {
            sessions.values.sortedByDescending { it.updatedAt }.forEach { s ->
                items.put(JSONObject()
                    .put("sessionId", s.id)
                    .put("updatedAt", s.updatedAt)
                    .put("running", s.running)
                    .put("blank", s.blank)
                    .put("workspaceId", workspaceId)
                    .put("cwd", s.cwd ?: JSONObject.NULL)
                    .put("agentPreset", s.agentPreset ?: JSONObject.NULL)
                    .put("projections", JSONObject()
                        .put("asOfSeq", s.seq)
                        .put("values", JSONObject()
                            .put("title", s.title ?: "新会话")
                            .put("blank", s.blank)
                            .put("lastPromptAt", if (s.events.isEmpty()) JSONObject.NULL else s.updatedAt))))
            }
        }
        return JSONObject().put("items", items)
    }

    @Synchronized
    private fun sessionCreate(payload: JSONObject): JSONObject {
        val id = payload.optString("sessionId").ifBlank { UUID.randomUUID().toString() }
        val s = Session(
            id = id,
            updatedAt = System.currentTimeMillis(),
            cwd = (payload.opt("cwd") as? String)?.ifBlank { null },
            agentPreset = canonicalPresetId((payload.opt("agentPreset") as? String)?.ifBlank { null }
                ?: selectedAgentPreset),
        )
        sessions[id] = s
        activeSessionId = id
        flushState()
        val added = JSONObject().put("sessionId", id).put("blank", true)
        if (!s.cwd.isNullOrBlank()) added.put("cwd", s.cwd)
        emitHost(frame("host/session-added", added))
        return JSONObject().put("sessionId", id)
    }

    @Synchronized
    private fun sessionHistory(payload: JSONObject): JSONObject {
        val id = payload.optString("sessionId")
        val s = sessions[id] ?: throw RpcException("session/not-found", "session $id not found")
        activeSessionId = id // 页面打开某个会话历史即视为当前活跃会话
        val events = JSONArray()
        s.events.forEach { events.put(JSONObject().put("event", it)) }
        return JSONObject()
            .put("events", events)
            .put("hasMore", false)
            .put("projections", JSONObject().put("asOfSeq", s.seq).put("values", JSONObject()
                .put("title", s.title ?: "新会话")
                .put("blank", s.blank)
                .put("lastPromptAt", if (s.events.isEmpty()) JSONObject.NULL else s.updatedAt)))
    }

    private fun sessionModels(): JSONObject = JSONObject()
        .put("current", JSONObject().put("provider", "deepseek-official").put("model", "deepseek-chat"))
        .put("routable", true)
        .put("groups", JSONArray().put(JSONObject()
            .put("id", "deepseek-official").put("name", "DeepSeek")
            .put("models", JSONArray().put(JSONObject().put("id", "deepseek-chat").put("name", "DeepSeek Chat")))))
        .put("failures", JSONArray())

    @Synchronized
    private fun sessionRename(payload: JSONObject): JSONObject {
        val s = sessions[payload.optString("sessionId")] ?: throw RpcException("session/not-found", "unknown session")
        val title = payload.optString("title").ifBlank { "新会话" }
        s.title = title
        s.seq++
        val ev = event("session/title", JSONObject()
            .put("title", title)
            .put("messageSeqs", JSONArray())
            .put("source", JSONObject().put("kind", "user")), s.seq)
        s.events.add(ev)
        flushState()
        emitMux(frame("session/event", JSONObject().put("sessionId", s.id).put("event", ev)))
        return JSONObject().put("title", title).put("seq", s.seq)
    }

    @Synchronized
    private fun sessionFork(payload: JSONObject): JSONObject {
        val parent = sessions[payload.optString("sessionId")] ?: throw RpcException("session/not-found", "unknown session")
        val id = UUID.randomUUID().toString()
        val child = Session(id, System.currentTimeMillis(), cwd = parent.cwd, agentPreset = parent.agentPreset)
        child.events.addAll(parent.events)
        child.seq = parent.seq
        sessions[id] = child
        flushState()
        emitHost(frame("host/session-added", JSONObject().put("sessionId", id).put("blank", false)))
        return JSONObject().put("sessionId", id)
    }

    private fun sessionPrompt(payload: JSONObject): JSONObject {
        val id = payload.optString("sessionId")
        val s = synchronized(sessions) { sessions[id] } ?: throw RpcException("session/not-found", "unknown session")
        activeSessionId = id
        val parts = payload.optJSONArray("content") ?: JSONArray()
        val text = StringBuilder()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            if (p.optString("type") == "text") text.append(p.optString("text"))
        }
        val prompt = text.toString()
        synchronized(sessions) {
            s.seq++
            val msg = JSONObject()
                .put("id", UUID.randomUUID().toString())
                .put("role", "user")
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", prompt)))
                .put("source", JSONObject().put("kind", "user"))
            attachLatestReminder(msg)
            val ev = event("user/message", msg, s.seq, "append")
            s.events.add(ev)
            s.blank = false
            s.running = true
            s.updatedAt = System.currentTimeMillis()
        }
        flushState() // writer 需要 sessions 锁，不能在 synchronized(sessions) 内等待
        emitMux(frame("session/event", JSONObject().put("sessionId", id).put("event", s.events.last())))
        emitHost(frame("host/session-status", JSONObject().put("sessionId", id).put("running", true)))

        Thread {
            try {
                runAgent(s)
            } catch (e: Exception) {
                val cancelled = !synchronized(sessions) { s.running }
                synchronized(sessions) { s.running = false }
                flushState()
                if (!cancelled) {
                    Log.w(TAG, "agent failed: ${e.message}", e)
                    emitHost(frame("host/agent-error", JSONObject().put("sessionId", id).put("message", e.message ?: "agent failed")))
                }
                emitHost(frame("host/session-status", JSONObject().put("sessionId", id).put("running", false)))
            }
        }.start()

        return JSONObject().put("accepted", true)
    }

    /** 旧版本把 JSON null 当成字符串标题持久化；进度快照里统一显示为未命名。 */
    private fun displayTitle(s: Session): String {
        val raw = s.title?.trim().orEmpty()
        return if (raw.isEmpty() || raw.equals("null", ignoreCase = true)) "新会话" else raw
    }

    /**
     * 只读进度快照。所有字段都从 [Session.events] 与 [Session.running] 推导，
     * 不缓存推测进度、不产生事件、不修改会话；悬浮窗可按秒轮询。
     *
     * payload.args.sessionId 可选：省略时取最近更新的会话。会话列表仅含标题与运行态，
     * 不含事件正文或凭据，避免把工具结果里的敏感文本带到 UI 层。
     */
    private fun uiProgress(payload: JSONObject): JSONObject {
        val args = payload.optJSONObject("args") ?: payload
        val requestedId = args.optString("sessionId").ifBlank { null }
        return synchronized(sessions) {
            val ordered = sessions.values.sortedByDescending { it.updatedAt }
            val overview = JSONArray().also { arr ->
                ordered.forEach { item ->
                    arr.put(JSONObject()
                        .put("sessionId", item.id)
                        .put("title", displayTitle(item))
                        .put("running", item.running)
                        .put("updatedAt", item.updatedAt)
                        .put("seq", item.seq))
                }
            }
            // 优先：显式指定 > 最近发生动作的会话（悬浮窗要的"最新"）> 正在运行的 > 最近更新。
            val s = requestedId?.let { sessions[it] }
                ?: activeSessionId?.let { sessions[it] }
                ?: ordered.firstOrNull { it.running }
                ?: ordered.firstOrNull()
            if (s == null) {
                JSONObject()
                    .put("ok", true)
                    .put("busy", false)
                    .put("sessionId", JSONObject.NULL)
                    .put("title", "")
                    .put("running", false)
                    .put("phase", "idle")
                    .put("detail", "无会话")
                    .put("turn", 0)
                    .put("step", 0)
                    .put("updatedAt", 0L)
                    .put("sessions", overview)
                    .put("source", "DshHostEngine.session.events")
            } else {
                val toolNames = HashMap<String, String>()
                var phase = "idle"
                var detail = "空闲"
                var turn = 0
                var step = 0
                for (i in s.events.indices) {
                    val ev = s.events[i]
                    val data = ev.optJSONObject("data") ?: continue
                    when (ev.optString("type")) {
                        "turn/start" -> {
                            turn = data.optInt("turn", turn)
                            phase = "working"
                            detail = "正在处理第 $turn 轮"
                        }
                        "step/start" -> {
                            step = data.optInt("step", step)
                            phase = "thinking"
                            detail = "推理步骤 $step"
                        }
                        "tool/call" -> {
                            val name = data.optString("name").ifBlank { "tool" }
                            toolNames[data.optString("callId")] = name
                            turn = data.optInt("turn", turn)
                            step = data.optInt("step", step)
                            phase = "tool"
                            detail = "调用工具：$name"
                        }
                        "tool/result" -> {
                            val callId = data.optJSONObject("message")
                                ?.optJSONArray("content")
                                ?.optJSONObject(0)
                                ?.optString("toolCallId")
                                .orEmpty()
                            val name = toolNames[callId] ?: "tool"
                            phase = "tool-result"
                            detail = "工具完成：$name"
                        }
                        "approval/asked" -> {
                            phase = "approval"
                            detail = "等待用户审批"
                        }
                        "step/end" -> {
                            phase = "step-end"
                            detail = "步骤 $step 完成"
                        }
                        "turn/end" -> {
                            phase = "idle"
                            detail = "第 $turn 轮已完成"
                        }
                        "assistant/message" -> {
                            val text = data.optJSONObject("message")
                                ?.optJSONArray("content")
                                ?.let { content ->
                                    (0 until content.length()).joinToString("") { idx ->
                                        val part = content.optJSONObject(idx) ?: return@joinToString ""
                                        if (part.optString("type") == "text") part.optString("text") else ""
                                    }
                                }.orEmpty().trim()
                            if (text.isNotBlank()) {
                                phase = "reply"
                                detail = text.take(80)
                            }
                        }
                        "user/message" -> {
                            phase = "queued"
                            detail = "已收到用户消息"
                        }
                    }
                }
                JSONObject()
                    .put("ok", true)
                    .put("busy", ordered.any { it.running })
                    .put("sessionId", s.id)
                    .put("title", displayTitle(s))
                    .put("running", s.running)
                    .put("phase", phase)
                    .put("detail", detail)
                    .put("turn", turn)
                    .put("step", step)
                    .put("updatedAt", s.updatedAt)
                    .put("sessions", overview)
                    .put("source", "DshHostEngine.session.events")
            }
        }
    }

    // ---- 有状态 RPC：让 settings/credentials/presets/workspace/queue/goals 真正可写 ----

    private fun isoNow(): String = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US)
        .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date())

    private fun workspaceList(): JSONObject = JSONObject()
        .put("items", JSONArray().also { arr ->
            synchronized(workspaces) { workspaces.values.forEach { arr.put(JSONObject(it.toString())) } }
        })
        .put("archivedSessionIds", JSONArray())

    private fun workspaceCreate(payload: JSONObject): JSONObject {
        val path = payload.optString("path").ifBlank { workspacePath() }
        // 只接受真实 SAF 授权根（或其子目录）；伪造/未授权路径如实报错，不假装创建。
        if (!insideAnyWorkspace(path)) {
            throw RpcException("workspace/unauthorized-path", "路径未获得目录授权：$path")
        }
        val now = isoNow()
        // 命中已授权工作区时复用它的 id（并切换过去），使“记录并可切换”成立。
        val matched = DirectoryPicker.listWorkspaces().firstOrNull { w -> sameOrUnder(path, w.path) }
        if (matched != null) DirectoryPicker.selectWorkspace(matched.id)
        val id = matched?.id ?: "ws-" + UUID.randomUUID().toString()
        val existing = synchronized(workspaces) { workspaces[id] }
        if (existing != null) return JSONObject().put("workspace", JSONObject(existing.toString())).put("created", false)
        val view = JSONObject()
            .put("workspaceId", id).put("path", path)
            .put("title", matched?.displayName ?: java.io.File(path).name.ifBlank { path })
            .put("sessionIds", JSONArray()).put("createdAt", now).put("updatedAt", now)
        synchronized(workspaces) { workspaces[id] = view }
        emitHost(frame("host/workspace-changed", JSONObject().put("workspace", view)))
        return JSONObject().put("workspace", view).put("created", true)
    }

    /** canonical 判定 path 是否等于 root 或位于 root 之下。 */
    private fun sameOrUnder(path: String, root: String): Boolean =
        insideAnyCanonical(path, listOf(root))

    // ---- 多工作区 RPC（真实 SAF 授权目录） ----

    private fun workspaceEntries(): JSONArray = JSONArray().also { arr ->
        DirectoryPicker.listWorkspaces().forEach { arr.put(it.toJson()) }
    }

    private fun hostWorkspaceList(): JSONObject = JSONObject()
        .put("workspaces", workspaceEntries())
        .put("currentWorkspaceId", DirectoryPicker.currentWorkspace()?.id ?: JSONObject.NULL)
        .put("path", workspacePath())

    private fun hostWorkspaceAdd(payload: JSONObject): JSONObject {
        val uri = payload.opt("uri") as? String
        val rawPath = payload.opt("path") as? String
        val ws = if (!uri.isNullOrBlank() && !rawPath.isNullOrBlank()) {
            // 带 uri/path 时由 DirectoryPicker 校验持久化授权与路径一致性。
            DirectoryPicker.addWorkspace(uri, rawPath)
        } else {
            // 否则走真实系统 SAF 选择器；complete() 会登记并选中新工作区。
            val picked = directoryPicker?.invoke()
            if (picked.isNullOrBlank()) {
                throw RpcException("workspace/add-cancelled", "未获得目录授权或用户取消选择")
            }
            DirectoryPicker.currentWorkspace()
        }
        if (ws == null) throw RpcException("workspace/add-failed", "无法登记该目录工作区（授权缺失或路径不匹配）")
        emitHost(frame("host/workspace-changed", JSONObject().put("workspace", workspaceView())))
        return hostWorkspaceList().put("workspace", ws.toJson()).put("added", true)
    }

    private fun hostWorkspaceSelect(payload: JSONObject): JSONObject {
        val id = payload.optString("workspaceId").ifBlank { payload.optString("id") }
        if (id.isBlank() || !DirectoryPicker.selectWorkspace(id)) {
            throw RpcException("workspace/not-found", "未知工作区：$id")
        }
        emitHost(frame("host/workspace-changed", JSONObject().put("workspace", workspaceView())))
        return hostWorkspaceList().put("selected", DirectoryPicker.currentWorkspace()?.toJson() ?: JSONObject.NULL)
    }

    private fun hostWorkspaceRemove(payload: JSONObject): JSONObject {
        val id = payload.optString("workspaceId").ifBlank { payload.optString("id") }
        if (id.isBlank() || !DirectoryPicker.removeWorkspace(id)) {
            throw RpcException("workspace/not-found", "未知工作区：$id")
        }
        emitHost(frame("host/workspace-removed", JSONObject().put("workspaceId", id)))
        val cur = DirectoryPicker.currentWorkspace()
        if (cur != null) emitHost(frame("host/workspace-changed", JSONObject().put("workspace", workspaceView())))
        return hostWorkspaceList().put("removedId", id)
    }

    private fun workspaceRename(payload: JSONObject): JSONObject {
        val id = payload.optString("workspaceId")
        val view = synchronized(workspaces) {
            val v = workspaces[id] ?: throw RpcException("workspace/not-found", "unknown workspace")
            v.put("title", payload.optString("title").ifBlank { v.optString("title") })
            v.put("updatedAt", isoNow())
            workspaces[id] = v
            v
        }
        emitHost(frame("host/workspace-changed", JSONObject().put("workspace", view)))
        return JSONObject().put("workspace", view)
    }

    private fun workspaceDelete(payload: JSONObject): JSONObject {
        val id = payload.optString("workspaceId")
        synchronized(workspaces) { workspaces.remove(id) }
        emitHost(frame("host/workspace-removed", JSONObject().put("workspaceId", id)))
        return JSONObject().put("deleted", true)
    }

    private fun workspaceInsertBefore(payload: JSONObject): JSONObject {
        val ids = synchronized(workspaces) {
            val target = payload.optString("workspaceId")
            val before = payload.optString("beforeWorkspaceId")
            val ordered = LinkedHashMap<String, JSONObject>(workspaces)
            val moving = ordered.remove(target)
            if (moving != null) {
                val result = LinkedHashMap<String, JSONObject>()
                ordered.forEach { (k, v) ->
                    if (k == before) result[target] = moving
                    result[k] = v
                }
                if (!result.containsKey(target)) result[target] = moving
                workspaces.clear()
                workspaces.putAll(result)
            }
            workspaces.keys.toList()
        }
        emitHost(frame("host/workspace-order-changed", JSONObject().put("workspaceIds", JSONArray(ids))))
        return JSONObject().put("workspaceIds", JSONArray(ids))
    }

    private fun settingsDescribe(): JSONObject {
        migrateLegacyLlmFile()
        val base = JSONObject((goldenValue("settings.describe") as JSONObject).toString())
        val arr = base.optJSONArray("namespaces") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val ns = arr.optJSONObject(i) ?: continue
            val name = ns.optString("ns")
            settingsValues[name]?.let { ns.put("value", redactedSettingsValue(it)) }
            settingRevisions[name]?.let { ns.put("revision", it) }
        }
        return base
    }

    /** 明文密钥只在引擎内部使用，绝不随 settings.describe / settings.* 响应回到 WebView。 */
    private fun redactedSettingsValue(value: JSONObject): JSONObject =
        JSONObject(value.toString()).apply { remove("apiKey") }

    private fun namespaceView(ns: String): JSONObject {
        val arr = settingsDescribe().optJSONArray("namespaces") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val v = arr.optJSONObject(i) ?: continue
            if (v.optString("ns") == ns) return v
        }
        return settingsNamespaceView(ns)
    }

    private fun settingsWrite(method: String, payload: JSONObject): JSONObject {
        val ns = payload.optString("ns")
        // 写操作在 golden 的默认值上做增量修改；从空对象开始会丢掉 schema 要求的字段，
        // 客户端 decode 校验失败后设置项看起来就"保存了但没生效"。
        val gold = goldenNamespace(ns)
        val current = settingsValues.getOrPut(ns) {
            val value = gold?.optJSONObject("value")
            if (value != null) JSONObject(value.toString()) else JSONObject()
        }
        when (method) {
            "settings.update" -> {
                val patch = payload.optJSONObject("patch") ?: JSONObject()
                for (k in patch.keys()) current.put(k, patch.get(k))
            }
            "settings.replace" -> {
                val section = payload.optJSONObject("section") ?: JSONObject()
                val fresh = JSONObject()
                for (k in section.keys()) fresh.put(k, section.get(k))
                settingsValues[ns] = fresh
            }
            "settings.mutate" -> {
                val ops = payload.optJSONArray("ops") ?: JSONArray()
                for (i in 0 until ops.length()) {
                    val op = ops.optJSONObject(i) ?: continue
                    val path = op.optJSONArray("path") ?: JSONArray()
                    val key = (0 until path.length()).joinToString(".") { path.optString(it) }
                    if (op.optString("op") == "unset") current.remove(key)
                    else if (key.isNotBlank()) current.put(key, op.opt("value") ?: JSONObject.NULL)
                }
            }
        }
        // 推进 revision，让客户端的 expectedRevision 与回读保持一致。
        settingRevisions[ns] = (settingRevisions[ns] ?: gold?.optInt("revision", 0) ?: 0) + 1
        // 模型目录的写操作同步进 registry，使 providers/models 下一次调用即生效。
        if (ns == LlmProviderRegistry.NS_DEEPSEEK || ns == LlmProviderRegistry.NS_PI_AI) {
            llmRegistry.configureProvider(ns, settingsValues[ns] ?: current)
        }
        return namespaceView(ns)
    }

    private fun credentialsDescribe(payload: JSONObject): JSONObject {
        migrateLegacyLlmFile()
        val out = JSONObject()
        val refs = payload.optJSONArray("refs") ?: JSONArray()
        val keyRef = nonBlank(settingsValues["llm-deepseek"]?.optString("apiKeyEnv")) ?: "DEEPSEEK_API_KEY"
        for (i in 0 until refs.length()) {
            val ref = refs.optString(i)
            val configured = credentialSecret(ref).isNotBlank() ||
                (ref == keyRef && settingsValues["llm-deepseek"]?.optString("apiKey")?.isNotBlank() == true)
            out.put(ref, JSONObject()
                .put("configured", configured)
                .put("source", if (configured) "file" else JSONObject.NULL)
                .put("writable", true))
        }
        return JSONObject().put("credentials", out)
    }

    private fun credentialsWrite(payload: JSONObject, unset: Boolean): JSONObject {
        val ref = payload.optString("ref")
        if (unset) {
            credentialSecrets.remove(ref)
            credentialRefs.remove(ref)
            prefs.edit().remove("credential.$ref").apply()
        } else {
            val value = payload.optString("value").trim()
            if (value.isNotBlank()) {
                credentialSecrets[ref] = value
                credentialRefs[ref] = true
                prefs.edit().putString("credential.$ref", value).apply()
            }
        }
        return JSONObject()
    }

    /** 经典 host 实际生效的 preset 口径：standard 完全不追加前缀，保证零行为漂移。 */
    private class PresetProfile(
        val persona: String,
        val toolNote: String,
        val hiddenTools: Set<String>,
        val document: String,
    )

    private fun presetProfile(id: String): PresetProfile = when (id) {
        "ptc" -> PresetProfile(
            persona = "You are operating in the PTC (Code Mode) preset. Prefer the on-device run_code tool and the __dsh bridges for multi-step logic; commands execute inside the device sandbox. There is no Node PTC runtime on this device.",
            toolNote = "Effective tools: the classic-host built-in set, including run_code and the __dsh bridges.",
            hiddenTools = emptySet(),
            document = PTC_PRESET_DOCUMENT,
        )
        "minimal" -> PresetProfile(
            persona = "You are operating in the minimal preset. Keep answers short and do only the directly requested work.",
            toolNote = "Effective tools: file, shell, web and plugin/skill tools. Background job tools (job_list/job_output/job_kill) and subagent are NOT exposed in this preset.",
            hiddenTools = setOf("subagent", "job_list", "job_output", "job_kill"),
            document = MINIMAL_PRESET_DOCUMENT,
        )
        "cordis" -> PresetProfile(
            persona = "You are a coding agent powered by the on-device model. You help the user customize DeepSeek Harness itself: inspect installed plugins and skills, edit workspace files and describe preset/plugin drafts. Full bundle-patch authoring lives in the WebView preview host, not in this classic host.",
            toolNote = "Effective tools: the classic-host built-in set plus plugin/skill inspection tools (plugin_inventory, plugin_toggle, skill_list, skill_read, skill, plugin_manager, plugin_market, cordis_inspect).",
            hiddenTools = emptySet(),
            document = CORDIS_PRESET_DOCUMENT,
        )
        else -> PresetProfile("", "", emptySet(), STANDARD_PRESET_DOCUMENT)
    }

    private fun agentPresetList(): JSONObject {
        val base = JSONObject((goldenValue("agentPreset.list") as JSONObject).toString())
        val arr = base.optJSONArray("presets") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            // id 对齐上游 registry：code -> ptc；code 只保留为 select/read 的兼容别名。
            if (p.optString("id") == "code") {
                p.put("id", "ptc").put("aliases", JSONArray().put("code"))
            }
        }
        userPresets.keys.forEach { id ->
            arr.put(JSONObject().put("id", id).put("trust", "user").put("isDefault", false)
                .put("name", id).put("description", "设备内自定义 Agent 预设"))
        }
        return base.put("presets", arr).put("authorable", true)
    }

    /** select 写入宿主默认（含偏好持久化）与当前会话；后续每轮都会读取它。 */
    private fun agentPresetSelect(payload: JSONObject): JSONObject {
        val requested = payload.optString("agentPreset")
            .ifBlank { payload.optString("preset") }
            .ifBlank { payload.optString("id") }
        val id = canonicalPresetId(requested.ifBlank { "standard" })
        selectedAgentPreset = id
        prefs.edit().putString("agentPreset.selected", id).apply()
        // 有 sessionId（或当前活跃会话）时同步写入会话，让 UI 标签与本轮模型输入一致。
        val sid = payload.optString("sessionId").ifBlank { activeSessionId }
        if (!sid.isNullOrBlank()) {
            synchronized(sessions) {
                sessions[sid]?.let { s -> s.agentPreset = id; saveState() }
            }
        }
        return JSONObject().put("agentPreset", id).put("applied", true)
    }

    private fun agentPresetRead(payload: JSONObject): JSONObject {
        val id = canonicalPresetId(payload.optString("agentPreset", "standard"))
        val custom = userPresets[id]
        val profile = presetProfile(id)
        return JSONObject()
            .put("agentPreset", id)
            .put("trust", if (custom != null) "user" else "system")
            .put("content", custom ?: profile.document)
            .put("name", id)
            .put("description", profile.toolNote)
    }

    private fun agentPresetCopy(payload: JSONObject): JSONObject {
        val from = canonicalPresetId(payload.optString("from", "standard"))
        val id = payload.optString("agentPreset").ifBlank { "user-" + UUID.randomUUID().toString() }
        val content = userPresets[from] ?: presetProfile(from).document
        userPresets[id] = content
        return JSONObject().put("agentPreset", id)
    }

    private fun agentPresetRemove(payload: JSONObject): JSONObject {
        userPresets.remove(payload.optString("agentPreset"))
        return JSONObject()
    }

    /** 文本搜索：遍历持久化事件，返回 DSH 的 {items,hasMore} 形状。 */
    private fun sessionSearch(payload: JSONObject): JSONObject {
        val query = payload.optString("query")
        val items = JSONArray()
        if (query.isBlank()) return JSONObject().put("items", items).put("hasMore", false)
        synchronized(sessions) {
            sessions.values.forEach { s ->
                // 单遍扫描：命中即停，blockText 每条事件只算一次（原来 filter + first() 算两遍）。
                var hit: String? = null
                for (e in s.events) {
                    val text = blockText(e.optJSONObject("data")?.optJSONArray("content"))
                    if (text.contains(query, true)) { hit = text; break }
                }
                val snippet = hit ?: return@forEach
                items.put(JSONObject().put("sessionId", s.id).put("snippet", snippet.take(240)))
            }
        }
        return JSONObject().put("items", items).put("hasMore", false)
    }

    private fun sessionAttachment(payload: JSONObject): JSONObject {
        val id = payload.optString("attachmentId")
        val att = attachmentStore.get(id)
        if (att == null) throw RpcException("attachment/not-found", "unknown attachment $id")
        val json = att.toJson()
        // bytes 已是正整数；base64 只放在 data 中，避免客户端 schema decode 失败。
        return JSONObject().put("attachment", json).put("data", json.optString("data"))
    }

    private fun sessionUpdateQueue(payload: JSONObject): JSONObject {
        val id = payload.optString("sessionId")
        val s = synchronized(sessions) { sessions[id] } ?: throw RpcException("session/not-found", "unknown session")
        val items = sessionQueues.getOrPut(id) { JSONArray() }
        val action = payload.optJSONObject("action") ?: JSONObject()
        val itemId = payload.optString("itemId")
        when (action.optString("kind")) {
            "remove" -> {
                val kept = JSONArray()
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    if (it.optString("id") != itemId) kept.put(it)
                }
                sessionQueues[id] = kept
            }
            "edit" -> {
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    if (it.optString("id") == itemId) {
                        it.put("message", JSONObject()
                            .put("id", itemId).put("role", "user")
                            .put("content", action.optJSONArray("content") ?: JSONArray())
                            .put("source", JSONObject().put("kind", "user")))
                    }
                }
            }
            "steer" -> {
                // 入队消息立即转为新 turn，沿用 session.prompt 的入口。
                val content = JSONArray()
                for (i in 0 until items.length()) {
                    val it = items.optJSONObject(i) ?: continue
                    if (it.optString("id") == itemId) content.put(it.optJSONObject("message")?.optJSONArray("content") ?: JSONArray())
                }
                sessionQueues[id] = JSONArray()
                if (content.length() > 0) sessionPrompt(JSONObject().put("sessionId", id).put("content", content))
            }
        }
        emitMux(frame("session/queue", JSONObject()
            .put("sessionId", id).put("items", sessionQueues[id] ?: JSONArray())))
        s.updatedAt = System.currentTimeMillis()
        return JSONObject().put("accepted", true)
    }

    private fun goalRef(payload: JSONObject): Pair<String, JSONObject> {
        val ref = payload.optJSONObject("ref")
        val id = ref?.optString("id").takeUnless { it.isNullOrBlank() }
            ?: payload.optString("sessionId") + "-goal"
        val goal = goals.getOrPut(id) { JSONObject().put("id", id).put("revision", 0) }
        return id to goal
    }

    private fun goalCreate(payload: JSONObject): JSONObject {
        val (id, goal) = goalRef(payload)
        goal.put("objective", payload.optString("objective"))
        goal.put("maxGoalRounds", payload.optInt("maxGoalRounds", 5))
        goal.put("revision", goal.optInt("revision") + 1)
        goals[id] = goal
        return JSONObject().put("ref", JSONObject().put("id", id).put("revision", goal.optInt("revision")))
    }

    private fun goalUpdate(method: String, payload: JSONObject): JSONObject {
        val (id, goal) = goalRef(payload)
        when (method) {
            "goal.edit" -> {
                if (payload.has("objective")) goal.put("objective", payload.optString("objective"))
                if (payload.has("maxGoalRounds")) goal.put("maxGoalRounds", payload.optInt("maxGoalRounds"))
            }
            "goal.pause" -> goal.put("status", "paused")
            "goal.resume" -> goal.put("status", "active")
            "goal.complete" -> goal.put("status", "completed")
        }
        goal.put("revision", goal.optInt("revision") + 1)
        goals[id] = goal
        return JSONObject().put("ref", JSONObject().put("id", id).put("revision", goal.optInt("revision")))
    }

    private fun goalClear(payload: JSONObject): JSONObject {
        val (id, _) = goalRef(payload)
        goals.remove(id)
        return JSONObject().put("cleared", true)
    }

    private fun childSessions(parentId: String): List<Session> =
        synchronized(sessions) { sessions.values.filter { it.parentId == parentId } }

    private fun subagentList(payload: JSONObject): JSONObject {
        val parent = payload.optString("parentSessionId")
        val entries = JSONArray()
        childSessions(parent).forEach { child ->
            entries.put(JSONObject()
                .put("kind", "child")
                .put("id", child.id)
                .put("mode", "one-shot")
                .put("activity", if (child.running) "running" else "inactive")
                .put("hasChildren", childSessions(child.id).isNotEmpty())
                .put("label", child.title ?: child.id))
        }
        return JSONObject().put("entries", entries).put("parentAvailable", sessions.containsKey(parent))
    }

    private fun subagentHistory(payload: JSONObject): JSONObject {
        val child = synchronized(sessions) { sessions[payload.optString("childSessionId")] }
            ?: throw RpcException("subagent/not-found", "unknown child")
        val events = JSONArray()
        child.events.forEach { events.put(JSONObject().put("event", it)) }
        return JSONObject().put("events", events).put("hasMore", false)
    }

    private fun subagentPrompt(payload: JSONObject): JSONObject {
        val child = synchronized(sessions) { sessions[payload.optString("childSessionId")] }
            ?: throw RpcException("subagent/not-found", "unknown child")
        val parts = payload.optJSONArray("content") ?: JSONArray()
        val text = (0 until parts.length()).joinToString("") { parts.optJSONObject(it)?.optString("text") ?: "" }
        val id = UUID.randomUUID().toString()
        appendEvent(child, "user/message", JSONObject()
            .put("id", id).put("role", "user")
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("source", JSONObject().put("kind", "user")), "append")
        Thread {
            try {
                val reply = callLlm(child, null)
                appendEvent(child, "assistant/message", JSONObject()
                    .put("turn", child.turn + 1).put("step", 0)
                    .put("message", JSONObject().put("id", UUID.randomUUID().toString()).put("role", "assistant")
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", reply.text)))
                        .put("source", JSONObject().put("kind", "model").put("provider", "deepseek-official").put("model", llmConfig().model))), "append")
            } catch (e: Exception) {
                Log.w(TAG, "subagent prompt failed: ${e.message}")
            }
        }.start()
        return JSONObject().put("messageId", id)
    }

    private fun subagentInterrupt(payload: JSONObject): JSONObject {
        val child = synchronized(sessions) { sessions[payload.optString("childSessionId")] }
            ?: throw RpcException("subagent/not-found", "unknown child")
        synchronized(sessions) { child.running = false }
        flushState()
        activeRequests.remove(child.id)?.disconnect()
        emitHost(frame("host/session-status", JSONObject().put("sessionId", child.id).put("running", false)))
        return JSONObject().put("accepted", true)
    }

    // ---- 工具运行时：按 DSH 0.1.1 wire 契约做的最小 Android 适配 ----

    private data class ToolCall(val id: String, val name: String, val arguments: String)
    private data class LlmReply(val text: String, val toolCalls: List<ToolCall>)
    private data class ToolOutcome(val text: String, val isError: Boolean = false, val meta: JSONObject? = null)
    private data class SkillEntry(val name: String, val description: String, val content: String)

    /** 追加一条会话事件：严格递增 seq、持久化、并通过 mux 推给客户端。 */
    private fun appendEvent(
        s: Session, type: String, data: JSONObject,
        surfaceOp: String? = null, sourceSeqs: JSONArray? = null, view: JSONObject? = null,
    ): JSONObject {
        if (type == "user/message") attachLatestReminder(data)
        val ev: JSONObject
        synchronized(sessions) {
            s.seq++
            ev = event(type, data, s.seq, surfaceOp)
            if (sourceSeqs != null) ev.put("sourceEventSeqs", sourceSeqs)
            s.events.add(ev)
            s.updatedAt = System.currentTimeMillis()
            saveState()
        }
        val payload = JSONObject().put("sessionId", s.id).put("event", ev)
        if (view != null) payload.put("view", view)
        emitMux(frame("session/event", payload))
        return ev
    }

    /** 0.1.1 的工具卡片由 view.card 决定渲染变体；缺省会退化为通用卡片。 */
    private fun toolView(name: String, isResult: Boolean): JSONObject {
        val card = when {
            name == "bash" || name == "terminal_open" || name == "terminal_send" -> "bash"
            name in READ_TOOLS -> "read"
            name in EDIT_TOOLS -> "edit"
            name in WEB_TOOLS -> "web"
            else -> "others"
        }
        return JSONObject().put("for", if (isResult) "result" else "call")
            .put("view", JSONObject().put("card", card))
    }

    private fun isRunning(s: Session): Boolean = synchronized(sessions) { s.running }

    /**
     * 与 DSH agent loop 同构的最小循环：turn → step → 请求 → 工具 → step/end → turn/end。
     * 事件类型与 data 形状对齐 0.1.1 客户端，工具卡片因此可被正常渲染。
     */
    private fun runAgent(s: Session) {
        val turn = synchronized(sessions) { s.turn++; s.turn }
        appendEvent(s, "turn/start", JSONObject().put("turn", turn))
        var step = 0
        while (step < MAX_AGENT_STEPS && isRunning(s)) {
            maybeCompact(s, turn)
            appendEvent(s, "step/start", JSONObject().put("turn", turn).put("step", step))
            val reply = callLlm(s, toolSchemas(effectivePreset(s)))
            val content = JSONArray().put(JSONObject().put("type", "text").put("text", reply.text))
            reply.toolCalls.forEach { tc ->
                content.put(JSONObject()
                    .put("type", "tool-call")
                    .put("id", tc.id)
                    .put("name", tc.name)
                    .put("arguments", tc.arguments))
            }
            appendEvent(s, "assistant/message", JSONObject()
                .put("turn", turn).put("step", step)
                .put("message", JSONObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("role", "assistant")
                    .put("content", content)
                    .put("source", JSONObject()
                        .put("kind", "model")
                        .put("provider", "deepseek-official")
                        .put("model", llmConfig().model))), "append")
            if (reply.toolCalls.isEmpty()) break

            for (tc in reply.toolCalls) {
                if (!isRunning(s)) break
                val callSeq = appendEvent(s, "tool/call", JSONObject()
                    .put("turn", turn).put("step", step)
                    .put("callId", tc.id).put("name", tc.name)
                    .put("arguments", tc.arguments),
                    view = toolView(tc.name, false)).optInt("seq")
                val outcome = try {
                    executeTool(s, tc, turn, step)
                } catch (e: Exception) {
                    ToolOutcome(e.message ?: "tool failed", true)
                }
                appendEvent(s, "tool/result", JSONObject()
                    .put("turn", turn).put("step", step)
                    .put("message", JSONObject()
                        .put("id", UUID.randomUUID().toString())
                        .put("role", "tool")
                        .put("source", JSONObject().put("kind", "tool").put("callId", tc.id))
                        .put("content", JSONArray().put(JSONObject()
                            .put("type", "tool-result")
                            .put("toolCallId", tc.id)
                            .put("content", JSONArray().put(JSONObject()
                                .put("type", "text").put("text", outcome.text)))
                            .put("isError", outcome.isError))))
                    .put("meta", outcome.meta ?: JSONObject.NULL),
                    "append", JSONArray().put(callSeq), toolView(tc.name, true))
            }
            appendEvent(s, "step/end", JSONObject().put("turn", turn).put("step", step))
            step++
        }
        appendEvent(s, "turn/end", JSONObject()
            .put("turn", turn).put("reason", JSONObject().put("kind", "completed")))
        synchronized(sessions) {
            s.running = false
            s.updatedAt = System.currentTimeMillis()
        }
        flushState()
        emitHost(frame("host/session-status", JSONObject().put("sessionId", s.id).put("running", false)))
    }

    /** 压缩：先用一次无工具请求生成摘要，再写 DSH 的 compaction 事件序列，摘要进入后续 system。 */
    private fun maybeCompact(s: Session, turn: Int) {
        val size = synchronized(sessions) { s.events.size }
        if (size < COMPACT_AFTER_EVENTS) return
        val transcript = buildMessages(s).toString()
        val summary = try {
            callLlm(s, null, "Summarize this conversation for continuation. Preserve decisions, file paths, tool results and pending tasks.\n$transcript").text
        } catch (e: Exception) {
            Log.w(TAG, "compaction failed: ${e.message}")
            return
        }
        val cid = UUID.randomUUID().toString()
        appendEvent(s, "compaction/start", JSONObject().put("compactionId", cid).put("turn", turn))
        appendEvent(s, "compaction/summary", JSONObject()
            .put("compactionId", cid)
            .put("summary", JSONArray().put(JSONObject().put("type", "text").put("text", summary)))
            .put("shadowedRange", JSONObject().put("start", 0).put("end", size))
            .put("shadowedSeqs", JSONArray())
            .put("shadowedTokenCount", size)
            .put("provider", "deepseek-official")
            .put("model", llmConfig().model))
        appendEvent(s, "compaction/end", JSONObject().put("compactionId", cid).put("turn", turn))
        synchronized(sessions) { s.summary = summary }
        flushState()
    }

    // ---- 工具定义（OpenAI function calling 形状） ----

    private fun functionTool(name: String, description: String, parameters: JSONObject): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", description).put("parameters", parameters))

    private fun strProp(description: String): JSONObject =
        JSONObject().put("type", "string").put("description", description)

    private fun intProp(description: String): JSONObject =
        JSONObject().put("type", "integer").put("description", description)

    /**
     * 70+ 个静态工具定义只在首次使用时构建一次；每个 agent step 只做引用拷贝。
     * MCP 的动态 schema 不进缓存：McpBridge 后台刷新后必须立刻对模型可见。
     */
    private val staticToolSchemas: JSONArray by lazy { JSONArray()
        .put(functionTool("bash", "Run a shell command on the Android device. Requires user approval.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("command", strProp("Shell command to execute"))
                .put("description", strProp("Short description of what the command does"))
                .put("workdir", strProp("Working directory inside the workspace")))
            .put("required", JSONArray().put("command").put("description"))))
        .put(functionTool("read", "Read a text file or list a directory inside the workspace.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("file_path", strProp("Path relative to the workspace"))
                .put("offset", JSONObject().put("type", "integer").put("description", "First line"))
                .put("limit", JSONObject().put("type", "integer").put("description", "Max lines")))
            .put("required", JSONArray().put("file_path"))))
        .put(functionTool("write", "Create or overwrite a file inside the workspace. Requires user approval.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("file_path", strProp("Path relative to the workspace"))
                .put("content", strProp("Full file content")))
            .put("required", JSONArray().put("file_path").put("content"))))
        .put(functionTool("edit", "Replace text in a workspace file. Requires user approval.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("file_path", strProp("Path relative to the workspace"))
                .put("old_string", strProp("Text to replace"))
                .put("new_string", strProp("Replacement text"))
                .put("replace_all", JSONObject().put("type", "boolean").put("description", "Replace every occurrence")))
            .put("required", JSONArray().put("file_path").put("old_string").put("new_string"))))
        .put(functionTool("glob", "Find files by name pattern inside the workspace.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("pattern", strProp("Glob pattern, e.g. **/*.kt"))
                .put("path", strProp("Subdirectory to search")))
            .put("required", JSONArray().put("pattern"))))
        .put(functionTool("grep", "Search file contents inside the workspace.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("pattern", strProp("Text to search for"))
                .put("path", strProp("Subdirectory to search")))
            .put("required", JSONArray().put("pattern"))))
        .put(functionTool("web_fetch", "Fetch a URL and return its text content.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("url", strProp("Absolute http(s) URL")))
            .put("required", JSONArray().put("url"))))
        .put(functionTool("web_search", "Search the web with DuckDuckGo.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("queries", JSONObject().put("type", "array").put("description", "Search queries")
                    .put("items", JSONObject().put("type", "string"))))
            .put("required", JSONArray().put("queries"))))
        .put(functionTool("todo_write", "Replace the session todo list.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("todos", JSONObject().put("type", "array").put("description", "Todo items")
                    .put("items", JSONObject().put("type", "object")
                        .put("properties", JSONObject()
                            .put("content", JSONObject().put("type", "string"))
                            .put("status", JSONObject().put("type", "string"))))))
            .put("required", JSONArray().put("todos"))))
        .put(functionTool("skill", "Load the full instructions of a named skill.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("name", strProp("Skill name")))
            .put("required", JSONArray().put("name"))))
        .put(functionTool("subagent", "Delegate a task to a child agent running on this device.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("description", strProp("Short description of the delegated task"))
                .put("prompt", strProp("Full task prompt for the child agent")))
            .put("required", JSONArray().put("description").put("prompt"))))
        .put(functionTool("ask_user_question", "Ask the user one or multiple choice questions.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("questions", JSONObject().put("type", "array").put("description", "Questions")
                    .put("items", JSONObject().put("type", "object")
                        .put("properties", JSONObject()
                            .put("id", JSONObject().put("type", "string"))
                            .put("question", JSONObject().put("type", "string"))
                            .put("header", JSONObject().put("type", "string"))
                            .put("options", JSONObject().put("type", "array")
                                .put("items", JSONObject().put("type", "object")
                                    .put("properties", JSONObject().put("label", JSONObject().put("type", "string")))))))))
            .put("required", JSONArray().put("questions"))))
        .put(functionTool("apply_patch", "Apply a unified diff patch inside the workspace.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("input", strProp("Unified diff text")))
            .put("required", JSONArray().put("input"))))
        .put(functionTool("str_replace_editor", "View/create/replace/insert in a workspace file.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("command", strProp("view|create|str_replace|insert"))
                .put("file_path", strProp("Path relative to the workspace"))
                .put("file_text", strProp("Content for create"))
                .put("old_str", strProp("Text to replace"))
                .put("new_str", strProp("Replacement text"))
                .put("insert_line", JSONObject().put("type", "integer").put("description", "Insert after this line")))
            .put("required", JSONArray().put("command").put("file_path"))))
        .put(functionTool("exit_plan_mode", "Submit a plan for user approval.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("plan", strProp("Markdown plan")))
            .put("required", JSONArray().put("plan"))))
        .put(functionTool("computer_use", "Android screen control via the accessibility service (NO shell equivalent). CURRENTLY UNAVAILABLE when the system accessibility master switch is off: dshctl perm status then reports accessibility=false even if the service is installed. In that case direct the user to 设置 → 辅助功能/无障碍 → 已下载的服务 → DSH → 打开, then re-check; do not claim the screen was read or clicked. Reads the view hierarchy across ALL accessible windows (including other apps), and can click by text or by physical pixel coordinates. ALWAYS run `dshctl perm status` first. Actions: describe (list clickable/editable nodes with bounds, window id and package), click (text=label), input (text=content, needs input focus), tap_xy (x,y in physical pixels), swipe_xy (x1,y1,x2,y2,duration in ms), home, back. Returns a structured result; do not assume success.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("action", strProp("describe|click|input|tap_xy|swipe_xy|home|back"))
                .put("text", strProp("Target text for click/input"))
                .put("x", intProp("Physical pixel X for tap_xy"))
                .put("y", intProp("Physical pixel Y for tap_xy"))
                .put("x1", intProp("Start X for swipe_xy"))
                .put("y1", intProp("Start Y for swipe_xy"))
                .put("x2", intProp("End X for swipe_xy"))
                .put("y2", intProp("End Y for swipe_xy"))
                .put("duration", intProp("Swipe duration ms for swipe_xy")))
            .put("required", JSONArray().put("action"))))
        .put(functionTool("job_list", "List background jobs.", JSONObject()
            .put("type", "object").put("properties", JSONObject())
            .put("required", JSONArray())))
        .put(functionTool("job_output", "Read the tail of a background job output.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("job_id", strProp("Job id"))
                .put("tail_lines", JSONObject().put("type", "integer").put("description", "Lines to return")))
            .put("required", JSONArray().put("job_id"))))
        .put(functionTool("job_kill", "Kill a background job.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("job_id", strProp("Job id")))
            .put("required", JSONArray().put("job_id"))))
        .put(functionTool("terminal_open", "Open a persistent shell session on the device (non-interactive /system/bin/sh, NOT a PTY). cwd and shell variables are kept between terminal_send calls. Returns a session id. The optional command runs as the first command in the session. No interactive stdin and no signals.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("command", strProp("Optional first command to run in the session"))
                .put("label", strProp("Short label / session id")))
            .put("required", JSONArray())))
        .put(functionTool("terminal_send", "Send one command line to a persistent shell session opened by terminal_open. cwd and shell variables persist between calls; returns that command's output. There is NO interactive stdin: programs waiting on stdin (readline, vi, top interactive mode) will time out. Use bash for a single one-shot command.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("session_id", strProp("Session id returned by terminal_open"))
                .put("command", strProp("Command line to execute")))
            .put("required", JSONArray().put("session_id").put("command"))))
        .put(functionTool("terminal_close", "Close a persistent shell session (or a legacy background job).", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("session_id", strProp("Session id")))
            .put("required", JSONArray().put("session_id"))))
        .put(functionTool("terminal_list", "List persistent shell sessions as {id, running}.", JSONObject()
            .put("type", "object").put("properties", JSONObject())
            .put("required", JSONArray())))
        .put(functionTool("dshctl", "Android device permission command line. Run 'dshctl help' to list commands. Use 'dshctl perm status' to inspect, 'dshctl perm request <key>' to ask the user, 'dshctl wireless pair <6-digit code>' to authorize the app's adb key, 'dshctl admin activate' for device admin. Always re-check with status after a request; permissions cannot be granted silently by code.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("command", strProp("Full dshctl command line")))
            .put("required", JSONArray().put("command"))))
        .put(functionTool("approval_status", "Read the authoritative approval policy of THIS classic host session. Returns preset, sandbox mode and the DSH-style ask|never policy. The WebView preview Worker has an independent DSH session policy: a delegated subagent is pinned to never and danger-full-access also means never, so 'Approval prompts are disabled' there does NOT mean this host disabled approvals.", JSONObject()
            .put("type", "object").put("properties", JSONObject()).put("required", JSONArray())))
        .put(functionTool("device_capability", "Inspect Android device permissions/capabilities, or request one through the same approval/confirmation path as dshctl perm request. status is read-only; request opens a system page for the USER and must be re-checked with status in a later step. Keys: accessibility, deviceAdmin, storage, notifications, camera, microphone, overlay, installUnknown, wirelessAdb, developerOptions.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("action", strProp("status|request"))
                .put("key", strProp("Permission key for request")))
            .put("required", JSONArray().put("action"))))
        .put(functionTool("device_camera", "Camera capability on the device. status reports the CAMERA runtime permission; capture silently grabs one JPEG frame via Camera2 into the workspace — NO system camera UI and NO user shutter press. Requires the camera permission; never claim a photo was captured before the saved workspace path appears.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("action", strProp("status|capture")))
            .put("required", JSONArray().put("action"))))
        .put(functionTool("device_screen", "Accessibility-based screen control on the device. Reads the view hierarchy and clicks/types by text (NOT coordinates); there is no shell equivalent. CURRENTLY UNAVAILABLE when accessibility=false (the system master switch is off, not necessarily an uninstalled service): check with device_capability(status) or dshctl perm status, then guide the user to 设置 → 辅助功能/无障碍 → 已下载的服务 → DSH → 打开. Actions: describe, click(text), input(text), home, back.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("action", strProp("describe|click|input|home|back"))
                .put("text", strProp("Target text for click/input")))
            .put("required", JSONArray().put("action"))))
        .put(codegen.schema())
        .put(functionTool("image_info", "Inspect an image's dimensions and source.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("source", strProp("Absolute file path inside the workspace")))
            .put("required", JSONArray().put("source"))))
        .put(functionTool("image_transform", "Process images natively: resize/rotate/grayscale/crop. Compress is not available in this build; use resize to reduce dimensions.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("source", strProp("Absolute file path inside the workspace"))
                .put("op", strProp("resize|rotate|grayscale|crop"))
                .put("params", JSONObject().put("type", "object").put("description", "width,height,degrees,left,top,right,bottom")))
            .put("required", JSONArray().put("source").put("op"))))
        .put(functionTool("document_text", "Extract text from txt/md/json/xml/html/csv/docx; PDF returns page count.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject().put("path", strProp("File path")))
            .put("required", JSONArray().put("path"))))
        .put(functionTool("feedback", "Store user feedback about a session/answer. The host injects the current session id; a model-supplied sessionId is ignored.", JSONObject()
            .put("type", "object")
            .put("properties", JSONObject()
                .put("action", strProp("add|list|remove"))
                .put("kind", strProp("like|dislike|issue|idea"))
                .put("value", strProp("Feedback text"))
                .put("ref", strProp("Message or event reference"))
                .put("id", strProp("Feedback id for remove"))
                .put("sessionId", strProp("Optional (ignored): feedback is always attached to the calling session")))
            .put("required", JSONArray().put("action"))))
        // schedule_add 已移除：统一使用 GoalScheduleTools 暴露的 DSH 原版 schedule_create。
        // 分发处仍保留 schedule_add 作为旧调用的兼容别名，但不再向模型暴露第二个 schema。
        // 各模块 schemas() 返回的是"工具数组"：必须逐项拍平追加。
        // 此前写成 .put(module.schemas())，把整个数组嵌套成单个 JSONArray 项
        // （tools[33..39] 为 7 个嵌套数组），provider 端 422 unknown variant 拒收，
        // 经典引擎接入这些模块后所有 agent 会话全部失败（真机 422 复现定位）。
        .also { base ->
            for (module in arrayOf(
                extraTools.schemas(), pluginManager.schemas(), mcpResources.schemas(),
                workflowTools.schemas(), subagentControl.schemas(), sessionQueryTools.schemas(),
                goalScheduleTools.schemas(),
            )) {
                for (i in 0 until module.length()) base.put(module.opt(i))
            }
        }
    }

    private fun toolSchemas(presetId: String): JSONArray {
        val out = JSONArray()
        val hidden = presetProfile(presetId).hiddenTools
        fun appendVisible(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                val item = arr.opt(i)
                val name = (item as? JSONObject)?.optJSONObject("function")?.optString("name")
                if (!name.isNullOrBlank() && name in hidden) continue
                out.put(item)
            }
        }
        appendVisible(staticToolSchemas)
        // 每步实时读取 MCP 工具表：MCP agent 要求配置/刷新后立即生效。
        appendVisible(mcpBridge.schemas())
        return out
    }

    // ---- 工具执行 ----

    private val sessionTodos = ConcurrentHashMap<String, JSONArray>()
    private val scheduleStore = ScheduleStore(context.filesDir)
    private val attachmentStore = AttachmentStore(context, context.filesDir)
    private val feedbackStore = FeedbackStore(context.filesDir)
    private val sessionExporter = SessionExporter(context.filesDir)
    private val mediaTools = MediaTools(context, { workspacePath() })
    private val jsRuntime = JsRuntime()
    private val npmProvider = NpmProvider(context)
    private val codegen = CodegenTools(jsRuntime) { workspacePath() }
    /** 由 LocalDshHost 注入，供 __dsh.shell.* 使用。 */
    var jsShellHost: LocalDshHost? = null
    /** 由 LocalDshHost 注入的无线配对入口（配对模块就绪后提供）。 */
    var pairWireless: ((String) -> Pair<Boolean, String>)? = null

    private val dshCtl by lazy {
        DshCtl(
            context,
            { capabilities },
            { code -> pairWireless?.invoke(code) ?: Pair(false, "配对模块尚未接入") },
            ::approvalPreset,
            ::switchApprovalPreset,
        )
    }

    /**
     * 页面桥与预览 dev 运行时共用的审批判定。拿不到会话时 fail-closed。
     * 保持单一实现，避免两处口径漂移（见 [authorizeDevRuntime]）。
     */
    private val jsBridgeAuthorize: (String, JSONObject) -> Boolean = { _op, _args ->
        // 唯一权限开关：界面「完全权限」菜单。permissive ⇒ 放行，其余 ⇒ 拒绝。
        // 不再在此之外另设会话弹窗或 dshctl 高危二次确认，避免两套审批口径漂移。
        approvalPolicy.isFullAccess()
    }

    /** 供 LocalDshHost 的 DevRuntime 复用页面桥的审批口径。 */
    fun authorizeJsBridge(op: String, args: JSONObject): Boolean = jsBridgeAuthorize(op, args)

    /**
     * 预览 Worker 的 dev.* 门禁：list/status 只读；run/test 是已验证主路径，
     * standard/permissive 下不额外弹窗，strict 下按敏感脚本审批；
     * install/automate 始终按 shell 敏感动作审批。无会话时 fail-closed。
     */
    fun authorizeDevRuntime(op: String, args: JSONObject): Boolean {
        if (op == "dev.status" || op == "dev.list") return true
        val sensitive = op == "dev.install" || op == "dev.automate" ||
            (approvalPolicy.preset() == "strict" && (op == "dev.run" || op == "dev.test"))
        if (!sensitive) return true
        return authorizeJsBridge("js.shell.run", JSONObject(args.toString()).put("_devOp", op))
    }

    /** AndroidShellCommands 待确认操作的宿主审批口：钉在当前工具会话上，无会话一律拒绝。 */
    fun requestShellConfirmation(kind: String, description: String, token: String): Boolean {
        val sid = toolSessionId.get()?.ifBlank { null } ?: currentAgentSessionId.ifBlank { null }
        val session = sid?.let { synchronized(sessions) { sessions[it] } } ?: return false
        return requestApproval(
            session,
            ToolCall("shell-confirm-$kind", kind, JSONObject().put("token", token).toString()),
            "允许执行：$description？",
        )
    }

    private val jsBridge by lazy {
        JsBridgeHandlers(
            host = jsShellHost,
            capabilities = capabilities,
            media = mediaTools,
            workspacePath = { workspacePath() },
            skillLoader = { name -> skillContent(name) },
            npm = npmProvider,
            // 脚本侧防御：即便桥接层未逐子调用审批，也不允许 __dsh.dshctl 改写全局审批预设。
            dshctl = { command ->
                if (isDshctlPresetChange(command)) {
                    "dshctl: 脚本不允许修改审批预设；请在界面中通过用户确认后切换"
                } else dshCtl.run(command)
            },
            // 与 job_* 工具共享同一后台任务注册表，避免脚本看到假任务。
            jobs = jobs,
            fullAccess = { approvalPolicy.isFullAccess() },
            // 与预览 dev 运行时共用同一审批判定（见 jsBridgeAuthorize）。
            authorize = jsBridgeAuthorize,
        )
    }
    /** JS 桥在 permissive 预设下对 dshctl 高危子命令的独立确认；无会话则拒绝。 */
    private fun requestJsConfirmation(op: String, args: JSONObject, reason: String): Boolean {
        val sid = toolSessionId.get()?.ifBlank { null } ?: currentAgentSessionId.ifBlank { null }
        val session = sid?.let { synchronized(sessions) { sessions[it] } } ?: return false
        return requestApproval(session, ToolCall("js-" + op, op, args.toString()), reason)
    }
    private val persistentShell = PersistentShell { dshCtl.run(it) }
    private val extraTools = ExtraTools(
        { workspacePath() },
        { command, cwd -> shellExec?.invoke(command, cwd)
            ?: DeviceShell.Result(-1, "", "shell backend unavailable", "app-uid") },
        ::approvalPreset,
        ::switchApprovalPreset,
    )
    private val mcpBridge = McpBridge().apply {
        // 配置从 dsh_android/mcp_servers 读取；内部自带后台 refreshToolsAsync，不阻塞 agent 线程。
        configureFromPrefs(context)
        refreshToolsAsync()
    }
    /** MCP resource 三件套：直接复用 bridge 的 session/headers/id，不再自建固定 id=1 连接。 */
    private val mcpResources = McpResources(mcpBridge)
    private val pluginManager = PluginManager(context) { workspacePath() }

    /** 设置面板专用只读/写入口；保持 PluginManager 实例私有，UI 不接触工具执行路径。 */
    /** 插件管理器的真实清单（区别于 assets 静态扫描的 pluginInventory(): JSONObject）。 */
    fun pluginManagerInventory(): org.json.JSONArray = pluginManager.inventory()

    fun pluginSetEnabled(entryId: String, enabled: Boolean): org.json.JSONObject =
        pluginManager.setEnabled(entryId, enabled)

    fun pluginUiStates(ids: org.json.JSONArray): org.json.JSONObject = pluginManager.uiStates(ids)

    fun pluginSetUiState(id: String, enabled: Boolean): org.json.JSONObject =
        pluginManager.setUiState(id, enabled)

    private val workflowTools = WorkflowTools().apply { workspacePath = { workspacePath() } }
    /**
     * 工具执行会话按线程隔离：executeTool 入口显式设置、出口清除。
     * 取代原全局 currentToolSessionId，避免并发会话互相覆盖目标归属；
     * 同时作为 GoalScheduleTools / SessionQueryTools / SubagentControlTools 的会话提供者。
     */
    private val toolSessionId = ThreadLocal<String>()
    /**
     * JS 桥的子调用可能来自非 agent 线程，ThreadLocal 在那里不可见；
     * 这个镜像只用于定位审批帧归属，会话隔离仍由各工具的 currentSessionId 注入保证。
     */
    @Volatile private var currentAgentSessionId: String = ""
    /** 供需要与旧 currentToolSessionId 形状对齐的注入点使用（永不跨线程共享）。 */
    private fun currentToolSessionId(): String = toolSessionId.get() ?: ""
    private val sessionQueryTools = SessionQueryTools(stateFile, currentSessionId = { currentToolSessionId().ifBlank { null } })
    private val goalScheduleTools = GoalScheduleTools(scheduleStore) { currentToolSessionId() }
    private val subagentControl by lazy {
        SubagentControlTools(
            {
                val out = org.json.JSONArray()
                synchronized(sessions) {
                    sessions.values.forEach { s ->
                        out.put(JSONObject()
                            .put("id", s.id)
                            .put("parentId", s.parentId ?: JSONObject.NULL)
                            .put("activity", if (s.running) "running" else "inactive")
                            .put("label", s.title ?: s.id))
                    }
                }
                out
            },
            { id, message ->
                val parts = JSONArray().put(JSONObject().put("type", "text").put("text", message))
                val r = subagentPrompt(JSONObject().put("childSessionId", id).put("content", parts))
                "已投递给 $id：${r.optString("messageId")}"
            },
            { id ->
                try {
                    subagentInterrupt(JSONObject().put("childSessionId", id))
                    true
                } catch (e: Exception) {
                    false // 未知 id 不谎报 accepted
                }
            },
            currentSessionId = { currentToolSessionId().ifBlank { null } },
            cancel = {
                val sid = currentToolSessionId()
                if (sid.isBlank()) true // 无法确定会话时 fail-closed，立即结束 wait_agent
                else synchronized(sessions) { sessions[sid]?.running?.not() ?: true }
            },
        )
    }
    private val workflowToolNames by lazy { schemaNames(workflowTools.schemas()) }
    private val sessionQueryToolNames by lazy { schemaNames(sessionQueryTools.schemas()) }
    private val goalScheduleToolNames by lazy { schemaNames(goalScheduleTools.schemas()) }
    private val subagentToolNames by lazy { schemaNames(subagentControl.schemas()) }

    private fun schemaNames(arr: JSONArray): Set<String> =
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optJSONObject("function")?.optString("name") }.toSet()
    private val extraToolNames by lazy {
        val arr = extraTools.schemas()
        (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optJSONObject("function")?.optString("name") }.toSet()
    }
    /** 实时计算，绝不缓存空集合：配置/工具列表刷新后下一次分发即可见。 */
    private fun mcpToolNames(): Set<String> = schemaNames(mcpBridge.schemas())
    private val jobs by lazy {
        DshBackgroundJobs(
            exec = { command, cwd ->
                shellExec?.invoke(command, cwd)
                    ?: DeviceShell.Result(-1, "", "shell backend unavailable", "app-uid")
            },
            // D10：任务状态与输出落盘，重启后 job_list / job_output 仍能查到真实历史。
            persistDir = java.io.File(context.filesDir, "dsh-jobs"),
        )
    }

    /** D10：把任务注册表暴露给设备桥，使「重启后仍可查到历史任务」可被 RPC 验证。 */
    fun jobListProvider(): () -> org.json.JSONArray = { jobs.list() }

    /** D10：后台任务启动入口（与 job_* 工具共享同一注册表实例）。 */
    fun jobStarter(): (String, String?) -> String = { command, label -> jobs.start(command, null, label) }

    /** 未经显式批准就执行敏感工具时，把 DSH 的沙箱拒绝/升级提示附在工具结果文本里。 */
    private fun withEscalationHint(tc: ToolCall, args: JSONObject, outcome: ToolOutcome): ToolOutcome {
        if (!outcome.isError) return outcome
        val requested = args.optString("sandbox_permissions").takeIf { it.isNotBlank() } ?: return outcome
        val hint = approvalPolicy.escalationHint(tc.name, requested) ?: return outcome
        return outcome.copy(text = (outcome.text + "\n" + hint).take(50_000))
    }

    /**
     * 统一审批门禁：先判定，再（必要时）问用户，最后执行并把升级提示附到错误结果上。
     * [policyToolName] 用于让 ApprovalPolicy 按 shell 口径判定（dshctl / pwsh / run_code
     * 等入口本身不在策略敏感集合里，但语义等价于命令执行），事件里的 toolName 仍是真实工具名。
     */
    private fun guarded(
        s: Session, tc: ToolCall, args: JSONObject, fallbackReason: String,
        policyToolName: String = tc.name, body: () -> ToolOutcome,
    ): ToolOutcome {
        val decision = approvalPolicy.decision(policyToolName, args)
        if (!decision.ask && decision.reason != null) {
            return withEscalationHint(tc, args, ToolOutcome(decision.reason, true))
        }
        if (decision.ask && !requestApproval(s, tc, decision.reason ?: fallbackReason)) {
            return withEscalationHint(tc, args, ToolOutcome("用户拒绝了 ${tc.name} 操作", true))
        }
        return withEscalationHint(tc, args, try { body() } catch (e: Exception) {
            ToolOutcome(e.message ?: "工具执行失败", true)
        })
    }

    /**
     * 统一 isError 契约：工具只给文本时，用保守的语义模式补判失败/降级。
     * 只匹配明确的前缀与结构化失败标记，避免把「剪贴板为空或不可用」「失败重试成功」
     * 这类成功/中性文案误判为错误（P0-4）。
     */
    private fun looksLikeError(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return false
        val lower = t.lowercase(Locale.ROOT)
        // 结构化 JSON 契约：{ok:false,...} / {error:{...}} / {isError:true} 一律失败。
        // MCP、JS 桥与 CodegenTools 现在都返回这种信封，不能只靠文本包含判断。
        if (t.startsWith("{")) {
            try {
                val obj = JSONObject(t)
                if (obj.has("ok") && !obj.optBoolean("ok")) return true
                if (obj.optBoolean("isError")) return true
                if (obj.has("error") && obj.opt("error") != JSONObject.NULL) return true
            } catch (_: Exception) {}
        }
        // 结构化失败标记：出现即失败。
        if (ERROR_MARKERS.any { lower.contains(it) }) return true
        // 明确的失败短语：出现在任意位置（例如 "MCP 调用失败：..."）。
        if (FAILURE_PHRASES.any { t.contains(it) }) return true
        // 行首错误前缀；[xxx] / （ 前缀先剥掉，兼容 "[sandbox: ...]" 与 "[pwsh ...]" 形态。
        for (raw in t.lineSequence()) {
            val line = raw.trim().trimStart('[', '（', '(').trim()
            if (ERROR_LINE_PREFIXES.any { line.startsWith(it) }) return true
        }
        // 明确的降级/不可用句式；"已降级为" 表示命令仍执行成功（pwsh 回退），不算失败。
        if (!t.contains("已降级为") && (
            t.contains("不可用（") || t.contains("不可用。") ||
            UNREADABLE_PATTERN.containsMatchIn(lower)
            )) return true
        return false
    }

    private fun finalizeOutcome(o: ToolOutcome): ToolOutcome =
        if (o.isError || !looksLikeError(o.text)) o else o.copy(isError = true)

    /** screenOps 现在返回结构化 JSON；把它解析成 isError，避免错误被当成成功交给模型。 */
    private fun screenOutcome(res: String?): ToolOutcome {
        if (res == null) return ToolOutcome("无障碍服务未连接", true)
        return try {
            val obj = JSONObject(res)
            val structuredError = obj.has("error") || obj.has("code") ||
                (obj.has("ok") && !obj.optBoolean("ok"))
            ToolOutcome(res, structuredError || looksLikeError(res))
        } catch (e: Exception) {
            ToolOutcome(res, looksLikeError(res))
        }
    }

    /** dshctl 子命令解析：只取空白分词，便于与 DshCtl.run 的解析口径保持一致。 */
    private fun dshctlParts(line: String): List<String> =
        line.trim().split(WHITESPACE_PATTERN).filter { it.isNotBlank() }

    /** 会改变全局审批策略或设备权限、必须单独二次确认的 dshctl 子命令。 */
    private fun isHighRiskDshctl(line: String): Boolean {
        val parts = dshctlParts(line)
        val group = parts.getOrNull(1)?.lowercase(Locale.ROOT) ?: return false
        val sub = parts.getOrNull(2)?.lowercase(Locale.ROOT)
        val sub2 = parts.getOrNull(3)?.lowercase(Locale.ROOT)
        return when (group) {
            "perm", "permission", "permissions" -> when (sub) {
                "preset", "policy" -> sub2 != null &&
                    sub2 !in setOf("get", "show", "status", "list", "ls")
                "request", "grant", "ask" -> true
                else -> false
            }
            "wireless", "adb" -> sub in setOf("pair", "enable", "connect", "settings")
            "admin", "deviceadmin" -> sub in setOf("activate", "request", "enable")
            "clipboard" -> true // 读取剪贴板涉及隐私
            // 一等权限键：dshctl <key> request|grant|ask 同样会拉起系统授权页，必须与 perm 形式同门禁。
            "accessibility", "deviceadmin", "storage", "notifications", "camera", "microphone",
            "overlay", "installunknown", "wirelessadb", "wirelesspairing", "developeroptions" ->
                sub in setOf("request", "grant", "ask")
            else -> false
        }
    }

    private fun isDshctlPresetChange(line: String): Boolean {
        val parts = dshctlParts(line)
        return parts.getOrNull(1)?.lowercase(Locale.ROOT) in setOf("perm", "permission", "permissions") &&
            parts.getOrNull(2)?.lowercase(Locale.ROOT) in setOf("preset", "policy") &&
            parts.getOrNull(3)?.let { it.lowercase(Locale.ROOT) !in setOf("get", "show", "status", "list", "ls") } == true
    }

    /**
     * bash 中的 dshctl 直通与 dshctl 工具本体共用这一条门禁，高危子命令再单独确认。
     * DshCtl.run 对高危命令只登记一次性令牌，必须由本方法在审批通过后 confirm(token,true)
     * 才真正执行；拒绝则 confirm(token,false) 取消，绝不空转或静默生效。
     */
    private fun dshctlOutcome(s: Session, tc: ToolCall, args: JSONObject, line: String): ToolOutcome =
        guarded(s, tc, args, "允许执行设备权限命令 dshctl？", policyToolName = "bash") {
            val output = dshCtl.run(line)
                ?: return@guarded ToolOutcome("未知 dshctl 命令；输入 dshctl help", true)
            val marker = try { JSONObject(output) } catch (_: Exception) { null }
            val token = marker?.takeIf { it.optBoolean("pendingConfirmation") }
                ?.optString("token")?.takeIf { it.isNotBlank() }
            if (token == null) return@guarded ToolOutcome(output)
            val riskTc = tc.copy(name = "dshctl", id = UUID.randomUUID().toString())
            val approved = !isHighRiskDshctl(line) || requestApproval(s, riskTc,
                "此 dshctl 子命令会改变全局审批策略或设备权限：$line")
            val result = dshCtl.confirm(token, approved)
                ?: return@guarded ToolOutcome("确认令牌无效或已使用：$token", true)
            ToolOutcome(result, !approved)
        }

    /** 设备能力工具允许的键；只把它们拼进 dshctl，不让模型文本变成任意子命令。 */
    private val deviceCapabilityKeys = setOf(
        "accessibility", "deviceAdmin", "storage", "notifications", "camera",
        "microphone", "overlay", "installUnknown", "wirelessAdb", "developerOptions",
    )

    /**
     * device_capability 的执行入口。status 只读；request 转交 dshctlOutcome，
     * 因此 standard 下先过 bash 门禁，高危权限申请再过一次性令牌确认，绝不静默授权。
     */
    private fun deviceCapabilityOutcome(s: Session, tc: ToolCall, args: JSONObject): ToolOutcome =
        when (args.optString("action").trim().lowercase(Locale.ROOT)) {
            "status" -> ToolOutcome((capabilities?.status()
                ?: JSONObject().put("error", "设备能力 provider 未接入")).toString())
            "request" -> {
                val key = args.optString("key").ifBlank { args.optString("permission") }.trim()
                if (key !in deviceCapabilityKeys) {
                    ToolOutcome("device_capability: 无效权限键 $key（可用：${deviceCapabilityKeys.joinToString(",")}）", true)
                } else {
                    dshctlOutcome(s, tc.copy(name = "dshctl"), args, "dshctl perm request $key")
                }
            }
            else -> ToolOutcome("device_capability: action 必须是 status|request", true)
        }

    /** 相机工具复用 dshctl camera 的真实实现，包括权限状态与实际拍照路径。 */
    private fun deviceCameraOutcome(s: Session, tc: ToolCall, args: JSONObject): ToolOutcome =
        when (args.optString("action").trim().lowercase(Locale.ROOT)) {
            "status", "capture" -> dshctlOutcome(
                s, tc.copy(name = "dshctl"), args,
                "dshctl camera " + args.optString("action").trim().lowercase(Locale.ROOT))
            else -> ToolOutcome("device_camera: action 必须是 status|capture", true)
        }

    // 本引擎的文件工具用 insideAnyWorkspace：对任一已授权根做 canonical 包含判定
    // （p == root || p.startsWith(root + File.separator)），失败 fail-closed；
    // 其它工具仍走 ExtraTools.kt 的单根 insideWorkspace(path, workspacePath())。

    private fun executeTool(s: Session, tc: ToolCall, turn: Int, step: Int): ToolOutcome {
        // 显式按线程设置会话归属，出口清除；取代原全局 currentToolSessionId。
        toolSessionId.set(s.id)
        currentAgentSessionId = s.id // JS 桥在非 agent 线程上的审批归属
        try {
            val args = try { JSONObject(tc.arguments) } catch (e: Exception) { JSONObject() }
            val raw = when (tc.name) {
                "bash" -> {
                    val line = args.optString("command").trim()
                    // dshctl 直通不再绕过 guarded()；高风险子命令在 dshctlOutcome 内二次确认。
                    if (line.startsWith("dshctl", ignoreCase = true)) {
                        dshctlOutcome(s, tc, args, line)
                    } else guarded(s, tc, args, "允许在设备上执行命令？") {
                        val r = shellExec?.invoke(args.optString("command"), args.optString("workdir").ifBlank { null })
                        val text = ((r?.stdout ?: "") + (r?.stderr ?: "")).ifBlank { "[命令无输出，exitCode=${r?.exitCode}]" }
                        ToolOutcome(text, (r?.exitCode ?: 0) != 0)
                    }
                }
                "read" -> readFile(args)
                "write" -> guarded(s, tc, args, "允许写入工作区文件？") { writeFile(args) }
                "edit" -> guarded(s, tc, args, "允许修改工作区文件？") { editFile(args) }
                "glob" -> searchFiles(args, false)
                "grep" -> searchFiles(args, true)
                "web_fetch" -> guarded(s, tc, args, "允许访问外部网络并抓取该 URL？") {
                    fetchUrl(args.optString("url"))
                }
                "web_search" -> webSearch(args)
                "todo_write" -> {
                    sessionTodos[s.id] = args.optJSONArray("todos") ?: JSONArray()
                    ToolOutcome("已更新待办清单：${sessionTodos[s.id]}")
                }
                "skill" -> {
                    val e = skills().firstOrNull { it.name == args.optString("name") }
                    if (e == null) ToolOutcome("未找到技能 ${args.optString("name")}", true)
                    else ToolOutcome(e.content)
                }
                "subagent" -> runSubagent(s, args, turn, step)
                "ask_user_question" -> askQuestion(s, args)
                "apply_patch" -> guarded(s, tc, args, "允许应用补丁到工作区？") { applyPatch(args) }
                "str_replace_editor" -> guarded(s, tc, args, "允许编辑工作区文件？") { strReplaceEditor(args) }
                "exit_plan_mode" -> exitPlanMode(s, args)
                "computer_use" -> screenOutcome(screenOps?.invoke(args.optString("action"), args))
                "job_list" -> ToolOutcome(jobs.list().toString())
                "job_output" -> ToolOutcome(jobs.output(args.optString("job_id"), args.optInt("tail_lines", 200)))
                "job_kill" -> {
                    val ok = jobs.kill(args.optString("job_id"))
                    ToolOutcome(if (ok) "已终止任务" else "任务不存在或无法终止", !ok)
                }
                "terminal_open" -> guarded(s, tc, args, "允许打开持久 shell 会话？", policyToolName = "bash") {
                    val id = persistentShell.open(args.optString("label"))
                    val first = args.optString("command")
                    val output = if (first.isBlank()) "" else persistentShell.send(id, first)
                    ToolOutcome(buildString {
                        append("已打开持久 shell 会话：$id（cwd/变量在 send 之间保留；无交互式 stdin，不支持信号）")
                        if (output.isNotBlank()) append("\n首条命令输出：\n").append(output)
                    })
                }
                "terminal_send" -> guarded(s, tc, args, "允许向持久 shell 发送命令？", policyToolName = "bash") {
                    val id = args.optString("session_id").ifBlank { args.optString("job_id") }
                    ToolOutcome(persistentShell.send(id, args.optString("command")))
                }
                "terminal_close" -> {
                    val id = args.optString("session_id").ifBlank { args.optString("job_id") }
                    val closedShell = persistentShell.close(id)
                    // 兼容旧调用：label 指向后台任务时仍可关闭。
                    val killedJob = if (closedShell) false else jobs.kill(id)
                    val ok = closedShell || killedJob
                    ToolOutcome(if (ok) "已关闭会话/任务 $id" else "会话或任务不存在：$id", !ok)
                }
                "terminal_list" -> ToolOutcome(persistentShell.list().toString())
                // dshctl 工具本体与 bash 直通走同一门禁。
                "dshctl" -> dshctlOutcome(s, tc, args, args.optString("command"))
                // 权威审批口径：让模型能自证，而不是从 Worker 的 never 文案反推全局策略。
                "approval_status" -> ToolOutcome(approvalPolicy.policyView().toString())
                // 设备能力工具：请求/拍摄均复用 dshctlOutcome 的审批 + 一次性确认令牌，
                // 不另开免审批的直连通道。
                "device_capability" -> deviceCapabilityOutcome(s, tc, args)
                "device_camera" -> deviceCameraOutcome(s, tc, args)
                "device_screen" -> screenOutcome(
                    screenOps?.invoke(args.optString("action"), args)
                        ?: "无障碍服务未连接；先用 device_capability(status) 检查 accessibility"
                )
                // 三个 MCP resource 工具是精确名，必须先于 mcp_ 前缀路由被匹配。
                "list_mcp_resources", "list_mcp_resource_templates", "read_mcp_resource" ->
                    ToolOutcome(mcpResources.handle(tc.name, args))
                // 代码执行等价于 shell + 文件写入 + 联网，统一纳入审批门禁。
                "run_code" -> guarded(s, tc, args, "允许在设备上执行生成的代码？", policyToolName = "bash") {
                    ToolOutcome(codegen.execute(args))
                }
                "image_info" -> ToolOutcome(mediaTools.imageInfo(args.optString("source")).toString())
                "image_transform" -> {
                    val op = args.optString("op")
                    if (op.equals("compress", ignoreCase = true)) {
                        ToolOutcome("image_transform: compress 在此 Android 构建未实现；请使用 resize 调整尺寸", true)
                    } else {
                        val r = mediaTools.imageTransform(
                            args.optString("source"), op,
                            args.optJSONObject("params") ?: JSONObject())
                        if (r == null) ToolOutcome("图片处理失败", true)
                        else ToolOutcome("已生成图片：${r.path}（${r.width}x${r.height}）")
                    }
                }
                "document_text" -> ToolOutcome(mediaTools.documentText(args.optString("path")))
                "feedback" -> {
                    // 会话归属由宿主注入，模型传入的 sessionId 一律忽略（P1-13）。
                    val scoped = JSONObject(args.toString()).put("sessionId", s.id)
                    when (scoped.optString("action")) {
                        "add" -> ToolOutcome("已记录反馈：${feedbackStore.add(
                            scoped.optString("sessionId"), scoped.optString("kind", "like"),
                            scoped.optString("value"), scoped.optString("ref").ifBlank { null })}")
                        "list" -> ToolOutcome(feedbackStore.list(scoped.optString("sessionId")).toString())
                        "remove" -> ToolOutcome(if (feedbackStore.remove(scoped.optString("id"))) "已删除" else "未找到")
                        else -> ToolOutcome("未知反馈操作", true)
                    }
                }
                // 旧调用兼容别名：不再暴露 schema，且目标会话强制为当前会话。
                "schedule_add" -> {
                    val delay = args.optLong("delayMs", 1_000L).coerceAtLeast(1_000L)
                    val id = scheduleStore.add(s.id, System.currentTimeMillis() + delay, args.optString("prompt"))
                    ToolOutcome("已创建定时跟进：$id")
                }
                else -> when (tc.name) {
                    in goalScheduleToolNames -> {
                        val explicit = args.optString("sessionId")
                        if (explicit.isNotBlank() && explicit != s.id) {
                            ToolOutcome("错误：跨会话访问被拒绝（目标 $explicit 不属于当前会话 ${s.id}）", true)
                        } else {
                            ToolOutcome(goalScheduleTools.handle(tc.name, args))
                        }
                    }
                    // sessionQueryTools 直接读 stateFile；先等合并写追平，避免读到旧快照。
                    in sessionQueryToolNames -> {
                        flushState()
                        ToolOutcome(sessionQueryTools.handle(tc.name, args))
                    }
                    in workflowToolNames -> {
                        val text = workflowTools.handle(tc.name, args)
                        ToolOutcome(text, text.contains("不可用（Android 设备宿主）"))
                    }
                    in subagentToolNames -> ToolOutcome(subagentControl.handle(tc.name, args))
                    in extraToolNames -> {
                        // pwsh 是 /system/bin/sh 的别名，permission_preset 会改全局策略：都过门禁。
                        when (tc.name) {
                            "pwsh" -> guarded(s, tc, args, "允许执行设备命令？", policyToolName = "bash") {
                                val r = extraTools.execute(tc.name, args)
                                ToolOutcome(r.text, r.isError)
                            }
                            "permission_preset" -> guarded(s, tc, args, "允许切换权限预设？", policyToolName = "bash") {
                                val change = args.optString("action").lowercase(Locale.ROOT) == "set"
                                if (change && !requestApproval(s, tc, "权限预设切换会改变沙箱/审批口径：$args")) {
                                    ToolOutcome("用户拒绝了权限预设切换", true)
                                } else {
                                    val r = extraTools.execute(tc.name, args)
                                    ToolOutcome(r.text, r.isError)
                                }
                            }
                            else -> {
                                val r = extraTools.execute(tc.name, args)
                                ToolOutcome(r.text, r.isError)
                            }
                        }
                    }
                    in mcpToolNames() -> ToolOutcome(mcpBridge.callTool(
                        args.optString("server"), args.optString("tool").ifBlank { tc.name.removePrefix("mcp_") },
                        args.optJSONObject("arguments") ?: JSONObject()))
                    in PLUGIN_TOOLS -> ToolOutcome(pluginManager.handle(tc.name, args))
                    else -> ToolOutcome("未知工具 ${tc.name}", true)
                }
            }
            // 统一收口 isError：不对成功文案做单一关键词猜测。
            return finalizeOutcome(raw)
        } finally {
            toolSessionId.remove()
        }
    }

    private fun resolvePath(raw: String?): java.io.File {
        val base = java.io.File(workspacePath()).canonicalFile
        val text = raw?.trim().orEmpty()
        // 与设备桥/Worker 同一口径：VFS 工作区别名（/dsh/workspace、/dsh/<name>）
        // 先归一成工作区相对路径，否则经典宿主工具会把 /dsh/... 当成不存在的设备绝对路径。
        val mapped = DeviceWorkspacePaths.workspaceRelative(text) ?: text
        if (mapped.contains('\u0000')) return base
        val f = if (mapped.isEmpty()) base
        else if (mapped.startsWith("/")) java.io.File(mapped).canonicalFile
        else java.io.File(base, mapped).canonicalFile
        return f
    }

    private fun readFile(args: JSONObject): ToolOutcome {
        val f = resolvePath(args.optString("file_path"))
        if (!insideAnyWorkspace(f.path)) return ToolOutcome("路径超出工作区", true)
        if (!f.exists()) return ToolOutcome("文件不存在：$f", true)
        if (f.isDirectory) return ToolOutcome(f.listFiles()?.joinToString("\n") { it.name } ?: "")
        val lines = f.readLines()
        val offset = args.optInt("offset", 0).coerceAtLeast(0)
        val limit = args.optInt("limit", 400).coerceAtMost(2000)
        return ToolOutcome(lines.drop(offset).take(limit).joinToString("\n"))
    }

    private fun writeFile(args: JSONObject): ToolOutcome {
        val f = resolvePath(args.optString("file_path"))
        if (!insideAnyWorkspace(f.path)) return ToolOutcome("路径超出工作区", true)
        return try {
            f.parentFile?.mkdirs()
            f.writeText(args.optString("content"))
            ToolOutcome("已写入 $f")
        } catch (e: Exception) {
            ToolOutcome("写入失败：${e.message}", true)
        }
    }

    private fun editFile(args: JSONObject): ToolOutcome {
        val f = resolvePath(args.optString("file_path"))
        if (!insideAnyWorkspace(f.path)) return ToolOutcome("路径超出工作区", true)
        if (!f.isFile) return ToolOutcome("文件不存在：$f", true)
        val old = args.optString("old_string")
        val new = args.optString("new_string")
        if (old.isEmpty()) return ToolOutcome("old_string 不能为空", true)
        val text = f.readText()
        val updated = if (args.optBoolean("replace_all")) text.replace(old, new) else text.replaceFirst(old, new)
        if (updated == text) return ToolOutcome("未找到目标文本", true)
        f.writeText(updated)
        return ToolOutcome("已修改 $f")
    }

    /** 简化版 unified diff：支持单个文件的 Add/Update 与逐行 +/- 操作。 */
    private fun applyPatch(args: JSONObject): ToolOutcome {
        val input = args.optString("input")
        var path = ""
        val ops = mutableListOf<Pair<Char, String>>()
        var active = false
        for (line in input.lines()) {
            when {
                line.startsWith("*** Update File:") || line.startsWith("*** Add File:") -> {
                    path = line.substringAfter(':').trim(); active = true
                }
                line.startsWith("*** End Patch") -> active = false
                active && line.length > 1 && (line[0] == '+' || line[0] == '-') &&
                    !line.startsWith("+++") && !line.startsWith("---") ->
                    ops.add(line[0] to line.drop(1))
            }
        }
        if (path.isBlank()) return ToolOutcome("补丁缺少文件路径", true)
        val f = resolvePath(path)
        if (!insideAnyWorkspace(f.path)) return ToolOutcome("路径超出工作区", true)
        val lines = (if (f.isFile) f.readLines() else emptyList()).toMutableList()
        var idx = 0
        for ((op, text) in ops) {
            if (op == '-') {
                val found = lines.indexOf(text)
                if (found >= 0) { lines.removeAt(found); idx = found.coerceAtMost(lines.size) }
            } else {
                lines.add(idx.coerceAtMost(lines.size), text)
                idx++
            }
        }
        f.parentFile?.mkdirs()
        f.writeText(lines.joinToString("\n"))
        return ToolOutcome("已应用补丁：$f")
    }

    private fun strReplaceEditor(args: JSONObject): ToolOutcome {
        val f = resolvePath(args.optString("file_path"))
        if (!insideAnyWorkspace(f.path)) return ToolOutcome("路径超出工作区", true)
        return when (args.optString("command")) {
            "view" -> {
                if (!f.isFile) ToolOutcome("文件不存在：$f", true)
                else ToolOutcome(f.readLines().mapIndexed { i, l -> "${i + 1}: $l" }.joinToString("\n"))
            }
            "create" -> {
                f.parentFile?.mkdirs()
                f.writeText(args.optString("file_text"))
                ToolOutcome("已创建 $f")
            }
            "str_replace" -> {
                if (!f.isFile) return ToolOutcome("文件不存在：$f", true)
                val old = args.optString("old_str")
                if (old.isBlank()) return ToolOutcome("old_str 不能为空", true)
                val text = f.readText()
                val updated = text.replaceFirst(old, args.optString("new_str"))
                if (updated == text) ToolOutcome("未找到目标文本", true)
                else { f.writeText(updated); ToolOutcome("已替换：$f") }
            }
            "insert" -> {
                if (!f.isFile) return ToolOutcome("文件不存在：$f", true)
                val lines = f.readLines().toMutableList()
                val at = (args.optInt("insert_line", lines.size) - 1).coerceIn(-1, lines.size - 1)
                lines.add(at + 1, args.optString("new_str"))
                f.writeText(lines.joinToString("\n"))
                ToolOutcome("已插入：$f")
            }
            else -> ToolOutcome("未知命令：${args.optString("command")}", true)
        }
    }

    private fun exitPlanMode(s: Session, args: JSONObject): ToolOutcome {
        val plan = args.optString("plan")
        val question = JSONObject()
            .put("id", "plan-approve")
            .put("question", "是否批准以下执行计划？")
            .put("header", "计划")
            .put("detail", plan.take(2000))
            .put("options", JSONArray()
                .put(JSONObject().put("label", "批准").put("description", "按计划继续执行"))
                .put(JSONObject().put("label", "拒绝").put("description", "不执行该计划")))
            .put("intent", JSONObject().put("kind", "plan-review").put("approve", "批准"))
        val answer = askQuestion(s, JSONObject().put("questions", JSONArray().put(question)))
        return if (answer.text.contains("批准") && !answer.text.contains("拒绝")) ToolOutcome("计划已批准")
        else ToolOutcome("计划未获批准", true)
    }

    private fun searchFiles(args: JSONObject, grep: Boolean): ToolOutcome {
        // 单次工具调用内工作区不会变化；只取一次全部已授权根的 canonical 快照，
        // 避免 walkTopDown 的每个文件都重新读偏好（最多 4000 次）。
        val rootsCanonical = authorizedRootCanonicals()
        val f = resolvePath(args.optString("path").ifBlank { null })
        // glob/grep 曾完全没有工作区校验，可遍历/读取任意绝对路径；这里与 read/write 统一判定。
        if (!insideAnyCanonical(f.path, rootsCanonical)) return ToolOutcome("路径超出工作区", true)
        if (!f.isDirectory) return ToolOutcome("目录不存在：$f", true)
        val needle = args.optString("pattern")
        val regex = if (!grep) Regex(needle.replace(".", "\\.").replace("**/", ".*").replace("*", "[^/]*")) else Regex(Regex.escape(needle), RegexOption.IGNORE_CASE)
        val out = StringBuilder()
        var count = 0
        f.walkTopDown().take(4000).forEach { file ->
            if (count >= 200 || !file.isFile ||
                !insideAnyCanonical(file.path, rootsCanonical)) return@forEach
            if (!grep && !regex.matches(file.absolutePath)) return@forEach
            if (grep) {
                file.forEachLine { line ->
                    if (count < 200 && regex.containsMatchIn(line)) {
                        out.append("${file.absolutePath}: $line\n")
                        count++
                    }
                }
            } else {
                out.append(file.absolutePath).append('\n')
                count++
            }
        }
        return ToolOutcome(out.toString().ifBlank { "无匹配" })
    }

    private fun fetchUrl(url: String): ToolOutcome {
        // 完全权限不再施加 URL scheme 白名单；其余模式保持严格。
        if (!approvalPolicy.isFullAccess() && !url.startsWith("http://") && !url.startsWith("https://")) {
            return ToolOutcome("仅支持 http(s) URL", true)
        }
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().take(12_000) }
            conn.disconnect()
            ToolOutcome(text)
        } catch (e: Exception) {
            ToolOutcome("抓取失败：${e.message}", true)
        }
    }

    private fun webSearch(args: JSONObject): ToolOutcome {
        val queries = args.optJSONArray("queries") ?: JSONArray()
        if (queries.length() == 0) return ToolOutcome("web_search: 缺少 queries", true)
        val out = StringBuilder()
        var failed = 0
        // 限制 query 数量，避免 agent 线程被 N×20s 的同步抓取挂住（P0-5）。
        for (i in 0 until minOf(queries.length(), 5)) {
            val q = queries.optString(i)
            if (q.isBlank()) continue
            val url = "https://api.duckduckgo.com/?q=${java.net.URLEncoder.encode(q, "UTF-8")}&format=json&no_html=1"
            val r = fetchUrl(url)
            if (r.isError) {
                out.append("## $q\n抓取失败：${r.text}\n")
                failed++
                continue
            }
            val j = try {
                JSONObject(r.text)
            } catch (e: Exception) {
                out.append("## $q\n错误：搜索结果解析失败：${e.message}\n")
                failed++
                continue
            }
            val abstract = j.optString("AbstractText")
            if (abstract.isBlank()) {
                out.append("## $q\n未找到匹配的搜索结果\n")
                failed++
            } else {
                out.append("## $q\n").append(abstract).append('\n')
            }
        }
        return ToolOutcome(out.toString().ifBlank { "搜索无结果" }, failed > 0)
    }

    private fun requestApproval(s: Session, tc: ToolCall, reason: String): Boolean {
        val approvalId = UUID.randomUUID().toString()
        val rpcId = UUID.randomUUID().toString()
        val latch = CountDownLatch(1)
        val outcome = AtomicReference("cancelled")
        appendEvent(s, "approval/asked", JSONObject()
            .put("id", approvalId).put("toolName", tc.name).put("callId", tc.id).put("reason", reason))
        awaitClientResponse(rpcId) { result ->
            val o = if (result.optBoolean("ok"))
                result.optJSONObject("value")?.optString("outcome") ?: "rejected"
            else "cancelled"
            outcome.set(o)
            appendEvent(s, "approval/decided", JSONObject().put("id", approvalId).put("outcome", o))
            emitMux(frame("approval/resolved", JSONObject()
                .put("sessionId", s.id).put("approvalId", approvalId).put("outcome", o)))
            latch.countDown()
        }
        emitMux(frame("approval/requested", JSONObject()
            .put("sessionId", s.id).put("approvalId", approvalId)
            .put("toolName", tc.name).put("callId", tc.id).put("reason", reason), rpcId))
        registerWaiter(s.id, rpcId, latch)
        try {
            // session.cancel 会 countDown 该 latch，避免占住工具线程 5 分钟。
            latch.await(5, TimeUnit.MINUTES)
        } finally {
            unregisterWaiter(s.id, rpcId, latch)
            pendingRespondents.remove(rpcId)
        }
        return outcome.get() == "allowed-once"
    }

    private fun askQuestion(s: Session, args: JSONObject): ToolOutcome {
        val questions = args.optJSONArray("questions") ?: JSONArray()
        val rpcId = UUID.randomUUID().toString()
        val latch = CountDownLatch(1)
        val answer = AtomicReference<JSONObject?>(null)
        awaitClientResponse(rpcId) { result ->
            if (result.optBoolean("ok")) answer.set(result.optJSONObject("value")?.optJSONObject("answer"))
            emitMux(frame("question/resolved", JSONObject()
                .put("sessionId", s.id).put("questionRpcId", rpcId)
                .put("outcome", if (result.optBoolean("ok")) "answered" else "cancelled")))
            latch.countDown()
        }
        emitMux(frame("question/requested", JSONObject()
            .put("sessionId", s.id).put("questions", questions), rpcId))
        registerWaiter(s.id, rpcId, latch)
        try {
            // session.cancel 唤醒：避免无回答时占用工具线程 5 分钟。
            latch.await(5, TimeUnit.MINUTES)
        } finally {
            unregisterWaiter(s.id, rpcId, latch)
            pendingRespondents.remove(rpcId)
        }
        val a = answer.get()
        return if (a == null) ToolOutcome("用户未回答", true) else ToolOutcome(a.toString())
    }

    /** 技能：从工作区 .dsh/skills 与 .agents/skills 读取 SKILL.md（YAML frontmatter）。 */
    private fun skills(): List<SkillEntry> {
        val out = mutableListOf<SkillEntry>()
        val base = java.io.File(workspacePath())
        listOf(".dsh/skills", ".agents/skills").forEach { rel ->
            val root = java.io.File(base, rel)
            root.listFiles()?.forEach { dir ->
                val file = if (dir.isDirectory) java.io.File(dir, "SKILL.md") else if (dir.name.endsWith(".md")) dir else null
                if (file?.isFile != true) return@forEach
                val text = try { file.readText() } catch (e: Exception) { return@forEach }
                val body = if (text.startsWith("---")) text.substringAfter("---").substringAfter("---").trim() else text.trim()
                val fm = if (text.startsWith("---")) text.substringAfter("---").substringBefore("---") else ""
                val name = Regex("""(?m)^name:\s*(.+)$""").find(fm)?.groupValues?.get(1)?.trim()
                    ?: dir.nameWithoutExtension
                val desc = Regex("""(?m)^description:\s*(.+)$""").find(fm)?.groupValues?.get(1)?.trim() ?: ""
                out.add(SkillEntry(name, desc,
                    "<skill_content name=\"$name\">\n<skill_instructions>\n$body\n</skill_instructions>\n</skill_content>"))
            }
        }
        return out
    }

    private fun runSubagent(parent: Session, args: JSONObject, turn: Int, step: Int): ToolOutcome {
        val id = UUID.randomUUID().toString()
        val child = Session(id, System.currentTimeMillis(), cwd = parent.cwd, agentPreset = parent.agentPreset, parentId = parent.id)
        synchronized(sessions) { sessions[id] = child }
        flushState()
        emitHost(frame("host/session-added", JSONObject()
            .put("sessionId", id).put("blank", false)
            .put("parentSessionId", parent.id).put("origin", "subagent")))
        appendEvent(parent, "subagent/catalog", JSONObject()
            .put("version", 3).put("childId", id).put("childCreatedAt", child.updatedAt)
            .put("mode", "one-shot").put("name", args.optString("description")))
        appendEvent(child, "subagent/descriptor", JSONObject()
            .put("version", 3).put("mode", "one-shot").put("provider", "in-process"))
        val task = args.optString("prompt")
        appendEvent(child, "user/message", JSONObject()
            .put("id", UUID.randomUUID().toString()).put("role", "user")
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", task)))
            .put("source", JSONObject().put("kind", "user")), "append")
        val reply = callLlm(child, null)
        appendEvent(child, "assistant/message", JSONObject()
            .put("turn", 1).put("step", 0)
            .put("message", JSONObject()
                .put("id", UUID.randomUUID().toString()).put("role", "assistant")
                .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", reply.text)))
                .put("source", JSONObject().put("kind", "model").put("provider", "deepseek-official").put("model", llmConfig().model))), "append")
        appendEvent(parent, "user/message", JSONObject()
            .put("id", UUID.randomUUID().toString()).put("role", "user")
            .put("content", JSONArray().put(JSONObject().put("type", "text")
                .put("text", "子代理已完成：\n${reply.text}")))
            .put("source", JSONObject().put("kind", "subagent-settled")
                .put("senderSessionId", id).put("summary", reply.text)), "append")
        appendEvent(parent, "subagent/end", JSONObject()
            .put("childId", id).put("stopReason", "completed"))
        return ToolOutcome("子代理结果：${reply.text}")
    }

    private fun blockText(blocks: JSONArray?): String {
        if (blocks == null) return ""
        val sb = StringBuilder()
        for (i in 0 until blocks.length()) {
            val b = blocks.optJSONObject(i) ?: continue
            when (b.optString("type")) {
                "text" -> sb.append(b.optString("text"))
                "tool-result" -> sb.append(blockText(b.optJSONArray("content")))
            }
        }
        return sb.toString()
    }

    /**
     * 在新建的 user 事件上持久化本轮的 latest_reminder 内容。
     * 只在开关开启时写入；已落盘的历史值不再改写，回传时保持原样。
     */
    private fun attachLatestReminder(data: JSONObject) {
        if (LatestReminderPrefs.isEnabled(context)) {
            data.put("latestReminder", LatestReminderPrefs.content(context))
        }
    }

    /** 从会话日志重建模型消息；模型可见内容始终来自已持久化的事件。 */
    private fun buildMessages(s: Session): JSONArray {
        val messages = JSONArray()
        val system = StringBuilder(MOBILE_AGENT_PROMPT)
        // 选中的 preset 真实影响模型输入：standard 的 persona 为空，行为逐字不变。
        val profile = presetProfile(effectivePreset(s))
        if (profile.persona.isNotBlank()) {
            system.append("\n\n== AGENT PRESET ==\n").append(profile.persona)
                .append('\n').append(profile.toolNote)
        }
        if (!s.summary.isNullOrBlank()) system.append("\n\n<compaction_summary>\n").append(s.summary).append("\n</compaction_summary>")
        val catalog = skills()
        if (catalog.isNotEmpty()) {
            system.append("\n\n<available_skills>\n")
            catalog.forEach { system.append("<skill><name>").append(it.name).append("</name><description>")
                .append(it.description).append("</description></skill>\n") }
            system.append("</available_skills>")
        }
        messages.put(JSONObject().put("role", "system").put("content", system.toString()))
        synchronized(sessions) {
            s.events.forEach { e ->
                val data = e.optJSONObject("data") ?: return@forEach
                when (e.optString("type")) {
                    "user/message" -> {
                        // 历史轮次的元信息取自事件本身，保持逐字不变；只在 user 消息前插入，
                        // 绝不插到 assistant(tool_calls) 与 tool(结果) 之间。
                        val reminder = data.optString("latestReminder")
                        if (reminder.isNotBlank()) messages.put(JSONObject()
                            .put("role", "latest_reminder").put("content", reminder))
                        messages.put(JSONObject()
                            .put("role", "user").put("content", blockText(data.optJSONArray("content"))))
                    }
                    "assistant/message" -> {
                        val msg = data.optJSONObject("message") ?: return@forEach
                        val m = JSONObject().put("role", "assistant")
                            .put("content", blockText(msg.optJSONArray("content")))
                        val calls = JSONArray()
                        msg.optJSONArray("content")?.let { blocks ->
                            for (i in 0 until blocks.length()) {
                                val b = blocks.optJSONObject(i) ?: continue
                                if (b.optString("type") == "tool-call") calls.put(JSONObject()
                                    .put("id", b.optString("id")).put("type", "function")
                                    .put("function", JSONObject()
                                        .put("name", b.optString("name"))
                                        .put("arguments", b.optString("arguments"))))
                            }
                        }
                        if (calls.length() > 0) m.put("tool_calls", calls)
                        messages.put(m)
                    }
                    "tool/result" -> {
                        val msg = data.optJSONObject("message") ?: return@forEach
                        messages.put(JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", msg.optJSONObject("source")?.optString("callId") ?: "")
                            .put("content", blockText(msg.optJSONArray("content"))))
                    }
                }
            }
        }
        return messages
    }

    @Synchronized
    private fun sessionCancel(payload: JSONObject): JSONObject {
        val id = payload.optString("sessionId")
        val s = sessions[id]
        if (s != null) {
            s.running = false
            flushState()
            // 真正中断在途的 HTTP 流，而不是只翻转 UI 标志位。
            activeRequests.remove(id)?.disconnect()
            // 唤醒该会话所有审批/提问 latch，让被阻塞的工具线程立刻返回（P0-5）。
            wakeSessionWaiters(id)
            emitHost(frame("host/session-status", JSONObject().put("sessionId", id).put("running", false)))
        }
        return JSONObject().put("accepted", true)
    }

    private fun event(type: String, data: JSONObject, seq: Int, surfaceOp: String? = null): JSONObject {
        val e = JSONObject()
            .put("type", type)
            .put("seq", seq)
            .put("time", System.currentTimeMillis())
            .put("data", data)
        if (surfaceOp != null) e.put("surfaceOp", surfaceOp)
        return e
    }

    // ---- 目录 ----

    private fun listDirectory(payload: JSONObject): JSONObject {
        val home = workspacePath()
        var path = payload.optString("path").ifBlank { home }
        if (path == "null") path = home
        if (!java.io.File(path).isDirectory && DirectoryPicker.selectedTreeUris().isEmpty()) path = home
        val crumbs = JSONArray()
        crumbs.put(JSONObject().put("name", java.io.File(home).name.ifBlank { "工作区" }).put("path", home).put("hidden", false))
        val entries = JSONArray()
        DirectoryPicker.list(path).forEach { f ->
            entries.put(JSONObject().put("name", f.name).put("path", f.path).put("hidden", f.name.startsWith(".")))
        }
        return JSONObject().put("path", path).put("home", home)
            .put("crumbs", crumbs).put("entries", entries).put("truncated", false)
    }

    private fun createDirectory(payload: JSONObject): JSONObject {
        val parent = payload.optString("path").ifBlank { workspacePath() }.let { if (it == "null") workspacePath() else it }
        val name = payload.optString("name")
        val dir = java.io.File(parent, name)
        if (!dir.exists()) dir.mkdirs()
        return JSONObject().put("path", dir.absolutePath)
    }

    // ---- LLM ----

    /** 流式请求 OpenAI 兼容端点；同时累积文本与 function-call 片段。 */
    private fun callLlm(session: Session, tools: JSONArray?, overridePrompt: String? = null): LlmReply {
        val cfg = llmConfig()
        if (cfg.apiKey.isBlank()) return LlmReply(
            "[设备端提示] 尚未配置 API Key。请在「设置 → 模型」中填写 DeepSeek 凭据（DEEPSEEK_API_KEY）后重试。",
            emptyList(),
        )
        val messages = if (overridePrompt != null) {
            JSONArray()
                .put(JSONObject().put("role", "system").put("content", "You are a concise summarizer. Output plain text only."))
                .put(JSONObject().put("role", "user").put("content", overridePrompt))
        } else buildMessages(session)
        val body = JSONObject()
            .put("model", cfg.model)
            .put("messages", messages)
            .put("stream", true)
        if (tools != null) body.put("tools", tools)
        val conn = URL("${cfg.baseURL}/chat/completions").openConnection() as HttpURLConnection
        activeRequests[session.id] = conn
        try {
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "text/event-stream")
            conn.setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            conn.doOutput = true
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            // HttpURLConnection surfaces HTTP error responses (401/429/5xx) as
            // FileNotFoundException on getInputStream() — the agent turn then died
            // with a bare URL and no diagnostic. Check the status first and surface
            // a short error-body summary instead (never echoes the API key).
            val status = conn.responseCode
            if (status >= 400) {
                val detail = conn.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?.replace(Regex("\"(?:api[_-]?key|authorization)\"\\s*:\\s*\"[^\"]*\"", RegexOption.IGNORE_CASE), "\"$1\":\"<redacted>\"")
                    ?.take(400)
                val summary = if (detail.isNullOrBlank()) "" else ": $detail"
                // 名单化诊断：便于定位是哪个工具的 schema 被 provider 拒收（只记录名字/形状，不含参数）。
                if (tools != null) {
                    val names = (0 until tools.length()).map { i ->
                        val item = tools.opt(i)
                        (item as? JSONObject)?.optJSONObject("function")?.optString("name")
                            ?.takeIf { it.isNotBlank() } ?: "MALFORMED@$i(${item?.javaClass?.simpleName})"
                    }
                    Log.w(TAG, "LLM HTTP $status tools(${tools.length()}): ${names.joinToString(",")}")
                }
                throw java.io.IOException("LLM HTTP $status$summary")
            }
            val text = StringBuilder()
            val calls = LinkedHashMap<Int, Triple<StringBuilder, StringBuilder, StringBuilder>>()
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    if (!l.startsWith("data:")) continue
                    val data = l.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    try {
                        val j = JSONObject(data)
                        val delta = j.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("delta") ?: continue
                        val chunk = delta.optString("content")
                        if (!chunk.isNullOrBlank()) text.append(chunk)
                        val fragments = delta.optJSONArray("tool_calls") ?: continue
                        for (i in 0 until fragments.length()) {
                            val f = fragments.optJSONObject(i) ?: continue
                            val idx = f.optInt("index", 0)
                            val acc = calls.getOrPut(idx) {
                                Triple(StringBuilder(), StringBuilder(), StringBuilder())
                            }
                            f.optString("id").takeIf { it.isNotBlank() }?.let { acc.first.append(it) }
                            val fn = f.optJSONObject("function") ?: continue
                            fn.optString("name").takeIf { it.isNotBlank() }?.let { acc.second.append(it) }
                            fn.optString("arguments").takeIf { it.isNotBlank() }?.let { acc.third.append(it) }
                        }
                    } catch (_: Exception) {}
                }
            }
            val toolCalls = calls.values.map { acc ->
                ToolCall(
                    acc.first.toString().ifBlank { UUID.randomUUID().toString() },
                    acc.second.toString(),
                    acc.third.toString().ifBlank { "{}" },
                )
            }.filter { it.name.isNotBlank() }
            return LlmReply(text.toString().ifBlank { "[模型未返回内容]" }, toolCalls)
        } finally {
            activeRequests.remove(session.id)
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "DshHostEngine"
        private const val MAX_AGENT_STEPS = 8
        private const val COMPACT_AFTER_EVENTS = 80

        // looksLikeError 在每个工具结果上都会调用；这些都是进程内不变的判定词表。
        // 仅从函数体搬到 companion，元素与顺序逐字不变，判定语义不变。
        private val ERROR_MARKERS = listOf(
            "accepted:false", "\"accepted\":false", "ok:false", "\"ok\":false",
            "plugin-not-running", "invalid_code", "sandbox: file access denied",
            "未伪造成功", "【android 不可用】", "不可用（android 设备宿主）",
        )
        private val FAILURE_PHRASES = listOf(
            "错误：", "错误:", "失败：", "失败:", "抓取失败", "请求失败", "执行失败", "调用失败",
        )
        private val ERROR_LINE_PREFIXES = listOf(
            "不可用", "缺少", "未找到", "未配置", "未就绪", "失败", "代码为空", "未知工具", "未知命令",
            "用户拒绝", "拒绝执行", "路径超出工作区", "搜索无结果",
        )
        private val UNREADABLE_PATTERN =
            Regex("""(当前|运行时|服务|后端|宿主|环境|插件市场|cordis|provider|android)[^。；\n]{0,20}不可用""")
        private val WHITESPACE_PATTERN = Regex("\\s+")

        private val READ_TOOLS = setOf("read", "glob", "grep", "job_output")
        private val EDIT_TOOLS = setOf("write", "edit", "apply_patch", "str_replace_editor")
        private val WEB_TOOLS = setOf("web_fetch", "web_search")
        private val PLUGIN_TOOLS = setOf(
            "plugin_inventory", "plugin_toggle", "skill_list", "skill_read",
            "skill", "plugin_manager", "plugin_market", "cordis_inspect",
        )

        /** 移动端 agent 口径：去掉桌面工具语义，提示用户在 Android 设备上运行。 */
        const val MOBILE_AGENT_PROMPT = AgentGuidance.SYSTEM_PROMPT

        // agentPreset.read 返回的是经典 host 的真实生效配置，不是上游 bundle 原文的副本。
        private const val STANDARD_PRESET_DOCUMENT = """# Classic host effective agent preset configuration
id: standard
name: 标准模式
trust: system
source: DshHostEngine.kt (on-device classic host)
persona_prefix: ""                 # 无覆盖：system prompt 原样使用 MOBILE_AGENT_PROMPT
tools:
  set: classic-host built-in + workspace + plugin/skill + MCP
  hidden: []
runtime:
  system_prompt: MOBILE_AGENT_PROMPT
  shell: bash (one-shot) + terminal_* persistent non-interactive shell
  storage: per-session preset + host default (dsh_android preferences)
note: |-
  This describes the effective configuration of the classic Kotlin host.
  It is not a verbatim copy of the upstream dsh-web-app presets/standard.patch.yml.
"""

        private const val PTC_PRESET_DOCUMENT = """# Classic host effective agent preset configuration
id: ptc
name: PTC 模式
aliases: [code]                    # 旧 golden/UI id，select/read 仍接受
trust: system
source: DshHostEngine.kt (on-device classic host)
persona_prefix: |-
  You are operating in the PTC (Code Mode) preset. Prefer the on-device
  run_code tool and the __dsh bridges for multi-step logic; commands execute
  inside the device sandbox. There is no Node PTC runtime on this device.
tools:
  emphasis: [run_code, __dsh.web, __dsh.shell, __dsh.fs]
  hidden: []
runtime:
  system_prompt: MOBILE_AGENT_PROMPT + persona_prefix
  code_execution: native JS runtime only (no Node PTC process on device)
note: |-
  PTC id is aligned with the upstream registry; the legacy id "code" remains
  a compatibility alias in select/read.
"""

        private const val MINIMAL_PRESET_DOCUMENT = """# Classic host effective agent preset configuration
id: minimal
name: 极简模式
trust: system
source: DshHostEngine.kt (on-device classic host)
persona_prefix: |-
  You are operating in the minimal preset. Keep answers short and do only
  the directly requested work.
tools:
  hidden: [subagent, job_list, job_output, job_kill]
runtime:
  system_prompt: MOBILE_AGENT_PROMPT + persona_prefix
  tool_filter: hidden tools are removed by toolSchemas() for this preset
note: |-
  Upstream minimal does not mount Office/jobs; this classic host applies the
  equivalent reduction by hiding background-job and subagent tools only.
"""

        private const val CORDIS_PRESET_DOCUMENT = """# Classic host effective agent preset configuration
id: cordis
name: 创造模式
trust: system
source: DshHostEngine.kt (on-device classic host)
persona_prefix: |-
  You are a coding agent powered by the on-device model. You help the user
  customize DeepSeek Harness itself: inspect installed plugins and skills,
  edit workspace files and describe preset/plugin drafts. Full bundle-patch
  authoring lives in the WebView preview host, not in this classic host.
tools:
  emphasis: [plugin_inventory, plugin_toggle, skill_list, skill_read, skill,
             plugin_manager, plugin_market, cordis_inspect]
  hidden: []
runtime:
  system_prompt: MOBILE_AGENT_PROMPT + persona_prefix
  preset_authoring: settings UI (agentPreset.copy / remove); no bundle loader here
note: |-
  "创造模式" is the Chinese UI name of the cordis preset. This document is a
  faithful description of what the classic host actually enables, not a copy
  of the upstream cordis.patch.yml.
"""
    }
}
