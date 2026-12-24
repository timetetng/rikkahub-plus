package me.rerere.rikkahub.data.datastore.migration

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreferenceStoreV4MigrationTest {

    private fun limitOf(json: String, index: Int): Int {
        val arr = JsonInstant.parseToJsonElement(json) as JsonArray
        return arr[index].jsonObject["totalStepsLimit"]!!.jsonPrimitive.int
    }

    @Test
    fun `256 becomes 96`() {
        val input = """[{"id":"a","totalStepsLimit":256},{"id":"b","totalStepsLimit":40}]"""
        val out = migrateAssistantStepsLimit(input)
        assertEquals(96, limitOf(out, 0))
        assertEquals(40, limitOf(out, 1))
    }

    @Test
    fun `other values are preserved`() {
        val input = """[{"id":"a","totalStepsLimit":200},{"id":"b","totalStepsLimit":48}]"""
        val out = migrateAssistantStepsLimit(input)
        assertEquals(200, limitOf(out, 0))
        assertEquals(48, limitOf(out, 1))
    }

    @Test
    fun `missing field is left alone`() {
        val input = """[{"id":"a","name":"x"}]"""
        val out = migrateAssistantStepsLimit(input)
        val arr = JsonInstant.parseToJsonElement(out) as JsonArray
        assertNull((arr[0] as JsonObject)["totalStepsLimit"])
    }

    @Test
    fun `broken json falls back to input`() {
        val input = "not json"
        assertEquals(input, migrateAssistantStepsLimit(input))
    }
}
