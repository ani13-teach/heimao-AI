package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.LogicalPrompt
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.KeyRoulette
import me.rerere.rikkahub.data.ai.codemode.createCodemodeTool
import me.rerere.rikkahub.data.ai.codemode.describeCodemodeTool
import me.rerere.rikkahub.data.ai.codemode.modelVisibleTools
import me.rerere.rikkahub.data.ai.tools.createChatImageTools
import me.rerere.rikkahub.data.model.AssistantMemory
import me.rerere.rikkahub.data.model.ContextBlock
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MemoryMode
import me.rerere.rikkahub.data.model.MessageNode
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class MemoryCacheContinuationTest {
    private val scope = "conversation:assistant:private"
    private val system = UIMessage.system("stable instructions")
    private val client = OkHttpClient()
    private val chat = ChatCompletionsAPI(client, KeyRoulette.default())
    private val responses = ResponseAPI(client)
    private val claude = ClaudeProvider(client)

    private fun prompt(
        timeline: MemoryTimeline,
        messages: List<UIMessage> = timeline.messages,
        tools: List<Tool> = emptyList(),
    ): LogicalPrompt =
        buildMemoryGenerationPrompt(
            memoryMode = MemoryMode.ORDINARY,
            tools = modelVisibleTools(tools),
            stableSystems = listOf(UIMessage.system(buildString {
                append(system.toText())
                tools.forEach { tool ->
                    appendLine()
                    append(tool.systemPrompt(Model(), messages))
                }
            })),
            conversationMessages = projectMemoryMessages(projectMemoryTimeline(messages, timeline), MemoryMode.ORDINARY),
            additionalContextMessages = emptyList(),
            memorySnapshot = emptyList(),
            claudeMemoryCacheBlocks = null,
            memoryDelta = emptyList(),
            claudeMemoryPatches = emptyList(),
            memoryTimeline = timeline,
        )

    private fun body(api: String, prompt: LogicalPrompt): JsonObject {
        val params = TextGenerationParams(model = Model(modelId = "test", abilities = listOf(ModelAbility.TOOL)), tools = prompt.tools, logicalPrompt = prompt)
        return when (api) {
            "chat" -> ChatCompletionsAPI::class.java.getDeclaredMethod("buildChatCompletionRequest",
                List::class.java, TextGenerationParams::class.java, ProviderSetting.OpenAI::class.java,
                Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(
                chat, prompt.toMessages(), params, ProviderSetting.OpenAI(), false) as JsonObject
            "responses" -> ResponseAPI::class.java.declaredMethods.first { it.name.startsWith("buildRequestBody") && it.parameterCount == 4 }
                .apply { isAccessible = true }.invoke(responses, ProviderSetting.OpenAI(), prompt.toMessages(), params, false) as JsonObject
            "claude" -> ClaudeProvider::class.java.getDeclaredMethod("buildMessageRequest",
                ProviderSetting.Claude::class.java, List::class.java, TextGenerationParams::class.java,
                Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(
                claude, ProviderSetting.Claude(promptCaching = true), prompt.toMessages(), params, false) as JsonObject
            "google" -> GoogleProvider::class.java.getDeclaredMethod("buildCompletionRequestBody",
                List::class.java, TextGenerationParams::class.java).apply { isAccessible = true }.invoke(
                GoogleProvider(client), prompt.toMessages(), params) as JsonObject
            else -> error(api)
        }
    }

    private fun withoutMarkers(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.filterKeys { it != "cache_control" }.mapValues { withoutMarkers(it.value) })
        is JsonArray -> JsonArray(value.map(::withoutMarkers))
        else -> value
    }

    private fun assertWirePrefix(previous: LogicalPrompt, current: LogicalPrompt) {
        for (api in listOf("chat", "responses", "claude", "google")) {
            val before = body(api, previous)
            val after = body(api, current)
            val field = when (api) {
                "responses" -> "input"
                "google" -> "contents"
                else -> "messages"
            }
            val old = withoutMarkers(before.getValue(field)).jsonArray
            val now = withoutMarkers(after.getValue(field)).jsonArray
            assertEquals("$api rewrote the existing message prefix", old, JsonArray(now.take(old.size)))
            for (key in listOf("system", "instructions", "systemInstruction", "tools")) {
                assertEquals("$api changed $key", before[key]?.let(::withoutMarkers), after[key]?.let(::withoutMarkers))
            }
            assertFalse(after.toString().contains("memoryContextEvents"))
            assertFalse(after.toString().contains("sourceHash"))
        }
    }

    private fun tool(index: Int) = UIMessagePart.Tool(
        toolCallId = "call-$index", toolName = "write", input = """{"step":$index}""",
        output = listOf(UIMessagePart.Text("result $index")),
    )

    @Test fun `repeated tool continuations preserve actual GPT and Claude request prefixes beyond former cap`() {
        var timeline = prepareMemoryTimeline(listOf(UIMessage.user("question")), listOf(AssistantMemory(1, "base")), scope)
        var previous = prompt(timeline)
        val response = UIMessage.assistant("").copy(parts = emptyList())
        repeat(12) { i ->
            val originals = if (i == 0) timeline.messages + response.copy(parts = listOf(tool(i))) else {
                timeline.messages.dropLast(1) + timeline.messages.last().copy(parts = timeline.messages.last().parts + tool(i))
            }
            timeline = prepareMemoryTimeline(originals, listOf(AssistantMemory(1, "revision $i " + "x".repeat(2048))), scope)
            val next = prompt(timeline)
            assertWirePrefix(previous, next)
            assertEquals(i + 1, timeline.patches.size)
            assertEquals("base", timeline.base.base!!.single().content)
            previous = next
        }
        assertTrue(timeline.patches.sumOf { it.event.text.length } > 4096)
        assertEquals(1, timeline.messages.count { it.id == response.id })
    }

    @Test fun `deletion appends a tombstone without rewriting the wire prefix or restoring the memory`() {
        val keep = AssistantMemory(2, "keep")
        val initial = prepareMemoryTimeline(listOf(UIMessage.user("forget memory 1")),
            listOf(AssistantMemory(1, "old private value"), keep), scope)
        val deletion = UIMessagePart.Tool("delete-1", "memory_tool", """{"action":"delete","id":1}""",
            output = listOf(UIMessagePart.Text("""{"success":true,"id":1}""")))
        val deleted = prepareMemoryTimeline(initial.messages + UIMessage.assistant("").copy(parts = listOf(deletion)),
            listOf(keep), scope)
        assertWirePrefix(prompt(initial), prompt(deleted))
        assertEquals(listOf(1), deleted.patches.single().event.deleted)
        assertTrue(deleted.patches.single().event.upsert.isEmpty())
        assertFalse(deleted.patches.single().event.text.contains("old private value"))
        val continued = prepareMemoryTimeline(deleted.messages + UIMessage.assistant("deleted") + UIMessage.user("continue"),
            listOf(keep), scope)
        assertWirePrefix(prompt(deleted), prompt(continued))
        assertEquals(deleted.patches, continued.patches)
    }

    @Test fun `new user turns keep older memory patches at their original positions`() {
        val initial = prepareMemoryTimeline(listOf(UIMessage.user("first question")), listOf(AssistantMemory(1, "old")), scope)
        val edited = prepareMemoryTimeline(initial.messages + UIMessage.assistant("").copy(parts = listOf(tool(1))),
            listOf(AssistantMemory(1, "new")), scope)
        val first = prompt(edited)
        val nextMessages = edited.messages + UIMessage.assistant("answer") + UIMessage.user("next question")
        val continued = prepareMemoryTimeline(nextMessages, listOf(AssistantMemory(1, "new")), scope)
        val second = prompt(continued)
        assertWirePrefix(first, second)
        assertEquals(edited.patches, continued.patches)
        val rendered = second.toMessages()
        val patchIndex = rendered.indexOfFirst { it.id == edited.patches.single().event.id }
        assertTrue(patchIndex < rendered.indexOfFirst { it.toText() == "answer" })
        assertTrue(patchIndex < rendered.indexOfFirst { it.toText() == "next question" })
        assertEquals("next question", second.latestUser!!.toText())
    }

    @Test fun `Claude retains explicit system and memory boundaries while later revisions are appended`() {
        val initial = prepareMemoryTimeline(listOf(UIMessage.user("question")), listOf(AssistantMemory(1, "base")), scope)
        val edited = prepareMemoryTimeline(initial.messages + UIMessage.assistant("").copy(parts = listOf(tool(1))),
            listOf(AssistantMemory(1, "new")), scope)
        val before = body("claude", prompt(initial))
        val after = body("claude", prompt(edited))
        assertEquals(withoutMarkers(before.getValue("system")), withoutMarkers(after.getValue("system")))
        assertNotNull(after.getValue("system").jsonArray.last().jsonObject["cache_control"])
        val blocks = after.getValue("system").jsonArray + after.getValue("messages").jsonArray
            .flatMap { it.jsonObject.getValue("content").jsonArray }
        assertTrue(blocks.count { it.jsonObject.containsKey("cache_control") } in 1..4)
        val patch = edited.patches.single().event.text
        assertTrue(after.getValue("messages").jsonArray.any { message ->
            message.jsonObject.getValue("content").jsonArray.any { it.jsonObject["text"]?.jsonPrimitive?.content == patch }
        })
        assertFalse(after.getValue("system").jsonArray.any { it.jsonObject["text"]?.jsonPrimitive?.content == patch })
    }

    @Test fun `image switch held fixed preserves tool catalog and wire prefixes through definition lookup and next turn`() {
        val deferred = Tool("workspace_csv", "Read and transform CSV rows.", deferToCodemode = true,
            parameters = { InputSchema.Obj(buildJsonObject {
                put("path", buildJsonObject { put("type", "string"); put("description", "DEFERRED_SCHEMA_CONTENT") })
            }, listOf("path")) }, execute = { error("This test only builds provider requests") })
        for (enabled in listOf(true, false)) {
            fun tools(messages: List<UIMessage>): List<Tool> {
                val available = listOf(deferred) + createChatImageTools(Uuid.NIL.toString(), { messages }, enabled) { _, _ ->
                    error("This test must not submit image requests")
                }
                return available + createCodemodeTool(available)
            }
            val initial = prepareMemoryTimeline(listOf(UIMessage.user("inspect CSV")), listOf(AssistantMemory(1, "base")), scope)
            val before = prompt(initial, tools = tools(initial.messages))
            for (api in listOf("chat", "responses", "claude", "google")) {
                val request = body(api, before)
                assertEquals("$api image switch", enabled, request.getValue("tools").toString().contains("generate_image"))
                assertFalse(request.toString().contains("DEFERRED_SCHEMA_CONTENT"))
            }
            val definition = UIMessagePart.Tool("lookup", "codemode",
                buildJsonObject { put("code", "text(await api(\"workspace_csv\"))") }.toString(),
                output = listOf(UIMessagePart.Text(describeCodemodeTool(deferred).toString())))
            val lookedUp = prepareMemoryTimeline(initial.messages + UIMessage.assistant("").copy(parts = listOf(definition)),
                listOf(AssistantMemory(1, "base")), scope)
            val afterLookup = prompt(lookedUp, tools = tools(lookedUp.messages))
            assertWirePrefix(before, afterLookup)
            assertTrue(body("chat", afterLookup).toString().contains("DEFERRED_SCHEMA_CONTENT"))
            val continued = prepareMemoryTimeline(lookedUp.messages + UIMessage.assistant("done") + UIMessage.user("continue"),
                listOf(AssistantMemory(1, "base")), scope)
            assertWirePrefix(afterLookup, prompt(continued, tools = tools(continued.messages)))
        }
    }

    @Test fun `legacy pretty memory blocks remain byte identical after restore and new compact updates`() {
        val initial = prepareMemoryTimeline(listOf(UIMessage.user("question")), listOf(AssistantMemory(1, "old")), scope)
        val edited = prepareMemoryTimeline(initial.messages + UIMessage.assistant("edited"), listOf(AssistantMemory(1, "new")), scope)
        val pretty = Json { prettyPrint = true }
        fun prettyPayload(text: String): String {
            val compact = text.lineSequence().last { it.startsWith("[") || it.startsWith("{") }
            return text.replace(compact, pretty.encodeToString(JsonElement.serializer(), Json.parseToJsonElement(compact)))
        }
        val legacyBase = prettyPayload(edited.base.text)
        val legacyPatch = "\n**Memory Patch**\n" +
            "Apply this patch after all preceding memory blocks. For the same ID, this later upsert wins.\n" +
            "IDs in deleted are tombstones: ignore any older content for those IDs unless a later patch upserts them.\n" +
            "Do not recreate deleted memories from earlier context. Store that information again only when the user newly requests it.\n" +
            pretty.encodeToString(JsonElement.serializer(), Json.parseToJsonElement("""{"upsert":[{"id":1,"content":"new"}],"deleted":[]}""")) + "\n"
        val saved = edited.messages.map { message -> message.copy(memoryContextEvents = message.memoryContextEvents.map { event ->
            event.copy(text = if (event.base != null) legacyBase else legacyPatch)
        }) }
        val restored = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(saved))
        val recovered = prepareMemoryTimeline(restored, listOf(AssistantMemory(1, "new")), scope)
        assertArrayEquals(legacyBase.toByteArray(), recovered.base.text.toByteArray())
        assertArrayEquals(legacyPatch.toByteArray(), recovered.patches.single().event.text.toByteArray())
        val continued = prepareMemoryTimeline(recovered.messages + UIMessage.user("remember another change"),
            listOf(AssistantMemory(1, "latest")), scope)
        assertWirePrefix(prompt(recovered), prompt(continued))
        assertEquals(recovered.base, continued.base)
        assertEquals(recovered.patches.single(), continued.patches.first())
        assertTrue(continued.patches.last().event.text.contains("\"upsert\":[{\"id\":1,\"content\":\"latest\"}]"))
    }

    @Test fun `context compression rebuilds memory only with the successfully committed summary`() = runBlocking {
        val current = listOf(AssistantMemory(1, "new"))
        val original = listOf(UIMessage.user("x".repeat(24_000)), UIMessage.assistant("old answer"),
            UIMessage.user("recent"), UIMessage.assistant("recent answer"), UIMessage.user("current"))
        val initial = prepareMemoryTimeline(original, listOf(AssistantMemory(1, "old")), scope)
        val withPatch = prepareMemoryTimeline(initial.messages, current, scope)
        val originals = withPatch.messages
        val conversation = Conversation(assistantId = Uuid.random(), messageNodes = originals.map(MessageNode::of))
        var pending = withPatch
        suspend fun build(blocks: List<ContextBlock>): LogicalPrompt {
            pending = prepareMemoryTimeline(originals, current, scope, blocks.map { it.id.toString() }.sorted().joinToString(":"))
            return prompt(pending, projectContextBlocks(pending.messages, blocks))
        }
        val before = build(emptyList())
        val result = compactContextBlocks(before, conversation, originals, emptyList(), estimatePromptTokens(before), 1500,
            rebuildPrompt = ::build) { _, _ -> "old facts" }
        assertNotEquals(withPatch.base.id, pending.base.id)
        assertTrue(pending.patches.isEmpty())
        assertEquals("new", pending.base.base!!.single().content)
        var persisted: List<UIMessage>? = null
        committedContextBlockPrompt(result.prompt, pending.messages, result.activeBlocks) { messages, _ -> persisted = messages }
        val restored = prepareMemoryTimeline(requireNotNull(persisted), current, scope,
            result.activeBlocks.map { it.id.toString() }.sorted().joinToString(":"))
        assertEquals(pending.base, restored.base)
        assertEquals(originals.map { it.parts }, restored.messages.map { it.parts })
        assertTrue(restored.patches.isEmpty())
        assertEquals(withPatch.base, prepareMemoryTimeline(originals, current, scope).base)
    }
}
