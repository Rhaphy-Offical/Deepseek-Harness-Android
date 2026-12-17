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
 * 做法：**先按 shell 语法解析，再看 argv[0] 是不是 dshctl**（[ShellParser]）。
 * 静态参数的调用点若位于管道、重定向或命令替换中，先在宿主侧求值，再把真实输出
 * 作为字面量写回命令行，由设备 shell 正常完成管道过滤/重定向/替换；其余调用点
 * （循环体内含变量展开等）继续使用「取参数 + 打标记」方案，执行完由宿主回填。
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
        /** 改写后的命令（dshctl 调用点被替换成取参 + 打标记的片段，或已求值的 printf 片段）。 */
        val rewritten: String,
        /** 仍需宿主回填的 dshctl 调用点，按出现顺序。 */
        val invocations: List<Invocation>,
    )

    /**
     * 生成执行计划。命令里没有可拦截的 dshctl 时返回 null（按普通 shell 命令执行）。
     *
     * @param command 原始命令行。
     * @param evaluate 宿主执行单条 `dshctl ...` 并返回输出（含换行）；null 表示未接入。
     * @param runShell 执行一段包含 dshctl 的命令替换内部命令并返回 stdout；用于 `$(...)` / 反引号。
     *   无法安全求值时返回 null，保留原样。
     */
    fun plan(
        command: String,
        evaluate: ((String) -> String?)? = null,
        runShell: ((String) -> String?)? = null,
    ): Plan? {
        // 1) 先展开包含 dshctl 的命令替换 $(...) / `...`（仅静态可求值时）。
        val expanded = if (evaluate != null || runShell != null) {
            expandCommandSubstitutions(command, evaluate, runShell)
        } else command

        val segments = ShellParser.parse(expanded)
        if (segments.isEmpty()) return null

        val targets = mutableListOf<Target>()
        for (segment in segments) {
            val idx = segment.commandTokenIndex()
            if (idx < 0) continue
            if (!segment.tokens[idx].text.equals("dshctl", ignoreCase = true)) continue
            val tokens = segment.tokens
            var argEndIndex = idx
            var hasRedirection = false
            for (j in idx + 1 until tokens.size) {
                if (isRedirectionToken(tokens[j].text)) {
                    hasRedirection = true
                    break
                }
                argEndIndex = j
            }
            val rawArgs = if (argEndIndex > idx) {
                expanded.substring(tokens[idx + 1].start, tokens[argEndIndex].end)
            } else ""
            val argEnd = if (argEndIndex > idx) tokens[argEndIndex].end else tokens[idx].end
            val dynamic = containsUnquotedDynamic(rawArgs)
            val inPipe = nextNonSpace(expanded, segment.end) == '|' ||
                prevNonSpace(expanded, segment.start) == '|'
            targets.add(
                Target(
                    commandToken = tokens[idx],
                    rawArgs = rawArgs,
                    argEnd = argEnd,
                    hasRedirection = hasRedirection,
                    inPipe = inPipe,
                    dynamic = dynamic,
                ),
            )
        }
        // 命令替换已全部在宿主侧展开（结果里不再有 dshctl 调用点）：仍需返回改写后的命令，
        // 否则 DeviceShell 会把它当成「无法拦截的 dshctl 写法」误报 126。
        if (targets.isEmpty()) {
            return if (expanded != command) Plan(expanded, emptyList()) else null
        }
        if (targets.size > MAX_INVOCATIONS) return null

        // 命令替换展开后可能出现同名 dshctl 文本（例如输出内容），这里只处理实际调用点。
        val invocations = mutableListOf<Invocation>()
        val sb = StringBuilder()
        var cursor = 0
        var n = 0
        for (target in targets) {
            if (target.commandToken.start < cursor) continue
            val needsPreResolve = (target.inPipe || target.hasRedirection)
            if (needsPreResolve && !target.dynamic && evaluate != null) {
                val args = if (target.rawArgs.isBlank()) emptyList() else ShellParser.tokenizeLine(target.rawArgs)
                // DshCtl.run 按空白切分参数（不剥引号），所以这里直接以空格拼接已展开的参数。
                val line = if (args.isEmpty()) "dshctl" else "dshctl " + args.joinToString(" ")
                val output = try { evaluate(line) } catch (_: Exception) { null }
                if (output != null) {
                    sb.append(expanded, cursor, target.commandToken.start)
                    // 去掉一个结尾换行：与 $(...) 的命令替换语义一致，同时避免管道中多出空行；
                    // 重定向到文件时保留输出本身的换行。
                    val text = if (target.inPipe) output.removeSuffix("\n") else output
                    sb.append("printf '%s' ").append(ShellParser.shellQuote(text))
                    cursor = target.argEnd
                    continue
                }
            }
            if (target.dynamic && target.hasRedirection) {
                // 动态参数 + 重定向：标记会被写进重定向目标，宿主无法可靠回填。
                return null
            }
            sb.append(expanded, cursor, target.commandToken.start)
            val begin = "__DSH_CTL_${n}_BEGIN_$TOKEN"
            val end = "__DSH_CTL_${n}_END_$TOKEN"
            sb.append("printf '%s' '").append(begin).append("'; ")
            sb.append("( set -- ").append(target.rawArgs).append("; printf '%s\\0' \"$@\" ); ")
            sb.append("printf '%s' '").append(end).append("'")
            invocations.add(Invocation(begin, end))
            cursor = target.argEnd
            n++
        }
        sb.append(expanded, cursor, expanded.length)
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
        /** 参数（含 dshctl 词本身）在命令中的结束位置；redirection token 不在其中。 */
        val argEnd: Int,
        val hasRedirection: Boolean,
        val inPipe: Boolean,
        val dynamic: Boolean,
    )

    private fun isRedirectionToken(token: String): Boolean =
        Regex("^[0-9]*(>>?|<)(&[0-9]+|-)?$").matches(token) ||
            Regex("^[0-9]*(>>?|<).*").matches(token) ||
            token == "&>" || token == "&>>"

    private fun nextNonSpace(text: String, from: Int): Char? {
        var i = from
        while (i < text.length && text[i].isWhitespace()) i++
        return if (i < text.length) text[i] else null
    }

    private fun prevNonSpace(text: String, from: Int): Char? {
        var i = from - 1
        while (i >= 0 && text[i].isWhitespace()) i--
        return if (i >= 0) text[i] else null
    }

    /** 参数里是否有 shell 展开语义（变量、命令替换、通配符）。单引号里的字符是字面量。 */
    private fun containsUnquotedDynamic(text: String): Boolean {
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (quote != null) {
                if (quote == '"' && ch == '\\') { i += 2; continue }
                if (ch == quote) quote = null
                // 双引号内 $ 与反引号仍会展开
                if (quote == '"' && (ch == '$' || ch == '`')) return true
                i++
                continue
            }
            when (ch) {
                '\\' -> { i += 2; continue }
                '\'' -> { quote = '\''; i++; continue }
                '"' -> { quote = '"'; i++; continue }
                '$', '`', '*', '?', '[' -> return true
            }
            i++
        }
        return false
    }

    /**
     * 将命令里包含 dshctl 的 `$(...)` / 反引号替换成宿主求值后的字面量。
     * 单引号内的内容按 shell 语义不展开，跳过。
     */
    private fun expandCommandSubstitutions(
        command: String,
        evaluate: ((String) -> String?)?,
        runShell: ((String) -> String?)?,
    ): String {
        if (!command.contains("dshctl")) return command
        val sb = StringBuilder()
        var i = 0
        var inSingle = false
        var inDouble = false
        while (i < command.length) {
            val ch = command[i]
            if (inSingle) {
                sb.append(ch)
                if (ch == '\'') inSingle = false
                i++
                continue
            }
            if (ch == '\\' && i + 1 < command.length) {
                sb.append(ch).append(command[i + 1])
                i += 2
                continue
            }
            if (ch == '\'' && !inDouble) {
                inSingle = true
                sb.append(ch)
                i++
                continue
            }
            if (ch == '"') {
                inDouble = !inDouble
                sb.append(ch)
                i++
                continue
            }
            if (ch == '$' && i + 1 < command.length && command[i + 1] == '(' &&
                !(i + 2 < command.length && command[i + 2] == '(')
            ) {
                val end = skipCommandSubstitution(command, i + 2)
                val inner = command.substring(i + 2, if (end <= command.length && end > i + 2 && command[end - 1] == ')') end - 1 else end)
                if (inner.contains("dshctl")) {
                    val replacement = evaluateSubstitution(inner, evaluate, runShell, if (inDouble) '"' else null)
                    if (replacement != null) {
                        sb.append(replacement)
                        i = end
                        continue
                    }
                }
            }
            if (ch == '`' && !inDouble || ch == '`' && inDouble) {
                val close = command.indexOf('`', i + 1)
                if (close > i) {
                    val inner = command.substring(i + 1, close)
                    if (inner.contains("dshctl")) {
                        val replacement = evaluateSubstitution(inner, evaluate, runShell, if (inDouble) '"' else null)
                        if (replacement != null) {
                            sb.append(replacement)
                            i = close + 1
                            continue
                        }
                    }
                }
            }
            sb.append(ch)
            i++
        }
        return sb.toString()
    }

    private fun evaluateSubstitution(
        inner: String,
        evaluate: ((String) -> String?)?,
        runShell: ((String) -> String?)?,
        quoteContext: Char?,
    ): String? {
        val text = try {
            runShell?.invoke(inner) ?: run {
                if (evaluate == null) return null
                val segments = ShellParser.parse(inner.trim())
                if (segments.size != 1) return null
                val seg = segments.first()
                val idx = seg.commandTokenIndex()
                if (idx < 0 || !seg.tokens[idx].text.equals("dshctl", ignoreCase = true)) return null
                if (seg.tokens.size != idx + 1 && seg.tokens.drop(idx + 1).any { isRedirectionToken(it.text) }) return null
                val args = seg.tokens.drop(idx + 1).map { it.text }
                val line = if (args.isEmpty()) "dshctl" else "dshctl " + args.joinToString(" ")
                evaluate(line)
            }
        } catch (_: Exception) {
            null
        } ?: return null
        val value = text.trimEnd('\n')
        return if (quoteContext == '"') {
            // 双引号内不能再套单引号字面量，直接转义后拼入。
            val escaped = value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("$", "\\$")
                .replace("`", "\\`")
            escaped
        } else {
            ShellParser.shellQuote(value)
        }
    }

    private fun skipCommandSubstitution(command: String, from: Int): Int {
        var depth = 1
        var i = from
        var quote: Char? = null
        while (i < command.length) {
            val ch = command[i]
            if (quote != null) {
                if (quote == '"' && ch == '\\') { i += 2; continue }
                if (ch == quote) quote = null
                i++
                continue
            }
            when (ch) {
                '\\' -> { i += 2; continue }
                '\'', '"' -> { quote = ch; i++; continue }
                '(' -> { depth++; i++; continue }
                ')' -> { depth--; i++; if (depth == 0) return i; continue }
            }
            i++
        }
        return command.length
    }

    /** 一次进程内共享的随机串，避免与命令输出内容撞标记。 */
    private val TOKEN: String = java.util.UUID.randomUUID().toString().replace("-", "").take(12)
}