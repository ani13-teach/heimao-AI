package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class McpRequestTimeoutTest {
    @Test fun `completed null and non-null results are preserved`() = runBlocking {
        assertEquals("ok", withMcpRequestTimeout(1_000) { "ok" })
        assertNull(withMcpRequestTimeout(1_000) { null })
    }

    @Test fun `timeout reports the configured duration and cancels work`() = runBlocking {
        var cancelled = false
        try {
            withMcpRequestTimeout(50) {
                try { CompletableDeferred<Unit>().await() } finally { cancelled = true }
            }
            fail("expected timeout")
        } catch (e: McpClientUnavailableException) {
            assertEquals("MCP 请求超时 0.05 秒，请稍后重试", e.message)
        }
        assertTrue(cancelled)
    }

    @Test fun `parent cancellation remains cancellation`() = runBlocking {
        try {
            withTimeout(50) {
                withMcpRequestTimeout(1_000) { CompletableDeferred<Unit>().await() }
            }
            fail("expected parent timeout")
        } catch (_: TimeoutCancellationException) { }
    }

    @Test fun `tool failure is preserved`() = runBlocking {
        val failure = IllegalArgumentException("bad arguments")
        try {
            withMcpRequestTimeout(1_000) { throw failure }
            fail("expected tool failure")
        } catch (e: IllegalArgumentException) {
            assertEquals(failure.message, e.message)
            assertTrue(generateSequence<Throwable>(e) { it.cause }.any { it === failure })
        }
    }
}
