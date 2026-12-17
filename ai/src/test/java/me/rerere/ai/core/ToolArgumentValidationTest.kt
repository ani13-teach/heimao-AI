package me.rerere.ai.core

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ToolArgumentValidationTest {
    private fun check(input: String, properties: String, required: List<String> = emptyList()): String? =
        validateToolArguments(Json.parseToJsonElement(input), InputSchema.Obj(Json.parseToJsonElement(properties).jsonObject, required))

    @Test fun requiredFieldsAndObjectRootAreChecked() {
        assertNotNull(check("{}", """{"query":{"type":"string"}}""", listOf("query")))
        for (input in listOf("[]", "null", "42", "true", "\"string\"")) {
            assertNotNull(validateToolArguments(Json.parseToJsonElement(input), null))
        }
        assertNull(check("""{"query":"hello"}""", """{"query":{"type":"string"}}""", listOf("query")))
    }

    @Test fun typesAreStrictAndNullableUnionsWork() {
        val rules = """{"x":{"type":["string","null"]},"n":{"type":"integer"},"b":{"type":"boolean"}}"""
        assertNull(check("""{"x":null,"n":2.0,"b":false}""", rules))
        assertNotNull(check("""{"x":1}""", rules))
        assertNotNull(check("""{"n":"2"}""", rules))
        assertNotNull(check("""{"n":2.5}""", rules))
        assertNotNull(check("""{"b":"true"}""", rules))
    }

    @Test fun nestedObjectsArraysAndRangesAreChecked() {
        val schema = """{"config":{"type":"object","required":["urls"],"additionalProperties":false,"properties":{"urls":{"type":"array","minItems":1,"maxItems":2,"items":{"type":"string"}},"count":{"type":"integer","minimum":1,"maximum":20}}}}"""
        assertNull(check("""{"config":{"urls":["https://example.com"],"count":10}}""", schema))
        for (input in listOf("""{"config":{}}""", """{"config":{"urls":[]}}""", """{"config":{"urls":[2]}}""", """{"config":{"urls":["a"],"count":21}}""", """{"config":{"urls":["a"],"unknown":true}}""")) {
            assertNotNull(input, check(input, schema))
        }
    }

    @Test fun enumPatternAndLengthAreCheckedWithoutDisclosingValues() {
        val properties = """{"topic":{"type":"string","enum":["general","news"]},"query":{"type":"string","minLength":1,"maxLength":20,"pattern":"^[a-z]+$"}}"""
        assertNull(check("""{"topic":"general","query":"hello"}""", properties))
        assertNotNull(check("""{"topic":"invalid-secret-value"}""", properties))
        assertNotNull(check("""{"query":""}""", properties))
        val error = check("""{"query":"private-secret-123"}""", properties)!!
        assertFalse(error.contains("private-secret"))
        assertNotNull(check("""{"query":"abcdefghijklmnopqrstuvwxyz"}""", properties))
    }

    @Test fun compositionsAndNumericEnumsWork() {
        val schema = """{"x":{"anyOf":[{"type":"integer","minimum":1},{"type":"string"}]},"y":{"oneOf":[{"type":"number"},{"type":"integer"}]},"z":{"enum":[1]}}"""
        assertNull(check("""{"x":"ok","z":1.0}""", schema))
        assertNotNull(check("""{"x":false}""", schema))
        assertNotNull(check("""{"y":1}""", schema))
    }

    @Test fun unknownKeywordsDoNotRejectOtherwiseValidTools() {
        assertNull(check("""{"query":"ok","optional":true}""", """{"query":{"type":"string","format":"custom-format","x-custom":true}}"""))
        assertNull(validateToolArguments(JsonObject(emptyMap()), null))
    }
}
