package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class McpKeyRotationTest {
    private val keys = (1..20).map { McpApiKey(name = "密钥 $it", secret = "key-$it") }
    private val config = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(name = "test", keyPool = McpKeyPoolConfig(keys = keys)), url = "https://example.com/mcp")

    @Test fun `concurrent reservations distribute twenty calls exactly once per key then wrap`() = runBlocking {
        val rotation = McpKeyRotation()
        val selected = (1..20).map { async { rotation.select(config)!!.id } }.awaitAll()
        assertEquals(keys.map { it.id }.toSet(), selected.toSet())
        assertEquals(keys.first(), rotation.select(config))
    }

    @Test fun `skips cooling invalid exhausted disabled and incompatible then resumes cooldown`() = runBlocking {
        var time = 1000L
        val rotation = McpKeyRotation(now = { time })
        rotation.record(config, keys[0], McpKeyFailure(McpApiKeyStatus.COOLING, "limit", 2000))
        rotation.record(config, keys[1], McpKeyFailure(McpApiKeyStatus.INVALID, "invalid"))
        rotation.record(config, keys[2], McpKeyFailure(McpApiKeyStatus.QUOTA, "quota"))
        rotation.record(config, keys[3], McpKeyFailure(McpApiKeyStatus.INCOMPATIBLE, "tools"))
        val disabled = config.copy(commonOptions = config.commonOptions.copy(keyPool = config.commonOptions.keyPool!!.copy(keys = keys.mapIndexed { index, key -> key.copy(enabled = index != 4) })))
        assertEquals(keys[5], rotation.select(disabled))
        time = 2000
        assertEquals(McpApiKeyStatus.UNCHECKED, rotation.runtime(config, keys[0]).effectiveStatus(time))
        assertEquals(keys[0], rotation.select(config, keys.drop(1).map { it.id }.toSet()))
    }

    @Test fun `failover uses primary until failure and failed key is never repeated in one call`() = runBlocking {
        val rotation = McpKeyRotation()
        val primary = config.copy(commonOptions = config.commonOptions.copy(keyPool = config.commonOptions.keyPool!!.copy(mode = McpKeyRotationMode.FAILOVER)))
        repeat(3) { assertEquals(keys[0], rotation.select(primary)) }
        assertEquals(keys[1], rotation.select(primary, setOf(keys[0].id)))
        rotation.record(primary, keys[0], McpKeyFailure(McpApiKeyStatus.INVALID, "invalid"))
        assertEquals(keys[1], rotation.select(primary))
    }

    @Test fun `restart restores cursor and cooldown without storing credentials`() = runBlocking {
        var serialized = ""
        val rotation = McpKeyRotation(persist = { serialized = Json.encodeToString(it) }, now = { 1000L })
        rotation.select(config)
        rotation.record(config, keys[1], McpKeyFailure(McpApiKeyStatus.COOLING, "limit", 5000))
        assertFalse(serialized.contains("key-1"))
        assertFalse(serialized.contains("example.com"))
        val restored = McpKeyRotation(Json.decodeFromString(serialized), now = { 1000L })
        assertEquals(keys[2], restored.select(config))
        assertEquals(5000L, restored.runtime(config, keys[1]).retryAt)
    }

    @Test fun `changed secret resets status and stats while rename preserves them`() = runBlocking {
        val rotation = McpKeyRotation()
        rotation.record(config, keys[0], McpKeyFailure(McpApiKeyStatus.INVALID, "invalid"))
        assertEquals(McpApiKeyStatus.INVALID, rotation.runtime(config, keys[0].copy(name = "rename")).status)
        assertEquals(McpApiKeyStatus.UNCHECKED, rotation.runtime(config, keys[0].copy(secret = "changed")).status)
        assertEquals(0L, rotation.runtime(config, keys[0].copy(secret = "changed")).failures)
        rotation.reconcile(emptyList())
        assertTrue(rotation.state.value.isEmpty())
    }

    @Test fun `HTTP and tool errors classified without treating generic forbidden network or bad arguments as key failures`() {
        val time = 1000L
        assertEquals(McpApiKeyStatus.INVALID, classifyMcpKeyFailure(McpKeyHttpException(401, null, "unauthorized"), time)!!.status)
        assertEquals(121000L, classifyMcpKeyFailure(McpKeyHttpException(429, "120", "limited"), time)!!.retryAt)
        assertEquals(McpApiKeyStatus.QUOTA, classifyMcpKeyFailure(McpKeyHttpException(429, null, "insufficient credits"), time)!!.status)
        assertNull(classifyMcpKeyFailure(McpKeyHttpException(403, null, "forbidden"), time))
        assertNull(classifyMcpKeyFailure(java.io.IOException("Network unreachable"), time))
        assertNull(classifyMcpKeyFailure(McpKeyHttpException(503, null, "rate limit exceeded"), time))
        assertEquals(McpApiKeyStatus.QUOTA, classifyMcpKeyFailure(CallToolResult(listOf(TextContent("quota exceeded")), isError = true), time)!!.status)
        assertEquals(McpApiKeyStatus.INVALID, classifyMcpKeyFailure(CallToolResult(listOf(TextContent("invalid api key")), isError = true), time)!!.status)
        assertNull(classifyMcpKeyFailure(CallToolResult(listOf(TextContent("rate limit exceeded")), isError = false), time))
        assertEquals(McpApiKeyStatus.INVALID, classifyMcpKeyFailure(CallToolResult(emptyList(), isError = true,
            structuredContent = kotlinx.serialization.json.buildJsonObject { put("code", kotlinx.serialization.json.JsonPrimitive("invalid_api_key")) }), time)!!.status)
        assertEquals(McpApiKeyStatus.QUOTA, classifyMcpKeyFailure(CallToolResult(listOf(TextContent("""{"error":{"code":"insufficient_quota"}}""")), isError = true), time)!!.status)
        assertNull(classifyMcpKeyFailure(CallToolResult(listOf(TextContent("invalid query parameter")), isError = true), time))
    }

    @Test fun `Retry-After supports seconds dates and invalid fallback`() {
        val time = 1000L
        assertEquals(61000L, retryAfterMillis("60", time))
        val future = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(120000).atZone(ZoneOffset.UTC))
        assertEquals(120000L, retryAfterMillis(future, time))
        assertNull(retryAfterMillis("garbage", time))
        assertNull(retryAfterMillis("-1", time))
    }
}
