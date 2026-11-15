package me.rerere.ai.provider

/** One budget shared by every provider attempt within a generation step. */
class GenerationAttemptBudget(
    private val maxAttempts: Int,
    private val maxDurationMillis: Long,
    private val clockMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val startedAt = clockMillis()
    var attempts: Int = 0
        private set

    val remainingAttempts: Int get() = (maxAttempts.coerceAtLeast(1) - attempts).coerceAtLeast(0)

    fun canAttemptAfter(delayMillis: Long = 0): Boolean =
        attempts < maxAttempts.coerceAtLeast(1) &&
            (attempts == 0 || clockMillis() - startedAt + delayMillis <= maxDurationMillis.coerceAtLeast(0))

    fun beginAttempt() {
        check(canAttemptAfter()) { "聊天请求已达到尝试次数或等待时间上限" }
        attempts++
    }
}
