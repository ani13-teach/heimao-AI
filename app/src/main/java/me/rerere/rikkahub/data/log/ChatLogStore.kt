package me.rerere.rikkahub.data.log

import android.content.Context
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.provider.CacheWireTracker
import me.rerere.ai.provider.CacheRequestDiagnostics
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.PromptCacheSnapshot
import me.rerere.ai.provider.PromptCacheTracker
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.datastore.SettingsStore

/**
 * 日志的唯一入口。负责按类别控制记录和落盘时机。
 */
class ChatLogStore(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
) {
    companion object {
        /** 日志保留 24 小时，启动时清一次过期的。 */
        const val RETENTION_MILLIS = 24 * 60 * 60 * 1000L

        /** 一次最多读这么多条，防止长期没重启后把列表撑爆。 */
        const val MAX_ENTRIES = 500
    }

    private val toolStats by lazy { ToolStatsFile(java.io.File(ChatLogFile.file(context).parentFile, "tool_stats.jsonl")) }
    private val promptCacheTracker = PromptCacheTracker()
    private val wireTracker = CacheWireTracker()
    private val writeQueueLock = Any()
    private var pendingWrite: Job? = null
    private var statsFlushScheduled = false

    private suspend fun flushWrites() {
        synchronized(writeQueueLock) { pendingWrite }?.join()
        toolStats.flush()
    }

    fun requestDiagnostics(model: Model, provider: ProviderSetting, sessionKey: String? = null): CacheRequestDiagnostics? {
        if (!cacheDiagnosticsEnabled && !reasoningDiagnosticsEnabled) return null
        val scopeSession = sessionKey ?: UUID.randomUUID().toString()
        return CacheRequestDiagnostics(wireTracker, "$scopeSession:${provider.id}:${model.id}") { request ->
            if (cacheDiagnosticsEnabled) {
                record(ChatLogEntry.CacheRequest(
                    timestamp = request.startedAt,
                    sessionKey = sessionKey,
                    providerId = provider.id.toString(),
                    providerName = sanitizeLogText(provider.name),
                    modelId = sanitizeLogText(model.modelId.ifBlank { model.id.toString() }),
                    request = request.copy(serverRequestId = request.serverRequestId?.let(::sanitizeLogText), reasoning = null),
                ))
            }
            if (reasoningDiagnosticsEnabled && request.reasoning != null) {
                record(ChatLogEntry.ReasoningRequest(
                    timestamp = request.startedAt,
                    sessionKey = sessionKey,
                    providerId = provider.id.toString(),
                    providerName = sanitizeLogText(provider.name),
                    modelId = sanitizeLogText(model.modelId.ifBlank { model.id.toString() }),
                    request = request,
                    versionName = me.rerere.rikkahub.BuildConfig.VERSION_NAME,
                    versionCode = me.rerere.rikkahub.BuildConfig.VERSION_CODE.toInt(),
                ))
            }
        }.also { it.captureReasoning = reasoningDiagnosticsEnabled }
    }

    fun recordReasoningResult(
        model: Model, provider: ProviderSetting, sessionKey: String?, stepId: String?,
        message: me.rerere.ai.ui.UIMessage?, baseline: me.rerere.ai.ui.UIMessage? = null,
    ) {
        if (!reasoningDiagnosticsEnabled || stepId == null) return
        val reasoning = message?.parts.orEmpty().filterIsInstance<me.rerere.ai.ui.UIMessagePart.Reasoning>()
        record(ChatLogEntry.ReasoningResult(
            timestamp = System.currentTimeMillis(), sessionKey = sessionKey,
            providerId = provider.id.toString(), providerName = sanitizeLogText(provider.name),
            modelId = sanitizeLogText(model.modelId.ifBlank { model.id.toString() }), stepId = stepId,
            reasoningParts = reasoning.size, reasoningChars = reasoning.sumOf { it.reasoning.length.toLong() },
            textChars = message?.parts.orEmpty().filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>().sumOf { it.text.length.toLong() },
            baselineReasoningChars = baseline?.parts.orEmpty().filterIsInstance<me.rerere.ai.ui.UIMessagePart.Reasoning>().sumOf { it.reasoning.length.toLong() },
            baselineTextChars = baseline?.parts.orEmpty().filterIsInstance<me.rerere.ai.ui.UIMessagePart.Text>().sumOf { it.text.length.toLong() },
        ))
    }

    suspend fun exportCacheDiagnostics(versionName: String, versionCode: Int): String = withContext(Dispatchers.IO) {
        flushWrites()
        val now = System.currentTimeMillis()
        CacheLogExport.encode(ChatLogFile.read(context), versionName, versionCode, now, toolStats.summary(now))
    }

    val cacheDiagnosticsEnabled: Boolean
        get() = ChatLogCategory.CACHE in settingsStore.settingsFlow.value.chatLogCategories

    val errorLogsEnabled: Boolean
        get() = ChatLogCategory.ERROR in settingsStore.settingsFlow.value.chatLogCategories

    private val reasoningDiagnosticsEnabled: Boolean
        get() = ChatLogCategory.REASONING in settingsStore.settingsFlow.value.chatLogCategories

    fun recordTokenUsage(
        model: Model, provider: ProviderSetting, usage: TokenUsage?,
        sessionKey: String? = null, cacheSnapshot: PromptCacheSnapshot? = null, stepId: String? = null,
    ) {
        if (!cacheDiagnosticsEnabled) return
        val diagnostic = if (sessionKey != null && cacheSnapshot != null) {
            promptCacheTracker.observe(
                "$sessionKey:${provider.id}:${model.id}:${cacheSnapshot.api}", cacheSnapshot,
            )
        } else null
        val resolved = usage ?: TokenUsage()
        record(
            ChatLogEntry.RequestUsage(
                timestamp = System.currentTimeMillis(),
                modelId = sanitizeLogText(model.modelId.ifBlank { model.id.toString() }),
                providerId = provider.id.toString(),
                providerName = sanitizeLogText(provider.name),
                promptTokens = resolved.promptTokens,
                completionTokens = resolved.completionTokens,
                cacheReadTokens = resolved.cacheReadTokens,
                cacheWriteTokens = resolved.cacheWriteTokens,
                totalTokens = resolved.totalTokens.takeIf { it > 0 }
                    ?: (resolved.promptTokens + resolved.completionTokens),
                sessionKey = sessionKey,
                usageReported = usage != null,
                cacheUsageReported = usage?.cacheUsageReported
                    ?: if (resolved.cacheReadTokens > 0 || resolved.cacheWriteTokens > 0) true else null,
                cacheDiagnostic = diagnostic,
                stepId = stepId,
                cacheReadReported = usage?.cacheReadReported,
                cacheWriteReported = usage?.cacheWriteReported,
            )
        )
    }

    internal fun finishTool(name: String, context: ToolCallInputContext, error: Throwable? = context.returnedFailure) {
        if (!errorLogsEnabled) return
        recordToolStats(name, context, failed = error != null)
        if (error != null) recordToolFailure(name, error, context.input)
    }

    internal fun recordToolStats(name: String, context: ToolCallInputContext, failed: Boolean) {
        if (!errorLogsEnabled || context.input.stage == ToolFailureStage.PARSING || context.input.stage == ToolFailureStage.VALIDATION) return
        val stage = context.input.stage.takeIf { failed }
        val ms = context.elapsedMs
        val timing = context.input.mcpTiming
        val now = System.currentTimeMillis()
        val safeName = sanitizeLogText(name)
        enqueue {
            toolStats.add(safeName, ms, stage, timing, now)
            synchronized(writeQueueLock) {
                if (!statsFlushScheduled) {
                    statsFlushScheduled = true
                    appScope.launch(Dispatchers.IO) {
                        kotlinx.coroutines.delay(1_000)
                        synchronized(writeQueueLock) { statsFlushScheduled = false }
                        toolStats.flush()
                    }
                }
            }
        }
    }

    suspend fun toolStatistics(): List<ToolStatistics> = withContext(Dispatchers.IO) {
        flushWrites()
        toolStats.summary(System.currentTimeMillis())
    }

    /** 记一次工具调用失败。成功不记。 */
    fun recordToolFailure(toolName: String, error: Throwable, input: ToolCallInput? = null) {
        val entry = toolFailureEntry(settingsStore.settingsFlow.value.chatLogCategories, toolName, error, input)
            ?: return
        record(entry)
    }

    /** 记一次记忆工具调用失败。成功不记。 */
    fun recordMemoryFailure(
        toolName: String,
        action: String?,
        recordId: Int?,
        error: Throwable,
        input: ToolCallInput? = null,
    ) {
        if (!errorLogsEnabled) return
        record(
            ChatLogEntry.MemoryFailure(
                timestamp = System.currentTimeMillis(),
                toolName = sanitizeLogText(toolName),
                action = action?.let(::sanitizeLogText),
                recordId = recordId,
                errorType = error.javaClass.name,
                errorMessage = sanitizeToolFailureMessage(error.message ?: "", input),
                input = input?.sanitized(),
            )
        )
    }

    suspend fun recent(limit: Int = MAX_ENTRIES): List<ChatLogEntry> = withContext(Dispatchers.IO) {
        flushWrites()
        ChatLogFile.read(context).sortedByDescending { it.timestamp }.take(limit)
    }

    /** 启动时调用：丢掉早于保留期的记录，顺手压实读不出来的坏行。 */
    suspend fun pruneExpired(now: Long = System.currentTimeMillis()) = withContext(Dispatchers.IO) {
        flushWrites()
        val kept = ChatLogFile.read(context)
            .filter { now - it.timestamp < RETENTION_MILLIS }
            .sortedBy { it.timestamp }
        ChatLogFile.writeAll(context, kept)
        toolStats.prune(now)
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        flushWrites()
        ChatLogFile.delete(context)
        toolStats.clear()
        promptCacheTracker.clear()
        wireTracker.clear()
    }

    private fun record(entry: ChatLogEntry) {
        if (!settingsStore.settingsFlow.value.chatLogCategories.allows(entry)) return
        enqueue { ChatLogFile.append(context, entry) }
    }

    private fun enqueue(write: () -> Unit) {
        // 落盘放 IO 线程，且不等结果：写日志不能拖慢生成，也不能让写失败冒到调用方。
        synchronized(writeQueueLock) {
            val previous = pendingWrite
            pendingWrite = appScope.launch(Dispatchers.IO) {
                previous?.join()
                write()
            }
        }
    }
}
