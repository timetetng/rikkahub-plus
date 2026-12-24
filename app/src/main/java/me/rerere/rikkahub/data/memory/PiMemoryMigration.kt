package me.rerere.rikkahub.data.memory

import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.data.repository.MemoryRepository

/**
 * 一次性把原生 DB 记忆搬进 MEMORY.md。不删除数据库里的旧记录，迁移失败也能回退。
 */
object PiMemoryMigration {
    suspend fun migrateIfNeeded(
        store: PiMemoryStore,
        memoryRepo: MemoryRepository,
        assistant: Assistant,
    ): Int {
        val existing = store.read(store.longTermFile)
        if (!existing.isNullOrBlank()) return 0
        val assistantId = if (assistant.useGlobalMemory) {
            MemoryRepository.GLOBAL_MEMORY_ID
        } else {
            assistant.id.toString()
        }
        val memories = memoryRepo.getMemoriesOfAssistant(assistantId)
        if (memories.isEmpty()) return 0
        val stamp = "${PiMemoryPaths.timestamp()} [migrated]"
        val body = buildString {
            appendLine("# 长期记忆")
            appendLine()
            appendLine("> 2026-12-07 从 rikkahub 原生记忆迁移；原 DB 记录保留未删。")
            memories.forEach { memory ->
                appendLine()
                appendLine("<!-- $stamp -->")
                append(memory.content.trim())
                appendLine()
            }
        }
        store.write(store.longTermFile, body.trimEnd() + "\n")
        PiMemorySnapshot.markDirty(store.dir.absolutePath)
        return memories.size
    }
}
