package me.rerere.rikkahub.ui.components.message.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.validationFailure
import me.rerere.rikkahub.data.ai.validateToolCallForExecution
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebToolPreviewTest {
    @Test
    fun `non object results use the default preview for search and scrape`() {
        val results = listOf<JsonElement?>(
            null, JsonNull, JsonPrimitive("Tool search_web not found"),
            JsonPrimitive(false), JsonPrimitive(42), JsonArray(emptyList()),
        )
        for (result in results) {
            assertNull(result.webPreviewItems("items"))
            assertNull(result.webPreviewItems("urls"))
        }
    }

    @Test
    fun `rejected search output reproduces the literal result and uses default preview`() {
        val rejected = validateToolCallForExecution(
            UIMessagePart.Tool("search", "search_web", """{"query":"test"}"""), emptyList(),
        )
        assertTrue(rejected.validationFailure != null)
        val raw = (rejected.output.single() as UIMessagePart.Text).text
        val content = JsonInstant.parseToJsonElement(raw)
        assertTrue(content is JsonPrimitive)
        assertNull(content.webPreviewItems("items"))
        assertFalse(SearchWebToolUI.hasSummary(context(content)))
    }

    @Test
    fun `errors and malformed result lists use the default preview`() {
        for (key in listOf("items", "urls")) {
            for (json in listOf(
                """{}""",
                """{"$key":null}""",
                """{"$key":"invalid"}""",
                """{"$key":{}}""",
                """{"$key":[null]}""",
                """{"$key":[{},"invalid"]}""",
                """{"$key":[],"error":"Search failed"}""",
                """{"$key":[],"isError":true}""",
            )) {
                assertNull(json, Json.parseToJsonElement(json).webPreviewItems(key))
            }
        }
    }

    @Test
    fun `valid results preserve objects fields and order including empty lists`() {
        val rows = Json.parseToJsonElement("""[
            {"url":"https://example.com/a","title":"A","text":"First","content":"Page A"},
            {"url":"https://example.com/b","title":"B","text":"Second","content":"Page B"}
        ]""") as JsonArray
        for (key in listOf("items", "urls")) {
            assertEquals(rows.toList(), JsonObject(mapOf(key to rows)).webPreviewItems(key))
            assertEquals(emptyList<JsonObject>(), JsonObject(mapOf(key to JsonArray(emptyList()))).webPreviewItems(key))
        }
    }

    @Test
    fun `search summary tolerates malformed output without reporting result counts`() {
        for (raw in listOf(
            """"Tool search_web not found"""",
            """{"items":"invalid"}""",
            """{"items":[null,42]}""",
            """{"items":[],"error":"Search failed"}""",
        )) {
            val context = context(Json.parseToJsonElement(raw))
            assertFalse(raw, SearchWebToolUI.hasSummary(context))
        }
        assertTrue(SearchWebToolUI.hasSummary(context(Json.parseToJsonElement(
            """{"items":[{"url":"https://example.com","title":"Result","text":"Text"}]}""",
        ))))
    }

    private fun context(content: JsonElement) = ToolUIContext(
        tool = UIMessagePart.Tool("search", "search_web", "{}", output = listOf(UIMessagePart.Text(content.toString()))),
        arguments = JsonObject(emptyMap()),
        content = content,
        loading = false,
    )
}
