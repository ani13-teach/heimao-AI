package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.*
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test

class ToolCallValidationTest {
    private val definition = Tool("search", "", parameters = { InputSchema.Obj(buildJsonObject {
        put("query", buildJsonObject { put("type", "string") })
    }, listOf("query")) }, execute = { error("validation must not execute tools") })
    private fun call(input: String = "{}", name: String = "search", group: String = "group-1") =
        UIMessagePart.Tool("call-1", name, input, callGroupId = group)

    @Test fun validationNeverExecutesInvalidCallsAndPreservesTheirOriginals() {
        for (original in listOf(call(), call("{"), call("[]"), call(name = "malformed secret tool"))) {
            val checked = validateToolCallForExecution(original, listOf(definition))
            assertNotNull(checked.validationFailure)
            assertEquals(original.input, checked.input)
            assertEquals(original.toolName, checked.toolName)
            assertTrue(checked.isExecuted)
            assertFalse(checked.output.toString().contains("malformed secret tool"))
            assertSame(checked, validateToolCallForExecution(checked, listOf(definition)))
        }
    }

    @Test fun validArgumentsKeepExactOriginalCallAndCancellationIsNotConvertedToValidationFailure() {
        val valid = call("""{"query":"hello"}""")
        assertSame(valid, validateToolCallForExecution(valid, listOf(definition)))
        assertTrue(runCatching {
            validateToolCallForExecution(valid, listOf(definition)) { throw CancellationException("stop") }
        }.exceptionOrNull() is CancellationException)
    }

    @Test fun existingMemoryArgumentRepairCanRunBeforeSchemaValidation() {
        val repaired = validateToolCallForExecution(call("invalid original JSON"), listOf(definition)) {
            buildJsonObject { put("query", "repaired") }
        }
        assertNull(repaired.validationFailure)
        assertEquals("invalid original JSON", repaired.input)
    }

    @Test fun recoveryBudgetSurvivesPersistenceApprovalResumeAndResetsOnRealUserTurn() {
        fun failed(group: String, input: String) = UIMessage.assistant("").copy(parts = listOf(
            validateToolCallForExecution(call(group = group, input = input), listOf(definition)),
        ))
        var messages = listOf(UIMessage.user("request"), failed("group-1", "{}"))
        assertFalse(toolValidationRecoveryState(messages).exhausted)
        assertEquals(1, toolValidationRecoveryCount(messages))
        messages = Json.decodeFromString(Json.encodeToString(messages))
        assertFalse(toolValidationRecoveryState(messages).exhausted)
        messages += failed("group-2", """{"query":5}""")
        assertFalse(toolValidationRecoveryState(messages).exhausted)
        messages += failed("group-3", "{")
        assertFalse(toolValidationRecoveryState(messages).exhausted)
        messages += failed("group-4", "[]")
        assertTrue(toolValidationRecoveryState(messages).exhausted)
        assertTrue(toolValidationRecoveryState(messages + UIMessage.user("feedback").copy(isSynthetic = true)).exhausted)
        assertFalse(toolValidationRecoveryState(messages + UIMessage.user("new request")).exhausted)
    }

    @Test fun feedbackIncludesSafeInputAndExactRequirementsButNeverUnknownToolInput() {
        val sensitive = call("""{"query":5,"api_key":"private-key","nested":{"password":"private-password"}}""")
        val checked = validateToolCallForExecution(sensitive, listOf(definition))
        val messages = listOf(UIMessage.assistant("").copy(parts = listOf(checked)))
        val feedback = messages.withToolValidationFeedback().last().toText()
        assertTrue(feedback.contains("search"))
        assertTrue(feedback.contains("requirements"))
        assertTrue(feedback.contains("query"))
        assertTrue(feedback.contains("string"))
        assertFalse(feedback.contains("private-key"))
        assertFalse(feedback.contains("private-password"))
        assertEquals(sensitive.input, checked.input)
        val restored = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(messages))
        assertEquals(feedback, restored.withToolValidationFeedback().last().toText())

        val unknown = validateToolCallForExecution(call("private-invalid-input", name = "private-invalid-tool"), listOf(definition))
        val unknownFeedback = listOf(UIMessage.assistant("").copy(parts = listOf(unknown))).withToolValidationFeedback().last().toText()
        assertTrue(unknownFeedback.contains("available_tools"))
        assertFalse(unknownFeedback.contains("private-invalid"))
    }
}
