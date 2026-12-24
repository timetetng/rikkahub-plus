package me.rerere.rikkahub.data.memory

import java.io.File
import kotlin.math.ln

/**
 * 本地关键词检索（BM25 + 子串加分）。
 *
 * Android 上没有 qmd，pi-memory 的 semantic/deep 模式不可用；keyword 模式足够覆盖
 * 记忆里的日期、名字、#tag、[[链接]] 这类精确查法。
 */
object PiMemorySearch {
    data class Hit(
        val file: String,
        val line: Int,
        val score: Double,
        val text: String,
    )

    private data class Doc(
        val file: String,
        val line: Int,
        val text: String,
        val tokens: Map<String, Int>,
        val length: Int,
    )

    fun search(store: PiMemoryStore, query: String, limit: Int = 5): List<Hit> {
        val terms = tokenize(query)
        if (terms.isEmpty()) return emptyList()
        val docs = collectDocs(store)
        if (docs.isEmpty()) return emptyList()
        val n = docs.size.toDouble()
        val avgLen = docs.sumOf { it.length }.toDouble() / n

        val df = HashMap<String, Int>()
        docs.forEach { doc ->
            terms.distinct().forEach { term ->
                if (doc.tokens.containsKey(term)) df[term] = (df[term] ?: 0) + 1
            }
        }

        val k1 = 1.2
        val b = 0.75
        val scored = docs.map { doc ->
            var score = 0.0
            terms.forEach { term ->
                val tf = doc.tokens[term] ?: return@forEach
                val docFreq = df[term] ?: 0
                if (docFreq == 0) return@forEach
                val idf = ln(1.0 + (n - docFreq + 0.5) / (docFreq + 0.5))
                val norm = 1.0 - b + b * (doc.length / avgLen.coerceAtLeast(1.0))
                score += idf * (tf * (k1 + 1)) / (tf + k1 * norm)
            }
            if (score > 0.0 && doc.text.contains(query, ignoreCase = true)) score += 5.0
            doc to score
        }.filter { it.second > 0.0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { (doc, score) ->
                Hit(doc.file, doc.line, score, snippet(doc.text, query))
            }
        return scored
    }

    fun render(hits: List<Hit>, query: String, mode: String): String {
        if (hits.isEmpty()) return "No results found for \"$query\" (mode: $mode)."
        return buildString {
            if (mode != "keyword") {
                appendLine("Android 版没有向量检索，已用 keyword 结果代替（mode: $mode）。")
                appendLine()
            }
            hits.forEachIndexed { index, hit ->
                appendLine("### Result ${index + 1}")
                appendLine("**File:** ${hit.file}")
                appendLine("**Line:** ${hit.line}")
                appendLine("**Score:** ${"%.2f".format(hit.score)}")
                appendLine()
                appendLine(hit.text)
                if (index != hits.lastIndex) appendLine("\n---\n")
            }
        }.trim()
    }

    private fun collectDocs(store: PiMemoryStore): List<Doc> {
        val files = ArrayList<File>()
        store.longTermFile.takeIf { it.isFile }?.let(files::add)
        store.scratchpadFile.takeIf { it.isFile }?.let(files::add)
        File(store.dir, PiMemoryPaths.DAILY)
            .listFiles { f -> f.isFile && f.name.endsWith(".md") }
            .orEmpty()
            .sortedByDescending { it.name }
            .forEach(files::add)

        val docs = ArrayList<Doc>()
        files.forEach { file ->
            val content = runCatching { file.readText() }.getOrNull() ?: return@forEach
            val relative = file.relativeTo(store.dir).path
            var start = 1
            val buffer = ArrayList<String>()
            fun flush() {
                val text = buffer.joinToString("\n").trim()
                buffer.clear()
                if (text.isEmpty()) return
                chunksOf(text).forEach { chunk ->
                    val tokens = tokenize(chunk).groupingBy { it }.eachCount()
                    docs += Doc(relative, start, chunk, tokens, tokens.values.sum())
                }
            }
            content.split("\n").forEachIndexed { index, line ->
                if (line.isBlank()) {
                    flush()
                    start = index + 2
                } else {
                    buffer += line
                }
            }
            flush()
        }
        return docs
    }

    private fun chunksOf(text: String): List<String> {
        if (text.length <= 1200) return listOf(text)
        return text.chunked(1200)
    }

    private fun tokenize(text: String): List<String> {
        val lower = text.lowercase()
        val out = ArrayList<String>()
        Regex("[a-z0-9_]+").findAll(lower).forEach { match ->
            if (match.value.length >= 2) out += match.value
        }
        val cjk = lower.filter { it in '\u4e00'..'\u9fff' }
        cjk.forEach { out += it.toString() }
        if (cjk.length >= 2) {
            for (i in 0 until cjk.length - 1) {
                out += cjk.substring(i, i + 2)
            }
        }
        return out
    }

    private fun snippet(text: String, query: String): String {
        val compact = text.replace(Regex("\\s+"), " ").trim()
        if (compact.length <= 400) return compact
        val index = compact.indexOf(query, ignoreCase = true).coerceAtLeast(0)
        val start = (index - 120).coerceAtLeast(0)
        val end = (start + 400).coerceAtMost(compact.length)
        val prefix = if (start > 0) "…" else ""
        val suffix = if (end < compact.length) "…" else ""
        return prefix + compact.substring(start, end) + suffix
    }
}
