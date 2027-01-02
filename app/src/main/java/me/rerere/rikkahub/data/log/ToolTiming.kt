package me.rerere.rikkahub.data.log

import kotlinx.serialization.Serializable

@Serializable
enum class McpPhase { QUEUE, CONNECT, INITIALIZE, RESPONSE, RESULT, COOLDOWN }

@Serializable
enum class McpIssue { RATE_LIMIT, QUOTA, INVALID, TIMEOUT, BLOCKED, OTHER }

@Serializable
data class McpAttempt(val phase: McpPhase, val elapsedMs: Long, val issue: McpIssue?)

@Serializable
data class McpTiming(
    val totalMs: Long,
    val phaseMs: Map<McpPhase, Long>,
    val finalPhase: McpPhase,
    val attempts: List<McpAttempt>,
    val issue: McpIssue?,
)
