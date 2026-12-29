package me.rerere.rikkahub.data.ai

import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import me.rerere.ai.provider.GenerationAttemptBudget
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.isRetryableFailure
import me.rerere.ai.provider.hasGeneratedContentSince
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.sessionApiKey
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.datastore.findProvider
import kotlin.uuid.Uuid

internal fun chatRouteCompatible(primary: Model, candidate: Model, providers: List<ProviderSetting>): Boolean {
    val first = primary.findProvider(providers) ?: return false
    val next = candidate.findProvider(providers) ?: return false
    val owner = candidate.findProvider(providers, checkOverwrite = false) ?: return false
    val sameApi = when (first) {
        is ProviderSetting.OpenAI -> next is ProviderSetting.OpenAI && first.useResponseApi == next.useResponseApi
        is ProviderSetting.Claude -> next is ProviderSetting.Claude
        is ProviderSetting.Google -> next is ProviderSetting.Google
    }
    val primaryOwner = primary.findProvider(providers, checkOverwrite = false) ?: return false
    return owner.isAvailable && next.enabled && owner.id != primaryOwner.id && sameApi && candidate.type == ModelType.CHAT &&
        primary.modelId == candidate.modelId && primary.abilities.toSet() == candidate.abilities.toSet() &&
        primary.inputModalities.toSet() == candidate.inputModalities.toSet() &&
        primary.outputModalities.toSet() == candidate.outputModalities.toSet() &&
        primary.tools == candidate.tools && primary.customBodies == candidate.customBodies
}

internal fun Settings.chatRouteCandidates(primary: Model): List<Model> {
    if (!chatFailoverEnabled || chatFallbackModelIds[primary.id].isNullOrEmpty()) return listOf(primary)
    val primaryEnabled = primary.findProvider(providers, checkOverwrite = false)?.isAvailable == true &&
        primary.findProvider(providers)?.enabled == true
    val available = providers.filter { it.isAvailable }.flatMap { it.models }.associateBy { it.id }
    return listOfNotNull(primary.takeIf { primaryEnabled }) + chatFallbackModelIds[primary.id].orEmpty().asSequence()
        .distinct().filter { it != primary.id }.mapNotNull { available[it] }
        .filter { chatRouteCompatible(primary, it, providers) }.take(MAX_MODEL_FALLBACKS).toList()
}

internal fun preferredChatRoute(primary: Model, candidates: List<Model>, history: List<UIMessage>): Model {
    val previous = history.lastOrNull { it.role == me.rerere.ai.core.MessageRole.ASSISTANT }
        ?.takeIf { it.chatRoutePrimaryModelId == primary.id && it.finishedAt != null }
    return candidates.firstOrNull { it.id == previous?.modelId }
        ?: candidates.firstOrNull { it.id == primary.id } ?: candidates.firstOrNull() ?: primary
}

internal fun markChatRouteResponse(
    updated: List<UIMessage>, baseline: List<UIMessage>, primary: Model, actual: Model,
): List<UIMessage> = if (updated.hasGeneratedContentSince(baseline) &&
    updated.lastOrNull()?.role == me.rerere.ai.core.MessageRole.ASSISTANT) {
    updated.dropLast(1) + updated.last().copy(modelId = actual.id, chatRoutePrimaryModelId = primary.id)
} else updated

/** Local identity shared by log grouping and API key selection. */
internal fun conversationSessionId(assistantId: String, conversationId: String): String {
    val identity = "heimao:prompt-cache:v1:" +
        "${assistantId.length}:$assistantId${conversationId.length}:$conversationId"
    val digest = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
    return "hm-" + digest.take(16).joinToString("") { "%02x".format(it.toInt() and 0xff) }
}

/** The key is fixed only while chat failover is enabled; raw keys never enter route state. */
internal fun ProviderSetting.forChatSession(session: String): ProviderSetting = when (this) {
    is ProviderSetting.OpenAI -> copy(apiKey = sessionApiKey(apiKey, session))
    is ProviderSetting.Claude -> copy(apiKey = sessionApiKey(apiKey, session))
    is ProviderSetting.Google -> copy(apiKey = sessionApiKey(apiKey, session))
}

internal class ChatRouteCooldowns(
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val cooldownMillis: Long = 60_000L,
) {
    private val failedUntil = object : LinkedHashMap<Uuid, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uuid, Long>): Boolean = size > 128
    }

    @Synchronized fun available(model: Model): Boolean = (failedUntil[model.id] ?: Long.MIN_VALUE) <= clockMillis()
    @Synchronized fun failed(model: Model) { failedUntil[model.id] = clockMillis() + cooldownMillis }
    @Synchronized fun succeeded(model: Model) { failedUntil.remove(model.id) }

    fun ordered(candidates: List<Model>, preferred: Model): List<Model> {
        val start = candidates.indexOfFirst { it.id == preferred.id }.coerceAtLeast(0)
        return (candidates.drop(start) + candidates.take(start)).filter(::available)
    }
}

internal fun canSwitchChatRoute(error: Throwable): Boolean =
    error !is CancellationException && (isRetryableFailure(error) ||
        error is HttpException && error.status in setOf(401, 403, 404))

/** Each candidate is visited once; provider retries consume the same shared budget. */
internal suspend fun <R> runWithChatRoutes(
    candidates: List<Model>,
    budget: GenerationAttemptBudget,
    cooldowns: ChatRouteCooldowns,
    outputStarted: () -> Boolean,
    attempt: suspend (Model) -> R,
): R {
    check(candidates.isNotEmpty()) { "聊天线路暂不可用，请稍后重试或调整备用线路" }
    var lastError: Throwable? = null
    for (candidate in candidates) {
        if (!budget.canAttemptAfter()) break
        try {
            val result = attempt(candidate)
            cooldowns.succeeded(candidate)
            return result
        } catch (error: Throwable) {
            if (error is CancellationException) throw error
            if (!canSwitchChatRoute(error)) throw error
            cooldowns.failed(candidate)
            if (outputStarted()) throw error
            lastError = error
        }
    }
    throw lastError ?: IOException("聊天请求已达到尝试次数或等待时间上限")
}
