package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.chatVideoSources
import me.rerere.rikkahub.data.ai.tools.projectChatVideoContext
import me.rerere.rikkahub.data.model.AssistantMemory
import org.junit.Assert.*
import org.junit.Test

class VideoContextIntegrationTest {
    @Test fun `video handles remain resolvable when memory patches split a source message`() {
        val first = prepareMemoryTimeline(listOf(UIMessage.user("earlier")), emptyList(), "scope")
        val current = UIMessage.assistant("prefix")
        val memories = listOf(AssistantMemory(id = 1, content = "updated fact"))
        val anchored = prepareMemoryTimeline(first.messages + current, memories, "scope")
        val extended = anchored.messages.dropLast(1) + anchored.messages.last().copy(
            parts = anchored.messages.last().parts + UIMessagePart.Video("file:///upload/recording.mp4"),
        )
        val timeline = prepareMemoryTimeline(extended, memories, "scope")
        val source = chatVideoSources(extended).single()
        val projected = projectMemoryTimeline(projectChatVideoContext(extended, true), timeline)
        val handle = projected.flatMap { it.parts }.filterIsInstance<UIMessagePart.Text>().first { it.text.contains("video_id") }
        assertEquals(source.id, Json.parseToJsonElement(handle.text).jsonObject["video_id"]!!.jsonPrimitive.content)
        assertEquals(source, chatVideoSources(extended).single())
        assertTrue(projected.size > extended.size)
    }

    @Test fun `compacted videos remain queryable from originals while recent video projection stays stable`() = runBlocking {
        val old = UIMessage.user("x".repeat(20_000)).copy(parts = listOf(
            UIMessagePart.Text("x".repeat(20_000)), UIMessagePart.Video("file:///upload/old.mp4"),
        ))
        val current = UIMessage.user("inspect the earlier video")
        val originals = listOf(old, UIMessage.assistant("old answer"), UIMessage.user("recent"), UIMessage.assistant("answer"), current)
        val conversation = me.rerere.rikkahub.data.model.Conversation(
            assistantId = kotlin.uuid.Uuid.random(),
            messageNodes = originals.map { me.rerere.rikkahub.data.model.MessageNode.of(it) },
        )
        val prompt = me.rerere.ai.provider.LogicalPrompt.fromMessages(projectChatVideoContext(originals, true))
        val compacted = compactContextBlocks(prompt, conversation, originals, emptyList(), estimatePromptTokens(prompt), 300) { _, _ ->
            "Earlier recording is available through list_chat_videos"
        }
        assertTrue(compacted.blocks.isNotEmpty())
        val sent = transformContextBlockInput(originals, compacted.activeBlocks) { projectChatVideoContext(it, true) }
        assertFalse(sent.any { it.id == old.id })
        assertEquals(old.parts[1], originals.first().parts[1])
        assertEquals("file:///upload/old.mp4", chatVideoSources(originals).single().url)
        assertEquals(current, sent.last())
    }
}
