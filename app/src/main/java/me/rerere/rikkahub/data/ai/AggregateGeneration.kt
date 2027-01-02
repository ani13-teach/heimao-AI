package me.rerere.rikkahub.data.ai

import java.io.IOException
import kotlinx.serialization.SerializationException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.GenerationIdleTimeoutException
import me.rerere.ai.provider.hasGeneratedContentSince
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkahub.data.datastore.AggregateModel
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.datastore.isProviderArchived
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

internal data class AggregateCandidates(val models: List<Model>, val skipped: List<String>)

internal fun aggregateCandidates(
    aggregate: AggregateModel,
    settings: Settings,
    messages: List<UIMessage>,
    needsTools: Boolean,
    startModelId: Uuid? = null,
): AggregateCandidates {
    val ids = aggregate.modelIds.distinct()
    val start = startModelId?.let { ids.indexOf(it).also { index ->
        require(index >= 0) { "备用模型已从聚合模型中移除，请重新选择模型" }
    } } ?: 0
    val needsImages = messages.any { message -> message.parts.any { it is UIMessagePart.Image } }
    val skipped = mutableListOf<String>()
    val models = ids.drop(start).mapNotNull { id ->
        val model = settings.providers.findModelById(id)
        val owner = model?.findProvider(settings.providers, checkOverwrite = false)
        val reason = when {
            model == null -> "模型已失效"
            model.type != ModelType.CHAT -> "不是聊天模型"
            model.isProviderArchived(settings.providers) -> "供应商已归档"
            owner?.enabled != true || model.findProvider(settings.providers)?.enabled != true -> "供应商已禁用"
            needsImages && Modality.IMAGE !in model.inputModalities -> "不支持图片"
            needsTools && ModelAbility.TOOL !in model.abilities -> "不支持工具"
            else -> null
        }
        if (reason == null) model else {
            skipped += "${owner?.name ?: "未知供应商"} / ${model?.modelId ?: id}：$reason"
            null
        }
    }
    return AggregateCandidates(models, skipped)
}

/** Prefer the latest completed reply on the selected branch, then restart the configured order on failure. */
internal fun aggregateAttemptModels(aggregateId: Uuid, candidates: List<Model>, messages: List<UIMessage>): List<Model> {
    val previous = messages.lastOrNull { it.role == MessageRole.ASSISTANT }
        ?.takeIf { it.aggregateModelId == aggregateId && it.finishedAt != null }
    val preferred = candidates.firstOrNull { it.id == previous?.modelId }
    return if (preferred == null || preferred.id == candidates.firstOrNull()?.id) candidates else listOf(preferred) + candidates
}

/** Continue pending/executed tool steps with the model that issued them. */
internal fun aggregateToolModel(aggregateId: Uuid, messages: List<UIMessage>): Uuid? {
    val turn = messages.drop(messages.indexOfLast { it.role == MessageRole.USER } + 1)
    return turn.lastOrNull { it.role == MessageRole.ASSISTANT && it.aggregateModelId == aggregateId && it.getTools().isNotEmpty() }?.modelId
}

internal fun aggregateRetryRange(conversation: Conversation, message: UIMessage): IntRange {
    val index = conversation.messageNodes.indexOfFirst { node -> node.messages.any { it.id == message.id } }
    check(index >= 0) { "需要重新回答的消息已不存在" }
    return 0..(if (message.getTools().any { it.isExecuted }) index else index - 1)
}

internal fun updateAggregateAttemptStatus(
    updated: List<UIMessage>,
    baseline: List<UIMessage>,
    processingStatus: MutableStateFlow<String?>,
): Boolean {
    val started = updated.hasGeneratedContentSince(baseline)
    if (started) processingStatus.value = null
    return started
}

internal fun markAggregateResponse(
    updated: List<UIMessage>, baseline: List<UIMessage>, aggregateId: Uuid, modelId: Uuid,
): List<UIMessage> = if (updated.hasGeneratedContentSince(baseline) && updated.lastOrNull()?.role == MessageRole.ASSISTANT) {
    updated.dropLast(1) + updated.last().copy(modelId = modelId, aggregateModelId = aggregateId, aggregateNextModelId = null)
} else updated

internal fun aggregateRequestMessages(messages: List<UIMessage>, modelId: Uuid): List<UIMessage> = messages.map { message ->
    if (message.role != MessageRole.ASSISTANT || message.modelId == null || message.modelId == modelId) message else {
        message.copy(parts = message.parts.flatMap { part ->
            when (part) {
                is UIMessagePart.Reasoning -> emptyList()
                is UIMessagePart.Tool -> listOf(UIMessagePart.Text("${part.toolName}(${part.input})")) + part.output
                is UIMessagePart.ServerTool -> listOf(UIMessagePart.Text("${part.toolName}: ${part.output ?: part.input}"))
                is UIMessagePart.Text -> listOf(part.copy(metadata = null))
                is UIMessagePart.Image -> listOf(part.copy(metadata = null))
                else -> listOf(part)
            }
        })
    }
}

internal fun aggregateTimeoutCandidates(current: Model, configured: List<Model>): List<Model> =
    listOf(current) + configured.dropWhile { it.id != current.id }.drop(1)

internal fun retainAggregatePartialResponse(
    originals: List<UIMessage>, partial: List<UIMessage>?,
): List<UIMessage> {
    val response = partial?.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT } ?: return originals
    val index = originals.indexOfLast { it.id == response.id }
    return if (index < 0) originals + response else originals.toMutableList().apply { set(index, response) }
}

internal fun canSwitchAggregateModel(error: Throwable): Boolean =
    canSwitchChatRoute(error) || error is SerializationException ||
        error is HttpException && error.status in setOf(400, 413, 422)

internal suspend fun <R> runWithAggregateModels(
    candidates: List<Model>,
    skipped: List<String> = emptyList(),
    outputStarted: () -> Boolean,
    label: (Model) -> String,
    resumeAfterTimeout: Boolean = false,
    attempt: suspend (Model) -> R,
): R {
    val failures = skipped.toMutableList()
    var lastFailure: Throwable? = null
    var continuing = false
    val timedOutModels = mutableSetOf<Uuid>()
    for (candidate in candidates) {
        if (candidate.id in timedOutModels) continue
        try {
            return attempt(candidate)
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (resumeAfterTimeout && error is GenerationIdleTimeoutException) {
                continuing = true
                timedOutModels += candidate.id
            }
            if ((outputStarted() && !continuing) || !canSwitchAggregateModel(error)) throw error
            failures += "${label(candidate)}：${error.message.orEmpty().take(300)}"
            lastFailure = error
        }
    }
    throw IOException("聚合模型暂不可用\n" + failures.joinToString("\n"), lastFailure)
}
