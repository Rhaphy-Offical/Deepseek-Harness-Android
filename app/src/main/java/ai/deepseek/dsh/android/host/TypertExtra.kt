package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject

/**
 * DSH 已有、但本 Kotlin 宿主没有真实 Cordis 插件树时的 typert RPC 补齐。
 *
 * 所有返回值都严格匹配 `assets/plugins/@deepseek-ai/dsh-api-remotes/client.js`
 * 中对应描述符的 result schema（并用 `assets/dsh-rpc.json` golden 校验过形状）：
 * 能真实回答的（assets/plugins 扫描、pluginInventory/list）就真实回答，
 * 其余一律给出**明确、合法、非伪装**的降级结果，绝不静默挂起或伪造“运行成功”。
 *
 * 本类不自行注册路由、不修改 [LocalDshHost]；是否接入由调用方决定。
 * 所有方法无实例可变状态，可安全地被多个 RPC 线程并发调用。
 */
internal class TypertExtra(
    private val host: LocalDshHost,
    private val engine: DshHostEngine,
) {

    fun supports(method: String): Boolean = method in SUPPORTED

    fun handle(method: String, args: JSONObject): Any? = when (method) {
        // ---- dynamicCordisRunner（12 个）----
        "dynamicCordisRunner/getClientCode" -> getClientCode(args)
        "dynamicCordisRunner/inventory" -> inventory()
        "dynamicCordisRunner/invoke" -> invoke()
        "dynamicCordisRunner/reportClientGuardFailure" -> JSONObject.NULL
        "dynamicCordisRunner/reportRenderFailure" -> JSONObject.NULL
        "dynamicCordisRunner/resolveInspectQuery" -> notAccepted()
        "dynamicCordisRunner/resolveRequestRun" -> notAccepted()
        "dynamicCordisRunner/runHostHalf" -> runHostHalf()
        "dynamicCordisRunner/settleUserRun" -> settleUserRun()
        "dynamicCordisRunner/stopFromPanel" -> panelFailure()
        "dynamicCordisRunner/syncInspectManifest" -> JSONObject.NULL
        "dynamicCordisRunner/undefineFromPanel" -> panelFailure()

        // ---- pluginInventory（bundle 中只有 list 这一个描述符）----
        "pluginInventory/list" -> engine.handle("pluginInventory/list", args)

        else -> throw DshHostEngine.RpcException("UNSUPPORTED", "no extra typert route for $method")
    }

    /**
     * result: `{code,name,pluginId,packageId,pluginRunId}`。
     * 没有可提供的客户端源码，code 明确返回空串、name 明确标注不可用；
     * 三个 id 原样回显，便于客户端定位失败的动态运行，而不是误以为拿到了有效代码。
     */
    private fun getClientCode(args: JSONObject): JSONObject = JSONObject()
        .put("code", "")
        .put("name", "unsupported-on-android")
        .put("pluginId", args.optString("pluginId"))
        .put("packageId", args.optString("packageId"))
        .put("pluginRunId", args.optString("pluginRunId"))

    /**
     * result: 动态插件数组。这里返回 APK `assets/plugins` 的真实扫描结果
     * （复用引擎已有的插件清单实现），字段按 schema 收敛：无 Cordis 包树，
     * 因此 packages 为空数组，也不虚构 activeRun/latestRun。
     */
    private fun inventory(): JSONArray {
        val out = JSONArray()
        val snapshot = try {
            engine.handle("pluginInventory/list", JSONObject()) as? JSONObject
        } catch (_: Exception) {
            null
        } ?: return out
        val entries = snapshot.optJSONArray("entries") ?: return out
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val moduleName = entry.optString("moduleName").ifBlank { entry.optString("entryId") }
            if (moduleName.isBlank()) continue
            out.put(JSONObject()
                .put("pluginId", moduleName)
                .put("agentId", "")
                .put("packages", JSONArray()))
        }
        return out
    }

    /**
     * result 失败分支为 `{ok:false,code,message,stack?}`。
     * 没有插件运行时，code 用枚举中最贴切的 `plugin-not-running`；
     * 用户可见原因写明 unsupported-on-android，避免被当成方法自身的业务错误。
     */
    private fun invoke(): JSONObject = JSONObject()
        .put("ok", false)
        .put("code", "plugin-not-running")
        .put("message", "unsupported-on-android: 没有 Cordis 动态插件运行时")

    /** result 失败分支为 `{ok:false,message,stack?}`（无 code 字段）。 */
    private fun runHostHalf(): JSONObject = JSONObject()
        .put("ok", false)
        .put("message", "unsupported-on-android: 无法启动 host half（无 Cordis 插件树）")

    /** result 失败分支为 `{ok:false,reason,message,stack?}`。 */
    private fun settleUserRun(): JSONObject = JSONObject()
        .put("ok", false)
        .put("reason", "plugin-missing")
        .put("message", "unsupported-on-android: 无法结算动态运行（无 Cordis 插件树）")

    /** stopFromPanel / undefineFromPanel 的失败分支均为 `{ok:false,reason,message}`。 */
    private fun panelFailure(): JSONObject = JSONObject()
        .put("ok", false)
        .put("reason", "plugin-missing")
        .put("message", "unsupported-on-android: 无 Cordis 插件面板状态可变更")

    /**
     * resolve* 的 result 只有 `{accepted:boolean}`。
     * 本宿主不会发起 Cordis 的 inspect/run 请求，因此没有可兑现的 pending 决议；
     * 返回 accepted:false 是显式的“未受理”，不是成功。
     */
    private fun notAccepted(): JSONObject = JSONObject().put("accepted", false)

    companion object {
        private val SUPPORTED = setOf(
            "dynamicCordisRunner/getClientCode",
            "dynamicCordisRunner/inventory",
            "dynamicCordisRunner/invoke",
            "dynamicCordisRunner/reportClientGuardFailure",
            "dynamicCordisRunner/reportRenderFailure",
            "dynamicCordisRunner/resolveInspectQuery",
            "dynamicCordisRunner/resolveRequestRun",
            "dynamicCordisRunner/runHostHalf",
            "dynamicCordisRunner/settleUserRun",
            "dynamicCordisRunner/stopFromPanel",
            "dynamicCordisRunner/syncInspectManifest",
            "dynamicCordisRunner/undefineFromPanel",
            "pluginInventory/list",
        )
    }
}
