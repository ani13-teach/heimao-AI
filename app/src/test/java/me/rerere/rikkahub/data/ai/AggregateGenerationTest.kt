package me.rerere.rikkahub.data.ai

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.*
import me.rerere.ai.ui.*
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.datastore.*
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class AggregateGenerationTest {
    private val a = Model(modelId = "first", abilities = listOf(ModelAbility.TOOL), streamOutput = true)
    private val b = Model(modelId = "second", abilities = listOf(ModelAbility.TOOL), inputModalities = listOf(Modality.TEXT, Modality.IMAGE), streamOutput = true)
    private val c = Model(modelId = "third", streamOutput = false)
    private val aggregate = AggregateModel(name = "chat", modelIds = listOf(a.id, b.id, c.id))
    private val settings = Settings(
        providers = listOf(
            ProviderSetting.OpenAI(name = "one", models = listOf(a)),
            ProviderSetting.Google(name = "two", models = listOf(b)),
            ProviderSetting.Claude(name = "three", models = listOf(c)),
        ), aggregateModels = listOf(aggregate),
    )

    private fun completedReply(model: Model) = UIMessage.assistant("answer").copy(
        modelId = model.id, aggregateModelId = aggregate.id,
        finishedAt = kotlinx.datetime.LocalDateTime(2026, 9, 10, 12, 0),
    )

    private fun attemptsFor(history: List<UIMessage>, currentSettings: Settings = settings): List<Model> =
        aggregateAttemptModels(aggregate.id, aggregateCandidates(aggregate, currentSettings, history, false).models, history)

    @Test fun `new conversations start in configured order and later turns stick to the successful model`() = runBlocking {
        var history = listOf(UIMessage.user("hello"))
        val attempts = mutableListOf<Model>()
        repeat(2) {
            val result = runWithAggregateModels(attemptsFor(history), outputStarted = { false }, label = { it.modelId }) {
                attempts += it
                if (it == a) throw HttpException("missing model", 404)
                it
            }
            assertEquals(b, result)
            history = history + completedReply(result) + UIMessage.user("next question")
        }
        assertEquals(listOf(a, b, b), attempts)
        assertEquals(listOf(a, b, c), attemptsFor(listOf(UIMessage.user("another conversation"))))
    }

    @Test fun `failed preferred model restarts at first and sticks to the next success`() = runBlocking {
        var history = listOf(UIMessage.user("hello"), completedReply(c), UIMessage.user("next"))
        val attempts = mutableListOf<Model>()
        var failedPreferred = false
        val result = runWithAggregateModels(attemptsFor(history), outputStarted = { false }, label = { it.modelId }) {
            attempts += it
            if (!failedPreferred) {
                failedPreferred = true
                throw IOException("offline")
            }
            if (it == a) throw IOException("offline")
            it
        }
        assertEquals(listOf(c, a, b), attempts)
        assertEquals(b, result)
        history = history + completedReply(result) + UIMessage.user("continue")
        assertEquals(b, attemptsFor(history).first())
    }

    @Test fun `all failures try each candidate once regardless of the preferred model`() = runBlocking {
        for ((preferred, expected) in listOf(
            a to listOf(a, b, c), b to listOf(b, a, c), c to listOf(c, a, b),
        )) {
            val history = listOf(UIMessage.user("hello"), completedReply(preferred), UIMessage.user("next"))
            val attempts = mutableListOf<Model>()
            val error = runCatching {
                runWithAggregateModels(attemptsFor(history), outputStarted = { false }, label = { it.modelId }) {
                    attempts += it
                    throw IOException("offline")
                }
            }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(expected, attempts)
            assertEquals(1, error!!.message!!.lineSequence().count { it.startsWith("${preferred.modelId}：") })
        }
    }

    @Test fun `failed preferred and first configured models advance directly to the third model`() = runBlocking {
        val history = listOf(UIMessage.user("hello"), completedReply(b), UIMessage.user("next"))
        val attempts = mutableListOf<Model>()
        val result = runWithAggregateModels(attemptsFor(history), outputStarted = { false }, label = { it.modelId }) {
            attempts += it
            if (it != c) throw IOException("offline")
            it
        }
        assertEquals(listOf(b, a, c), attempts)
        assertEquals(c, result)
        assertEquals(c, attemptsFor(history + completedReply(result) + UIMessage.user("continue")).first())
    }

    @Test fun `preferred first model is not retried before moving to the second`() {
        val history = listOf(UIMessage.user("hello"), completedReply(a), UIMessage.user("next"))
        assertEquals(listOf(a, b, c), attemptsFor(history))
    }

    @Test fun `unavailable preferred models and incomplete or unrelated replies start at first available model`() {
        val completed = completedReply(b)
        val history = listOf(UIMessage.user("hello"), completed, UIMessage.user("next"))
        val disabled = settings.copy(providers = settings.providers.mapIndexed { index, provider ->
            if (index == 1) provider.copyProvider(enabled = false) else provider
        })
        assertEquals(listOf(a, c), attemptsFor(history, disabled))
        val removed = settings.copy(providers = settings.providers.filterNot { provider -> provider.models.any { it.id == b.id } })
        assertEquals(listOf(a, c), attemptsFor(history, removed))
        for (reply in listOf(
            completed.copy(finishedAt = null),
            completed.copy(aggregateModelId = Uuid.random()),
            completed.copy(modelId = null),
        )) {
            assertEquals(listOf(a, b, c), attemptsFor(listOf(UIMessage.user("hello"), reply, UIMessage.user("next"))))
        }
        assertEquals(listOf(a, b, c), attemptsFor(history + completedReply(c).copy(finishedAt = null)))
        val imageHistory = history + UIMessage.user("look").copy(parts = listOf(UIMessagePart.Image("file:///photo.png")))
        assertEquals(listOf(b), attemptsFor(imageHistory))
    }

    @Test fun `selected conversation branch determines preferred model`() {
        val user = UIMessage.user("task")
        val first = completedReply(b)
        val second = completedReply(c)
        val conversation = me.rerere.rikkahub.data.model.Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(
                me.rerere.rikkahub.data.model.MessageNode.of(user),
                me.rerere.rikkahub.data.model.MessageNode.of(first).copy(messages = listOf(first, second), selectIndex = 0),
            ),
        )
        assertEquals(b, attemptsFor(conversation.currentMessages + UIMessage.user("next")).first())
        val switched = conversation.copy(messageNodes = conversation.messageNodes.dropLast(1) + conversation.messageNodes.last().copy(selectIndex = 1))
        assertEquals(c, attemptsFor(switched.currentMessages + UIMessage.user("next")).first())
    }

    @Test fun `images and tools skip incapable models without modifying input`() {
        val image = UIMessage.user("look").copy(parts = listOf(UIMessagePart.Image("file:///photo.png")))
        assertEquals(listOf(b), aggregateCandidates(aggregate, settings, listOf(image), true).models)
        assertEquals(listOf(a, b), aggregateCandidates(aggregate, settings, emptyList(), true).models)
        assertEquals("file:///photo.png", (image.parts.single() as UIMessagePart.Image).url)
    }

    @Test fun `deleted disabled overwritten and non chat models are skipped`() {
        val disabled = settings.copy(providers = settings.providers.mapIndexed { index, provider ->
            if (index == 0) provider.copyProvider(enabled = false) else provider
        })
        assertEquals(listOf(b, c), aggregateCandidates(aggregate, disabled, emptyList(), false).models)
        val overwritten = a.copy(providerOverwrite = ProviderSetting.OpenAI(enabled = false))
        val unavailable = settings.copy(providers = listOf(
            ProviderSetting.OpenAI(models = listOf(overwritten)),
            ProviderSetting.Claude(models = listOf(c.copy(type = ModelType.IMAGE))),
        ))
        val plan = aggregateCandidates(aggregate, unavailable, emptyList(), false)
        assertTrue(plan.models.isEmpty())
        assertTrue(plan.skipped.any { it.contains("已失效") })
        assertTrue(plan.skipped.any { it.contains("已禁用") })
        assertTrue(plan.skipped.any { it.contains("不是聊天模型") })
    }

    @Test fun `manual next starts at supplied model without wrapping or repeating`() {
        assertEquals(listOf(b, c), aggregateCandidates(aggregate, settings, emptyList(), false, b.id).models)
        assertEquals(listOf(c), aggregateCandidates(aggregate, settings, emptyList(), false, c.id).models)
        assertTrue(runCatching { aggregateCandidates(aggregate, settings, emptyList(), false, Uuid.random()) }.isFailure)
    }

    @Test fun `cancel and local programming errors never switch`() = runBlocking {
        for (failure in listOf(CancellationException("stop"), IllegalStateException("local failure"))) {
            var calls = 0
            val thrown = runCatching {
                runWithAggregateModels(listOf(a, b), outputStarted = { false }, label = { it.modelId }) {
                    calls++
                    throw failure
                }
            }.exceptionOrNull()
            assertSame(failure, thrown)
            assertEquals(1, calls)
        }
    }

    @Test fun `attempt status clears on first content while provider stream is still open`() = runBlocking {
        for (chunk in listOf(
            StreamChunk.TextDelta("response", "answer"),
            StreamChunk.ReasoningDelta("response", "thinking"),
            StreamChunk.ToolCallStart("call", "read"),
        )) {
            val baseline = listOf(UIMessage.user("task"))
            val status = MutableStateFlow<String?>("正在尝试第 1 个模型")
            var started = false
            var updates = 0
            val provider = fakeStream {
                emit(chunk)
                assertTrue(started)
                assertNull(status.value)
                emit(StreamChunk.TextDelta("response", "more"))
                assertNull(status.value)
                emit(StreamChunk.Finish("stop"))
            }
            provider.generateTextWithModelTransport(
                settings.providers.first(), baseline, TextGenerationParams(a), retryPolicy = null,
                onUpdateMessages = { updated ->
                    started = updateAggregateAttemptStatus(updated, baseline, status) || started
                    updates++
                },
            )
            assertTrue(updates >= 2)
        }
    }

    @Test fun `history empty and usage only updates keep attempt status until actual output`() {
        val baseline = listOf(UIMessage.user("task"), UIMessage.assistant("old answer"))
        val status = MutableStateFlow<String?>("正在尝试第 1 个模型")
        val emptyResponse = UIMessage.assistant("")
        for (updated in listOf(baseline, baseline + emptyResponse, baseline + emptyResponse.copy(
            usage = me.rerere.ai.core.TokenUsage(promptTokens = 20, completionTokens = 0),
        ))) {
            assertFalse(updateAggregateAttemptStatus(updated, baseline, status))
            assertEquals("正在尝试第 1 个模型", status.value)
        }
        val updated = baseline + emptyResponse.copy(parts = listOf(UIMessagePart.Text("answer")))
        assertTrue(updateAggregateAttemptStatus(updated, baseline, status))
        assertNull(status.value)
    }

    @Test fun `fallback attempt status clears when second model starts responding`() = runBlocking {
        val baseline = listOf(UIMessage.user("task"))
        val status = MutableStateFlow<String?>(null)
        val attempts = mutableListOf<Model>()
        var started = false
        runWithAggregateModels(listOf(a, b), outputStarted = { started }, label = { it.modelId }) { model ->
            attempts += model
            status.value = "正在尝试 ${model.modelId}"
            if (model == a) {
                assertFalse(updateAggregateAttemptStatus(baseline, baseline, status))
                throw IOException("offline")
            }
            assertEquals("正在尝试 second", status.value)
            fakeStream {
                emit(StreamChunk.ReasoningDelta("response", "thinking"))
                assertTrue(started)
                assertNull(status.value)
                emit(StreamChunk.Finish("stop"))
            }.generateTextWithModelTransport(
                settings.providers[1], baseline, TextGenerationParams(model), retryPolicy = null,
                onUpdateMessages = { updated ->
                    started = updateAggregateAttemptStatus(updated, baseline, status) || started
                },
            )
        }
        assertEquals(listOf(a, b), attempts)
        assertNull(status.value)
    }

    @Test fun `text reasoning or tool output prevents switching after a stream failure`() = runBlocking {
        for (part in listOf(UIMessagePart.Text("partial"), UIMessagePart.Reasoning("thinking"), UIMessagePart.Tool("call", "read", "{}"))) {
            val baseline = listOf(UIMessage.user("task"))
            var received = baseline
            var started = false
            var calls = 0
            val failure = IOException("stream cut")
            assertSame(failure, runCatching {
                runWithAggregateModels(listOf(a, b), outputStarted = { started }, label = { it.modelId }) { model ->
                    calls++
                    val provider = fakeStream {
                        emit(when (part) {
                            is UIMessagePart.Text -> StreamChunk.TextDelta("response", part.text)
                            is UIMessagePart.Reasoning -> StreamChunk.ReasoningDelta("response", part.reasoning)
                            else -> StreamChunk.ToolCallStart("call", "read")
                        })
                        throw failure
                    }
                    provider.generateTextWithModelTransport(
                        settings.providers.first(), baseline, TextGenerationParams(model), retryPolicy = null,
                        onUpdateMessages = { updated ->
                            started = started || updated.hasGeneratedContentSince(baseline)
                            received = markAggregateResponse(updated, baseline, aggregate.id, model.id)
                        },
                    )
                }
            }.exceptionOrNull())
            assertEquals(1, calls)
            assertTrue(received.hasGeneratedContentSince(baseline))
            assertEquals(aggregate.id, received.last().aggregateModelId)
            assertEquals(a.id, received.last().modelId)
        }
    }

    @Test fun `all candidates fail once and final error identifies every candidate and skipped model`() = runBlocking {
        val tried = mutableListOf<Model>()
        val error = runCatching {
            runWithAggregateModels(listOf(a, b, c), listOf("missing：模型已失效"), { false }, { it.modelId }) {
                tried += it
                throw IOException("offline")
            }
        }.exceptionOrNull()!!
        assertEquals(listOf(a, b, c), tried)
        for (name in listOf("first", "second", "third", "missing")) assertTrue(error.message!!.contains(name))
    }

    @Test fun `tool approval and tool continuation stay on issuing model while new user message resets it`() {
        val tool = UIMessagePart.Tool("read", "read", "{}", output = listOf(UIMessagePart.Text("saved result")))
        val history = listOf(UIMessage.user("task"), UIMessage.assistant("").copy(
            modelId = b.id, aggregateModelId = aggregate.id, parts = listOf(tool),
        ))
        assertEquals(b.id, aggregateToolModel(aggregate.id, history))
        assertNull(aggregateToolModel(aggregate.id, history + UIMessage.user("new question")))
        assertNull(aggregateToolModel(Uuid.random(), history))
    }

    @Test fun `foreign reasoning signatures and protocol blocks are not replayed but tool results survive`() {
        val tool = UIMessagePart.Tool("read", "read", "{}", listOf(UIMessagePart.Text("saved result")))
        val history = listOf(UIMessage.assistant("answer").copy(modelId = a.id, parts = listOf(
            UIMessagePart.Reasoning("private thinking", metadata = ClaudeReasoningMetadata("signed").toMetadata()),
            UIMessagePart.Text("answer", metadata = GoogleThoughtMetadata("signed").toMetadata()), tool,
        )))
        val foreign = aggregateRequestMessages(history, b.id).single()
        assertFalse(foreign.parts.any { it is UIMessagePart.Reasoning || it is UIMessagePart.Tool })
        assertTrue(foreign.toText().contains("saved result"))
        assertTrue(foreign.parts.all { it.metadata == null })
        assertSame(history.single(), aggregateRequestMessages(history, a.id).single())
        assertEquals(3, history.single().parts.size)
        assertEquals("signed", history.single().parts.first().metadataAs<ClaudeReasoningMetadata>()?.signature)
    }

    @Test fun `empty updates never change a historical message model identity`() {
        val baseline = listOf(UIMessage.assistant("old answer").copy(modelId = c.id))
        assertSame(baseline, markAggregateResponse(baseline, baseline, aggregate.id, b.id))
    }

    @Test fun `manual next preserves completed tool results and the old partial answer as a branch`() {
        val user = UIMessage.user("task")
        val tool = UIMessage.assistant("").copy(modelId = b.id, aggregateModelId = aggregate.id, parts = listOf(
            UIMessagePart.Tool("read", "read", "{}", listOf(UIMessagePart.Text("saved result"))),
        ))
        val partial = UIMessage.assistant("partial").copy(modelId = b.id, aggregateModelId = aggregate.id, aggregateNextModelId = c.id)
        val conversation = me.rerere.rikkahub.data.model.Conversation(
            assistantId = Uuid.random(),
            messageNodes = listOf(user, tool, partial).map { me.rerere.rikkahub.data.model.MessageNode.of(it) },
        )
        val request = me.rerere.rikkahub.data.model.GenerationMessageSnapshot.capture(conversation, aggregateRetryRange(conversation, partial))
        assertEquals(listOf(user, tool), request.input)
        assertTrue(request.input.last().getTools().all { it.isExecuted })
        val replacement = UIMessage.assistant("new answer").copy(modelId = c.id, aggregateModelId = aggregate.id)
        val saved = request.applyTo(conversation, request.input + replacement)
        assertEquals(tool, saved.currentMessages[1])
        assertEquals(listOf(partial, replacement), saved.messageNodes.last().messages)
        assertEquals(replacement, saved.currentMessages.last())
        val toolOnly = conversation.copy(messageNodes = conversation.messageNodes.take(2))
        val continuation = me.rerere.rikkahub.data.model.GenerationMessageSnapshot.capture(toolOnly, aggregateRetryRange(toolOnly, tool))
        assertEquals(listOf(user, tool), continuation.input)
    }

    @Test fun `invalid provider response can switch while cancellation cannot`() {
        assertTrue(canSwitchAggregateModel(kotlinx.serialization.SerializationException("invalid response")))
        assertTrue(canSwitchAggregateModel(HttpException("invalid model parameters", 400)))
        assertFalse(canSwitchAggregateModel(CancellationException("stop")))
    }

    @Test fun `aggregate switches before output and resumes the same model after output`() = runBlocking {
        val configuration = settings.copy(
            autoRetryEnabled = true, autoRetryResumeEnabled = true,
            autoRetryIntervalSeconds = 1, autoRetryMaxAttempts = 3,
        )
        val prompt = listOf(UIMessage.user("hello"))
        var draft = prompt
        var outputStarted = false
        var callsOnSecondModel = 0
        val attempts = mutableListOf<Model>()
        val requests = mutableListOf<List<UIMessage>>()
        val result = runWithAggregateModels(listOf(a, b, c), outputStarted = { outputStarted }, label = { it.modelId }) { model ->
            val provider = object : Provider<ProviderSetting> {
                override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
                override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
                override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow {
                    attempts += model
                    requests += messages
                    if (model == a) throw IOException("unavailable before output")
                    callsOnSecondModel++
                    if (callsOnSecondModel == 1) {
                        emit(StreamChunk.TextDelta("text", "draft"))
                        throw IOException("interrupted after output")
                    }
                    emit(StreamChunk.TextDelta("text", " continued"))
                    emit(StreamChunk.Finish())
                }
            }
            provider.generateTextWithModelTransport(
                providerSetting = ProviderSetting.OpenAI(), messages = prompt,
                params = TextGenerationParams(model),
                retryPolicy = configuration.toRetryPolicy(),
                resumeOnRetry = configuration.autoRetryResumeEnabled,
                retryAllowed = { outputStarted },
                onUpdateMessages = {
                    draft = it
                    outputStarted = outputStarted || it.hasGeneratedContentSince(prompt)
                },
            )
        }
        assertEquals(listOf(a, b, b), attempts)
        assertEquals("draft continued", result.last().toText())
        assertEquals(result, draft)
        assertTrue(requests.last().any { it.toText() == "draft" })
    }

    private fun fakeStream(block: suspend kotlinx.coroutines.flow.FlowCollector<StreamChunk>.() -> Unit) = object : Provider<ProviderSetting> {
        override suspend fun listModels(providerSetting: ProviderSetting) = emptyList<Model>()
        override suspend fun generateText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult = error("stream only")
        override suspend fun streamText(providerSetting: ProviderSetting, messages: List<UIMessage>, params: TextGenerationParams): Flow<StreamChunk> = flow(block)
    }
}
