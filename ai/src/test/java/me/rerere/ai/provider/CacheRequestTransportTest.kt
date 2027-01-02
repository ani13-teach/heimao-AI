package me.rerere.ai.provider

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.ai.ui.UIMessage
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class CacheRequestTransportTest {
    private val chat = """{"id":"chat-1","model":"test","choices":[{"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}],"usage":{"prompt_tokens":100,"completion_tokens":10,"prompt_tokens_details":{"cached_tokens":0}}}"""
    private val responses = """{"id":"resp-1","model":"test","status":"completed","output":[{"id":"msg-1","type":"message","role":"assistant","status":"completed","content":[{"type":"output_text","text":"answer","annotations":[]}]}],"usage":{"input_tokens":100,"output_tokens":10,"input_tokens_details":{"cached_tokens":0}}}"""
    private fun claude(reason: String = "end_turn") = """{"id":"msg-1","model":"test","type":"message","role":"assistant","content":[{"type":"text","text":"answer"}],"stop_reason":"$reason","usage":{"input_tokens":100,"output_tokens":10,"cache_read_input_tokens":0,"cache_creation_input_tokens":0}}"""
    private val google = """{"modelVersion":"test","candidates":[{"content":{"role":"model","parts":[{"text":"answer"}]},"finishReason":"STOP"}],"usageMetadata":{"promptTokenCount":100,"candidatesTokenCount":10,"cachedContentTokenCount":0}}"""
    private fun payload(api: String, stream: Boolean, continuation: Boolean = false): String {
        val value = when (api) { "chat" -> chat; "responses" -> responses; "claude" -> claude(if (continuation) "pause_turn" else "end_turn"); else -> google }
        if (!stream) return value
        return when (api) {
            "chat" -> "data: $value\n\ndata: [DONE]\n\n"
            "responses" -> "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":$value}\n\n"
            "claude" -> "event: message_start\ndata: {\"type\":\"message_start\",\"message\":$value}\n\n" +
                "event: content_block_start\ndata: {\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}\n\n" +
                "event: content_block_delta\ndata: {\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"answer\"}}\n\n" +
                "event: content_block_stop\ndata: {\"type\":\"content_block_stop\",\"index\":0}\n\n" +
                "event: message_delta\ndata: {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"${if (continuation) "pause_turn" else "end_turn"}\"},\"usage\":{\"output_tokens\":10}}\n\n" +
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n\n"
            else -> "data: $value\n\n"
        }
    }

    private suspend fun run(api: String, stream: Boolean, client: OkHttpClient, diagnostics: CacheRequestDiagnostics?,
        retries: Boolean = false, observer: CacheSamplingObserver? = null) {
        val params = TextGenerationParams(model = Model(modelId = "test", streamOutput = stream), cacheDiagnostics = diagnostics, cacheSamplingObserver = observer)
        val messages = listOf(UIMessage.user("private prompt"))
        val retry = if (retries) RetryPolicy(intervalMillis = 1, maxDurationMillis = 10_000, maxAttempts = 2) else null
        when (api) {
            "chat", "responses" -> OpenAIProvider(client).generateTextWithModelTransport(
                ProviderSetting.OpenAI(baseUrl = "https://relay.example/v1", apiKey = "private-key", useResponseApi = api == "responses"),
                messages, params, retryPolicy = retry)
            "claude" -> ClaudeProvider(client).generateTextWithModelTransport(
                ProviderSetting.Claude(baseUrl = "https://relay.example/v1", apiKey = "private-key"), messages, params, retryPolicy = retry)
            else -> GoogleProvider(client).generateTextWithModelTransport(
                ProviderSetting.Google(baseUrl = "https://relay.example/v1", apiKey = "private-key"), messages, params, retryPolicy = retry)
        }
    }

    @Test(timeout = 30_000)
    fun `all four APIs record actual responses and repeated zero reads in both transports`() = runBlocking {
        for (api in listOf("chat", "responses", "claude", "google")) for (stream in listOf(false, true)) {
            val records = CopyOnWriteArrayList<CacheRequestRecord>()
            val counter = AtomicInteger()
            val type = if (stream) "text/event-stream" else "application/json"
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                counter.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", type).header("x-request-id", "request-123")
                    .body(payload(api, stream).toResponseBody(type.toMediaType())).build()
            }.build()
            try {
                val tracker = CacheWireTracker()
                repeat(2) { run(api, stream, client, CacheRequestDiagnostics(tracker, "session", records::add).also { it.captureReasoning = true }) }
                assertEquals("$api stream=$stream", 2, counter.get())
                assertEquals("$api stream=$stream", 2, records.size)
                assertEquals("$api stream=$stream", CacheReadAssessment.NO_READ, records[0].assessment)
                assertEquals("$api stream=$stream", CacheReadAssessment.NO_READ, records[1].assessment)
                assertEquals(100, records.last().usage!!.promptTokens)
                assertEquals(true, records.last().usage!!.cacheReadReported)
                assertEquals(200, records.last().httpStatus)
                assertEquals("request-123", records.last().serverRequestId)
                assertEquals("$api stream=$stream", "test", records.last().responseModel)
                assertTrue("$api stream=$stream", records.last().usageEvents.isNotEmpty())
                assertEquals(0, records.last().usageEvents.first().cacheReadTokens)
                if (api == "claude" && stream) {
                    assertEquals(listOf("MESSAGE_START", "MESSAGE_DELTA"), records.last().usageEvents.map { it.source })
                    assertNull(records.last().usageEvents.last().cacheReadTokens)
                }
                val trace = requireNotNull(records.last().reasoning)
                assertTrue("$api stream=$stream", trace.eventCount > 0)
                if (api == "responses" && stream) {
                    // This fixture contains only a terminal snapshot, without output text delta events.
                    assertEquals(0L, trace.parsedTextChars)
                    assertTrue(trace.events.single().data.contains("answer"))
                } else {
                    assertTrue("$api stream=$stream", trace.parsedTextChars > 0)
                }
                assertEquals("$api stream=$stream", stream, trace.streaming)
                assertEquals(0L, trace.parsedReasoningChars)
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test(timeout = 30_000)
    fun `Claude cache logging preserves contradictory wire counters without changing request bodies`() = runBlocking {
        val records = CopyOnWriteArrayList<CacheRequestRecord>()
        val bodies = CopyOnWriteArrayList<String>()
        val wire = payload("claude", stream = true)
            .replace("\"cache_read_input_tokens\":0", "\"cache_read_input_tokens\":60")
            .replace("\"cache_creation_input_tokens\":0", "\"cache_creation_input_tokens\":30")
            .replace("\"usage\":{\"output_tokens\":10}", "\"usage\":{\"output_tokens\":10,\"cache_read_input_tokens\":0}")
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val buffer = okio.Buffer()
            chain.request().body!!.writeTo(buffer)
            bodies += buffer.readUtf8()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", "text/event-stream")
                .body(wire.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        try {
            val params = TextGenerationParams(model = Model(modelId = "test", streamOutput = true))
            val setting = ProviderSetting.Claude(baseUrl = "https://relay.example/v1", apiKey = "private-key")
            val provider = ClaudeProvider(client)
            val messages = listOf(UIMessage.user("private prompt"))
            provider.generateTextWithModelTransport(setting, messages, params)
            provider.generateTextWithModelTransport(setting, messages,
                params.copy(cacheDiagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session", records::add)))
            assertEquals(2, bodies.size)
            assertEquals(bodies[0], bodies[1])
            val record = records.single()
            assertNull(record.reasoning)
            assertEquals("test", record.responseModel)
            assertEquals(CacheReadAssessment.NO_READ, record.assessment)
            assertEquals(0, record.usage!!.cacheReadTokens)
            assertEquals(listOf(60, 0), record.usageEvents.map { it.cacheReadTokens })
            assertEquals(listOf(30, null), record.usageEvents.map { it.cacheWriteTokens })
            assertEquals(listOf("MESSAGE_START", "MESSAGE_DELTA"), record.usageEvents.map { it.source })
            val encoded = kotlinx.serialization.json.Json.encodeToString(CacheRequestRecord.serializer(), record)
            assertFalse(encoded.contains("private prompt"))
            assertFalse(encoded.contains("private-key"))
            assertFalse(encoded.contains("answer"))
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test(timeout = 30_000)
    fun `HTTP failures and retries are recorded individually without duplicating completions`() = runBlocking {
        for (stream in listOf(false, true)) {
            val records = CopyOnWriteArrayList<CacheRequestRecord>()
            val counter = AtomicInteger()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val failed = counter.getAndIncrement() == 0
                val type = if (stream && !failed) "text/event-stream" else "application/json"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (failed) 503 else 200).message(if (failed) "Unavailable" else "OK")
                    .header("Content-Type", type)
                    .body((if (failed) "{\"error\":{\"message\":\"unavailable\"}}" else payload("chat", stream)).toResponseBody(type.toMediaType())).build()
            }.build()
            try {
                run("chat", stream, client, CacheRequestDiagnostics(CacheWireTracker(), "s", records::add).also { it.captureReasoning = true }, retries = true)
                assertEquals(2, counter.get())
                assertEquals(2, records.size)
                assertEquals(listOf(1, 2), records.map { it.attempt })
                assertEquals(listOf(1, 2), records.map { it.requestIndex })
                assertEquals(1, records.map { it.stepId }.distinct().size)
                assertEquals(CacheReadAssessment.REQUEST_FAILED, records.first().assessment)
                assertEquals(503, records.first().httpStatus)
                assertEquals(CacheReadAssessment.NO_READ, records.last().assessment)
                val failedTrace = requireNotNull(records.first().reasoning)
                if (!stream) assertTrue(failedTrace.events.single().data.contains("unavailable"))
                assertEquals(0L, failedTrace.parsedTextChars)
                assertNotNull(records.first().errorType)
                assertTrue(requireNotNull(records.last().reasoning).parsedTextChars > 0)
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test(timeout = 30_000)
    fun `Claude pause turn gets separate request records within the same attempt`() = runBlocking {
        for (stream in listOf(false, true)) {
            val records = CopyOnWriteArrayList<CacheRequestRecord>()
            val counter = AtomicInteger()
            val type = if (stream) "text/event-stream" else "application/json"
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", type)
                    .body(payload("claude", stream, continuation = counter.getAndIncrement() == 0).toResponseBody(type.toMediaType())).build()
            }.build()
            try {
                val samples = CopyOnWriteArrayList<CacheSample>()
                val observer = CacheSamplingTracker().observer("s", CacheSamplingContext("session", CacheSampleKind.CHAT, true), 1, samples::add)
                run("claude", stream, client, CacheRequestDiagnostics(CacheWireTracker(), "s", records::add), observer = observer)
                assertEquals(listOf(CacheSampleKind.CHAT, CacheSampleKind.INTERNAL), samples.map { it.kind })
                assertEquals(listOf(100L, 100L), samples.map { it.inputTokens })
                assertEquals(2, counter.get())
                assertEquals(2, records.size)
                assertEquals(listOf(1, 1), records.map { it.attempt })
                assertEquals(listOf(1, 2), records.map { it.requestIndex })
                assertEquals(CacheReadAssessment.NO_READ, records.last().assessment)
                assertTrue(records.last().comparison.promptChanged!!)
                assertEquals(100, records.last().usage!!.promptTokens)
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }
    @Test(timeout = 30_000)
    fun samplingWorksWithoutLogsAcrossAllProtocolsAndBothTransports() = runBlocking {
        for (api in listOf("chat", "responses", "claude", "google")) for (stream in listOf(false, true)) {
            val samples = CopyOnWriteArrayList<CacheSample>()
            val bodies = CopyOnWriteArrayList<String>()
            val type = if (stream) "text/event-stream" else "application/json"
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val buffer = okio.Buffer()
                chain.request().body!!.writeTo(buffer)
                bodies += buffer.readUtf8()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .header("Content-Type", type).body(payload(api, stream).toResponseBody(type.toMediaType())).build()
            }.build()
            try {
                run(api, stream, client, null)
                val tracker = CacheSamplingTracker()
                repeat(2) {
                    val observer = tracker.observer("provider:model", CacheSamplingContext("session", CacheSampleKind.CHAT, true), 1, samples::add)
                    run(api, stream, client, null, observer = observer)
                }
                assertEquals(2, samples.size)
                assertEquals(CacheSampleReason.BASELINE, samples.first().reason)
                assertEquals(CacheSampleReason.ELIGIBLE, samples.last().reason)
                assertEquals(CacheSampleConfidence.A, samples.last().confidence)
                assertEquals(100L, samples.last().reusableInputTokens)
                assertEquals(0L, samples.last().cacheTokens)
                assertEquals(100L, samples.last().inputTokens)
                assertEquals(bodies.first(), bodies.last())
                assertFalse(samples.toString().contains("private-key"))
                assertFalse(samples.toString().contains("private prompt"))
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }
}
