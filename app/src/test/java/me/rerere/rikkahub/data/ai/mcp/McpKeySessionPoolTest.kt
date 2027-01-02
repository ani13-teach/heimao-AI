package me.rerere.rikkahub.data.ai.mcp

import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class McpKeySessionPoolTest {
    private val keys = (1..20).map { McpApiKey(name = "密钥 $it", secret = "key-$it") }
    private val tool = Tool(name = "tavily_search", inputSchema = ToolSchema())
    private val emptyArgs = JsonObject(emptyMap())
    private val success = CallToolResult(listOf(TextContent("ok")))
    private var config = McpServerConfig.StreamableHTTPServer(commonOptions = McpCommonOptions(name = "test", tools = listOf(McpTool(name = "tavily_search", inputSchema = tool.inputSchema.toInputSchema())), keyPool = McpKeyPoolConfig(keys = keys)), url = "https://example.com/mcp")
    private val rotation = McpKeyRotation()
    private val clients = mutableListOf<FakeClient>()
    private val calls = mutableListOf<String>()
    private var behavior: suspend (FakeClient) -> CallToolResult = { success }
    private var connectionBehavior: suspend (FakeClient) -> Unit = {}
    private var now = 1000L
    private var active = true
    private var timeout = 30_000L

    private inner class FakeClient(val resolved: McpServerConfig) : McpKeyClient {
        var closed = false
        var connects = 0
        override suspend fun connect(): List<Tool> { connects++; connectionBehavior(this); return listOf(tool) }
        override suspend fun listTools(): List<Tool> = listOf(tool)
        override suspend fun callTool(name: String, args: JsonObject, timeoutMillis: Long): CallToolResult {
            assertEquals(timeout, timeoutMillis)
            assertFalse(closed)
            calls.add(resolved.serverUrl)
            return behavior(this)
        }
        override suspend fun close() { closed = true }
    }

    private fun pool() = McpKeySessionPool(rotation, { if (active) config else null },
        { effective -> FakeClient(effective).also { clients.add(it) } }, { _, tools ->
            config = config.copy(commonOptions = config.commonOptions.copy(tools = mergeMcpTools(config.commonOptions.tools, tools)))
        }, { _, _ -> }, { now }, { timeout })

    @Test fun `twenty calls rotate correctly cache stays bounded and failover reuses connection`() = runBlocking {
        val pool = pool()
        repeat(20) { pool.callTool(config.id, "tavily_search", emptyArgs) }
        assertEquals(keys.map { it.secret }, calls.map { it.toHttpUrl().queryParameter("tavilyApiKey") })
        assertTrue(clients.count { !it.closed } <= 20)
        config = config.copy(commonOptions = config.commonOptions.copy(keyPool = config.commonOptions.keyPool!!.copy(mode = McpKeyRotationMode.FAILOVER)))
        repeat(3) { pool.callTool(config.id, "tavily_search", emptyArgs) }
        assertEquals(1, clients.count { it.resolved.serverUrl.endsWith("=key-1") })
        assertEquals(20, clients.size)
        now += 300_001
        pool.trimIdle()
        assertTrue(clients.all { it.closed })
    }

    @Test fun `connection cache evicts oldest idle entry across services`() = runBlocking {
        val servers = (1..21).map { config.copy(id = kotlin.uuid.Uuid.random(), commonOptions = config.commonOptions.copy(
            keyPool = McpKeyPoolConfig(keys = listOf(McpApiKey(secret = "server-key-$it")))) ) }.associateBy { it.id }
        val pool = McpKeySessionPool(rotation, { servers[it] }, { FakeClient(it).also(clients::add) }, { _, _ -> }, { _, _ -> }, { now })
        servers.keys.forEach { pool.callTool(it, "tavily_search", emptyArgs) }
        assertEquals(21, clients.size)
        assertEquals(20, clients.count { !it.closed })
        assertTrue(clients.first().closed)
    }

    @Test fun `structured tool error remains structured while credentials are hidden`() = runBlocking {
        behavior = { CallToolResult(listOf(TextContent("invalid parameter ${keys[0].secret}")), isError = true,
            structuredContent = kotlinx.serialization.json.buildJsonObject {
                put("code", kotlinx.serialization.json.JsonPrimitive("invalid_arguments"))
                put("detail", kotlinx.serialization.json.JsonPrimitive(keys[0].secret))
            }) }
        val result = pool().callTool(config.id, "tavily_search", emptyArgs)
        assertEquals("invalid_arguments", (result.structuredContent!!["code"] as kotlinx.serialization.json.JsonPrimitive).content)
        assertFalse(result.toString().contains(keys[0].secret))
        assertEquals(1, calls.size)
    }

    @Test fun `unflagged Tavily quota advances to next key and successful calls keep rotating`() = runBlocking {
        val exhausted = CallToolResult(listOf(TextContent("""{"error":"Search failed","status":432,"detail":{"error":"This request exceeds your plan's set usage limit."}}""")), isError = false)
        behavior = { if (it.resolved.serverUrl.endsWith("=key-1")) exhausted else success }
        val pool = pool()
        assertEquals(success, pool.callTool(config.id, "tavily_search", emptyArgs))
        assertEquals(listOf("key-1", "key-2"), calls.map { it.toHttpUrl().queryParameter("tavilyApiKey") })
        assertEquals(McpApiKeyStatus.QUOTA, rotation.runtime(config, keys[0]).status)
        assertEquals(0L, rotation.runtime(config, keys[0]).successes)
        assertEquals(1L, rotation.runtime(config, keys[0]).failures)
        assertEquals(1L, rotation.runtime(config, keys[1]).successes)
        assertEquals(success, pool.callTool(config.id, "tavily_search", emptyArgs))
        assertEquals("key-3", calls.last().toHttpUrl().queryParameter("tavilyApiKey"))
    }

    @Test fun `unflagged Tavily errors honor retry switch and redact credentials without changing raw flag`() = runBlocking {
        config = config.copy(commonOptions = config.commonOptions.copy(tools = listOf(config.commonOptions.tools.single().copy(retryOnKeyFailure = false))))
        behavior = { CallToolResult(listOf(TextContent("""{"error":"Search failed","status":432,"detail":{"error":"This request exceeds your plan's set usage limit. ${keys[0].secret}"}}""")), isError = false) }
        val result = pool().callTool(config.id, "tavily_search", emptyArgs)
        assertEquals(false, result.isError)
        assertEquals(1, calls.size)
        assertFalse(result.toString().contains(keys[0].secret))
        assertEquals(McpApiKeyStatus.QUOTA, rotation.runtime(config, keys[0]).status)
    }

    @Test fun `unflagged Tavily parameter errors never retry or count as successful calls`() = runBlocking {
        behavior = { CallToolResult(listOf(TextContent("""{"error":"invalid query parameter","status":400}""")), isError = false) }
        pool().callTool(config.id, "tavily_search", emptyArgs)
        assertEquals(1, calls.size)
        assertEquals(0L, rotation.runtime(config, keys[0]).successes)
        assertEquals(0L, rotation.runtime(config, keys[0]).failures)
    }

    @Test fun `tool error rotates only after classifying key failure and caps attempts at three`() = runBlocking {
        behavior = { CallToolResult(listOf(TextContent("invalid api key")), isError = true) }
        val pool = pool()
        try { pool.callTool(config.id, "tavily_search", emptyArgs); fail("expected failure") } catch (e: McpClientUnavailableException) { assertTrue(e.message!!.contains("3")) }
        assertEquals(3, calls.size)
        assertEquals(3, rotation.state.value[config.id]!!.keys.values.count { it.status == McpApiKeyStatus.INVALID })
    }

    @Test fun `non retryable tool returns first error and never resubmits`() = runBlocking {
        config = config.copy(commonOptions = config.commonOptions.copy(tools = listOf(config.commonOptions.tools.single().copy(retryOnKeyFailure = false))))
        behavior = { CallToolResult(listOf(TextContent("invalid api key")), isError = true) }
        assertTrue(pool().callTool(config.id, "tavily_search", emptyArgs).isError == true)
        assertEquals(1, calls.size)
    }

    @Test fun `network errors and ordinary parameter errors never rotate`() = runBlocking {
        val pool = pool()
        behavior = { throw java.io.IOException("connection reset") }
        try { pool.callTool(config.id, "tavily_search", emptyArgs); fail("expected network error") } catch (_: McpClientUnavailableException) { }
        assertEquals(1, calls.size)
        assertTrue(rotation.state.value[config.id]!!.keys.isEmpty())
        calls.clear()
        behavior = { CallToolResult(listOf(TextContent("invalid parameter")), isError = true) }
        assertTrue(pool.callTool(config.id, "tavily_search", emptyArgs).isError == true)
        assertEquals(1, calls.size)
    }

    @Test fun `connection authentication failure moves to next credential before submitting tool`() = runBlocking {
        connectionBehavior = { if (it.resolved.serverUrl.endsWith("=key-1")) throw McpKeyHttpException(401, null, "unauthorized") }
        assertEquals(success, pool().callTool(config.id, "tavily_search", emptyArgs))
        assertEquals(1, calls.size)
        assertTrue(clients.first().closed)
        assertEquals(McpApiKeyStatus.INVALID, rotation.runtime(config, keys[0]).status)
    }

    @Test fun `active connection survives edits until call finishes while next call uses new secret`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        behavior = { started.complete(Unit); finish.await(); assertFalse(it.closed); success }
        val pool = pool()
        val call = async { pool.callTool(config.id, "tavily_search", emptyArgs) }
        started.await()
        val first = clients.single()
        config = config.copy(commonOptions = config.commonOptions.copy(keyPool = config.commonOptions.keyPool!!.copy(
            mode = McpKeyRotationMode.FAILOVER, keys = keys.mapIndexed { index, key -> if (index == 0) key.copy(secret = "new-secret") else key })))
        pool.reconcile()
        assertFalse(first.closed)
        finish.complete(Unit)
        call.await()
        assertTrue(first.closed)
        behavior = { success }
        pool.callTool(config.id, "tavily_search", emptyArgs)
        assertTrue(calls.last().contains("new-secret"))
    }

    @Test fun `simultaneous tool calls reserve distinct credentials and cancellation releases leases`() = runBlocking {
        val entered = List(4) { CompletableDeferred<Unit>() }
        val release = CompletableDeferred<Unit>()
        behavior = { entered[calls.size - 1].complete(Unit); release.await(); success }
        val pool = pool()
        val jobs = (1..4).map { async { pool.callTool(config.id, "tavily_search", emptyArgs) } }
        entered.forEach { it.await() }
        assertEquals(4, calls.distinct().size)
        jobs.first().cancelAndJoin()
        assertTrue(clients.first().closed)
        release.complete(Unit)
        jobs.drop(1).awaitAll()
        active = false
        pool.reconcile()
        assertTrue(clients.all { it.closed })
    }

    @Test fun `incompatible tools are skipped before submission and manual refresh updates baseline`() = runBlocking {
        config = config.copy(commonOptions = config.commonOptions.copy(tools = listOf(McpTool(name = "different"))))
        val pool = pool()
        try { pool.callTool(config.id, "tavily_search", emptyArgs); fail("expected incompatible tools") } catch (_: McpClientUnavailableException) { }
        assertTrue(calls.isEmpty())
        assertEquals(McpApiKeyStatus.INCOMPATIBLE, rotation.runtime(config, keys[0]).status)
        pool.connect(config.id, refreshTools = true)
        assertEquals(listOf("tavily_search"), config.commonOptions.tools.map { it.name })
        assertEquals(McpApiKeyStatus.AVAILABLE, rotation.runtime(config, keys[0]).status)
    }

    @Test fun `old request cannot replace runtime state after secret was edited`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finishOld = CompletableDeferred<Unit>()
        behavior = { if (it.resolved.serverUrl.contains("key-1")) { entered.complete(Unit); finishOld.await() }; success }
        val pool = pool()
        val old = async { pool.callTool(config.id, "tavily_search", emptyArgs) }
        entered.await()
        val changed = keys[0].copy(secret = "changed-secret")
        config = config.copy(commonOptions = config.commonOptions.copy(keyPool = config.commonOptions.keyPool!!.copy(
            mode = McpKeyRotationMode.FAILOVER, keys = listOf(changed))))
        pool.reconcile()
        pool.callTool(config.id, "tavily_search", emptyArgs)
        val freshState = rotation.runtime(config, changed)
        finishOld.complete(Unit)
        old.await()
        assertEquals(freshState, rotation.runtime(config, changed))
        assertEquals(1L, freshState.successes)
    }

    @Test fun `parent timeout propagates cancellation without trying another key`() = runBlocking {
        behavior = { CompletableDeferred<Unit>().await(); success }
        try {
            kotlinx.coroutines.withTimeout(100) { pool().callTool(config.id, "tavily_search", emptyArgs) }
            fail("expected parent timeout")
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) { }
        assertEquals(1, calls.size)
        assertTrue(clients.single().closed)
    }

    @Test fun `updated timeout is used by the next call on an existing session`() = runBlocking {
        config = config.copy(commonOptions = config.commonOptions.copy(
            keyPool = config.commonOptions.keyPool!!.copy(mode = McpKeyRotationMode.FAILOVER),
        ))
        val pool = pool()
        assertEquals(success, pool.callTool(config.id, "tavily_search", emptyArgs))
        timeout = 50
        behavior = { CompletableDeferred<Unit>().await(); success }
        try {
            pool.callTool(config.id, "tavily_search", emptyArgs)
            fail("expected updated timeout")
        } catch (e: McpClientUnavailableException) {
            assertTrue(e.message!!.contains("0.05 秒"))
        }
        assertEquals(1, clients.size)
        assertTrue(clients.single().closed)
    }

    @Test fun `timeout stops the call and returned errors redact key secrets`() = runBlocking {
        timeout = 50
        behavior = { CompletableDeferred<Unit>().await(); success }
        try { pool().callTool(config.id, "tavily_search", emptyArgs); fail("expected timeout") } catch (e: McpClientUnavailableException) { assertTrue(e.message!!.contains("0.05 秒")) }
        assertTrue(clients.single().closed)
        behavior = { throw IllegalStateException("failed ${keys[1].secret}") }
        try { pool().callTool(config.id, "tavily_search", emptyArgs); fail("expected failure") } catch (e: McpClientUnavailableException) { assertFalse(e.message!!.contains(keys[1].secret)) }
    }
}
