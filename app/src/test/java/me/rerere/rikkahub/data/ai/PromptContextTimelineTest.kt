package me.rerere.rikkahub.data.ai

import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.ui.PromptContextEntry
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.utils.JsonInstant
import me.rerere.rikkahub.data.ai.transformers.applyTimeReminder
import me.rerere.rikkahub.data.model.MemoryMode
import org.junit.Assert.*
import org.junit.Test

class PromptContextTimelineTest {
    private val scope = "assistant:conversation"
    private val bottom = listOf(UIMessage.user("bottom instructions"))
    private val reference = listOf(UIMessage.user("quoted historical data"))

    private fun request(
        originals: List<UIMessage>,
        bottom: List<UIMessage> = this.bottom,
        reference: List<UIMessage> = this.reference,
        scope: String = this.scope,
        contextKey: String = "",
        withTime: Boolean = false,
        depth: Map<Int, List<PromptContextEntry>> = emptyMap(),
        transform: (UIMessage) -> UIMessage = { it },
    ): Pair<PromptContextTimeline, LogicalPrompt> {
        val timeline = preparePromptContextTimeline(originals, bottom, reference, scope, contextKey, depth)
        val projected = projectPromptContextTimeline(timeline.messages, timeline)
        val timed = if (withTime) applyTimeReminder(projected) else projected
        val transformed = timed.map(transform).map { timeline.immutableMessages[it.id] ?: it }
        val captured = timeline.capture(transformed)
        val prompt = buildMemoryGenerationPrompt(
            memoryMode = MemoryMode.OFF, tools = emptyList(), stableSystems = listOf(UIMessage.system("stable")),
            conversationMessages = transformed, additionalContextMessages = emptyList(), memorySnapshot = emptyList(),
            claudeMemoryCacheBlocks = null, memoryDelta = emptyList(), claudeMemoryPatches = emptyList(),
        )
        return captured to prompt
    }

    private fun next(timeline: PromptContextTimeline) = timeline.messages + UIMessage.assistant("answer") + UIMessage.user("next")

    @Test fun `unchanged bottom and reference are each injected once across successive turns`() {
        var (timeline, previous) = request(listOf(UIMessage.user("question")))
        repeat(4) {
            val (updated, current) = request(next(timeline), bottom.map { UIMessage.user(it.toText()) }, reference.map { UIMessage.user(it.toText()) })
            PromptContextWireTestSupport.assertPrefix(previous, current)
            assertEquals(1, current.toMessages().count { it.toText() == "bottom instructions" })
            assertEquals(1, current.toMessages().count { it.toText() == "quoted historical data" })
            assertEquals(2, updated.events.size)
            timeline = updated
            previous = current
        }
    }

    @Test fun `updates and removals append explicit replacements without rewriting older input`() {
        val (first, oldPrompt) = request(listOf(UIMessage.user("question")))
        val (updated, newPrompt) = request(next(first), listOf(UIMessage.assistant("new bottom")), listOf(UIMessage.user("new reference")))
        PromptContextWireTestSupport.assertPrefix(oldPrompt, newPrompt)
        assertTrue(newPrompt.toMessages().any { it.toText().contains("replace all earlier") })
        assertTrue(newPrompt.toMessages().any { it.toText().contains("new reference") })
        val (cleared, clearedPrompt) = request(next(updated), emptyList(), emptyList())
        PromptContextWireTestSupport.assertPrefix(newPrompt, clearedPrompt)
        assertTrue(clearedPrompt.toMessages().any { it.toText().contains("no longer active") })
        assertTrue(clearedPrompt.toMessages().any { it.toText().contains("have been cleared") })
        val (unchanged, continued) = request(next(cleared), emptyList(), emptyList())
        PromptContextWireTestSupport.assertPrefix(clearedPrompt, continued)
        assertEquals(cleared.events.size, unchanged.events.size)
    }

    @Test fun `tool continuations do not move or duplicate snapshots`() {
        val (first, oldPrompt) = request(listOf(UIMessage.user("question")))
        val tool = UIMessagePart.Tool("call", "read", "{}", output = listOf(UIMessagePart.Text("result")))
        val (continued, prompt) = request(first.messages + UIMessage.assistant("").copy(parts = listOf(tool)))
        PromptContextWireTestSupport.assertPrefix(oldPrompt, prompt)
        assertEquals(first.events, continued.events)
        assertEquals("question", prompt.latestUser!!.toText())
        assertEquals(1, prompt.currentToolLoop.size)
    }

    @Test fun `serialization restores immutable snapshots instead of reinjecting them`() {
        val (first, prompt) = request(listOf(UIMessage.user("question")))
        val restored = JsonInstant.decodeFromString<List<UIMessage>>(JsonInstant.encodeToString(first.messages))
        val (continued, after) = request(restored + UIMessage.assistant("answer") + UIMessage.user("next"))
        PromptContextWireTestSupport.assertPrefix(prompt, after)
        assertEquals(first.events, continued.events)
        assertFalse(continued.messages.any { it.isSynthetic })
    }

    @Test fun `rendered injection text is frozen and not transformed again`() {
        val dynamic = listOf(UIMessage.user("{{value}}"))
        val (first, old) = request(listOf(UIMessage.user("question")), dynamic, transform = {
            it.copy(parts = listOf(UIMessagePart.Text(it.toText().replace("{{value}}", "first value"))))
        })
        val (continued, current) = request(next(first), dynamic, transform = {
            it.copy(parts = listOf(UIMessagePart.Text(it.toText().replace("first value", "rewritten value"))))
        })
        PromptContextWireTestSupport.assertPrefix(old, current)
        assertEquals(first.events, continued.events)
        assertTrue(current.toMessages().any { it.toText() == "first value" })
    }

    @Test fun `editing original content invalidates dependent snapshots`() {
        val (first, _) = request(listOf(UIMessage.user("question")))
        val changed = first.messages.map { it.copy(parts = listOf(UIMessagePart.Text("edited"))) }
        val (updated, prompt) = request(changed, listOf(UIMessage.user("current bottom")), listOf(UIMessage.user("current reference")))
        assertFalse(updated.events.any { it in first.events })
        assertFalse(prompt.toMessages().any { it.toText() == "bottom instructions" })
        assertTrue(prompt.toMessages().any { it.toText() == "current reference" })
    }

    @Test fun `another branch or conversation never reuses invalid snapshots`() {
        val (first, _) = request(listOf(UIMessage.user("question")))
        val (_, other) = request(first.messages, emptyList(), emptyList(), scope = "other")
        assertFalse(other.toMessages().any { it.toText() == "bottom instructions" })
        val branch = listOf(UIMessage.user("new prefix")) + first.messages
        val (_, branched) = request(branch, listOf(UIMessage.user("branch bottom")), emptyList())
        assertFalse(branched.toMessages().any { it.toText() == "bottom instructions" })
    }

    @Test fun `compaction establishes current snapshots in the new context`() {
        val (first, _) = request(listOf(UIMessage.user("question")))
        val (reset, prompt) = request(next(first), contextKey = "new context block")
        assertEquals(2, reset.events.size)
        assertTrue(reset.events.all { it.event.contextKey == "new context block" })
        assertEquals(1, prompt.toMessages().count { it.toText() == "quoted historical data" })
    }

    @Test fun `time reminders and anchored context retain the existing wire prefix together`() {
        val (first, prompt) = request(listOf(UIMessage.user("question")), withTime = true)
        val (continued, after) = request(next(first), withTime = true)
        PromptContextWireTestSupport.assertPrefix(prompt, after)
        assertEquals(first.events, continued.events)
        assertEquals(1, after.toMessages().count { it.toText().contains("<time_reminder>") })
    }

    @Test fun `missing pending injection stops capture rather than losing its snapshot`() {
        val pending = preparePromptContextTimeline(listOf(UIMessage.user("question")), bottom, reference, scope)
        assertThrows(IllegalStateException::class.java) { pending.capture(pending.messages) }
    }

    @Test fun `unchanged depth injection remains at its first anchor instead of moving`() {
        val firstUser = UIMessage.user("first")
        val answer = UIMessage.assistant("earlier answer")
        val sources = listOf(firstUser, answer, UIMessage.user("question"))
        val initial = mapOf(2 to listOf(PromptContextEntry(role = MessageRole.USER, text = "depth instructions", beforeMessageId = answer.id)))
        val (first, prompt) = request(sources, depth = initial)
        val shifted = mapOf(2 to listOf(PromptContextEntry(role = MessageRole.USER, text = "depth instructions", beforeMessageId = first.messages.last().id)))
        val (continued, after) = request(next(first), depth = shifted)
        PromptContextWireTestSupport.assertPrefix(prompt, after)
        assertEquals(first.events, continued.events)
        assertEquals(1, after.toMessages().count { it.toText() == "depth instructions" })
        assertTrue(after.toMessages().indexOfFirst { it.toText() == "depth instructions" } < after.toMessages().indexOfFirst { it.id == answer.id })
    }

    @Test fun `depth updates and disabling append without rewriting the earlier anchor`() {
        val source = UIMessage.user("question")
        val original = mapOf(1 to listOf(PromptContextEntry(role = MessageRole.USER, text = "old depth", beforeMessageId = source.id)))
        val (first, prompt) = request(listOf(source), depth = original)
        val changed = mapOf(1 to listOf(PromptContextEntry(role = MessageRole.ASSISTANT, text = "new depth", beforeMessageId = source.id)))
        val (updated, after) = request(next(first), depth = changed)
        PromptContextWireTestSupport.assertPrefix(prompt, after)
        val (_, cleared) = request(next(updated), depth = emptyMap())
        PromptContextWireTestSupport.assertPrefix(after, cleared)
        assertTrue(cleared.toMessages().any { it.toText().contains("depth-1 instructions are no longer active") })
    }

    @Test fun `changed depth anchor is rebuilt after tool results without splitting the pending loop`() {
        val user = UIMessage.user("question")
        val response = UIMessage.assistant("partial")
        val depths = mapOf(1 to listOf(PromptContextEntry(role = MessageRole.USER, text = "depth", beforeMessageId = response.id)))
        val (first, _) = request(listOf(user, response), depth = depths)
        val tool = UIMessagePart.Tool("call", "read", "{}", output = listOf(UIMessagePart.Text("result")))
        val changed = first.messages.dropLast(1) + response.copy(parts = response.parts + tool)
        val safe = mapOf(1 to listOf(PromptContextEntry(role = MessageRole.USER, text = "depth", beforeMessageId = user.id)))
        val (updated, prompt) = request(changed, depth = safe)
        assertFalse(updated.events.any { it.event.kind.startsWith("depth-injection:") && it in first.events })
        val rebuilt = updated.events.single { it.event.kind.startsWith("depth-injection:") }
        assertEquals(response.id, rebuilt.messageId)
        assertEquals(2, rebuilt.event.afterPartCount)
        assertNull(rebuilt.event.entries.single().beforeMessageId)
        val rendered = prompt.toMessages()
        val toolIndex = rendered.indexOfFirst { message -> message.parts.any { it is UIMessagePart.Tool } }
        assertTrue(toolIndex >= 0)
        assertTrue(rendered.indexOfFirst { it.toText().contains("earlier depth-1 injections") } > toolIndex)
    }

    @Test fun `no active context leaves originals unchanged`() {
        val originals = listOf(UIMessage.user("question"))
        val timeline = preparePromptContextTimeline(originals, emptyList(), emptyList(), scope)
        assertSame(originals, timeline.messages)
        assertTrue(timeline.events.isEmpty())
    }
}
