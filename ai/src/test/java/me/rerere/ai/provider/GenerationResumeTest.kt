package me.rerere.ai.provider

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class GenerationResumeTest {
    private val prompt = listOf(UIMessage.system("system"), UIMessage.user("write a story"))
    private val policy = RetryPolicy(intervalMillis = 1, maxDurationMillis = 10_000, maxAttempts = 4)
    private val params = TextGenerationParams(
        model = Model(modelId = "test", streamOutput = true),
        logicalPrompt = LogicalPrompt.fromMessages(prompt),
    )

    @Test
    fun `successive interruptions retain output and update both request representations`() = runBlocking {
        val provider = ScriptedProvider(listOf(partial("one"), partial(" two"), complete(" three")))
        val updates = mutableListOf<List<UIMessage>>()
        val result = generate(provider) { updates += it }

        assertEquals("one two three", result.last().toText())
        assertEquals(2, result.size)
        assertEquals(3, provider.requests.size)
        assertEquals("one", provider.requests[1].first.dropLast(1).last().toText())
        assertEquals("one two", provider.requests[2].first.dropLast(1).last().toText())
        provider.requests.forEach { (messages, params) -> assertEquals(messages, params.logicalPrompt!!.toMessages()) }
        assertEquals(listOf(1, 2, 3), provider.requests.map { it.second.cacheAttempt })
        val firstOutput = updates.indexOfFirst { it.last().role == MessageRole.ASSISTANT }
        assertTrue(updates.drop(firstOutput).all { it.last().toText().startsWith("one") })
        assertEquals(1, updates.drop(firstOutput).map { it.last().id }.distinct().size)
        assertFalse(result.any { it.isSynthetic })
        assertNotNull(result.last().finishedAt)
    }

    @Test
    fun `received reasoning is retained and sent as context without incomplete signatures`() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { send ->
                send(StreamChunk.ReasoningStart("r"))
                send(StreamChunk.ReasoningDelta("r", "Need to examine the evidence"))
                throw IOException("disconnected")
            },
            complete("answer"),
        ))
        val result = generate(provider)
        val reasoning = result.last().parts.filterIsInstance<UIMessagePart.Reasoning>().single()
        assertEquals("Need to examine the evidence", reasoning.reasoning)
        assertNotNull(reasoning.finishedAt)
        assertTrue(provider.requests[1].first.last().toText().contains(reasoning.reasoning))
        assertTrue(provider.requests[1].first.none { it.parts.any { part -> part is UIMessagePart.Reasoning } })
        assertEquals("answer", result.last().parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
    }

    @Test
    fun `interrupted reasoning remains visible but is not replayed in later signed requests`() = runBlocking {
        val provider = ScriptedProvider(listOf(
            { send ->
                send(StreamChunk.ReasoningDelta("r", "unfinished thought"))
                throw IOException("disconnected")
            },
            complete("finished answer"),
        ))
        val history = generate(provider) + UIMessage.user("next question")
        assertTrue(history[1].parts.filterIsInstance<UIMessagePart.Reasoning>().single().isInterruptedReasoning())
        val client = OkHttpClient()
        val responseRequest = ResponseAPI(client, KeyRoulette.default()).buildMessages(history).toString()
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest", ProviderSetting.Claude::class.java, List::class.java,
            TextGenerationParams::class.java, Boolean::class.javaPrimitiveType!!,
        ).apply { isAccessible = true }
        val claudeRequest = method.invoke(ClaudeProvider(client), ProviderSetting.Claude(), history, params.copy(logicalPrompt = null), false).toString()
        for (request in listOf(responseRequest, claudeRequest)) {
            assertFalse(request.contains("unfinished thought"))
            assertTrue(request.contains("finished answer"))
            assertTrue(request.contains("next question"))
        }
    }

    @Test
    fun `empty continuation consumes another retry instead of accepting old content`() = runBlocking {
        val provider = ScriptedProvider(listOf(partial("first"), { it(StreamChunk.Finish()) }, complete(" last")))
        assertEquals("first last", generate(provider).last().toText())
        assertEquals(3, provider.requests.size)
        assertEquals(provider.requests[1].first.dropLast(1).last().toText(), provider.requests[2].first.dropLast(1).last().toText())
    }

    @Test
    fun `failure before receiving content retries the original prompt`() = runBlocking {
        val provider = ScriptedProvider(listOf({ throw IOException("offline") }, complete("answer")))
        assertEquals("answer", generate(provider).last().toText())
        assertEquals(prompt, provider.requests[1].first)
    }

    @Test
    fun `disabled resume restarts the response`() = runBlocking {
        val provider = ScriptedProvider(listOf(partial("discard"), complete("replacement")))
        val result = provider.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), prompt, params, retryPolicy = policy, resumeOnRetry = false,
        )
        assertEquals("replacement", result.last().toText())
        assertEquals(prompt, provider.requests[1].first)
    }

    @Test
    fun `cancelling after partial output does not retry`() = runBlocking {
        val provider = ScriptedProvider(listOf({ send ->
            send(StreamChunk.TextDelta("t", "keep"))
            throw CancellationException("user stopped")
        }))
        val updates = mutableListOf<List<UIMessage>>()
        val error = runCatching { generate(provider) { updates += it } }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(1, provider.requests.size)
        assertEquals("keep", updates.last().last().toText())
    }

    @Test
    fun `exhausting retries retains all received text and reports failure`() = runBlocking {
        val provider = ScriptedProvider(List(4) { partial("more") })
        val updates = mutableListOf<List<UIMessage>>()
        assertTrue(runCatching { generate(provider) { updates += it } }.exceptionOrNull() is IOException)
        assertEquals(4, provider.requests.size)
        assertEquals("moremoremoremore", updates.last().last().toText())
    }

    @Test
    fun `silent stream termination is retried from received text`() = runBlocking {
        val provider = ScriptedProvider(listOf({ it(StreamChunk.TextDelta("t", "start")) }, complete(" end")))
        assertEquals("start end", generate(provider).last().toText())
        assertEquals(2, provider.requests.size)
    }

    @Test
    fun `last failed attempt cannot leave incomplete tools for a later turn`() = runBlocking {
        val provider = ScriptedProvider(listOf({ send ->
            send(StreamChunk.TextDelta("t", "received"))
            send(StreamChunk.ToolCallStart("broken", "write"))
            send(StreamChunk.ToolCallDelta("broken", inputDelta = "{\"path\":"))
            throw IOException("disconnected")
        }))
        val updates = mutableListOf<List<UIMessage>>()
        val error = runCatching {
            provider.generateTextWithModelTransport(
                ProviderSetting.OpenAI(), prompt, params,
                retryPolicy = policy.copy(maxAttempts = 1), resumeOnRetry = true,
                onUpdateMessages = { updates += it },
            )
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(1, provider.requests.size)
        assertEquals("received", updates.last().last().toText())
        assertTrue(updates.last().last().getTools().isEmpty())
    }

    @Test
    fun `incomplete tools are removed while earlier completed tools remain`() = runBlocking {
        val completed = UIMessagePart.Tool("done", "read", "{}", output = listOf(UIMessagePart.Text("result")))
        val responseBase = listOf(UIMessage.user("task"), UIMessage.assistant("").copy(parts = listOf(completed)))
        val provider = ScriptedProvider(listOf(
            { send ->
                send(StreamChunk.TextDelta("t", "before"))
                send(StreamChunk.ToolCallStart("broken", "write"))
                send(StreamChunk.ToolCallDelta("broken", inputDelta = "{\"path\":"))
                throw IOException("disconnected")
            },
            complete(" after"),
        ))
        val result = provider.generateTextWithModelTransport(
            ProviderSetting.OpenAI(), prompt, params, responseMessages = responseBase,
            retryPolicy = policy, resumeOnRetry = true,
        )
        assertEquals(listOf(completed), result.last().getTools())
        assertEquals("before after", result.last().parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text })
        assertFalse(provider.requests[1].first.any { it.getTools().any { tool -> tool.toolCallId == "broken" } })
    }

    private suspend fun generate(
        provider: ScriptedProvider,
        update: suspend (List<UIMessage>) -> Unit = {},
    ) = provider.generateTextWithModelTransport(
        ProviderSetting.OpenAI(), prompt, params,
        responseMessages = listOf(UIMessage.user("write a story")),
        retryPolicy = policy, resumeOnRetry = true, onUpdateMessages = update,
    )

    private fun partial(text: String): suspend (suspend (StreamChunk) -> Unit) -> Unit = { send ->
        send(StreamChunk.TextDelta("t", text))
        throw IOException("disconnected")
    }

    private fun complete(text: String): suspend (suspend (StreamChunk) -> Unit) -> Unit = { send ->
        send(StreamChunk.TextStart("t"))
        send(StreamChunk.TextDelta("t", text))
        send(StreamChunk.TextEnd("t"))
        send(StreamChunk.Finish())
    }

    private class ScriptedProvider(
        val scripts: List<suspend (suspend (StreamChunk) -> Unit) -> Unit>,
    ) : Provider<ProviderSetting.OpenAI> {
        val requests = mutableListOf<Pair<List<UIMessage>, TextGenerationParams>>()
        override suspend fun listModels(providerSetting: ProviderSetting.OpenAI) = emptyList<Model>()
        override suspend fun generateText(providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("unexpected batch request")
        override suspend fun streamText(providerSetting: ProviderSetting.OpenAI, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> {
            val script = scripts[requests.size]
            requests += messages to params
            return flow { script { emit(it) } }
        }
    }
}
