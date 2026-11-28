package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 桌面端 DSH 提供、Android 设备宿主无法等价实现的一组工具的显式降级层。
 *
 * 依据 docs/tool-catalog.md:26-27,39-40,50-51：workflow、ralph、present、
 * office_convert / office_recalculate / office_render、load_workspace_dependencies、
 * enter_worktree / exit_worktree 依赖桌面端的 workflowEngine、Office Kit、
 * 捆绑 Python 与 worktree seam。本类不伪造这些能力：除 [present] 做最小文件落盘外，
 * 其余调用一律返回“不可用 + 原因 + 桌面端等价路径 + 下一步”，并且不修改任何状态。
 *
 * 仅依赖 org.json 与 JDK；所有文本结果都以纯文本返回给模型。
 */
class WorkflowTools {

    /**
     * 工作区根目录提供者。接入时由宿主注入 `workflowTools.workspacePath = { workspacePath() }`；
     * 默认值与 DshHostEngine 的工作区回退目录一致。
     */
    var workspacePath: () -> String = { "/storage/emulated/0" }

    /** OpenAI function calling 定义数组，可直接追加到 DshHostEngine.toolSchemas()。 */
    fun schemas(): JSONArray = JSONArray()
        .put(fn("workflow",
            "【Android 不可用】桌面端用 JavaScript 脚本经 agent()/pipeline()/parallel() 编排大量子代理；本机没有 workflowEngine 与这些脚本钩子，只有 run_code 的普通 JS 运行时和单个 subagent 工具。调用只会返回降级说明，不会执行脚本。改用 subagent 逐个委派，或用 run_code 做不涉及多代理 fan-out 的纯 JS 批处理。",
            props(
                "script" to str("Plain JavaScript workflow body (desktop only; not executed on Android)"),
                "meta" to obj("Workflow identity: name, description, whenToUse, phases"),
                "args" to obj("JSON input exposed as the script's args global"),
                "run_in_background" to bool("Desktop-only background job flag")),
            req("script", "meta")))
        .put(fn("ralph",
            "【Android 不可用】桌面端 Ralph 用 workflowEngine 逐轮启动全新子代理并只跨轮传递结构化报告；本机没有工作流引擎，subagent 只提供单次委派。调用只会返回降级说明。改用 subagent 做一次独立委派并手工迭代；同一会话的长期工作改用目标工具，不要把单次委派冒充 Ralph 循环完成。",
            props(
                "objective" to str("Immutable completion objective"),
                "maxRounds" to num("Optional positive round cap")),
            req("objective")))
        .put(fn("present",
            "Android 最小实现：把 text/markdown 写入工作区 .dsh-extra/present-<时间戳>.md 并返回路径；files 参数只生成清单，不复制文件、也没有桌面端 deliverables UI/Session 卡片。请在最终回复中同时贴出返回路径让用户自行打开。",
            props(
                "text" to str("Text to save as the deliverable markdown file"),
                "markdown" to str("Alias of text"),
                "content" to str("Alias of text"),
                "body" to str("Alias of text"),
                "files" to arr("Existing files to list; each item has path and optional description",
                    JSONObject().put("type", "object")
                        .put("properties", JSONObject()
                            .put("path", str("Path of an existing file"))
                            .put("description", str("Short description for the user")))
                        .put("required", JSONArray().put("path")))),
            req()))
        .put(fn("office_convert",
            "【Android 不可用】桌面端依赖 LibreOffice Kit（ctx.officeKit）转换 doc/docx/xls/xlsx/ppt/pptx；本机未安装且无法运行 Office 引擎，调用只会返回降级说明。改用 document_text 提取文本，再用 write 或 run_code 生成 md/csv/html；真实 Office 格式请到桌面端转换。",
            props(
                "input" to str("Source Office document path"),
                "format" to str("Target format: pdf|docx|odt|txt|xlsx|ods|csv|pptx|odp")),
            req("input", "format")))
        .put(fn("office_recalculate",
            "【Android 不可用】桌面端依赖 LibreOffice Kit 重算表格公式；本机没有电子表格引擎，调用只会返回降级说明。改用 document_text 读取单元格，在 run_code 中用 csv/stats 库手工计算，再用 write 输出 CSV；不要声称公式已被引擎重算。",
            props(
                "input" to str("Source workbook path (xls/xlsx/ods)"),
                "format" to str("Output workbook format: xlsx|ods")),
            req("input", "format")))
        .put(fn("office_render",
            "【Android 不可用】桌面端依赖 LibreOffice Kit 渲染并回灌图片附件；本机不能把文档页、幻灯片或工作表区域栅格化为图片，调用只会返回降级说明。改用 document_text 读内容，已有图片用 image_transform/image_info 处理。",
            props(
                "input" to str("Document or PDF path"),
                "pages" to arr("One-based pages or slides to render", JSONObject().put("type", "integer")),
                "sheet" to str("Worksheet name for spreadsheets"),
                "range" to str("A1 range, requires sheet"),
                "dpi" to JSONObject().put("type", "integer").put("description", "Render resolution")),
            req("input")))
        .put(fn("load_workspace_dependencies",
            "【Android 不可用】桌面端返回捆绑 Python 及 numpy/pandas/python-docx/python-pptx/openpyxl/Pillow/lxml/XlsxWriter 与 Node/pnpm 路径；本机没有 Python 解释器也没有这些库，调用只会返回降级说明。改用 run_code 的 JS 引擎：__dsh.libs.list() 查看内置库、npm.install 安装 JS 等价库；不要按桌面 Python 路径写脚本。",
            props(), req()))
        .put(fn("enter_worktree",
            "【Android 不可用】桌面端通过 ctx.worktrees 在 Git worktree 池间切换会话工作目录；本机没有 worktree seam，也无法改变会话工作区，调用只会返回降级说明。若需分支隔离，用 bash 手工执行 git checkout -b 或 git worktree add，并在回复中说明会话工作区未改变。",
            props(
                "name" to str("Worktree / branch name (desktop only)"),
                "from" to str("Local commit, branch or tag to start from")),
            req()))
        .put(fn("exit_worktree",
            "【Android 不可用】桌面端把会话从 worktree 切回源 checkout；本机没有可退出的 worktree 会话状态，调用只会返回降级说明。若之前用 bash 手工创建过 worktree，用 bash git worktree remove / git checkout 自行清理；本次调用不改变任何目录。",
            props(), req()))

    /** 返回给模型的纯文本结果；降级文本一律说明未执行、未修改任何状态。 */
    fun handle(name: String, args: JSONObject): String = when (name) {
        "present" -> present(args)
        "workflow" -> degraded(
            name,
            "Android 宿主没有 workflowEngine，也没有 agent()/pipeline()/parallel() 脚本钩子；设备端 run_code 只执行普通 JS，不能大规模编排子代理。",
            "@deepseek-ai/dsh-tool-workflow → packages/workflow/tool-workflow/src/index.ts（docs/tool-catalog.md:51）",
            "用现有 subagent 工具逐个委派；若只是纯 JS 批处理（不涉及多代理），用 run_code。不要把本结果当作脚本已运行。"
        )
        "ralph" -> degraded(
            name,
            "Android 宿主没有 workflowEngine，无法逐轮启动全新子代理并只跨轮传递结构化报告；subagent 只提供单次委派。",
            "@deepseek-ai/dsh-tool-ralph → packages/experimental/tool-ralph/src/index.ts（docs/tool-catalog.md:40）",
            "用 subagent 做一次独立委派；需要多轮时由你按轮次手工重复并把上一轮结论写进新 prompt。同一会话的长期工作用 create_goal/update_goal 类目标工具。"
        )
        "office_convert" -> degraded(
            name,
            "Office 转换需要 LibreOffice Kit（ctx.officeKit）；Android 设备未安装且无法运行 Office 引擎。",
            "@deepseek-ai/dsh-tool-office → packages/document/tool-office/src/index.ts（docs/tool-catalog.md:26）",
            "用 document_text 提取 docx/txt/md/csv 文本，再用 write 或 run_code 生成 md/csv/html 文本交付；真实 Office 格式请让用户到桌面端转换。"
        )
        "office_recalculate" -> degraded(
            name,
            "表格公式重算需要 LibreOffice Kit；Android 设备没有电子表格计算引擎。",
            "@deepseek-ai/dsh-tool-office → packages/document/tool-office/src/index.ts（docs/tool-catalog.md:26）",
            "用 document_text 读取单元格内容，在 run_code 中用 csv/stats 库手工计算公式，再用 write 输出 CSV；不要声称公式已被引擎重算。"
        )
        "office_render" -> degraded(
            name,
            "文档/幻灯片/工作表渲染需要 LibreOffice Kit 与图片附件回灌；Android 设备不能把文档页栅格化为图片。",
            "@deepseek-ai/dsh-tool-office → packages/document/tool-office/src/index.ts（docs/tool-catalog.md:26）",
            "用 document_text 读取内容；已有图片用 image_transform/image_info 处理。本机无法生成文档页面截图。"
        )
        "load_workspace_dependencies" -> degraded(
            name,
            "桌面端该工具返回捆绑 Python 与 numpy/pandas/python-docx/python-pptx/openpyxl/Pillow/lxml/XlsxWriter 及 Node/pnpm 路径；Android 没有 Python 解释器，也不捆绑这些库。",
            "@deepseek-ai/dsh-tool-workspace-dependencies → packages/skill/tool-workspace-dependencies/src/index.ts（docs/tool-catalog.md:52）",
            "改用 run_code 的 JS 引擎：__dsh.libs.list() 查看内置库，npm.install 安装 JS 等价库（csv/stats/html）；不要按桌面 Python 路径写脚本，也不要假设 pandas/python-docx 可用。"
        )
        "enter_worktree" -> degraded(
            name,
            "Git worktree 池与会话工作目录切换由桌面端 ctx.worktrees 提供；Android 宿主没有该 seam，无法进入 worktree 或改变会话工作区。",
            "@deepseek-ai/dsh-experimental-tool-worktree → packages/experimental/tool-worktree/src/index.ts（docs/tool-catalog.md:50）",
            "若需分支隔离，用 bash 手工执行 git checkout -b 或 git worktree add；这不会切换会话工作区，请在回复中向用户说明，不要声称已进入 worktree。"
        )
        "exit_worktree" -> degraded(
            name,
            "退出 worktree 依赖桌面端会话中记录的来源 checkout；Android 宿主没有可退出的 worktree 会话状态。",
            "@deepseek-ai/dsh-experimental-tool-worktree → packages/experimental/tool-worktree/src/index.ts（docs/tool-catalog.md:50）",
            "若之前用 bash 手工创建过 worktree，用 bash git worktree remove / git checkout 自行清理；本次调用不改变任何目录。"
        )
        else -> "错误：未知工具 $name。WorkflowTools 仅处理 present、workflow、ralph、office_convert、office_recalculate、office_render、load_workspace_dependencies、enter_worktree、exit_worktree 的 Android 降级；其他工具请用宿主已有的分发逻辑。"
    }

    // ---- present：唯一做最小实际实现的工具 ----

    private fun present(args: JSONObject): String {
        val body = listOf("text", "markdown", "content", "body")
            .map { args.optString(it) }
            .firstOrNull { it.isNotBlank() }
        val files = args.optJSONArray("files")
        if (body.isNullOrBlank() && (files == null || files.length() == 0)) {
            return "错误：present 未提供可写入内容：请传 text/markdown 字符串，或传 files 数组（每项含 path）。本次未创建文件。"
        }

        val base = try { File(workspacePath()).canonicalFile } catch (e: Exception) {
            return "错误：present 无法解析工作区：${e.message ?: e.javaClass.simpleName}。本次未创建文件。"
        }
        val dir = File(base, ".dsh-extra").canonicalFile
        if (!dir.canonicalPath.startsWith(base.canonicalPath)) {
            return "错误：present 拒绝写入：.dsh-extra 超出工作区 $base。本次未创建文件。"
        }

        val lines = mutableListOf<String>()
        body?.takeIf { it.isNotBlank() }?.let { lines.add(it.trim()) }
        if (files != null && files.length() > 0) {
            if (lines.isNotEmpty()) lines.add("")
            lines.add("## 交付文件清单（未复制、未移动）")
            for (i in 0 until files.length()) {
                val item = files.optJSONObject(i) ?: continue
                val raw = item.optString("path").ifBlank { "(缺少 path)" }
                val resolved = File(base, raw).canonicalFile
                val exists = raw != "(缺少 path)" &&
                    resolved.canonicalPath.startsWith(base.canonicalPath) && resolved.isFile
                val desc = item.optString("description").ifBlank { "" }
                lines.add("- $raw${if (desc.isBlank()) "" else " — $desc"}${if (exists) " [存在]" else " [未在工作区找到]"}")
            }
        }

        val ts = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val target = File(dir, "present-$ts.md")
        return try {
            dir.mkdirs()
            target.writeText(lines.joinToString("\n"), Charsets.UTF_8)
            "present（Android 最小实现）：已写入工作区文件 ${target.canonicalPath}\n" +
                "下一步：本机没有 deliverables UI/Session 卡片，也不会自动打开或复制 files 中的文件；" +
                "请在最终回复中同时贴出上面的路径（或对应用户需要的内容），让用户自行打开。"
        } catch (e: Exception) {
            "错误：present 写入失败：${e.message ?: e.javaClass.simpleName}。本次未创建文件；" +
                "下一步：改用 write 工具把内容写入工作区，并在最终回复中给出路径。"
        }
    }

    // ---- 显式降级文本 ----

    private fun degraded(name: String, reason: String, desktopPath: String, nextStep: String): String =
        "$name 不可用（Android 设备宿主）。\n" +
            "原因：$reason\n" +
            "桌面端等价路径：$desktopPath\n" +
            "下一步：$nextStep\n" +
            "说明：本次调用未执行任何操作、未修改任何文件；这是明确的降级结果，不是成功结果。"

    // ---- OpenAI function calling 定义辅助 ----

    private fun fn(name: String, desc: String, properties: JSONObject, required: JSONArray): JSONObject =
        JSONObject().put("type", "function").put("function", JSONObject()
            .put("name", name).put("description", desc)
            .put("parameters", JSONObject().put("type", "object")
                .put("properties", properties).put("required", required)))

    private fun props(vararg pairs: Pair<String, JSONObject>): JSONObject = JSONObject().apply {
        pairs.forEach { (k, v) -> put(k, v) }
    }

    private fun req(vararg names: String): JSONArray = JSONArray().apply { names.forEach { put(it) } }

    private fun str(desc: String): JSONObject =
        JSONObject().put("type", "string").put("description", desc)

    private fun num(desc: String): JSONObject =
        JSONObject().put("type", "number").put("description", desc)

    private fun bool(desc: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", desc)

    private fun obj(desc: String): JSONObject =
        JSONObject().put("type", "object").put("description", desc)

    private fun arr(desc: String, items: JSONObject): JSONObject =
        JSONObject().put("type", "array").put("description", desc).put("items", items)
}
