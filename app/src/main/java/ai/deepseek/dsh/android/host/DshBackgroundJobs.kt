package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * 最小后台任务注册表：对应 DSH 的 `ctx.jobs`，供 job_list / job_output / job_kill
 * 与 terminal_* 工具后续接入。任务在独立线程中调用 [exec]，输出保存在有界环形缓冲区。
 *
 * 注意：exec 是同步接口，运行中的任务只有等 exec 返回才能看到输出；若需要 kill 时
 * 强杀真实进程，exec 所在的线程可调用 [registerProcess] 登记 Process 句柄。
 *
 * D10：任务状态与输出必须落盘。宿主进程被杀/应用重启后，job_list / job_output 仍要
 * 能查到上一次会话真实跑过的任务，而不是返回空列表让人误以为「从没跑过」。
 * 因此每个任务在 [persistDir] 下写一份 `job-<id>.json`：
 *  - 任务启动即写 running；
 *  - 任务结束写最终状态与退出码；
 *  - 输出（截断到 [MAX_OUTPUT_CHARS]）一并落盘；
 *  - 重启时读回，并把仍在 running 的任务标记为 interrupted —— 进程已经不存在，
 *    谎称 running 会让调用方一直等待一个永远不会结束的任务。
 */
class DshBackgroundJobs(
    private val exec: (command: String, cwd: String?) -> DeviceShell.Result,
    /** 落盘目录；为 null 时不落盘（仅内存），例如没有可用工作区的场景。 */
    private val persistDir: File? = null,
) {

    private class Job(
        val id: String,
        val command: String,
        val label: String?,
        val startedAt: Long,
        val cwd: String? = null,
    ) {
        @Volatile
        var status: String = "running"

        @Volatile
        var finishedAt: Long? = null

        @Volatile
        var exitCode: Int? = null

        @Volatile
        var backend: String? = null

        @Volatile
        var process: Process? = null

        @Volatile
        var thread: Thread? = null

        /** 受 [lock] 保护；只保留尾部 MAX_OUTPUT_CHARS 字符。 */
        val output = StringBuilder()
    }

    private val jobs = ConcurrentHashMap<String, Job>()
    private val order = CopyOnWriteArrayList<String>()
    private val lock = Any()
    private val seq = AtomicLong(0)

    @Volatile
    private var closed = false

    init {
        restorePersisted()
    }

    /** 启动任务，立即返回 job id。 */
    fun start(command: String, cwd: String?, label: String? = null): String {
        val job = Job("job-" + seq.getAndIncrement(), command, label, System.currentTimeMillis(), cwd)
        synchronized(lock) {
            check(!closed) { "DshBackgroundJobs is closed" }
            jobs[job.id] = job
            order.add(job.id)
        }
        persist(job)
        val thread = Thread({ runJob(job, command, cwd) }, "dsh-job-${job.id}")
        thread.isDaemon = true
        job.thread = thread
        thread.start()
        return job.id
    }

    /** 按启动顺序列出任务：{id,command,label,status,startedAt,finishedAt?}。 */
    fun list(): JSONArray {
        val arr = JSONArray()
        for (id in order) {
            val job = jobs[id] ?: continue
            synchronized(lock) {
                arr.put(JSONObject()
                    .put("id", job.id)
                    .put("command", job.command)
                    .put("label", job.label ?: JSONObject.NULL)
                    .put("status", job.status)
                    .put("startedAt", job.startedAt)
                    .apply { job.finishedAt?.let { put("finishedAt", it) } }
                    .apply { job.exitCode?.let { put("exitCode", it) } }
                    .apply { job.backend?.let { put("backend", it) } })
            }
        }
        return arr
    }

    /**
     * 任务是否存在（含已结束的任务）。
     *
     * JS 桥用它与 [kill] / [output] 配合，区分“任务不存在”和“任务已结束/正在运行”，
     * 避免把不存在的任务伪装成 accepted:true 或假的空输出。
     */
    fun has(id: String): Boolean = jobs.containsKey(id)

    /** 返回输出尾部 tailLines 行；未知 id 返回 "job not found"。 */
    fun output(id: String, tailLines: Int = 200): String {
        val job = jobs[id] ?: return "job not found"
        if (tailLines <= 0) return ""
        val text = synchronized(lock) { job.output.toString() }
        if (text.isEmpty()) return ""
        return text.lines().takeLast(tailLines).joinToString("\n")
    }

    /**
     * 终止任务：有 Process 句柄则强杀，没有则只标记 killed。
     * 只有从 running 成功转为 killed（且强杀未出错）时返回 true。
     */
    fun kill(id: String): Boolean {
        val job = jobs[id] ?: return false
        synchronized(lock) {
            if (job.status != "running") return false
            job.status = "killed"
            job.finishedAt = System.currentTimeMillis()
        }
        persist(job)
        job.process?.let { process ->
            try {
                process.destroyForcibly()
            } catch (_: Exception) {
                return false
            }
        }
        // 兼容会响应中断的 exec 后端；不依赖它结束任务。
        job.thread?.interrupt()
        return true
    }

    /** 取消全部在跑的任务并清空注册表。 */
    fun cancelAll() {
        val ids = synchronized(lock) { order.toList() }
        ids.forEach { kill(it) }
        synchronized(lock) {
            jobs.clear()
            order.clear()
        }
    }

    /** 关闭注册表：取消全部任务，之后不再接受新任务。可重复调用。 */
    fun close() {
        synchronized(lock) { closed = true }
        cancelAll()
    }

    private fun runJob(job: Job, command: String, cwd: String?) {
        val slot = Slot()
        activeSlot.set(slot)
        try {
            val result = exec(command, cwd)
            synchronized(lock) { job.process = slot.process }
            appendOutput(job, result.stdout)
            appendOutput(job, result.stderr)
            synchronized(lock) {
                job.exitCode = result.exitCode
                job.backend = result.backend
                if (job.status == "running") {
                    job.status = if (result.exitCode == 0) "completed" else "failed"
                    job.finishedAt = System.currentTimeMillis()
                }
            }
        } catch (t: Throwable) {
            appendOutput(job, "error: ${t.message ?: t.javaClass.simpleName}\n")
            synchronized(lock) {
                if (job.status == "running") {
                    job.status = "failed"
                    job.finishedAt = System.currentTimeMillis()
                }
            }
        } finally {
            activeSlot.remove()
            persist(job)
        }
    }

    private fun appendOutput(job: Job, text: String) {
        if (text.isEmpty()) return
        synchronized(lock) {
            job.output.append(text)
            if (job.output.length > MAX_OUTPUT_CHARS) {
                job.output.delete(0, job.output.length - MAX_OUTPUT_CHARS)
            }
        }
    }

    private class Slot {
        @Volatile
        var process: Process? = null
    }

    // ---- 落盘（D10） ----

    private fun persistDir(): File? {
        val dir = persistDir ?: return null
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return null
        return dir
    }

    /** 任务状态文件：`<persistDir>/job-<id>.json`。 */
    private fun persistFile(job: Job): File? {
        val dir = persistDir() ?: return null
        return File(dir, "${job.id}.json")
    }

    private fun persist(job: Job) {
        val file = persistFile(job) ?: return
        val doc = JSONObject()
            .put("id", job.id)
            .put("command", job.command)
            .put("label", job.label ?: JSONObject.NULL)
            .put("status", job.status)
            .put("startedAt", job.startedAt)
            .put("output", synchronized(lock) { job.output.toString() })
        synchronized(lock) {
            job.finishedAt?.let { doc.put("finishedAt", it) }
            job.exitCode?.let { doc.put("exitCode", it) }
            job.backend?.let { doc.put("backend", it) }
        }
        // 原子写：先写临时文件再 rename，避免进程被杀时留下半截 JSON。
        val tmp = File(file.parentFile, "${file.name}.tmp")
        runCatching {
            tmp.writeText(doc.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(doc.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        }
    }

    /**
     * 读回上一次会话的任务。仍在 running 的任务标记为 interrupted：
     * 宿主进程已经不在，那个任务的执行体也不存在了，继续报 running 是撒谎。
     */
    private fun restorePersisted() {
        val dir = persistDir() ?: return
        val files = dir.listFiles { f: File -> f.isFile && f.name.startsWith("job-") && f.name.endsWith(".json") }
            ?: return
        val restored = files.mapNotNull { file ->
            runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull()
        }.filter { it.optString("id").isNotEmpty() }
        if (restored.isEmpty()) return
        synchronized(lock) {
            restored.sortedBy { it.optLong("startedAt", 0L) }.forEach { doc ->
                val id = doc.optString("id")
                if (jobs.containsKey(id)) return@forEach
                val job = Job(
                    id = id,
                    command = doc.optString("command", ""),
                    label = doc.optString("label", "").ifBlank { null },
                    startedAt = doc.optLong("startedAt", 0L),
                )
                val status = doc.optString("status", "interrupted")
                job.status = if (status == "running") "interrupted" else status
                doc.optLong("finishedAt", 0L).takeIf { it > 0L }?.let { job.finishedAt = it }
                doc.optInt("exitCode", Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { job.exitCode = it }
                doc.optString("backend", "").ifBlank { null }?.let { job.backend = it }
                val output = doc.optString("output", "")
                if (output.isNotEmpty()) {
                    job.output.append(output)
                    if (job.output.length > MAX_OUTPUT_CHARS) {
                        job.output.delete(0, job.output.length - MAX_OUTPUT_CHARS)
                    }
                }
                jobs[job.id] = job
                order.add(job.id)
                // id 形如 job-<n>：恢复后序号必须继续往后排，避免重启后 id 撞车。
                job.id.removePrefix("job-").toLongOrNull()?.let { seq.updateAndGet { cur -> maxOf(cur, it + 1) } }
            }
        }
    }

    companion object {
        private const val MAX_OUTPUT_CHARS = 20_000

        private val activeSlot = ThreadLocal<Slot>()

        /**
         * 由 exec 后端在任务线程中调用，登记其创建的 Process，使 kill 能强杀。
         * 未登记时 kill 仍会把任务标记为 killed。
         */
        @JvmStatic
        fun registerProcess(process: Process) {
            activeSlot.get()?.process = process
        }
    }
}
