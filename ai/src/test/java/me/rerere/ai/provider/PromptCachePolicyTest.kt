package me.rerere.ai.provider

import kotlinx.serialization.json.*
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class PromptCachePolicyTest {
    private val key = conversationPromptCacheKey("assistant", "conversation")
    private val params = TextGenerationParams(model = Model(modelId = "gpt-test"), promptCacheKey = key)
    private val proxy = ProviderSetting.OpenAI(baseUrl = "https://relay.example/v1")

    @Test
    fun `identity is stable opaque scoped and within API limit`() {
        assertEquals(key, conversationPromptCacheKey("assistant", "conversation"))
        assertNotEquals(key, conversationPromptCacheKey("other", "conversation"))
        assertNotEquals(key, conversationPromptCacheKey("assistant", "other"))
        assertNotEquals(conversationPromptCacheKey("ab", "c"), conversationPromptCacheKey("a", "bc"))
        assertTrue(key.matches(Regex("hm-[0-9a-f]{32}")))
    }

    @Test
    fun `auto enables only exact official HTTPS host and model overrides channel`() {
        val automatic = proxy.copy(promptCacheKeyMode = PromptCacheKeyMode.AUTO)
        assertTrue(automatic.copy(baseUrl = "https://api.openai.com/v1").usesPromptCacheKey(params.model))
        for (url in listOf(proxy.baseUrl, "https://api.openai.com.evil/v1", "http://api.openai.com/v1")) {
            assertFalse(automatic.copy(baseUrl = url).usesPromptCacheKey(params.model))
        }
        assertTrue(proxy.usesPromptCacheKey(params.model))
        assertFalse(ProviderSetting.OpenAI().usesPromptCacheKey(params.model.copy(promptCacheKeyEnabled = false)))
        assertTrue(proxy.usesPromptCacheKey(params.model.copy(promptCacheKeyEnabled = true)))
        assertFalse(proxy.copy(promptCacheKeyMode = PromptCacheKeyMode.DISABLED).usesPromptCacheKey(params.model))
    }

    @Test
    fun `key injection preserves all caller owned values and unrelated fields`() {
        val provider = ProviderSetting.OpenAI()
        val body = buildJsonObject { put("model", "gpt-test") }
        val injected = body.withPromptCacheKey(provider, params)
        assertEquals(key, injected["prompt_cache_key"]?.jsonPrimitive?.content)
        assertEquals(1, body.size)
        assertEquals(key, body.withPromptCacheKey(proxy, params)["prompt_cache_key"]?.jsonPrimitive?.content)
        assertSame(body, body.withPromptCacheKey(proxy.copy(promptCacheKeyMode = PromptCacheKeyMode.AUTO), params))
        assertSame(body, body.withPromptCacheKey(proxy.copy(promptCacheKeyMode = PromptCacheKeyMode.DISABLED), params))
        assertSame(body, body.withPromptCacheKey(provider, params.copy(promptCacheKey = null)))
        for (name in listOf("prompt_cache_key", "promptCacheKey")) {
            for (value in listOf(JsonPrimitive("custom"), JsonPrimitive(""), JsonNull)) {
                val custom = JsonObject(body + (name to value))
                assertSame(custom, custom.withPromptCacheKey(provider, params))
            }
        }
    }

    @Test
    fun `routing toggle is independent defaults off and preserves headers case insensitively`() {
        fun request(provider: ProviderSetting.OpenAI, p: TextGenerationParams = params) = Request.Builder()
            .url(provider.baseUrl).header("X-SESSION-AFFINITY", "manual")
            .withSessionAffinity(provider, p).build()
        assertNull(request(proxy).header("session_id"))
        assertEquals("manual", request(proxy).header("x-session-affinity"))
        val enabled = request(proxy.copy(sessionAffinity = SessionAffinityMode.OPENAI))
        assertEquals(key, enabled.header("session_id"))
        assertEquals(key, enabled.header("x-client-request-id"))
        assertEquals(listOf("manual"), enabled.headers.values("x-session-affinity"))
        assertNull(enabled.header("x-session-id"))
        val router = request(proxy.copy(sessionAffinity = SessionAffinityMode.OPENROUTER))
        assertEquals(key, router.header("x-session-id"))
        assertNull(router.header("session_id"))
        assertNull(request(ProviderSetting.OpenAI(sessionAffinity = SessionAffinityMode.OPENAI)).header("session_id"))
        assertNull(request(proxy.copy(sessionAffinity = SessionAffinityMode.OPENAI), params.copy(promptCacheKey = null)).header("session_id"))
    }

    @Test
    fun `Claude requests preserve manual headers without adding route headers`() {
        fun request(provider: ProviderSetting, p: TextGenerationParams = params) = Request.Builder()
            .url("https://relay.example/v1/messages")
            .header("X-Session-Id", "manual-router")
            .header("SESSION_ID", "manual-session")
            .withSessionAffinity(provider, p).build()
        val claude = ProviderSetting.Claude(baseUrl = "https://relay.example/v1")
        for (caching in listOf(false, true)) {
            val req = request(claude.copy(promptCaching = caching))
            assertEquals(listOf("manual-session"), req.headers.values("session_id"))
            assertEquals(listOf("manual-router"), req.headers.values("x-session-id"))
            assertNull(req.header("x-session-affinity"))
            assertNull(req.header("x-client-request-id"))
        }
        assertNull(request(ProviderSetting.Claude()).header("x-session-affinity"))
        assertNull(request(ProviderSetting.Google()).header("x-session-affinity"))
    }

    @Test
    fun `Claude cache defaults and saved choices survive serialization and copying`() {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        for (provider in listOf(ProviderSetting.Claude(), json.decodeFromString<ProviderSetting.Claude>("{}"))) {
            assertTrue(provider.promptCaching)
            assertEquals(ClaudePromptCacheTtl.FIVE_MINUTES, provider.promptCacheTtl)
        }
        for (caching in listOf(false, true)) {
            for (ttl in ClaudePromptCacheTtl.entries) {
                val saved = """{"promptCaching":$caching,"promptCacheTtl":"${if (ttl == ClaudePromptCacheTtl.ONE_HOUR) "1h" else "5m"}","sessionAffinity":"OPENAI"}"""
                val configured = json.decodeFromString<ProviderSetting.Claude>(saved)
                assertEquals(caching, configured.promptCaching)
                assertEquals(ttl, configured.promptCacheTtl)
                val encoded = json.encodeToString(ProviderSetting.Claude.serializer(), configured)
                assertFalse(encoded.contains("sessionAffinity"))
                assertEquals(configured, json.decodeFromString<ProviderSetting.Claude>(encoded))
                val renamed = configured.copyProvider(name = "renamed") as ProviderSetting.Claude
                assertEquals(caching, renamed.promptCaching)
                assertEquals(ttl, renamed.promptCacheTtl)
            }
        }
    }

    @Test
    fun `missing channel mode defaults enabled and explicit modes are preserved`() {
        val json = Json { ignoreUnknownKeys = true }
        assertEquals(PromptCacheKeyMode.ENABLED, ProviderSetting.OpenAI().promptCacheKeyMode)
        val provider = json.decodeFromString<ProviderSetting.OpenAI>("{}")
        assertEquals(PromptCacheKeyMode.ENABLED, provider.promptCacheKeyMode)
        for (mode in PromptCacheKeyMode.entries) {
            val saved = """{"promptCacheKeyMode":"${mode.name}"}"""
            val configured = json.decodeFromString<ProviderSetting.OpenAI>(saved)
            assertEquals(mode, configured.promptCacheKeyMode)
            assertEquals(configured, json.decodeFromString<ProviderSetting.OpenAI>(json.encodeToString(ProviderSetting.OpenAI.serializer(), configured)))
        }
        assertEquals(SessionAffinityMode.OFF, provider.sessionAffinity)
        assertNull(json.decodeFromString<Model>("{}").promptCacheKeyEnabled)
        assertFalse(json.encodeToString(TextGenerationParams.serializer(), params).contains(key))
        assertEquals(provider, json.decodeFromString<ProviderSetting.OpenAI>(json.encodeToString(ProviderSetting.OpenAI.serializer(), provider)))
    }
}
