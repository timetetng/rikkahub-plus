package me.rerere.rikkahub.data.compression

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid

/**
 * 压缩状态侧车存储：`filesDir/compression/<conversationId>.json`。
 *
 * - 原子写：先写 .tmp 再 rename，崩溃不会留下半截 JSON。
 * - 内存缓存：同一进程内 UI 和生成流程读到同一份状态。
 * - 不迁移数据库 → 零 Room 风险；删会话时顺手删文件。
 */
class CompressionStore(
    private val baseDir: File,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    },
) {
    private val cache = ConcurrentHashMap<String, CompressionState>()

    fun load(conversationId: Uuid): CompressionState = load(conversationId.toString())

    @Synchronized
    fun load(conversationId: String): CompressionState {
        cache[conversationId]?.let { return it }
        val file = fileFor(conversationId)
        val state = if (file.isFile) {
            runCatching {
                json.decodeFromString(CompressionState.serializer(), file.readText())
            }.getOrElse { CompressionState() }
        } else {
            CompressionState()
        }
        cache[conversationId] = state
        return state
    }

    @Synchronized
    fun save(conversationId: Uuid, state: CompressionState): CompressionState {
        val key = conversationId.toString()
        val stamped = state.copy(updatedAt = System.currentTimeMillis())
        val dir = baseDir.apply { mkdirs() }
        val tmp = File(dir, "$key.json.tmp")
        val dest = File(dir, "$key.json")
        tmp.writeText(json.encodeToString(CompressionState.serializer(), stamped))
        if (!tmp.renameTo(dest)) {
            dest.delete()
            if (!tmp.renameTo(dest)) {
                dest.writeText(tmp.readText())
                tmp.delete()
            }
        }
        cache[key] = stamped
        return stamped
    }

    @Synchronized
    fun update(
        conversationId: Uuid,
        transform: (CompressionState) -> CompressionState,
    ): CompressionState {
        val current = load(conversationId)
        return save(conversationId, transform(current))
    }

    @Synchronized
    fun delete(conversationId: Uuid) {
        val key = conversationId.toString()
        cache.remove(key)
        fileFor(key).delete()
        File(baseDir, "$key.json.tmp").delete()
    }

    /** 测试/诊断用：直接看当前缓存数量。 */
    fun cachedCount(): Int = cache.size

    private fun fileFor(conversationId: String): File = File(baseDir, "$conversationId.json")
}
