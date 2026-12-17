package me.rerere.ai.ui

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class ToolValidationRecoveryTest {
    private fun group(id: String, input: String = "{}", error: String? = "missing query", name: String = "search"): UIMessage =
        UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool(id, name, input, callGroupId = id).let { call ->
                if (error == null) call.copy(output = listOf(UIMessagePart.Text("result"))) else call.withValidationFailure(error)
            },
        ))

    @Test fun identicalErrorsStopEarlyEvenIfJsonKeyOrderOrCallIdsChange() {
        val messages = listOf(UIMessage.user("request"),
            group("first", """{"query":5,"limit":1}"""),
            group("second", """{ "limit":1, "query":5 }"""),
        )
        val state = toolValidationRecoveryState(messages)
        assertEquals(2, state.failedGroups)
        assertTrue(state.repeatedFailure)
        assertTrue(state.exhausted)
        assertEquals(state, toolValidationRecoveryState(Json.decodeFromString(Json.encodeToString(messages))))
    }

    @Test fun changedArgumentsErrorsOrToolsAllowProgressButBudgetIsFinite() {
        var messages = listOf(UIMessage.user("request"), group("first"))
        messages += group("second", "[]")
        assertFalse(toolValidationRecoveryState(messages).exhausted)
        messages += group("third", "[]", "needs object")
        assertFalse(toolValidationRecoveryState(messages).exhausted)
        messages += group("fourth", "[]", "needs object", "extract")
        assertTrue(toolValidationRecoveryState(messages).exhausted)
    }

    @Test fun successfulGroupBreaksConsecutiveFailureComparisonAndOldUserTurnsAreExcluded() {
        val messages = listOf(UIMessage.user("request"), group("first"), group("healthy", error = null), group("third"))
        assertFalse(toolValidationRecoveryState(messages).repeatedFailure)
        assertTrue(toolValidationRecoveryState(messages).needsCorrection)
        val newTurn = messages + UIMessage.user("next")
        assertEquals(0, toolValidationRecoveryCount(newTurn))
        assertFalse(toolValidationRecoveryState(newTurn).needsCorrection)
    }

    @Test fun parallelFailuresShareOneBudgetAcrossMessageSegmentsAndOrderDoesNotMatter() {
        val first = group("first").getTools().single()
        val second = first.copy(toolCallId = "sibling", input = "[]")
        val messages = listOf(UIMessage.user("request"),
            UIMessage.assistant("").copy(parts = listOf(first)),
            UIMessage.assistant("").copy(parts = listOf(second)),
        )
        assertEquals(1, toolValidationRecoveryCount(messages))
        val repeat = UIMessage.assistant("").copy(parts = listOf(
            second.copy(toolCallId = "new-sibling", callGroupId = "retry"),
            first.copy(toolCallId = "new-first", callGroupId = "retry"),
        ))
        assertTrue(toolValidationRecoveryState(messages + repeat).exhausted)
    }
}
