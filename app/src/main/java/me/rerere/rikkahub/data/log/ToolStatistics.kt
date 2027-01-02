package me.rerere.rikkahub.data.log

import kotlinx.serialization.Serializable

@Serializable
data class ToolStatistics(
    val toolName: String,
    val calls: Int,
    val successes: Int,
    val failures: Int,
    val averageMs: Long,
    val p95Ms: Long,
    val timeouts: Int,
    val rateLimits: Int,
    val cooldownBlocks: Int,
    val retries: Int,
    val recoveredCalls: Int,
    val failureStages: Map<String, Int>,
)

@Serializable
internal class ToolCounters {
    private val durations = mutableMapOf<Long, Int>()
    private val stages = mutableMapOf<String, Int>()
    private var timeouts = 0
    private var rateLimits = 0
    private var blocked = 0
    private var retries = 0
    private var recovered = 0

    fun add(ms: Long, failure: ToolFailureStage?, timing: McpTiming?) {
        durations.increment(ms)
        if (failure != null) stages.increment(timing?.finalPhase?.name ?: failure.name)
        if (timing == null) return
        if (timing.issue == McpIssue.TIMEOUT) timeouts++
        if (timing.issue == McpIssue.BLOCKED) blocked++
        if (timing.issue == McpIssue.RATE_LIMIT || timing.attempts.any { it.issue == McpIssue.RATE_LIMIT }) rateLimits++
        if (timing.attempts.size > 1) {
            retries += timing.attempts.size - 1
            if (failure == null) recovered++
        }
    }

    fun merge(other: ToolCounters) {
        other.durations.forEach { (ms, count) -> durations.increment(ms, count) }
        other.stages.forEach { (stage, count) -> stages.increment(stage, count) }
        timeouts += other.timeouts
        rateLimits += other.rateLimits
        blocked += other.blocked
        retries += other.retries
        recovered += other.recovered
    }

    fun summary(name: String): ToolStatistics? {
        val calls = durations.values.sum()
        if (calls <= 0) return null
        val failures = stages.values.sum()
        val average = durations.entries.sumOf { (ms, count) -> ms * count } / calls
        var rank = calls - calls / 20
        val p95 = durations.toSortedMap().entries.first { rank -= it.value; rank <= 0 }.key
        return ToolStatistics(name, calls, calls - failures, failures, average, p95,
            timeouts, rateLimits, blocked, retries, recovered, stages.toMap())
    }

    private fun <K> MutableMap<K, Int>.increment(key: K, amount: Int = 1) {
        this[key] = getOrDefault(key, 0) + amount
    }
}
