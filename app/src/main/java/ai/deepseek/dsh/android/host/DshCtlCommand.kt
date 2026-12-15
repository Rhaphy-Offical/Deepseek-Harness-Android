package ai.deepseek.dsh.android.host

/**
 * `dshctl` 内建命令的执行计划与结果回填。
 *
 * D2 的核心问题：宿主此前用「原文字符串」去拦截/替换 `dshctl`：
 *  - 复合语句（`for f in *; do dshctl fs read "$f"; done`）被按 `;` 切成碎片，
 *    `for` / `do` / `done` 各自成段，shell 报 `unmatched 'for'` / `unexpected 'do'`；
 *  - 变量没有机会展开（`dshctl fs write "$p" x` 里的 `$p` 是字面量）；
 *  - `command -v dshctl` 查不到它，agent 无从判断它是内建命令。
 *
 * 现在的做法：**先按 shell 语法解析，再看 argv[0] 是不是 dshctl**（[ShellParser]），
 * 命中后不替换原文，而是把该调用点改写成一段「取参数 + 打标记」的 shell 片段：
 *
 *     ( set -- <原始参数文本>; printf '%s\0' "$@" )
 *
 * 外加一对标记：
 *
 *     printf '%s' '<BEGIN>'; ( ... ); printf '%s' '<END>'
 *
 * 这样：
 *  - `$var`、通配符、`$(...)` 都由 shell 自己展开，语义与真实命令一致；
 *  - 整条命令只跑一次，复合语句（循环/条件）结构完整，不会被切碎；
 *  - 循环体内的 dshctl 每轮迭代都会打一次标记，宿主据此逐次执行内建命令；
 *  - 宿主侧执行完后，把 stdout 里成对的标记连同参数换成内建命令的真实输出，
 *    输出的位置与真实执行一致。
 *
 * 参数之间用 NUL 分隔，因此参数里的空格、换行都能原样传回宿主。
 */
internal object DshCtlCommand {

    /** 单次命令里最多允许多少个 dshctl 调用点，避免异常输入把宿主打爆。 */
    private const val MAX_INVOCATIONS = 16

    /** 一个 dshctl 调用点的占位信息。 */
    data class Invocation(
        /** stdout 中的开始标记。 */
        val begin: String,
        /** stdout 中的结束标记。 */
        val end: String,
    )

    /** 一次命令的执行计划。 */
    data class Plan(
        /** 改写后的命令（dshctl 调用点被替换成取参 + 打标记的片段）。 */
        val rewritten: String,
        /** 所有 dshctl 调用点，按出现顺序。 */
        val invocations: List<Invocation>,
    )

    /**
     * 生成执行计划。命令里没有可拦截的 dshctl 时返回 null（按普通 shell 命令执行）。
     *
     * 无法安全拦截的写法（管道/重定向/命令替换里的 dshctl）同样返回 null，
     * 由调用方决定是原样交给 shell 还是明确报错。
     */
    fun plan(command: String): Plan? {
        val segments = ShellParser.parse(command)
        if (segments.isEmpty()) return null

        val targets = mutableListOf<Target>()
        for (segment in segments) {
            val idx = segment.commandTokenIndex()
            if (idx < 0) continue
            if (!segment.tokens[idx].text.equals("dshctl", ignoreCase = true)) continue
            val rawArgs = rawArgsOf(command, segment, idx) ?: return null // 含管道/重定向等，无法安全拦截
            targets.add(Target(segment.tokens[idx], rawArgs))
        }
        if (targets.isEmpty()) return null
        if (targets.size > MAX_INVOCATIONS) return null

        val invocations = mutableListOf<Invocation>()
        val sb = StringBuilder()
        var cursor = 0
        for ((n, target) in targets.withIndex()) {
            sb.append(command, cursor, target.commandToken.start)
            val begin = "__DSH_CTL_${n}_BEGIN_$TOKEN"
            val end = "__DSH_CTL_${n}_END_$TOKEN"
            sb.append("printf '%s' '").append(begin).append("'; ")
            sb.append("( set -- ").append(target.rawArgs).append("; printf '%s\\0' \"$@\" ); ")
            sb.append("printf '%s' '").append(end).append("'")
            invocations.add(Invocation(begin, end))
            cursor = target.commandToken.end
        }
        sb.append(command, cursor, command.length)
        return Plan(sb.toString(), invocations)
    }

    /**
     * `command -v dshctl` / `type dshctl` / `which dshctl` 这类探测：
     * dshctl 是宿主内建命令，不在 PATH 上，如实说明即可（返回 null 表示不是这类探测）。
     */
    fun probe(command: String): String? {
        val segments = ShellParser.parse(command)
        if (segments.size != 1) return null
        val segment = segments.first()
        val idx = segment.commandTokenIndex()
        if (idx < 0) return null
        val head = segment.tokens[idx].text
        if (head != "command" && head != "type" && head != "which") return null
        val mentionsDshctl = segment.tokens.drop(idx + 1).any { it.text == "dshctl" }
        if (!mentionsDshctl) return null
        return "dshctl: host built-in command (provided by the DSH Android host; not a file on PATH)\n" +
            "用法：dshctl help"
    }

    /**
     * 把 stdout 里的标记段落换成内建命令的真实输出。
     *
     * @param handler 执行 dshctl：入参是完整的 `dshctl ...` 命令行，返回命令输出文本。
     */
    fun resolve(stdout: String, plan: Plan, handler: (String) -> String?): String {
        if (plan.invocations.isEmpty()) return stdout
        var result = stdout
        for (invocation in plan.invocations) {
            // 循环体内的 dshctl 会打多次标记，逐次替换。
            while (true) {
                val begin = result.indexOf(invocation.begin)
                if (begin < 0) break
                val end = result.indexOf(invocation.end, begin)
                if (end < 0) break
                val argBlock = result.substring(begin + invocation.begin.length, end)
                val args = argBlock.split('\u0000').filter { it.isNotEmpty() }
                val command = (listOf("dshctl") + args).joinToString(" ")
                val output = try {
                    handler(command)
                } catch (e: Exception) {
                    "dshctl: 执行失败：${e.message ?: e.javaClass.simpleName}"
                } ?: "dshctl: 宿主调度器未就绪"
                result = result.substring(0, begin) +
                    output.removeSuffix("\n") +
                    result.substring(end + invocation.end.length)
            }
        }
        return result
    }

    private data class Target(
        /** dshctl 这个词在原命令中的跨度。 */
        val commandToken: ShellParser.Token,
        /** dshctl 之后的原始参数文本（未展开）。 */
        val rawArgs: String,
    )

    /**
     * 取出 dshctl 之后的原始参数文本。
     * 段内出现管道、重定向或命令替换时返回 null —— 这些情况下内建命令无法安全地
     * 「先取参数再回填」，宁可交给上层明确报错，也不要做出与真实执行不一致的结果。
     */
    private fun rawArgsOf(command: String, segment: ShellParser.Segment, commandIndex: Int): String? {
        val tokens = segment.tokens
        if (commandIndex + 1 >= tokens.size) return ""
        val first = tokens[commandIndex + 1].start
        val last = tokens.last().end
        val raw = command.substring(first, last)
        if (containsShellMeta(raw)) return null
        return raw
    }

    /** 参数字符串里是否含有管道/重定向/命令替换等 shell 元字符。 */
    private fun containsShellMeta(text: String): Boolean {
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (quote != null) {
                if (ch == '\\' && quote == '"') { i += 2; continue }
                if (ch == quote) quote = null
                i++
                continue
            }
            when (ch) {
                '\\' -> { i += 2; continue }
                '\'', '"' -> { quote = ch; i++; continue }
                '|', '>', '<', '`' -> return true
                '$' -> if (i + 1 < text.length && text[i + 1] == '(') return true
            }
            i++
        }
        return false
    }

    /** 一次进程内共享的随机串，避免与命令输出内容撞标记。 */
    private val TOKEN: String = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
}
