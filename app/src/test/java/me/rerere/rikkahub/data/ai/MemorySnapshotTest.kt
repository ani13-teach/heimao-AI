package me.rerere.rikkahub.data.ai

import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.*
import org.junit.Test

class MemorySnapshotTest {
    private val scope = "conversation:assistant:private"
    private fun memory(id: Int, text: String) = AssistantMemory(id = id, content = text)
    private fun prepare(messages: List<UIMessage>, memories: List<AssistantMemory>, key: String = "") =
        prepareMemoryTimeline(messages, memories, scope, key)
    private fun effective(timeline: MemoryTimeline): Map<Int, String> {
        val values = timeline.base.base!!.associate { it.id to it.content }.toMutableMap()
        timeline.patches.forEach { (_, patch) ->
            patch.deleted.forEach(values::remove)
            patch.upsert.forEach { values[it.id] = it.content }
        }
        return values
    }

    @Test fun `edit delete and recreation apply in order without rewriting base`() {
        var timeline = prepare(listOf(UIMessage.user("question")), listOf(memory(1, "old"), memory(2, "keep")))
        val base = timeline.base
        val revisions = listOf(listOf(memory(1, "new"), memory(2, "keep")), listOf(memory(2, "keep")),
            listOf(memory(1, "recreated"), memory(2, "keep")))
        revisions.forEachIndexed { i, current ->
            timeline = prepare(timeline.messages + UIMessage.assistant("step $i"), current)
            assertEquals(base, timeline.base)
            assertEquals(i + 1, timeline.patches.size)
            assertEquals(current.associate { it.id to it.content }, effective(timeline))
            assertEquals(timeline, prepare(timeline.messages, current))
        }
        assertEquals(listOf(1), timeline.patches[1].event.deleted)
        assertTrue(timeline.patches[1].event.text.contains("tombstones"))
        assertTrue(timeline.base.text.contains("Do not recreate deleted memories from earlier context"))
        assertTrue(timeline.patches[1].event.text.contains("only when the user newly requests it"))
        assertEquals(listOf("new"), timeline.patches[0].event.upsert.map { it.content })
    }

    @Test fun `large and repeated edits never compact memory on their own`() {
        var timeline = prepare(listOf(UIMessage.user("question")), listOf(memory(1, "base")))
        val base = timeline.base
        repeat(30) { i ->
            timeline = prepare(timeline.messages + UIMessage.assistant("step $i"),
                listOf(memory(1, "$i" + "x".repeat(8192))))
        }
        assertEquals(base, timeline.base)
        assertEquals(30, timeline.patches.size)
        assertTrue(timeline.patches.sumOf { it.event.text.toByteArray().size } > 4 * 1024)
    }

    @Test fun `empty baseline stays fixed when first memory is created`() {
        val initial = prepare(listOf(UIMessage.user("question")), emptyList())
        val created = prepare(initial.messages + UIMessage.assistant("created"), listOf(memory(1, "first")))
        assertEquals(initial.base, created.base)
        assertTrue(created.base.base!!.isEmpty())
        assertEquals(mapOf(1 to "first"), effective(created))
        assertEquals(1, created.patches.size)
    }

    @Test fun `storage round trip preserves event identities order and retry request`() {
        val initial = prepare(listOf(UIMessage.user("question")), listOf(memory(1, "old")))
        val candidate = prepare(initial.messages + UIMessage.assistant("result"), listOf(memory(1, "new")))
        val restored = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(candidate.messages))
        val retry = prepare(restored, listOf(memory(1, "new")))
        assertEquals(candidate.base, retry.base)
        assertEquals(candidate.patches, retry.patches)
        assertEquals(projectMemoryTimeline(candidate.messages, candidate).map { it.role to it.parts },
            projectMemoryTimeline(retry.messages, retry).map { it.role to it.parts })
        assertEquals(1, retry.patches.size)
    }

    @Test fun `discarded candidate does not advance memory and persisted candidate is not duplicated`() {
        val initial = prepare(listOf(UIMessage.user("question")), listOf(memory(1, "old")))
        val failed = prepare(initial.messages, listOf(memory(1, "new")))
        val retried = prepare(initial.messages, listOf(memory(1, "new")))
        assertEquals(failed.patches.map { it.event.text }, retried.patches.map { it.event.text })
        assertTrue(initial.patches.isEmpty())
        assertEquals(mapOf(1 to "old"), effective(initial))
        assertEquals(failed, prepare(failed.messages, listOf(memory(1, "new"))))
    }

    @Test fun `scope and context compaction create independent baselines`() {
        val initial = prepare(listOf(UIMessage.user("question")), listOf(memory(1, "old")))
        val edited = prepare(initial.messages + UIMessage.assistant("edited"), listOf(memory(1, "new")))
        val compacted = prepare(edited.messages, listOf(memory(1, "new")), "summary-id")
        assertNotEquals(initial.base.id, compacted.base.id)
        assertEquals(mapOf(1 to "new"), effective(compacted))
        assertTrue(compacted.patches.isEmpty())
        assertEquals(compacted.base, prepare(compacted.messages, listOf(memory(1, "new")), "summary-id").base)
        val other = prepareMemoryTimeline(edited.messages, listOf(memory(2, "other scope")), "other", "")
        assertTrue(other.patches.isEmpty())
        assertEquals(listOf("other scope"), other.base.base!!.map { it.content })
        assertEquals(edited, prepare(edited.messages, listOf(memory(1, "new"))))
    }

    @Test fun `editing a branch invalidates only revisions anchored to changed content`() {
        val question = UIMessage.user("question")
        val initial = prepare(listOf(question), listOf(memory(1, "base")))
        val firstBranch = initial.messages + UIMessage.assistant("branch A")
        val edited = prepare(firstBranch, listOf(memory(1, "from A")))
        val replaced = edited.messages.dropLast(1) + edited.messages.last().copy(parts = listOf(UIMessagePart.Text("branch B")))
        val branch = prepare(replaced, listOf(memory(1, "current")))
        assertEquals(initial.base, branch.base)
        assertEquals(1, branch.patches.size)
        assertEquals(mapOf(1 to "current"), effective(branch))
        assertFalse(branch.patches.single().event.text.contains("from A"))
    }

    @Test fun `new memory payloads are compact and preserve content and ID order`() {
        val content = "  保留空格、\"引号\"和换行\nsecond line  "
        val memories = listOf(memory(8, content), memory(2, "keep"))
        fun payload(prompt: String): String = prompt.lineSequence().last { it.startsWith("[") || it.startsWith("{") }
        val base = payload(buildMemoryBasePrompt(memories))
        val baseJson = Json.parseToJsonElement(base).jsonArray
        assertEquals(listOf(2, 8), baseJson.map { it.jsonObject.getValue("id").jsonPrimitive.int })
        assertEquals(content, baseJson.last().jsonObject.getValue("content").jsonPrimitive.content)
        assertEquals(base, baseJson.toString())
        val patch = payload(buildMemoryPatchPrompt(memories, listOf(6, 1)))
        val patchJson = Json.parseToJsonElement(patch).jsonObject
        assertEquals(listOf(1, 6), patchJson.getValue("deleted").jsonArray.map { it.jsonPrimitive.int })
        assertEquals(baseJson, patchJson.getValue("upsert"))
        assertEquals(patch, patchJson.toString())
        assertEquals(memories.map { it.content }, Json.parseToJsonElement(payload(buildMemoryPrompt(memories)))
            .jsonArray.map { it.jsonObject.getValue("content").jsonPrimitive.content })
    }

    @Test fun `metadata-only edits preserve base without appending a revision`() {
        val initial = prepare(listOf(UIMessage.user("question")), listOf(memory(1, "same")))
        val updated = prepare(initial.messages, listOf(memory(1, "same").copy(title = "changed", tags = listOf("tag"))))
        assertEquals(initial, updated)
    }
}
