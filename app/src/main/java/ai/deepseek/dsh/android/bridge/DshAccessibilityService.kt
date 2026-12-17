package ai.deepseek.dsh.android.bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.MotionEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import ai.deepseek.dsh.android.host.AccessibilityState
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 为设备内 DSH 提供「读屏 / 点击 / 输入 / 全局按键」能力。
 *
 * 服务本身不常驻扫描事件，只在工具调用时按当前窗口快照执行，避免常驻开销。
 * 所有操作都返回 [ScreenOpResult]：成功/无匹配/有歧义/目标失效/动作被拒绝是可区分的，
 * 任何异常都在 [guarded] 内转成明确失败，绝不向宿主线程冒泡，也不伪造成功。
 *
 * 兼容层（DeviceTypertBridge / AndroidShellCommands / LocalDshHost）继续使用
 * describeScreen()/clickText()/inputText()/globalAction() 的布尔或字符串接口；
 * 新调用方应使用 describe()/click()/input()/global() 获取结构化结果。
 *
 * 注意：Android 要求无障碍服务由用户在系统设置中手动开启，代码不能静默启用。
 */
class DshAccessibilityService : AccessibilityService() {

    @Volatile
    private var lastSnapshot: ScreenSnapshot? = null

    @Volatile
    private var lastError: String? = null

    /** 防止 onUnbind → onDestroy 对同一次断连记两次。 */
    @Volatile
    private var disconnectRecorded = false

    /** 手势回调专用线程：dispatchGesture 的回调不依赖主线程，同步 RPC 也能安全等待结果。 */
    @Volatile
    private var gestureThread: HandlerThread? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 事件只用于让系统维持绑定；真正的读屏在 describe() 中按需取快照。
        // 记录事件到达情况：长时间 eventCount=0 但 connected=true 也是绑定异常的信号。
        noteEvent(event?.eventType ?: -1)
    }

    override fun onInterrupt() {
        Log.w(TAG, "onInterrupt")
        lastError = "无障碍连接被中断"
        noteInterrupt(applicationContext, "系统回调 onInterrupt")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        appContext = applicationContext
        ensureConfigFlags()
        disconnectRecorded = false
        instance = this
        lastSnapshot = null
        lastError = null
        noteConnect(applicationContext)
        Log.i(TAG, "onServiceConnected: instance cached")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        shutdownGestureThread()
        lastSnapshot = null
        recordDisconnectOnce("onUnbind", intent?.action ?: "no-action")
        Log.i(TAG, "onUnbind: instance cleared")
        // 刻意返回默认 false（=不复用绑定）：我们未实现 onRebind()，
        // 若返回 true，后续系统重绑定只走 onRebind() 而不会调用 onServiceConnected()，
        // 静态 instance 会永久为 null。返回 false 可保证重绑定时重新建立实例。
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        shutdownGestureThread()
        lastSnapshot = null
        recordDisconnectOnce("onDestroy", "service destroyed")
        Log.i(TAG, "onDestroy: instance cleared")
        super.onDestroy()
    }

    /**
     * 兜底重申 XML 中的关键 flags。部分 OEM 不会完整应用 accessibility-service meta-data，
     * 导致 viewId / interactive windows 取不到；在 onServiceConnected 里主动补一次。
     * 这不改变 user 手动开启的前置条件，也不申请任何新权限。
     */
    private fun ensureConfigFlags() {
        try {
            val info = serviceInfo ?: return
            val needed = AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            var changed = false
            if (info.flags and needed != needed) {
                info.flags = info.flags or needed
                changed = true
            }
            // 手势能力与 flags 分开存储：OEM 常常不把 XML 里的 canPerformGestures 应用上，
            // 这里在运行时补一次（不等同于申请新权限，用户仍需手动开启无障碍）。
            if (patchGestureCapability(info)) changed = true
            if (changed) {
                serviceInfo = info
                Log.i(TAG, "ensureConfigFlags: patched flags=${info.flags}")
            }
            noteConfig(info)
        } catch (e: Exception) {
            Log.w(TAG, "ensureConfigFlags failed: ${e.message}")
        }
    }

    private fun recordDisconnectOnce(kind: String, detail: String) {
        if (disconnectRecorded) return
        disconnectRecorded = true
        noteDisconnect(applicationContext, kind, detail)
    }

    // ---- 兼容接口：保持旧调用方签名不变，但内部走加固后的实现 ----

    /** 当前窗口的可交互节点摘要；失败时返回明确的错误文本，而不是空字符串伪装成成功。 */
    fun describeScreen(): String {
        val result = describe()
        return result.text ?: "读取屏幕失败：${result.code.value} ${result.message}"
    }

    /** 兼容旧调用方；需要区分失败原因时改用 [click]。 */
    fun clickText(value: String): Boolean = click(value).ok

    /** 兼容旧调用方；需要区分失败原因时改用 [input]。 */
    fun inputText(value: String): Boolean = input(value).ok

    /** 兼容旧调用方；需要区分失败原因时改用 [global]。 */
    fun globalAction(action: Int): Boolean = global(action).ok

    // ---- 结构化接口 ----

    /**
     * 读屏：返回带 #index、边界和标记的节点列表。
     * describe 时保存快照，随后可用 `click("#<index>")` 精确点击，避免同名文本误触。
     */
    @Synchronized
    fun describe(): ScreenOpResult = guarded("describe") {
        val scope = NodeScope()
        val scan = collectWindowRoots(scope)
        try {
            if (scan.roots.isEmpty()) {
                val suffix = if (scan.skipped.isEmpty()) "" else "；已跳过 ${scan.skipped.size} 个安全/不可访问窗口"
                return@guarded failure(ScreenOpCode.NO_WINDOW, "没有可访问的无障碍窗口，请确认服务已开启且未被系统停止$suffix")
            }
            val stats = WalkStats()
            val nodes = ArrayList<ScreenNode>()
            // 跨 App：按 windowId 排序逐个窗口 DFS，全局 #index 唯一，snapshot 记录每个节点的 windowId。
            walkAll(scan.roots, scope, stats) { node, index, parentIndex, depth, origin ->
                nodes.add(describeNode(node, index, parentIndex, depth, origin.windowId, origin.packageName))
                false
            }
            val snapshot = ScreenSnapshot(
                nodes = nodes,
                capturedAtMs = SystemClock.elapsedRealtime(),
                truncated = stats.truncated,
                scanned = stats.scanned,
                windowCount = scan.roots.size,
                windows = scan.roots.map { it.info },
                skippedWindows = scan.skipped,
            )
            lastSnapshot = snapshot
            lastError = null
            success(
                message = "读取到 ${nodes.size} 个节点（${snapshot.windows.size} 个窗口）" +
                    "${if (snapshot.skippedWindows.isNotEmpty()) "，跳过 ${snapshot.skippedWindows.size} 个窗口" else ""}" +
                    "${if (snapshot.truncated) "（结果已截断）" else ""}",
                text = render(snapshot),
                snapshot = snapshot,
            )
        } finally {
            scope.recycleAll()
            recycleWindows(scan.systemWindows)
        }
    }

    /**
     * 按文本点击。支持：
     *  - `click("保存")`：精确匹配文本或 content-description；多个精确匹配时返回 AMBIGUOUS，不擅自选第一个。
     *  - `click("保存", occurrence = 2)` 或 `click("保存@2")`：第 2 个精确匹配。
     *  - `click("#12")`：点击上一次 describe 中的 #12，带快照签名校验，界面变化后拒绝点击。
     * 只做精确（先区分大小写、再忽略大小写）匹配；没有精确匹配时返回相近候选，但不模糊点击。
     */
    @Synchronized
    fun click(value: String, occurrence: Int = 0): ScreenOpResult = guarded("click") {
        val query = parseClickQuery(value, occurrence)
        if (query.index != null) return@guarded clickByIndex(query.index)
        val text = query.text
        if (text.isNullOrBlank()) {
            return@guarded failure(ScreenOpCode.INVALID_ARGUMENT, "click 需要非空文本，或 #<index> 形式的快照索引")
        }
        clickByText(text, query.occurrence)
    }

    /** 直接按 describe 输出的 #index 点击。 */
    @Synchronized
    fun clickIndex(index: Int): ScreenOpResult = guarded("clickIndex") { clickByIndex(index) }

    /**
     * 按屏幕物理像素点击。与 describe 的 bounds 同口径（不是 dp）。
     * 优先走 dispatchGesture；系统不允许时再尝试低级 injectInputEvent 回退，失败如实报告。
     */
    @Synchronized
    fun tapXY(x: Int, y: Int): ScreenOpResult = guarded("tapXY") {
        val outOfBounds = coordinateError(listOf(x to y))
        if (outOfBounds != null) failure(ScreenOpCode.INVALID_ARGUMENT, outOfBounds)
        else {
            // 额外 lineTo 到同一点：GestureDescription 要求 stroke 的 Path 非空（仅 moveTo 可能被判空）。
            val path = Path().apply {
                moveTo(x.toFloat(), y.toFloat())
                lineTo(x.toFloat(), y.toFloat())
            }
            dispatchCoordinateGesture(
                label = "tap($x,$y)",
                strokes = listOf(GestureDescription.StrokeDescription(path, 0, TAP_DURATION_MS)),
                fallback = { injectTapFallback(x, y) },
            )
        }
    }

    /** 按屏幕物理像素滑动；duration 单位毫秒，默认 300ms。 */
    @Synchronized
    fun swipeXY(
        x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = DEFAULT_SWIPE_DURATION_MS,
    ): ScreenOpResult = guarded("swipeXY") {
        val outOfBounds = coordinateError(listOf(x1 to y1, x2 to y2))
        if (outOfBounds != null) failure(ScreenOpCode.INVALID_ARGUMENT, outOfBounds)
        else {
            val duration = durationMs.coerceIn(MIN_SWIPE_DURATION_MS, MAX_SWIPE_DURATION_MS)
            val path = Path().apply {
                moveTo(x1.toFloat(), y1.toFloat())
                lineTo(x2.toFloat(), y2.toFloat())
            }
            dispatchCoordinateGesture(
                label = "swipe($x1,$y1→$x2,$y2,$duration ms)",
                strokes = listOf(GestureDescription.StrokeDescription(path, 0, duration)),
                fallback = { injectSwipeFallback(x1, y1, x2, y2, duration) },
            )
        }
    }

    /**
     * screenOps / computer_use 的统一 action 分派入口。
     * 参数均为物理像素整数：tap_xy{ x, y }；swipe_xy{ x1, y1, x2, y2, duration(或 durationMs) }。
     * 同时保留既有 describe/click/input/home/back，供调用方一处接线。
     */
    @Synchronized
    fun performScreenAction(action: String, args: JSONObject = JSONObject()): ScreenOpResult =
        guarded("screenAction") {
            when (action.trim().lowercase()) {
                "describe" -> describe()
                "click" -> {
                    val text = firstNonBlankArg(args, "text", "label", "value")
                    if (text == null) failure(ScreenOpCode.INVALID_ARGUMENT, "click 需要 text/label/value")
                    else click(text, intArg(args, "occurrence") ?: 0)
                }
                "input" -> {
                    val text = firstNonBlankArg(args, "text", "value", "content")
                    if (text == null) failure(ScreenOpCode.INVALID_ARGUMENT, "input 需要 text/value/content")
                    else input(text, intArg(args, "targetIndex"), boolArg(args, "append"))
                }
                "home" -> global(AccessibilityService.GLOBAL_ACTION_HOME)
                "back" -> global(AccessibilityService.GLOBAL_ACTION_BACK)
                "tap_xy", "click_xy", "tap" -> {
                    val x = intArg(args, "x")
                    val y = intArg(args, "y")
                    if (x == null || y == null) failure(ScreenOpCode.INVALID_ARGUMENT, "tap_xy 需要整数 x、y（屏幕物理像素）")
                    else tapXY(x, y)
                }
                "swipe_xy", "swipe" -> {
                    val x1 = intArg(args, "x1", "fromX")
                    val y1 = intArg(args, "y1", "fromY")
                    val x2 = intArg(args, "x2", "toX")
                    val y2 = intArg(args, "y2", "toY")
                    if (x1 == null || y1 == null || x2 == null || y2 == null) {
                        failure(ScreenOpCode.INVALID_ARGUMENT, "swipe_xy 需要整数 x1、y1、x2、y2（屏幕物理像素）")
                    } else {
                        val duration = longArg(args, "duration", "durationMs") ?: DEFAULT_SWIPE_DURATION_MS
                        swipeXY(x1, y1, x2, y2, duration)
                    }
                }
                else -> failure(ScreenOpCode.INVALID_ARGUMENT, "未知屏幕操作：$action")
            }
        }

    /**
     * 向输入框写入文本。
     * @param targetIndex 可选，describe 中的可编辑节点索引；不传时优先用真实输入焦点，
     *                    其次用快照中 focused 的可编辑节点；都不存在且只有一个可编辑框时尝试聚焦。
     * @param append true 时追加到现有文本之后，false（默认）时替换。
     */
    @Synchronized
    fun input(value: String, targetIndex: Int? = null, append: Boolean = false): ScreenOpResult = guarded("input") {
        if (targetIndex != null && targetIndex < 0) {
            return@guarded failure(ScreenOpCode.INVALID_ARGUMENT, "targetIndex 不能为负数")
        }
        val scope = NodeScope()
        val scan = collectWindowRoots(scope)
        try {
            if (scan.roots.isEmpty()) {
                return@guarded failure(ScreenOpCode.NO_WINDOW, "没有可访问的无障碍窗口，未输入任何文本")
            }

            var target: AccessibilityNodeInfo? = null
            var descriptor: ScreenNode? = null
            var focusSource = ""

            if (targetIndex != null) {
                val snapshot = lastSnapshot
                if (snapshot == null || isStale(snapshot)) {
                    return@guarded failure(ScreenOpCode.STALE_TARGET, "没有近期屏幕快照或快照已过期，请先 describe 再按 #index 输入")
                }
                val expected = snapshot.nodes.firstOrNull { it.index == targetIndex }
                    ?: return@guarded failure(ScreenOpCode.STALE_TARGET, "#$targetIndex 不在最近一次快照中")
                var found: AccessibilityNodeInfo? = null
                var foundDescriptor: ScreenNode? = null
                val stats = WalkStats()
                walkAll(scan.roots, scope, stats) { node, index, parentIndex, depth, origin ->
                    if (index == targetIndex) {
                        found = node
                        foundDescriptor = describeNode(node, index, parentIndex, depth, origin.windowId, origin.packageName)
                        true
                    } else false
                }
                val live = found
                val liveDesc = foundDescriptor
                if (live == null || liveDesc == null) {
                    return@guarded failure(ScreenOpCode.STALE_TARGET, "#$targetIndex 在当前窗口已不存在，界面可能已切换")
                }
                if (liveDesc.windowId != expected.windowId ||
                    (expected.packageName.isNotBlank() && liveDesc.packageName != expected.packageName)
                ) {
                    return@guarded failure(
                        ScreenOpCode.STALE_TARGET,
                        "#$targetIndex 已不属于快照中的窗口 ${expected.windowId}(${expected.packageName})，未输入；请重新 describe",
                    )
                }
                if (liveDesc.signature() != expected.signature()) {
                    return@guarded failure(ScreenOpCode.STALE_TARGET, "#$targetIndex 对应节点已变化，未输入；请重新 describe")
                }
                target = live
                descriptor = liveDesc
                focusSource = "describe #$targetIndex"
            } else {
                val focusedNode = safeFindFocus(scope)
                if (focusedNode != null) {
                    if (boolOf { focusedNode.isEditable } && boolOf { focusedNode.isEnabled }) {
                        target = focusedNode
                        descriptor = describeNode(focusedNode, -1, -1, 0)
                        focusSource = "当前输入焦点"
                    }
                }
                if (target == null) {
                    val stats = WalkStats()
                    walkAll(scan.roots, scope, stats) { node, index, parentIndex, depth, origin ->
                        val d = describeNode(node, index, parentIndex, depth, origin.windowId, origin.packageName)
                        if (d.editable && d.focused && d.enabled && d.visibleToUser) {
                            target = node
                            descriptor = d
                            focusSource = "快照中的焦点输入框 #$index"
                            true
                        } else false
                    }
                }
                if (target == null) {
                    val editable = ArrayList<Candidate>()
                    val stats = WalkStats()
                    walkAll(scan.roots, scope, stats) { node, index, parentIndex, depth, origin ->
                        val d = describeNode(node, index, parentIndex, depth, origin.windowId, origin.packageName)
                        if (d.editable && d.enabled && d.visibleToUser) editable.add(Candidate(d, node))
                        false
                    }
                    when {
                        editable.isEmpty() -> return@guarded failure(
                            ScreenOpCode.NO_FOCUS, "当前窗口没有可见的可编辑输入框，未输入任何文本",
                        )
                        editable.size > 1 -> return@guarded failure(
                            ScreenOpCode.NO_FOCUS,
                            "有 ${editable.size} 个可编辑输入框但都没有焦点；为避免写错位置未输入。请先 click 目标，或用 input(text, targetIndex)",
                            editable.map { it.descriptor },
                        )
                        else -> {
                            val only = editable[0]
                            if (!safePerform(only.node, AccessibilityNodeInfo.ACTION_FOCUS)) {
                                Log.w(TAG, "ACTION_FOCUS 返回 false，继续尝试 ACTION_SET_TEXT")
                            }
                            target = only.node
                            descriptor = only.descriptor
                            focusSource = "唯一可编辑输入框 #${only.descriptor.index}（已尝试聚焦）"
                        }
                    }
                }
            }

            val node = target ?: return@guarded failure(ScreenOpCode.NO_FOCUS, "无法确定输入目标，未输入任何文本")
            if (!boolOf { node.isEditable } || !boolOf { node.isEnabled }) {
                return@guarded failure(ScreenOpCode.NOT_EDITABLE, "目标节点不可编辑或已禁用，未输入任何文本")
            }
            if (!boolOf { node.isFocused }) {
                if (!safePerform(node, AccessibilityNodeInfo.ACTION_FOCUS)) {
                    Log.w(TAG, "ACTION_FOCUS 返回 false，仍尝试 ACTION_SET_TEXT")
                }
            }
            val current = try { node.text?.toString().orEmpty() } catch (e: Exception) { "" }
            val newValue = if (append) current + value else value
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, newValue)
            }
            if (!safePerform(node, AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return@guarded failure(
                    ScreenOpCode.ACTION_FAILED,
                    "ACTION_SET_TEXT 被目标控件拒绝（焦点来源：$focusSource）；文本未写入",
                    listOfNotNull(descriptor),
                )
            }
            val verified = try {
                node.refresh()
                node.text?.toString() == newValue
            } catch (e: Exception) {
                false
            }
            val message = if (verified) {
                "已写入文本，并已二次校验（焦点来源：$focusSource）"
            } else {
                "ACTION_SET_TEXT 返回成功，但无法二次校验文本（焦点来源：$focusSource）"
            }
            success(message, node = descriptor?.copy(focused = true), verified = verified)
        } finally {
            scope.recycleAll()
            recycleWindows(scan.systemWindows)
        }
    }

    /** 全局动作：HOME / BACK / RECENTS 等，走系统 AccessibilityService 通道。 */
    @Synchronized
    fun global(action: Int): ScreenOpResult = guarded("global") {
        val name = actionName(action)
        val ok = try {
            performGlobalAction(action)
        } catch (e: Exception) {
            Log.w(TAG, "performGlobalAction $action failed: ${e.message}")
            false
        }
        if (!ok) {
            failure(ScreenOpCode.ACTION_FAILED, "全局动作 $name($action) 执行失败或不被当前系统支持")
        } else {
            // performGlobalAction 的 true 只表示已派发，无法确认页面确实切换；不标 verified。
            success("已派发全局动作 $name（未复核界面变化）", text = name)
        }
    }

    /** 无障碍截图的结果：PNG 字节 + 可执行的原因说明。 */
    data class CaptureResult(val ok: Boolean, val png: ByteArray?, val message: String)

    /** 截图回调专用线程。 */
    private val captureExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dsh-a11y-capture").apply { isDaemon = true }
    }

    /**
     * 用无障碍服务自带的 takeScreenshot 截取当前屏幕，返回 PNG 字节。
     *
     * 为什么必须走这条路：应用自身的 uid 没有权限执行系统 screencap
     * （实测报 Failed to take screenshot. Status: -1），只有 shell/root 身份才能截屏。
     * 无障碍通道的 takeScreenshot 是系统为无障碍服务开放的正规截屏能力，
     * 不需要 MediaProjection 授权，也不需要 root。
     *
     * 失败时如实返回原因，不伪造图片。
     */
    fun captureScreenPng(timeoutMs: Long = 8_000L): CaptureResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return CaptureResult(false, null, "系统版本低于 Android 11，无障碍截图不可用")
        }
        val latch = CountDownLatch(1)
        val png = AtomicReference<ByteArray?>(null)
        val error = AtomicReference<String?>(null)
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                captureExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val buffer = screenshot.hardwareBuffer
                            val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                ?: throw IllegalStateException("wrapHardwareBuffer 返回空位图")
                            val copy = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                                ?: throw IllegalStateException("复制截图位图失败")
                            val out = ByteArrayOutputStream()
                            copy.compress(Bitmap.CompressFormat.PNG, 100, out)
                            png.set(out.toByteArray())
                        } catch (e: Exception) {
                            error.set("解析截图缓冲区失败：" + e.javaClass.simpleName + ": " + e.message)
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        error.set("takeScreenshot 被系统拒绝：errorCode=" + errorCode)
                        latch.countDown()
                    }
                },
            )
        } catch (e: Exception) {
            return CaptureResult(false, null, "调用 takeScreenshot 失败：" + (e.message ?: e.javaClass.simpleName))
        }
        val done = try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!done) return CaptureResult(false, null, "takeScreenshot 在 " + timeoutMs + "ms 内没有回调")
        val bytes = png.get()
        if (bytes != null) return CaptureResult(true, bytes, "已通过无障碍通道截屏")
        return CaptureResult(false, null, error.get() ?: "takeScreenshot 未返回图像")
    }

    /** 便于在 RPC 里输出诊断信息，不暴露任何隐私内容。 */
    fun diagnostics(): String {
        val d = diagnosticsJson()
        return "connected=${d.optBoolean("connected")} snapshot=${d.optString("snapshotSummary")} " +
            "lastError=${d.optString("lastError")} " +
            "lastDisconnect=${d.optString("lastDisconnectType")}@${d.optLong("lastDisconnectAgeMs")}ms ago " +
            "detail=${d.optString("lastDisconnectDetail")} hint=${d.optString("recommendation")}"
    }

    /**
     * 供 AI 查询的结构化诊断（静态入口：实例为 null 时也能返回最近一次解绑记录）。
     * 建议由 DeviceCapabilities.status() 合并为 `accessibilityDiagnostics` 字段，
     * 这样 device_capability(status) 一次调用即可同时拿到权限状态与断连原因。
     */
    fun diagnosticsJson(): JSONObject = diagnosticsJsonStatic()

    // ---- 内部实现 ----

    private data class ClickQuery(val text: String?, val index: Int?, val occurrence: Int?)

    private data class Candidate(val descriptor: ScreenNode, val node: AccessibilityNodeInfo)

    /** 收集本次遍历创建的节点，操作结束后统一 recycle，避免长期持有系统节点。 */
    private class NodeScope {
        private val created = ArrayList<AccessibilityNodeInfo>()

        fun track(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node != null) created.add(node)
            return node
        }

        fun recycleAll() {
            for (node in created) {
                try { node.recycle() } catch (e: Exception) { Log.w(TAG, "recycle failed: ${e.message}") }
            }
            created.clear()
        }
    }

    private class WalkStats {
        var scanned: Int = 0
        var added: Int = 0
        var truncated: Boolean = false
    }

    private fun parseClickQuery(raw: String, occurrenceArg: Int): ClickQuery {
        val value = raw.trim()
        if (value.isEmpty()) return ClickQuery(null, null, null)
        INDEX_ONLY.matchEntire(value)?.let { match ->
            val index = match.groupValues[1].toIntOrNull()
            if (index != null) return ClickQuery(null, index, null)
        }
        OCCURRENCE_SUFFIX.matchEntire(value)?.let { match ->
            val text = match.groupValues[1].trim()
            val occurrence = match.groupValues[2].toIntOrNull()
            if (text.isNotEmpty() && occurrence != null) return ClickQuery(text, null, occurrence)
        }
        return ClickQuery(value, null, occurrenceArg.takeIf { it > 0 })
    }

    private fun clickByIndex(index: Int): ScreenOpResult {
        if (index < 0) return failure(ScreenOpCode.INVALID_ARGUMENT, "#index 不能为负数")
        val snapshot = lastSnapshot
        if (snapshot == null || isStale(snapshot)) {
            return failure(ScreenOpCode.STALE_TARGET, "没有近期屏幕快照或快照已过期，请先 describe 再按 #index 点击")
        }
        val expected = snapshot.nodes.firstOrNull { it.index == index }
            ?: return failure(ScreenOpCode.STALE_TARGET, "#$index 不在最近一次 describe 的快照中，请重新 describe")

        val scope = NodeScope()
        val scan = collectWindowRoots(scope)
        try {
            if (scan.roots.isEmpty()) {
                return failure(ScreenOpCode.NO_WINDOW, "没有可访问的无障碍窗口，未点击")
            }
            var found: AccessibilityNodeInfo? = null
            var foundDescriptor: ScreenNode? = null
            val stats = WalkStats()
            walkAll(scan.roots, scope, stats) { node, currentIndex, parentIndex, depth, origin ->
                if (currentIndex == index) {
                    found = node
                    foundDescriptor = describeNode(node, currentIndex, parentIndex, depth, origin.windowId, origin.packageName)
                    true
                } else false
            }
            val live = found
            val liveDescriptor = foundDescriptor
            if (live == null || liveDescriptor == null) {
                return failure(ScreenOpCode.STALE_TARGET, "#$index 在当前窗口中不存在，界面可能已切换，未点击")
            }
            // 不同窗口可能有相同 label/bounds；#index 必须与快照记录的 windowId（及包名）一致。
            if (liveDescriptor.windowId != expected.windowId ||
                (expected.packageName.isNotBlank() && liveDescriptor.packageName != expected.packageName)
            ) {
                return failure(
                    ScreenOpCode.STALE_TARGET,
                    "#$index 已不属于快照中的窗口 ${expected.windowId}(${expected.packageName})，实际为 " +
                        "${liveDescriptor.windowId}(${liveDescriptor.packageName})，未点击；请重新 describe",
                )
            }
            if (liveDescriptor.signature() != expected.signature()) {
                return failure(
                    ScreenOpCode.STALE_TARGET,
                    "#$index 对应节点已变化（期望 ${expected.label} ${expected.bounds}，实际 ${liveDescriptor.label} ${liveDescriptor.bounds}），未点击；请重新 describe",
                )
            }
            return performClick(live, liveDescriptor, scope)
        } finally {
            scope.recycleAll()
            recycleWindows(scan.systemWindows)
        }
    }

    private fun clickByText(query: String, occurrence: Int?): ScreenOpResult {
        val scope = NodeScope()
        val scan = collectWindowRoots(scope)
        try {
            if (scan.roots.isEmpty()) {
                return failure(ScreenOpCode.NO_WINDOW, "没有可访问的无障碍窗口，未点击")
            }
            val exact = ArrayList<Candidate>()
            val caseInsensitive = ArrayList<Candidate>()
            val similar = ArrayList<ScreenNode>()
            val stats = WalkStats()
            walkAll(scan.roots, scope, stats) { node, index, parentIndex, depth, origin ->
                val descriptor = describeNode(node, index, parentIndex, depth, origin.windowId, origin.packageName)
                if (descriptor.clickTarget && descriptor.label.isNotBlank()) {
                    val label = descriptor.label
                    when {
                        label == query -> exact.add(Candidate(descriptor, node))
                        label.equals(query, ignoreCase = true) -> caseInsensitive.add(Candidate(descriptor, node))
                        label.contains(query, true) && similar.size < MAX_CANDIDATES -> similar.add(descriptor)
                    }
                }
                false
            }
            val matches = if (exact.isNotEmpty()) exact else caseInsensitive
            if (matches.isEmpty()) {
                val hint = if (similar.isEmpty()) "" else " 相近节点（不会模糊点击）：${formatCandidates(similar)}"
                return failure(ScreenOpCode.NO_MATCH, "未找到文本为 \"$query\" 的可点击节点。$hint", similar)
            }
            val nth = occurrence ?: 1
            if (matches.size > 1 && occurrence == null) {
                return failure(
                    ScreenOpCode.AMBIGUOUS,
                    "找到 ${matches.size} 个精确匹配：${formatCandidates(matches.map { it.descriptor })}。" +
                        "请用 click(\"#<index>\") 或 occurrence 指定目标，未点击",
                    matches.map { it.descriptor },
                )
            }
            if (nth !in 1..matches.size) {
                return failure(
                    ScreenOpCode.INVALID_ARGUMENT,
                    "occurrence=$nth 超出范围（1..${matches.size}），未点击",
                    matches.map { it.descriptor },
                )
            }
            val chosen = matches[nth - 1]
            return performClick(chosen.node, chosen.descriptor, scope)
        } finally {
            scope.recycleAll()
            recycleWindows(scan.systemWindows)
        }
    }

    private fun performClick(
        node: AccessibilityNodeInfo,
        descriptor: ScreenNode,
        scope: NodeScope,
    ): ScreenOpResult {
        val clickableNode = if (descriptor.clickable || descriptor.longClickable || descriptor.checkable) {
            node
        } else {
            findClickableAncestor(node, scope)
        }
        if (clickableNode == null) {
            return failure(
                ScreenOpCode.NOT_ACTIONABLE,
                "节点 #${descriptor.index} \"${descriptor.label}\" 不可点击，且其祖先中没有可点击节点，未点击",
                listOf(descriptor),
            )
        }
        val actual = if (clickableNode === node) {
            descriptor
        } else {
            describeNode(
                clickableNode, descriptor.index, descriptor.parentIndex ?: -1, descriptor.depth,
                descriptor.windowId, descriptor.packageName,
            )
        }
        if (!safePerform(clickableNode, AccessibilityNodeInfo.ACTION_CLICK)) {
            return failure(ScreenOpCode.ACTION_FAILED, "ACTION_CLICK 被拒绝：#${actual.index} \"${actual.label}\"", listOf(actual))
        }
        // ACTION_CLICK 返回 true 只代表动作已成功派发，不代表界面状态真的变化；
        // 这里不伪造 verified，模型如需确认请再次 describe。
        return success(
            "已派发点击 #${actual.index} \"${actual.label}\" bounds=${actual.bounds}（未复核界面变化）",
            node = actual,
        )
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo, scope: NodeScope): AccessibilityNodeInfo? {
        var current: AccessibilityNodeInfo? = node
        var hops = 0
        while (current != null && hops++ < MAX_PARENT_HOPS) {
            val here = current
            if (boolOf(false) { here.isClickable } && boolOf(false) { here.isEnabled }) return here
            val parent = try { here.parent } catch (e: Exception) { null }
            scope.track(parent)
            if (parent === here) break
            current = parent
        }
        return null
    }

    /** 多窗口共用一个 WalkStats：#index 在整份快照内唯一，跨窗口不会撞号。 */
    private fun walkAll(
        roots: List<WindowRoot>,
        scope: NodeScope,
        stats: WalkStats,
        visit: (AccessibilityNodeInfo, Int, Int, Int, WindowOrigin) -> Boolean,
    ) {
        for (window in roots) {
            if (stats.scanned >= MAX_SCAN_NODES || stats.added >= MAX_NODES) {
                stats.truncated = true
                break
            }
            val origin = window.origin
            val stopped = walk(window.root, scope, stats) { node, index, parentIndex, depth ->
                visit(node, index, parentIndex, depth, origin)
            }
            // visit 返回 true 表示整份快照的查找已经完成，不能继续扫下一个窗口覆盖结果。
            if (stopped) break
        }
    }

    /**
     * 与 describe 使用完全相同的遍历顺序和上限，保证 #index 在快照有效期内可复现。
     * visit 返回 true 表示"已找到目标，整棵遍历立即停止"——原先只终止当前子树、
     * 兄弟节点仍被访问，会导致"查找第一个焦点框"实际取到最后一个，并浪费扫描额度。
     */
    private fun walk(
        root: AccessibilityNodeInfo,
        scope: NodeScope,
        stats: WalkStats,
        visit: (AccessibilityNodeInfo, Int, Int, Int) -> Boolean,
    ): Boolean {
        fun recurse(node: AccessibilityNodeInfo?, depth: Int, parentIndex: Int): Boolean {
            if (node == null || depth > MAX_DEPTH || stats.scanned >= MAX_SCAN_NODES || stats.added >= MAX_NODES) {
                stats.truncated = true
                return false
            }
            stats.scanned++
            val index = stats.added++
            if (visit(node, index, parentIndex, depth)) return true
            val childCount = intOf(0) { node.childCount }
            for (i in 0 until childCount) {
                if (stats.scanned >= MAX_SCAN_NODES || stats.added >= MAX_NODES) {
                    stats.truncated = true
                    break
                }
                if (recurse(scope.track(safeChild(node, i)), depth + 1, index)) return true
            }
            return false
        }
        return recurse(root, 0, -1)
    }

    private fun describeNode(
        node: AccessibilityNodeInfo,
        index: Int,
        parentIndex: Int,
        depth: Int,
        originWindowId: Int = -1,
        originPackage: String = "",
    ): ScreenNode {
        // 节点自带的 windowId/packageName 优先；取不到时退回所在窗口的元信息。
        val nodeWindowId = intOf(-1) { node.windowId }
        val windowId = if (nodeWindowId >= 0) nodeWindowId else originWindowId
        val packageName = (try { node.packageName?.toString().orEmpty() } catch (e: Exception) { "" })
            .ifBlank { originPackage }
        val bounds = Rect()
        try { node.getBoundsInScreen(bounds) } catch (e: Exception) { Log.w(TAG, "getBoundsInScreen failed: ${e.message}") }
        val text = cleanLabel(try { node.text?.toString().orEmpty() } catch (e: Exception) { "" })
        val description = cleanLabel(try { node.contentDescription?.toString().orEmpty() } catch (e: Exception) { "" })
        val className = try {
            node.className?.toString()?.substringAfterLast('.')?.ifBlank { "View" } ?: "View"
        } catch (e: Exception) { "View" }
        val viewId = try { node.viewIdResourceName.orEmpty() } catch (e: Exception) { "" }
        return ScreenNode(
            index = index,
            depth = depth,
            parentIndex = parentIndex.takeIf { it >= 0 },
            className = className,
            text = text,
            contentDescription = description,
            viewId = viewId,
            bounds = ScreenBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
            clickable = boolOf { node.isClickable },
            longClickable = boolOf { node.isLongClickable },
            editable = boolOf { node.isEditable },
            checkable = boolOf { node.isCheckable },
            checked = boolOf { node.isChecked },
            enabled = boolOf(true) { node.isEnabled },
            visibleToUser = boolOf(true) { node.isVisibleToUser },
            focused = boolOf { node.isFocused },
            focusable = boolOf { node.isFocusable },
            scrollable = boolOf { node.isScrollable },
            childCount = intOf(0) { node.childCount },
            windowId = windowId,
            packageName = packageName,
        )
    }

    /** 渲染成紧凑、对模型友好的文本；#index 与 occ= 用于消除重复文本歧义。 */
    private fun render(snapshot: ScreenSnapshot): String {
        val out = StringBuilder()
        out.append("#screen nodes=${snapshot.nodes.size} scanned=${snapshot.scanned} ")
            .append("truncated=${snapshot.truncated} windows=${snapshot.windowCount}\n")
        out.append("#hint click: 用 #<index> 精确点击（按 w= 所属窗口定位）；同名文本用 text@<n> 或 occurrence=<n> 指定第 n 个\n")
        out.append("#hint 坐标: tap_xy{x,y} / swipe_xy{x1,y1,x2,y2,duration}，单位为屏幕物理像素，与 bounds 同口径\n")
        if (snapshot.windows.isNotEmpty()) {
            out.append("#windows ")
                .append(snapshot.windows.take(WINDOW_SUMMARY_LIMIT).joinToString("; ") {
                    "${it.windowId}:${it.packageName.ifBlank { "?" }}"
                })
                .append(if (snapshot.windows.size > WINDOW_SUMMARY_LIMIT) " …" else "")
                .append('\n')
        }
        if (snapshot.skippedWindows.isNotEmpty()) {
            out.append("#skipped ")
                .append(snapshot.skippedWindows.take(WINDOW_SUMMARY_LIMIT).joinToString("; ") {
                    "${it.windowId}:${it.packageName.ifBlank { "?" }}=${it.reason}"
                })
                .append('\n')
        }
        val occurrences = HashMap<String, MutableList<Int>>()
        snapshot.nodes.forEach { node ->
            if (node.clickTarget && node.label.isNotBlank()) {
                occurrences.getOrPut(node.label) { ArrayList() }.add(node.index)
            }
        }
        for (node in snapshot.nodes) {
            if (out.length >= MAX_OUTPUT_CHARS) {
                out.append("[truncated: 输出超过 $MAX_OUTPUT_CHARS 字符，剩余节点未展示]\n")
                break
            }
            val label = if (node.label.isNotBlank()) "\"${node.label}\"" else "\"\""
            val occ = occurrences[node.label]?.let { list ->
                if (list.size > 1) " occ=${list.indexOf(node.index) + 1}/${list.size}" else ""
            }.orEmpty()
            out.append("#${node.index} d=${node.depth} p=${node.parentIndex ?: -1} ${node.className} ")
                .append(label).append(" bounds=${node.bounds}").append(occ)
                .append(" flags=[${node.flags}]")
            if (node.windowId >= 0) {
                out.append(" w=${node.windowId}")
                if (node.packageName.isNotBlank()) out.append(" pkg=${node.packageName.take(MAX_PACKAGE_CHARS)}")
            }
            if (node.viewId.isNotBlank()) out.append(" id=${node.viewId}")
            out.append('\n')
        }
        if (snapshot.nodes.isEmpty()) out.append("(当前可访问的窗口中没有可描述的节点)\n")
        return out.toString()
    }

    private fun formatCandidates(nodes: List<ScreenNode>): String = nodes.take(MAX_CANDIDATES).joinToString("; ") {
        "#${it.index} \"${it.label}\" ${it.bounds}"
    }

    private data class WindowOrigin(val windowId: Int, val packageName: String)

    private class WindowRoot(
        val origin: WindowOrigin,
        val info: ScreenWindowInfo,
        val root: AccessibilityNodeInfo,
    )

    private class WindowScan(
        val roots: List<WindowRoot>,
        val skipped: List<ScreenWindowSkip>,
        val systemWindows: List<AccessibilityWindowInfo>,
    )

    /**
     * 遍历"所有可访问的窗口"而非只看当前 App 的 rootInActiveWindow：
     *  - API 30+ 直接以 getWindows()（Kotlin 属性 windows）为权威来源；
     *  - 低版本同样先取 windows（API 21+ 可用），再补 rootInActiveWindow 兜底；
     *  - 按 windowId 排序，使 #index 在 describe / click / input 之间可复现；
     *  - 安全窗口（锁屏 / SystemUI 系统安全层）不读取内容，只记录跳过原因。
     */
    private fun collectWindowRoots(scope: NodeScope): WindowScan {
        val systemWindows: List<AccessibilityWindowInfo> = try {
            windows.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "windows failed: ${e.message}")
            emptyList()
        }
        val roots = ArrayList<WindowRoot>()
        val skipped = ArrayList<ScreenWindowSkip>()
        val seenIds = HashSet<Int>()

        for (window in systemWindows) {
            val windowId = intOf(-1) { window.id }
            var root: AccessibilityNodeInfo? = null
            try { root = scope.track(window.root) } catch (e: Exception) {
                Log.w(TAG, "window.root failed: ${e.message}")
            }
            val packageName = root?.let { nodePackage(it) }.orEmpty()
            val type = intOf(AccessibilityWindowInfo.TYPE_APPLICATION) { window.type }
            val sensitive = sensitiveReason(packageName, type)
            if (sensitive != null) {
                skipped.add(ScreenWindowSkip(windowId, packageName, sensitive))
                continue
            }
            if (root == null) {
                skipped.add(ScreenWindowSkip(windowId, packageName, "窗口 root 不可访问（受系统安全策略或 OEM 限制）"))
                continue
            }
            if ((windowId >= 0 && !seenIds.add(windowId)) || roots.any { it.root === root }) continue
            val bounds = try {
                val r = Rect()
                window.getBoundsInScreen(r)
                ScreenBounds(r.left, r.top, r.right, r.bottom)
            } catch (e: Exception) {
                Log.w(TAG, "window.getBounds failed: ${e.message}")
                null
            }
            val info = ScreenWindowInfo(
                windowId = windowId,
                packageName = packageName,
                type = type,
                active = boolOf { window.isActive },
                focused = boolOf { window.isFocused },
                layer = intOf(0) { window.layer },
                bounds = bounds,
            )
            roots.add(WindowRoot(WindowOrigin(windowId, packageName), info, root))
        }

        // 低版本兜底；同时也覆盖"windows 列表里没有 activeRoot"的 OEM 场景。
        val active = scope.track(safeRoot())
        if (active != null) {
            val activeId = intOf(-1) { active.windowId }
            val already = roots.any { it.root === active || (activeId >= 0 && it.origin.windowId == activeId) }
            if (!already) {
                val packageName = nodePackage(active)
                val sensitive = sensitiveReason(packageName, AccessibilityWindowInfo.TYPE_APPLICATION)
                if (sensitive == null) {
                    if (activeId >= 0) seenIds.add(activeId)
                    roots.add(
                        WindowRoot(
                            WindowOrigin(activeId, packageName),
                            ScreenWindowInfo(activeId, packageName, AccessibilityWindowInfo.TYPE_APPLICATION, true, true, 0, null),
                            active,
                        ),
                    )
                } else {
                    skipped.add(ScreenWindowSkip(activeId, packageName, sensitive))
                }
            }
        }

        roots.sortBy { if (it.origin.windowId >= 0) it.origin.windowId else Int.MAX_VALUE }
        return WindowScan(roots, skipped, systemWindows)
    }

    private fun nodePackage(node: AccessibilityNodeInfo): String = try {
        node.packageName?.toString().orEmpty()
    } catch (e: Exception) {
        ""
    }

    /** 安全策略：锁屏/安全界面与 SystemUI 系统安全层只读跳过，不冒充"没有窗口"。 */
    private fun sensitiveReason(packageName: String, type: Int): String? {
        val p = packageName.lowercase()
        if (p.contains("keyguard") || p.contains("lockscreen") || p.contains("simlock")) {
            return "锁屏/安全界面，跳过"
        }
        if (type == AccessibilityWindowInfo.TYPE_SYSTEM &&
            (p.contains("systemui") || p.contains("trust") || p.contains("security"))
        ) {
            return "系统安全窗口，跳过"
        }
        return null
    }

    /** API 33 起 recycle() 已废弃且由系统托管；低版本仍必须显式回收。 */
    private fun recycleWindows(list: List<AccessibilityWindowInfo>?) {
        if (Build.VERSION.SDK_INT >= 33 || list == null) return
        for (window in list) {
            try { window.recycle() } catch (e: Exception) {
                Log.w(TAG, "window recycle failed: ${e.message}")
            }
        }
    }

    private fun safeRoot(): AccessibilityNodeInfo? = try {
        rootInActiveWindow
    } catch (e: Exception) {
        Log.w(TAG, "rootInActiveWindow failed: ${e.message}")
        null
    }

    private fun safeChild(node: AccessibilityNodeInfo, index: Int): AccessibilityNodeInfo? = try {
        node.getChild(index)
    } catch (e: Exception) {
        Log.w(TAG, "getChild failed: ${e.message}")
        null
    }

    private fun safeFindFocus(scope: NodeScope): AccessibilityNodeInfo? = try {
        findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { scope.track(it) }
            ?: scope.track(safeRoot())
                ?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                ?.let { scope.track(it) }
    } catch (e: Exception) {
        Log.w(TAG, "findFocus failed: ${e.message}")
        null
    }

    private fun safePerform(node: AccessibilityNodeInfo, action: Int, args: Bundle? = null): Boolean = try {
        if (args != null) node.performAction(action, args) else node.performAction(action)
    } catch (e: Exception) {
        Log.w(TAG, "performAction $action failed: ${e.message}")
        false
    }

    // ---- 坐标手势：dispatchGesture 主路径 + 低调的低级注入回退 ----

    /** XML 手势开关常被 OEM 忽略；运行时补一次 serviceInfo，保证 dispatchGesture 可用。 */
    private fun patchGestureCapability(info: AccessibilityServiceInfo): Boolean {
        try {
            val method = AccessibilityServiceInfo::class.java.getMethod("setCanPerformGestures", java.lang.Boolean.TYPE)
            method.invoke(info, true)
            return true
        } catch (e: Exception) {
            Log.w(TAG, "setCanPerformGestures reflection failed: ${e.message}")
        }
        return try {
            val field = AccessibilityServiceInfo::class.java.getDeclaredField("canPerformGestures")
            field.isAccessible = true
            field.setBoolean(info, true)
            true
        } catch (e: Exception) {
            Log.w(TAG, "canPerformGestures field patch failed: ${e.message}")
            false
        }
    }

    private fun gestureCapabilityEnabled(): Boolean {
        val info = serviceInfo ?: return false
        try {
            val method = AccessibilityServiceInfo::class.java.getMethod("canPerformGestures")
            return method.invoke(info) as Boolean
        } catch (e: Exception) {
            Log.w(TAG, "canPerformGestures getter failed: ${e.message}")
        }
        return try {
            val field = AccessibilityServiceInfo::class.java.getDeclaredField("canPerformGestures")
            field.isAccessible = true
            field.getBoolean(info)
        } catch (e: Exception) {
            false
        }
    }

    private fun gestureHandler(): Handler {
        gestureThread?.let { return Handler(it.looper) }
        val thread = HandlerThread("dsh-a11y-gesture").apply { start() }
        gestureThread = thread
        return Handler(thread.looper)
    }

    private fun shutdownGestureThread() {
        gestureThread?.quit()
        gestureThread = null
    }

    private fun displaySize(): Pair<Int, Int> = try {
        val metrics = resources.displayMetrics
        metrics.widthPixels to metrics.heightPixels
    } catch (e: Exception) {
        0 to 0
    }

    private fun coordinateError(points: List<Pair<Int, Int>>): String? {
        val (width, height) = displaySize()
        for ((x, y) in points) {
            if (x < 0 || y < 0) return "坐标 ($x,$y) 不能为负数（单位：屏幕物理像素）"
            if (width > 0 && x >= width) return "坐标 x=$x 超出屏幕宽度 $width px"
            if (height > 0 && y >= height) return "坐标 y=$y 超出屏幕高度 $height px"
        }
        return null
    }

    private fun dispatchCoordinateGesture(
        label: String,
        strokes: List<GestureDescription.StrokeDescription>,
        fallback: () -> ScreenOpResult?,
    ): ScreenOpResult {
        // 不把反射探测到的 capability 当硬门槛：新 API 可能隐藏该字段/方法，
        // 直接 dispatchGesture 让系统给出权威答复，失败再走回退并如实报告。
        val capabilityHint = if (gestureCapabilityEnabled()) "" else "（服务可能未开启 canPerformGestures）"
        val gesture = try {
            GestureDescription.Builder().apply { strokes.forEach { addStroke(it) } }.build()
        } catch (e: Exception) {
            return failure(ScreenOpCode.INVALID_ARGUMENT, "构造手势失败：${e.message ?: e.javaClass.simpleName}；$label 未执行")
        }
        val latch = CountDownLatch(1)
        val outcome = AtomicReference("pending")
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                outcome.set("completed")
                latch.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                outcome.set("cancelled")
                latch.countDown()
            }
        }
        val dispatched = try {
            dispatchGesture(gesture, callback, gestureHandler())
        } catch (e: Exception) {
            Log.w(TAG, "dispatchGesture failed: ${e.message}")
            false
        }
        if (!dispatched) {
            val low = fallback()
            if (low != null) return low
            return failure(ScreenOpCode.ACTION_FAILED, "dispatchGesture 被系统拒绝$capabilityHint；$label 未执行")
        }
        val finished = try {
            latch.await(GESTURE_WAIT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!finished) {
            return failure(
                ScreenOpCode.ACTION_FAILED,
                "$label 已提交但 ${GESTURE_WAIT_MS}ms 内未收到完成/取消回调，无法确认是否生效",
            )
        }
        if (outcome.get() == "cancelled") {
            return failure(ScreenOpCode.ACTION_FAILED, "$label 被系统取消（可能被上层窗口/系统手势拦截），未确认生效")
        }
        return success("已派发 $label（手势完成回调已收到；未复核界面变化）", text = label)
    }

    private fun motionEvent(action: Int, x: Int, y: Int, delayMs: Long): MotionEvent? = try {
        val obtain = MotionEvent::class.java.getMethod(
            "obtain",
            Long::class.javaPrimitiveType, Long::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Float::class.javaPrimitiveType, Float::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        val now = SystemClock.uptimeMillis() + delayMs
        obtain.invoke(null, now, now, action, x.toFloat(), y.toFloat(), 0) as MotionEvent
    } catch (e: Throwable) {
        Log.w(TAG, "MotionEvent.obtain reflection unavailable: ${e.javaClass.simpleName}")
        null
    }

    /**
     * 仅当系统允许时尝试 injectInputEvent（隐藏 API，非系统签名通常会被拒绝）。
     * 返回 null 表示"通道不可用"，由调用方如实报错；绝不把异常包装成成功。
     */
    private fun injectEvents(events: List<MotionEvent>, label: String): ScreenOpResult? = try {
        val inputManager = getSystemService(Context.INPUT_SERVICE) ?: return null
        val eventClass = Class.forName("android.view.InputEvent")
        val method = try {
            inputManager.javaClass.getMethod("injectInputEvent", eventClass, Int::class.javaPrimitiveType)
        } catch (e: NoSuchMethodException) {
            inputManager.javaClass.getDeclaredMethod("injectInputEvent", eventClass, Int::class.javaPrimitiveType)
        }
        method.isAccessible = true
        var accepted = true
        for (event in events) {
            if (method.invoke(inputManager, event, 0) as? Boolean != true) {
                accepted = false
                break
            }
        }
        events.forEach { it.recycle() }
        if (!accepted) failure(ScreenOpCode.ACTION_FAILED, "injectInputEvent 拒绝注入 $label，未确认生效")
        else success("已通过 injectInputEvent 尝试 $label（系统接受注入，未复核界面变化）", text = label)
    } catch (e: Throwable) {
        Log.w(TAG, "injectInputEvent fallback unavailable: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    private fun injectTapFallback(x: Int, y: Int): ScreenOpResult? {
        val down = motionEvent(MotionEvent.ACTION_DOWN, x, y, 0L) ?: return null
        val up = motionEvent(MotionEvent.ACTION_UP, x, y, TAP_DURATION_MS) ?: run {
            down.recycle()
            return null
        }
        return injectEvents(listOf(down, up), "tap($x,$y)")
    }

    private fun injectSwipeFallback(x1: Int, y1: Int, x2: Int, y2: Int, duration: Long): ScreenOpResult? {
        val events = ArrayList<MotionEvent>()
        events.add(motionEvent(MotionEvent.ACTION_DOWN, x1, y1, 0L) ?: return null)
        val steps = 5
        for (i in 1..steps) {
            val fraction = i.toFloat() / steps
            val x = (x1 + (x2 - x1) * fraction).toInt()
            val y = (y1 + (y2 - y1) * fraction).toInt()
            val event = motionEvent(MotionEvent.ACTION_MOVE, x, y, duration * i / steps) ?: run {
                events.forEach { it.recycle() }
                return null
            }
            events.add(event)
        }
        events.add(motionEvent(MotionEvent.ACTION_UP, x2, y2, duration) ?: run {
            events.forEach { it.recycle() }
            return null
        })
        return injectEvents(events, "swipe($x1,$y1→$x2,$y2,$duration ms)")
    }

    // ---- screenOps JSON 参数读取 ----

    private fun intArg(args: JSONObject, vararg keys: String): Int? {
        for (key in keys) {
            if (!args.has(key) || args.isNull(key)) continue
            when (val value = args.opt(key)) {
                is Number -> return value.toInt()
                is String -> value.trim().toIntOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun longArg(args: JSONObject, vararg keys: String): Long? {
        for (key in keys) {
            if (!args.has(key) || args.isNull(key)) continue
            when (val value = args.opt(key)) {
                is Number -> return value.toLong()
                is String -> value.trim().toLongOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun boolArg(args: JSONObject, key: String): Boolean =
        args.has(key) && !args.isNull(key) && args.optBoolean(key)

    private fun firstNonBlankArg(args: JSONObject, vararg keys: String): String? {
        for (key in keys) {
            val value = args.optString(key).trim()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private fun cleanLabel(raw: String): String =
        raw.replace('\n', ' ').replace('\r', ' ').trim().take(MAX_LABEL_CHARS)

    private fun boolOf(default: Boolean = false, block: () -> Boolean): Boolean = try {
        block()
    } catch (e: Exception) {
        default
    }

    private fun intOf(default: Int = 0, block: () -> Int): Int = try {
        block()
    } catch (e: Exception) {
        default
    }

    private fun isStale(snapshot: ScreenSnapshot): Boolean =
        SystemClock.elapsedRealtime() - snapshot.capturedAtMs > SNAPSHOT_TTL_MS

    private fun actionName(action: Int): String = when (action) {
        GLOBAL_ACTION_HOME -> "HOME"
        GLOBAL_ACTION_BACK -> "BACK"
        GLOBAL_ACTION_RECENTS -> "RECENTS"
        GLOBAL_ACTION_POWER_DIALOG -> "POWER_DIALOG"
        GLOBAL_ACTION_NOTIFICATIONS -> "NOTIFICATIONS"
        GLOBAL_ACTION_QUICK_SETTINGS -> "QUICK_SETTINGS"
        else -> "ACTION_$action"
    }

    private fun success(
        message: String,
        text: String? = null,
        node: ScreenNode? = null,
        snapshot: ScreenSnapshot? = null,
        verified: Boolean = false,
    ): ScreenOpResult = ScreenOpResult(true, ScreenOpCode.OK, message, text, node, emptyList(), snapshot, verified)

    private fun failure(
        code: ScreenOpCode,
        message: String,
        candidates: List<ScreenNode> = emptyList(),
    ): ScreenOpResult {
        lastError = "${code.value}: $message"
        // 服务不可用/无窗口时把断连诊断一并回给调用方，AI 可直接给出重连步骤。
        val diag = if (code == ScreenOpCode.SERVICE_UNAVAILABLE || code == ScreenOpCode.NO_WINDOW) {
            diagnosticsJson().toString()
        } else null
        return ScreenOpResult(false, code, message, null, null, candidates, null, false, diag)
    }

    /** 任何执行器异常都不得冒泡到宿主线程，否则会把整个 app 进程带崩、服务随之被系统标记 crashed。 */
    private inline fun guarded(operation: String, block: () -> ScreenOpResult): ScreenOpResult = try {
        block()
    } catch (e: Exception) {
        Log.w(TAG, "$operation failed: ${e.message}", e)
        failure(ScreenOpCode.INTERNAL_ERROR, "$operation 执行异常：${e.javaClass.simpleName}: ${e.message ?: "unknown"}")
    }

    companion object {
        private const val TAG = "DshA11yService"
        private const val MAX_DEPTH = 14
        private const val MAX_SCAN_NODES = 1_200
        private const val MAX_NODES = 400
        private const val MAX_LABEL_CHARS = 120
        private const val MAX_OUTPUT_CHARS = 12_000
        private const val MAX_CANDIDATES = 8
        private const val MAX_PARENT_HOPS = 8
        private const val SNAPSHOT_TTL_MS = 60_000L
        private const val TAP_DURATION_MS = 80L
        private const val DEFAULT_SWIPE_DURATION_MS = 300L
        private const val MIN_SWIPE_DURATION_MS = 50L
        private const val MAX_SWIPE_DURATION_MS = 5_000L
        private const val GESTURE_WAIT_MS = 2_000L
        private const val WINDOW_SUMMARY_LIMIT = 12
        private const val MAX_PACKAGE_CHARS = 48
        private val INDEX_ONLY = Regex("#(\\d+)")
        private val OCCURRENCE_SUFFIX = Regex("(.+)@([1-9]\\d*)")

        // 断连历史落盘：进程被杀后静态字段丢失，但"上次为什么断的"仍要能查到。
        private const val DIAG_PREFS = "dsh_a11y_diag"
        private const val K_CONNECT_COUNT = "connect_count"
        private const val K_DISC_COUNT = "disconnect_count"
        private const val K_INTERRUPT_COUNT = "interrupt_count"
        private const val K_LAST_CONNECT_MS = "last_connect_wall_ms"
        private const val K_LAST_DISC_MS = "last_disconnect_wall_ms"
        private const val K_LAST_DISC_TYPE = "last_disconnect_type"
        private const val K_LAST_DISC_DETAIL = "last_disconnect_detail"
        private const val K_LAST_INTERRUPT_MS = "last_interrupt_wall_ms"
        private const val K_LAST_EVENT_TYPE = "last_event_type"

        @Volatile
        var instance: DshAccessibilityService? = null
            private set

        @Volatile
        private var appContext: Context? = null

        // 事件到达情况只留内存；断连历史才持久化。
        @Volatile
        private var eventCount: Long = 0L

        @Volatile
        private var lastEventAtMs: Long = 0L

        @Volatile
        private var lastEventType: Int = -1

        @Volatile
        private var lastConfigFlags: Int = 0

        @Volatile
        private var lastConfigEventTypes: Int = 0

        @Volatile
        private var lastConfigCanRetrieve: Boolean = false

        /** 反射读取（API 字段名因版本而异）；读不到就如实写 unknown，不猜测。 */
        @Volatile
        private var lastConfigGestureState: String = "unknown"

        /** 服务实例是否真正连接（settings 中已启用但服务 crashed 时会返回 false）。 */
        fun isConnected(): Boolean = instance != null

        /**
         * 本服务是否曾经真正连接过（用户确实手动开启过）。
         *
         * 用于区分两种「不在启用列表里」：
         *  - 从未开启过 → 用户的选择，代码不应擅自开启；
         *  - 曾开启过但被系统摘掉（如 APK 覆盖安装后 system_server 打印
         *    `Ignoring non-encryption-aware service` 并清空启用项）→ 应自愈。
         */
        fun wasEverConnected(context: Context): Boolean {
            val p = context.getSharedPreferences(DIAG_PREFS, Context.MODE_PRIVATE)
            return p.getInt(K_CONNECT_COUNT, 0) > 0
        }

        /**
         * 本服务在 `enabled_accessibility_services` 里使用的组件名。
         * 系统保存的是短横线形式（flattenToShortString），写回时必须用同名，
         * 否则设置项里会多出一条无效记录。
         */
        fun serviceComponentShort(context: Context): String = runCatching {
            ComponentName(context.packageName, DshAccessibilityService::class.java.name).flattenToShortString()
        }.getOrDefault("")

        private fun noteConnect(context: Context) {
            try {
                val p = context.getSharedPreferences(DIAG_PREFS, Context.MODE_PRIVATE)
                p.edit()
                    .putInt(K_CONNECT_COUNT, p.getInt(K_CONNECT_COUNT, 0) + 1)
                    .putLong(K_LAST_CONNECT_MS, System.currentTimeMillis())
                    .putString(K_LAST_EVENT_TYPE, "connect")
                    .apply()
            } catch (e: Exception) {
                Log.w(TAG, "noteConnect failed: ${e.message}")
            }
        }

        private fun noteDisconnect(context: Context, kind: String, detail: String) {
            try {
                val p = context.getSharedPreferences(DIAG_PREFS, Context.MODE_PRIVATE)
                val now = System.currentTimeMillis()
                p.edit()
                    .putInt(K_DISC_COUNT, p.getInt(K_DISC_COUNT, 0) + 1)
                    .putLong(K_LAST_DISC_MS, now)
                    .putString(K_LAST_DISC_TYPE, kind)
                    .putString(K_LAST_DISC_DETAIL, detail.take(200))
                    .putString(K_LAST_EVENT_TYPE, "disconnect:$kind")
                    .apply()
                Log.w(TAG, "disconnect recorded: kind=$kind detail=$detail")
            } catch (e: Exception) {
                Log.w(TAG, "noteDisconnect failed: ${e.message}")
            }
        }

        private fun noteInterrupt(context: Context, detail: String) {
            try {
                val p = context.getSharedPreferences(DIAG_PREFS, Context.MODE_PRIVATE)
                p.edit()
                    .putInt(K_INTERRUPT_COUNT, p.getInt(K_INTERRUPT_COUNT, 0) + 1)
                    .putLong(K_LAST_INTERRUPT_MS, System.currentTimeMillis())
                    .putString(K_LAST_EVENT_TYPE, "interrupt")
                    .putString(K_LAST_DISC_DETAIL, p.getString(K_LAST_DISC_DETAIL, "") + " | interrupt: $detail")
                    .apply()
            } catch (e: Exception) {
                Log.w(TAG, "noteInterrupt failed: ${e.message}")
            }
        }

        private fun noteEvent(type: Int) {
            eventCount++
            lastEventAtMs = System.currentTimeMillis()
            lastEventType = type
        }

        private fun noteConfig(info: AccessibilityServiceInfo) {
            lastConfigFlags = info.flags
            lastConfigEventTypes = info.eventTypes
            lastConfigCanRetrieve = info.canRetrieveWindowContent
            lastConfigGestureState = try {
                val method = AccessibilityServiceInfo::class.java.getMethod("canPerformGestures")
                (method.invoke(info) as Boolean).toString()
            } catch (e: Exception) {
                try {
                    val field = AccessibilityServiceInfo::class.java.getDeclaredField("canPerformGestures")
                    field.isAccessible = true
                    if (field.getBoolean(info)) "true" else "false"
                } catch (e2: Exception) {
                    "unknown"
                }
            }
        }

        /**
         * 结构化诊断，静态可调用：即使 instance 为 null（服务被解绑/进程重启后未重绑定）也能返回
         * 持久化的最近一次解绑时间与原因。建议 LocalDshHost / DeviceCapabilities 把它并入
         * device_capability(status) 的 `accessibilityDiagnostics` 字段。
         */
        fun diagnosticsJsonStatic(): JSONObject {
            val ctx = appContext
            val p = try { ctx?.getSharedPreferences(DIAG_PREFS, Context.MODE_PRIVATE) } catch (_: Exception) { null }
            fun str(key: String, def: String = "none"): String = p?.getString(key, def) ?: def
            fun lng(key: String): Long = p?.getLong(key, 0L) ?: 0L
            fun cnt(key: String): Int = p?.getInt(key, 0) ?: 0
            val now = System.currentTimeMillis()
            val lastDisc = lng(K_LAST_DISC_MS)
            val snap = instance?.lastSnapshot
            val settingsEnabled = ctx?.let { runCatching { AccessibilityState.isEnabledInSettings(it) }.getOrDefault(false) } ?: false
            val masterEnabled = ctx?.let { runCatching { AccessibilityState.isMasterEnabled(it) }.getOrDefault(false) } ?: false
            val j = JSONObject()
                .put("connected", isConnected())
                .put("connectCount", cnt(K_CONNECT_COUNT))
                .put("disconnectCount", cnt(K_DISC_COUNT))
                .put("interruptCount", cnt(K_INTERRUPT_COUNT))
                .put("lastConnectAtMs", lng(K_LAST_CONNECT_MS))
                .put("lastDisconnectType", str(K_LAST_DISC_TYPE))
                .put("lastDisconnectAtMs", lastDisc)
                .put("lastDisconnectAgeMs", if (lastDisc > 0L) now - lastDisc else -1L)
                .put("lastDisconnectDetail", str(K_LAST_DISC_DETAIL, ""))
                .put("lastInterruptAtMs", lng(K_LAST_INTERRUPT_MS))
                .put("lastEventType", str(K_LAST_EVENT_TYPE))
                .put("eventCount", eventCount)
                .put("lastEventAtMs", lastEventAtMs)
                .put("lastEventTypeCode", lastEventType)
                .put("snapshotSummary", if (snap == null) "none" else
                    "${snap.nodes.size} nodes, age=${SystemClock.elapsedRealtime() - snap.capturedAtMs}ms, " +
                        "truncated=${snap.truncated}, scanned=${snap.scanned}, " +
                        "windows=${snap.windows.size}, skipped=${snap.skippedWindows.size}")
                .put("lastError", instance?.lastError ?: "no-instance")
                .put("settingsEnabled", settingsEnabled)
                .put("masterEnabled", masterEnabled)
            j.put("serviceInfo", JSONObject()
                .put("flags", lastConfigFlags)
                .put("eventTypes", lastConfigEventTypes)
                .put("flagReportViewIds", lastConfigFlags and AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS != 0)
                .put("flagRetrieveInteractiveWindows",
                    lastConfigFlags and AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS != 0)
                .put("canRetrieveWindowContent", lastConfigCanRetrieve)
                .put("canPerformGesturesField", lastConfigGestureState)
                .put("dispatchGestureImplemented", true)
                .put("dispatchGestureRuntimeEnabled", lastConfigGestureState == "true"))
            val recommendation = when {
                !settingsEnabled ->
                    "系统无障碍中 DSH 未开启：需用户手动到 设置→无障碍 开启（代码不能静默启用）"
                !isConnected() ->
                    "系统设置显示已启用但服务实例未连接：请到 设置→无障碍 关闭再打开 DSH，或重启应用；" +
                        "反复断连时检查 OEM 电池优化/自启动限制"
                j.optLong("lastDisconnectAgeMs") in 0L..300_000L ->
                    "近期发生过解绑（${j.optString("lastDisconnectType")}）：${j.optString("lastDisconnectDetail")}"
                else -> "连接正常"
            }
            return j.put("recommendation", recommendation)
        }
    }
}
