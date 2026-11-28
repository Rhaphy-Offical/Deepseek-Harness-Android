package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * 设备内 DSH `goal_*` / `schedule_*` 模型工具族（对应 docs/tool-catalog.md 的两行）。
 *
 * 工具定义是 OpenAI function calling 数组，可直接追加到 [DshHostEngine] 的 toolSchemas()；
 * 执行结果一律是文本（结构化值为紧凑 JSON，失败以“错误：”开头），不向调用方抛异常。
 * 定时任务完全委托给注入的 [ScheduleStore]；目标状态持久化在 ScheduleStore 同目录下的
 * `goals.json`（通过反射读取 Store 的 `file` 字段定位，失败时退化为本进程内存存储）。
 * 零新依赖，只使用 org.json 与 JDK/Android 基础类。
 */
class GoalScheduleTools(
    private val scheduleStore: ScheduleStore,
    private val sessionId: () -> String,
) {

    // ---- OpenAI function calling 定义 ----

    /** 可直接追加到 DshHostEngine.toolSchemas() 的完整工具定义数组。 */
    fun schemas(): JSONArray = JSONArray()
        .put(fn(
            "create_goal",
            "Create a persisted goal that keeps this session working across automatic continuation rounds. "
                + "Use it when the direct human request is a long-running objective, even if the user did not say "
                + "\"goal\"; not for single-turn work. Returns the ref {id, revision} that update_goal requires.",
            props(
                "objective" to str("The concrete completion objective inferred from the direct human request."),
                "max_goal_rounds" to num("Optional positive integer limit on automatic continuation rounds."),
            ),
            req("objective"),
        ))
        .put(fn(
            "get_goal",
            "Read the current session goal, including the id and revision that update_goal requires.",
            props(),
            req(),
        ))
        .put(fn(
            "update_goal",
            "Update the current goal by exact ref. action edit accepts objective/max_goal_rounds; "
                + "blocked requires blocked_reason. pause, resume, and complete change the phase. "
                + "clear removes the current goal.",
            props(
                "goal_id" to str("Exact id returned by get_goal or create_goal."),
                "revision" to intProp("Exact positive revision returned by get_goal."),
                "ref" to objProp("Alternative to goal_id + revision: {id, revision} from create_goal/get_goal."),
                "action" to enumProp(
                    listOf("edit", "pause", "resume", "complete", "blocked", "clear"),
                    "edit, pause, resume, complete, blocked, or clear.",
                ),
                "objective" to str("Replacement objective; valid only with action edit."),
                "max_goal_rounds" to num("Replacement cap; valid only with action edit."),
                "blocked_reason" to str("Required with action blocked: the concrete condition blocking progress."),
            ),
            req("goal_id", "revision", "action"),
        ))
        .put(fn(
            "list_goals",
            "List persisted goals, optionally filtered by status or sessionId.",
            props(
                "status" to str("Only include goals in this phase: active|paused|blocked|complete|cleared."),
                "sessionId" to str("Only include goals of this session; omit for all sessions."),
                "limit" to intProp("Page size, default 50."),
            ),
            req(),
        ))
        .put(fn(
            "schedule_create",
            "Create a scheduled follow-up that delivers prompt to a session when due. Provide exactly one timing "
                + "selector: delay (e.g. 10m, 1h30m), at (ISO instant or yyyy-MM-dd HH:mm), cron (five-field "
                + "expression with optional time_zone), or rrule (DTSTART line). The local store delivers once; "
                + "recurring rules are evaluated to their next occurrence only.",
            props(
                "prompt" to str("Instruction delivered to the session when the task is due."),
                "title" to str("Optional short task name; action plus object in the user's language."),
                "delay" to str("One-shot delay from now, e.g. 5000, 30s, 10m, 2h, 1h30m."),
                "at" to str("One-shot absolute time: ISO instant or yyyy-MM-dd[ HH:mm[:ss]]."),
                "cron" to str("Five-field cron: minute hour day-of-month month day-of-week."),
                "time_zone" to str("IANA zone for cron, e.g. Asia/Shanghai; defaults to device zone."),
                "rrule" to str("RFC 5545 DTSTART line; its first occurrence is used as the due time."),
                "target" to enumProp(
                    listOf("this_session", "new_once", "new"),
                    "Delivery target. The local store always delivers to this session.",
                ),
            ),
            req("prompt"),
        ))
        .put(fn(
            "schedule_list",
            "List scheduled tasks, active first and ordered by due time. Supports paging and sessionId ('*' for all sessions).",
            props(
                "active" to boolProp("true for pending tasks, false for fired tasks, omitted for all."),
                "sessionId" to str("Session to list; '*' lists every session."),
                "limit" to intProp("Page size from 1 upward; defaults to 100."),
                "offset" to intProp("Number of tasks to skip; defaults to 0."),
            ),
            req(),
        ))
        .put(fn(
            "schedule_view",
            "View one scheduled task by id. A unique id prefix is accepted.",
            props("id" to str("Task id from schedule_create or schedule_list.")),
            req("id"),
        ))
        .put(fn(
            "schedule_edit",
            "Update or delete one scheduled task by id. action update accepts prompt/delay/at/cron/rrule/title; "
                + "delete removes the task. An update creates a new id (the local store cannot edit a row in place) "
                + "and pausing is not supported.",
            props(
                "id" to str("Task id or unique prefix."),
                "action" to enumProp(listOf("update", "delete"), "update applies the provided fields; delete removes the task."),
                "title" to str("Replacement task name."),
                "prompt" to str("Replacement instruction delivered at each occurrence."),
                "delay" to str("New one-shot delay from now."),
                "at" to str("New absolute due time."),
                "cron" to str("New five-field cron expression."),
                "time_zone" to str("IANA zone for the new cron expression."),
                "rrule" to str("New RFC 5545 DTSTART line."),
                "expectedUpdatedAt" to str("createdAt from the last view; a mismatch returns schedule_conflict."),
            ),
            req("id", "action"),
        ))
        .put(fn(
            "schedule_delete",
            "Delete one scheduled task by id. A unique id prefix is accepted.",
            props("id" to str("Task id or unique prefix from schedule_list.")),
            req("id"),
        ))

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

    private fun intProp(desc: String): JSONObject =
        JSONObject().put("type", "integer").put("description", desc)

    private fun boolProp(desc: String): JSONObject =
        JSONObject().put("type", "boolean").put("description", desc)

    private fun enumProp(values: List<String>, desc: String): JSONObject =
        JSONObject().put("type", "string").put("description", desc)
            .put("enum", JSONArray().apply { values.forEach { put(it) } })

    private fun objProp(desc: String): JSONObject =
        JSONObject().put("type", "object").put("description", desc)

    // ---- 执行入口 ----

    /** 返回给模型的文本结果；任何异常都被转换为中文错误文本。 */
    fun handle(name: String, args: JSONObject): String = try {
        when (name) {
            "create_goal" -> createGoal(args)
            "get_goal" -> getGoal(args)
            "update_goal" -> updateGoal(args)
            "list_goals", "goal_list" -> listGoals(args)
            "schedule_create" -> scheduleCreate(args)
            "schedule_list" -> scheduleList(args)
            "schedule_view" -> scheduleView(args)
            "schedule_edit" -> scheduleEdit(args)
            "schedule_delete", "schedule_cancel" -> scheduleDelete(args)
            else -> error("未知工具 $name。可用：create_goal、get_goal、update_goal、list_goals、"
                + "schedule_create、schedule_list、schedule_view、schedule_edit、schedule_delete。")
        }
    } catch (e: Exception) {
        error("工具 $name 执行失败：${e.message?.ifBlank { null } ?: e::class.java.simpleName}")
    }

    // ---- 目标（goal）----

    private data class GoalState(
        val id: String,
        val sessionId: String,
        val objective: String,
        val maxGoalRounds: Int,
        val phase: String,
        val revision: Int,
        val roundsStarted: Int,
        val createdAt: Long,
        val updatedAt: Long,
        val blockedReason: JSONObject? = null,
    )

    private val goalLock = Any()

    /** Store 不可用时（例如反射被限制）仅在本进程内保存目标。 */
    @Volatile
    private var memoryGoalDoc: JSONObject = JSONObject()

    private val goalFile: File? by lazy {
        try {
            val field = ScheduleStore::class.java.getDeclaredField("file")
            field.isAccessible = true
            (field.get(scheduleStore) as? File)?.parentFile?.let { File(it, "goals.json") }
        } catch (_: Exception) {
            null
        }
    }

    /** 状态文件损坏时直接抛出；调用方（handle）会转成结构化错误，且不会触发任何写入。 */
    private class GoalStoreException(message: String) : IllegalStateException(message)

    private fun readGoalDoc(): JSONObject {
        val file = goalFile
        if (file != null && file.isFile) {
            val text = try {
                file.readText(Charsets.UTF_8)
            } catch (e: Exception) {
                throw GoalStoreException("目标状态文件读取失败：${file.absolutePath}（${e.message ?: e.javaClass.simpleName}）；已保留原文件，未做任何修改。")
            }
            if (text.isBlank()) {
                throw GoalStoreException("目标状态文件为空：${file.absolutePath}；已保留原文件，未做任何修改。")
            }
            try {
                return JSONObject(text)
            } catch (e: Exception) {
                throw GoalStoreException("目标状态文件不是合法 JSON：${file.absolutePath}（${e.message ?: e.javaClass.simpleName}）；已保留原文件，未做任何修改。请人工修复或备份后删除该文件，切勿静默重建。")
            }
        }
        return memoryGoalDoc
    }

    private fun writeGoalDoc(doc: JSONObject) {
        memoryGoalDoc = doc
        val file = goalFile ?: return
        try {
            file.parentFile?.mkdirs()
            // 写入前备份旧文件：即使 rename 失败或后续再次损坏，也不会永久丢失已有目标。
            if (file.isFile) {
                try {
                    file.copyTo(File(file.parentFile, file.name + ".bak"), overwrite = true)
                } catch (_: Exception) {
                    // 备份失败不阻止主流程；主写入仍走原子 rename。
                }
            }
            val text = doc.toString()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(text, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(text, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
            try {
                file.writeText(doc.toString(), Charsets.UTF_8)
            } catch (_: Exception) {
                // 落盘失败时内存状态仍是权威副本。
            }
        }
    }

    private fun goalFromJson(o: JSONObject): GoalState = GoalState(
        id = o.optString("id"),
        sessionId = o.optString("sessionId"),
        objective = o.optString("objective"),
        maxGoalRounds = o.optInt("maxGoalRounds", 5),
        phase = o.optString("phase").ifBlank { "active" },
        revision = o.optInt("revision", 1),
        roundsStarted = o.optInt("roundsStarted"),
        createdAt = o.optLong("createdAt"),
        updatedAt = o.optLong("updatedAt"),
        blockedReason = o.optJSONObject("blockedReason"),
    )

    private fun GoalState.toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("sessionId", sessionId)
        .put("objective", objective)
        .put("maxGoalRounds", maxGoalRounds)
        .put("phase", phase)
        .put("revision", revision)
        .put("roundsStarted", roundsStarted)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .apply { blockedReason?.let { put("blockedReason", it) } }

    private fun currentGoal(doc: JSONObject, sid: String): GoalState? {
        val id = doc.optJSONObject("current")?.optString(sid)?.ifBlank { null } ?: return null
        return doc.optJSONObject("goals")?.optJSONObject(id)?.let { goalFromJson(it) }
    }

    private fun saveGoal(doc: JSONObject, goal: GoalState) {
        val goals = doc.optJSONObject("goals") ?: JSONObject()
        goals.put(goal.id, goal.toJson())
        doc.put("goals", goals)
        val current = doc.optJSONObject("current") ?: JSONObject()
        current.put(goal.sessionId, goal.id)
        doc.put("current", current)
        writeGoalDoc(doc)
    }

    private fun goalValue(goal: GoalState?): JSONObject {
        if (goal == null) {
            return JSONObject().put("goal", JSONObject.NULL).put("activation", "disarmed")
        }
        val value = JSONObject()
            .put("id", goal.id)
            .put("revision", goal.revision)
            .put("objective", goal.objective)
            .put("phase", goal.phase)
            .put("roundsStarted", goal.roundsStarted)
            .put("maxGoalRounds", goal.maxGoalRounds)
        goal.blockedReason?.let { value.put("blockedReason", it) }
        return JSONObject()
            .put("goal", value)
            .put("activation", if (goal.phase == "active") "armed" else "disarmed")
            .put("ref", JSONObject().put("id", goal.id).put("revision", goal.revision))
    }

    private fun createGoal(args: JSONObject): String {
        val objective = args.optString("objective").ifBlank { args.optString("title") }.trim()
        if (objective.isBlank()) return error("create_goal 需要提供 objective。")
        val cap = roundCap(args)
        val sid = sessionId()
        val now = System.currentTimeMillis()
        val goal = GoalState(
            id = "goal-${UUID.randomUUID()}",
            sessionId = sid,
            objective = objective,
            maxGoalRounds = cap ?: 5,
            phase = "active",
            revision = 1,
            roundsStarted = 0,
            createdAt = now,
            updatedAt = now,
        )
        synchronized(goalLock) {
            saveGoal(readGoalDoc(), goal)
        }
        return goalValue(goal).toString()
    }

    private fun getGoal(args: JSONObject): String {
        val goal = synchronized(goalLock) { currentGoal(readGoalDoc(), sessionId()) }
        return goalValue(goal).toString()
    }

    private fun updateGoal(args: JSONObject): String {
        val ref = args.optJSONObject("ref")
        val goalId = ref?.optString("id")?.ifBlank { null }
            ?: args.optString("goal_id").ifBlank { null }
            ?: args.optString("id").ifBlank { null }
            ?: return error("update_goal 需要提供 goal_id（或 ref.id）。")
        val revision = if (ref != null && ref.has("revision")) ref.optInt("revision")
        else if (args.has("revision")) args.optInt("revision") else 0
        if (revision < 1) return error("update_goal 需要提供正整数 revision（或 ref.revision）。")
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        val actions = setOf("edit", "pause", "resume", "complete", "blocked", "clear")
        if (action !in actions) return error("未知 action：$action（可用 ${actions.joinToString("|")}）。")

        val sid = sessionId()
        return synchronized(goalLock) {
            val doc = readGoalDoc()
            val current = currentGoal(doc, sid)
                ?: return@synchronized error("当前会话没有目标；请先用 create_goal 创建。")
            if (current.id != goalId) {
                return@synchronized error("goal_id 与当前会话目标不一致：当前为 ${current.id}，收到 $goalId。")
            }
            if (current.revision != revision) {
                return@synchronized error("修订冲突：期望 revision=$revision，当前=${current.revision}；请先调用 get_goal 获取最新 ref。")
            }
            when (action) {
                "clear" -> {
                    val pointers = doc.optJSONObject("current") ?: JSONObject()
                    pointers.remove(sid)
                    doc.put("current", pointers)
                    writeGoalDoc(doc)
                    JSONObject().put("goal", JSONObject.NULL).put("activation", "disarmed")
                        .put("cleared", true).toString()
                }
                "edit" -> {
                    val objective = args.optString("objective").trim()
                    val cap = roundCap(args)
                    if (objective.isBlank() && cap == null) {
                        return@synchronized error("action=edit 至少提供 objective 或 max_goal_rounds。")
                    }
                    val next = current.copy(
                        objective = objective.ifBlank { current.objective },
                        maxGoalRounds = cap ?: current.maxGoalRounds,
                        revision = current.revision + 1,
                        updatedAt = System.currentTimeMillis(),
                    )
                    saveGoal(doc, next)
                    goalValue(next).toString()
                }
                "blocked" -> {
                    val reason = args.optString("blocked_reason").trim()
                    if (reason.isBlank()) return@synchronized error("action=blocked 需要提供 blocked_reason。")
                    val next = current.copy(
                        phase = "blocked",
                        blockedReason = JSONObject().put("code", "model-reported").put("message", reason),
                        revision = current.revision + 1,
                        updatedAt = System.currentTimeMillis(),
                    )
                    saveGoal(doc, next)
                    goalValue(next).toString()
                }
                else -> {
                    val phase = if (action == "pause") "paused" else action
                    val next = current.copy(
                        phase = phase,
                        blockedReason = null,
                        revision = current.revision + 1,
                        updatedAt = System.currentTimeMillis(),
                    )
                    saveGoal(doc, next)
                    goalValue(next).toString()
                }
            }
        }
    }

    private fun listGoals(args: JSONObject): String {
        val sid = args.optString("sessionId")
        val status = args.optString("status")
        val limit = args.optInt("limit", 50).coerceAtLeast(1)
        val doc = synchronized(goalLock) { readGoalDoc() }
        val goals = doc.optJSONObject("goals") ?: JSONObject()
        val matched = mutableListOf<GoalState>()
        val keys = goals.keys()
        while (keys.hasNext()) {
            val g = goals.optJSONObject(keys.next()) ?: continue
            if (sid.isNotBlank() && g.optString("sessionId") != sid) continue
            if (status.isNotBlank() && g.optString("phase") != status) continue
            matched.add(goalFromJson(g))
        }
        val out = JSONArray()
        matched.take(limit).forEach { out.put(goalValue(it)) }
        return JSONObject().put("goals", out).put("shown", out.length())
            .put("total", matched.size).toString()
    }

    /** null 表示未提供；非法值通过异常交给 handle 转成中文错误。 */
    private fun roundCap(args: JSONObject): Int? {
        val raw = when {
            args.has("max_goal_rounds") -> args.opt("max_goal_rounds")
            args.has("maxGoalRounds") -> args.opt("maxGoalRounds")
            else -> null
        } ?: return null
        if (raw == JSONObject.NULL) return null
        val n = when (raw) {
            is Number -> raw.toInt()
            is String -> raw.toIntOrNull()
            else -> null
        } ?: throw IllegalArgumentException("max_goal_rounds 必须是正整数")
        if (n < 1) throw IllegalArgumentException("max_goal_rounds 必须是正整数")
        return n
    }

    // ---- 定时（schedule）----

    private fun scheduleCreate(args: JSONObject): String {
        val prompt = args.optString("prompt").trim()
        if (prompt.isBlank()) return error("schedule_create 需要提供 prompt。")
        val sid = args.optString("sessionId").ifBlank { sessionId() }
        val now = System.currentTimeMillis()
        val timing = resolveTiming(args, now) ?: return error("schedule_create 需要提供 delay、at、cron 或 rrule 之一。")
        val target = args.optString("target").ifBlank { "this_session" }
        if (target !in setOf("this_session", "new_once", "new")) {
            return error("未知 target：$target（可用 this_session|new_once|new）。")
        }
        val note = if (target == "this_session") ""
        else "（本地存储仅投递到当前会话，$target 已按当前会话处理）"
        val id = scheduleStore.add(sid, timing.first, prompt, timing.second)
        val out = taskJson(JSONObject()
            .put("id", id)
            .put("sessionId", sid)
            .put("dueAt", timing.first)
            .put("prompt", prompt)
            .put("kind", timing.second)
            .put("createdAt", now))
        args.optString("title").takeIf { it.isNotBlank() }?.let { out.put("title", it) }
        timing.third?.let { out.put("recurrence", it) }
        return out.put("note", note).toString()
    }

    private fun scheduleList(args: JSONObject): String {
        val rawSid = args.optString("sessionId")
        val allSessions = rawSid.equals("*", true) || args.optBoolean("all")
        val sid = if (allSessions || rawSid.isNotBlank()) rawSid.ifBlank { null } else sessionId()
        val items = scheduleStore.list(if (allSessions) null else sid)
        val active = if (args.has("active")) args.optBoolean("active") else null
        val rows = mutableListOf<JSONObject>()
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (active != null && item.optBoolean("fired") == active) continue
            rows.add(taskJson(item))
        }
        rows.sortBy { it.optLong("dueAt") }
        val total = rows.size
        val offset = args.optInt("offset", 0).coerceAtLeast(0)
        val limit = args.optInt("limit", 100).coerceAtLeast(1)
        val page = JSONArray()
        for (i in offset until minOf(offset + limit, total)) page.put(rows[i])
        return JSONObject().put("items", page).put("shown", page.length())
            .put("total", total).put("limit", limit).put("offset", offset).toString()
    }

    private fun scheduleView(args: JSONObject): String {
        val id = args.optString("id").ifBlank { args.optString("taskId") }.trim()
        if (id.isBlank()) return error("schedule_view 需要提供 id。")
        val item = findSchedule(scheduleStore.list(null), id)
            ?: return error("未找到定时任务 $id。")
        return taskJson(item).toString()
    }

    private fun scheduleEdit(args: JSONObject): String {
        val id = args.optString("id").trim()
        if (id.isBlank()) return error("schedule_edit 需要提供 id。")
        val action = args.optString("action").trim().lowercase(Locale.ROOT)
        if (action !in setOf("update", "delete")) {
            return error("schedule_edit 的 action 必须是 update 或 delete。")
        }
        if (action == "delete") return scheduleDelete(args)

        val item = findSchedule(scheduleStore.list(null), id)
            ?: return error("未找到定时任务 $id。")
        if (args.has("active") && !args.optBoolean("active")) {
            return error("本地 ScheduleStore 不支持暂停任务；请删除后重新创建。")
        }
        val expected = args.optString("expectedUpdatedAt")
        if (expected.isNotBlank() && expected != item.optLong("createdAt").toString()) {
            return JSONObject()
                .put("ok", false)
                .put("id", item.optString("id"))
                .put("code", "schedule_conflict")
                .put("message", "错误：任务在读取后已发生变更，未做任何修改。")
                .toString()
        }
        val patchKeys = arrayOf("title", "prompt", "delay", "at", "cron", "expression", "rrule")
        val hasTiming = patchKeys.any { it != "title" && it != "prompt" && args.optString(it).isNotBlank() }
            || args.optInt("everySeconds", 0) > 0
        val hasPatch = hasTiming || args.optString("title").isNotBlank() || args.has("prompt")
        if (!hasPatch) {
            return error("schedule_edit(action=update) 至少提供一个待改字段：prompt/title/delay/at/cron/rrule。")
        }
        val now = System.currentTimeMillis()
        val prompt = if (args.has("prompt")) args.optString("prompt").trim() else item.optString("prompt")
        if (prompt.isBlank()) return error("prompt 不能为空。")
        val sid = item.optString("sessionId").ifBlank { sessionId() }
        val timing = if (hasTiming) {
            resolveTiming(args, now) ?: return error("未提供有效的 timing 参数。")
        } else {
            Triple(item.optLong("dueAt"), item.optString("kind").ifBlank { "followup" }, null)
        }
        if (!scheduleStore.remove(item.optString("id"))) return error("定时任务删除失败，无法更新：$id")
        val newId = scheduleStore.add(sid, timing.first, prompt, timing.second)
        val out = taskJson(JSONObject()
            .put("id", newId)
            .put("sessionId", sid)
            .put("dueAt", timing.first)
            .put("prompt", prompt)
            .put("kind", timing.second)
            .put("createdAt", now))
            .put("previousId", item.optString("id"))
        args.optString("title").takeIf { it.isNotBlank() }?.let { out.put("title", it) }
        timing.third?.let { out.put("recurrence", it) }
        return out.toString()
    }

    private fun scheduleDelete(args: JSONObject): String {
        val id = args.optString("id").ifBlank { args.optString("taskId") }.trim()
        if (id.isBlank()) return error("schedule_delete 需要提供 id。")
        val item = findSchedule(scheduleStore.list(null), id)
            ?: return error("未找到定时任务 $id。")
        return if (scheduleStore.remove(item.optString("id"))) {
            JSONObject().put("id", item.optString("id")).put("deleted", true).toString()
        } else {
            error("定时任务删除失败：$id")
        }
    }

    private fun taskJson(item: JSONObject): JSONObject = JSONObject()
        .put("id", item.optString("id"))
        .put("kind", item.optString("kind").ifBlank { "followup" })
        .put("title", item.optString("title").ifBlank { item.optString("prompt").take(40) })
        .put("prompt", item.optString("prompt"))
        .put("dueAt", item.optLong("dueAt"))
        .put("dueAtLocal", formatDue(item.optLong("dueAt")))
        .put("sessionId", item.optString("sessionId"))
        .put("status", if (item.optBoolean("fired")) "ended" else "active")
        .put("createdAt", item.optLong("createdAt"))

    private fun findSchedule(items: JSONArray, idOrPrefix: String): JSONObject? {
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val id = item.optString("id")
            if (id.equals(idOrPrefix, true) || id.startsWith(idOrPrefix, true)) return item
        }
        return null
    }

    /** 返回 (dueAt, kind, recurrence)；三者分别对应 Store 的到期时间、类型与规则回显。 */
    private fun resolveTiming(args: JSONObject, now: Long): Triple<Long, String, String?>? {
        val delay = args.optString("delay").ifBlank { null }
        if (delay != null) {
            val ms = parseDelay(delay) ?: throw IllegalArgumentException("delay 格式无效：$delay")
            if (ms <= 0) throw IllegalArgumentException("delay 必须大于 0：$delay")
            return Triple(now + ms, "after", delay)
        }
        val at = args.optString("at").ifBlank { null }
        if (at != null) {
            val ms = parseAt(at) ?: throw IllegalArgumentException("at 无法解析：$at")
            if (ms <= now) throw IllegalArgumentException("at 必须晚于当前时间：$at")
            return Triple(ms, "at", at)
        }
        val cron = args.optString("cron").ifBlank { args.optString("expression").ifBlank { null } }
        if (cron != null) {
            val zone = args.optString("time_zone").ifBlank { args.optString("timeZone") }
                .ifBlank { TimeZone.getDefault().id }
            return Triple(nextCronMillis(cron, zone, now), "cron", cron)
        }
        val rrule = args.optString("rrule").ifBlank { null }
        if (rrule != null) {
            val (ms, _) = parseRruleStart(rrule)
            return Triple(ms, "rrule", rrule)
        }
        val every = args.optInt("everySeconds", 0)
        if (every > 0) return Triple(now + every * 1_000L, "every", "everySeconds=$every")
        return null
    }

    /** 支持 "5000"、"30s"、"10m"、"2h"、"1h30m" 等写法；无单位按毫秒。 */
    private fun parseDelay(raw: String): Long? {
        val text = raw.trim()
        if (text.isBlank()) return null
        Regex("""(?i)^(\d+)\s*(ms|s|m|h|d)?$""").matchEntire(text)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: return null
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            return when (unit) {
                "ms", "" -> n
                "s" -> n * 1_000
                "m" -> n * 60_000
                "h" -> n * 3_600_000
                "d" -> n * 86_400_000
                else -> null
            }
        }
        var total = 0L
        var consumed = 0
        for (m in Regex("""(?i)(\d+)\s*(ms|s|m|h|d)""").findAll(text)) {
            val n = m.groupValues[1].toLongOrNull() ?: return null
            val unit = m.groupValues[2].lowercase(Locale.ROOT)
            total += when (unit) {
                "ms" -> n
                "s" -> n * 1_000
                "m" -> n * 60_000
                "h" -> n * 3_600_000
                "d" -> n * 86_400_000
                else -> return null
            }
            consumed = m.range.last + 1
        }
        return if (consumed > 0 && text.substring(consumed).isBlank()) total else null
    }

    private fun parseAt(raw: String): Long? {
        val text = raw.trim()
        if (text.toLongOrNull() != null) return text.toLong()
        return parseAtWithZone(text, TimeZone.getTimeZone("UTC"))
            ?: parseAtWithZone(text, TimeZone.getDefault())
    }

    private fun parseAtWithZone(raw: String, zone: TimeZone): Long? {
        val patterns = listOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd'T'HH:mm",
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyyMMdd'T'HHmmss",
            "yyyyMMdd'T'HHmm",
        )
        for (pattern in patterns) {
            try {
                val fmt = SimpleDateFormat(pattern, Locale.US).apply {
                    timeZone = zone
                    isLenient = false
                }
                fmt.parse(raw)?.let { return it.time }
            } catch (_: Exception) {
                // 试下一个模式。
            }
        }
        return null
    }

    /** 取 RFC 5545 规则的首个 DTSTART 时刻；重复规则由本地 Store 的到期轮询兜底为一次性投递。 */
    private fun parseRruleStart(rrule: String): Pair<Long, String?> {
        val line = rrule.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("DTSTART", true) }
            ?: throw IllegalArgumentException("rrule 必须包含 DTSTART 行。")
        val zoneName = Regex("""(?i)TZID=([^:;\s]+)""").find(line)?.groupValues?.get(1)
        val value = line.substringAfterLast(':').trim()
        val ms = if (value.endsWith("Z", true)) {
            parseAt(value) ?: throw IllegalArgumentException("DTSTART 无法解析：$value")
        } else {
            val zone = if (zoneName.isNullOrBlank()) TimeZone.getDefault()
            else TimeZone.getTimeZone(zoneName)
            parseAtWithZone(value, zone) ?: throw IllegalArgumentException("DTSTART 无法解析：$value")
        }
        return ms to rrule
    }

    /** 五段 Vixie cron 的下一次触发时刻；支持 *、列表、区间、步长。 */
    private fun nextCronMillis(expr: String, zoneName: String, now: Long): Long {
        val fields = expr.trim().split(Regex("\\s+"))
        if (fields.size != 5) throw IllegalArgumentException("cron 必须是 5 段：分 时 日 月 周。")
        val minutes = parseCronField(fields[0], 0, 59)
        val hours = parseCronField(fields[1], 0, 23)
        val days = parseCronField(fields[2], 1, 31)
        val months = parseCronField(fields[3], 1, 12)
        val weekdays = parseCronField(fields[4], 0, 7)
        val zone = try {
            TimeZone.getTimeZone(zoneName)
        } catch (_: Exception) {
            TimeZone.getDefault()
        }
        val cal = Calendar.getInstance(zone)
        cal.timeInMillis = now
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        cal.add(Calendar.MINUTE, 1)
        val limit = now + 4L * 366 * 24 * 3_600 * 1_000
        while (cal.timeInMillis <= limit) {
            if (months.contains(cal.get(Calendar.MONTH) + 1)
                && days.contains(cal.get(Calendar.DAY_OF_MONTH))
                && weekdays.contains(cal.get(Calendar.DAY_OF_WEEK) - 1)
                && hours.contains(cal.get(Calendar.HOUR_OF_DAY))
                && minutes.contains(cal.get(Calendar.MINUTE))
            ) return cal.timeInMillis
            cal.add(Calendar.MINUTE, 1)
        }
        throw IllegalArgumentException("cron 表达式在未来 4 年内没有匹配时刻：$expr")
    }

    private fun parseCronField(token: String, min: Int, max: Int): Set<Int> {
        val out = mutableSetOf<Int>()
        for (part in token.split(',')) {
            if (part.isBlank()) throw IllegalArgumentException("cron 字段含空项：$token")
            val pieces = part.split('/')
            if (pieces.size > 2) throw IllegalArgumentException("cron 字段格式无效：$part")
            val step = if (pieces.size == 2) {
                pieces[1].toIntOrNull() ?: throw IllegalArgumentException("cron 步长无效：$part")
            } else 1
            if (step < 1) throw IllegalArgumentException("cron 步长必须大于 0：$part")
            val base = pieces[0]
            val range = when {
                base == "*" -> min..max
                base.contains('-') -> {
                    val bounds = base.split('-', limit = 2)
                    val a = bounds[0].toIntOrNull() ?: throw IllegalArgumentException("cron 数值无效：$base")
                    val b = bounds[1].toIntOrNull() ?: throw IllegalArgumentException("cron 数值无效：$base")
                    if (a > b) throw IllegalArgumentException("cron 区间倒置：$base")
                    a..b
                }
                else -> {
                    val n = base.toIntOrNull() ?: throw IllegalArgumentException("cron 数值无效：$base")
                    if (pieces.size == 2) n..max else n..n
                }
            }
            for (v in range step step) {
                if (v in min..max) out.add(if (max == 7 && v == 7) 0 else v)
            }
        }
        if (out.isEmpty()) throw IllegalArgumentException("cron 字段无有效值：$token")
        return out
    }

    private fun formatDue(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(java.util.Date(ms))

    private fun error(text: String): String = "错误：$text"
}
