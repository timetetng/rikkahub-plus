package me.rerere.rikkahub.data.ai

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart

/**
 * 文本退化护栏。
 *
 * 检查一条 assistant 消息的正文与思考，命中下列任一条件即视为退化：
 * - 同一码点连续 >= [MIN_CODEPOINT_RUN]
 * - 行级复读：后段只由少数几种行轮换组成
 * - 同一短语（2~20 字符）连续 >= [MIN_PHRASE_REPEAT] 次且总跨度 >= [MIN_PHRASE_SPAN]
 *
 * 命中后保留退化起点之前的 parts，其后的 parts 一并丢弃，返回新消息。不修改入参。
 */
object DegenerationGuard {

    /** 短语重复的判定次数。 */
    const val MIN_PHRASE_REPEAT = 8

    /** 短语重复的总跨度下限（字符）。防止 `}\n` 这类 2 字符 × 8 次误伤。 */
    const val MIN_PHRASE_SPAN = 24

    /** 短语长度区间。 */
    const val MIN_PHRASE_LEN = 2
    const val MAX_PHRASE_LEN = 20

    /** 单码点连续长度阈值。 */
    const val MIN_CODEPOINT_RUN = 200

    /** 行级复读里允许出现的不同行数上限。 */
    private const val MAX_DISTINCT_LINES = 12

    /** 后段行数 / 不同行数 的最小倍数，避免把「少量正常重复」算成退化。 */
    private const val MIN_REPEAT_RATIO = 3

    data class Result(
        /** 是否命中退化。 */
        val hit: Boolean,
        /** 退化起点（字符下标）；未命中为 -1。 */
        val index: Int = -1,
        /** 命中的原因，日志用。 */
        val reason: String = "",
        /** 截断后的消息；未命中时等于原消息。 */
        val message: UIMessage,
    )

    /**
     * 检查一条消息。只处理 text / reasoning 两种 part。
     * 命中后把该 part 截断到退化起点，并丢弃它之后的所有 part
     * （退化点之后的内容基本都是复读产物，包括瞎编的工具调用）。
     */
    fun scan(message: UIMessage): Result {
        for ((partIndex, part) in message.parts.withIndex()) {
            val content = when (part) {
                is UIMessagePart.Text -> part.text
                is UIMessagePart.Reasoning -> part.reasoning
                else -> continue
            }
            val found = findDegeneration(content) ?: continue
            val (cutIndex, reason) = found
            val truncated = message.parts.take(partIndex).toMutableList()
            if (cutIndex > 0) {
                truncated += when (part) {
                    is UIMessagePart.Text -> part.copy(text = part.text.take(cutIndex))
                    is UIMessagePart.Reasoning -> part.copy(reasoning = part.reasoning.take(cutIndex))
                    else -> part
                }
            }
            return Result(
                hit = true,
                index = cutIndex,
                reason = reason,
                message = message.copy(parts = truncated),
            )
        }
        return Result(hit = false, message = message)
    }

    /**
     * 只看尾部这一段。退化发生在生成末尾，前面几万字没必要每次重扫；
     * 而且每步都会调用一次，全量扫 200KB 文本会明显拖慢流式输出。
     */
    private const val SCAN_WINDOW = 20_000

    /** 短语复读的候选窗口（比整体窗口小，短句复读必然是密集的）。 */
    private const val PHRASE_WINDOW = 4_000

    /** 行级复读的扫描行数上限。 */
    private const val LINE_SCAN_LINES = 400

    /** 行级复读：后段至少这么多非空行。 */
    private const val LINE_RUN_MIN = 30

    /** 返回 (退化起点, 原因)；未命中返回 null。下标是相对完整文本的。 */
    fun findDegeneration(text: String): Pair<Int, String>? {
        // 顺序按「最确定」到「最宽松」：码点 run > 行级复读 > 短语复读。
        // 行级复读在前，专门兜「几种短句轮流出现」这种短语匹配抓不到的形态。
        findCodepointRun(text)?.let { return it }
        findLineRepeat(text)?.let { return it }
        return findPhraseRepeat(text)
    }

    /** 同一个字符连续太多次（`【【【…`）。 */
    private fun findCodepointRun(text: String): Pair<Int, String>? {
        val base = (text.length - SCAN_WINDOW).coerceAtLeast(0)
        val scan = if (base == 0) text else text.substring(base)
        var i = 0
        while (i < scan.length) {
            var j = i
            while (j + 1 < scan.length && scan[j + 1] == scan[i]) j++
            val run = j - i + 1
            if (run >= MIN_CODEPOINT_RUN) return (base + i) to "codepoint-run(${scan[i]},$run)"
            i = j + 1
        }
        return null
    }

    /**
     * 行级复读：几行短句轮流出现，单看短语凑不满连续 8 次，整段却只由不到
     * [MAX_DISTINCT_LINES] 种行组成。
     *
     * 从每个起点往后扩，新出现的不同行数不超过 [MAX_DISTINCT_LINES] 才继续；
     * 吃够 [LINE_RUN_MIN] 行、行数是不同行数的 [MIN_REPEAT_RATIO] 倍以上，
     * 且一半以上行含文字或数字，判为退化。空行不计入。
     */
    private fun findLineRepeat(text: String): Pair<Int, String>? {
        // (起始下标, 去空白后的行内容)
        val lines = ArrayList<Pair<Int, String>>()
        var pos = 0
        for (raw in text.split('\n')) {
            val trimmed = raw.trim()
            if (trimmed.isNotEmpty()) lines += pos to trimmed
            pos += raw.length + 1
        }
        val n = lines.size
        if (n < LINE_RUN_MIN) return null
        val startLine = (n - LINE_SCAN_LINES).coerceAtLeast(0)

        for (i in startLine until n) {
            val seen = HashSet<String>()
            var j = i
            while (j < n) {
                val line = lines[j].second
                if (line !in seen) {
                    if (seen.size >= MAX_DISTINCT_LINES) break
                    seen += line
                }
                j++
            }
            val run = j - i
            // 只有一种行反复出现时交给短语复读，这里只兜「几种行轮换」
            if (seen.size < 2) continue
            if (run < LINE_RUN_MIN || run < MIN_REPEAT_RATIO * seen.size) continue
            // 纯括号/横线/表格分隔属于正常排版，要求一半以上行有实际内容
            val textLines = (i until j).count { k -> lines[k].second.any { it.isLetterOrDigit() } }
            if (textLines * 2 < run) continue
            return lines[i].first to "line-repeat(run=$run,distinct=${seen.size})"
        }
        return null
    }

    /** 同一短语连续出现（`输出。a` × 100）。 */
    private fun findPhraseRepeat(text: String): Pair<Int, String>? {
        if (text.length < MIN_PHRASE_REPEAT * MIN_PHRASE_LEN) return null
        val base = (text.length - PHRASE_WINDOW).coerceAtLeast(0)
        val tail = if (base == 0) text else text.substring(base)
        var bestIndex = Int.MAX_VALUE
        var bestReason = ""
        for (len in MIN_PHRASE_LEN..MAX_PHRASE_LEN) {
            var start = 0
            while (start + len * MIN_PHRASE_REPEAT <= tail.length) {
                if (start >= bestIndex) break
                if (!matchesAt(tail, start, len, MIN_PHRASE_REPEAT)) {
                    start++
                    continue
                }
                var count = MIN_PHRASE_REPEAT
                while (start + len * (count + 1) <= tail.length &&
                    matchesAt(tail, start, len, count + 1)
                ) {
                    count++
                }
                val span = count * len
                val phrase = tail.substring(start, start + len)
                if (isDegeneratePhrase(phrase) && span >= MIN_PHRASE_SPAN && start < bestIndex) {
                    bestIndex = start
                    bestReason = "phrase-repeat(len=$len,count=$count,span=$span)"
                }
                start += span
            }
        }
        return if (bestIndex == Int.MAX_VALUE) null else (base + bestIndex) to bestReason
    }

    /**
     * 候选短语是否算「退化复读」。
     *
     * 必须含字母/汉字/数字：纯标点或空白的重复是正常的结构排版
     * （`|---|---|` 表格分隔、`====` 标题线、`    }` 连续收尾），不能误伤。
     */
    private fun isDegeneratePhrase(phrase: String): Boolean {
        if (phrase.isBlank()) return false
        if (phrase.toSet().size < 2) return false
        return phrase.any { it.isLetterOrDigit() }
    }

    /** text 从 start 开始，连续 repeat 次长度 len 的子串是否完全相同。 */
    private fun matchesAt(text: String, start: Int, len: Int, repeat: Int): Boolean {
        if (start + len * repeat > text.length) return false
        for (k in 1 until repeat) {
            val a = start
            val b = start + len * k
            for (offset in 0 until len) {
                if (text[a + offset] != text[b + offset]) return false
            }
        }
        return true
    }
}
