package me.rerere.rikkahub.data.usage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

private const val CANDIDATES = """
    FROM cache_request
    WHERE candidate = 1 AND startedAt >= :start AND startedAt < :end
        AND (:providerId IS NULL OR providerId = :providerId)
        AND (:modelKey IS NULL OR providerId || ':' || modelId = :modelKey)
"""

@Dao
abstract class CacheSampleDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insert(records: List<CacheSampleRecord>)

    @Query("""
        SELECT providerId, modelId, apiModelId, SUM(cacheTokens) AS cacheReadTokens,
            SUM(reusableInputTokens) AS reusableInputTokens, COUNT(*) AS samples
        FROM cache_request
        WHERE startedAt >= :start AND startedAt < :end
            AND candidate = 1 AND confidence = 'A' AND reason = 'ELIGIBLE'
            AND inputTokens > 0 AND reusableInputTokens > 0
            AND reusableInputTokens <= inputTokens
            AND cacheTokens >= 0 AND cacheTokens <= inputTokens
        GROUP BY providerId, modelId, apiModelId
    """)
    abstract fun observeReuseGroups(start: Long, end: Long): Flow<List<CacheReuseGroup>>

    @Query("SELECT COUNT(*) " + CANDIDATES)
    abstract fun observeChanges(start: Long, end: Long, providerId: String?, modelKey: String?): Flow<Long>

    @Query("""
        SELECT providerId, MAX(providerName) AS providerName, modelId, MAX(modelName) AS modelName,
            apiModelId, api, configurationId
        """ + CANDIDATES + """
            AND (:kind IS NULL OR kind = :kind)
        GROUP BY providerId, modelId, apiModelId, api, configurationId
        ORDER BY MAX(startedAt) DESC, providerId, modelId, apiModelId, api, configurationId
    """)
    abstract suspend fun groups(
        start: Long, end: Long, providerId: String?, modelKey: String?, kind: String?,
    ): List<CacheSampleGroup>

    @Query("""
        SELECT * FROM cache_request
        WHERE providerId = :providerId AND modelId = :modelId AND apiModelId = :apiModelId
            AND api = :api AND configurationId = :configurationId
            AND candidate = 1
            AND startedAt >= :start AND startedAt < :end AND (:kind IS NULL OR kind = :kind)
        ORDER BY startedAt DESC, id DESC LIMIT 100
    """)
    abstract suspend fun recent(
        providerId: String, modelId: String, apiModelId: String, api: String, configurationId: String,
        start: Long, end: Long, kind: String?,
    ): List<CacheSampleRecord>

    @Transaction
    open suspend fun loadSummary(
        start: Long, end: Long, providerId: String?, modelKey: String?,
    ): CacheRateMetrics = cacheSummaryMetrics(groups(start, end, providerId, modelKey, "CHAT").map { group ->
        recent(group.providerId, group.modelId, group.apiModelId, group.api, group.configurationId, start, end, "CHAT")
    })

    @Transaction
    open suspend fun load(
        start: Long, end: Long, providerId: String?, modelKey: String?, kind: String?, strict: Boolean,
    ): List<CachePerformance> = groups(start, end, providerId, modelKey, kind).map { group ->
        cachePerformance(group, recent(group.providerId, group.modelId, group.apiModelId, group.api,
            group.configurationId, start, end, kind), strict)
    }
}
