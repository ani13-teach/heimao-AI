package me.rerere.rikkahub.data.ai.mcp

import kotlinx.coroutines.withTimeoutOrNull

private data class McpRequestResult<T>(val value: T)

internal suspend fun <T> withMcpRequestTimeout(timeoutMillis: Long, block: suspend () -> T): T {
    val result = withTimeoutOrNull(timeoutMillis) { McpRequestResult(block()) }
        ?: throw McpClientUnavailableException(
            "MCP 请求超时 ${(timeoutMillis / 1_000.0).toString().removeSuffix(".0")} 秒，请稍后重试",
            timedOut = true,
        )
    return result.value
}
