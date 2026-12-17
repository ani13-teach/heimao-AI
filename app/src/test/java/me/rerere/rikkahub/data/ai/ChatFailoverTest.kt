package me.rerere.rikkahub.data.ai

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import me.rerere.ai.provider.*
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import org.junit.Assert.*
import org.junit.Test

class ChatFailoverTest {
    private val a = Model(modelId = "same-model", streamOutput = true)
    private val b = a.copy(id = kotlin.uuid.Uuid.random())
    private val c = a.copy(id = kotlin.uuid.Uuid.random())
    private val models = listOf(a, b, c)
    private val providers = models.mapIndexed { i, model ->
        ProviderSetting.OpenAI(name = "provider-$i", apiKey = "key-$i-1,key-$i-2", models = listOf(model))
    }
    private val settings = Settings(providers = providers, chatFailoverEnabled = true,
        chatFallbackModelIds = mapOf(a.id to listOf(b.id, c.id)))

    @Test fun `off uses selected primary even with a saved successful fallback`() {
        val candidates = settings.copy(chatFailoverEnabled = false).chatRouteCandidates(a)
        assertEquals(listOf(a), candidates)
        assertEquals(a, preferredChatRoute(a, candidates, listOf(completed(b))))
        assertEquals(listOf(a, b, c), settings.chatRouteCandidates(a))
    }

    @Test fun `only explicitly selected compatible providers participate`() {
        assertEquals(listOf(a, b), settings.copy(chatFallbackModelIds = mapOf(a.id to listOf(b.id, b.id, a.id))).chatRouteCandidates(a))
        val other = b.copy(modelId = "other")
        assertFalse(chatRouteCompatible(a, other, providers.map { it.copy(models = listOf(other)) }))
        assertFalse(chatRouteCompatible(a, b.copy(abilities = listOf(ModelAbility.TOOL)), providers))
        assertFalse(chatRouteCompatible(a, b, listOf(providers[0], providers[1].copy(enabled = false))))
        assertFalse(chatRouteCompatible(a, b, listOf(providers[0], providers[1].copy(useResponseApi = true))))
        assertFalse(chatRouteCompatible(a, b, listOf(providers[0].copy(models = listOf(a, b)))))
        assertEquals(listOf(a), settings.copy(chatFallbackModelIds = mapOf(b.id to listOf(c.id))).chatRouteCandidates(a))
    }

    @Test fun `disabled primary is skipped and a single remaining fallback stays usable`() {
        val available = settings.copy(providers = listOf(providers[0].copy(enabled = false), providers[1]))
            .chatRouteCandidates(a)
        assertEquals(listOf(b), available)
        assertEquals(b, preferredChatRoute(a, available, emptyList()))
    }

    @Test fun `successful route survives message serialization without changing its content`() {
        val history = listOf(completed(b), UIMessage.user("next"))
        val restored = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(history))
        assertEquals(b, preferredChatRoute(a, models, restored))
        assertEquals("answer", restored.first().toText())
        assertEquals(c, preferredChatRoute(c, models, restored))
        assertEquals(a, preferredChatRoute(a, models, listOf(completed(b).copy(finishedAt = null))))
        assertEquals(a, preferredChatRoute(a, listOf(a, c), restored))
    }

    @Test fun `B failure tries C then recovered A and never circles within one send`() = runBlocking {
        var now = 0L
        val cooldowns = ChatRouteCooldowns(clockMillis = { now })
        cooldowns.failed(a)
        assertEquals(listOf(b, c), cooldowns.ordered(models, b))
        now = 60_000L
        assertEquals(listOf(b, c, a), cooldowns.ordered(models, b))
        val tried = mutableListOf<Model>()
        val budget = GenerationAttemptBudget(10, 120_000L)
        val result = runWithChatRoutes(cooldowns.ordered(models, b), budget, cooldowns, { false }) { model ->
            budget.beginAttempt()
            tried += model
            if (model != a) throw IOException("offline")
            "recovered"
        }
        assertEquals("recovered", result)
        assertEquals(listOf(b, c, a), tried)
        assertEquals(listOf(a), cooldowns.ordered(models, a))
    }

    @Test fun `all cooling routes do not send new requests`() = runBlocking {
        val cooldowns = ChatRouteCooldowns()
        models.forEach(cooldowns::failed)
        var calls = 0
        assertTrue(runCatching {
            runWithChatRoutes(cooldowns.ordered(models, a), GenerationAttemptBudget(10, 120_000), cooldowns, { false }) {
                calls++
            }
        }.isFailure)
        assertEquals(0, calls)
    }

    @Test fun `local session identity preserves API key selection and log grouping`() {
        val session = conversationSessionId("assistant", "conversation")
        assertEquals("hm-361c425c6d671782c61f2a50a2df9524", session)
        assertEquals(session, conversationSessionId("assistant", "conversation"))
        assertNotEquals(session, conversationSessionId("other", "conversation"))
        assertNotEquals(session, conversationSessionId("assistant", "other"))
        assertNotEquals(conversationSessionId("ab", "c"), conversationSessionId("a", "bc"))
    }

    @Test fun `actual transport retries and fallback share budget and keep prompt`() = runBlocking {
        val prompt = listOf(UIMessage.system("stable system"), UIMessage.user("question"))
        val logical = LogicalPrompt.fromMessages(prompt)
        val session = conversationSessionId("assistant", "conversation")
        val budget = GenerationAttemptBudget(3, 120_000)
        val requests = mutableListOf<Triple<Model, List<UIMessage>, TextGenerationParams>>()
        val result = runWithChatRoutes(models, budget, ChatRouteCooldowns(), { false }) { model ->
            val provider = object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
                override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                    requests += Triple(params.model, messages, params)
                    if (model == a) throw IOException("offline")
                    emit(StreamChunk.TextDelta("answer", "from B"))
                    emit(StreamChunk.Finish())
                }
            }
            provider.generateTextWithModelTransport(
                model.findProvider(providers)!!.forChatSession(session), prompt,
                TextGenerationParams(model = model, logicalPrompt = logical),
                retryPolicy = RetryPolicy(1, 120_000, maxAttempts = 2), attemptBudget = budget,
            )
        }
        assertEquals("from B", result.last().toText())
        assertEquals(listOf(a, a, b), requests.map { it.first })
        requests.forEach { (_, messages, params) ->
            assertEquals(prompt, messages)
            assertEquals(logical, params.logicalPrompt)
        }
    }

    @Test fun `exhausted budget stops before another provider`() = runBlocking {
        val budget = GenerationAttemptBudget(2, 120_000)
        val tried = mutableListOf<Model>()
        assertTrue(runCatching {
            runWithChatRoutes(models, budget, ChatRouteCooldowns(), { false }) { model ->
                budget.beginAttempt()
                tried += model
                throw IOException("offline")
            }
        }.isFailure)
        assertEquals(listOf(a, b), tried)
    }

    @Test fun `text reasoning and tool output each prevent switching even after retry rollback`() = runBlocking {
        for (part in listOf(UIMessagePart.Text("partial"), UIMessagePart.Reasoning("thought"), UIMessagePart.Tool("t", "read", "{}"))) {
            var started = false
            var calls = 0
            val budget = GenerationAttemptBudget(10, 120_000)
            val baseline = listOf(UIMessage.user("task"))
            val error = runCatching {
                runWithChatRoutes(models, budget, ChatRouteCooldowns(), { started }) {
                    budget.beginAttempt()
                    calls++
                    started = started || (baseline + UIMessage.assistant("").copy(parts = listOf(part))).hasGeneratedContentSince(baseline)
                    started = started || baseline.hasGeneratedContentSince(baseline)
                    throw IOException("stream cut")
                }
            }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(1, calls)
        }
    }

    @Test fun `cancel and malformed requests stop while provider specific credentials can fall back`() {
        assertFalse(canSwitchChatRoute(CancellationException("stop")))
        assertFalse(canSwitchChatRoute(HttpException("bad request", 400)))
        assertTrue(canSwitchChatRoute(HttpException("unauthorized", 401)))
        assertTrue(canSwitchChatRoute(HttpException("rate limited", 429)))
        assertTrue(canSwitchChatRoute(HttpException("unavailable", 503)))
    }

    @Test fun `retry rollback never changes a historical assistant route`() {
        val baseline = listOf(UIMessage.user("task"), completed(a))
        assertSame(baseline, markChatRouteResponse(baseline, baseline, a, b))
        val updated = baseline.dropLast(1) + baseline.last().copy(
            parts = baseline.last().parts + UIMessagePart.Text("new output"),
        )
        val marked = markChatRouteResponse(updated, baseline, a, b)
        assertEquals(b.id, marked.last().modelId)
        assertEquals(a.id, marked.last().chatRoutePrimaryModelId)
        assertEquals(updated.last().parts, marked.last().parts)
        assertEquals(a.id, baseline.last().modelId)
    }

    @Test fun `session fixes key without editing saved provider configuration`() {
        val original = providers.first()
        val selected = original.forChatSession("conversation") as ProviderSetting.OpenAI
        assertEquals(selected.apiKey, (original.forChatSession("conversation") as ProviderSetting.OpenAI).apiKey)
        assertTrue(selected.apiKey in original.apiKey.split(','))
        assertEquals("key-0-1,key-0-2", original.apiKey)
        assertEquals(original.id, selected.id)
    }

    private fun completed(model: Model) = UIMessage.assistant("answer").copy(
        modelId = model.id, chatRoutePrimaryModelId = a.id,
        finishedAt = LocalDateTime(2026, 1, 1, 12, 0),
    )
}
