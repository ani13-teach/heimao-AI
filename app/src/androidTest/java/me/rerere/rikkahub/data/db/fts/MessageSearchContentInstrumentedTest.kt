package me.rerere.rikkahub.data.db.fts

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.validateToolArguments
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.createConversationTools
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class MessageSearchContentInstrumentedTest {
    @Test
    fun titleWildcardsAndBackslashesAreLiteralWithinTheAssistantScope() = runBlocking {
        SearchRepositoryFixture().use { fixture ->
            val owner = Uuid.random()
            val titles = listOf("model_v2", "modelAv2", "100% done", "100 yuan", "C:\\work", "C:work")
            titles.forEach { title ->
                fixture.repository.insertConversation(Conversation(assistantId = owner, title = title, messageNodes = emptyList()))
            }
            fixture.repository.insertConversation(Conversation(assistantId = Uuid.random(), title = "model_v2", messageNodes = emptyList()))
            for ((query, expected) in listOf(
                "model_v2" to "model_v2", "100%" to "100% done", "C:\\work" to "C:\\work",
                "%" to "100% done", "_" to "model_v2",
            )) {
                assertEquals(listOf(expected), fixture.repository.searchMessages(query, assistantId = owner).map { it.title })
            }
        }
    }

    @Test
    fun bodySnippetsPreserveOriginalBracketsAndOnlyHighlightRealMatches() = runBlocking {
        SearchRepositoryFixture().use { fixture ->
            val owner = Uuid.random()
            fixture.repository.insertConversation(Conversation(
                assistantId = owner, title = "body",
                messageNodes = listOf(UIMessage.assistant("project[accepted]plan [needle] [end]").toMessageNode()),
            ))
            fixture.repository.insertConversation(Conversation(assistantId = owner, title = "needle[title]", messageNodes = emptyList()))
            val results = fixture.repository.searchMessages("needle", assistantId = owner)
            val body = results.single { it.nodeId != null }
            assertTrue(body.snippet.contains("project[accepted]plan"))
            assertTrue(body.snippet.contains("[needle]"))
            assertTrue(body.snippet.contains("[end]"))
            assertEquals(listOf("needle"), body.snippetHighlights.map { body.snippet.substring(it) })
            val title = results.single { it.nodeId == null }
            assertEquals("needle[title]", title.snippet)
            assertTrue(title.snippetHighlights.isEmpty())
        }
    }

    @Test
    fun searchMatchTextCentersTheReadToolAndReturnedOffsetContinuesTheHit() = runBlocking {
        SearchRepositoryFixture().use { fixture ->
            val owner = Uuid.random()
            val current = Uuid.random()
            val text = "prefix ".repeat(700) + "UniqueNeedle" + " suffix".repeat(700)
            val message = UIMessage.assistant(text)
            val saved = fixture.repository.insertConversation(Conversation(
                assistantId = owner, messageNodes = listOf(message.toMessageNode()),
            ))
            val tools = createConversationTools(fixture.repository, owner, current)
            val search = tools.single { it.name == "conversation_search" }
            val read = tools.single { it.name == "conversation_read" }
            val searchArgs = buildJsonObject { put("query", "UniqueNeedle") }
            assertNull(validateToolArguments(searchArgs, search.parameters()))
            val searchResult = Json.parseToJsonElement((search.execute(searchArgs).single() as UIMessagePart.Text).text)
                .jsonArray.single().jsonObject
            assertEquals("UniqueNeedle", searchResult["match_text"]!!.jsonPrimitive.content)
            fun readArgs(offset: Int? = null) = buildJsonObject {
                put("conversation_id", saved.id.toString())
                put("node_id", saved.messageNodes.single().id.toString())
                put("message_id", message.id.toString())
                put("match_text", searchResult["match_text"]!!)
                put("radius", 0)
                if (offset != null) put("offset", offset)
            }
            val firstArgs = readArgs()
            assertNull(validateToolArguments(firstArgs, read.parameters()))
            val first = Json.parseToJsonElement((read.execute(firstArgs).single() as UIMessagePart.Text).text)
                .jsonArray.single().jsonObject
            assertTrue(first["text"]!!.jsonPrimitive.content.contains("UniqueNeedle"))
            assertTrue(first["offset"]!!.jsonPrimitive.int > 0)
            assertTrue(first["truncated"]!!.jsonPrimitive.boolean)
            val nextOffset = first["next_offset"]!!.jsonPrimitive.int
            val next = Json.parseToJsonElement((read.execute(readArgs(nextOffset)).single() as UIMessagePart.Text).text)
                .jsonArray.single().jsonObject
            assertEquals(nextOffset, next["offset"]!!.jsonPrimitive.int)
            assertTrue(text.substring(nextOffset).startsWith(next["text"]!!.jsonPrimitive.content))
            val foreign = createConversationTools(fixture.repository, Uuid.random(), current)
                .single { it.name == "conversation_read" }
            assertTrue(runCatching { foreign.execute(firstArgs) }.isFailure)
        }
    }
}
