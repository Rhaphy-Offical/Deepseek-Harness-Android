package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 应用级审批策略与沙箱升级判定，对应 DSH 的 `user-approval`（ask / never）、
 * `permissionPresets` 与 `sandbox/escalation`（WIDER_MODES、denial / hint marker）。
 *
 * preset 存在应用私有 SharedPreferences，所有会话（含 subagent 子会话）共用同一份，
 * 因此子会话自动继承父会话的审批口径；切换 preset 后由调用方按 DSH
 * `approval/policy` 的方式向会话注入策略变更提示。
 *
 * 本类只做**判定**，不执行审批交互、不执行工具：调用方先取 [decision]，
 * `ask=true` 时走 `DshHostEngine.requestApproval`，拒绝则终止调用；
 * 工具结果需要告知模型沙箱拒绝时附 [escalationHint]。
 */
class ApprovalPolicy(private val context: Context) {

    /** 一次工具调用的审批判定。[reason] 为审计/拒绝说明，静默放行时为 null。 */
    data class Decision(val ask: Boolean, val reason: String?)

    private companion object {
        const val STRICT = "strict"
        const val STANDARD = "standard"
        const val PERMISSIVE = "permissive"

        const val READ_ONLY = "read-only"
        const val WORKSPACE_WRITE = "workspace-write"
        const val DANGER_FULL_ACCESS = "danger-full-access"

        const val PREFS = "dsh_android"
        const val KEY_PRESET = "approval_preset"
        const val DEFAULT_PRESET = STANDARD

        val PRESETS = setOf(STRICT, STANDARD, PERMISSIVE)
        val MODES = setOf(READ_ONLY, WORKSPACE_WRITE, DANGER_FULL_ACCESS)

        /** DSH `escalation.ts` 的严格更宽阶梯：读模式可升两级，工作区写只能升到全访问。 */
        val WIDER_MODES = mapOf(
            READ_ONLY to listOf(WORKSPACE_WRITE, DANGER_FULL_ACCESS),
            WORKSPACE_WRITE to listOf(DANGER_FULL_ACCESS),
        )
        val MODE_BY_PRESET = mapOf(
            STRICT to READ_ONLY,
            STANDARD to WORKSPACE_WRITE,
            PERMISSIVE to DANGER_FULL_ACCESS,
        )

        /** strict 下必须问的工具；permissive 下全部不问，standard 只问 shell 与越界写入。 */
        val SENSITIVE_TOOLS = setOf("bash", "write", "edit", "apply_patch", "str_replace_editor", "web_fetch")
        val WRITE_TOOLS = setOf("write", "edit", "apply_patch", "str_replace_editor")
        val SHELL_TOOLS = setOf("bash", "run_code", "terminal_open", "terminal_send")

        /** apply_patch 路径提取：审批门禁每次调用都编译同一个正则，提为常量。 */
        val APPLY_PATCH_FILE_PATTERN = Regex("""(?m)^\*\*\* (?:Update|Add|Delete) File:\s*(.+)$""")

        /** 与 DSH `sandboxDenialMarker` / `escalationHintMarker` 逐字一致。 */
        const val DENIAL_MARKER = "[sandbox: file access denied under %s mode]"
        const val HINT_MARKER =
            "[sandbox: escalation available — retry this exact %s once with sandbox_permissions (the narrowest wider mode that suffices) + justification; the approval prompt asks the user]"
    }

    private val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var cachedPreset: String = prefs.getString(KEY_PRESET, null)
        ?.let(::normalizePreset) ?: DEFAULT_PRESET

    /**
     * 当前 preset：strict | standard | permissive。
     *
     * 必须实时读偏好：引擎与宿主各持一个本类实例，切换 preset 只更新调用方的缓存，
     * 另一实例的 cachedPreset 会长期滞后，导致完全权限下 URL 白名单仍被施加。
     */
    fun preset(): String = prefs.getString(KEY_PRESET, null)?.let(::normalizePreset) ?: DEFAULT_PRESET

    /** 完全权限（permissive ⇔ DSH danger-full-access）下不再施加 URL/外链白名单。 */
    fun isFullAccess(): Boolean = preset() == PERMISSIVE

    /**
     * DSH `user-approval` 同词汇的审批策略：strict/standard → ask，permissive → never。
     * 只描述本经典宿主；preview Worker 的会话策略由 DSH 自己写入 `approval/policy`
     * 事件，与本方法、本 SharedPreferences 完全无关（见 [policyView] 的说明）。
     */
    fun approvalPolicy(): String = if (preset() == PERMISSIVE) "never" else "ask"

    /**
     * 供模型与自测工具读取的权威口径。明确写出运行时归属，避免把 DSH 子会话
     * 运行时上下文里的 "Approval prompts are disabled..." 误判成全局审批被关闭：
     * 该文案只说明当前那条 DSH 会话的有效策略为 never（委派子代理会被钉成 never，
     * danger-full-access 预设也是 never），不代表本经典宿主的策略被改写。
     */
    fun policyView(): JSONObject = JSONObject()
        .put("runtime", "classic-host")
        .put("preset", preset())
        .put("sandbox", baseMode())
        .put("approval", approvalPolicy())
        .put(
            "note",
            "这是经典宿主的权威策略。preview Worker 的审批策略由 DSH 会话事件 " +
                "'approval/policy' 单独决定；子代理被钉为 never、danger-full-access 预设也是 never。" +
                "\"Approval prompts are disabled\" 仅指那条 Worker 会话，不代表经典宿主已关闭审批。"
        )

    /**
     * 切换 preset 并持久化。未知值原样拒绝，不改写偏好；大小写与首尾空白忽略。
     * @return 是否为合法 preset 并已生效。
     */
    fun setPreset(value: String): Boolean {
        val next = normalizePreset(value) ?: return false
        synchronized(this) {
            cachedPreset = next
            prefs.edit().putString(KEY_PRESET, next).apply()
        }
        return true
    }

    /**
     * 判定一次工具调用是否需要询问用户。
     *
     * - strict：敏感工具全部 ask。
     * - standard：bash 与工作区外写入 ask；工作区内 read/edit 等不 ask。
     * - permissive：一律不 ask，调用方只需记录日志。
     *
     * `sandbox_permissions` 与 `justification` 必须成对且 justification 非空，
     * 目标模式必须严格更宽，否则 fail-closed 返回 `ask=false` 且给出拒绝说明，
     * 调用方应把 [Decision.reason] 作为工具错误返回而不是执行。
     */
    fun decision(toolName: String, args: JSONObject): Decision {
        val current = preset()
        if (current == PERMISSIVE) return Decision(false, null)

        val base = baseMode()
        val requestedRaw = text(args, "sandbox_permissions")
        val justification = text(args, "justification")
        if (requestedRaw != null && justification == null) {
            return Decision(false, "invalid escalation: sandbox_permissions requires a justification")
        }
        if (requestedRaw == null && justification != null) {
            return Decision(false, "invalid escalation: justification is only valid together with sandbox_permissions")
        }

        val requested = requestedRaw?.let(::normalizeMode)
        val escalated = requested != null && requested in (WIDER_MODES[base] ?: emptyList())
        if (requestedRaw != null && !escalated) {
            return Decision(false,
                "sandbox escalation to \"$requestedRaw\" is not strictly wider than this call's current \"$base\" mode")
        }

        val ask = when (current) {
            STRICT -> toolName in SENSITIVE_TOOLS || escalated
            STANDARD -> toolName == "bash" ||
                (toolName in WRITE_TOOLS && !withinWorkspace(toolName, args)) || escalated
            else -> false
        }
        if (!ask) return Decision(false, null)
        val reason = when {
            escalated -> "escalate sandbox to $requested: $justification"
            toolName == "bash" -> "允许在设备上执行命令？"
            toolName in WRITE_TOOLS -> "允许修改工作区外的文件？"
            else -> "允许执行 $toolName？"
        }
        return Decision(true, reason)
    }

    /**
     * 本次调用的有效沙箱模式：preset 的基线模式，叠加一次性的合法
     * `sandbox_permissions` 升级（必须带非空 justification 且严格更宽）。
     * 非法升级不改变基线；调用方仍须按 [decision] 的结果先拿到用户批准。
     */
    fun sandboxMode(args: JSONObject): String {
        val base = baseMode()
        val requested = text(args, "sandbox_permissions")?.let(::normalizeMode) ?: return base
        if (text(args, "justification") == null) return base
        return if (requested in (WIDER_MODES[base] ?: emptyList())) requested else base
    }

    /**
     * 给模型看的沙箱拒绝 + 同轮升级提示，供工具结果直接附上。
     *
     * 只有目标模式严格宽于当前基线时才给提示：重复当前模式无需批准，
     * 更窄或未知目标不是 DSH sanctioned retry，不返回提示。
     * 文本与 DSH `sandboxDenialMarker` / `escalationHintMarker` 逐字一致。
     *
     * @param toolName 工具名，决定提示里的名词（命令 / 操作）。
     * @param requested 模型请求的 `sandbox_permissions` 目标模式。
     * @return denial marker + hint marker，或 null（无可 sanction 的升级）。
     */
    fun escalationHint(toolName: String, requested: String): String? {
        val base = baseMode()
        val target = normalizeMode(requested) ?: return null
        if (target !in (WIDER_MODES[base] ?: emptyList())) return null
        val subject = if (toolName in SHELL_TOOLS) "command" else "operation"
        return String.format(DENIAL_MARKER, base) + " " + String.format(HINT_MARKER, subject)
    }

    private fun baseMode(): String = MODE_BY_PRESET[preset()] ?: WORKSPACE_WRITE

    private fun normalizePreset(value: String): String? =
        value.trim().lowercase(Locale.ROOT).takeIf { it in PRESETS }

    private fun normalizeMode(value: String): String? =
        value.trim().lowercase(Locale.ROOT).takeIf { it in MODES }

    private fun text(args: JSONObject, key: String): String? =
        args.optString(key).takeIf { it.isNotBlank() }?.trim()

    /** 路径越界判定与 DshHostEngine.resolvePath 同源：SAF 选中目录，未选时回落到内部存储根。 */
    private fun withinWorkspace(toolName: String, args: JSONObject): Boolean {
        val root = try {
            File(DirectoryPicker.selectedPath() ?: "/storage/emulated/0").canonicalFile
        } catch (_: Exception) {
            return false
        }
        val targets = if (toolName == "apply_patch") {
            val input = text(args, "input") ?: ""
            APPLY_PATCH_FILE_PATTERN.findAll(input).map { it.groupValues[1].trim() }.toList()
        } else {
            listOfNotNull(text(args, "file_path"), text(args, "path"))
        }
        // 无路径可判定时不把普通 read / 无补丁内容的调用误判为越界。
        if (targets.isEmpty()) return true
        return targets.all { raw ->
            try {
                val file = if (raw.startsWith("/")) File(raw).canonicalFile else File(root, raw).canonicalFile
                insideWorkspace(file.path, root.path)
            } catch (_: Exception) {
                false
            }
        }
    }
}
