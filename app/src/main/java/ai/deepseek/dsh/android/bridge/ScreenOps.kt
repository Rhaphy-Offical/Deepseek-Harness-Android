package ai.deepseek.dsh.android.bridge

import org.json.JSONArray
import org.json.JSONObject

/**
 * 无障碍屏幕操作的结构化类型。
 *
 * 设计目的：让「读屏 / 点击 / 输入 / 全局动作」的每一次调用都有明确的结果码，
 * 调用方（typert RPC / shell 兼容层）可以区分「没找到」「有歧义」「目标已失效」
 * 「动作被控件拒绝」等不同失败，而不是统一拿到 false 后猜测原因。
 *
 * 这些类型只承载从 AccessibilityNodeInfo 复制出来的纯数据，不持有节点引用，
 * 因此描述结果可以安全地跨 RPC 调用传递；索引点击通过快照签名校验来避免误点。
 */

/** 结果码。value 可直接作为 RPC error.code 使用。 */
enum class ScreenOpCode(val value: String) {
    OK("OK"),
    INVALID_ARGUMENT("INVALID_ARGUMENT"),
    SERVICE_UNAVAILABLE("SERVICE_UNAVAILABLE"),
    NO_WINDOW("NO_WINDOW"),
    NO_MATCH("NO_MATCH"),
    AMBIGUOUS("AMBIGUOUS"),
    STALE_TARGET("STALE_TARGET"),
    NOT_ACTIONABLE("NOT_ACTIONABLE"),
    NOT_EDITABLE("NOT_EDITABLE"),
    NO_FOCUS("NO_FOCUS"),
    ACTION_FAILED("ACTION_FAILED"),
    INTERNAL_ERROR("INTERNAL_ERROR"),
}

/** 屏幕坐标边界，来自 [android.graphics.Rect]。 */
data class ScreenBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top

    override fun toString(): String = "$left,$top,$right,$bottom"

    fun toJson(): JSONObject = JSONObject()
        .put("left", left).put("top", top).put("right", right).put("bottom", bottom)
        .put("width", width).put("height", height)
}

/** 一个可遍历窗口的只读摘要；windowId 与 AccessibilityWindowInfo.getId() 一致。 */
data class ScreenWindowInfo(
    val windowId: Int,
    val packageName: String,
    val type: Int,
    val active: Boolean,
    val focused: Boolean,
    val layer: Int,
    val bounds: ScreenBounds? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("windowId", windowId)
        .put("packageName", packageName)
        .put("type", type)
        .put("active", active)
        .put("focused", focused)
        .put("layer", layer)
        .put("bounds", bounds?.toJson() ?: JSONObject.NULL)
}

/** 被跳过的窗口（安全窗口/锁屏/无法读取 root）；如实记录，绝不伪造其内容。 */
data class ScreenWindowSkip(
    val windowId: Int,
    val packageName: String,
    val reason: String,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("windowId", windowId)
        .put("packageName", packageName)
        .put("reason", reason)
}

/**
 * 一个节点的只读快照。index 在同一次 [ScreenSnapshot] 内稳定，
 * 由深度优先遍历（跨窗口按 windowId 排序后依次展开）顺序决定；不同快照之间不保证相同。
 *
 * windowId / packageName 是新增的向后兼容字段：旧调用方忽略即可，
 * 但按 #index 点击时必须同时校验 windowId，避免不同窗口的相同节点被误点。
 */
data class ScreenNode(
    val index: Int,
    val depth: Int,
    val parentIndex: Int?,
    val className: String,
    val text: String,
    val contentDescription: String,
    val viewId: String,
    val bounds: ScreenBounds,
    val clickable: Boolean,
    val longClickable: Boolean,
    val editable: Boolean,
    val checkable: Boolean,
    val checked: Boolean,
    val enabled: Boolean,
    val visibleToUser: Boolean,
    val focused: Boolean,
    val focusable: Boolean,
    val scrollable: Boolean,
    val childCount: Int,
    /** -1 表示系统未提供 windowId；其余值与 AccessibilityWindowInfo.getId() 一致。 */
    val windowId: Int = -1,
    /** 节点所属应用包名（可为空字符串）。 */
    val packageName: String = "",
) {
    /** 展示给模型/用户的标签：优先 text，其次 contentDescription。 */
    val label: String get() = text.ifBlank { contentDescription }

    /** 可作为点击目标的节点类型。 */
    val clickTarget: Boolean get() = (clickable || longClickable || checkable || editable) && enabled && visibleToUser

    /** 正标记列表，供读屏文本紧凑展示。 */
    val flags: String get() = buildList {
        if (clickable) add("clickable")
        if (longClickable) add("longClickable")
        if (editable) add("editable")
        if (checkable) add(if (checked) "checked" else "checkable")
        if (scrollable) add("scrollable")
        if (focused) add("focused")
        if (!enabled) add("disabled")
        if (!visibleToUser) add("invisible")
    }.joinToString(",")

    /**
     * 快照签名：索引点击时用来比对「当时描述的节点」和「当前实际节点」。
     * 不包含 focused，因为焦点变化不应使点击目标失效；但勾选态、可点击/可勾选、
     * 可见性等变化会让同一个 #index 指向不同语义，必须计入，否则「描述后的复选框」
     * 可能在被勾选后再次被旧 #index 误触。
     */
    fun signature(): String = listOf(
        index.toString(), depth.toString(), (parentIndex ?: -1).toString(), windowId.toString(),
        className, text, contentDescription, viewId, bounds.toString(),
        clickable.toString(), longClickable.toString(), checkable.toString(),
        checked.toString(), editable.toString(), scrollable.toString(),
        enabled.toString(), visibleToUser.toString(),
    ).joinToString("|")

    fun toJson(): JSONObject = JSONObject()
        .put("index", index)
        .put("depth", depth)
        .put("parentIndex", parentIndex ?: JSONObject.NULL)
        .put("className", className)
        .put("text", text)
        .put("contentDescription", contentDescription)
        .put("viewId", viewId)
        .put("bounds", bounds.toJson())
        .put("clickable", clickable)
        .put("longClickable", longClickable)
        .put("editable", editable)
        .put("checkable", checkable)
        .put("checked", checked)
        .put("enabled", enabled)
        .put("visibleToUser", visibleToUser)
        .put("focused", focused)
        .put("focusable", focusable)
        .put("scrollable", scrollable)
        .put("childCount", childCount)
        .put("label", label)
        .put("flags", flags)
        // 新增字段，旧字段键与顺序不变，旧调用方解析不受影响。
        .put("windowId", windowId)
        .put("packageName", packageName)
}

/** 一次完整读屏的结果；capturedAtMs 使用 elapsedRealtime，用于判断快照是否过期。 */
data class ScreenSnapshot(
    val nodes: List<ScreenNode>,
    val capturedAtMs: Long,
    val truncated: Boolean,
    val scanned: Int,
    val windowCount: Int,
    /** 本次实际遍历的窗口（按 windowId 排序，决定 #index 的归属）。 */
    val windows: List<ScreenWindowInfo> = emptyList(),
    /** 安全/锁屏/不可访问的窗口，含跳过原因；不读取其内容。 */
    val skippedWindows: List<ScreenWindowSkip> = emptyList(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("nodeCount", nodes.size)
        .put("capturedAtMs", capturedAtMs)
        .put("truncated", truncated)
        .put("scanned", scanned)
        .put("windowCount", windowCount)
        .put("nodes", JSONArray().also { arr -> nodes.forEach { arr.put(it.toJson()) } })
        // 新增字段，旧字段键与顺序不变。
        .put("windows", JSONArray().also { arr -> windows.forEach { arr.put(it.toJson()) } })
        .put("skippedWindows", JSONArray().also { arr -> skippedWindows.forEach { arr.put(it.toJson()) } })
}

/** 单次操作的统一结果。failure 时 ok=false 且 code 非 OK，message 给出可执行原因。 */
data class ScreenOpResult(
    val ok: Boolean,
    val code: ScreenOpCode,
    val message: String,
    val text: String? = null,
    val node: ScreenNode? = null,
    val candidates: List<ScreenNode> = emptyList(),
    val snapshot: ScreenSnapshot? = null,
    val verified: Boolean = false,
    /** 服务不可用/无窗口时附带连接诊断，便于 agent 直接给出重连指引。 */
    val diagnostics: String? = null,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("ok", ok)
        .put("code", code.value)
        .put("message", message)
        .put("verified", verified)
        .apply {
            if (text != null) put("text", text)
            if (node != null) put("node", node.toJson())
            if (snapshot != null) put("snapshot", snapshot.toJson())
            if (diagnostics != null) put("diagnostics", diagnostics)
            if (candidates.isNotEmpty()) {
                put("candidates", JSONArray().also { arr ->
                    candidates.take(MAX_CANDIDATES_IN_JSON).forEach { arr.put(it.toJson()) }
                })
            }
        }

    companion object {
        private const val MAX_CANDIDATES_IN_JSON = 8
    }
}
