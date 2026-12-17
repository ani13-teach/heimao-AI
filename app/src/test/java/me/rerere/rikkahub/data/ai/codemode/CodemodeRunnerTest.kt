package me.rerere.rikkahub.data.ai.codemode

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.*
import me.rerere.rikkahub.data.ai.ToolCheckpointException
import me.rerere.rikkahub.data.ai.executeToolCalls
import me.rerere.rikkahub.data.ai.validateToolCallForExecution
import me.rerere.rikkahub.data.ai.tools.createSearchTools
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.data.model.Assistant
import me.rerere.rikkahub.service.shouldUseExternalWebSearch
import me.rerere.ai.provider.Model
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class CodemodeRunnerTest {
    private fun request(id: Int, name: String, args: String = "{}") = buildJsonObject {
        put("kind", "call"); put("a", id); put("b", name); put("c", args)
    }
    private fun packet(events: List<JsonObject>) = buildJsonObject {
        put("pending", false); put("events", JsonArray(events))
    }.toString()
    private fun done(value: JsonElement) = buildJsonObject {
        put("kind", "done"); put("a", true); put("b", value.toString())
    }
    private inner class Vm(private val initial: List<JsonObject>, val consume: (Int, Boolean, String) -> JsonElement) : CodemodeVm {
        var closed = false
        var interrupted = false
        val delivered = mutableListOf<Int>()
        override suspend fun start(tools: String, code: String) = packet(initial)
        override suspend fun deliver(id: Int, ok: Boolean, payload: String): String {
            delivered += id
            val value = consume(id, ok, payload)
            return packet(if (delivered.size == initial.size) listOf(done(value)) else emptyList())
        }
        override suspend fun pump(): String = error("No pending JS jobs")
        override fun interrupt() { interrupted = true }
        override suspend fun close() { closed = true }
    }
    private fun tool(name: String = "records", approval: Boolean = false, parallel: Boolean = false) = Tool(
        name, "Read records", needsApproval = { approval }, supportsParallelCalls = parallel,
        execute = { listOf(UIMessagePart.Text("{}")) },
    )

    private suspend fun collectProgress(
        createVm: suspend (Long) -> CodemodeVm,
        invoke: suspend (Tool, JsonElement, String) -> List<UIMessagePart>,
        source: String = "await tools.records({})",
        definitions: List<Tool> = listOf(tool()),
        persist: (CodemodeExecution) -> Unit = {},
    ): List<CodemodeExecution> = flow {
        var current = UIMessagePart.Tool("parent", "codemode", "{}")
        executeToolCalls(
            calls = listOf(current),
            canRunInParallel = { false },
            execute = {
                val result = CodemodeRunner(createVm, invoke, { trace ->
                    current = current.withCodemodeExecution(trace)
                    persist(trace)
                }, onFinished = { finished ->
                    current = current.withCodemodeExecution(finished.execution).copy(output = finished.output)
                    persist(finished.execution)
                }, onProgress = { emit(current.codemodeExecution!!) })
                    .run(source, definitions, "parent")
                assertEquals(result.output, current.output)
                current
            },
            onCompleted = { emit(it.codemodeExecution!!) },
        )
    }.toList()

    @Test fun `normal progress and final output publish through a real flow`() = runBlocking {
        val vm = Vm(listOf(request(1, "records"))) { _, _, _ -> JsonPrimitive("done") }
        val values = collectProgress({ vm }, { _, _, _ -> listOf(UIMessagePart.Text("{}")) })
        assertEquals(CodemodeStatus.RUNNING, values.first().status)
        assertEquals(CodemodeStatus.SUCCEEDED, values.last().status)
        assertEquals(CodemodeStatus.SUCCEEDED, values.last().operations.single().status)
        assertTrue(values.any { it.status == CodemodeStatus.RUNNING && it.operations.isNotEmpty() })
        assertTrue(vm.closed)
    }

    @Test fun `script rejection retains queued successes without emitting during cleanup`() = runBlocking {
        withTimeout(5000) {
            val thirdReturned = CompletableDeferred<Unit>()
            var closed = false
            val vm = object : CodemodeVm {
                override suspend fun start(tools: String, code: String) = packet(listOf(
                    request(1, "read"), request(2, "read"), request(3, "read"), request(4, "wait"),
                ))
                override suspend fun deliver(id: Int, ok: Boolean, payload: String): String {
                    if (ok) return packet(emptyList())
                    thirdReturned.await()
                    yield()
                    return packet(listOf(buildJsonObject {
                        put("kind", "done"); put("a", false); put("b", payload)
                    }))
                }
                override suspend fun pump(): String = error("No pending JS jobs")
                override fun interrupt() = Unit
                override suspend fun close() { closed = true }
            }
            val persisted = mutableListOf<CodemodeExecution>()
            val values = collectProgress({ vm }, { definition, _, id ->
                if (definition.name == "wait") awaitCancellation()
                if (id == "parent:2") throw IOException("Request timed out")
                if (id == "parent:3") thirdReturned.complete(Unit)
                listOf(UIMessagePart.Text("{}"))
            }, definitions = listOf(tool("read", parallel = true), tool("wait", parallel = true)),
                persist = { persisted += it })
            val final = values.last()
            assertEquals(CodemodeStatus.FAILED, final.status)
            assertEquals("Request timed out", final.error)
            assertEquals("Request timed out", final.operations[1].error)
            assertEquals(listOf(CodemodeStatus.SUCCEEDED, CodemodeStatus.FAILED, CodemodeStatus.SUCCEEDED, CodemodeStatus.CANCELLED),
                final.operations.map { it.status })
            assertEquals(final, persisted.last())
            assertTrue(closed)
        }
    }

    @Test fun `deadline persists final state and caller publishes it outside cleanup`() = runBlocking {
        val vm = Vm(listOf(request(1, "records"))) { _, _, _ -> JsonNull }
        var saved: CodemodeExecution? = null
        val values = collectProgress({ vm }, { _, _, _ -> awaitCancellation() },
            source = "// @options: {\"timeout_ms\":100}\nawait tools.records({})",
            persist = { saved = it })
        assertEquals(CodemodeStatus.FAILED, values.last().status)
        assertEquals("Execution timed out", values.last().error)
        assertEquals(CodemodeStatus.CANCELLED, values.last().operations.single().status)
        assertEquals(saved, values.last())
        assertTrue(vm.closed)
    }

    @Test fun `VM failure preserves its error and publishes once after cleanup`() = runBlocking {
        var finalSaves = 0
        val values = collectProgress({ throw IOException("VM unavailable") }, { _, _, _ -> emptyList() },
            persist = { if (it.status != CodemodeStatus.RUNNING) finalSaves++ })
        assertEquals(listOf(CodemodeStatus.RUNNING, CodemodeStatus.FAILED), values.map { it.status })
        assertEquals("VM unavailable", values.last().error)
        assertEquals(1, finalSaves)
    }

    @Test fun `cancelled flow persists terminal state and preserves original cancellation`() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val vm = Vm(listOf(request(1, "records"))) { _, _, _ -> JsonNull }
            var saved: CodemodeExecution? = null
            var failure: Throwable? = null
            val job = launch {
                failure = runCatching {
                    collectProgress({ vm }, { _, _, _ -> started.complete(Unit); awaitCancellation() },
                        persist = { saved = it })
                }.exceptionOrNull()
            }
            started.await()
            job.cancel(CancellationException("user stopped"))
            job.join()
            assertTrue(failure is CancellationException)
            assertEquals("user stopped", failure?.message)
            assertEquals(CodemodeStatus.CANCELLED, saved!!.status)
            assertEquals(CodemodeStatus.CANCELLED, saved.operations.single().status)
            assertTrue(vm.closed)
        }
    }

    @Test fun `collector failure aborts without retrying publication or invoking another tool`() = runBlocking {
        val vm = Vm(listOf(request(1, "write"), request(2, "write"))) { _, _, _ -> JsonNull }
        val failed = IOException("consumer stopped")
        var saves = 0
        var publications = 0
        var effects = 0
        val failure = runCatching {
            flow {
                CodemodeRunner({ vm }, { _, _, _ -> effects++; emptyList() }, { saves++ },
                    onProgress = { emit(saves) })
                    .run("await tools.write({})", listOf(tool("write")), "parent")
            }.collect {
                publications++
                if (it == 2) throw failed
            }
        }.exceptionOrNull()
        assertTrue(failure is ToolCheckpointException)
        assertSame(failed, generateSequence(failure) { it.cause }.last())
        assertEquals(2, publications)
        assertEquals(2, saves)
        assertEquals(0, effects)
        assertTrue(vm.closed)
    }

    @Test fun `final checkpoint failure aborts without retrying the terminal save`() = runBlocking {
        val vm = Vm(listOf(done(JsonPrimitive("done")))) { _, _, _ -> JsonNull }
        val diskFailure = IOException("disk full")
        var finalSaves = 0
        val failure = runCatching {
            CodemodeRunner({ vm }, { _, _, _ -> emptyList() }, {}, onFinished = {
                finalSaves++
                throw diskFailure
            }).run("return 'done'", emptyList(), "parent")
        }.exceptionOrNull()
        assertTrue(failure is ToolCheckpointException)
        assertSame(diskFailure, generateSequence(failure) { it.cause }.last())
        assertEquals(1, finalSaves)
        assertTrue(vm.closed)
    }

    @Test fun `full JSON reaches the VM but only selected output reaches context`() = runBlocking {
        val raw = JsonArray((1..500).map { buildJsonObject { put("id", it); put("private", "RAW_ONLY_".repeat(10)) } })
        val vm = Vm(listOf(request(1, "records"))) { _, ok, payload ->
            assertTrue(ok)
            val received = Json.parseToJsonElement(payload).jsonArray
            assertEquals(500, received.size)
            JsonPrimitive(received.size)
        }
        val snapshots = mutableListOf<CodemodeExecution>()
        val result = CodemodeRunner({ vm }, { _, _, _ -> listOf(UIMessagePart.Text(raw.toString())) }, { snapshots += it })
            .run("return await tools.records({})", listOf(tool()), "parent")
        assertEquals("500", (result.output.single() as UIMessagePart.Text).text)
        assertEquals(CodemodeStatus.SUCCEEDED, result.execution.status)
        assertTrue(result.execution.operations.single().previewTruncated)
        assertTrue(result.execution.operations.single().result.toString().length < 9000)
        assertTrue(snapshots.first().operations.isEmpty())
        assertTrue(vm.closed)
        val saved = UIMessagePart.Tool("parent", "codemode", "{}", output = result.output).withCodemodeExecution(result.execution)
        assertFalse(saved.withoutCodemodeTrace().toString().contains("RAW_ONLY"))
    }

    @Test fun `nested file reads preserve model visible images while returning metadata to the script`() = runBlocking {
        val image = UIMessagePart.Image("content://workspace/image.png")
        val vm = Vm(listOf(request(1, "workspace_read_file"))) { _, ok, payload ->
            assertTrue(ok)
            assertTrue(payload.contains("content://workspace/image.png"))
            JsonPrimitive("image read")
        }
        val result = CodemodeRunner({ vm }, { _, _, _ -> listOf(image, UIMessagePart.Text("image metadata")) }, {})
            .run("return await tools.workspace_read_file({})", listOf(tool("workspace_read_file")), "parent")
        assertEquals(CodemodeStatus.SUCCEEDED, result.execution.status)
        assertEquals(image, result.output.first())
        assertEquals("image read", (result.output.last() as UIMessagePart.Text).text)
    }

    @Test fun `approval and parameter validation happen before nested effects`() = runBlocking {
        val count = AtomicInteger()
        for (definition in listOf(tool(approval = true), tool().copy(parameters = {
            InputSchema.Obj(buildJsonObject { put("path", buildJsonObject { put("type", "string") }) }, listOf("path"))
        }))) {
            val vm = Vm(listOf(request(1, "records"))) { _, ok, payload ->
                assertFalse(ok)
                assertTrue(payload.isNotBlank())
                JsonPrimitive("handled")
            }
            val result = CodemodeRunner({ vm }, { _, _, _ -> count.incrementAndGet(); emptyList() }, {})
                .run("return 'handled'", listOf(definition), "parent")
            assertEquals(CodemodeStatus.FAILED, result.execution.operations.single().status)
        }
        assertEquals(0, count.get())
    }

    @Test fun `workspace aliases and page limits are normalized before nested validation and effects`() = runBlocking {
        val cases = listOf(
            Triple("workspace_write_file", """{"path":"/workspace/a.txt","content":"保留\n原文"}""".replace("\n", "\\n"), me.rerere.rikkahub.data.ai.tools.workspaceWriteFileParameters()),
            Triple("workspace_edit_file", """{"path":"/workspace/a.txt","oldText":"old","newText":"new"}""", me.rerere.rikkahub.data.ai.tools.workspaceEditFileParameters()),
            Triple("workspace_read_file", """{"path":"/workspace/a.txt","limit":25000}""", me.rerere.rikkahub.data.ai.tools.workspaceReadFileParameters()),
            Triple("workspace_list_files", """{"path":"/workspace","limit":150}""", InputSchema.Obj(me.rerere.rikkahub.data.ai.tools.workspaceListFileParameters())),
        )
        for ((name, raw, schema) in cases) {
            var executed: JsonElement? = null
            val vm = Vm(listOf(request(1, name, raw))) { _, ok, _ -> assertTrue(ok); JsonPrimitive("done") }
            val definition = tool(name).copy(parameters = { schema })
            val result = CodemodeRunner({ vm }, { _, arguments, _ ->
                executed = arguments
                assertNull(me.rerere.ai.core.validateToolArguments(arguments, schema))
                listOf(UIMessagePart.Text("{}"))
            }, {}).run("return 'done'", listOf(definition), "parent")
            assertEquals(CodemodeStatus.SUCCEEDED, result.execution.operations.single().status)
            assertEquals(Json.parseToJsonElement(raw), result.execution.operations.single().arguments)
            val actual = requireNotNull(executed).jsonObject
            when (name) {
                "workspace_write_file" -> assertEquals("保留\n原文", actual.getValue("text").jsonPrimitive.content)
                "workspace_edit_file" -> assertEquals("old", actual.getValue("old_text").jsonPrimitive.content)
                "workspace_read_file" -> assertEquals(12000, actual.getValue("limit").jsonPrimitive.int)
                else -> assertEquals(100, actual.getValue("limit").jsonPrimitive.int)
            }
        }
    }

    @Test fun `nested workspace alias conflict rejects the call without effects`() = runBlocking {
        var effects = 0
        val raw = """{"path":"/workspace/a.txt","text":"secret-a","content":"secret-b"}"""
        val vm = Vm(listOf(request(1, "workspace_write_file", raw))) { _, ok, payload ->
            assertFalse(ok)
            assertTrue(payload.contains("text"))
            assertFalse(payload.contains("secret-"))
            JsonPrimitive("handled")
        }
        val result = CodemodeRunner({ vm }, { _, _, _ -> effects++; emptyList() }, {})
            .run("return 'handled'", listOf(tool("workspace_write_file").copy(parameters = {
                me.rerere.rikkahub.data.ai.tools.workspaceWriteFileParameters()
            })), "parent")
        assertEquals(0, effects)
        assertEquals(CodemodeStatus.FAILED, result.execution.operations.single().status)
    }

    @Test fun `discovery never exposes disabled or special tools`() {
        val tools = callableCodemodeTools(listOf(tool("enabled"), tool("ask_user"), tool("codemode"), tool("generate_image"), tool("edit_image"), tool("memory_tool"), tool("use_skill"), tool("list_chat_images"), tool("eval_javascript")))
        assertEquals(listOf("enabled"), tools.map { it.name })
        assertFalse(codemodeCatalog(tools).toString().contains("disabled"))
    }

    @Test fun `disabled web search is rejected through ordinary and codemode entries`() = runBlocking {
        val assistant = Assistant(enableWebSearch = false)
        val definitions = listOf(tool()) + if (shouldUseExternalWebSearch(assistant, Model())) {
            createSearchTools(Settings())
        } else emptyList()
        val all = definitions + createCodemodeTool(definitions)
        val catalog = codemodeCatalog(callableCodemodeTools(all)).toString()
        val prompt = codemodeRoutingPrompt(all)
        for (name in listOf("search_web", "scrape_web")) {
            assertFalse(catalog.contains(name))
            assertFalse(prompt.contains(name))
            val rejected = validateToolCallForExecution(
                UIMessagePart.Tool("ordinary-$name", name, "{\"query\":\"test\"}"), all,
            )
            assertNotNull(rejected.validationFailure)
            assertTrue((rejected.output.single() as UIMessagePart.Text).text.startsWith("工具调用未执行："))
        }
        fun helper(id: Int, name: String, args: String) = request(id, name, args).let {
            JsonObject(it + ("kind" to JsonPrimitive("global")))
        }
        val vm = Vm(listOf(
            helper(1, "api", "[{\"query\":\"search_web\"}]"),
            helper(2, "api", "[\"search_web\"]"),
            request(3, "search_web", "{\"query\":\"test\"}"),
            helper(4, "api", "[\"scrape_web\"]"),
            request(5, "scrape_web", "{\"url\":\"https://example.com\"}"),
        )) { id, ok, payload ->
            if (id in listOf(1, 2, 4)) {
                assertTrue(ok)
                assertEquals(JsonArray(emptyList()), Json.parseToJsonElement(payload))
            } else {
                assertFalse(ok)
                assertTrue(payload.contains("unavailable"))
            }
            JsonPrimitive("handled")
        }
        var effects = 0
        val result = CodemodeRunner({ vm }, { _, _, _ -> effects++; emptyList() }, {})
            .run("return 'handled'", all, "parent")
        assertEquals(0, effects)
        assertEquals(2, result.execution.operations.count { it.status == CodemodeStatus.FAILED })
        assertTrue(vm.closed)
    }

    @Test fun `legacy discovery helpers are rejected without executing tools`() = runBlocking {
        val requests = listOf("searchTools", "describeTool", "describeNamespace").mapIndexed { index, name ->
            JsonObject(request(index + 1, name, "[\"records\"]") + ("kind" to JsonPrimitive("global")))
        }
        val vm = Vm(requests) { _, ok, payload ->
            assertFalse(ok)
            assertTrue(payload.contains("use api()"))
            JsonPrimitive("handled")
        }
        val result = CodemodeRunner({ vm }, { _, _, _ -> error("Must not execute") }, {})
            .run("return 'handled'", listOf(tool()), "parent")
        assertEquals(3, result.execution.operations.count { it.status == CodemodeStatus.FAILED })
    }

    @Test fun `concurrent reads finish before a write and completion is saved before next write`() = runBlocking {
        withTimeout(5000) {
            val readsStarted = CompletableDeferred<Unit>()
            val active = AtomicInteger()
            val peak = AtomicInteger()
            val events = mutableListOf<String>()
            val requests = (1..5).map { request(it, if (it <= 4) "read" else "write") }
            val vm = Vm(requests) { _, ok, _ -> assertTrue(ok); JsonPrimitive("done") }
            val result = CodemodeRunner({ vm }, { definition, _, id ->
                if (definition.name == "read") {
                    val count = active.incrementAndGet()
                    peak.updateAndGet { maxOf(it, count) }
                    if (count == 4) readsStarted.complete(Unit)
                    readsStarted.await()
                    active.decrementAndGet()
                } else {
                    assertEquals(0, active.get())
                    assertEquals(4, events.count { it.startsWith("saved") })
                }
                listOf(UIMessagePart.Text("{}"))
            }, { trace ->
                trace.operations.filter { it.status == CodemodeStatus.SUCCEEDED }.forEach { op ->
                    if ("saved ${op.id}" !in events) events += "saved ${op.id}"
                }
            }).run("return 'done'", listOf(tool("read", parallel = true), tool("write")), "parent")
            assertEquals(4, peak.get())
            assertEquals(5, result.execution.operations.size)
        }
    }

    @Test fun `checkpoint failure prevents effects and closes VM`() = runBlocking {
        val vm = Vm(listOf(request(1, "write"))) { _, _, _ -> JsonNull }
        var executed = false
        val failure = runCatching {
            CodemodeRunner({ vm }, { _, _, _ -> executed = true; emptyList() }, {
                if (it.operations.isNotEmpty()) throw ToolCheckpointException(IOException("disk full"))
            }).run("await tools.write({})", listOf(tool("write")), "parent")
        }.exceptionOrNull()
        assertTrue(failure is ToolCheckpointException)
        assertFalse(executed)
        assertTrue(vm.closed)
    }

    @Test fun `cancellation stops nested work saves final trace and closes VM`() = runBlocking {
        withTimeout(5000) {
            val started = CompletableDeferred<Unit>()
            val vm = Vm(listOf(request(1, "records"))) { _, _, _ -> JsonNull }
            var stopped = false
            var saved: CodemodeExecution? = null
            val job = launch {
                CodemodeRunner({ vm }, { _, _, _ ->
                    started.complete(Unit)
                    try { awaitCancellation() } finally { stopped = true }
                }, { saved = it }).run("await tools.records({})", listOf(tool()), "parent")
            }
            started.await()
            job.cancelAndJoin()
            assertTrue(stopped)
            assertTrue(vm.closed)
            assertEquals(CodemodeStatus.CANCELLED, saved!!.status)
            assertEquals(CodemodeStatus.CANCELLED, saved.operations.single().status)
        }
    }

    @Test fun `nested cancellation propagates immediately instead of waiting for deadline`() = runBlocking {
        val vm = Vm(listOf(request(1, "records"))) { _, _, _ -> JsonNull }
        val error = runCatching {
            withTimeout(5000) {
                CodemodeRunner({ vm }, { _, _, _ -> throw CancellationException("tool stopped") }, {})
                    .run("await tools.records({})", listOf(tool()), "parent")
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals("tool stopped", error?.message)
    }

    @Test fun `finished output and status are checkpointed together and cannot replay`() = runBlocking {
        val vm = Vm(listOf(request(1, "write"))) { _, _, _ -> JsonPrimitive("saved") }
        var durable = UIMessagePart.Tool("parent", "codemode", "{}")
        val result = CodemodeRunner({ vm }, { _, _, _ -> listOf(UIMessagePart.Text("{}")) }, {
            durable = durable.withCodemodeExecution(it)
        }, onFinished = {
            durable = durable.withCodemodeExecution(it.execution).copy(output = it.output)
            assertTrue(durable.isExecuted)
            assertFalse(durable.canResumeExecution)
        }).run("return 'saved'", listOf(tool("write")), "parent")
        assertEquals(result.output, durable.output)
        assertSame(durable, durable.interruptCodemode())
    }

    @Test fun `deadline cancels nested work and closes before returning the failure`() = runBlocking {
        val vm = Vm(listOf(request(1, "records"))) { _, _, _ -> JsonNull }
        var stopped = false
        val result = CodemodeRunner({ vm }, { _, _, _ ->
            try { awaitCancellation() } finally { stopped = true }
        }, {}).run("// @options: {\"timeout_ms\":100}\nawait tools.records({})", listOf(tool()), "parent")
        assertEquals(CodemodeStatus.FAILED, result.execution.status)
        assertTrue(stopped)
        assertTrue(vm.closed)
        assertTrue((result.output.last() as UIMessagePart.Text).text.contains("timed out"))
    }

    @Test fun `timeout returns completed search content to context and durable output without replay`() = runBlocking {
        val vm = Vm(listOf(request(1, "read"), request(2, "wait"))) { _, _, _ -> JsonNull }
        val calls = mutableListOf<String>()
        var durable: CodemodeResult? = null
        val result = CodemodeRunner({ vm }, { definition, _, id ->
            calls += id
            if (definition.name == "wait") awaitCancellation()
            listOf(UIMessagePart.Text("""{"title":"已找到的搜索结果","url":"https://example.com/found"}"""))
        }, {}, onFinished = { durable = it }).run(
            "// @options: {\"timeout_ms\":100}\nawait tools.read({}); await tools.wait({})",
            listOf(tool("read"), tool("wait")), "parent",
        )
        assertEquals(CodemodeStatus.FAILED, result.execution.status)
        assertEquals(listOf("parent:1", "parent:2"), calls)
        assertEquals(result, durable)
        val sent = UIMessagePart.Tool("parent", "codemode", "{}", output = result.output)
            .withCodemodeExecution(result.execution).withoutCodemodeTrace()
        assertTrue(sent.toString().contains("https://example.com/found"))
        val recovered = Json.parseToJsonElement((result.output.last() as UIMessagePart.Text).text.substringAfter('\n')).jsonArray
        assertEquals("SUCCEEDED", recovered[0].jsonObject.getValue("status").jsonPrimitive.content)
        assertEquals("CANCELLED", recovered[1].jsonObject.getValue("status").jsonPrimitive.content)
        assertFalse(recovered[0].jsonObject.getValue("resultTruncated").jsonPrimitive.boolean)
        assertTrue(vm.closed)
    }

    @Test fun `uncaught script rejection returns earlier successful result`() = runBlocking {
        val vm = object : CodemodeVm {
            override suspend fun start(tools: String, code: String) = packet(listOf(request(1, "read")))
            override suspend fun deliver(id: Int, ok: Boolean, payload: String) = packet(listOf(buildJsonObject {
                put("kind", "done"); put("a", false); put("b", "later script error")
            }))
            override suspend fun pump(): String = error("No pending JS jobs")
            override fun interrupt() = Unit
            override suspend fun close() = Unit
        }
        var calls = 0
        val result = CodemodeRunner({ vm }, { _, _, _ ->
            calls++
            listOf(UIMessagePart.Text("saved search content"))
        }, {}).run("await tools.read({}); throw new Error('later script error')", listOf(tool("read")), "parent")
        assertEquals(CodemodeStatus.FAILED, result.execution.status)
        assertEquals(1, calls)
        assertTrue(result.output.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("saved search content") })
    }

    @Test fun `handled first failure lets other independent calls complete`() = runBlocking {
        val vm = Vm((1..3).map { request(it, "read") }) { id, ok, payload ->
            assertEquals(id != 1, ok)
            if (id == 1) assertEquals("search unavailable", payload)
            JsonPrimitive("batch handled")
        }
        val calls = mutableListOf<String>()
        val result = CodemodeRunner({ vm }, { _, _, id ->
            calls += id
            if (id == "parent:1") throw IOException("search unavailable")
            listOf(UIMessagePart.Text("result for $id"))
        }, {}).run("await Promise.allSettled(jobs)", listOf(tool("read")), "parent")
        assertEquals(listOf("parent:1", "parent:2", "parent:3"), calls)
        assertEquals(CodemodeStatus.SUCCEEDED, result.execution.status)
        assertEquals(listOf(CodemodeStatus.FAILED, CodemodeStatus.SUCCEEDED, CodemodeStatus.SUCCEEDED),
            result.execution.operations.map { it.status })
    }

    @Test fun `recovery shares space across large results even after excessive script output`() {
        val trace = CodemodeExecution(status = CodemodeStatus.FAILED, startedAt = 0, operations = (1..3).map {
            CodemodeOperation("parent:$it", "search", JsonObject(emptyMap()), 0,
                status = CodemodeStatus.SUCCEEDED, result = JsonPrimitive("search-$it:\"\n".repeat(2000)),
                previewTruncated = true)
        })
        val image = UIMessagePart.Image("content://workspace/found.png")
        val output = recoverCodemodeOutput(listOf(UIMessagePart.Text("prior output".repeat(10000)), image), trace, 8000)
        val recoveryText = (output.last() as UIMessagePart.Text).text
        assertTrue(recoveryText.length <= 6000)
        val recovered = Json.parseToJsonElement(recoveryText.substringAfter('\n')).jsonArray
        assertEquals(3, recovered.size)
        recovered.forEachIndexed { index, item ->
            assertTrue(item.jsonObject.getValue("result").jsonPrimitive.content.contains("search-${index + 1}:"))
            assertTrue(item.jsonObject.getValue("resultTruncated").jsonPrimitive.boolean)
        }
        assertTrue(output.contains(image))
        assertTrue(output.filterIsInstance<UIMessagePart.Text>().first().text.startsWith("prior output"))
    }

    @Test fun `recovery handles tiny output budgets`() {
        val trace = CodemodeExecution(status = CodemodeStatus.FAILED, startedAt = 0, operations = listOf(
            CodemodeOperation("parent:1", "read", JsonObject(emptyMap()), 0,
                status = CodemodeStatus.SUCCEEDED, result = JsonPrimitive("found")),
        ))
        val output = recoverCodemodeOutput(listOf(UIMessagePart.Text("failed")), trace, 4)
        assertTrue(output.filterIsInstance<UIMessagePart.Text>().any { it.text.contains("truncated") })
    }

    @Test fun `plain text stays a string while strict JSON keeps its types`() {
        for (plain in listOf("saved", "NaN", "undefined", "01", "{\"x\":saved}")) {
            val value = codemodeValue(listOf(UIMessagePart.Text(plain)))
            assertTrue(value is JsonPrimitive && value.isString)
            assertEquals(plain, value.jsonPrimitive.content)
        }
        for (valid in listOf("null", "true", "123", "-1.25e2", "[1,2]", "{\"x\":1}", "\"saved\"")) {
            assertEquals(Json.parseToJsonElement(valid), codemodeValue(listOf(UIMessagePart.Text(valid))))
        }
    }

    @Test fun `options are bounded and retain script line numbers`() {
        val source = parseCodemodeSource("// @options: {\"timeout_ms\":1000,\"max_output_tokens\":20}\nreturn 1")
        assertEquals("\nreturn 1", source.code)
        assertEquals(1000L, source.timeoutMs)
        assertEquals(80, source.maxOutputChars)
        listOf("", "// @options: {}", "// @options: {\"timeout_ms\":0}\n1", "1\n// @options: {}", "// @options: {\"other\":1}\n1").forEach {
            assertTrue("Should reject $it", runCatching { parseCodemodeSource(it) }.isFailure)
        }
    }
}
