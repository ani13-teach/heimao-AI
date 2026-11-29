package me.rerere.ai.provider.providers.claude

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class ClaudeCurrentCacheBoundaryTest {
    private val provider = ClaudeProvider(OkHttpClient())
    private val prompt = LogicalPrompt(
        system = listOf(UIMessage.system("stable system")),
        claudeMemoryCacheBlocks = listOf(ClaudeMemoryCacheBlock("Memory Base"), ClaudeMemoryCacheBlock("Memory Patch")),
        history = listOf(UIMessage.user("old question"), UIMessage.assistant("old answer")),
        latestUser = UIMessage.user("latest question"),
    )
    private val automatic = buildJsonObject { put("type", "ephemeral") }

    private fun request(
        prompt: LogicalPrompt = this.prompt,
        setting: ProviderSetting.Claude = ProviderSetting.Claude(),
        custom: List<CustomBody> = emptyList(),
        messages: List<UIMessage> = prompt.toMessages(),
        stream: Boolean = false,
    ): JsonObject {
        val method = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest", ProviderSetting.Claude::class.java, List::class.java,
            TextGenerationParams::class.java, Boolean::class.javaPrimitiveType!!,
        ).apply { isAccessible = true }
        return method.invoke(provider, setting, messages,
            TextGenerationParams(Model(modelId = "claude-test"), logicalPrompt = prompt, customBody = custom), stream) as JsonObject
    }

    private fun blocks(request: JsonObject) = request["messages"]!!.jsonArray.flatMap {
        it.jsonObject["content"]!!.jsonArray.map(JsonElement::jsonObject)
    }

    private fun count(request: JsonObject): Int =
        listOf("tools", "system").sumOf { field ->
            request[field]?.jsonArray.orEmpty().count { it.jsonObject["cache_control"] is JsonObject }
        } + blocks(request).count { it["cache_control"] is JsonObject } +
            if (request["cache_control"] is JsonObject) 1 else 0

    @Test
    fun `default settings add five minute cache boundaries for both transports`() {
        for (stream in listOf(false, true)) {
            val body = request(stream = stream)
            assertEquals(4, count(body))
            val controls = body["system"]!!.jsonArray.map { it.jsonObject["cache_control"] } +
                blocks(body).map { it["cache_control"] }
            controls.filterNotNull().forEach { assertEquals(automatic, it) }
        }
    }

    @Test
    fun `top level automatic caching reserves fourth slot without moving original three boundaries`() {
        for (ttl in ClaudePromptCacheTtl.entries) for (stream in listOf(false, true)) {
            val setting = ProviderSetting.Claude(promptCaching = true, promptCacheTtl = ttl)
            val explicit = request(setting = setting, stream = stream)
            val control = buildJsonObject { put("type", "ephemeral"); ttl.apiValue?.let { put("ttl", it) } }
            val topLevel = request(setting = setting, custom = listOf(CustomBody("cache_control", control)), stream = stream)
            assertEquals(4, count(explicit))
            assertEquals(4, count(topLevel))
            assertNull(explicit["cache_control"])
            assertEquals(control, topLevel["cache_control"])
            assertEquals(explicit["system"], topLevel["system"])
            val explicitBlocks = blocks(explicit)
            val automaticBlocks = blocks(topLevel)
            assertEquals(explicitBlocks.dropLast(1), automaticBlocks.dropLast(1))
            assertNotNull(explicitBlocks.last()["cache_control"])
            assertNull(automaticBlocks.last()["cache_control"])
            assertEquals(control, explicitBlocks.last()["cache_control"])
            assertEquals(automaticBlocks.last(), JsonObject(explicitBlocks.last() - "cache_control"))
            assertNotNull(explicit["system"]!!.jsonArray[0].jsonObject["cache_control"])
            assertNull(explicit["system"]!!.jsonArray[1].jsonObject["cache_control"])
            assertNotNull(explicit["system"]!!.jsonArray[2].jsonObject["cache_control"])
            assertNotNull(explicitBlocks.single { it["text"]?.jsonPrimitive?.content == "old answer" }["cache_control"])
        }
    }

    @Test
    fun `tool results move only current boundary and never accumulate markers`() {
        var loop = emptyList<UIMessage>()
        repeat(5) { index ->
            loop = loop + UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool(
                toolCallId = "call-$index", toolName = "lookup", input = "{}",
                output = listOf(UIMessagePart.Text("result-$index")),
            )))
            val result = request(prompt.copy(currentToolLoop = loop))
            val content = blocks(result)
            assertEquals(4, count(result))
            assertEquals(2, content.count { it["cache_control"] is JsonObject })
            assertEquals("tool_result", content.last()["type"]!!.jsonPrimitive.content)
            assertNotNull(content.last()["cache_control"])
            assertNull(content.single { it["text"]?.jsonPrimitive?.content == "latest question" }["cache_control"])
            assertNotNull(content.single { it["text"]?.jsonPrimitive?.content == "old answer" }["cache_control"])
        }
    }

    @Test
    fun `pause turn continuation moves current boundary to appended assistant content`() {
        val result = request(messages = prompt.toMessages() + UIMessage.assistant("continued response"))
        assertEquals(4, count(result))
        val content = blocks(result)
        assertEquals("continued response", content.last()["text"]!!.jsonPrimitive.content)
        assertNotNull(content.last()["cache_control"])
        assertNull(content.single { it["text"]?.jsonPrimitive?.content == "latest question" }["cache_control"])
    }

    @Test
    fun `thinking tail falls back within current region and never moves other boundaries`() {
        val thinking = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Reasoning("thinking")))
        val result = request(prompt.copy(currentToolLoop = listOf(thinking)))
        assertEquals(4, count(result))
        assertNull(blocks(result).last()["cache_control"])
        assertNotNull(blocks(result).single { it["text"]?.jsonPrimitive?.content == "latest question" }["cache_control"])
        val withoutUser = request(prompt.copy(latestUser = null, currentToolLoop = listOf(thinking)))
        assertEquals(3, count(withoutUser))
        assertNull(blocks(withoutUser).last()["cache_control"])
    }

    @Test
    fun `disabled switch adds no markers and preserves manually supplied automatic cache`() {
        val setting = ProviderSetting.Claude(promptCaching = false)
        assertEquals(0, count(request(setting = setting)))
        val result = request(setting = setting, custom = listOf(CustomBody("cache_control", automatic)))
        assertEquals(1, count(result))
        assertEquals(automatic, result["cache_control"])
        assertTrue(blocks(result).none { it.containsKey("cache_control") })
    }

    @Test
    fun `custom message layout is not modified and null automatic field does not reserve a slot`() {
        val messages = buildJsonArray { add(buildJsonObject {
            put("role", "user")
            put("content", buildJsonArray { add(buildJsonObject {
                put("type", "text"); put("text", "caller owned"); put("cache_control", automatic)
            }) })
        }) }
        val result = request(custom = listOf(CustomBody("messages", messages)))
        assertEquals(messages, result["messages"])
        assertEquals(1, count(result))
        val nullAutomatic = request(custom = listOf(CustomBody("cache_control", JsonNull)))
        assertEquals(4, count(nullAutomatic))
        assertNotNull(blocks(nullAutomatic).last()["cache_control"])
    }

    @Test
    fun `absent current region leaves all original boundaries intact`() {
        val result = request(prompt.copy(latestUser = null))
        assertEquals(3, count(result))
        assertNotNull(blocks(result).last()["cache_control"])
    }
}
