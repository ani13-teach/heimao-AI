package me.rerere.rikkahub.data.ai

import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.ui.PromptContextEntry
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.MemoryMode
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Test

class SystemPromptTimelineTest {
    private val scope = "assistant:conversation"

    private fun request(
        messages: List<UIMessage>, system: String, memory: MemoryTimeline? = null,
        depth: Map<Int, List<PromptContextEntry>> = emptyMap(),
    ): Pair<PromptContextTimeline, LogicalPrompt> {
        val prepared = preparePromptContextTimeline(messages, emptyList(), emptyList(), scope, depthInjections = depth)
        val projected = listOf(UIMessage.system(system)) + projectPromptContextTimeline(prepared.messages, prepared, memory)
        val state = prepareSystemPromptTimeline(prepared.capture(projected), projected, scope, "")
        val prompt = buildMemoryGenerationPrompt(
            memoryMode = if (memory == null) MemoryMode.OFF else MemoryMode.ORDINARY,
            tools = emptyList(), stableSystems = state.system,
            conversationMessages = state.messages.filter { it.role != me.rerere.ai.core.MessageRole.SYSTEM },
            additionalContextMessages = emptyList(), memorySnapshot = emptyList(), claudeMemoryCacheBlocks = null,
            memoryDelta = emptyList(), claudeMemoryPatches = emptyList(), memoryTimeline = memory,
        )
        return state.timeline to prompt
    }

    private fun next(timeline: PromptContextTimeline) = timeline.messages + UIMessage.assistant("answer") + UIMessage.user("next")

    @Test fun `unchanged configuration is stored once and does not accumulate update messages`() {
        var (timeline, prompt) = request(listOf(UIMessage.user("question")), "original configuration")
        repeat(3) {
            val (continued, after) = request(next(timeline), "original configuration")
            PromptContextWireTestSupport.assertPrefix(prompt, after)
            assertEquals(1, continued.events.size)
            assertFalse(after.toMessages().any { it.role != me.rerere.ai.core.MessageRole.SYSTEM && it.toText().contains("<application_configuration_update>") })
            timeline = continued
            prompt = after
        }
    }

    @Test fun `system workspace directory and rules updates append full replacements across all protocols`() {
        val (first, before) = request(listOf(UIMessage.user("question")), "old system\nCurrent directory: /workspace/a\nAGENTS: rule A")
        val (updated, after) = request(next(first), "new system\nCurrent directory: /workspace/b\nAGENTS: rule B")
        PromptContextWireTestSupport.assertPrefix(before, after)
        assertEquals(before.system, after.system)
        val update = after.toMessages().single { it.role != me.rerere.ai.core.MessageRole.SYSTEM && it.toText().contains("<application_configuration_update>") }
        assertTrue(update.toText().contains("Earlier instructions and directory values are no longer active"))
        assertTrue(update.toText().contains("/workspace/b"))
        assertTrue(update.toText().contains("rule B"))
        val (cleared, empty) = request(next(updated), "")
        PromptContextWireTestSupport.assertPrefix(after, empty)
        assertEquals(3, cleared.events.size)
    }

    @Test fun `restored configuration keeps its original system prefix and update positions`() {
        val (first, _) = request(listOf(UIMessage.user("question")), "one")
        val (changed, prompt) = request(next(first), "two")
        val restored = JsonInstant.decodeFromString<List<UIMessage>>(JsonInstant.encodeToString(changed.messages))
        val (continued, after) = request(restored + UIMessage.assistant("answer") + UIMessage.user("next"), "two")
        PromptContextWireTestSupport.assertPrefix(prompt, after)
        assertEquals(changed.events, continued.events)
    }

    @Test fun `updates after tools stay behind the recorded part boundary as the assistant grows`() {
        val (first, old) = request(listOf(UIMessage.user("question")), "one")
        val tool = UIMessagePart.Tool("call-1", "write", "{}", output = listOf(UIMessagePart.Text("result")))
        val (changed, prompt) = request(first.messages + UIMessage.assistant("").copy(parts = listOf(tool)), "two")
        PromptContextWireTestSupport.assertPrefix(old, prompt)
        val update = changed.events.single { it.event.kind == "system-update" }
        assertEquals(1, update.event.afterPartCount)
        val second = tool.copy(toolCallId = "call-2")
        val growing = changed.messages.dropLast(1) + changed.messages.last().copy(parts = changed.messages.last().parts + second)
        val (continued, after) = request(growing, "two")
        PromptContextWireTestSupport.assertPrefix(prompt, after)
        assertEquals(changed.events, continued.events)
    }

    @Test fun `memory and configuration changes preserve chronological order at the same source boundary`() {
        val initialMemory = prepareMemoryTimeline(listOf(UIMessage.user("question")), listOf(AssistantMemory(1, "memory one")), "memory")
        val (initial, _) = request(initialMemory.messages, "system one", initialMemory)
        val tool = UIMessagePart.Tool("call", "write", "{}", output = listOf(UIMessagePart.Text("result")))
        val memoryTwo = prepareMemoryTimeline(initial.messages + UIMessage.assistant("").copy(parts = listOf(tool)),
            listOf(AssistantMemory(1, "memory two")), "memory")
        val (second, before) = request(memoryTwo.messages, "system two", memoryTwo)
        val memoryThree = prepareMemoryTimeline(second.messages, listOf(AssistantMemory(1, "memory three")), "memory")
        val (_, after) = request(memoryThree.messages, "system three", memoryThree)
        val old = before.toMessages()
        assertEquals(old.map { Triple(it.id, it.role, it.parts) },
            after.toMessages().take(old.size).map { Triple(it.id, it.role, it.parts) })
        val texts = after.toMessages().map { it.toText() }
        assertTrue(texts.indexOfFirst { it.contains("system two") } < texts.indexOfFirst { it.contains("memory three") })
        assertTrue(texts.indexOfFirst { it.contains("memory three") } < texts.indexOfFirst { it.contains("system three") })
    }

    @Test fun `first depth activation after an existing request appends instead of inserting into cached history`() {
        val (first, before) = request(listOf(UIMessage.user("question")), "stable")
        val entry = PromptContextEntry(role = MessageRole.USER, text = "new depth", beforeMessageId = first.messages.first().id)
        val (changed, after) = request(next(first), "stable", depth = mapOf(4 to listOf(entry)))
        PromptContextWireTestSupport.assertPrefix(before, after)
        val event = changed.events.single { it.event.kind == "depth-injection:4" }.event
        assertNull(event.entries.single().beforeMessageId)
        assertEquals(1, after.toMessages().count { it.toText().contains("new depth") })
    }

    @Test fun `first depth activation during a tool continuation stays behind the tool boundary`() {
        val (first, before) = request(listOf(UIMessage.user("question")), "stable")
        val tool = UIMessagePart.Tool("call", "write", "{}", output = listOf(UIMessagePart.Text("result")))
        val source = first.messages + UIMessage.assistant("").copy(parts = listOf(tool))
        val entry = PromptContextEntry(role = MessageRole.USER, text = "new depth", beforeMessageId = first.messages.first().id)
        val (changed, after) = request(source, "stable", depth = mapOf(4 to listOf(entry)))
        PromptContextWireTestSupport.assertPrefix(before, after)
        val event = changed.events.single { it.event.kind == "depth-injection:4" }.event
        assertEquals(1, event.afterPartCount)
        assertNull(event.entries.single().beforeMessageId)
    }

    @Test fun `edited source starts a new valid system snapshot`() {
        val (first, _) = request(listOf(UIMessage.user("question")), "old configuration")
        val edited = first.messages.map { it.copy(parts = listOf(UIMessagePart.Text("edited"))) }
        val (_, prompt) = request(edited, "current configuration")
        assertTrue(prompt.system.single().toText().contains("current configuration"))
        assertFalse(prompt.system.single().toText().contains("old configuration"))
    }
}
