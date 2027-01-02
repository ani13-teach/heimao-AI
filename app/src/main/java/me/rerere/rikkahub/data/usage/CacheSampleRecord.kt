package me.rerere.rikkahub.data.usage

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import me.rerere.ai.provider.CacheSample
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting

@Entity(
    tableName = "cache_request",
    indices = [Index("startedAt"), Index(value = ["requestId"], unique = true),
        Index(value = ["providerId", "modelId", "apiModelId", "api", "configurationId", "reason", "startedAt"])],
)
data class CacheSampleRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val requestId: String,
    val configurationId: String,
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val modelName: String,
    val apiModelId: String,
    val api: String,
    val startedAt: Long,
    val completedAt: Long,
    val kind: String,
    val candidate: Boolean,
    val confidence: String,
    val reason: String,
    val intervalMillis: Long?,
    val inputTokens: Long?,
    val cacheTokens: Long?,
    val attempt: Int,
    val reusableInputTokens: Long? = null,
)

fun CacheSample.toRecord(provider: ProviderSetting, model: Model) = CacheSampleRecord(
    requestId = requestId, configurationId = configurationId,
    providerId = provider.id.toString(), providerName = provider.name,
    modelId = model.id.toString(), modelName = model.displayName.ifBlank { model.modelId }, apiModelId = requestedModelId ?: model.modelId,
    api = api.name, startedAt = startedAt, completedAt = completedAt,
    kind = kind.name, candidate = candidate, confidence = confidence.name, reason = reason.name,
    intervalMillis = intervalMillis, inputTokens = inputTokens, cacheTokens = cacheTokens, attempt = attempt,
    reusableInputTokens = reusableInputTokens,
)

data class CacheSampleGroup(
    val providerId: String,
    val providerName: String,
    val modelId: String,
    val modelName: String,
    val apiModelId: String,
    val api: String,
    val configurationId: String,
)
