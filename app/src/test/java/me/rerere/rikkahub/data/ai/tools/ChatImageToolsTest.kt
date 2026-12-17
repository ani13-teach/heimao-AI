package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.validationFailure
import me.rerere.ai.ui.withToolValidationFeedback
import me.rerere.ai.ui.withValidationFailure
import me.rerere.rikkahub.data.ai.validateToolCallForExecution
import me.rerere.rikkahub.data.ai.generationContextConversation
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import org.junit.Assert.*
import org.junit.Test
import kotlin.uuid.Uuid

class ChatImageToolsTest {
    private val model = Uuid.random().toString()
    private val generatedRequest = ChatImageRequest("black cat by a window", "1536x1024", 2, modelId = model)
    private fun args(value: String) = Json.parseToJsonElement(value).jsonObject
    private fun resultTool(id: String = "call", status: String = "completed", images: Boolean = true) =
        UIMessagePart.Tool(id, "generate_image", "{}").withChatImageTask(ChatImageTask(
            id, generatedRequest, status,
            images = if (images) listOf(ChatImageResult("generated_1", "file:///images/cat.png")) else emptyList(),
        ))
    private fun message(tool: UIMessagePart.Tool) = UIMessage.assistant("").copy(parts = listOf(tool))

    @Test fun `disabled chat images expose no tools and reject a pending image call`() {
        val tools = createChatImageTools(model, { error("Disabled images must not read the branch") }, enabled = false) { _, _ ->
            error("Disabled images must not execute")
        }
        assertTrue(tools.isEmpty())
        val pending = UIMessagePart.Tool("pending", "generate_image", """{"prompt":"cat"}""")
        assertNotNull(validateToolCallForExecution(pending, tools).validationFailure)
    }

    @Test fun `enabled images retain all tools and shared failure rules`() {
        val tools = createChatImageTools(model, { emptyList() }) { _, _ -> error("No execution expected") }
        assertEquals(CHAT_IMAGE_TOOL_NAMES, tools.map { it.name }.toSet())
        val model = me.rerere.ai.provider.Model()
        val instructions = tools.joinToString("\n") { it.systemPrompt(model, emptyList()) }
        assertTrue(instructions.contains("at most once"))
        assertTrue(instructions.contains("explicit request"))
        assertTrue(instructions.contains("Never guess handles"))
        assertFalse(instructions.contains("pixel widthxheight"))
    }

    @Test fun `text to image uses configured model and defaults`() {
        val request = resolveChatImageRequest("generate_image", args("""{"prompt":"画一只黑猫"}"""), emptyList(), model)
        assertEquals(ChatImageRequest("画一只黑猫", modelId = model), request)
    }

    @Test fun `pixel size variants are normalized without changing dimensions`() {
        listOf("1024x1536", "1024×1536", "1024X1536", " 1024 x 1536 ", "1024 × 1536").forEach { value ->
            val request = resolveChatImageRequest("generate_image", buildJsonObject {
                put("prompt", "black cat")
                put("size", value)
            }, emptyList(), model)
            assertEquals(value, "1024x1536", request.size)
        }
        val automatic = resolveChatImageRequest("generate_image", args("""{"prompt":"black cat","size":" AUTO "}"""), emptyList(), model)
        assertEquals("auto", automatic.size)
    }

    @Test fun `size inheritance follows previous image then first reference and explicit override`() {
        val sources = listOf(
            ChatImageSource("previous", "file:///previous.png", generatedRequest),
            ChatImageSource("reference", "file:///reference.png", generatedRequest.copy(size = "1024x1536")),
            ChatImageSource("uploaded", "file:///uploaded.png"),
        )
        fun resolve(extra: String) = resolveChatImageRequest("edit_image", args(
            """{"prompt":"black cat","reference_image_ids":["reference"]$extra}"""
        ), sources, model)
        assertEquals("1024x1536", resolve("").size)
        assertEquals("1536x1024", resolve(""","previous_image_id":"previous"""").size)
        assertEquals("auto", resolve(""","previous_image_id":"previous","size":"auto"""").size)
        assertEquals("1024x1024", resolve(""","size":"1024×1024"""").size)
        val uploaded = resolveChatImageRequest("edit_image", args("""{"prompt":"black cat","reference_image_ids":["uploaded"]}"""), sources, model)
        assertEquals("auto", uploaded.size)
    }

    @Test fun `invalid sizes report original value and never execute either image tool`() = runBlocking {
        var executions = 0
        val sources = listOf(UIMessage.user("").copy(parts = listOf(UIMessagePart.Image("file:///upload.png"))))
        val tools = createChatImageTools(model, { sources }) { _, _ -> executions++; emptyList() }
        val invalidSizes = listOf("16:9", "2K", "HD", "1024x1024px", "0x1024", "01024x1024", "1x1", "100000x1024", "", "../file")
        tools.filter { isChatImageTool(it.name) }.forEach { tool ->
            invalidSizes.forEach { value ->
                val output = tool.execute(buildJsonObject { put("prompt", "black cat"); put("size", value) })
                val failure = args(output.filterIsInstance<UIMessagePart.Text>().single().text)
                assertEquals("invalid_arguments", failure["status"]?.jsonPrimitive?.content)
                assertEquals(false, failure["request_submitted"]?.jsonPrimitive?.boolean)
                assertEquals("size", failure["parameter"]?.jsonPrimitive?.content)
                assertEquals(JsonPrimitive(value), failure["received"])
                assertTrue(failure["error"]!!.jsonPrimitive.content.contains("1024x1024"))
                assertFalse(failure.toString().contains("java.lang"))
            }
        }
        assertEquals(0, executions)
    }

    @Test fun `other invalid arguments identify parameter before execution`() = runBlocking {
        var executions = 0
        val tool = createChatImageTools(model, { emptyList() }) { _, _ -> executions++; emptyList() }
            .single { it.name == "generate_image" }
        val invalid = listOf(
            """{"prompt":"cat","size":1024}""" to "size",
            """{"prompt":"cat","size":null}""" to "size",
            """{"prompt":"cat","count":"2"}""" to "count",
            """{"prompt":"cat","count":5}""" to "count",
            """{"prompt":"cat","count":1.5}""" to "count",
            """{"prompt":false}""" to "prompt",
            "{}" to "prompt",
            "[]" to "arguments",
        )
        invalid.forEach { (input, parameter) ->
            val output = tool.execute(Json.parseToJsonElement(input))
            val failure = args(output.filterIsInstance<UIMessagePart.Text>().single().text)
            assertEquals(input, parameter, failure["parameter"]?.jsonPrimitive?.content)
            assertEquals(false, failure["request_submitted"]?.jsonPrimitive?.boolean)
        }
        assertEquals(0, executions)
    }

    @Test fun `image schemas expose canonical size format and argument limits`() {
        val tools = createChatImageTools(model, { emptyList() }) { _, _ -> error("No execution expected") }
        tools.filter { isChatImageTool(it.name) }.forEach { tool ->
            val schema = tool.parameters() as InputSchema.Obj
            val restored = Json.decodeFromString<InputSchema.Obj>(Json.encodeToString(schema))
            val properties = restored.properties
            val pattern = Regex(properties["size"]!!.jsonObject["pattern"]!!.jsonPrimitive.content)
            listOf("auto", "1024x1024", "1536x1024", "1024x1536").forEach { value -> assertTrue(value, pattern.matches(value)) }
            listOf("16:9", "2K", "1024×1024", "1024X1024", "0x1024", "1024x1024px").forEach { value -> assertFalse(value, pattern.matches(value)) }
            assertEquals(32_000, properties["prompt"]!!.jsonObject["maxLength"]!!.jsonPrimitive.int)
            if (tool.name == "edit_image") {
                assertEquals(16, properties["reference_image_ids"]!!.jsonObject["maxItems"]!!.jsonPrimitive.int)
                assertTrue(schema.required.isNullOrEmpty())
            } else {
                assertEquals(setOf("prompt", "size", "count"), properties.keys)
                assertEquals(listOf("prompt"), schema.required)
            }
            assertEquals(1, properties["count"]!!.jsonObject["default"]!!.jsonPrimitive.int)
        }
    }

    @Test fun `uploaded image and generated image can both be edited`() {
        val uploaded = UIMessage.user("").copy(parts = listOf(UIMessagePart.Image("file:///upload.png")))
        val uploadSources = chatImageSources(listOf(uploaded))
        val uploadEdit = resolveChatImageRequest("edit_image", args("""{"prompt":"背景换成海边"}"""), uploadSources, model)
        assertEquals(listOf(uploadSources.single().id), uploadEdit.referenceIds)
        val sources = chatImageSources(listOf(uploaded, message(resultTool())))
        val revision = resolveChatImageRequest("edit_image", args("""{"prompt":"改成水彩风格"}"""), sources, model)
        assertEquals(listOf("generated_1"), revision.referenceIds)
        assertEquals(generatedRequest.size, revision.size)
    }

    @Test fun `repeat uses saved text explicitly and edit inherits the source request`() = runBlocking {
        val sources = chatImageSources(listOf(message(resultTool())))
        val tools = createChatImageTools(model, { listOf(message(resultTool())) }) { _, _ -> error("No execution expected") }
        val catalogue = args(tools.single { it.name == "list_chat_images" }.execute(args("{}"))
            .filterIsInstance<UIMessagePart.Text>().single().text)
        val saved = catalogue["images"]!!.jsonArray.single().jsonObject
        val repeat = resolveChatImageRequest("generate_image", buildJsonObject {
            put("prompt", saved.getValue("prompt"))
            put("size", saved.getValue("size"))
        }, sources, model)
        assertEquals(generatedRequest.copy(count = 1), repeat)
        assertTrue(repeat.referenceIds.isEmpty())
        val preserve = resolveChatImageRequest("edit_image", args("""{"previous_image_id":"generated_1"}"""), sources, model)
        assertEquals(listOf("generated_1"), preserve.referenceIds)
        assertEquals(generatedRequest.prompt, preserve.prompt)
        assertEquals(generatedRequest.size, preserve.size)
    }

    @Test fun `text generation ignores legacy image fields even with valid images on branch`() = runBlocking {
        val uploaded = UIMessage.user("").copy(parts = listOf(UIMessagePart.Image("file:///upload.png")))
        val originals = listOf(uploaded, message(resultTool()))
        val requests = mutableListOf<ChatImageRequest>()
        val tool = createChatImageTools(model, { error("Text generation must not read the image catalogue") }) { request, sources ->
            assertTrue(sources.isEmpty())
            requests += request
            emptyList()
        }.single { it.name == "generate_image" }
        val legacyInputs = listOf(
            """{"previous_image_id":"missing","reference_image_ids":["missing"],"preserve_composition":true}""",
            """{"previous_image_id":"","reference_image_ids":[],"preserve_composition":false}""",
            """{"previous_image_id":null,"reference_image_ids":null,"preserve_composition":null}""",
            """{"previous_image_id":123,"reference_image_ids":"file:///old.png","preserve_composition":"true"}""",
            """{"previous_image_id":"generated_1","reference_image_ids":["generated_1"],"preserve_composition":true}""",
        )
        legacyInputs.forEach { input ->
            val arguments = JsonObject(args(input) + ("prompt" to JsonPrimitive("雨中情侣相拥")))
            val call = UIMessagePart.Tool("call", tool.name, arguments.toString())
            assertNull(validateToolCallForExecution(call, listOf(tool)).validationFailure)
            tool.execute(arguments)
            assertEquals(ChatImageRequest("雨中情侣相拥", modelId = model), requests.last())
            assertEquals(requests.last(), resolveChatImageRequest(tool.name, arguments, chatImageSources(originals), model))
        }
        assertEquals(legacyInputs.size, requests.size)
    }

    @Test fun `edit rejects unknown handles malformed references and missing source before execution`() = runBlocking {
        var executions = 0
        val tool = createChatImageTools(model, { emptyList() }) { _, _ -> executions++; emptyList() }
            .single { it.name == "edit_image" }
        listOf(
            """{"prompt":"cat","previous_image_id":"missing"}""" to "previous_image_id",
            """{"prompt":"cat","reference_image_ids":["missing"]}""" to "reference_image_ids",
            """{"prompt":"cat","reference_image_ids":"missing"}""" to "reference_image_ids",
            """{"prompt":"cat","reference_image_ids":[1]}""" to "reference_image_ids",
            """{"prompt":"cat"}""" to "reference_image_ids",
        ).forEach { (input, parameter) ->
            val failure = args(tool.execute(args(input)).filterIsInstance<UIMessagePart.Text>().single().text)
            assertEquals(parameter, failure["parameter"]!!.jsonPrimitive.content)
            assertEquals(false, failure["request_submitted"]!!.jsonPrimitive.boolean)
        }
        assertEquals(0, executions)
    }

    @Test fun `image argument feedback allows one correction across persistence and resets on real user turn`() = runBlocking {
        val tool = createChatImageTools(model, { emptyList() }) { _, _ -> error("No execution expected") }
            .single { it.name == "edit_image" }
        suspend fun failure(id: String, group: String = id): UIMessagePart.Tool {
            val input = """{"prompt":"change background","reference_image_ids":["$id"]}"""
            val output = tool.execute(args(input))
            val checked = UIMessagePart.Tool(id, tool.name, input, output = output, callGroupId = group)
                .withChatImageArgumentValidation()
            assertEquals(output, checked.output)
            assertNotNull(checked.validationFailure)
            return checked
        }
        val first = failure("missing-1")
        var messages = listOf(UIMessage.user("edit"), message(first))
        assertFalse(chatImageArgumentRecoveryExhausted(messages))
        val feedback = messages.withToolValidationFeedback().last().toText()
        assertTrue(feedback.contains("reference_image_ids"))
        assertTrue(feedback.contains("list_chat_images"))
        messages += message(failure("missing-2"))
        assertTrue(chatImageArgumentRecoveryExhausted(messages))
        val restored = Json.decodeFromString<List<UIMessage>>(Json.encodeToString(messages))
        assertTrue(chatImageArgumentRecoveryExhausted(restored))
        assertTrue(chatImageArgumentRecoveryExhausted(restored + UIMessage.user("feedback").copy(isSynthetic = true)))
        assertFalse(chatImageArgumentRecoveryExhausted(restored + UIMessage.user("try again")))
        assertFalse(chatImageArgumentRecoveryExhausted(listOf(UIMessage.user("edit"), message(first), message(failure("missing-3", first.callGroupId!!)))))
    }

    @Test fun `image recovery counts schema failures but excludes submitted backend failures and other tools`() {
        val rejected = UIMessagePart.Tool("call", "generate_image", "{}").withValidationFailure("missing prompt")
        val second = rejected.copy(toolCallId = "second")
        assertTrue(chatImageArgumentRecoveryExhausted(listOf(UIMessage.user("draw"), message(rejected), message(second))))
        val unrelated = rejected.copy(toolName = "search")
        assertFalse(chatImageArgumentRecoveryExhausted(listOf(message(rejected), message(unrelated))))
        val failed = resultTool(status = "failed", images = false)
        assertSame(failed, failed.withChatImageArgumentValidation())
        assertFalse(chatImageArgumentRecoveryExhausted(listOf(message(failed), message(failed))))
    }

    @Test fun `multiple references retain specified order`() {
        val sources = listOf(ChatImageSource("first", "file:///1.png"), ChatImageSource("second", "file:///2.png"))
        val request = resolveChatImageRequest("edit_image", args("""{"prompt":"combine","reference_image_ids":["second","first","second"]}"""), sources, model)
        assertEquals(listOf("second", "first"), request.referenceIds)
    }

    @Test fun `arbitrary paths unknown handles empty references and invalid sizes are rejected`() {
        val invalid = listOf(
            """{"prompt":"edit","reference_image_ids":["file:///secret.png"]}""",
            """{"prompt":"edit","reference_image_ids":[]}""",
            """{"prompt":"edit","count":0}""",
            """{"prompt":"edit","count":"2"}""",
            """{"prompt":"edit","size":"../file"}""",
        )
        invalid.forEach { value ->
            try {
                resolveChatImageRequest("edit_image", args(value), listOf(ChatImageSource("allowed", "file:///ok.png")), model)
                fail("Accepted invalid request: $value")
            } catch (_: IllegalArgumentException) {
            } catch (_: IllegalStateException) {
            }
        }
    }

    @Test fun `persisted tool retains prompt handles output and source relationships`() {
        val request = generatedRequest.copy(referenceIds = listOf("uploaded_1"))
        val original = resultTool().withChatImageTask(ChatImageTask("call", request, "completed", listOf(ChatImageResult("generated_1", "file:///cat.png"))))
        val json = Json { encodeDefaults = true }
        val restored = json.decodeFromString<UIMessage>(json.encodeToString(message(original)))
        assertEquals(original.chatImageTask, restored.getTools().single().chatImageTask)
        val source = chatImageSources(listOf(restored)).single()
        assertEquals(request, source.request)
        assertEquals("generated_1", source.id)
        assertEquals("call", source.taskId)
    }

    @Test fun `catalogue follows selected branch and regeneration excludes old response`() {
        val user = UIMessage.user("draw")
        val old = message(resultTool())
        val alternative = UIMessage.assistant("").copy(parts = listOf(UIMessagePart.Image("file:///unselected.png")))
        val source = Conversation(assistantId = Uuid.random(), messageNodes = listOf(
            MessageNode.of(user), MessageNode(messages = listOf(old, alternative), selectIndex = 0),
        ))
        assertEquals("generated_1", chatImageSources(source.currentMessages).single().id)
        val mapped = generationContextConversation(source, 1, listOf(user, UIMessage.assistant("new")), listOf(source.messageNodes[1].id))
        assertTrue(chatImageSources(mapped.currentMessages).isEmpty())
    }

    @Test fun `listing exposes older images and original requests without file paths`() = runBlocking {
        val originals = listOf(message(resultTool()), UIMessage.user("after compression"))
        val tools = createChatImageTools(model, { originals }) { _, _ -> error("No generation expected") }
        val output = tools.single { it.name == "list_chat_images" }.execute(args("""{"offset":0,"limit":1}"""))
            .filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(output.contains("generated_1"))
        assertTrue(output.contains(generatedRequest.prompt))
        assertFalse(output.contains("file:"))
    }

    @Test fun `interrupted and cancelled tasks retain completed images and retry only missing images`() {
        val partial = resultTool(status = "running")
        val stopped = partial.finishChatImageTask("cancelled", "stopped")
        assertEquals("cancelled", stopped.chatImageTask?.status)
        assertEquals(1, stopped.output.filterIsInstance<UIMessagePart.Image>().size)
        assertTrue(stopped.canRetryChatImage())
        assertEquals(generatedRequest.copy(count = 1), stopped.chatImageRetryRequest())
        val retried = stopped.withChatImageTask(stopped.chatImageTask!!.copy(retryCallId = "retry"))
        assertFalse(retried.canRetryChatImage())
        assertTrue(resultTool(status = "failed", images = false).canRetryChatImage())
        assertEquals(stopped, stopped.finishChatImageTask("interrupted", "interrupted"))
    }

    @Test fun `duplicate tool request in same user turn reuses saved task but next user turn can generate`() {
        val first = resultTool()
        val messages = listOf(UIMessage.user("draw"), message(first))
        assertNotNull(duplicateChatImageTask(messages, generatedRequest, "second-call"))
        assertNull(duplicateChatImageTask(messages + UIMessage.user("again"), generatedRequest, "second-call"))
        val manual = UIMessagePart.Tool("retry", "generate_image", "{}", metadata = buildJsonObject { put("chat_image_retry", "call") })
        assertNull(duplicateChatImageTask(messages + message(manual), generatedRequest, "retry"))
    }

    @Test fun `text only chat receives handles while originals retain viewable image`() {
        val originals = listOf(message(resultTool()))
        val projected = projectChatImageContext(originals, supportsImages = false)
        assertTrue(projected.single().getTools().single().output.none { it is UIMessagePart.Image })
        assertTrue(projected.single().getTools().single().output.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("generated_1") })
        assertEquals(1, originals.single().getTools().single().output.filterIsInstance<UIMessagePart.Image>().size)
        assertSame(originals, projectChatImageContext(originals, supportsImages = true))
    }

    @Test fun `manual retry arguments preserve original request exactly`() {
        val request = generatedRequest.copy(referenceIds = listOf("first", "second"))
        val sources = listOf(ChatImageSource("first", "file:///1.png"), ChatImageSource("second", "file:///2.png"))
        assertEquals(request, resolveChatImageRequest("edit_image", request.arguments(), sources, model))
    }
}
