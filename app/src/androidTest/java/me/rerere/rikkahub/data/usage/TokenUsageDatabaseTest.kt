package me.rerere.rikkahub.data.usage

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TokenUsageDatabaseTest {
    @Test
    fun providerRankingChangesWithTheQueriedPeriod() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            val dao = database.usageDao()
            val record = TokenUsageRecord(
                startedAt = 100, providerId = "a", providerName = "A", modelId = "m1", modelName = "Model",
                apiModelId = "api", inputTokens = 1000, outputTokens = 0, cacheTokens = 0, totalTokens = 1000,
                usageReported = true, cacheReadReported = false, firstTokenMs = null,
            )
            dao.insert(record)
            dao.insert(record.copy(startedAt = 200, inputTokens = 10, totalTokens = 10))
            dao.insert(record.copy(startedAt = 250, providerId = "b", providerName = "B", inputTokens = 100, totalTokens = 100))
            dao.insert(record.copy(startedAt = 260, modelId = "m2", inputTokens = 20, totalTokens = 20))
            val configured = listOf(UsageOption("a", "A"), UsageOption("b", "B"), UsageOption("unused", "Unused"))
            val all = dao.observeGroups(Long.MIN_VALUE, Long.MAX_VALUE).first()
            val recent = dao.observeGroups(200, 300).first()
            assertEquals(listOf("a", "b", "unused"), usageProviderOptions(configured, all).map { it.id })
            assertEquals(listOf("b", "a", "unused"), usageProviderOptions(configured, recent).map { it.id })
            assertEquals(listOf(100L, 30L, 0L), usageProviderOptions(configured, recent).map { it.tokens })
            assertEquals(listOf("b", "a"), usageRows(recent, UsageGrouping.PROVIDER).map { it.key })
        } finally { database.close() }
    }

    @Test
    fun aggregatesWithHalfOpenDatesUnknownSamplesAndProviderIsolation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            val dao = database.usageDao()
            val record = TokenUsageRecord(
                startedAt = 100, providerId = "p", providerName = "Provider", modelId = "m",
                modelName = "Model", apiModelId = "api", inputTokens = 100, outputTokens = 10,
                cacheTokens = 60, totalTokens = 110, usageReported = true,
                cacheReadReported = true, firstTokenMs = 500,
            )
            dao.insert(record.copy(startedAt = 99))
            dao.insert(record)
            dao.insert(record.copy(startedAt = 150, cacheTokens = 0, firstTokenMs = 1500))
            dao.insert(record.copy(startedAt = 160, inputTokens = 10000, totalTokens = 10010,
                cacheReadReported = false, cacheTokens = 0, firstTokenMs = null))
            dao.insert(record.copy(startedAt = 170, inputTokens = 0, outputTokens = 0, totalTokens = 0,
                cacheTokens = 0, usageReported = false, cacheReadReported = false, firstTokenMs = null))
            dao.insert(record.copy(startedAt = 180, providerId = "other"))
            dao.insert(record.copy(startedAt = 200))
            val groups = dao.observeGroups(100, 200).first()
            assertEquals(2, groups.size)
            val totals = groups.first { it.providerId == "p" }.totals
            assertEquals(4L, totals.requests)
            assertEquals(3L, totals.usageReports)
            assertEquals(2L, totals.cacheReports)
            assertEquals(10200L, totals.inputTokens)
            assertEquals(30L, totals.outputTokens)
            assertEquals(10230L, totals.totalTokens)
            assertEquals(60.0 / 10200, totals.cacheHitRate!!, 0.00001)
            assertEquals(1000.0, totals.averageFirstTokenMs!!, 0.00001)
            assertTrue(dao.observeGroups(201, 300).first().isEmpty())
        } finally { database.close() }
    }
}
