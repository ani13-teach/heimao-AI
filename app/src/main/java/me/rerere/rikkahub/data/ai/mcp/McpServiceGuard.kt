package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.rikkahub.data.log.McpIssue
import me.rerere.rikkahub.data.log.McpPhase
import kotlin.uuid.Uuid

internal class McpServiceGuard(private val now: () -> Long = System::currentTimeMillis) {
    private class State(val config: McpServerConfig) {
        var timeouts = 0
        var freeLimits = 0
        var retryAt = 0L
        var reason = ""
    }

    private val states = mutableMapOf<Uuid, State>()

    @Synchronized
    fun reconcile(configs: List<McpServerConfig>) {
        val active = configs.filter { it.commonOptions.enable }.associateBy { it.id }
        states.entries.removeAll { (id, state) -> active[id]?.withoutToolMetadata() != state.config }
    }

    @Synchronized
    private fun acquire(config: McpServerConfig, trace: McpCallTrace): State {
        val identity = config.withoutToolMetadata()
        val state = states[config.id]?.takeIf { it.config == identity } ?: State(identity).also { states[config.id] = it }
        val remaining = state.retryAt - now()
        if (remaining > 0) {
            trace.enter(McpPhase.COOLDOWN)
            trace.issue = McpIssue.BLOCKED
            throw McpClientUnavailableException("${state.reason}，服务冷却中，${(remaining + 999) / 1000} 秒后可重试。只读查询可改用其他已启用的搜索工具。")
        }
        return state
    }

    @Synchronized
    private fun update(state: State, failure: McpKeyFailure?, trace: McpCallTrace) {
        val time = now()
        if (state.retryAt > time && failure == null) return
        val timeout = trace.issue == McpIssue.TIMEOUT && trace.phase != McpPhase.QUEUE
        state.timeouts = if (timeout) state.timeouts + 1 else 0
        val previous = state.freeLimits
        state.freeLimits = if (failure?.freeTier == true) (previous + 1).coerceAtMost(4) else 0
        if (state.timeouts >= 2) {
            state.retryAt = time + 30_000
            state.reason = "MCP 连续超时"
        } else if (failure != null && state.config.commonOptions.keyPool == null) {
            if (failure.status == McpApiKeyStatus.INVALID && state.config.commonOptions.oauth?.enabled == true) return
            val recovery = failure.recoveryTime(time, previous).takeIf { it > 0 } ?: (time + 300_000)
            state.retryAt = maxOf(state.retryAt, recovery)
            state.reason = failure.message
        }
    }

    suspend fun execute(
        config: McpServerConfig,
        name: String,
        trace: McpCallTrace,
        call: suspend () -> CallToolResult,
    ): CallToolResult {
        currentCoroutineContext().ensureActive()
        val state = acquire(config, trace)
        val pooled = config.commonOptions.keyPool != null
        if (!pooled) trace.beginAttempt()
        val result = try {
            call()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            val failure = if (pooled) null else classifyMcpKeyFailure(error, now())
            trace.issue = when {
                error.isMcpTimeout() -> McpIssue.TIMEOUT
                else -> failure?.issue() ?: trace.issue ?: McpIssue.OTHER
            }
            update(state, failure, trace)
            if (failure != null) throw McpClientUnavailableException(failure.message)
            throw error
        }
        val failure = if (pooled) null else classifyMcpKeyFailure(result, now(), name)
        trace.endAttempt(failure?.issue() ?: trace.issue ?: if (isMcpToolError(result, name)) McpIssue.OTHER else null)
        update(state, failure, trace)
        return result
    }
}
