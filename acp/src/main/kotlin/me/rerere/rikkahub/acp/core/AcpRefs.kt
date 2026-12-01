package me.rerere.rikkahub.acp.core

import kotlinx.serialization.Serializable

/**
 * ref 方案与 acp-kernel 一致：`m00001` 起，宽度 5，最大 99999。
 * 已分配的 ref 永久保留；消息被删除也不复用编号。
 */
object AcpRefs {
    const val REF_WIDTH = 5
    const val MIN_INDEX = 1
    const val MAX_INDEX = 99_999
    const val BLOCKED = "BLOCKED"

    private val REF_PATTERN = Regex("^m0*(\\d{1,5})$")

    fun indexToRef(index: Int): String {
        require(index in MIN_INDEX..MAX_INDEX) { "ref index out of bounds: $index" }
        return "m" + index.toString().padStart(REF_WIDTH, '0')
    }

    fun refToIndex(ref: String): Int? {
        val match = REF_PATTERN.find(ref.trim().lowercase()) ?: return null
        val index = match.groupValues[1].toIntOrNull() ?: return null
        return index.takeIf { it in MIN_INDEX..MAX_INDEX }
    }

    fun assign(
        messages: List<AcpCoreMessage>,
        existing: AcpRefMap = AcpRefMap(),
        nextIndex: Int = MIN_INDEX,
        isProtected: (AcpCoreMessage) -> Boolean = { false },
        shouldSkip: (AcpCoreMessage) -> Boolean = { false },
    ): AssignResult {
        val byRaw = existing.byRaw.toMutableMap()
        val byRef = existing.byRef.toMutableMap()
        var cursor = if (nextIndex in MIN_INDEX..MAX_INDEX) nextIndex else MIN_INDEX
        var newlyAssigned = 0

        for (message in messages) {
            if (message.id.isBlank() || shouldSkip(message)) continue
            if (byRaw.containsKey(message.id)) continue
            if (isProtected(message)) {
                byRaw[message.id] = BLOCKED
                continue
            }
            val ref = allocateFreeRef(byRef, cursor)
            cursor = ref.second + 1
            byRaw[message.id] = ref.first
            byRef[ref.first] = message.id
            newlyAssigned++
        }

        return AssignResult(
            map = AcpRefMap(byRaw = byRaw, byRef = byRef),
            nextIndex = cursor,
            newlyAssigned = newlyAssigned,
        )
    }

    private fun allocateFreeRef(byRef: Map<String, String>, start: Int): Pair<String, Int> {
        var candidate = start.coerceAtLeast(MIN_INDEX)
        while (candidate <= MAX_INDEX) {
            val text = indexToRef(candidate)
            if (!byRef.containsKey(text)) return text to candidate
            candidate++
        }
        error("ref capacity exhausted: cannot allocate beyond ${indexToRef(MAX_INDEX)}")
    }

    fun highestUsedIndex(map: AcpRefMap): Int =
        map.byRaw.values
            .filter { it != BLOCKED }
            .mapNotNull { refToIndex(it) }
            .maxOrNull() ?: 0

    fun refForRaw(map: AcpRefMap, rawId: String): String? = map.byRaw[rawId]

    fun rawForRef(map: AcpRefMap, ref: String): String? = map.byRef[ref]
}

@Serializable
data class AcpRefMap(
    val byRaw: Map<String, String> = emptyMap(),
    val byRef: Map<String, String> = emptyMap(),
)

data class AssignResult(
    val map: AcpRefMap,
    val nextIndex: Int,
    val newlyAssigned: Int,
)
