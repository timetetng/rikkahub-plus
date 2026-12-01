package me.rerere.rikkahub.acp.store

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.rikkahub.acp.core.AcpState
import me.rerere.rikkahub.acp.core.createInitialAcpState
import kotlin.uuid.Uuid

/**
 * ACP v2 侧车存储：`filesDir/acp/<conversationId>.json`。
 *
 * 和旧 `compression/` 分开，避免新旧块格式互相污染。原子写、内存缓存。
 */
class AcpStateStore(
    private val baseDir: File,
    private val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    },
) {
    private val cache = ConcurrentHashMap<String, AcpState>()

    fun load(conversationId: Uuid): AcpState = load(conversationId.toString())

    @Synchronized
    fun load(conversationId: String): AcpState {
        cache[conversationId]?.let { return it }
        val file = fileFor(conversationId)
        val state = if (file.isFile) {
            runCatching {
                val text = file.readText()
                val root = json.parseToJsonElement(text).jsonObject
                val firstBlock = root["blocks"]?.let { element ->
                    runCatching { element as kotlinx.serialization.json.JsonArray }.getOrNull()?.firstOrNull()
                }?.let { runCatching { it.jsonObject }.getOrNull() }
                if (firstBlock?.containsKey("startMessageId") == true) {
                    migrateLegacy(root)
                } else {
                    json.decodeFromString(AcpState.serializer(), text)
                }
            }.getOrElse { createInitialAcpState() }
        } else {
            createInitialAcpState()
        }
        cache[conversationId] = state
        return state
    }

    @Synchronized
    fun save(conversationId: Uuid, state: AcpState): AcpState {
        val key = conversationId.toString()
        val dir = baseDir.apply { mkdirs() }
        val tmp = File(dir, "$key.json.tmp")
        val dest = fileFor(key)
        tmp.writeText(json.encodeToString(AcpState.serializer(), state))
        if (!tmp.renameTo(dest)) {
            dest.delete()
            if (!tmp.renameTo(dest)) {
                dest.writeText(tmp.readText())
                tmp.delete()
            }
        }
        cache[key] = state
        return state
    }

    @Synchronized
    fun update(
        conversationId: Uuid,
        transform: (AcpState) -> AcpState,
    ): AcpState {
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

    fun cachedCount(): Int = cache.size

    /**
     * 只做最小迁移：旧 `blocks[].startMessageId/endMessageId` 转成 direct/effective
     * 端点。完整区间展开交给第一次带 messages 的 sync 步骤。
     */
    private fun migrateLegacy(root: kotlinx.serialization.json.JsonObject): AcpState {
        val blocks = root["blocks"]?.let { element ->
            runCatching { element as kotlinx.serialization.json.JsonArray }.getOrNull()
        } ?: return createInitialAcpState()

        val converted = blocks.mapNotNull { element ->
            val obj = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = obj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val start = obj["startMessageId"]?.jsonPrimitive?.contentOrNull
            val end = obj["endMessageId"]?.jsonPrimitive?.contentOrNull
            me.rerere.rikkahub.acp.core.AcpBlock(
                blockId = id,
                tier = obj["tier"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1,
                topic = obj["topic"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                summary = obj["summary"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                directMessageIds = listOfNotNull(start, end),
                effectiveMessageIds = listOfNotNull(start, end),
                compressedTokens = obj["originalTokens"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0,
                active = obj["active"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: true,
            )
        }
        return createInitialAcpState().copy(
            blocks = converted,
            nextBlockId = converted.size + 1,
        )
    }

    private fun fileFor(conversationId: String): File = File(baseDir, "$conversationId.json")
}
