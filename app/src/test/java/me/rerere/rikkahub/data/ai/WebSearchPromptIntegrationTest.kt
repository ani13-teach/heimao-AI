package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.projectWebSearchContent
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class WebSearchPromptIntegrationTest {
    private fun originals(): List<UIMessage> {
        val body = (1..600).joinToString("\n\n") { "Garden record $it: soil and weather measurements." } +
            "\n\n# Export\n\nThe free plan supports export.\n\nHowever, export is limited to three times per month."
        val result = buildJsonObject { put("items", buildJsonArray { add(buildJsonObject {
            put("title", "Export plans"); put("url", "https://example.test/plans"); put("text", body)
            put("id", "cite01"); put("index", 1)
        }) }) }
        return listOf(UIMessage.user("free plan export limits"), UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool("search-call", "search_web", "{\"query\":\"free plan export limits\"}",
                listOf(UIMessagePart.Text(result.toString()))),
        )))
    }

    private fun conversation(messages: List<UIMessage>) = Conversation(
        assistantId = Uuid.random(), messageNodes = messages.map { MessageNode.of(it) },
    )

    @Test fun `model receives full source text while durable commit keeps original fields`() = runBlocking {
        val messages = originals()
        val prepared = prepareContextBlockPrompt(
            conversation(messages), messages, emptyList(), 0,
            buildPrompt = { LogicalPrompt.fromMessages(projectWebSearchContent(messages)) },
            compactPrompt = { _, _ -> error("Historical summarization is disabled") },
        )
        assertTrue(prepared.activeBlocks.isEmpty())
        val request = prepared.prompt.toMessages().joinToString { Json.encodeToString(it) }
        assertTrue(request.contains("Garden record 1:"))
        assertTrue(request.contains("Garden record 600:"))
        assertTrue(request.contains("three times per month"))
        val output = prepared.prompt.toMessages().flatMap { it.getTools() }.single().output.single() as UIMessagePart.Text
        assertEquals(setOf("title", "url", "content"), Json.parseToJsonElement(output.text).jsonArray.single().jsonObject.keys)
        var committed = false
        committedContextBlockPrompt(prepared.prompt, messages, emptyList()) { saved, blocks ->
            assertEquals(messages, saved)
            assertTrue(blocks.isEmpty())
            val original = (saved[1].getTools().single().output.single() as UIMessagePart.Text).text
            assertTrue(original.contains("cite01"))
            committed = true
        }
        assertTrue(committed)
    }

    @Test fun `existing context blocks remain valid against original sources`() = runBlocking {
        val messages = originals() + UIMessage.assistant("Export is limited.") + listOf(
            UIMessage.user("recent"), UIMessage.assistant("recent answer"), UIMessage.user("current"),
        )
        val source = conversation(messages)
        val compacted = compactContextBlocks(
            LogicalPrompt.fromMessages(messages), source, messages, emptyList(),
            estimatePromptTokens(LogicalPrompt.fromMessages(messages)), 1_000,
        ) { _, _ -> "Export is available with a monthly limit of three." }
        val block = compacted.blocks.single()
        assertEquals(listOf(block), activeContextBlocks(source, messages, listOf(block)))
        val sent = transformContextBlockInput(projectWebSearchContent(messages), listOf(block)) { it }
        assertEquals(1, sent.count { it.id == block.id })
        assertFalse(sent.any { it.getTools().isNotEmpty() })
        assertEquals(listOf(block), activeContextBlocks(source, messages, listOf(block)))
        assertEquals(contextSourceHash(messages.take(3)), block.sourceHash)
    }
}
