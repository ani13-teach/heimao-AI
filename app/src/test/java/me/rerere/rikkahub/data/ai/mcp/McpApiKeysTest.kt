package me.rerere.rikkahub.data.ai.mcp

import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class McpApiKeysTest {
    private val key = McpApiKey(name = "一", secret = "secret+with/slash=")
    private val base = McpServerConfig.StreamableHTTPServer(
        commonOptions = McpCommonOptions(name = "test", keyPool = McpKeyPoolConfig(keys = listOf(key))),
        url = "https://example.com/mcp?other=keep",
    )

    @Test fun `query key is encoded once and does not mutate stored URL`() {
        val effective = base.forApiKey(key)
        assertEquals(key.secret, effective.serverUrl.toHttpUrl().queryParameter("tavilyApiKey"))
        assertEquals("keep", effective.serverUrl.toHttpUrl().queryParameter("other"))
        assertFalse(base.url.contains(key.secret))
        assertNull(effective.commonOptions.keyPool)
    }

    @Test fun `header key replaces only the configured header ignoring case`() {
        val config = base.copy(commonOptions = base.commonOptions.copy(
            headers = listOf("authorization" to "old", "X-Other" to "keep"),
            keyPool = base.commonOptions.keyPool!!.copy(placement = McpKeyPlacement.HEADER, parameterName = "Authorization", valueTemplate = "Bearer {key}")))
        assertEquals(listOf("X-Other" to "keep", "Authorization" to "Bearer ${key.secret}"), config.forApiKey(key).commonOptions.headers)
        assertEquals(base.url, config.forApiKey(key).serverUrl)
    }

    @Test fun `legacy URL migration retains id tools and unrelated query parameters`() {
        val old = base.copy(url = "https://example.com/mcp?other=keep&tavilyApiKey=old%2Bkey", commonOptions = McpCommonOptions(name = "test", tools = listOf(McpTool(name = "tavily_search"))))
        val migrated = old.migrateLegacyApiKey()
        assertEquals(old.id, migrated.id)
        assertEquals(old.commonOptions.tools, migrated.commonOptions.tools)
        assertEquals("old+key", migrated.commonOptions.keyPool!!.keys.single().secret)
        assertEquals("https://example.com/mcp?other=keep", migrated.serverUrl)
        assertEquals(migrated, migrated.migrateLegacyApiKey())
    }

    @Test fun `legacy bearer migration removes manual authorization but preserves OAuth configs`() {
        val old = base.copy(commonOptions = McpCommonOptions(headers = listOf("Authorization" to "Bearer old-key", "Other" to "keep")))
        val migrated = old.migrateLegacyApiKey()
        assertEquals("old-key", migrated.commonOptions.keyPool!!.keys.single().secret)
        assertEquals(listOf("Other" to "keep"), migrated.commonOptions.headers)
        val oauth = old.copy(commonOptions = old.commonOptions.copy(oauth = McpOAuthState(enabled = true)))
        assertEquals(oauth, oauth.migrateLegacyApiKey())
    }

    @Test fun `batch import rejects different endpoint and skips duplicate plain and URL keys`() {
        val parsed = parseMcpApiKeys("${key.secret}\nnew-key\nnew-key\nhttps://example.com/mcp?tavilyApiKey=url-key\nhttps://other.com/mcp?tavilyApiKey=wrong\nhttps://example.com/other?tavilyApiKey=wrong\nbad key", base)
        assertEquals(listOf("new-key", "url-key"), parsed.secrets)
        assertEquals(2, parsed.duplicates)
        assertEquals(3, parsed.invalid)
    }

    @Test fun `twenty keys accepted and twenty one rejected without truncating`() {
        val keys = (1..20).map { McpApiKey(secret = "key-$it") }
        assertNull(McpKeyPoolConfig(keys = keys).validationError())
        assertNotNull(McpKeyPoolConfig(keys = keys + McpApiKey(secret = "overflow")).validationError())
        assertNotNull(McpKeyPoolConfig(keys = listOf(key, key.copy())).validationError())
    }

    @Test fun `old JSON loads without pool and new JSON round trips twenty keys`() {
        val json = Json { encodeDefaults = true }
        val old = json.decodeFromString<McpServerConfig>("""{"type":"streamable_http","url":"https://example.com/mcp","commonOptions":{"name":"test"}}""")
        assertNull(old.commonOptions.keyPool)
        val current = base.copy(commonOptions = base.commonOptions.copy(keyPool = McpKeyPoolConfig(keys = (1..20).map { McpApiKey(secret = "key-$it") })))
        assertEquals(current, json.decodeFromString<McpServerConfig>(json.encodeToString<McpServerConfig>(current)))
    }

    @Test fun `fingerprint ignores name enabled tools rotation but changes with binding`() {
        val renamed = key.copy(name = "renamed", enabled = false)
        assertEquals(base.keyFingerprint(key), base.keyFingerprint(renamed))
        assertEquals(base.keyFingerprint(key), base.copy(commonOptions = base.commonOptions.copy(tools = listOf(McpTool(name = "search")), keyPool = base.commonOptions.keyPool!!.copy(mode = McpKeyRotationMode.FAILOVER))).keyFingerprint(key))
        assertNotEquals(base.keyFingerprint(key), base.keyFingerprint(key.copy(secret = "changed")))
        assertNotEquals(base.keyFingerprint(key), base.copy(url = "https://example.com/other").keyFingerprint(key))
        assertFalse(base.keyFingerprint(key).contains(key.secret))
    }

    @Test fun `draft incomplete address and parameter can still render runtime state`() {
        val draft = base.copy(url = "", commonOptions = base.commonOptions.copy(keyPool = base.commonOptions.keyPool!!.copy(parameterName = "")))
        assertEquals(McpApiKeyStatus.UNCHECKED, McpKeyRotation().runtime(draft, key).status)
        assertNotNull(draft.keyPoolValidationError())
    }

    @Test fun `tool retry defaults keep legacy search readable and other tools opt in`() {
        assertTrue(Json.decodeFromString<McpTool>("""{"name":"tavily_search"}""").retryOnKeyFailure)
        assertTrue(Json.decodeFromString<McpTool>("""{"name":"tavily_extract"}""").retryOnKeyFailure)
        assertFalse(Json.decodeFromString<McpTool>("""{"name":"send_message"}""").retryOnKeyFailure)
        assertFalse(Json.decodeFromString<McpTool>("""{"name":"tavily_search","retryOnKeyFailure":false}""").retryOnKeyFailure)
    }

    @Test fun `errors and debug strings do not reveal secrets`() {
        assertFalse(key.toString().contains(key.secret))
        assertFalse(base.commonOptions.keyPool.toString().contains(key.secret))
        assertFalse(base.redactKeyError("bad ${key.secret} ${java.net.URLEncoder.encode(key.secret, "UTF-8")}").contains(key.secret))
    }
}
