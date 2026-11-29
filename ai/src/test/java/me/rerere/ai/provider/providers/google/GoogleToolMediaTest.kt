package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.GoogleThoughtMetadata
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.ai.util.json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleToolMediaTest {
    private val png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII="
    private val image = UIMessagePart.Image("data:image/png;base64,$png")
    private val webp = UIMessagePart.Image("data:image/webp;base64,UklGRg==")

    private fun tool(name: String, vararg output: UIMessagePart) = UIMessagePart.Tool(
        toolCallId = "call_$name",
        toolName = name,
        input = "{}",
        output = output.toList(),
    )

    private fun history(vararg tools: UIMessagePart.Tool): List<UIMessage> = listOf(
        UIMessage.user("Draw a diagram"),
        UIMessage(role = MessageRole.ASSISTANT, parts = tools.toList() + UIMessagePart.Text("Image ready")),
        UIMessage.user("Change the labels to Chinese"),
    )

    private fun contents(messages: List<UIMessage>): JsonArray {
        val method = GoogleProvider::class.java.getDeclaredMethod("buildContents", List::class.java)
        method.isAccessible = true
        val client = OkHttpClient()
        return try {
            method.invoke(GoogleProvider(client), messages) as JsonArray
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun responses(contents: JsonArray): List<JsonObject> = contents.flatMap { message ->
        message.jsonObject.getValue("parts").jsonArray.mapNotNull { part ->
            part.jsonObject["functionResponse"]?.jsonObject
        }
    }

    private fun media(response: JsonObject) = response.getValue("parts").jsonArray.map {
        val part = it.jsonObject
        assertEquals(setOf("inlineData"), part.keys)
        part.getValue("inlineData").jsonObject.also { data ->
            assertEquals(setOf("mimeType", "data"), data.keys)
        }
    }

    @Test
    fun `tool images remain nested without optional media references`() {
        val result = responses(contents(history(tool("generate_image", UIMessagePart.Text("saved"), image)))).single()
        assertEquals("generate_image", result.getValue("name").jsonPrimitive.content)
        assertEquals(setOf("result"), result.getValue("response").jsonObject.keys)
        assertEquals("saved", result.getValue("response").jsonObject.getValue("result").jsonPrimitive.content)
        val data = media(result).single()
        assertEquals("image/png", data.getValue("mimeType").jsonPrimitive.content)
        assertEquals(png, data.getValue("data").jsonPrimitive.content)
    }

    @Test
    fun `parallel tools keep their own images in order in later turns`() {
        val messages = history(
            tool("generate_image", UIMessagePart.Text("first"), image, webp),
            tool("edit_image", UIMessagePart.Text("second"), webp),
        )
        val result = contents(messages)
        val responses = responses(result)
        assertEquals(listOf("generate_image", "edit_image"), responses.map { it.getValue("name").jsonPrimitive.content })
        assertEquals(listOf(png, "UklGRg=="), media(responses[0]).map { it.getValue("data").jsonPrimitive.content })
        assertEquals("UklGRg==", media(responses[1]).single().getValue("data").jsonPrimitive.content)
        assertEquals(listOf("user", "model", "user", "model", "user"), result.map { it.jsonObject.getValue("role").jsonPrimitive.content })
        assertEquals("Change the labels to Chinese", result.last().jsonObject.getValue("parts").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun `image only output has a response object and the full image`() {
        val response = responses(contents(history(tool("screenshot", image)))).single()
        assertTrue(response.getValue("response").jsonObject.isNotEmpty())
        assertEquals(png, media(response).single().getValue("data").jsonPrimitive.content)
    }

    @Test
    fun `unreadable image leaves no attachment or dangling reference`() {
        val response = responses(contents(history(tool(
            "generate_image", UIMessagePart.Text("saved"), UIMessagePart.Image("unsupported:image"),
        )))).single()
        assertEquals(setOf("name", "response"), response.keys)
        assertEquals(setOf("result"), response.getValue("response").jsonObject.keys)
        assertEquals("saved", response.getValue("response").jsonObject.getValue("result").jsonPrimitive.content)
    }

    @Test
    fun `text output and unconvertible output retain valid result objects`() {
        val results = responses(contents(history(
            tool("text_tool", UIMessagePart.Text("one"), UIMessagePart.Text("two")),
            tool("unconvertible_tool", UIMessagePart.Image("unsupported:image")),
        )))
        assertEquals(2, results.size)
        assertEquals("one\ntwo", results[0].getValue("response").jsonObject.getValue("result").jsonPrimitive.content)
        assertEquals(" ", results[1].getValue("response").jsonObject.getValue("result").jsonPrimitive.content)
        results.forEach { assertFalse(it.containsKey("parts")) }
    }

    @Test
    fun `tool attachments omit model thought metadata`() {
        val signed = image.copy(metadata = GoogleThoughtMetadata(thoughtSignature = "model-signature").toMetadata())
        val response = responses(contents(history(tool("generate_image", signed)))).single()
        assertEquals(png, media(response).single().getValue("data").jsonPrimitive.content)
    }

    @Test
    fun `ordinary image messages also send raw base64`() {
        val result = contents(listOf(UIMessage(role = MessageRole.USER, parts = listOf(image))))
        val data = result.single().jsonObject.getValue("parts").jsonArray.single().jsonObject.getValue("inlineData").jsonObject
        assertEquals(png, data.getValue("data").jsonPrimitive.content)
        assertEquals("image/png", data.getValue("mimeType").jsonPrimitive.content)
    }

    @Test(timeout = 30_000)
    fun `completion and streaming send tool images with later user messages`() = runBlocking {
        val completion = """{"candidates":[{"content":{"role":"model","parts":[{"text":"answer"}]},"finishReason":"STOP"}]}"""
        val requests = mutableListOf<JsonObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val buffer = Buffer()
            request.body!!.writeTo(buffer)
            requests += json.parseToJsonElement(buffer.readUtf8()).jsonObject
            val stream = request.url.queryParameter("alt") == "sse"
            val type = if (stream) "text/event-stream" else "application/json"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .header("Content-Type", type)
                .body((if (stream) "data: $completion\n\n" else completion).toResponseBody(type.toMediaType()))
                .build()
        }.build()
        try {
            val provider = GoogleProvider(client)
            val setting = ProviderSetting.Google(baseUrl = "https://relay.example/v1beta", apiKey = "test-key")
            val params = TextGenerationParams(model = Model(modelId = "gemini-test"))
            val messages = history(tool("generate_image", UIMessagePart.Text("saved"), image))
            assertEquals("STOP", provider.generateText(setting, messages, params).finishReason)
            assertEquals("STOP", provider.streamText(setting, messages, params).toList().filterIsInstance<StreamChunk.Finish>().single().finishReason)
            assertEquals(2, requests.size)
            requests.forEach { body ->
                val response = responses(body.getValue("contents").jsonArray).single()
                assertEquals(setOf("result"), response.getValue("response").jsonObject.keys)
                assertEquals(png, media(response).single().getValue("data").jsonPrimitive.content)
            }
            assertEquals(requests[0].getValue("contents"), requests[1].getValue("contents"))
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
