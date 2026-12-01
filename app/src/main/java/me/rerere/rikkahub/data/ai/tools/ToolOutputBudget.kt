package me.rerere.rikkahub.data.ai.tools

import me.rerere.ai.ui.UIMessagePart

/**
 * 工具输出预算 —— 所有工具结果的统一硬上限。
 *
 * 目的：一次工具调用最多往上下文里灌 6K tokens，避免 `env_read_file` 这种
 * 「2MB 文本原样返回」把上下文直接撑爆。数字和后面压缩引擎/上下文条共用。
 *
 * 单位说明：字节数是 UTF-8 字节；行数是物理行。token 只用于启发式估算
 * （CJK 1 字 ≈ 1 token，其它 4 字符 ≈ 1 token），P0 的 TokenEstimator 会用
 * jtokkit 精确算，但工具这一层不能依赖 jtokkit 是否加载成功，所以先用轻量版。
 */
object ToolOutputBudget {
    /** 单次工具结果上限：约 6K tokens。 */
    const val SINGLE_MAX_TOKENS = 6_000
    const val SINGLE_MAX_BYTES = 24 * 1024
    const val SINGLE_MAX_LINES = 800

    /** 单行超长时最多保留这么多字符（头 + 尾），绝不能整行返回。 */
    const val MAX_LINE_CHARS = 2_000

    /** 单轮（一个用户回合内所有并行工具）总预算：约 16K tokens。 */
    const val TURN_MAX_TOKENS = 16_000

    /** 网页/脚本输出的单独上限（网页正文一行很长，单行上限放宽）。 */
    const val WEB_MAX_BYTES = 16 * 1024
    const val CODEMODE_MAX_BYTES = 16 * 1024

    data class Capped(
        val text: String,
        val truncated: Boolean = false,
        val omittedBytes: Int = 0,
        val omittedLines: Int = 0,
    )

    /** 轻量 token 估算；CJK 按字，其余按 4 字符。 */
    fun estimateTokens(text: String): Int {
        var cjk = 0
        var other = 0
        for (ch in text) {
            if (isCjk(ch)) cjk++ else other++
        }
        return cjk + (other + 3) / 4
    }

    fun isCjk(ch: Char): Boolean {
        val c = ch.code
        return c in 0x3000..0x303F ||   // CJK 标点
            c in 0x3040..0x30FF ||      // 假名
            c in 0x3400..0x4DBF ||      // 扩展 A
            c in 0x4E00..0x9FFF ||      // 基本区
            c in 0xAC00..0xD7AF ||      // 谚文
            c in 0xF900..0xFAFF ||      // 兼容表意
            c in 0xFF00..0xFFEF         // 全角
    }

    fun formatBytes(bytes: Int): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} KB"
        else -> "${bytes / (1024 * 1024)} MB"
    }

    /**
     * 头 + 尾截断（文件读取、网页抓取用）。
     * 中间省略，提示里带 [hint]（例如分页参数或完整内容路径）。
     */
    fun headTail(
        text: String,
        maxBytes: Int = SINGLE_MAX_BYTES,
        maxLines: Int = SINGLE_MAX_LINES,
        maxLineChars: Int = MAX_LINE_CHARS,
        headRatio: Float = 0.5f,
        hint: String? = null,
    ): Capped {
        if (text.isEmpty()) return Capped(text)
        val normalized = capLongLines(text, maxLineChars)
        val lines = normalized.split('\n')
        val sizes = IntArray(lines.size) { lines[it].toByteArray(Charsets.UTF_8).size + 1 }
        val totalBytes = sizes.sum()
        if (lines.size <= maxLines && totalBytes <= maxBytes) {
            return Capped(
                text = normalized,
                truncated = normalized !== text,
                omittedBytes = (text.toByteArray(Charsets.UTF_8).size - normalized.toByteArray(Charsets.UTF_8).size)
                    .coerceAtLeast(0),
            )
        }

        val halfLines = (maxLines / 2).coerceAtLeast(1)
        val headBudget = (maxBytes * headRatio).toInt().coerceAtLeast(1)
        val tailBudget = (maxBytes - headBudget).coerceAtLeast(1)

        var headEnd = 0
        var headBytes = 0
        while (headEnd < lines.size && headEnd < halfLines) {
            if (headBytes + sizes[headEnd] > headBudget) break
            headBytes += sizes[headEnd]
            headEnd++
        }
        var tailStart = lines.size
        var tailBytes = 0
        while (tailStart > headEnd && lines.size - tailStart < halfLines) {
            if (tailBytes + sizes[tailStart - 1] > tailBudget) break
            tailBytes += sizes[tailStart - 1]
            tailStart--
        }
        // 兜底：第一行就超过头预算（正常不会发生，capLongLines 已限单行长度）
        if (headEnd == 0 && lines.isNotEmpty()) {
            headEnd = 1
            headBytes = sizes[0]
        }

        val omittedLines = (tailStart - headEnd).coerceAtLeast(0)
        val omittedBytes = (totalBytes - headBytes - tailBytes).coerceAtLeast(0)
        val marker = buildString {
            append("[... omitted ")
            append(omittedLines).append(" line(s) / ").append(formatBytes(omittedBytes))
            append(" ...]")
            if (!hint.isNullOrBlank()) append(' ').append(hint)
        }

        val sb = StringBuilder(minOf(maxBytes + 512, normalized.length + marker.length + 64))
        for (i in 0 until headEnd) {
            if (i > 0) sb.append('\n')
            sb.append(lines[i])
        }
        if (sb.isNotEmpty()) sb.append('\n')
        sb.append(marker)
        if (tailStart < lines.size) {
            sb.append('\n')
            for (i in tailStart until lines.size) {
                if (i > tailStart) sb.append('\n')
                sb.append(lines[i])
            }
        }
        return Capped(sb.toString(), truncated = true, omittedBytes = omittedBytes, omittedLines = omittedLines)
    }

    /**
     * 只留尾部（命令/日志输出用：报错通常在最末尾）。
     */
    fun tail(
        text: String,
        maxBytes: Int = SINGLE_MAX_BYTES,
        maxLines: Int = SINGLE_MAX_LINES,
        maxLineChars: Int = MAX_LINE_CHARS,
    ): Capped {
        if (text.isEmpty()) return Capped(text)
        val normalized = capLongLines(text, maxLineChars)
        val lines = normalized.split('\n')
        val sizes = IntArray(lines.size) { lines[it].toByteArray(Charsets.UTF_8).size + 1 }
        val totalBytes = sizes.sum()

        var start = lines.size
        var bytes = 0
        while (start > 0 && lines.size - start < maxLines) {
            val next = bytes + sizes[start - 1]
            if (next > maxBytes) break
            bytes = next
            start--
        }
        if (start == 0) {
            val omitted = (text.toByteArray(Charsets.UTF_8).size - normalized.toByteArray(Charsets.UTF_8).size)
                .coerceAtLeast(0)
            return Capped(normalized, truncated = omitted > 0, omittedBytes = omitted)
        }

        val omittedLines = start
        val omittedBytes = (totalBytes - bytes).coerceAtLeast(0)
        val marker = "[... omitted $omittedLines line(s) / ${formatBytes(omittedBytes)} ...]"
        // 单行本身超预算：至少留这一行的尾部，不能整行吐出去
        if (start == lines.size - 1 && lines.size == 1) {
            val last = lines[0]
            val keep = minOf(last.length, maxBytes / 2)
            return Capped(
                "[one line is ${last.length} chars — showing its last $keep chars]\n${last.takeLast(keep)}",
                truncated = true,
                omittedBytes = omittedBytes,
                omittedLines = omittedLines,
            )
        }
        val kept = buildString {
            append(marker)
            append('\n')
            for (i in start until lines.size) {
                if (i > start) append('\n')
                append(lines[i])
            }
        }
        return Capped(kept, truncated = true, omittedBytes = omittedBytes, omittedLines = omittedLines)
    }

    /**
     * 单轮总预算：一轮里并行调用 10 个工具时，单个都合规、合计仍可能爆。
     * 超过 [maxTokens] 就从最长的结果开始裁（保留头尾），至少留 [MIN_PER_RESULT] tokens。
     */
    private data class Ref(val ti: Int, val pi: Int, val tokens: Int)

    fun enforceTurnBudget(
        tools: List<UIMessagePart.Tool>,
        maxTokens: Int = TURN_MAX_TOKENS,
    ): List<UIMessagePart.Tool> {
        val refs = buildList {
            tools.forEachIndexed { ti, tool ->
                tool.output.forEachIndexed { pi, part ->
                    if (part is UIMessagePart.Text) add(Ref(ti, pi, estimateTokens(part.text)))
                }
            }
        }
        val total = refs.sumOf { it.tokens }
        if (total <= maxTokens) return tools

        val replacements = HashMap<Pair<Int, Int>, String>()
        var excess = total - maxTokens
        for (ref in refs.sortedByDescending { it.tokens }) {
            if (excess <= 0) break
            if (ref.tokens <= MIN_PER_RESULT) continue
            val target = (ref.tokens - excess).coerceAtLeast(MIN_PER_RESULT)
            val old = (tools[ref.ti].output[ref.pi] as UIMessagePart.Text).text
            // token→字节的粗略换算：CJK 1 token≈3B，ASCII 1 token≈4B，取 3B 偏保守
            val capped = headTail(
                old,
                maxBytes = (target * 3).coerceAtLeast(2048),
                maxLines = Int.MAX_VALUE,
                maxLineChars = 4_000,
                hint = "[turn budget] result trimmed; ask for a narrower read if you need the middle.",
            )
            val newText = if (capped.text.length >= old.length && old.length > target * 3) {
                headTail(old, maxBytes = target * 2, maxLines = Int.MAX_VALUE, maxLineChars = 2_000).text
            } else capped.text
            replacements[ref.ti to ref.pi] = newText
            excess -= ref.tokens - estimateTokens(newText)
        }
        if (replacements.isEmpty()) return tools
        return tools.mapIndexed { ti, tool ->
            if (replacements.keys.none { it.first == ti }) tool
            else tool.copy(
                output = tool.output.mapIndexed { pi, part ->
                    val text = replacements[ti to pi]
                    if (text != null && part is UIMessagePart.Text) part.copy(text = text) else part
                }
            )
        }
    }

    /** 单轮预算下每个结果至少保留这么多 token，避免全被裁成一句话。 */
    private const val MIN_PER_RESULT = 1_000

    /** 把超长单行折成「头 + 标记 + 尾」，保证任何结果里不存在 2K 字符以上的单行。 */
    fun capLongLines(text: String, maxLineChars: Int = MAX_LINE_CHARS): String {
        if (text.length <= maxLineChars) return text
        val sb = StringBuilder(text.length.coerceAtMost(maxLineChars * 4))
        var start = 0
        while (true) {
            val nl = text.indexOf('\n', start)
            val end = if (nl < 0) text.length else nl
            val len = end - start
            if (len <= maxLineChars) {
                sb.append(text.substring(start, end))
            } else {
                val head = maxLineChars * 2 / 3
                val tail = maxLineChars - head
                sb.append(text.substring(start, start + head))
                sb.append(" …[line truncated ").append(len).append(" chars]… ")
                sb.append(text.substring(end - tail, end))
            }
            if (nl < 0) break
            sb.append('\n')
            start = nl + 1
        }
        return sb.toString()
    }
}
