package me.rerere.rikkahub.acp.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 用 acp-kernel 生成的 golden 校验 Kotlin 管线。
 *
 * 第一版只比较消息内容 + refs + blocks；nudge/emergency 等节点实现后再扩到全字段。
 */
class AcpConformanceTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class Scenario(
        val name: String = "",
        val config: JsonObject = JsonObject(emptyMap()),
        val tokenCount: Int = 0,
        val state: AcpState? = null,
        val messages: List<AcpCoreMessage> = emptyList(),
        val steps: List<Step> = emptyList(),
    )

    @Serializable
    private data class Step(
        val op: String,
        val tokenCount: Int? = null,
        val ranges: List<Range> = emptyList(),
    )

    @Serializable
    private data class Range(
        val startRef: String,
        val endRef: String,
        val summary: String,
        val topic: String = "",
    )

    private val pipeline = AcpPipeline()

    @Test
    fun `01 assign refs matches acp-kernel`() = runScenario("01-assign-refs.json")

    @Test
    fun `02 prune basic matches acp-kernel`() = runScenario("02-prune-basic.json")

    private fun runScenario(file: String) {
        val scenario = json.decodeFromString(
            Scenario.serializer(),
            resource("acp-conformance/scenarios/$file"),
        )
        val expectedSteps = json.parseToJsonElement(
            resource("acp-conformance/expected/$file"),
        ).jsonArray

        val limit = scenario.config["modelContextLimit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
            ?: AcpConfig.DEFAULT_MODEL_CONTEXT_LIMIT
        val overrides = json.decodeFromString(AcpConfig.serializer(), scenario.config.toString())
        val config = defaultAcpConfig(limit, overrides)

        var state = scenario.state ?: createInitialAcpState()
        var stepIndex = 0

        for (step in scenario.steps) {
            when (step.op) {
                "processTurn" -> {
                    val result = pipeline.processTurn(
                        AcpPipeline.ProcessTurnInput(
                            messages = scenario.messages,
                            state = state,
                            config = config,
                            tokenCount = step.tokenCount ?: scenario.tokenCount,
                        )
                    )
                    state = result.state
                    val expected = expectedSteps[stepIndex].jsonObject
                    assertMessages(expected["messages"] ?: JsonArray(emptyList()), result.messages)
                    assertState(expected["state"]?.jsonObject, result.state)
                }

                "applyCompression" -> {
                    val result = pipeline.applyCompression(
                        messages = scenario.messages,
                        stateInput = state,
                        config = config,
                        ranges = step.ranges.map {
                            AcpPipeline.RangeSpec(it.startRef, it.endRef, it.summary, it.topic)
                        },
                    )
                    state = result.state
                }

                else -> Unit
            }
            stepIndex++
        }
    }

    private fun assertMessages(expected: kotlinx.serialization.json.JsonElement, actual: List<AcpCoreMessage>) {
        val array = expected.jsonArray
        assertEquals("message count", array.size, actual.size)
        for (i in actual.indices) {
            val exp = array[i].jsonObject
            val act = actual[i]
            assertEquals("role#$i", exp["role"]?.jsonPrimitive?.contentOrNull, act.role.serialName)
            assertEquals(
                "contentType#$i",
                exp["contentType"]?.jsonPrimitive?.contentOrNull,
                act.contentType.serialName,
            )
            assertEquals("text#$i", exp["text"]?.jsonPrimitive?.contentOrNull.orEmpty(), act.text)
            assertEquals(
                "toolName#$i",
                exp["toolName"]?.jsonPrimitive?.contentOrNull,
                act.toolName,
            )
        }
    }

    private fun assertState(expected: JsonObject?, actual: AcpState) {
        if (expected == null) return
        val expectedRefs = expected["messageRefs"]?.jsonObject
        val expectedByRaw = expectedRefs?.get("byRaw")?.jsonObject
        if (expectedByRaw != null) {
            for ((key, value) in expectedByRaw) {
                assertEquals("ref[$key]", value.jsonPrimitive.contentOrNull, actual.messageRefs.byRaw[key])
            }
        }

        val expectedBlocks = expected["blocks"]?.jsonArray
        if (expectedBlocks != null) {
            assertEquals("block count", expectedBlocks.size, actual.blocks.size)
            for (i in expectedBlocks.indices) {
                val exp = expectedBlocks[i].jsonObject
                val act = actual.blocks[i]
                assertEquals("blockId#$i", exp["blockId"]?.jsonPrimitive?.contentOrNull, act.blockId)
                assertEquals("tier#$i", exp["tier"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), act.tier)
                assertEquals("summary#$i", exp["summary"]?.jsonPrimitive?.contentOrNull, act.summary)
                assertEquals(
                    "active#$i",
                    exp["active"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull(),
                    act.active,
                )
            }
        }

        val expectedSnapshot = expected["tokenSnapshot"]?.jsonObject
        if (expectedSnapshot != null) {
            for ((ref, value) in expectedSnapshot) {
                assertEquals("snapshot[$ref]", value.jsonPrimitive.contentOrNull?.toIntOrNull(), actual.tokenSnapshot[ref])
            }
        }
    }

    private fun resource(path: String): String =
        checkNotNull(javaClass.classLoader?.getResource(path)) { "missing $path" }.readText()

    private val AcpRole.serialName: String
        get() = when (this) {
            AcpRole.USER -> "user"
            AcpRole.ASSISTANT -> "assistant"
            AcpRole.SYSTEM -> "system"
            AcpRole.TOOL -> "tool"
        }

    private val AcpContentType.serialName: String
        get() = when (this) {
            AcpContentType.TEXT -> "text"
            AcpContentType.TOOL_CALL -> "tool-call"
            AcpContentType.TOOL_RESULT -> "tool-result"
            AcpContentType.REASONING -> "reasoning"
        }
}
