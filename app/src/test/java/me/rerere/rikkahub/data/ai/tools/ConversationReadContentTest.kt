package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class ConversationReadContentTest {
    private fun JsonArray.hit(message: UIMessage) = map { it.jsonObject }
        .single { it["message_id"]!!.jsonPrimitive.content == message.id.toString() }

    @Test
    fun `long hit is centered on actual match and can be read to the end`() {
        val source = "before ".repeat(700) + "NeedleHit" + " after".repeat(1200)
        val message = UIMessage.assistant(source)
        val first = buildConversationReadContent(listOf(message), message.id, "needlehit").hit(message)
        assertTrue(first["text"]!!.jsonPrimitive.content.contains("NeedleHit"))
        assertTrue(first["offset"]!!.jsonPrimitive.int > 0)
        assertTrue(first["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(source.length, first["total_characters"]!!.jsonPrimitive.int)
        val reconstructed = StringBuilder()
        var offset: Int? = 0
        while (offset != null) {
            val result = buildConversationReadContent(listOf(message), message.id, offset = offset).hit(message)
            val text = result["text"]!!.jsonPrimitive.content
            assertEquals(source.substring(offset, offset + text.length), text)
            reconstructed.append(text)
            offset = result["next_offset"]?.jsonPrimitive?.int
        }
        assertEquals(source, reconstructed.toString())
    }

    @Test
    fun `hit keeps its budget and closest neighbors despite five long preceding messages`() {
        val before = List(5) { UIMessage.user("start" + "$it".repeat(4500) + " question end") }
        val hit = UIMessage.assistant("needle answer")
        val after = UIMessage.user("follow-up " + "z".repeat(4500))
        val messages = before + hit + after
        val result = buildConversationReadContent(messages, hit.id, "needle")
        val ids = result.map { it.jsonObject["message_id"]!!.jsonPrimitive.content }
        assertTrue(ids.contains(hit.id.toString()))
        assertTrue(ids.contains(before.last().id.toString()))
        assertTrue(ids.contains(after.id.toString()))
        assertEquals(ids.sortedBy { id -> messages.indexOfFirst { it.id.toString() == id } }, ids)
        assertTrue(result.sumOf { it.jsonObject["text"]!!.jsonPrimitive.content.length } <= 12_000)
        assertTrue(result.hit(hit)["context_truncated"]!!.jsonPrimitive.boolean)
        val nearestQuestion = result.hit(before.last())["text"]!!.jsonPrimitive.content
        assertTrue(nearestQuestion.endsWith(" question end"))
        assertTrue(result.hit(after)["text"]!!.jsonPrimitive.content.startsWith("follow-up"))
    }

    @Test
    fun `short messages retain exact text while private parts and system messages are excluded`() {
        val question = UIMessage.user("question")
        val hit = UIMessage.assistant("answer").copy(parts = listOf(
            UIMessagePart.Text("answer"),
            UIMessagePart.Reasoning("private reasoning"),
        ))
        val result = buildConversationReadContent(listOf(UIMessage.system("private system"), question, hit), hit.id)
        assertEquals(listOf("question", "answer"), result.map { it.jsonObject["text"]!!.jsonPrimitive.content })
        assertFalse(result.hit(hit)["truncated"]!!.jsonPrimitive.boolean)
        assertNull(result.hit(hit)["next_offset"])
        assertNull(result.hit(hit)["context_truncated"])
        assertFalse(result.toString().contains("private"))
    }

    @Test
    fun `offset overrides match text and invalid positions or stale matches are rejected`() {
        val hit = UIMessage.assistant("a".repeat(5000) + "needle")
        assertEquals(3, buildConversationReadContent(listOf(hit), hit.id, "absent", 3)
            .hit(hit)["offset"]!!.jsonPrimitive.int)
        for (offset in listOf(-1, 5006, Int.MAX_VALUE)) {
            assertTrue(runCatching { buildConversationReadContent(listOf(hit), hit.id, offset = offset) }
                .exceptionOrNull() is IllegalArgumentException)
        }
        assertTrue(runCatching { buildConversationReadContent(listOf(hit), hit.id, "absent") }
            .exceptionOrNull() is IllegalArgumentException)
        assertTrue(runCatching { buildConversationReadContent(emptyList(), hit.id) }.isFailure)
    }

    @Test
    fun `continuation preserves emoji at an excerpt boundary`() {
        val source = "a".repeat(3999) + "🐈" + "end"
        val hit = UIMessage.assistant(source)
        val first = buildConversationReadContent(listOf(hit), hit.id).hit(hit)
        assertEquals(3999, first["text"]!!.jsonPrimitive.content.length)
        val next = buildConversationReadContent(listOf(hit), hit.id, offset = first["next_offset"]!!.jsonPrimitive.int).hit(hit)
        assertEquals("🐈end", next["text"]!!.jsonPrimitive.content)
        assertEquals(source, first["text"]!!.jsonPrimitive.content + next["text"]!!.jsonPrimitive.content)
    }
}
