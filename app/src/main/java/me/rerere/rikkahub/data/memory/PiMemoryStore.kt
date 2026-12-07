package me.rerere.rikkahub.data.memory

import android.content.Context
import me.rerere.rikkahub.data.files.MemoryNamespace
import me.rerere.rikkahub.data.model.Assistant
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * pi-memory 的文件布局，移植自 pi 扩展 pi-memory。
 *
 * 每张助手卡一个目录（useGlobalMemory 时用 _global），与 skills/memory 同一根：
 *   MEMORY.md              长期记忆（追加式，带时间锚点）
 *   SCRATCHPAD.md          待办清单（- [ ] / - [x]）
 *   daily/YYYY-MM-DD.md    每日日志（追加式）
 *   recovery/<uuid>.json   memory_forget 的可恢复删除记录
 */
object PiMemoryPaths {
    const val LONG_TERM = "MEMORY.md"
    const val SCRATCHPAD = "SCRATCHPAD.md"
    const val DAILY = "daily"
    const val RECOVERY = "recovery"

    fun dir(context: Context, assistant: Assistant): File {
        val base = MemoryNamespace.memoriesRoot(context)
        val dir = if (assistant.useGlobalMemory) {
            File(base, "_global")
        } else {
            File(base, MemoryNamespace.resolve(context, assistant))
        }
        if (!dir.exists()) dir.mkdirs()
        File(dir, DAILY).mkdirs()
        File(dir, RECOVERY).mkdirs()
        return dir
    }

    fun timestamp(dateTime: LocalDateTime = LocalDateTime.now()): String =
        dateTime.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))

    fun today(): String = LocalDate.now().toString()

    fun yesterday(): String = LocalDate.now().minusDays(1).toString()

    fun isDate(value: String): Boolean = runCatching {
        if (!Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(value)) return false
        LocalDate.parse(value)
        true
    }.getOrDefault(false)
}

data class ScratchpadItem(
    val done: Boolean,
    val text: String,
    val meta: String = "",
)

@Serializable
data class RecoveryRecord(
    val version: Int = 1,
    val id: String,
    val createdAt: String,
    val target: String,
    val date: String? = null,
    val removedContent: List<String>,
    val restoredAt: String? = null,
)

class PiMemoryStore(val dir: File) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    val longTermFile: File get() = File(dir, PiMemoryPaths.LONG_TERM)
    val scratchpadFile: File get() = File(dir, PiMemoryPaths.SCRATCHPAD)

    fun dailyFile(date: String = PiMemoryPaths.today()): File =
        File(File(dir, PiMemoryPaths.DAILY), "$date.md")

    fun recoveryFile(id: String): File =
        File(File(dir, PiMemoryPaths.RECOVERY), "$id.json")

    fun read(file: File): String? = runCatching {
        if (file.isFile) file.readText() else null
    }.getOrNull()

    fun write(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text)
    }

    fun append(file: File, block: String) = synchronized(this) {
        val existing = read(file).orEmpty()
        val separator = if (existing.trim().isNotEmpty()) "\n\n" else ""
        write(file, existing + separator + block.trim())
    }

    fun appendDaily(content: String, stamp: String, date: String = PiMemoryPaths.today()) = synchronized(this) {
        append(dailyFile(date), "<!-- $stamp -->\n" + content.trim())
    }

    fun dailyDates(): List<String> {
        return File(dir, PiMemoryPaths.DAILY)
            .listFiles { f -> f.isFile && f.name.endsWith(".md") }
            .orEmpty()
            .map { it.name.removeSuffix(".md") }
            .filter { PiMemoryPaths.isDate(it) }
            .sortedDescending()
    }

    fun inventory(): PiMemoryInventory {
        val items = parseScratchpad(read(scratchpadFile).orEmpty())
        val dates = dailyDates()
        return PiMemoryInventory(
            dir = dir.absolutePath,
            longTermChars = read(longTermFile)?.length ?: 0,
            scratchpadOpen = items.count { !it.done },
            scratchpadTotal = items.size,
            dailyCount = dates.size,
            latestDaily = dates.firstOrNull(),
        )
    }

    // ---- 追加/覆盖 ----

    fun writeLongTerm(content: String, stamp: String, overwrite: Boolean) = synchronized(this) {
        if (overwrite) {
            write(longTermFile, "<!-- last updated: $stamp -->\n" + content.trim())
        } else {
            append(longTermFile, "<!-- $stamp -->\n" + content.trim())
        }
    }

    // ---- scratchpad ----

    fun parseScratchpad(content: String): List<ScratchpadItem> {
        val lines = content.split("\n")
        val out = ArrayList<ScratchpadItem>()
        lines.forEachIndexed { index, line ->
            val match = SCRATCHPAD_ITEM_REGEX.find(line) ?: return@forEachIndexed
            val meta = lines.getOrNull(index - 1)
                ?.takeIf { SCRATCHPAD_META_REGEX.matches(it) }
                .orEmpty()
            out += ScratchpadItem(
                done = match.groupValues[1].equals("x", ignoreCase = true),
                text = match.groupValues[2],
                meta = meta,
            )
        }
        return out
    }

    fun scratchpadAdd(text: String, meta: String) = synchronized(this) {
        val existing = read(scratchpadFile).orEmpty()
        val base = existing.trimEnd('\n')
        write(
            scratchpadFile,
            if (base.isEmpty()) "# Scratchpad\n\n$meta\n- [ ] $text\n"
            else "$base\n$meta\n- [ ] $text\n"
        )
    }

    fun scratchpadToggle(needle: String, done: Boolean): Boolean = synchronized(this) {
        val existing = read(scratchpadFile).orEmpty()
        val lines = existing.split("\n").toMutableList()
        val lower = needle.lowercase()
        for (i in lines.indices) {
            val match = SCRATCHPAD_ITEM_REGEX.find(lines[i]) ?: continue
            if (match.groupValues[1].equals("x", ignoreCase = true) == done) continue
            if (!match.groupValues[2].lowercase().contains(lower)) continue
            lines[i] = "- [${if (done) "x" else " "}] ${match.groupValues[2]}"
            write(scratchpadFile, lines.joinToString("\n"))
            return@synchronized true
        }
        false
    }

    fun scratchpadClearDone(): Int = synchronized(this) {
        val existing = read(scratchpadFile).orEmpty()
        val out = ArrayList<String>()
        var removed = 0
        existing.split("\n").forEach { line ->
            val match = SCRATCHPAD_ITEM_REGEX.find(line)
            if (match != null && match.groupValues[1].equals("x", ignoreCase = true)) {
                removed++
                if (out.isNotEmpty() && SCRATCHPAD_META_REGEX.matches(out.last())) {
                    out.removeAt(out.lastIndex)
                }
            } else {
                out += line
            }
        }
        if (removed > 0) write(scratchpadFile, out.joinToString("\n"))
        removed
    }

    // ---- forget / restore ----

    fun forget(target: String, date: String?, match: String): Pair<Int, String?> = synchronized(this) {
        val file = if (target == "daily") dailyFile(date ?: PiMemoryPaths.today()) else longTermFile
        val existing = read(file)
        if (existing.isNullOrBlank()) return@synchronized Pair(0, null)
        val result = forgetBlocks(existing, match)
        if (result.second.isEmpty()) return@synchronized Pair(0, null)
        val record = RecoveryRecord(
            id = UUID.randomUUID().toString(),
            createdAt = PiMemoryPaths.timestamp(),
            target = target,
            date = date,
            removedContent = result.second,
        )
        write(recoveryFile(record.id), json.encodeToString(RecoveryRecord.serializer(), record) + "\n")
        write(file, result.first)
        result.second.size to record.id
    }

    fun restore(recoveryId: String): Pair<Int, String> = synchronized(this) {
        if (!UUID_REGEX.matches(recoveryId)) {
            return@synchronized Pair(0, "恢复 ID 格式不对")
        }
        val recordFile = recoveryFile(recoveryId)
        val raw = read(recordFile) ?: return@synchronized Pair(0, "没有找到恢复记录")
        val record = runCatching {
            json.decodeFromString(RecoveryRecord.serializer(), raw)
        }.getOrNull() ?: return@synchronized Pair(0, "恢复记录损坏")
        if (record.restoredAt != null) {
            return@synchronized Pair(0, "这条恢复记录已经在 ${record.restoredAt} 恢复过")
        }
        val targetFile = if (record.target == "daily") {
            val date = record.date ?: PiMemoryPaths.today()
            if (!PiMemoryPaths.isDate(date)) return@synchronized Pair(0, "恢复记录里的日期不合法")
            dailyFile(date)
        } else {
            longTermFile
        }
        val existing = read(targetFile).orEmpty()
        val missing = record.removedContent.filterNot { existing.contains(it) }
        if (missing.isNotEmpty()) {
            val separator = if (existing.trim().isNotEmpty()) "\n\n" else ""
            write(targetFile, existing + separator + missing.joinToString("\n\n") + "\n")
        }
        val updated = record.copy(restoredAt = PiMemoryPaths.timestamp())
        write(recordFile, json.encodeToString(RecoveryRecord.serializer(), updated) + "\n")
        missing.size to targetFile.absolutePath
    }

    // ---- 内部 ----

    private fun forgetBlocks(content: String, match: String): Pair<String, List<String>> {
        val needle = match.trim().lowercase()
        if (needle.isEmpty()) return content to emptyList()
        val normalized = content.replace("\r\n", "\n").removePrefix("\uFEFF")
        val blocks = ArrayList<String>()
        val current = ArrayList<String>()
        var stamped = false
        fun flush() {
            val text = current.joinToString("\n").trim()
            current.clear()
            if (text.isEmpty()) return
            if (stamped) {
                blocks += text
            } else {
                blocks += text.split(Regex("\\n{2,}"))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            }
        }
        normalized.split("\n").forEach { line ->
            if (MEMORY_META_REGEX.matches(line)) {
                flush()
                current += line
                stamped = true
            } else {
                current += line
            }
        }
        flush()
        val kept = ArrayList<String>()
        val removed = ArrayList<String>()
        blocks.forEach { block ->
            if (block.lowercase().contains(needle)) removed += block else kept += block
        }
        if (removed.isEmpty()) return content to emptyList()
        val joined = kept.joinToString("\n\n").trim()
        return (if (joined.isEmpty()) "" else "$joined\n") to removed
    }

    companion object {
        private val UUID_REGEX = Regex(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
        )
        private val SCRATCHPAD_ITEM_REGEX = Regex("^- \\[([ xX])] (.+)$")
        private val SCRATCHPAD_META_REGEX =
            Regex("^<!-- \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2} \\[[^]\\r\\n]+] -->$")
        private val MEMORY_META_REGEX = Regex(
            "^<!-- (?:(?:last updated: )?\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}|" +
                "HANDOFF \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}) \\[[^]\\r\\n]+] -->$"
        )
    }
}

data class PiMemoryInventory(
    val dir: String,
    val longTermChars: Int,
    val scratchpadOpen: Int,
    val scratchpadTotal: Int,
    val dailyCount: Int,
    val latestDaily: String?,
)
