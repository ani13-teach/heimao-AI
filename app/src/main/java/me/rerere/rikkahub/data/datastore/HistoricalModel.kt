package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import kotlin.uuid.Uuid

/** 历史显示信息；不保留接口、凭据或可用于请求的供应商配置。 */
@Serializable
data class HistoricalModel(
    val id: Uuid,
    val modelId: String,
    val displayName: String,
    val providerName: String,
    val type: ModelType = ModelType.CHAT,
) {
    fun asModel(): Model = Model(
        id = id,
        modelId = modelId,
        displayName = displayName,
        type = type,
    )
}

internal fun Settings.preservingModelHistoryFrom(previous: Settings): Settings {
    val remainingIds = providers.flatMap { it.models }.map { it.id }.toSet() +
        aggregateModels.map { it.id }
    val removed = previous.chatModelProviders().flatMap { provider ->
        provider.models.filterNot { it.id in remainingIds }.map { model ->
            HistoricalModel(
                id = model.id,
                modelId = model.modelId,
                displayName = model.displayName,
                providerName = provider.name,
                type = model.type,
            )
        }
    }
    return copy(modelHistory = (previous.modelHistory + modelHistory + removed)
        .associateBy { it.id }.values.toList())
}

fun Settings.modelsForHistoryById(): Map<Uuid, Model> =
    modelHistory.associate { it.id to it.asModel() } +
        chatModelProviders().flatMap { it.models }.associateBy { it.id }

fun Settings.findModelForHistory(id: Uuid?): Model? =
    findModelById(id) ?: modelHistory.firstOrNull { it.id == id }?.asModel()

fun Settings.modelLabelForHistory(model: Model): String {
    val providerName = findModelProviderNameForHistory(model.id)?.takeIf { it.isNotBlank() }
    return if (providerName != null) "${model.displayName}（$providerName）" else model.displayName
}

fun Settings.findModelProviderNameForHistory(id: Uuid?): String? =
    providers.firstOrNull { provider -> provider.models.any { it.id == id } }?.name
        ?: if (aggregateModel(id) != null) "聚合模型"
        else modelHistory.firstOrNull { it.id == id }?.providerName
