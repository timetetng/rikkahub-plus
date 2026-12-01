package me.rerere.rikkahub.data.compression

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlin.uuid.Uuid
import me.rerere.rikkahub.acp.core.AcpState
import me.rerere.rikkahub.acp.core.createInitialAcpState

/** ACP 状态侧车：`filesDir/acp/<conversationId>.json`。 */
class AcpStore(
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
                json.decodeFromString(AcpState.serializer(), file.readText())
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
        val dest = File(dir, "$key.json")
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
    fun update(conversationId: Uuid, transform: (AcpState) -> AcpState): AcpState =
        save(conversationId, transform(load(conversationId)))

    @Synchronized
    fun delete(conversationId: Uuid) {
        val key = conversationId.toString()
        cache.remove(key)
        fileFor(key).delete()
        File(baseDir, "$key.json.tmp").delete()
    }

    private fun fileFor(conversationId: String): File = File(baseDir, "$conversationId.json")
}
