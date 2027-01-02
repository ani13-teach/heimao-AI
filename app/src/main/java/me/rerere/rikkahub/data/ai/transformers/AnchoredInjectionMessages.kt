package me.rerere.rikkahub.data.ai.transformers

import me.rerere.ai.ui.PromptContextEntry
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.InjectionPosition

internal data class AnchoredInjections(
    val bottom: List<UIMessage> = emptyList(),
    val depth: Map<Int, List<PromptContextEntry>> = emptyMap(),
)

internal suspend fun anchoredInjectionMessages(
    ctx: TransformerContext,
    messages: List<UIMessage>,
    transformers: List<MessageTransformer>,
): AnchoredInjections {
    if (PromptInjectionTransformer !in transformers) return AnchoredInjections()
    val selected = collectInjections(ctx.assistant, ctx.settings.modeInjections, ctx.conversationModeInjectionIds)
        .sortedByDescending { it.priority }
    val dynamic = selected.filter { it.position in setOf(InjectionPosition.BOTTOM_OF_CHAT, InjectionPosition.AT_DEPTH) }
    val resolved = if (dynamic.isNotEmpty() && PlaceholderTransformer in transformers) {
        PlaceholderTransformer.transform(ctx, dynamic.map { UIMessage.user(it.content).copy(id = it.id) }).associateBy { it.id }
    } else emptyMap()
    val injections = selected.map { injection -> resolved[injection.id]?.let { injection.copy(content = it.toText()) } ?: injection }
    val bottom = createMergedInjectionMessages(injections.filter { it.position == InjectionPosition.BOTTOM_OF_CHAT })
    val timed = if (ctx.assistant.enableTimeReminder && TimeReminderTransformer in transformers) applyTimeReminder(messages) else messages
    var projected = applyInjections(timed, injections.filter { it.position != InjectionPosition.AT_DEPTH }.groupBy { it.position })
    val depths = injections.filter { it.position == InjectionPosition.AT_DEPTH }.groupBy { it.injectDepth }
    val result = linkedMapOf<Int, List<PromptContextEntry>>()
    for (depth in depths.keys.sortedDescending()) {
        val existing = projected.map { it.id }.toSet()
        projected = applyInjections(projected, mapOf(InjectionPosition.AT_DEPTH to depths.getValue(depth)))
        result[depth] = projected.mapIndexedNotNull { index, message ->
            if (message.id in existing) null else {
                val target = projected.drop(index + 1).firstOrNull { !it.isSynthetic }
                    ?: messages.lastOrNull { !it.isSynthetic }
                PromptContextEntry(id = message.id, role = message.role, text = message.toText(), beforeMessageId = target?.id)
            }
        }
    }
    return AnchoredInjections(bottom, result)
}
