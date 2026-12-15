package ai.deepseek.dsh.android.host

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * 持久交互式 shell（等价桌面 PowerShell / bash REPL 的最小实现）。
 *
 * 不依赖 root/PTY：启动一个常驻 `/system/bin/sh`，每条命令通过 stdin 写入，
 * 在命令末尾追加唯一标记行，读取 stdout 直到标记出现，因此工作目录/变量在会话内保持。
 */
class PersistentShell(private val commandHandler: ((String) -> String?)? = null) {

    private class Session(
        val id: String,
        val process: Process,
        val stdin: OutputStream,
        val reader: BufferedReader,
    ) {
        val output = StringBuilder()
        // Kotlin 不允许在 Any 上直接调用 wait/notify；用显式锁 + Condition 实现同一等待语义。
        val outputLock = ReentrantLock()
        val outputChanged = outputLock.newCondition()
        @Volatile var closed = false
        /** 唤醒正在等待结束标记的 send()（进程退出或会话被关闭时都必须调用）。 */
        fun wake() {
            outputLock.lock()
            try { outputChanged.signalAll() } finally { outputLock.unlock() }
        }
        val thread = Thread {
            try {
                reader.forEachLine { line ->
                    outputLock.lock()
                    try {
                        output.append(line).append('\n')
                        outputChanged.signalAll() // 唤醒等待结束标记的 send()，替代原来 50ms 轮询
                    } finally {
                        outputLock.unlock()
                    }
                }
            } catch (_: Exception) {}
            closed = true
            wake()
        }
    }

    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Session>()

    fun open(label: String? = null): String {
        val id = label?.takeIf { it.isNotBlank() } ?: "sh-${UUID.randomUUID().toString().take(8)}"
        close(id)
        val builder = ProcessBuilder("/system/bin/sh")
            .redirectErrorStream(true)
            .directory(File("/storage/emulated/0"))
        // terminal 会话获得 app-uid 原生运行时 PATH，但不在 shell 进程级注入
        // LD_LIBRARY_PATH（F5/F10）：运行时命令由下方 shell 函数逐个隔离环境。
        AppNativeRuntime.applyEnv(builder.environment(), includeLibraryPath = false)
        val process = builder.start()
        // 先写入运行时包装函数，保证会话第一条命令就能用 node/python/pip，
        // 且同会话执行 curl/screencap 等系统二进制不会加载运行时旧库。
        val init = AppNativeRuntime.shellFunctions()
        if (init.isNotEmpty()) {
            try {
                process.outputStream.write(init.toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
            } catch (_: Exception) {}
        }
        val session = Session(
            id, process, process.outputStream,
            BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8)),
        )
        session.thread.isDaemon = true
        session.thread.start()
        sessions[id] = session
        return id
    }

    /**
     * 发送一条命令，返回它产生的输出（不含结束标记）。
     * 未知/已关闭会话一律返回带 `错误：` 前缀的明确失败文本，绝不静默当作成功执行。
     */
    fun send(id: String, command: String, timeoutMs: Long = 20_000): String {
        val s = sessions[id] ?: return "错误：terminal 会话不存在：$id（未执行任何命令）"
        if (s.closed) return "错误：terminal 会话已关闭：$id（未执行任何命令）"
        // dshctl 是内建命令：由 Kotlin 调度设备权限。仅当整行就是 dshctl 时
        // 拦截；复合命令（id; dshctl status）交给 shell，避免把分号当成 argv。
        val trimmedCommand = command.trim()
        if (trimmedCommand.startsWith("dshctl", ignoreCase = true) &&
            (trimmedCommand.length == 6 || trimmedCommand[6].isWhitespace())
        ) {
            commandHandler?.invoke(trimmedCommand)?.let { return it }
        }
        val marker = "__DSH_SH_DONE_" + UUID.randomUUID().toString().replace("-", "") + "__"
        return synchronized(s.stdin) {
            // 上一条命令超时后缓冲里会留下残输出；不清理就会并进本次结果（串台）。
            s.outputLock.lock()
            try { s.output.setLength(0) } finally { s.outputLock.unlock() }
            try {
                s.stdin.write((command + "\n").toByteArray(Charsets.UTF_8))
                s.stdin.flush()
                s.stdin.write(("echo $marker\n").toByteArray(Charsets.UTF_8))
                s.stdin.flush()
            } catch (e: Exception) {
                return@synchronized "错误：写入 terminal 会话失败：$id（${e.message ?: e.javaClass.simpleName}）"
            }
            val deadline = System.currentTimeMillis() + timeoutMs
            // 原来每 50ms 轮询 output；改为由写线程 signal 唤醒：
            // 检查顺序（先找标记、再看 deadline）与错误文本不变，标记写入后立即唤醒，
            // 无输出时仍在同一 deadline 超时，不会提前成功或吞掉异常。
            s.outputLock.lock()
            try {
                while (System.currentTimeMillis() < deadline) {
                    val idx = s.output.indexOf(marker)
                    if (idx >= 0) {
                        val text = s.output.substring(0, idx)
                        s.output.setLength(0)
                        return@synchronized text
                    }
                    // 进程退出/会话关闭必须立即返回明确错误，不能干等到超时。
                    if (s.closed) break
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining > 0) s.outputChanged.await(remaining, TimeUnit.MILLISECONDS)
                }
            } finally {
                s.outputLock.unlock()
            }
            if (s.closed) "错误：terminal 会话已关闭：$id（命令结果未返回）"
            else "错误：terminal 命令超时（${timeoutMs}ms）：$command"
        }
    }

    /** 关闭会话；未知会话返回 false，绝不静默成功。 */
    fun close(id: String): Boolean {
        val s = sessions.remove(id) ?: return false
        s.closed = true
        s.wake()
        try { s.stdin.close() } catch (_: Exception) {}
        s.process.destroy()
        try { s.thread.join(500) } catch (_: Exception) {}
        s.wake()
        return true
    }

    fun list(): JSONArray = JSONArray().also { arr ->
        sessions.keys.forEach { id -> arr.put(JSONObject().put("id", id).put("running", !(sessions[id]?.closed ?: true))) }
    }

    fun closeAll() = sessions.keys.toList().forEach { close(it) }
}
