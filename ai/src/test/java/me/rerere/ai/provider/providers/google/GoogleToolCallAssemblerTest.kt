package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.*
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test

class GoogleToolCallAssemblerTest {
    private fun fragment(assembler: GoogleToolCallAssembler, body: String) =
        assembler.append(Json.parseToJsonElement(body).jsonObject)

    @Test fun nameAndAnonymousArgumentsBecomeOneCallWithSignature() {
        val assembler = GoogleToolCallAssembler("r")
        fragment(assembler, """{"functionCall":{"name":"search","args":{}},"thoughtSignature":"opaque-signature"}""")
        fragment(assembler, """{"functionCall":{"args":{"query":"hello","max_results":5}}}""")
        val call = assembler.drain().single()
        assertEquals("search", call.toolName)
        assertEquals("hello", Json.parseToJsonElement(call.input).jsonObject["query"]?.jsonPrimitive?.content)
        assertTrue(call.metadata.toString().contains("opaque-signature"))
        assertEquals(listOf(1, 2), call.metadata!!["google_tool_wire_sequences"]!!.jsonArray.map { it.jsonPrimitive.int })
        assertTrue(assembler.drain().isEmpty())
    }

    @Test fun identifiedParallelCallsStaySeparateAndNestedFragmentsMerge() {
        val assembler = GoogleToolCallAssembler("r")
        fragment(assembler, """{"functionCall":{"id":"a","name":"search","args":{},"willContinue":true}}""")
        fragment(assembler, """{"functionCall":{"id":"b","name":"search","args":{},"willContinue":true}}""")
        fragment(assembler, """{"functionCall":{"id":"b","args":{"query":"second"},"willContinue":false}}""")
        fragment(assembler, """{"functionCall":{"id":"a","args":{"query":"first","options":{"count":3}}}}""")
        fragment(assembler, """{"functionCall":{"id":"a","args":{"options":{"depth":"advanced"}},"willContinue":false}}""")
        val calls = assembler.drain()
        assertEquals(2, calls.size)
        assertEquals(2, calls.map { it.toolCallId }.distinct().size)
        assertEquals("first", Json.parseToJsonElement(calls[0].input).jsonObject["query"]!!.jsonPrimitive.content)
        assertEquals(2, Json.parseToJsonElement(calls[0].input).jsonObject["options"]!!.jsonObject.size)
        assertEquals("second", Json.parseToJsonElement(calls[1].input).jsonObject["query"]!!.jsonPrimitive.content)
    }

    @Test fun ambiguousAnonymousFragmentIsNotAssignedToEitherParallelCall() {
        val assembler = GoogleToolCallAssembler("r")
        fragment(assembler, """{"functionCall":{"name":"first","args":{}}}""")
        fragment(assembler, """{"functionCall":{"name":"second","args":{}}}""")
        fragment(assembler, """{"functionCall":{"args":{"query":"unidentified"}}}""")
        val calls = assembler.drain()
        assertEquals(3, calls.size)
        assertEquals("", calls.last().toolName)
    }

    @Test fun completeCallsWithSameNameAndZeroArgumentCallsArePreserved() {
        val assembler = GoogleToolCallAssembler("r")
        repeat(2) { fragment(assembler, """{"functionCall":{"name":"search","args":{"query":"hello"}}}""") }
        repeat(2) { fragment(assembler, """{"functionCall":{"name":"list","args":{}}}""") }
        assertEquals(listOf("search", "search", "list", "list"), assembler.drain().map { it.toolName })
    }

    @Test fun splitStringJsonArgumentsAreAssembledBeforeValidation() {
        val assembler = GoogleToolCallAssembler("r")
        fragment(assembler, """{"functionCall":{"id":"a","name":"search","args":"{\"query\":","willContinue":true}}""")
        fragment(assembler, """{"functionCall":{"id":"a","args":"\"hello\"}","willContinue":false}}""")
        assertEquals("hello", Json.parseToJsonElement(assembler.drain().single().input).jsonObject["query"]!!.jsonPrimitive.content)
    }

    @Test fun decoderEmitsCompleteToolBeforeFollowingTextAndClosesItOnce() {
        val decoder = GoogleStreamDecoder("r", "model")
        val chunks = mutableListOf<StreamChunk>()
        chunks += decoder.accept(SseEvent(data = """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"search","args":{}}}]}}]}""")).chunks
        assertTrue(chunks.isEmpty())
        chunks += decoder.accept(SseEvent(data = """{"candidates":[{"content":{"parts":[{"functionCall":{"args":{"query":"hello"}}},{"text":"after"}]},"finishReason":"STOP"}]}""")).chunks
        assertEquals(1, chunks.filterIsInstance<StreamChunk.ToolCallStart>().size)
        assertEquals(1, chunks.filterIsInstance<StreamChunk.ToolCallEnd>().size)
        assertTrue(chunks.indexOfFirst { it is StreamChunk.ToolCallEnd } < chunks.indexOfFirst { it is StreamChunk.TextStart })
        val handler = StreamChunkHandler(Model())
        var messages = listOf(UIMessage.user("request"))
        chunks.forEach { messages = handler.handle(messages, it) }
        assertEquals("search", messages.last().getTools().single().toolName)
        assertEquals("hello", Json.parseToJsonElement(messages.last().getTools().single().input).jsonObject["query"]!!.jsonPrimitive.content)
    }

    @Test fun trailingSignatureFragmentRemainsOnTheSingleCall() {
        val assembler = GoogleToolCallAssembler("r")
        fragment(assembler, """{"functionCall":{"name":"search","args":{"query":"hello"}}}""")
        fragment(assembler, """{"functionCall":{},"thoughtSignature":"late-signature"}""")
        val call = assembler.drain().single()
        assertTrue(call.metadata.toString().contains("late-signature"))
        assertEquals("search", call.toolName)
    }

    @Test fun interruptionNeverPublishesAnIncompleteToolForExecution() {
        val decoder = GoogleStreamDecoder("r", "model")
        val result = decoder.accept(SseEvent(data = """{"candidates":[{"content":{"parts":[{"functionCall":{"name":"search","args":{}}}]}}]}"""))
        assertTrue(result.chunks.none { it is StreamChunk.ToolCallStart })
        try {
            decoder.onClosed()
            fail("unterminated stream must fail")
        } catch (_: java.io.IOException) {
            // The incomplete call never reaches the execution pipeline.
        }
    }


    @Test fun nameArrivingAfterArgumentsCompletesTheSingleUnidentifiedCall() {
        val assembler = GoogleToolCallAssembler("r")
        fragment(assembler, """{"functionCall":{"args":{"query":"hello"}}}""")
        fragment(assembler, """{"functionCall":{"name":"search"}}""")
        val call = assembler.drain().single()
        assertEquals("search", call.toolName)
        assertEquals("hello", Json.parseToJsonElement(call.input).jsonObject["query"]!!.jsonPrimitive.content)
    }

}
