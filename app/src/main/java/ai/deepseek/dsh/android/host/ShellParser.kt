package ai.deepseek.dsh.android.host

/**
 * 轻量 shell 语法解析：把一条命令行拆成「简单命令」序列，并给出每个词的原文跨度。
 *
 * 存在的理由（D2）：`dshctl` 是宿主内建命令，不是磁盘上的可执行文件，因此必须在
 * **命令解析之后**按 argv[0] 判断它是不是被调用的命令，而不是拿原始字符串做替换/前缀匹配。
 * 早期实现用 `startsWith("dshctl")` 判定，于是：
 * - `echo dshctl`、`command -v dshctl` 这类并不是调用 dshctl 的写法也会被劫持；
 * - 复合语句（`for ...; do dshctl ...; done`）整条被当成一个 argv，分号被拼进参数；
 * - 词边界判断依赖「字符 6 是空白」，`dshctlx` / `dshctl.foo` 这类会被误判。
 *
 * 这里只实现 DSH 需要的子集：引号、转义、`$(...)` 命令替换、`;` `&&` `||` `|` `&` 分隔，
 * 以及 `do` / `then` / `else` / `{` / `!` 这些「命令位置」引导词之后的命令词。
 * 未覆盖的语法（进程替换、here-doc、算术展开等）一律原样透传给 shell，不假装支持。
 */
internal object ShellParser {

    /** 这些词出现在命令位置时，其后的第一个词才是真正的命令词。 */
    private val CONTROL_KEYWORDS = setOf("do", "then", "else", "{", "!", "time")

    /** 一个词：text 是去掉引号后的内容，start/end 是它在原始命令中的跨度。 */
    data class Token(val text: String, val start: Int, val end: Int)

    /** 一个简单命令：tokens 为按顺序排列的词。 */
    data class Segment(val start: Int, val end: Int, val tokens: List<Token>) {

        /**
         * 命令词在 [tokens] 中的下标：
         * 跳过 `do/then/else/{/!/time` 等引导词，跳过前置的 `FOO=bar` 环境变量赋值。
         * 没有可用命令词时返回 -1。
         */
        fun commandTokenIndex(): Int {
            var i = 0
            while (i < tokens.size && isAssignment(tokens[i].text)) i++
            if (i < tokens.size && CONTROL_KEYWORDS.contains(tokens[i].text)) i++
            while (i < tokens.size && isAssignment(tokens[i].text)) i++
            return if (i < tokens.size) i else -1
        }

        /** 命令词的原文（去掉引号）。 */
        fun commandWord(): String? {
            val idx = commandTokenIndex()
            return if (idx < 0) null else tokens[idx].text
        }

    }

    private fun isAssignment(word: String): Boolean {
        val eq = word.indexOf('=')
        if (eq <= 0) return false
        val name = word.substring(0, eq)
        return name.all { it.isLetterOrDigit() || it == '_' } && name.first().isLetter()
    }

    /**
     * 解析命令行为简单命令序列。返回的 segment 之间用 `;` `&&` `||` `|` `&` 或换行分隔，
     * 每个 segment 只包含**顶层**内容：`$(...)`、反引号、引号内的分隔符都不会切段。
     */
    fun parse(command: String): List<Segment> {
        val segments = mutableListOf<Segment>()
        var segStart = -1
        var i = 0
        var quote: Char? = null
        var parenDepth = 0
        while (i < command.length) {
            val ch = command[i]
            if (quote != null) {
                if (ch == '\\' && quote == '"') { i += 2; continue }
                if (ch == quote) quote = null
                i++
                continue
            }
            when {
                ch == '\\' -> { i += 2; continue }
                ch == '\'' || ch == '"' -> { quote = ch; i++; continue }
                ch == '$' && i + 1 < command.length && command[i + 1] == '(' -> {
                    // 命令替换：整段跳过，内部的分隔符不切段。
                    val end = skipCommandSubstitution(command, i + 2)
                    i = end
                    continue
                }
                ch == '`' -> {
                    val end = skipBacktick(command, i + 1)
                    i = end
                    continue
                }
                ch == '(' -> { parenDepth++; i++; continue }
                ch == ')' -> { if (parenDepth > 0) parenDepth--; i++; continue }
                parenDepth > 0 -> { i++; continue }
                ch == '\n' -> {
                    flush(command, segments, segStart, i)
                    segStart = -1
                    i++
                    continue
                }
                ch == ';' || ch == '&' || ch == '|' -> {
                    flush(command, segments, segStart, i)
                    segStart = -1
                    // `&&` / `||` 是双字符分隔符，整体跳过
                    if ((ch == '&' || ch == '|') && i + 1 < command.length && command[i + 1] == ch) i++
                    i++
                    continue
                }
                else -> {
                    if (segStart < 0 && !ch.isWhitespace()) segStart = i
                    i++
                    continue
                }
            }
        }
        flush(command, segments, segStart, command.length)
        return segments
    }

    private fun flush(command: String, segments: MutableList<Segment>, start: Int, end: Int) {
        if (start < 0) return
        val text = command.substring(start, end)
        if (text.isBlank()) return
        segments.add(Segment(start, end, tokenize(command, start, end)))
    }

    /** 跳过 `$( ... )` 的内容，返回 `)` 之后的位置。 */
    private fun skipCommandSubstitution(command: String, from: Int): Int {
        var depth = 1
        var i = from
        var quote: Char? = null
        while (i < command.length) {
            val ch = command[i]
            if (quote != null) {
                if (ch == '\\' && quote == '"') { i += 2; continue }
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

    /** 跳过反引号内容，返回结束反引号之后的位置。 */
    private fun skipBacktick(command: String, from: Int): Int {
        var i = from
        while (i < command.length) {
            if (command[i] == '`') return i + 1
            if (command[i] == '\\') { i += 2; continue }
            i++
        }
        return command.length
    }

    /** 把 [start,end) 切成词；引号内的空白不作为分隔符。 */
    private fun tokenize(command: String, start: Int, end: Int): List<Token> {
        val tokens = mutableListOf<Token>()
        var i = start
        while (i < end) {
            while (i < end && command[i].isWhitespace()) i++
            if (i >= end) break
            val tokenStart = i
            val sb = StringBuilder()
            while (i < end && !command[i].isWhitespace()) {
                val ch = command[i]
                when {
                    ch == '\\' && i + 1 < end -> { sb.append(command[i + 1]); i += 2; continue }
                    ch == '\'' -> {
                        i++
                        while (i < end && command[i] != '\'') { sb.append(command[i]); i++ }
                        if (i < end) i++
                        continue
                    }
                    ch == '"' -> {
                        i++
                        while (i < end && command[i] != '"') {
                            if (command[i] == '\\' && i + 1 < end) { sb.append(command[i + 1]); i += 2; continue }
                            sb.append(command[i]); i++
                        }
                        if (i < end) i++
                        continue
                    }
                    else -> { sb.append(ch); i++; continue }
                }
            }
            tokens.add(Token(sb.toString(), tokenStart, i))
        }
        return tokens
    }

    /** 生成 shell 单引号字面量，用于把宿主执行结果安全地嵌回命令行。 */
    fun shellQuote(text: String): String = "'" + text.replace("'", "'\\''") + "'"

    /**
     * 把一条命令行按词切分（尊重引号与转义），返回去掉引号后的词列表。
     * 与 [parse] 不同，这里不做段拆分，只做词切分——用于 `dshctl` 这类
     * 「第一个词是命令名、后面是参数」的内建命令解析。
     */
    fun tokenizeLine(line: String): List<String> = tokenize(line, 0, line.length).map { it.text }
}
