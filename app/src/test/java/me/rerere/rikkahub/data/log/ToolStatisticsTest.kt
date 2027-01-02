package me.rerere.rikkahub.data.log

import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ToolStatisticsTest {
    @get:Rule val dir = TemporaryFolder()

    @Test fun aggregateCountsEachLogicalCallAndSurvivesPruneExportAndClear() {
        val file = dir.newFile()
        val store = ToolStatsFile(file)
        val now = ChatLogStore.RETENTION_MILLIS * 2
        val retries = McpTiming(10, mapOf(McpPhase.RESPONSE to 10L), McpPhase.RESULT, listOf(
            McpAttempt(McpPhase.RESPONSE, 4, McpIssue.RATE_LIMIT), McpAttempt(McpPhase.RESPONSE, 6, null),
        ), null)
        store.add("old", 10, null, null, now - ChatLogStore.RETENTION_MILLIS)
        store.flush()
        store.add("search", 1, null, retries, now)
        for (ms in 2L..18L) store.add("search", ms, null, null, now)
        store.flush()
        file.appendText("broken line\n")
        store.add("search", 19, ToolFailureStage.MCP_CONNECTION, retries.copy(
            attempts = emptyList(), issue = McpIssue.BLOCKED, finalPhase = McpPhase.COOLDOWN), now)
        store.add("search", 20, ToolFailureStage.MCP_CONNECTION, retries.copy(
            attempts = emptyList(), issue = McpIssue.TIMEOUT, finalPhase = McpPhase.RESPONSE), now)
        store.flush()
        store.prune(now)
        val stats = ToolStatsFile(file).summary(now).single()
        assertEquals(ToolStatistics("search", 20, 18, 2, 10, 19, 1, 1, 1, 1, 1,
            mapOf("COOLDOWN" to 1, "RESPONSE" to 1)), stats)
        val export = CacheLogExport.encode(emptyList(), "v", 1, now, listOf(stats))
        val decoded = Json.decodeFromString<CacheDiagnosticExport>(export)
        assertEquals(20, decoded.toolCallCount)
        assertEquals(0, decoded.cacheRequestCount)
        assertEquals(0, decoded.requestCount)
        assertEquals(stats, decoded.toolStatistics.single())
        assertFalse(export.contains("rawInput"))
        store.clear()
        assertTrue(store.summary(now).isEmpty())
    }
}
