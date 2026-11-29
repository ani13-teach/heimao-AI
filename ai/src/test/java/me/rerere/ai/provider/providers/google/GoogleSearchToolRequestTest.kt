package me.rerere.ai.provider.providers.google

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.json
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class GoogleSearchToolRequestTest {
    private val tavily = Tool(
        name = "mcp__search__tavily_search",
        description = "Search the web",
        parameters = {
            InputSchema.Obj(
                properties = json.parseToJsonElement("""{"query":{"type":"string"}}""").jsonObject,
                required = listOf("query"),
            )
        },
        execute = { emptyList() },
    )

    @Test
    fun `MCP declarations take priority when built in search is also enabled`() {
        val body = request(listOf(tavily), setOf(BuiltInTools.Search, BuiltInTools.UrlContext))
        val tools = body.getValue("tools").jsonArray
        val declarations = tools.single().jsonObject.getValue("functionDeclarations").jsonArray
        assertEquals(tavily.name, declarations.single().jsonObject.getValue("name").jsonPrimitive.content)
        assertFalse(tools.any { it.jsonObject.containsKey("googleSearch") || it.jsonObject.containsKey("urlContext") })
    }

    @Test
    fun `built in search remains available without custom tools`() {
        val tools = request(emptyList(), setOf(BuiltInTools.Search, BuiltInTools.UrlContext)).getValue("tools").jsonArray
        assertTrue(tools.any { it.jsonObject.containsKey("googleSearch") })
        assertTrue(tools.any { it.jsonObject.containsKey("urlContext") })
        assertFalse(tools.any { it.jsonObject.containsKey("functionDeclarations") })
    }

    @Test
    fun `model without tool ability can still use built in search`() {
        val body = request(listOf(tavily), setOf(BuiltInTools.Search), abilities = emptyList())
        assertTrue(body.getValue("tools").jsonArray.single().jsonObject.containsKey("googleSearch"))
    }

    @Test
    fun `HTML and JSON search results remain text in valid function responses`() {
        val outputs = listOf(
            "<!DOCTYPE html>\n<html><body>Search result with \"quotes\"</body></html>",
            """{"results":[{"title":"Result","url":"https://example.com","content":"Full text"}]}""",
        )
        val messages = listOf(UIMessage.user("Search"), UIMessage(
            role = MessageRole.ASSISTANT,
            parts = outputs.mapIndexed { index, output ->
                UIMessagePart.Tool(
                    toolCallId = "call_$index", toolName = tavily.name,
                    input = """{"query":"search"}""", output = listOf(UIMessagePart.Text(output)),
                )
            },
        ))
        val body = request(listOf(tavily), emptySet(), messages)
        val contents = json.parseToJsonElement(body.toString()).jsonObject.getValue("contents").jsonArray
        val responses = contents.flatMap { message ->
            message.jsonObject.getValue("parts").jsonArray.mapNotNull { part ->
                part.jsonObject["functionResponse"]?.jsonObject
            }
        }
        assertEquals(outputs, responses.map { it.getValue("response").jsonObject.getValue("result").jsonPrimitive.content })
        assertEquals(listOf("user", "model", "user"), contents.map { it.jsonObject.getValue("role").jsonPrimitive.content })
    }

    private fun request(
        tools: List<Tool>,
        builtIns: Set<BuiltInTools>,
        messages: List<UIMessage> = listOf(UIMessage.user("search")),
        abilities: List<ModelAbility> = listOf(ModelAbility.TOOL),
    ): JsonObject {
        val method = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody", List::class.java, TextGenerationParams::class.java,
        ).apply { isAccessible = true }
        val client = OkHttpClient()
        try {
            return method.invoke(GoogleProvider(client), messages, TextGenerationParams(
                model = Model(modelId = "gemini-test", abilities = abilities, tools = builtIns),
                tools = tools,
            )) as JsonObject
        } finally {
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }
}
