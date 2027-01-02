package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.shared.Transport
import kotlinx.coroutines.currentCoroutineContext
import me.rerere.rikkahub.data.log.McpAttempt
import me.rerere.rikkahub.data.log.McpIssue
import me.rerere.rikkahub.data.log.McpPhase
import me.rerere.rikkahub.data.log.McpTiming
import java.net.SocketTimeoutException
import java.util.concurrent.TimeoutException
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class McpCallTrace(private val nanoTime: () -> Long = System::nanoTime) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<McpCallTrace>

    private val started = nanoTime()
    private var last = started
    private var attemptStart: Long? = null
    private val attempts = mutableListOf<McpAttempt>()
    private val times = linkedMapOf<McpPhase, Long>()
    var phase = McpPhase.QUEUE
        private set
    var issue: McpIssue? = null

    fun enter(next: McpPhase) {
        val time = nanoTime()
        times[phase] = times.getOrDefault(phase, 0L) + (time - last)
        phase = next
        last = time
    }

    fun beginAttempt() {
        enter(McpPhase.QUEUE)
        issue = null
        attemptStart = last
    }

    fun endAttempt(problem: McpIssue?) {
        issue = problem
        val start = attemptStart ?: return
        attempts += McpAttempt(phase, (nanoTime() - start) / 1_000_000, problem)
        attemptStart = null
    }

    fun snapshot(): McpTiming {
        endAttempt(issue)
        enter(phase)
        return McpTiming((last - started) / 1_000_000, times.mapValues { it.value / 1_000_000 }, phase, attempts.toList(), issue)
    }
}

internal suspend fun mcpTrace() = currentCoroutineContext()[McpCallTrace]

internal fun Transport.timedStart(): Transport = object : Transport by this {
    override suspend fun start() {
        mcpTrace()?.enter(McpPhase.CONNECT)
        this@timedStart.start()
        mcpTrace()?.enter(McpPhase.INITIALIZE)
    }
}

internal fun McpKeyFailure.issue() = when (status) {
    McpApiKeyStatus.COOLING -> McpIssue.RATE_LIMIT
    McpApiKeyStatus.QUOTA -> McpIssue.QUOTA
    McpApiKeyStatus.INVALID -> McpIssue.INVALID
    else -> McpIssue.OTHER
}

internal fun Throwable.isMcpTimeout(): Boolean = generateSequence(this) { it.cause }.take(12).any {
    it is SocketTimeoutException || it is TimeoutException || it is McpClientUnavailableException && it.timedOut ||
        it.message.equals("Request timed out", ignoreCase = true)
}
