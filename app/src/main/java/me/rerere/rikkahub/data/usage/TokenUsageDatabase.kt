package me.rerere.rikkahub.data.usage

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Dao
interface TokenUsageDao {
    @Insert
    suspend fun insert(record: TokenUsageRecord)

    @Query("""
        SELECT providerId, MAX(providerName) AS providerName, modelId,
            MAX(modelName) AS modelName, apiModelId,
            COUNT(*) AS requests,
            SUM(CASE WHEN usageReported THEN 1 ELSE 0 END) AS usageReports,
            SUM(CASE WHEN cacheReadReported THEN 1 ELSE 0 END) AS cacheReports,
            SUM(inputTokens) AS inputTokens, SUM(outputTokens) AS outputTokens,
            SUM(cacheTokens) AS cacheTokens, SUM(totalTokens) AS totalTokens,
            SUM(CASE WHEN cacheReadReported THEN inputTokens ELSE 0 END) AS cacheInputTokens,
            SUM(CASE WHEN cacheReadReported THEN cacheTokens ELSE 0 END) AS reportedCacheTokens,
            COALESCE(SUM(firstTokenMs), 0) AS firstTokenTotalMs,
            COUNT(firstTokenMs) AS firstTokenSamples
        FROM token_usage
        WHERE startedAt >= :startInclusive AND startedAt < :endExclusive
        GROUP BY providerId, modelId, apiModelId
        ORDER BY totalTokens DESC, providerId, modelId, apiModelId
    """)
    fun observeGroups(startInclusive: Long, endExclusive: Long): Flow<List<UsageGroup>>
}

@Database(entities = [TokenUsageRecord::class], version = 1, exportSchema = true)
abstract class TokenUsageDatabase : RoomDatabase() {
    abstract fun usageDao(): TokenUsageDao
}
