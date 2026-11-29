package ai.deepseek.dsh.android.host

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 终端流服务：每个会话是一个常驻的 `/system/bin/sh` 真进程（App UID），
 * 通过 stdin/stdout 管道做**持续字节流**，而不是「发一行 → 读到 marker」。
 *
 * 与 [PersistentShell] 的区别：这里不追加结束标记、不等命令结束，
 * 子进程 stdout 一有输出就推给订阅者；调用方因此可以把 xterm.js 的
 * onData 直接接到 stdin、把 stdout 直接写回 xterm.js。
 *
 * 边界：这是管道，不是 PTY。没有 isatty、没有前台进程组、没有信号、
 * 没有窗口大小；依赖 tty 的程序（vim/top/ssh）不能按桌面语义工作。
 */
class TerminalStreamService(private val defaultCwd: File? = null) {

    private class Session(
        val id: String,
        val process: Process,
        val stdin: OutputStream,
    ) {
        val dataListeners = CopyOnWriteArrayList<(String) -> Unit>()
        val endListeners = CopyOnWriteArrayList<() -> Unit>()
        @Volatile var closed = false
    }

    private val sessions = ConcurrentHashMap<String, Session>()

    /** 启动一个会话并立即开始把 stdout/stderr（已合并）推给订阅者。 */
    fun open(cwd: String? = null): String {
        val id = "stream-" + UUID.randomUUID().toString().replace("-", "").take(10)
        val dir = cwd?.let { runCatching { File(it) }.getOrNull() }
            ?.takeIf { it.isDirectory }
            ?: defaultCwd
        val builder = ProcessBuilder("/system/bin/sh").redirectErrorStream(true)
        if (dir != null && dir.isDirectory) builder.directory(dir)
        val process = builder.start()
        val session = Session(id, process, process.outputStream)
        sessions[id] = session

        Thread {
            val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            val buf = CharArray(2048)
            try {
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    val text = String(buf, 0, n)
                    session.dataListeners.forEach { listener ->
                        runCatching { listener(text) }
                    }
                }
            } catch (_: Exception) {
                // 进程被关闭 / 管道断开，按结束处理。
            }
            session.closed = true
            session.endListeners.forEach { listener -> runCatching { listener() } }
        }.apply { isDaemon = true; name = "dsh-term-$id"; start() }

        return id
    }

    /** 把一段（可能是控制字符的）文本写进 shell stdin。 */
    fun write(id: String, text: String): Boolean {
        val session = sessions[id] ?: return false
        if (session.closed) return false
        return try {
            synchronized(session.stdin) {
                session.stdin.write(text.toByteArray(Charsets.UTF_8))
                session.stdin.flush()
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /** 注册流式订阅；onEnd 在进程退出或会话关闭时恰好触发一次（尽力而为）。 */
    fun subscribe(id: String, onData: (String) -> Unit, onEnd: () -> Unit): Boolean {
        val session = sessions[id] ?: return false
        if (session.closed) return false
        session.dataListeners.add(onData)
        session.endListeners.add(onEnd)
        return true
    }

    fun unsubscribe(id: String, onData: (String) -> Unit, onEnd: () -> Unit) {
        sessions[id]?.let { session ->
            session.dataListeners.remove(onData)
            session.endListeners.remove(onEnd)
        }
    }

    /** 关闭会话（杀掉 shell）；幂等，未知会话返回 false。 */
    fun close(id: String): Boolean {
        val session = sessions.remove(id) ?: return false
        session.closed = true
        try { session.stdin.close() } catch (_: Exception) {}
        session.process.destroy()
        session.endListeners.forEach { listener -> runCatching { listener() } }
        return true
    }

    fun closeAll() = sessions.keys.toList().forEach { close(it) }
}
