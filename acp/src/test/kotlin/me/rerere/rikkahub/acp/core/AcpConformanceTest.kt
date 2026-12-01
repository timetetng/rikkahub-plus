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
                    assertNudge(expected["nudge"]?.jsonObject, result.nudge)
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

    private fun assertNudge(expected: JsonObject?, actual: AcpPipeline.Nudge?) {
        if (expected == null || actual == null) return
        assertEquals("nudge.shouldInject", expected["shouldInject"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull(), actual.shouldInject)
        assertEquals("nudge.reason", expected["reason"]?.jsonPrimitive?.contentOrNull, actual.reason)
        val expectedUsage = expected["contextUsage"]?.jsonPrimitive?.contentOrNull?.toDouble()
            ?: actual.contextUsage
        assertEquals("nudge.contextUsage", expectedUsage, actual.contextUsage, 0.0001)
        assertEquals("nudge.tier", expected["tier"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.tier)

        val breakdown = expected["breakdown"]?.jsonObject
        if (breakdown != null) {
            assertEquals("pendingT1", breakdown["pendingT1"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.pendingT1)
            assertEquals("pendingT2", breakdown["pendingT2"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.pendingT2)
            assertEquals("pendingT3", breakdown["pendingT3"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.pendingT3)
            assertEquals("maxPending", breakdown["maxPending"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.maxPending)
            assertEquals("growth", breakdown["growth"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.growth)
            assertEquals("growthReference", breakdown["growthReference"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.growthReference)
            assertEquals("effectiveThreshold", breakdown["effectiveThreshold"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.effectiveThreshold)
            assertEquals("growthFloor", breakdown["growthFloor"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.growthFloor)
            assertEquals("minPressureBenefit", breakdown["minPressureBenefit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.minPressureBenefit)
            assertEquals("overLimit", breakdown["overLimit"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.overLimit)
            assertEquals("emergencyOverride", breakdown["emergencyOverride"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.breakdown.emergencyOverride)
        }

        val ctx = expected["contextBreakdown"]?.jsonObject
        if (ctx != null) {
            assertEquals("ctx.system", ctx["system"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.contextBreakdown.system)
            assertEquals("ctx.tool", ctx["tool"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.contextBreakdown.tool)
            assertEquals("ctx.summaries", ctx["summaries"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.contextBreakdown.summaries)
            assertEquals("ctx.code", ctx["code"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.contextBreakdown.code)
            assertEquals("ctx.text", ctx["text"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.contextBreakdown.text)
            assertEquals("ctx.total", ctx["total"]?.jsonPrimitive?.contentOrNull?.toIntOrNull(), actual.contextBreakdown.total)
        }

        assertEquals(
            "nudge.compressibleRanges",
            expected["compressibleRanges"]?.jsonArray?.size ?: 0,
            actual.compressibleRanges.size,
        )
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
