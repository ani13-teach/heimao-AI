package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.MEMORY_TOOL_NAMES
import me.rerere.rikkahub.data.ai.tools.buildMemoryTools
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.*
import me.rerere.rikkahub.data.repository.MemoryRepository
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy

class MemoryIsolationTest {
    private val memory = AssistantMemory(
        id = 12, content = "ordinary body", title = "PRIVATE TITLE", category = "PRIVATE CATEGORY",
        updated = "2026-08-20", confidenceFlags = listOf("PRIVATE CONFIDENCE"),
        tags = listOf("PRIVATE TAG"), product = "PRIVATE PRODUCT", status = "archived",
    )
    private val fullRecord = Json { encodeDefaults = true }.encodeToJsonElement(memory).jsonObject
    private val input = buildJsonObject {
        put("action", "edit"); put("id", 12); put("content", "ordinary body")
        put("title", "PRIVATE TITLE"); put("updated", "2026-08-20")
    }
    private fun tool(name: String = "memory_tool") = UIMessagePart.Tool(
        toolCallId = "call", toolName = name, input = input.toString(),
        output = listOf(UIMessagePart.Text(fullRecord.toString())), metadata = fullRecord,
    )
    private fun message(part: UIMessagePart) = UIMessage.assistant("").copy(parts = listOf(part))

    private fun prompt(mode: MemoryMode, messages: List<UIMessage>, tools: List<Tool> = emptyList()) =
        buildMemoryGenerationPrompt(
            memoryMode = mode, tools = tools, stableSystems = emptyList(), conversationMessages = messages,
            additionalContextMessages = messages, memorySnapshot = listOf(memory),
            claudeMemoryCacheBlocks = null, memoryDelta = emptyList(), claudeMemoryPatches = emptyList(),
        )

    @Test fun `ordinary create and edit results contain only id and body`() = runBlocking {
        val memoryTool = buildMemoryTools({ memory }, { _, _ -> memory }, {}).single()
        for (action in listOf("create", "edit")) {
            val output = memoryTool.execute(JsonObject(input + ("action" to JsonPrimitive(action))))
            val payload = Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject
            assertEquals(setOf("id", "content"), payload.keys)
            assertEquals(12, payload.getValue("id").jsonPrimitive.int)
            assertEquals(memory.content, payload.getValue("content").jsonPrimitive.content)
        }
        assertEquals(setOf("action", "id", "content"), (memoryTool.parameters() as me.rerere.ai.core.InputSchema.Obj).properties.keys)
    }

    @Test fun `ordinary snapshots base and patches never include layered metadata`() {
        for (text in listOf(buildMemoryPrompt(listOf(memory)), buildMemoryBasePrompt(listOf(memory)),
            buildMemoryPatchPrompt(listOf(memory), listOf(7)))) {
            assertTrue(text.contains("ordinary body"))
            assertFalse(text.contains("PRIVATE"))
            assertFalse(text.contains("2026-08-20"))
            assertFalse(text.contains("archived"))
        }
    }

    @Test fun `mode filters tool definitions and historical calls in every request section`() {
        val external = Tool(name = "external", description = "external", execute = { emptyList() })
        val definitions = MEMORY_TOOL_NAMES.map { Tool(name = it, description = it, execute = { emptyList() }) } + external
        val parts = MEMORY_TOOL_NAMES.map { tool(it) } + UIMessagePart.Text("business answer")
        val original = UIMessage.assistant("").copy(parts = parts)
        val question = UIMessage.user("question")
        for (mode in MemoryMode.entries) {
            val result = prompt(mode, listOf(original, question, original.copy(id = kotlin.uuid.Uuid.random())), definitions)
            assertEquals(mode.toolNames + "external", result.tools.map { it.name }.toSet())
            for (requestMessage in result.history + result.currentToolLoop + result.transientContext) {
                if (requestMessage.role == me.rerere.ai.core.MessageRole.USER) continue
                assertEquals(mode.toolNames, requestMessage.getTools().map { it.toolName }.toSet())
                assertTrue(requestMessage.toText().contains("business answer"))
                assertFalse(Json.encodeToString(requestMessage.parts).contains("PRIVATE"))
            }
        }
        assertEquals(parts, original.parts)
        assertEquals(fullRecord.toString(), (original.getTools().first().output.single() as UIMessagePart.Text).text)
    }

    @Suppress("DEPRECATION")
    @Test fun `ordinary history strips metadata from modern and legacy tool formats`() {
        val original = message(tool()).copy(parts = listOf(
            tool(),
            UIMessagePart.ToolCall("legacy", "memory_tool", input.toString(), metadata = fullRecord),
            UIMessagePart.ToolResult("legacy", "memory_tool", fullRecord, input, metadata = fullRecord),
            UIMessagePart.ServerTool("server", "memory_tool", input, fullRecord,
                me.rerere.ai.ui.ServerToolStatus.COMPLETED, fullRecord),
        ))
        val result = projectMemoryMessages(listOf(original), MemoryMode.ORDINARY).single()
        val text = Json.encodeToString(result.parts)
        assertTrue(text.contains("ordinary body"))
        assertFalse(text.contains("PRIVATE"))
        assertFalse(text.contains("2026-08-20"))
        assertTrue(result.parts.all { it.metadata == null })
        assertTrue(projectMemoryMessages(listOf(original), MemoryMode.OFF).single().parts.isEmpty())
        assertTrue(Json.encodeToString(original.parts).contains("PRIVATE"))
    }

    @Test fun `malformed historical memory output does not pass through verbatim`() {
        val original = message(tool().copy(output = listOf(UIMessagePart.Text("PRIVATE invalid output"))))
        val result = projectMemoryMessages(listOf(original), MemoryMode.ORDINARY).single().getTools().single()
        val payload = Json.parseToJsonElement((result.output.single() as UIMessagePart.Text).text).jsonObject
        assertFalse(payload.getValue("success").jsonPrimitive.boolean)
        assertFalse(payload.toString().contains("PRIVATE"))
    }

    @Test fun `existing memory rows keep their body and metadata when read through ordinary memory`() = runBlocking {
        val legacy = MemoryEntity(
            id = 12, assistantId = "a", content = "existing instructions", title = "existing title",
            category = "SOP", updated = "2026-08-20", confidenceFlags = "[\"verified\"]",
            tags = "[\"project\"]", product = "device", status = "active",
        )
        val dao = Proxy.newProxyInstance(MemoryDAO::class.java.classLoader, arrayOf(MemoryDAO::class.java)) { _, method, args ->
            when (method.name) {
                "getMemoriesOfAssistant", "getMemoriesOfAssistantForPrompt" -> {
                    assertEquals("a", args!![0])
                    listOf(legacy)
                }
                else -> error("Unexpected DAO call: ${method.name}")
            }
        } as MemoryDAO
        val repo = MemoryRepository(dao)
        val saved = repo.getMemoriesOfAssistant("a").single()
        assertEquals(legacy.content, saved.content)
        assertEquals(legacy.title, saved.title)
        assertEquals(listOf("verified"), saved.confidenceFlags)
        assertEquals(listOf("project"), saved.tags)
        assertEquals("device", saved.product)
        assertEquals(listOf(AssistantMemory(id = 12, content = legacy.content)), repo.getMemoriesOfAssistantForPrompt("a"))
    }

    @Test fun `ordinary updates and deletes reject other assistant and global records`() = runBlocking {
        val own = MemoryEntity(id = 12, assistantId = "a", content = "before", title = "PRIVATE TITLE")
        val global = own.copy(id = 13, assistantId = MemoryRepository.GLOBAL_MEMORY_ID)
        val rows = mutableMapOf(12 to own, 13 to global)
        var writes = 0
        val dao = Proxy.newProxyInstance(MemoryDAO::class.java.classLoader, arrayOf(MemoryDAO::class.java)) { _, method, args ->
            when (method.name) {
                "getMemoryById" -> rows[args!![0] as Int]
                "updateMemory" -> { val row = args!![0] as MemoryEntity; rows[row.id] = row; writes++; Unit }
                "deleteMemory" -> { rows.remove(args!![0] as Int); writes++; Unit }
                else -> error("Unexpected DAO call: ${method.name}")
            }
        } as MemoryDAO
        val repo = MemoryRepository(dao)
        for ((scope, id) in listOf("b" to 12, "a" to 13, MemoryRepository.GLOBAL_MEMORY_ID to 12)) {
            assertTrue(runCatching { repo.updateContent(id, "bad", scope) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { repo.deleteMemory(id, scope) }.exceptionOrNull() is IllegalArgumentException)
        }
        assertEquals(0, writes)
        assertEquals(own, rows[12])
        assertEquals(global, rows[13])
        assertEquals("after", repo.updateContent(12, "after", "a").content)
        assertEquals("PRIVATE TITLE", rows.getValue(12).title)
        repo.deleteMemory(13, MemoryRepository.GLOBAL_MEMORY_ID)
        assertFalse(rows.containsKey(13))
        val memoryTool = buildMemoryTools({ error("unexpected create") }, { _, _ -> error("unexpected edit") },
            { id -> repo.deleteMemory(id, "a") }).single()
        val deletion = buildJsonObject { put("action", "delete"); put("id", 12) }
        val output = memoryTool.execute(deletion)
        assertFalse(rows.containsKey(12))
        val payload = Json.parseToJsonElement((output.single() as UIMessagePart.Text).text).jsonObject
        assertEquals(setOf("success", "id"), payload.keys)
        assertTrue(payload.getValue("success").jsonPrimitive.boolean)
        assertEquals(12, payload.getValue("id").jsonPrimitive.int)
        assertNotNull(runCatching { memoryTool.execute(deletion) }.exceptionOrNull())
    }

    @Test fun `switching modes rejects unsafe saved summaries and rebuilds from business messages`() = runBlocking {
        val originals = listOf(
            UIMessage.user("business request " + "x".repeat(6000)),
            message(tool("memory_read")).copy(parts = listOf(UIMessagePart.Text("business answer"), tool("memory_read"))),
            UIMessage.user("recent question"), UIMessage.assistant("recent answer"), UIMessage.user("current question"),
        )
        val conversation = Conversation(assistantId = kotlin.uuid.Uuid.random(), messageNodes = originals.map { MessageNode.of(it) })
        val old = ContextBlock(
            conversationId = conversation.id, assistantId = conversation.assistantId,
            sources = conversation.messageNodes.take(2).map { ContextBlockSource(it.id, it.messages.single().id) },
            sourceHash = contextSourceHash(originals.take(2)), prefixHash = contextSourceHash(originals.take(2)),
            summary = "PRIVATE SAVED SUMMARY", formatVersion = 2,
        )
        suspend fun build(blocks: List<ContextBlock>): LogicalPrompt = LogicalPrompt.fromMessages(
            projectMemoryMessages(projectContextBlocks(originals, blocks), MemoryMode.ORDINARY),
        )
        assertTrue(memorySafeContextBlocks(originals, listOf(old), MemoryMode.ORDINARY).isEmpty())
        var summaries = 0
        val result = prepareContextBlockPrompt(
            conversation, originals, listOf(old), estimatePromptTokens(build(emptyList())),
            buildPrompt = ::build,
            compactPrompt = { request, blocks ->
                assertTrue(blocks.isEmpty())
                assertFalse(request.toMessages().any { it.toText().contains("PRIVATE") })
                compactContextBlocks(request, conversation, originals, blocks, estimatePromptTokens(request), 400) { source, _ ->
                    summaries++
                    assertTrue(source.contains("business request"))
                    assertTrue(source.contains("business answer"))
                    assertFalse(source.contains("PRIVATE"))
                    assertFalse(source.contains("memory_read"))
                    "business facts"
                }
            },
            memoryMode = MemoryMode.ORDINARY,
        )
        assertEquals(1, summaries)
        assertEquals(3, result.blocks.single().formatVersion)
        for (mode in MemoryMode.entries) {
            assertEquals(result.blocks, memorySafeContextBlocks(originals, result.blocks, mode))
        }
        assertEquals(originals, conversation.currentMessages)
    }
}
