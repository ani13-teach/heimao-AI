package me.rerere.ai.provider

import kotlinx.serialization.json.*
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ui.StreamChunk
import org.junit.Assert.*
import org.junit.Test

class ReasoningDiagnosticsTest {
    private fun body(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun params() = TextGenerationParams(
        Model(modelId = "custom-gemini", abilities = listOf(ModelAbility.REASONING)),
        reasoningLevel = ReasoningLevel.HIGH,
        customBody = listOf(CustomBody("generationConfig", body("""{"thinkingConfig":{"includeThoughts":false}}"""))),
    )

    @Test
    fun `captures final request parameters and distinguishes reasoning usage from returned text`() {
        val capture = ReasoningCapture(body("""{"contents":[{"text":"private prompt"}],"generationConfig":{"thinkingConfig":{"includeThoughts":false}}}"""), params(), true)
        capture.wire("""{"modelVersion":"real-gemini","responseId":"response-1","candidates":[{"content":{"parts":[{"text":"answer"}]},"finishReason":"STOP"}],"usageMetadata":{"thoughtsTokenCount":45,"candidatesTokenCount":6}}""", null)
        capture.chunks(listOf(StreamChunk.TextDelta("text-1", "answer")))
        val trace = capture.snapshot()
        assertEquals("HIGH", trace.configuredLevel)
        assertTrue(trace.reasoningAbility)
        assertEquals(false, trace.requestParameters["generationConfig"]!!.jsonObject["thinkingConfig"]!!.jsonObject["includeThoughts"]!!.jsonPrimitive.boolean)
        assertEquals(listOf("generationConfig"), trace.customParameterKeys)
        assertFalse(trace.requestParameters.toString().contains("private prompt"))
        assertEquals(45L, trace.thoughtTokens)
        assertEquals(0L, trace.parsedReasoningChars)
        assertEquals(6L, trace.parsedTextChars)
        assertEquals(listOf("real-gemini"), trace.responseModels)
        assertEquals(listOf("response-1"), trace.responseIds)
        assertEquals(listOf("STOP"), trace.finishReasons)
        assertTrue(trace.reasoningFields.isEmpty())
    }

    @Test
    fun `preserves unsupported reasoning details and empty fields independently of decoded text`() {
        val capture = ReasoningCapture(body("{}"), params(), true)
        capture.wire("""{"id":"chat-1","choices":[{"delta":{"reasoning_content":"","reasoning":"visible thought","reasoning_details":[{"type":"reasoning.text","text":"detail thought"}]}}]}""", null)
        val trace = capture.snapshot()
        assertTrue(trace.reasoningFields.any { it.endsWith("reasoning_content") })
        assertTrue(trace.reasoningFields.any { it.endsWith("reasoning_details") })
        assertTrue(trace.events.single().data.contains("detail thought"))
        assertEquals(0L, trace.parsedReasoningChars)
    }

    @Test
    fun `keeps final metadata after trace limits and merges partial usage reports`() {
        val capture = ReasoningCapture(body("{}"), params(), true, maxTraceChars = 40, maxEvents = 1)
        capture.wire("""{"usage":{"completion_tokens_details":{"reasoning_tokens":12}},"text":"a long response that fills the trace"}""", null)
        capture.wire("""{"id":"last-response","choices":[{"finish_reason":"stop"}],"usage":{"completion_tokens":30}}""", null)
        capture.wire("[DONE]", null)
        val trace = capture.snapshot()
        assertTrue(trace.traceTruncated)
        assertEquals(3, trace.eventCount)
        assertEquals(1, trace.events.size)
        assertEquals(40, trace.events.single().data.length)
        assertEquals(12L, trace.thoughtTokens)
        assertNotNull(trace.usage!!["completion_tokens_details"])
        assertEquals(30, trace.usage["completion_tokens"]!!.jsonPrimitive.int)
        assertEquals(listOf("last-response"), trace.responseIds)
        assertEquals(listOf("stop"), trace.finishReasons)
    }

    @Test
    fun `redacts actual credentials signatures and image data before truncation`() {
        val capture = ReasoningCapture(body("{}"), params(), true, secrets = listOf("opaquecredential123"))
        capture.wire("""{"api_key":"other-secret","candidates":[{"content":{"parts":[{"thought":true,"text":"key opaquecredential123 Bearer abc123","thoughtSignature":"signature-secret"},{"inlineData":{"data":"image-secret"}}]}}]}""", null)
        val saved = capture.snapshot().events.single().data
        for (secret in listOf("opaquecredential123", "other-secret", "abc123", "signature-secret", "image-secret")) assertFalse(saved.contains(secret))
        assertTrue(saved.contains("[REDACTED]"))
        assertTrue(capture.snapshot().reasoningFields.any { it.endsWith("thought") })
        assertTrue(capture.snapshot().reasoningFields.any { it.endsWith("thoughtSignature") })
    }

    @Test
    fun `disabled capture stores no responses and cancellation preserves partial trace once`() {
        for (enabled in listOf(false, true)) {
            val records = mutableListOf<CacheRequestRecord>()
            val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session", records::add).also { it.captureReasoning = enabled }
            val request = okhttp3.Request.Builder().url("https://relay.example").build()
            val call = diagnostics.begin(request, body("{}"), ProviderSetting.OpenAI(), PromptCacheApi.CHAT_COMPLETIONS, params())!!
            call.wireEvent("""{"choices":[{"delta":{"reasoning_content":"partial"}}]}""", id = "event-1")
            call.chunks(listOf(StreamChunk.ReasoningDelta("r", "partial")))
            call.finish(CacheRequestOutcome.CANCELLED)
            call.wireEvent("late content")
            call.finish(CacheRequestOutcome.SUCCESS)
            assertEquals(1, records.size)
            assertEquals(CacheRequestOutcome.CANCELLED, records.single().outcome)
            if (enabled) {
                val trace = requireNotNull(records.single().reasoning)
                assertEquals(1, trace.eventCount)
                assertEquals("event-1", trace.events.single().id)
                assertEquals("partial".length.toLong(), trace.parsedReasoningChars)
            } else assertNull(records.single().reasoning)
        }
    }

    @Test
    fun `malformed events remain diagnosable and parsed reasoning counts are independent`() {
        val capture = ReasoningCapture(body("{}"), params(), true)
        capture.wire("invalid response Bearer credential123", "error")
        capture.chunks(listOf(StreamChunk.ReasoningDelta("reason-1", "thinking"), StreamChunk.TextDelta("text-1", "done")))
        val trace = capture.snapshot()
        assertEquals(1, trace.malformedEvents)
        assertEquals(8L, trace.parsedReasoningChars)
        assertEquals(4L, trace.parsedTextChars)
        assertFalse(trace.events.single().data.contains("credential123"))
        assertFalse(trace.traceTruncated)
    }
}
