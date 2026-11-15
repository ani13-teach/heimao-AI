package me.rerere.ai.provider.providers.openai

import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ImageToolTransportTest {
    private val setting = ProviderSetting.OpenAI(baseUrl = "https://image.example/v1", apiKey = "test-key")
    private val model = Model(modelId = "image-test", type = ModelType.IMAGE)
    private fun response(request: okhttp3.Request) = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
        .code(200).message("OK").body("""{"data":[{"b64_json":"aW1hZ2U=","output_format":"webp"}]}""".toResponseBody("application/json".toMediaType())).build()
    private fun close(client: OkHttpClient) {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    @Test fun `generation sends configured model size count headers and custom body`() = runBlocking {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("/v1/images/generations", chain.request().url.encodedPath)
            assertEquals("Bearer test-key", chain.request().header("Authorization"))
            assertEquals("test-header", chain.request().header("X-Image-Test"))
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            val fields = Json.parseToJsonElement(body).jsonObject
            assertEquals("image-test", fields["model"]?.jsonPrimitive?.content)
            assertEquals("black cat", fields["prompt"]?.jsonPrimitive?.content)
            assertEquals("2", fields["n"]?.jsonPrimitive?.content)
            assertEquals("1536x1024", fields["size"]?.jsonPrimitive?.content)
            assertEquals("high", fields["quality"]?.jsonPrimitive?.content)
            response(chain.request())
        }.build()
        try {
            val images = OpenAIProvider(client).generateImage(setting, ImageGenerationParams(
                model, "black cat", 2, "1536x1024",
                customHeaders = listOf(CustomHeader("X-Image-Test", "test-header")),
                customBody = listOf(CustomBody("quality", JsonPrimitive("high"))),
            )).toList()
            assertEquals("image/webp", images.single().mimeType)
            assertEquals("aW1hZ2U=", images.single().data)
        } finally { close(client) }
    }

    @Test fun `editing sends multiple reference files and generation parameters as multipart`() = runBlocking {
        val first = File.createTempFile("reference-one", ".png").apply { writeText("first-image") }
        val second = File.createTempFile("reference-two", ".webp").apply { writeText("second-image") }
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("/v1/images/edits", chain.request().url.encodedPath)
            assertEquals("test-header", chain.request().header("X-Image-Test"))
            val body = Buffer().also { chain.request().body!!.writeTo(it) }.readUtf8()
            assertTrue(body.contains("name=\"image[]\""))
            assertTrue(body.contains("first-image"))
            assertTrue(body.contains("second-image"))
            assertTrue(body.contains("watercolor"))
            assertTrue(body.contains("1024x1536"))
            assertTrue(body.contains("name=\"quality\""))
            response(chain.request())
        }.build()
        try {
            val images = OpenAIProvider(client).editImage(setting, ImageEditParams(
                model, "watercolor", listOf(first.absolutePath, second.absolutePath), size = "1024x1536",
                customHeaders = listOf(CustomHeader("X-Image-Test", "test-header")),
                customBody = listOf(CustomBody("quality", JsonPrimitive("high"))),
            )).toList()
            assertEquals(1, images.size)
        } finally { first.delete(); second.delete(); close(client) }
    }

    @Test fun `image connection failure is sent once and propagates`() = runBlocking {
        val count = AtomicInteger()
        val client = OkHttpClient.Builder().retryOnConnectionFailure(true).addInterceptor {
            count.incrementAndGet()
            throw IOException("connection lost")
        }.build()
        try {
            try {
                OpenAIProvider(client).generateImage(setting, ImageGenerationParams(model, "cat")).toList()
                fail("Failure must propagate")
            } catch (_: IOException) {
            }
            assertEquals(1, count.get())
        } finally { close(client) }
    }

    @Test fun `old image model settings decode with compatible capability defaults`() {
        val decoded = Json.decodeFromString<Model>("""{"modelId":"image-test","type":"IMAGE"}""")
        assertTrue(decoded.imageEditSupported)
        assertTrue(decoded.imageMultipleReferencesSupported)
        val configured = decoded.copy(imageEditSupported = false, imageMultipleReferencesSupported = false)
        assertEquals(configured, Json.decodeFromString<Model>(Json.encodeToString(configured)))
    }
}
