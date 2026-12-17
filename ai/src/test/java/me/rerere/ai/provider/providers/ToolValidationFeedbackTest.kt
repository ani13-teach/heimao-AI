package me.rerere.ai.provider.providers

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.core.InputSchema
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.claude.ClaudeProvider
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.provider.providers.openai.ChatCompletionsAPI
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.ui.*
import me.rerere.ai.util.KeyRoulette
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class ToolValidationFeedbackTest {
    private val model = Model(modelId = "test-model")
    private val client = OkHttpClient()
    private val chat = ChatCompletionsAPI(client, KeyRoulette.default())
    private val google = GoogleProvider(client)
    private val claude = ClaudeProvider(client)
    private val responses = ResponseAPI(client, KeyRoulette.default())
    private val user = UIMessage.user("request")
    private val system = UIMessage.system("stable system")
    private val history = listOf(UIMessage.user("old question"), UIMessage.assistant("old answer"))

    private fun call(id: String, group: String = "group-1") = UIMessagePart.Tool(
        id, "search", """{"query":"hello"}""", output = listOf(UIMessagePart.Text("result-$id")), callGroupId = group,
    )
    private fun prompt(parts: List<UIMessagePart>) = LogicalPrompt(
        system = listOf(system), history = history, latestUser = user,
        currentToolLoop = listOf(UIMessage.assistant("").copy(
            parts = parts, createdAt = kotlinx.datetime.LocalDateTime(2026, 1, 1, 0, 0),
        )),
    )

    private fun bodies(prompt: LogicalPrompt, configure: (TextGenerationParams) -> TextGenerationParams = { it }): List<JsonObject> {
        val params = configure(TextGenerationParams(model = model, logicalPrompt = prompt))
        val messages = prompt.toMessages()
        val chatMethod = ChatCompletionsAPI::class.java.getDeclaredMethod(
            "buildChatCompletionRequest", List::class.java, TextGenerationParams::class.java,
            ProviderSetting.OpenAI::class.java, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        val googleMethod = GoogleProvider::class.java.getDeclaredMethod(
            "buildCompletionRequestBody", List::class.java, TextGenerationParams::class.java,
        ).apply { isAccessible = true }
        val claudeMethod = ClaudeProvider::class.java.getDeclaredMethod(
            "buildMessageRequest", ProviderSetting.Claude::class.java, List::class.java,
            TextGenerationParams::class.java, Boolean::class.javaPrimitiveType,
        ).apply { isAccessible = true }
        return listOf(
            chatMethod.invoke(chat, messages, params, ProviderSetting.OpenAI(), false) as JsonObject,
            googleMethod.invoke(google, messages, params) as JsonObject,
            claudeMethod.invoke(claude, ProviderSetting.Claude(), messages, params, false) as JsonObject,
            responses.buildRequestBody(ProviderSetting.OpenAI(), messages, params, false),
        )
    }
    private fun timeline(body: JsonObject): JsonArray = (body["messages"] ?: body["contents"] ?: body["input"])!!.jsonArray
    private fun withoutCacheControl(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.filterKeys { it != "cache_control" }.mapValues { withoutCacheControl(it.value) })
        is JsonArray -> JsonArray(value.map(::withoutCacheControl))
        else -> value
    }

    @Test fun healthyRequestsAreByteIdenticalForAllFourProtocols() {
        val original = prompt(listOf(call("normal")))
        assertSame(original, original.withToolValidationFeedback())
        assertSame(original.currentToolLoop, original.currentToolLoop.withToolValidationFeedback())
        assertEquals(bodies(original).map { it.toString() }, bodies(original.withToolValidationFeedback()).map { it.toString() })
    }

    @Test fun onlyRejectedPairsAreRemovedAndFeedbackIsPlainText() {
        val invalid = call("bad").copy(toolName = "malformed-secret-name", input = "private-invalid-input")
            .withValidationFailure("缺少必填字段 参数.query")
        val original = prompt(listOf(call("earlier", "group-0"), invalid, call("healthy")))
        val projected = original.withToolValidationFeedback()
        assertEquals(original.system, projected.system)
        assertSame(original.history, projected.history)
        assertEquals(2, original.currentToolLoop.single().getTools().count { it.validationFailure == null })
        assertTrue(projected.currentToolLoop.last().isSynthetic)
        assertEquals(listOf("earlier", "healthy"), projected.currentToolLoop.flatMap { it.getTools() }.map { it.toolCallId })
        for (body in bodies(projected)) {
            val wire = body.toString()
            assertFalse(wire.contains("malformed-secret-name"))
            assertFalse(wire.contains("private-invalid-input"))
            assertFalse(wire.contains("result-bad"))
            assertFalse(wire.contains("client_tool_validation_failure"))
            assertTrue(wire.contains("客户端工具校验反馈"))
            assertTrue(wire.contains("result-healthy"))
        }
    }

    @Test fun feedbackAndEarlierWirePrefixRemainStableAfterRecoveryAndPersistence() {
        val invalid = call("bad").withValidationFailure("缺少必填字段 参数.query")
        val original = prompt(listOf(call("earlier", "group-0"), invalid, call("healthy")))
        val before = original.withToolValidationFeedback()
        val stored = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(original.currentToolLoop))
        val after = original.copy(currentToolLoop = listOf(stored.single().copy(
            parts = stored.single().parts + call("repaired", "group-2"),
        ))).withToolValidationFeedback()
        assertEquals(before.currentToolLoop, after.currentToolLoop.take(before.currentToolLoop.size))
        bodies(before).zip(bodies(after)).forEach { (old, new) ->
            val prefix = timeline(old)
            // Claude moves its current-end breakpoint as the suffix grows; content before it stays identical.
            assertEquals(prefix.map(::withoutCacheControl), timeline(new).take(prefix.size).map(::withoutCacheControl))
            for (key in listOf("system", "systemInstruction", "instructions", "tools", "prompt_cache_key")) {
                assertEquals("stable $key", old[key], new[key])
            }
        }
    }

    @Test fun conclusionKeepsResultsAndDisablesToolsAfterCustomOverridesForAllProtocols() {
        val original = prompt(listOf(call("healthy"), call("bad").withValidationFailure("missing query")))
        val projected = original.withToolValidationFeedback()
        val conclusion = projected.withToolValidationConclusion()
        assertEquals(projected.system, conclusion.system)
        assertEquals(projected.history, conclusion.history)
        assertEquals(projected.currentToolLoop, conclusion.currentToolLoop.dropLast(1))
        assertTrue(conclusion.currentToolLoop.last().isSynthetic)
        val requests = bodies(conclusion) { params -> params.copy(
            allowToolCalls = false,
            customBody = listOf(
                CustomBody("tool_choice", JsonPrimitive("required")),
                CustomBody("toolConfig", buildJsonObject {
                    put("functionCallingConfig", buildJsonObject { put("mode", "ANY") })
                }),
            ),
        ) }
        assertEquals("none", requests[0]["tool_choice"]?.jsonPrimitive?.content)
        assertEquals("NONE", requests[1]["toolConfig"]?.jsonObject?.get("functionCallingConfig")?.jsonObject?.get("mode")?.jsonPrimitive?.content)
        assertEquals("none", requests[2]["tool_choice"]?.jsonObject?.get("type")?.jsonPrimitive?.content)
        assertEquals("none", requests[3]["tool_choice"]?.jsonPrimitive?.content)
        requests.forEach { request ->
            assertTrue(request.toString().contains("result-healthy"))
            assertTrue(request.toString().contains("工具纠错结束"))
        }
    }

    @Test fun googleReceivesEnumConstraintsAndConclusionKeepsFunctionDefinitions() {
        val tool = Tool("search", "search", parameters = { InputSchema.Obj(buildJsonObject {
            put("topic", buildJsonObject { put("type", "string"); put("enum", buildJsonArray { add("general"); add("news") }) })
        }, listOf("topic")) }, execute = { emptyList() })
        val original = prompt(listOf(call("healthy")))
        fun request(allow: Boolean) = bodies(original) { params -> params.copy(
            model = model.copy(abilities = listOf(ModelAbility.TOOL), tools = setOf(BuiltInTools.Search)),
            tools = listOf(tool), allowToolCalls = allow,
        ) }[1]
        val healthy = request(true)
        val final = request(false)
        assertEquals(healthy["tools"], final["tools"])
        val definition = healthy.getValue("tools").jsonArray.single().jsonObject.getValue("functionDeclarations").jsonArray.single().jsonObject
        val topic = definition.getValue("parameters").jsonObject.getValue("properties").jsonObject.getValue("topic").jsonObject
        assertEquals(listOf("general", "news"), topic.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
        val builtIns = bodies(original) { params -> params.copy(
            model = model.copy(tools = setOf(BuiltInTools.Search, BuiltInTools.UrlContext)), allowToolCalls = false,
        ) }[1]
        assertNull(builtIns["tools"])
    }

    @Test fun allRejectedCallsLeaveNoEmptyOrDanglingToolMessagesAndProjectionIsIdempotent() {
        val original = prompt(listOf(call("bad").withValidationFailure("参数格式无法解析")))
        val projected = original.withToolValidationFeedback()
        assertEquals(1, projected.currentToolLoop.size)
        assertTrue(projected.currentToolLoop.single().getTools().isEmpty())
        assertSame(projected, projected.withToolValidationFeedback())
        bodies(projected).forEach { body ->
            val wire = body.toString()
            assertFalse(wire.contains("functionCall"))
            assertFalse(wire.contains("tool_use"))
            assertFalse(wire.contains("function_call"))
            assertTrue(wire.contains("客户端工具校验反馈"))
        }
    }

    @Test fun allProtocolsReceivePurposeOnceAndKeepRequiredParametersInSchema() {
        val tool = Tool("mcp__server__search", "Search the web", parameters = {
            InputSchema.Obj(buildJsonObject {
                put("query", buildJsonObject { put("type", "string"); put("description", "Search query") })
                put("depth", buildJsonObject {
                    put("type", "string"); put("enum", buildJsonArray { add("basic"); add("advanced") })
                })
            }, listOf("query"))
        }, execute = { emptyList() })
        val requests = bodies(prompt(emptyList())) { it.copy(model = it.model.copy(abilities = listOf(ModelAbility.TOOL)), tools = listOf(tool)) }
        requests.forEach { body ->
            val entry = body["tools"]!!.jsonArray.single().jsonObject
            val definition = (entry["functionDeclarations"] as? JsonArray)?.single()?.jsonObject
                ?: (entry["function"] as? JsonObject) ?: entry
            val description = definition["description"]!!.jsonPrimitive.content
            assertEquals(tool.name, definition.getValue("name").jsonPrimitive.content)
            assertEquals("Search the web", description)
            val schema = (definition["parameters"] ?: definition["input_schema"])!!.jsonObject
            assertEquals(listOf("query"), schema["required"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(listOf("basic", "advanced"), schema["properties"]!!.jsonObject["depth"]!!.jsonObject["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
        }
    }

    @Test fun parameterlessToolsUseAnObjectSchemaForEveryProtocol() {
        val requests = bodies(prompt(emptyList())) { it.copy(model = it.model.copy(abilities = listOf(ModelAbility.TOOL)), tools = listOf(Tool("list_items", "List items", execute = { emptyList() }))) }
        requests.forEach { body ->
            val entry = body["tools"]!!.jsonArray.single().jsonObject
            val definition = (entry["functionDeclarations"] as? JsonArray)?.single()?.jsonObject
                ?: (entry["function"] as? JsonObject) ?: entry
            val schema = (definition["parameters"] ?: definition["input_schema"])!!.jsonObject
            assertEquals("object", schema["type"]!!.jsonPrimitive.content)
            assertTrue(schema["properties"]!!.jsonObject.isEmpty())
        }
    }

    @Test fun malformedArgumentsStayOutOfStructuredCallsWhileSafeFeedbackKeepsConversationValid() {
        val invalid = call("bad").copy(input = "{malformed-json")
            .withValidationFailure("参数格式无法解析", buildJsonObject {
                put("tool", "search")
                put("input", "{malformed-json")
                put("requirements", "query: string, required")
            })
        val original = prompt(listOf(invalid, call("healthy")))
        for (body in bodies(original.withToolValidationFeedback())) {
            val text = body.toString()
            assertEquals(body, Json.parseToJsonElement(text))
            assertFalse(text.contains("result-bad"))
            assertTrue(text.contains("result-healthy"))
            assertTrue(text.contains("客户端工具校验反馈"))
            assertEquals(listOf("healthy"), original.withToolValidationFeedback().currentToolLoop.flatMap { it.getTools() }.map { it.toolCallId })
        }
    }

}
