package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 设备端插件市场索引源的持久化存储。
 *
 * 只写入应用私有 SharedPreferences，不碰仓库文件与 SAF 工作区，因此不受工作区是否选择、
 * content:// 目录是否文件支持等条件影响；应用卸载前一直有效。
 * 存储内容是用户显式添加的索引源数组，每项为 `{id,url,type,enabled}`。
 * 固定的 `device://plugin-overlays` 目录不在这里存储：它由 Worker 侧在 `listIndexes` 时合成，
 * 因此天然只读——即便客户端提交一个不包含它的列表，下一帧仍会重新出现。
 */
class MarketIndexStore(context: Context) {

    private val prefs = (context.applicationContext ?: context)
        .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** @returns 已保存的用户索引源，按显示顺序。 */
    fun list(): JSONArray = read()

    /**
     * 用给定 URL 列表整体替换用户索引源。
     * 已存在的 URL 保留原 id；新 URL 分配递增 id。`enabled` 恒为 true（当前 UI 无逐源开关）。
     * 使用同步 commit，确保紧随其后的读取能看到本次写入。
     * @param urls 规范化后的 HTTP(S) 索引源 URL 数组。
     * @returns 最终保存的源数组，供调用方回传给 Worker。
     */
    fun set(urls: JSONArray): JSONArray {
        val byUrl = LinkedHashMap<String, JSONObject>()
        var nextId = 1
        val current = read()
        for (i in 0 until current.length()) {
            val item = current.optJSONObject(i) ?: continue
            val url = item.optString("url", "")
            if (url.isEmpty()) continue
            byUrl[url] = item
            val id = item.optString("id", "").toIntOrNull() ?: 0
            if (id >= nextId) nextId = id + 1
        }
        val result = JSONArray()
        for (i in 0 until urls.length()) {
            val url = urls.optString(i, "").trim()
            if (url.isEmpty()) continue
            val existing = byUrl[url]
            if (existing != null) {
                result.put(existing)
                continue
            }
            result.put(
                JSONObject()
                    .put("id", nextId.toString())
                    .put("url", url)
                    .put("type", typeOf(url))
                    .put("enabled", true),
            )
            nextId++
        }
        prefs.edit().putString(KEY_SOURCES, result.toString()).commit()
        return result
    }

    private fun read(): JSONArray {
        val raw = prefs.getString(KEY_SOURCES, null) ?: return JSONArray()
        return try {
            JSONArray(raw)
        } catch (_: Exception) {
            // 损坏的旧数据按空列表处理；下次 set 会覆盖它。
            JSONArray()
        }
    }

    private fun typeOf(url: String): String =
        if (url.startsWith("git+", ignoreCase = true)) "git" else "http"

    companion object {
        private const val PREFS_NAME = "dsh_market_indexes"
        private const val KEY_SOURCES = "sources"
    }
}
