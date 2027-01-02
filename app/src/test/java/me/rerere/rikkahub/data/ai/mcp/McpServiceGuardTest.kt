package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.log.McpIssue
import me.rerere.rikkahub.data.log.McpPhase
import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException

class McpServiceGuardTest {
    private var now = 100_000L
    private val guard = McpServiceGuard { now }
    private val server = McpServerConfig.StreamableHTTPServer(url = "https://example.com/mcp")
    private val ok = CallToolResult(listOf(TextContent("ok")))
    private val limit = "You've hit the free-tier rate limit for Parallel MCP. Try again later"
    private val limited = CallToolResult(listOf(TextContent(limit)), isError = true)

    private suspend fun blocked(config: McpServerConfig = server) {
        val trace = McpCallTrace()
        val error = runCatching {
            guard.execute(config, "search", trace) { fail("must not send a request"); ok }
        }.exceptionOrNull()
        assertTrue(error is McpClientUnavailableException)
        assertEquals(McpIssue.BLOCKED, trace.issue)
        assertTrue(trace.snapshot().attempts.isEmpty())
    }

    @Test fun freeTierBackoffSurvivesMetadataChangesButNotAccountChanges() = runBlocking {
        val trace = McpCallTrace()
        val error = runCatching {
            guard.execute(server, "web_search", trace) { error("Streamable HTTP error: $limit") }
        }.exceptionOrNull()
        assertTrue(error!!.message!!.contains("限流"))
        assertEquals(McpIssue.RATE_LIMIT, trace.issue)
        val updated = server.copy(commonOptions = McpCommonOptions(tools = listOf(McpTool(name = "new"))))
        guard.reconcile(listOf(updated))
        blocked(updated)
        now += 60_000
        assertEquals(limited, guard.execute(server, "search", McpCallTrace()) { limited })
        now += 119_999
        blocked()
        val signedIn = server.copy(commonOptions = McpCommonOptions(headers = listOf("Authorization" to "test")))
        assertEquals(ok, guard.execute(signedIn, "search", McpCallTrace()) { ok })
    }

    @Test fun retryAfterWinsAndSuccessfulTextDoesNotTriggerLimits() = runBlocking {
        runCatching { guard.execute(server, "search", McpCallTrace()) { throw McpKeyHttpException(429, "7", limit) } }
        now += 6999
        blocked()
        now++
        val content = limited.copy(isError = false)
        assertEquals(content, guard.execute(server, "search", McpCallTrace()) { content })
        assertEquals(ok, guard.execute(server, "search", McpCallTrace()) { ok })
    }

    @Test fun onlyConsecutiveRemoteTimeoutsCoolAndNoCallIsReplayed() = runBlocking {
        var calls = 0
        suspend fun timeout(phase: McpPhase) {
            val trace = McpCallTrace()
            val failure = runCatching {
                guard.execute(server, "tool", trace) {
                    calls++
                    trace.enter(phase)
                    throw SocketTimeoutException()
                }
            }.exceptionOrNull()
            assertTrue(failure is SocketTimeoutException)
            assertEquals(McpIssue.TIMEOUT, trace.snapshot().attempts.single().issue)
        }
        repeat(2) { timeout(McpPhase.QUEUE) }
        timeout(McpPhase.CONNECT)
        guard.execute(server, "tool", McpCallTrace()) { ok }
        repeat(2) { timeout(McpPhase.RESPONSE) }
        blocked()
        assertEquals(5, calls)
        now += 30_000
        assertEquals(ok, guard.execute(server, "tool", McpCallTrace()) { ok })
    }

    @Test fun cancellationIsNotAServiceFailure() = runBlocking {
        repeat(2) {
            val e = runCatching { guard.execute(server, "tool", McpCallTrace()) { throw CancellationException("Request timed out") } }
            assertTrue(e.exceptionOrNull() is CancellationException)
        }
        assertEquals(ok, guard.execute(server, "tool", McpCallTrace()) { ok })
    }

    @Test fun timingUsesMonotonicDurationsAcrossAttempts() {
        val trace = McpCallTrace { now * 1_000_000 }
        now += 11
        trace.beginAttempt()
        trace.enter(McpPhase.CONNECT)
        now += 19
        trace.enter(McpPhase.INITIALIZE)
        now += 7
        trace.enter(McpPhase.RESPONSE)
        now += 15
        trace.endAttempt(McpIssue.RATE_LIMIT)
        trace.beginAttempt()
        trace.enter(McpPhase.RESPONSE)
        now += 5
        val timing = trace.snapshot()
        assertEquals(57L, timing.totalMs)
        assertEquals(20L, timing.phaseMs[McpPhase.RESPONSE])
        assertEquals(listOf(41L, 5L), timing.attempts.map { it.elapsedMs })
        assertNull(timing.issue)
    }
}
