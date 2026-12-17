package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import org.junit.Assert.*
import org.junit.Test

class GoogleToolSchemaTest {
    @Test fun schemaKeywordNamesArePreservedAsUserParametersAtEveryDepth() {
        val original = Json.parseToJsonElement("""{"type":"object","properties":{"format":{"type":"string","format":"date"},"additionalProperties":{"type":"boolean"},"const":{"type":"string","const":"fixed"},"options":{"type":"object","properties":{"enum":{"type":"string","enum":["a","b"]}}}},"required":["format","const"],"additionalProperties":false}""")
        val converted = googleToolSchema(original).jsonObject
        val properties = converted["properties"]!!.jsonObject
        assertEquals(setOf("format", "additionalProperties", "const", "options"), properties.keys)
        assertEquals(listOf("format", "const"), converted["required"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals("fixed", properties["const"]!!.jsonObject["enum"]!!.jsonArray.single().jsonPrimitive.content)
        assertTrue(properties["format"]!!.jsonObject["description"]!!.jsonPrimitive.content.contains("date"))
        assertTrue(properties["options"]!!.jsonObject["properties"]!!.jsonObject.containsKey("enum"))
        assertTrue(converted["description"]!!.jsonPrimitive.content.contains("additionalProperties: false"))
    }

    @Test fun instructionsKeepPurposeAndLeaveParameterRulesInSchema() {
        val tool = Tool("mcp__server__search", "Search the web", parameters = { InputSchema.Obj(buildJsonObject {
            put("query", buildJsonObject { put("type", "string") })
            put("depth", buildJsonObject { put("type", "string"); put("enum", JsonArray(listOf(JsonPrimitive("basic"), JsonPrimitive("advanced")))) })
        }, listOf("query")) }, execute = { emptyList() })
        val description = tool.invocationDescription()
        assertEquals("Search the web", description)
        assertEquals(description, tool.invocationDescription())
        val schema = tool.invocationParameters() as InputSchema.Obj
        assertEquals(listOf("query"), schema.required)
        assertEquals(JsonPrimitive("string"), schema.properties.getValue("query").jsonObject["type"])
        assertEquals(listOf("basic", "advanced"), schema.properties.getValue("depth").jsonObject
            .getValue("enum").jsonArray.map { it.jsonPrimitive.content })
    }
}
