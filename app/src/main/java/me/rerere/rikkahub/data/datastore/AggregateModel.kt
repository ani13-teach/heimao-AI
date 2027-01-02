package me.rerere.rikkahub.data.datastore

import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.ModelType
import kotlin.uuid.Uuid

const val DEFAULT_AGGREGATE_MODEL_TIMEOUT_SECONDS = 300

val Settings.aggregateModelTimeoutMillis: Long
    get() = aggregateModelTimeoutSeconds.coerceAtLeast(1).toLong() * 1_000L

@Serializable
data class AggregateModel(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val modelIds: List<Uuid> = emptyList(),
)

fun AggregateModel.validationError(settings: Settings): String? = when {
    name.isBlank() -> "请输入名称"
    modelIds.size < 2 -> "请至少添加两个模型"
    modelIds.distinct().size != modelIds.size -> "不能重复添加同一个模型"
    modelIds.any { id -> settings.providers.findModelById(id)?.type != ModelType.CHAT } ->
        "请替换或删除已失效的模型"
    else -> null
}

fun AggregateModel.asModel(settings: Settings): Model {
    val models = modelIds.mapNotNull { settings.providers.findModelById(it) }
    return Model(
        id = id,
        modelId = "aggregate:$id",
        displayName = name,
        abilities = models.flatMap { it.abilities }.distinct(),
        inputModalities = models.flatMap { it.inputModalities }.distinct(),
        outputModalities = models.flatMap { it.outputModalities }.distinct(),
    )
}

val AGGREGATE_PROVIDER_ID: Uuid = Uuid.parse("cbd6a2c6-390d-4612-a46f-2ed2f10f7819")

fun Settings.chatModelProviders(): List<ProviderSetting> = if (aggregateModels.isEmpty()) providers else {
    listOf(ProviderSetting.OpenAI(
        id = AGGREGATE_PROVIDER_ID,
        name = "聚合模型",
        models = aggregateModels.map { it.asModel(this) },
    )) + providers
}

fun Settings.aggregateModel(id: Uuid?): AggregateModel? = aggregateModels.firstOrNull { it.id == id }
