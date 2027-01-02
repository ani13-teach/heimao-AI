package me.rerere.rikkahub.data.usage

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CacheSampleDatabaseTest {
    @get:Rule val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), TokenUsageDatabase::class.java,
        emptyList(), FrameworkSQLiteOpenHelperFactory(),
    )
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun record(index: Int) = CacheSampleRecord(
        requestId = "r" + index, configurationId = "config", providerId = "p", providerName = "Provider",
        modelId = "m", modelName = "Model", apiModelId = "api", api = "CHAT_COMPLETIONS",
        startedAt = index.toLong(), completedAt = index + 1L, kind = "CHAT", candidate = true,
        confidence = "A", reason = "ELIGIBLE", intervalMillis = 100,
        inputTokens = 100, cacheTokens = if (index % 2 == 0) 90 else 0, attempt = 1,
    )

    @Test
    fun upgradePreservesVersionOneUsageAndAddsAnEmptyIndependentSampleTable() {
        val name = "cache-sample-migration"
        helper.createDatabase(name, 1).apply {
            execSQL("""INSERT INTO token_usage (startedAt,providerId,providerName,modelId,modelName,apiModelId,
                inputTokens,outputTokens,cacheTokens,totalTokens,usageReported,cacheReadReported,firstTokenMs)
                VALUES (100,'p','Provider','m','Model','api',100,10,60,110,1,1,NULL)""")
            close()
        }
        helper.runMigrationsAndValidate(name, 3, true).use { db ->
            db.query("SELECT totalTokens,cacheTokens FROM token_usage").use {
                assertTrue(it.moveToFirst())
                assertEquals(110L, it.getLong(0))
                assertEquals(60L, it.getLong(1))
                assertFalse(it.moveToNext())
            }
            db.query("SELECT COUNT(*) FROM cache_request").use {
                assertTrue(it.moveToFirst()); assertEquals(0L, it.getLong(0))
            }
        }
    }

    @Test
    fun upgradePreservesVersionTwoSamplesWithoutInventingReusableInput() {
        val name = "cache-reuse-migration"
        helper.createDatabase(name, 2).apply {
            execSQL("""INSERT INTO cache_request (requestId,configurationId,providerId,providerName,modelId,modelName,
                apiModelId,api,startedAt,completedAt,kind,candidate,confidence,reason,intervalMillis,inputTokens,cacheTokens,attempt)
                VALUES ('old','config','p','Provider','m','Model','api','CHAT_COMPLETIONS',1,2,'CHAT',1,'A','ELIGIBLE',100,15000,9000,1)""")
            close()
        }
        helper.runMigrationsAndValidate(name, 3, true).use { db ->
            db.query("SELECT inputTokens,cacheTokens,reusableInputTokens FROM cache_request WHERE requestId = 'old'").use {
                assertTrue(it.moveToFirst())
                assertEquals(15000L, it.getLong(0))
                assertEquals(9000L, it.getLong(1))
                assertTrue(it.isNull(2))
                assertFalse(it.moveToNext())
            }
        }
    }

    @Test
    fun reuseEfficiencyUsesTheSameDateProviderModelAndRecentCandidateWindow() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            val dao = db.cacheSampleDao()
            dao.insert(listOf(
                record(1).copy(inputTokens = 15000, cacheTokens = 9000, reusableInputTokens = 10000),
                record(2).copy(providerId = "other", inputTokens = 2000, cacheTokens = 0, reusableInputTokens = 1000),
                record(3).copy(modelId = "other", inputTokens = 2000, cacheTokens = 1000, reusableInputTokens = 1000),
                record(4).copy(kind = "TOOL", reusableInputTokens = 100),
                record(5).copy(confidence = "B", reusableInputTokens = 100),
            ))
            val filtered = dao.loadSummary(0, 10, "p", "p:m")
            assertEquals(0.9, filtered.reuseEfficiency!!, 0.000001)
            assertEquals(1, filtered.reuseSamples)
            assertEquals(9000.0 / 11000, dao.loadSummary(0, 3, null, null).reuseEfficiency!!, 0.000001)
            assertEquals(1.0, dao.loadSummary(3, 4, "p", null).reuseEfficiency!!, 0.0)
            dao.insert((10..109).map { record(it).copy(reusableInputTokens = null) })
            val recent = dao.loadSummary(0, 200, "p", "p:m")
            assertNull(recent.reuseEfficiency)
            assertEquals(0, recent.reuseSamples)
            assertEquals(100, recent.samples)
        } finally { db.close() }
    }

    @Test
    fun fullHistoryReuseIncludesOlderConfirmedSamplesAndExcludesUnknownOrInvalidPairs() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            val dao = db.cacheSampleDao()
            dao.insert(listOf(
                record(1).copy(inputTokens = 6000, cacheTokens = 4800, reusableInputTokens = 5000),
                record(2).copy(inputTokens = 2000, cacheTokens = 0, reusableInputTokens = 1000),
                record(3).copy(inputTokens = 7000, cacheTokens = 5500, reusableInputTokens = 5000, kind = "TOOL"),
                record(4).copy(inputTokens = 3000, cacheTokens = 1000, reusableInputTokens = 2000, kind = "INTERNAL"),
            ))
            val unknown = (10..119).map { record(it) }
            val invalid = listOf(
                record(200).copy(reusableInputTokens = 0),
                record(201).copy(reusableInputTokens = 101),
                record(202).copy(cacheTokens = -1, reusableInputTokens = 100),
                record(203).copy(cacheTokens = 101, reusableInputTokens = 100),
                record(204).copy(cacheTokens = null, reusableInputTokens = 100),
                record(205).copy(inputTokens = null, reusableInputTokens = 100),
                record(206).copy(reason = "PREFIX_CHANGED", reusableInputTokens = 100),
                record(207).copy(confidence = "B", reusableInputTokens = 100),
                record(208).copy(candidate = false, reusableInputTokens = 100),
                record(209).copy(reason = "FAILED", reusableInputTokens = 100),
                record(210).copy(reason = "CANCELLED", reusableInputTokens = 100),
                record(211).copy(inputTokens = 0, reusableInputTokens = 100),
            )
            dao.insert(unknown + invalid + listOf(
                record(300).copy(providerId = "other", cacheTokens = 80, reusableInputTokens = 100),
                record(301).copy(modelId = "other", cacheTokens = 50, reusableInputTokens = 100),
                record(302).copy(apiModelId = "other", cacheTokens = 30, reusableInputTokens = 100),
            ))
            val all = dao.observeReuseGroups(0, 1000).first()
            val main = all.single { it.providerId == "p" && it.modelId == "m" && it.apiModelId == "api" }
            assertEquals(CacheReuseTotals(11300, 13000, 4), main.totals)
            assertEquals(4, all.size)
            assertEquals(3, filterCacheReuseGroups(all, UsageFilter(providerId = "p")).size)
            val model = filterCacheReuseGroups(all, UsageFilter(modelKey = "p:m"))
            assertEquals(2, model.size)
            assertEquals(11330.0 / 13100, cacheReuseRows(model, UsageGrouping.PROVIDER).getValue("p").efficiency!!, 0.000001)
            assertEquals(CacheReuseTotals(0, 1000, 1), dao.observeReuseGroups(2, 3).first().single().totals)
            assertTrue(dao.observeReuseGroups(10, 120).first().isEmpty())
        } finally { db.close() }
    }

    @Test
    fun fixesTheCandidateWindowBeforeApplyingConfidenceAndValidity() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            val dao = db.cacheSampleDao()
            dao.insert((1..150).map(::record) +
                (1001..1025).map { record(it).copy(reason = "CACHE_MISSING", cacheTokens = null) } +
                (2001..2020).map { record(it).copy(confidence = "B") } +
                (3001..3005).map { record(it).copy(confidence = "C", reason = "BASELINE") } +
                (4001..4010).map { record(it).copy(kind = "TOOL") })
            dao.insert(listOf(record(5001).copy(providerId = "other"), record(5002).copy(modelId = "other"),
                record(5003).copy(api = "RESPONSES"), record(5004).copy(configurationId = "other")))
            val strict = dao.load(1, 10000, "p", "p:m", "CHAT", true)
            assertEquals(3, strict.size)
            val main = strict.single { it.group.api == "CHAT_COMPLETIONS" && it.group.configurationId == "config" }
            assertEquals(100, main.candidates)
            assertEquals(50, main.metrics.samples)
            assertEquals(101L, main.sampleStart)
            assertEquals(3005L, main.sampleEnd)
            assertEquals(0.45, main.metrics.median!!, 0.000001)
            val relaxed = dao.load(1, 10000, "p", "p:m", "CHAT", false)
                .single { it.group.api == "CHAT_COMPLETIONS" && it.group.configurationId == "config" }
            assertEquals(100, relaxed.candidates)
            assertEquals(70, relaxed.metrics.samples)
            assertEquals(main.sampleStart, relaxed.sampleStart)
            assertEquals(main.sampleEnd, relaxed.sampleEnd)
            val summary = dao.loadSummary(1, 10000, "p", "p:m")
            assertEquals(77, summary.samples)
            assertEquals(0.0, summary.median!!, 0.000001)
            val recent = dao.load(101, 151, "p", "p:m", "CHAT", true).single()
            assertEquals(50, recent.candidates)
            assertEquals(50, recent.metrics.samples)
            assertEquals(101L, recent.sampleStart)
            assertEquals(150L, recent.sampleEnd)
            assertEquals(10, dao.load(1, 10000, "p", "p:m", "TOOL", true).single().metrics.samples)
            assertEquals(4, dao.load(1, 10000, "p", null, "CHAT", true).size)
            assertEquals(5, dao.load(1, 10000, null, null, "CHAT", true).size)
        } finally { db.close() }
    }

    @Test
    fun summaryMergesMeasuredChatRequestsAcrossGroupsAndRespectsPageFilters() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            val dao = db.cacheSampleDao()
            dao.insert(listOf(
                record(1).copy(cacheTokens = 0),
                record(2).copy(providerId = "other", cacheTokens = 90),
                record(3).copy(providerId = "other", cacheTokens = 95),
                record(4).copy(providerId = "other", cacheTokens = 100),
                record(5).copy(kind = "TOOL", cacheTokens = 100),
                record(6).copy(kind = "INTERNAL", cacheTokens = 100),
                record(7).copy(confidence = "B", cacheTokens = 100),
            ))
            assertEquals(CacheRateMetrics(5, 0.95), dao.loadSummary(0, 10, null, null))
            assertEquals(CacheRateMetrics(2, 0.5), dao.loadSummary(0, 10, "p", "p:m"))
            assertEquals(CacheRateMetrics(3, 0.95), dao.loadSummary(2, 5, null, null))
            assertEquals(CacheRateMetrics(), dao.loadSummary(8, 10, null, null))
        } finally { db.close() }
    }

    @Test
    fun allInvalidRecentCandidatesDoNotGetReplacedByOlderValidRequests() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            val dao = db.cacheSampleDao()
            dao.insert((1..100).map(::record) +
                (101..200).map { record(it).copy(reason = "CACHE_MISSING", cacheTokens = null) })
            val row = dao.load(0, 201, null, null, null, false).single()
            assertEquals(100, row.candidates)
            assertEquals(CacheRateMetrics(), row.metrics)
            assertEquals(CacheRateMetrics(), dao.loadSummary(0, 201, null, null))
            assertEquals(101L, row.sampleStart)
            assertEquals(200L, row.sampleEnd)
        } finally { db.close() }
    }

    @Test
    fun equalStartTimesUseRecordIdsAndIgnoreNonCandidates() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            val dao = db.cacheSampleDao()
            dao.insert((1..101).map { record(it).copy(startedAt = 500) })
            dao.insert(listOf(record(102).copy(startedAt = 501, candidate = false)))
            val recent = dao.recent("p", "m", "api", "CHAT_COMPLETIONS", "config", 0, 1000, "CHAT")
            assertEquals(100, recent.size)
            assertEquals("r101", recent.first().requestId)
            assertEquals("r2", recent.last().requestId)
            assertTrue(recent.all { it.candidate })
        } finally { db.close() }
    }

    @Test
    fun missingReportsAreExcludedAndExplicitZeroHitsRemain() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, TokenUsageDatabase::class.java).build()
        try {
            db.cacheSampleDao().insert((1..8).map { record(it).copy(cacheTokens = 0) } +
                record(100).copy(reason = "CACHE_MISSING", cacheTokens = null))
            val row = db.cacheSampleDao().load(0, 101, null, null, "CHAT", true).single()
            assertEquals(9, row.candidates)
            assertEquals(8, row.metrics.samples)
            assertEquals(0.0, row.metrics.median!!, 0.0)
        } finally { db.close() }
    }
}
