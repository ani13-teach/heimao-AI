package me.rerere.rikkahub.data.log

import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.CacheAssistantContext
import me.rerere.rikkahub.data.ai.tools.local.LocalToolOption
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import kotlin.uuid.Uuid

internal fun cacheAssistantContext(
    assistant: Assistant,
    conversationId: String,
    settings: Settings,
    conversationSystemPrompt: String?,
    conversationModeInjectionIds: Set<Uuid>,
): CacheAssistantContext = CacheAssistantContext(
    assistantId = assistant.id.toString(),
    conversationId = conversationId,
    settings = buildJsonObject {
        assistant.temperature?.let { put("temperature", it) }
        assistant.topP?.let { put("topP", it) }
        assistant.maxTokens?.let { put("maxTokens", it) }
        put("reasoningLevel", assistant.reasoningLevel.name)
        put("enableMemory", assistant.enableMemory)
        put("useGlobalMemory", assistant.useGlobalMemory)
        put("useLayeredMemory", assistant.useLayeredMemory)
        put("enableRecentChatsReference", assistant.enableRecentChatsReference)
        put("enableWebSearch", assistant.enableWebSearch)
        put("enableTimeReminder", assistant.enableTimeReminder)
        put("allowConversationSystemPrompt", assistant.allowConversationSystemPrompt)
        put("allowConversationPromptInjection", assistant.allowConversationPromptInjection)
        put("conversationSystemPromptUsed", assistant.allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank())
        put("systemPromptChars", assistant.systemPrompt.length)
        put("messageTemplateChars", assistant.messageTemplate.length)
        put("presetMessageCount", assistant.presetMessages.size)
        put("enabledRegexCount", assistant.regexes.count { it.enabled })
        put("customHeaderCount", assistant.customHeaders.size)
        put("customBodyCount", assistant.customBodies.size)
        put("mcpServerIds", buildJsonArray {
            assistant.mcpServers.map { it.toString() }.sorted().forEach { add(JsonPrimitive(it)) }
        })
        put("modeInjectionIds", buildJsonArray {
            val ids = if (assistant.allowConversationPromptInjection) conversationModeInjectionIds else assistant.modeInjectionIds
            ids.map { it.toString() }.sorted().forEach { add(JsonPrimitive(it)) }
        })
        put("enabledSkillCount", assistant.enabledSkills.size)
        put("localTools", buildJsonArray {
            assistant.localTools.forEach { tool ->
                add(JsonPrimitive(when (tool) {
                    LocalToolOption.JavascriptEngine -> "javascript_engine"
                    LocalToolOption.TimeInfo -> "time_info"
                    LocalToolOption.Clipboard -> "clipboard"
                    LocalToolOption.AskUser -> "ask_user"
                    LocalToolOption.ScreenTime -> "screen_time"
                    LocalToolOption.Calendar -> "calendar"
                }))
            }
        })
        put("workspaceEnabled", assistant.workspaceId != null)
        put("autoCompressionThresholdTokens", settings.autoCompressionThresholdTokens)
        put("autoCompressionTargetTokens", settings.autoCompressionTargetTokens)
    },
)
