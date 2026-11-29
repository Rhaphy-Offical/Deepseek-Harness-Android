package ai.deepseek.dsh.android.host

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 插件与技能管理（桌面 DSH `plugin_manager` / `plugin_market` / `cordis_inspect` / `skill` 的 Android 适配）。
 *
 * Android 构建没有真实的 Cordis 插件树、fiber 或包管理器；随 APK 打包的
 * `assets/plugins/<module>/client.js` 是唯一的插件清单。启用状态写入 SharedPreferences 并在重启后保留，
 * `fiberPhase` 只表达本地状态（启用为 `active`，禁用为 `pending`），不代表运行中的 Cordis fiber。
 * 插件市场与运行时检查明确返回不可用，不伪装远程能力。
 *
 * 技能从工作区 `.dsh/skills` 与 `.agents/skills` 下的 `SKILL.md` 读取，元数据取自 YAML frontmatter。
 */
class PluginManager(
    private val context: Context,
    private val workspacePath: () -> String,
) {

    private data class BundledPlugin(
        val entryId: String,
        val moduleName: String,
        val packageName: String,
        val scope: String?,
        val assetPath: String,
    )

    private data class SkillEntry(
        val name: String,
        val description: String,
        val whenToUse: String?,
        val content: String,
    )

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    private val bundledPlugins: List<BundledPlugin> by lazy { discoverBundledPlugins() }

    /** APK assets 在运行时不变：扫描带 `client.js` 的插件目录，按 entryId 稳定排序。 */
    private fun discoverBundledPlugins(): List<BundledPlugin> {
        val found = mutableListOf<BundledPlugin>()
        fun walk(prefix: String, depth: Int) {
            if (depth > 5) return
            val names = try { context.assets.list(prefix) } catch (e: Exception) { null } ?: return
            for (name in names) {
                val path = if (prefix.isEmpty()) name else "$prefix/$name"
                val children = try { context.assets.list(path) } catch (e: Exception) { null } ?: continue
                if (children.contains("client.js")) {
                    val moduleName = path.removePrefix("plugins/")
                    val segments = moduleName.split('/')
                    val scope = segments.getOrNull(segments.size - 2)?.takeIf { it.startsWith("@") }
                    found += BundledPlugin(
                        entryId = moduleName,
                        moduleName = moduleName,
                        packageName = segments.last(),
                        scope = scope,
                        assetPath = path,
                    )
                } else {
                    walk(path, depth + 1)
                }
            }
        }
        walk("plugins", 0)
        return found.sortedBy { it.entryId }
    }

    private fun stateKey(entryId: String): String = "enabled:$entryId"

    /**
     * 「内置插件」设置卡片快照的 UI 状态键。与 [stateKey] 分开存放：
     * 29 个会话插件条目来自 Agent 预设快照，不是 [bundledPlugins] 的 asset entryId，
     * 也不能据此声称真正停掉了 VFS 内的 fiber。这里只持久化用户在卡片上的选择，
     * 重载/重启后由面板读回并显示在 chip 上；真实停用 overlay 仍走恢复中心。
     */
    private fun uiStateKey(entryId: String): String = "ui-builtin-enabled:$entryId"

    private fun isEnabled(entryId: String): Boolean = prefs.getBoolean(stateKey(entryId), true)

    /** 读取设置面板卡片快照的启用状态；未设置返回 null（由 UI 用自己的默认值）。 */
    fun uiStates(ids: JSONArray): JSONObject = JSONObject().also { out ->
        for (i in 0 until ids.length()) {
            val id = ids.optString(i)
            if (id.isNotBlank() && prefs.contains(uiStateKey(id))) {
                out.put(id, prefs.getBoolean(uiStateKey(id), true))
            }
        }
    }

    /** 持久化一张内置插件卡片的启用状态；只影响 UI 快照，不启动/停止任何 fiber。 */
    fun setUiState(entryId: String, enabled: Boolean): JSONObject {
        if (entryId.isBlank()) {
            return JSONObject().put("ok", false).put("error", "缺少插件 id")
        }
        prefs.edit().putBoolean(uiStateKey(entryId), enabled).commit()
        return JSONObject()
            .put("ok", true)
            .put("id", entryId)
            .put("enabled", enabled)
            .put("persisted", true)
            .put("effect", "ui-state-only")
            .put("note", "仅持久化设置面板卡片状态；不会停止 VFS 内的插件。用户安装的插件请用删除/恢复入口。")
    }

    private fun pluginRow(plugin: BundledPlugin): JSONObject {
        val enabled = isEnabled(plugin.entryId)
        return JSONObject()
            .put("entryId", plugin.entryId)
            .put("moduleName", plugin.moduleName)
            .put("name", plugin.packageName)
            .put("scope", plugin.scope ?: JSONObject.NULL)
            .put("enabled", enabled)
            .put("fiberPhase", if (enabled) "active" else "pending")
            .put("kind", "asset-plugin")
            .put("assetPath", plugin.assetPath)
    }

    /** [{entryId, moduleName, name, scope, enabled, fiberPhase, kind, assetPath}, ...] */
    fun inventory(): JSONArray = JSONArray().also { out ->
        bundledPlugins.forEach { out.put(pluginRow(it)) }
    }

    /**
     * 持久化单个打包插件的启用状态；未知 entryId 返回 found=false + error，不创建隐式条目。
     * `effect=local-state-only` 明确指出没有真实 fiber 被启动或停止。
     */
    fun setEnabled(entryId: String, enabled: Boolean): JSONObject {
        val plugin = bundledPlugins.firstOrNull { it.entryId == entryId }
            ?: return JSONObject()
                .put("entryId", entryId)
                .put("found", false)
                .put("enabled", false)
                .put("fiberPhase", JSONObject.NULL)
                .put("error", "未知插件 entryId：$entryId；先用 plugin_inventory 获取准确 id")
        prefs.edit().putBoolean(stateKey(entryId), enabled).commit()
        return pluginRow(plugin)
            .put("found", true)
            .put("persisted", true)
            .put("effect", "local-state-only")
            .put("note", "此 Android 构建没有真实 Cordis fiber；状态已持久化，仅由 plugin_inventory/describe 反映。")
    }

    /** 单个打包插件的详情；未知 entryId 时 fiberPhase 为 null。 */
    fun describe(entryId: String): JSONObject {
        val plugin = bundledPlugins.firstOrNull { it.entryId == entryId }
            ?: return JSONObject()
                .put("entryId", entryId)
                .put("fiberPhase", JSONObject.NULL)
                .put("error", "未知插件 entryId：$entryId")
        return pluginRow(plugin)
            .put("description", "Packaged DSH Web client module: ${plugin.assetPath}")
            .put("runtime", "android-asset-bundle")
            .put("marketAvailable", false)
            .put("availableActions", JSONArray().put("enable").put("disable"))
            .put("note", "没有可热加载的 Cordis fiber，也没有安装/更新/市场；仅本地启用状态可持久化。")
    }

    /** [{name, description, whenToUse?, modelInvocable}, ...]，按名称排序并去重。 */
    fun skills(): JSONArray = JSONArray().also { out ->
        loadSkills().forEach { skill ->
            val row = JSONObject()
                .put("name", skill.name)
                .put("description", skill.description)
                .put("modelInvocable", true)
            if (skill.whenToUse != null) row.put("whenToUse", skill.whenToUse)
            out.put(row)
        }
    }

    /** 返回去掉 YAML frontmatter 后的 SKILL.md 正文；未找到返回 null。名称按精确匹配，不拼接路径。 */
    fun readSkill(name: String): String? = loadSkills().firstOrNull { it.name == name }?.content

    private fun loadSkills(): List<SkillEntry> {
        val base = File(workspacePath())
        val seen = HashSet<String>()
        val out = mutableListOf<SkillEntry>()
        for (relative in listOf(".dsh/skills", ".agents/skills")) {
            val children = File(base, relative).listFiles() ?: continue
            for (child in children.sortedBy { it.name }) {
                val file = when {
                    child.isDirectory -> File(child, "SKILL.md")
                    child.isFile && child.name.equals("SKILL.md", ignoreCase = true) -> child
                    else -> null
                } ?: continue
                if (!file.isFile) continue
                val raw = try { file.readText() } catch (e: Exception) { continue }
                val meta = frontmatter(raw)
                val name = meta["name"]?.takeIf { it.isNotBlank() } ?: child.nameWithoutExtension
                if (!seen.add(name)) continue
                val whenToUse = meta["whenToUse"]?.takeIf { it.isNotBlank() }
                    ?: meta["when_to_use"]?.takeIf { it.isNotBlank() }
                out += SkillEntry(name, meta["description"]?.trim() ?: "", whenToUse, skillBody(raw))
            }
        }
        return out.sortedBy { it.name }
    }

    /** 读取首部 `---` 之间的简单 YAML 键值；支持引号与 `|`/`>` 块标量。 */
    private fun frontmatter(raw: String): Map<String, String> {
        val lines = raw.removePrefix("\uFEFF").lineSequence().toList()
        if (lines.firstOrNull()?.trim() != "---") return emptyMap()
        val meta = LinkedHashMap<String, String>()
        var i = 1
        while (i < lines.size && lines[i].trim() != "---") {
            val line = lines[i]
            val colon = line.indexOf(':')
            if (colon > 0 && !line[0].isWhitespace()) {
                val key = line.substring(0, colon).trim()
                val value = line.substring(colon + 1).trim()
                if (value == "|" || value == ">") {
                    val parts = mutableListOf<String>()
                    var j = i + 1
                    while (j < lines.size && (lines[j].isBlank() || lines[j][0].isWhitespace())
                        && lines[j].trim() != "---"
                    ) {
                        parts += lines[j].trim()
                        j++
                    }
                    meta[key] = parts.joinToString("\n")
                    i = j
                    continue
                }
                meta[key] = unquoteYaml(value)
            }
            i++
        }
        return meta
    }

    private fun unquoteYaml(value: String): String {
        val v = value.trim()
        if (v.length >= 2 &&
            ((v.first() == '"' && v.last() == '"') || (v.first() == '\'' && v.last() == '\''))
        ) {
            return v.substring(1, v.length - 1).replace("\\n", "\n")
        }
        return v
    }

    private fun skillBody(raw: String): String {
        val lines = raw.removePrefix("\uFEFF").lineSequence().toList()
        if (lines.firstOrNull()?.trim() != "---") return raw.trim()
        val end = (1 until lines.size).firstOrNull { lines[it].trim() == "---" } ?: return raw.trim()
        return lines.drop(end + 1).joinToString("\n").trim()
    }

    /** OpenAI function calling 定义：`plugin_inventory` / `plugin_toggle` / `skill_list` / `skill_read`。 */
    fun schemas(): JSONArray = JSONArray()
        .put(functionTool(
            "plugin_inventory",
            "List DSH plugins bundled in this Android build with their persisted enabled state and fiberPhase. Call this before plugin_toggle to get exact entryId values.",
            objectParams(JSONObject())))
        .put(functionTool(
            "plugin_toggle",
            "Enable or disable a bundled DSH plugin by entryId. The choice persists across app restarts. This build has no live Cordis fiber, so the flag only changes the locally reported state.",
            objectParams(
                JSONObject()
                    .put("entryId", strProp("Exact entryId from plugin_inventory"))
                    .put("enabled", boolProp("true to enable, false to disable")),
                JSONArray().put("entryId").put("enabled"))))
        .put(functionTool(
            "skill_list",
            "List skills in the workspace (.dsh/skills and .agents/skills) with name, description, optional whenToUse and modelInvocable.",
            objectParams(JSONObject())))
        .put(functionTool(
            "skill_read",
            "Read the full instructions of a named workspace skill. Call skill_list first for exact names.",
            objectParams(
                JSONObject().put("name", strProp("Exact skill name from skill_list")),
                JSONArray().put("name"))))

    private fun functionTool(name: String, description: String, parameters: JSONObject): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", description).put("parameters", parameters))

    private fun objectParams(properties: JSONObject, required: JSONArray = JSONArray()): JSONObject =
        JSONObject().put("type", "object").put("properties", properties).put("required", required)

    private fun strProp(description: String): JSONObject =
        JSONObject().put("type", "string").put("description", description)

    private fun boolProp(description: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", description)

    /** 工具结果文本；只处理本地能力，市场与 Cordis 检查返回明确的不可用说明。 */
    fun handle(toolName: String, args: JSONObject): String = when (toolName) {
        "plugin_inventory" -> inventory().toString(2)
        "plugin_toggle" -> setEnabled(args.optString("entryId"), args.optBoolean("enabled")).toString(2)
        "plugin_manager" -> handlePluginManager(args)
        "plugin_market" -> MARKET_UNAVAILABLE
        "cordis_inspect" -> "$CORDIS_UNAVAILABLE\n${inventory().toString(2)}"
        "skill_list" -> skills().toString(2)
        "skill_read", "skill" -> {
            val name = args.optString("name")
            readSkill(name)?.ifBlank { "技能 $name 的 SKILL.md 为空" }
                ?: "未找到技能：$name。先调用 skill_list 获取准确名称。"
        }
        else -> "未知工具：$toolName。支持：plugin_inventory、plugin_toggle、plugin_manager、plugin_market、cordis_inspect、skill_list、skill_read。"
    }

    /** 桌面 `plugin_manager` 的 action 形状；安装/版本豁免等能力在本构建不存在。 */
    private fun handlePluginManager(args: JSONObject): String {
        val action = args.optString("action").ifBlank { "list_plugins" }
        return when (action) {
            "list_plugins", "list" -> inventory().toString(2)
            "set_plugin", "set" -> {
                val target = args.optString("target").ifBlank { args.optString("entryId") }
                when {
                    target.isBlank() -> "缺少 target（plugin entryId）；先调用 plugin_inventory 获取准确 id。"
                    !args.has("enabled") -> "缺少 enabled 布尔字段；请显式指定 true 或 false。"
                    else -> setEnabled(target, args.optBoolean("enabled")).toString(2)
                }
            }
            "list_bundles" -> "此 Android 构建没有可安装的 bundle：只有随 APK 打包的插件。请用 list_plugins / plugin_inventory 查看。"
            "install_bundle", "remove_bundle", "list_version_exemptions", "set_version_exemption" -> MARKET_UNAVAILABLE
            else -> "未知 plugin_manager action：$action。支持：list_plugins、set_plugin；其余操作在此构建不可用。"
        }
    }

    companion object {
        private const val PREFS_NAME = "dsh_android_plugin_manager"
        private const val MARKET_UNAVAILABLE =
            "插件市场不可用：此 Android 构建没有配置市场索引，也没有 npm/pnpm 远程安装能力，无法搜索、安装或更新插件。" +
                "随 APK 打包的插件请用 plugin_inventory 查看，本地启用/禁用请用 plugin_toggle。"
        private const val CORDIS_UNAVAILABLE =
            "Cordis 运行时不可用：此 Android 构建没有真实插件 fiber 或服务注册表，无法检查 provider/method 或调用运行时 API。" +
                "以下是只读的打包插件清单："
    }
}
