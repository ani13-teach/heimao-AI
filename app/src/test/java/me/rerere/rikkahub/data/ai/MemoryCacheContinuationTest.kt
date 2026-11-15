package me.rerere.rikkahub.data.ai

import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.MemoryMode
import org.junit.Assert.*
import org.junit.Test

class MemoryCacheContinuationTest {
    private val system = UIMessage.system("stable instructions")
    private val history = listOf(UIMessage.user("old question"), UIMessage.assistant("old answer"))
    private val latest = UIMessage.user("current question")

    private fun prompt(resolution: MemorySnapshotResolution, mode: MemoryMode = MemoryMode.ORDINARY): LogicalPrompt =
        buildMemoryGenerationPrompt(
            memoryMode = mode,
            tools = emptyList(),
            stableSystems = listOf(system),
            conversationMessages = history + latest,
            additionalContextMessages = emptyList(),
            memorySnapshot = resolution.snapshot,
            claudeMemoryCacheBlocks = resolution.claudeCacheBlocks,
            memoryDelta = resolution.delta,
            claudeMemoryPatches = resolution.claudePatches,
            appendOnlyMemory = true,
        )

    @Test
    fun `edits creation deletion and recreation preserve the memory base and history`() {
        val snapshots = mutableMapOf<String, MemorySnapshotState>()
        val initial = listOf(AssistantMemory(1, "original"), AssistantMemory(2, "keep"))
        val baseline = prompt(prepareMemorySnapshot(snapshots, "conversation", initial))
        val baseText = baseline.memorySnapshot.single().toText()
        assertTrue(baseText.contains("Memory Base"))
        val revisions = listOf(
            listOf(AssistantMemory(1, "edited"), AssistantMemory(2, "keep")),
            listOf(AssistantMemory(1, "edited"), AssistantMemory(2, "keep"), AssistantMemory(3, "created")),
            listOf(AssistantMemory(2, "keep"), AssistantMemory(3, "created")),
            listOf(AssistantMemory(1, "recreated"), AssistantMemory(2, "keep"), AssistantMemory(3, "created")),
        )
        revisions.forEachIndexed { index, current ->
            val pending = prepareMemorySnapshot(snapshots, "conversation", current)
            val request = prompt(pending)
            assertEquals(baseText, request.memorySnapshot.single().toText())
            assertEquals(index + 1, request.memoryDelta.size)
            assertTrue(request.claudeMemoryDelta.isEmpty())
            assertEquals(history, request.history)
            val prefix = listOf(system.toText(), baseText) + history.map { it.toText() }
            assertEquals(prefix, request.toMessages().take(prefix.size).map { it.toText() })
            assertEquals(listOf(baseText) + history.map { it.toText() },
                request.toProviderMessages(includeSystem = false).take(3).map { it.toText() })
            assertEquals(latest, request.toMessages().last())
            val patches = request.memoryDelta.map { it.toText() }
            patches.forEach { patch -> assertEquals(1, request.toMessages().count { it.toText() == patch }) }
            if (index >= 2) {
                assertTrue(patches[2].contains("\"deleted\""))
                assertTrue(patches[2].contains("1"))
            }
            assertTrue(commitMemorySnapshot(snapshots, pending.commit, current))
            val settled = prompt(prepareMemorySnapshot(snapshots, "conversation", current))
            assertEquals(baseText, settled.memorySnapshot.single().toText())
            assertEquals(patches, settled.memoryDelta.map { it.toText() })
        }
    }

    @Test
    fun `failed request retains the same pending patch and compaction only follows commit`() {
        val snapshots = mutableMapOf<String, MemorySnapshotState>()
        val initial = listOf(AssistantMemory(1, "before"))
        val original = prompt(prepareMemorySnapshot(snapshots, "conversation", initial))
        val current = listOf(AssistantMemory(1, "x".repeat(MEMORY_PATCH_COMPACTION_BYTES)))
        val first = prepareMemorySnapshot(snapshots, "conversation", current)
        val retried = prepareMemorySnapshot(snapshots, "conversation", current)
        assertEquals(original.memorySnapshot.single().toText(), prompt(first).memorySnapshot.single().toText())
        assertEquals(prompt(first).toMessages().map { it.toText() }, prompt(retried).toMessages().map { it.toText() })
        assertEquals(1, prompt(retried).memoryDelta.size)
        assertTrue(commitMemorySnapshot(snapshots, retried.commit, current))
        val after = prompt(prepareMemorySnapshot(snapshots, "conversation", current))
        assertTrue(after.memoryDelta.isEmpty())
        assertTrue(after.memorySnapshot.single().toText().contains("x".repeat(64)))
        assertFalse(after.memorySnapshot.single().toText().contains("before"))
    }

    @Test
    fun `missing snapshot state falls back to complete memory and disabled modes send none`() {
        val current = listOf(AssistantMemory(1, "current"))
        val fallback = prompt(prepareMemorySnapshot(mutableMapOf(), null, current))
        assertEquals(buildMemoryPrompt(current), fallback.memorySnapshot.single().toText())
        assertTrue(fallback.memoryDelta.isEmpty())
        val snapshots = mutableMapOf<String, MemorySnapshotState>()
        prepareMemorySnapshot(snapshots, "conversation", listOf(AssistantMemory(1, "before")))
        val changed = prepareMemorySnapshot(snapshots, "conversation", current)
        for (mode in listOf(MemoryMode.OFF, MemoryMode.LAYERED)) {
            val request = prompt(changed, mode)
            assertTrue(request.memorySnapshot.isEmpty())
            assertTrue(request.memoryDelta.isEmpty())
            assertTrue(request.claudeMemoryDelta.isEmpty())
            assertEquals(listOf(system) + history + latest, request.toMessages())
        }
    }
}
