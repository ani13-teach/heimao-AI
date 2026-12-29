package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import kotlin.uuid.Uuid

fun Model.isProviderArchived(providers: List<ProviderSetting>): Boolean =
    findProvider(providers, checkOverwrite = false)?.archived == true

fun Model.findProviderForRequest(providers: List<ProviderSetting>): ProviderSetting? {
    val owner = findProvider(providers, checkOverwrite = false) ?: return null
    check(!owner.archived) {
        "供应商“${owner.name}”已归档，请取消归档或选择其他模型"
    }
    return findProvider(providers)
}

internal fun Settings.setProviderArchived(id: Uuid, archived: Boolean): Settings = copy(
    providers = providers.map { provider ->
        if (provider.id == id) provider.copyProvider(archived = archived) else provider
    },
)

internal fun Settings.providerArchiveReferences(provider: ProviderSetting): List<String> {
    val ids = provider.models.map { it.id }.toSet()
    return buildList {
        if (listOf(chatModelId, fastModelId, titleModelId, translateModeId, suggestionModelId,
                ocrModelId, compressModelId, imageGenerationModelId).any { it in ids }) add("默认模型")
        if (assistants.any { it.chatModelId in ids }) add("助手默认模型")
        if (aggregateModels.any { aggregate -> aggregate.modelIds.any { it in ids } }) add("聚合模型")
        if ((fastFallbackModelIds + titleFallbackModelIds + translateFallbackModelIds +
                suggestionFallbackModelIds + ocrFallbackModelIds + compressFallbackModelIds +
                chatFallbackModelIds.values.flatten()).any { it in ids }) add("备用模型")
    }
}
