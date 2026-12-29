package me.rerere.rikkahub.data.log

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.PromptCacheDiagnostic
import me.rerere.ai.provider.CacheRequestRecord

/** 兼容旧版设置和备份中的日志等级。 */
@Serializable
enum class ChatLogLevel {
    OFF,
    ERRORS_ONLY,
    ALL;

    val categories: Set<ChatLogCategory>
        get() = when (this) {
            OFF -> emptySet()
            ERRORS_ONLY -> setOf(ChatLogCategory.ERROR)
            ALL -> ChatLogCategory.entries.toSet()
        }

    fun allows(entry: ChatLogEntry): Boolean = categories.allows(entry)
}

@Serializable
enum class ChatLogCategory {
    ERROR,
    CACHE,
    REASONING,
}

val ChatLogEntry.category: ChatLogCategory
    get() = when (this) {
        is ChatLogEntry.ToolFailure, is ChatLogEntry.MemoryFailure, is ChatLogEntry.Crash -> ChatLogCategory.ERROR
        is ChatLogEntry.RequestUsage, is ChatLogEntry.CacheRequest -> ChatLogCategory.CACHE
        is ChatLogEntry.ReasoningRequest, is ChatLogEntry.ReasoningResult -> ChatLogCategory.REASONING
    }

fun Set<ChatLogCategory>.allows(entry: ChatLogEntry): Boolean = entry.category in this

/** 运行日志中的请求诊断、用量和故障记录。 */
@Serializable
sealed interface ChatLogEntry {
    val timestamp: Long

    /** 工具失败、记忆失败和崩溃归为错误日志。 */
    val isError: Boolean get() = this is ToolFailure || this is MemoryFailure || this is Crash

    /**
     * 一次模型请求的 token 明细。缓存命中率不落盘，由 [cacheHitRate] 从下面的计数算出来，
     * 免得两个字段对不上。
     */
    @Serializable
    @SerialName("request_usage")
    data class RequestUsage(
        override val timestamp: Long,
        val modelId: String,
        val providerId: String,
        val providerName: String,
        val promptTokens: Int,
        val completionTokens: Int,
        val cacheReadTokens: Int,
        val cacheWriteTokens: Int,
        val totalTokens: Int,
        val sessionKey: String? = null,
        /** Null means the log predates explicit reporting status. */
        val usageReported: Boolean? = null,
        val cacheUsageReported: Boolean? = null,
        val cacheDiagnostic: PromptCacheDiagnostic? = null,
        val stepId: String? = null,
        val cacheReadReported: Boolean? = null,
        val cacheWriteReported: Boolean? = null,
    ) : ChatLogEntry {
        /** 缓存命中率 = 缓存读 ÷ 输入 token。没有输入时无意义，返回 null。 */
        val cacheHitRate: Double?
            get() = if (usageReported != false && cacheUsageReported != false && cacheReadReported != false && promptTokens > 0) {
                cacheReadTokens.toDouble() / promptTokens
            } else null
    }

    @Serializable
    @SerialName("cache_request")
    data class CacheRequest(
        override val timestamp: Long,
        val sessionKey: String?,
        val providerId: String,
        val providerName: String,
        val modelId: String,
        val request: CacheRequestRecord,
    ) : ChatLogEntry

    @Serializable
    @SerialName("reasoning_request")
    data class ReasoningRequest(
        override val timestamp: Long,
        val sessionKey: String?,
        val providerId: String,
        val providerName: String,
        val modelId: String,
        val request: CacheRequestRecord,
        val versionName: String? = null,
        val versionCode: Int? = null,
    ) : ChatLogEntry

    @Serializable
    @SerialName("reasoning_result")
    data class ReasoningResult(
        override val timestamp: Long,
        val sessionKey: String?,
        val providerId: String,
        val providerName: String,
        val modelId: String,
        val stepId: String,
        val reasoningParts: Int,
        val reasoningChars: Long,
        val textChars: Long,
        val baselineReasoningChars: Long = 0,
        val baselineTextChars: Long = 0,
    ) : ChatLogEntry

    /** 一次工具调用失败。只记失败，成功不记。 */
    @Serializable
    @SerialName("tool_failure")
    data class ToolFailure(
        override val timestamp: Long,
        val toolName: String,
        val errorType: String,
        val errorMessage: String,
        /** 上游返回的报错码，拿不到时为 null。 */
        val upstreamCode: String? = null,
        val input: ToolCallInput? = null,
        val mcpResult: McpResultDiagnostic? = null,
    ) : ChatLogEntry

    /** 一次记忆工具（memory_tool / memory_read / memory_write / memory_consolidate）调用失败。 */
    @Serializable
    @SerialName("memory_failure")
    data class MemoryFailure(
        override val timestamp: Long,
        val toolName: String,
        /** 模型请求的动作（create/edit/replace/delete/archive…），拿不到时为 null。 */
        val action: String? = null,
        /** 涉及的记忆记录 id，拿不到时为 null。 */
        val recordId: Int? = null,
        val errorType: String,
        val errorMessage: String,
        val input: ToolCallInput? = null,
    ) : ChatLogEntry

    /** 崩溃。由 CrashHandler 在崩溃线程上同步写入。 */
    @Serializable
    @SerialName("crash")
    data class Crash(
        override val timestamp: Long,
        val threadName: String,
        val errorType: String,
        val stackTrace: String,
    ) : ChatLogEntry
}
