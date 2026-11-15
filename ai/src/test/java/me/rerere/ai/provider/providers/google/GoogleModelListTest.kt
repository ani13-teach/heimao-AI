package me.rerere.ai.provider.providers.google

import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.HttpException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class GoogleModelListTest {
    private val setting = ProviderSetting.Google(
        baseUrl = "https://relay.example/v1beta",
        apiKey = "test-key",
    )

    @Test
    fun `native response preserves names and model types and filters unsupported methods`() = withProvider(
        """{"models":[
            {"name":"models/gemini-chat","displayName":"Gemini Chat","supportedGenerationMethods":["generateContent","countTokens"]},
            {"name":"models/embedding-test","displayName":"Embedding","supportedGenerationMethods":["embedContent"]},
            {"name":"models/unsupported","displayName":"Unsupported","supportedGenerationMethods":["countTokens"]},
            {"name":"models/disabled","supportedGenerationMethods":[]}
        ]}""",
    ) { provider, requests ->
        val models = provider.listModels(setting)
        assertEquals(listOf("gemini-chat", "embedding-test"), models.map { it.modelId })
        assertEquals(listOf("Gemini Chat", "Embedding"), models.map { it.displayName })
        assertEquals(listOf(ModelType.CHAT, ModelType.EMBEDDING), models.map { it.type })
        assertEquals("/v1beta/models", requests.single().url.encodedPath)
        assertEquals("100", requests.single().url.queryParameter("pageSize"))
        assertEquals("test-key", requests.single().header("x-goog-api-key"))
    }

    @Test
    fun `relay models can omit optional display names and generation methods`() = withProvider(
        """{"models":[
            {"name":"models/gemini-minimal"},
            {"name":"models/gemini-null","displayName":null,"supportedGenerationMethods":null},
            {"name":"models/gemini-blank","displayName":"  ","supportedGenerationMethods":["generateContent"]},
            {"name":"models/embedding-test","supportedGenerationMethods":["embedContent"]}
        ]}""",
    ) { provider, _ ->
        val models = provider.listModels(setting)
        assertEquals(listOf("gemini-minimal", "gemini-null", "gemini-blank", "embedding-test"), models.map { it.modelId })
        assertEquals(models.map { it.modelId }, models.map { it.displayName })
        assertEquals(ModelType.EMBEDDING, models.last().type)
    }

    @Test
    fun `invalid entries do not discard the rest of a model list or truncate model ids`() = withProvider(
        """{"models":[null,{},true,{"name":null},{"name":""},{"name":"models/"},
            {"name":"models/vendor/gemini-chat"},{"name":"vendor/gemini-other"}
        ]}""",
    ) { provider, _ ->
        assertEquals(listOf("vendor/gemini-chat", "vendor/gemini-other"), provider.listModels(setting).map { it.modelId })
    }

    @Test
    fun `relay can return a data array with model ids`() = withProvider(
        """{"object":"list","data":[{"id":"gemini-chat"},{"id":"gemini-named","display_name":"Gemini Named"},{}]}""",
    ) { provider, _ ->
        val models = provider.listModels(setting)
        assertEquals(listOf("gemini-chat", "gemini-named"), models.map { it.modelId })
        assertEquals(listOf("gemini-chat", "Gemini Named"), models.map { it.displayName })
    }

    @Test
    fun `all pages are requested with encoded tokens and duplicate models are removed`() = withProvider(
        """{"models":[{"name":"models/gemini-first"}],"nextPageToken":"page+/= two"}""",
        """{"models":[{"name":"models/gemini-first"},{"name":"models/gemini-second"}],"nextPageToken":"last"}""",
        """{"models":[{"name":"models/embedding-last","supportedGenerationMethods":["embedContent"]}]}""",
    ) { provider, requests ->
        assertEquals(listOf("gemini-first", "gemini-second", "embedding-last"), provider.listModels(setting).map { it.modelId })
        assertEquals(listOf(null, "page+/= two", "last"), requests.map { it.url.queryParameter("pageToken") })
        assertTrue(requests.all { it.header("x-goog-api-key") == "test-key" })
    }

    @Test
    fun `repeated page tokens fail instead of requesting forever`() = withProvider(
        """{"models":[{"name":"models/gemini-first"}],"nextPageToken":"same"}""",
        """{"models":[{"name":"models/gemini-second"}],"nextPageToken":"same"}""",
    ) { provider, requests ->
        assertThrows(IllegalStateException::class.java) { runBlocking { provider.listModels(setting) } }
        assertEquals(2, requests.size)
    }

    @Test
    fun `HTTP failures keep the status and server message`() {
        for (status in listOf(401, 403, 404, 429, 500)) {
            withProvider("""{"error":{"message":"model list unavailable"}}""", status = status) { provider, _ ->
                val error = assertThrows(HttpException::class.java) { runBlocking { provider.listModels(setting) } }
                assertEquals(status, error.status)
                assertTrue(error.message.orEmpty().contains("model list unavailable"))
            }
        }
    }

    @Test
    fun `errors in a successful HTTP response are not treated as empty lists`() = withProvider(
        """{"error":{"message":"invalid API key"}}""",
    ) { provider, _ ->
        val error = assertThrows(HttpException::class.java) { runBlocking { provider.listModels(setting) } }
        assertTrue(error.message.orEmpty().contains("invalid API key"))
    }

    @Test
    fun `failed later pages do not return a partial model list`() = withProvider(
        """{"models":[{"name":"models/gemini-first"}],"nextPageToken":"second"}""",
        """{"error":{"message":"page unavailable"}}""",
    ) { provider, _ ->
        assertThrows(HttpException::class.java) { runBlocking { provider.listModels(setting) } }
    }

    @Test
    fun `empty native lists remain valid`() {
        for (body in listOf("{}", """{"models":[]}""", """{"data":[]}""")) {
            withProvider(body) { provider, _ -> assertTrue(provider.listModels(setting).isEmpty()) }
        }
    }

    private fun withProvider(
        vararg bodies: String,
        status: Int = 200,
        block: suspend (GoogleProvider, MutableList<Request>) -> Unit,
    ) = runBlocking {
        val requests = mutableListOf<Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val index = requests.size
            requests.add(request)
            check(index < bodies.size) { "Unexpected model list request" }
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(status)
                .message("Test response")
                .body(bodies[index].toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        try {
            block(GoogleProvider(client), requests)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}
