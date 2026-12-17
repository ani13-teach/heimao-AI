package me.rerere.rikkahub.data.ai.codemode

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class CodemodeInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private suspend fun run(code: String, tools: List<Tool> = emptyList()): CodemodeResult =
        CodemodeRunner({ AndroidCodemodeVm.create(context, it) }, { tool, args, _ -> tool.execute(args) }, {})
            .run(code, tools, "native-test")
    private fun CodemodeResult.text() = output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }

    @Test fun realVmFiltersLargeToolResultsAndKeepsTraceOutOfContext() = runBlocking<Unit> {
        val raw = JsonArray((1..500).map { id -> buildJsonObject {
            put("id", id); put("status", if (id % 5 == 0) "offline" else "online")
            put("details", "RAW_ONLY_".repeat(30)); put("车间", "装配")
        } }).toString()
        val records = Tool("device-records", "List device records", parameters = {
            InputSchema.Obj(buildJsonObject { put("site", buildJsonObject { put("type", "string") }) }, listOf("site"))
        }, execute = { listOf(UIMessagePart.Text(raw)) })
        val result = run("""
            const found = await api({query: 'device'});
            const schema = found[0];
            if (!schema.inputSchema.required.includes('site')) throw new Error('schema missing');
            const records = await tools[found[0].name]({site: '工厂'});
            return {offline: records.filter(x => x.status === 'offline').length, workshop: records[0]['车间']};
        """.trimIndent(), listOf(records))
        assertEquals(CodemodeStatus.SUCCEEDED, result.execution.status)
        assertEquals("""{"offline":100,"workshop":"装配"}""", result.text())
        assertTrue(result.execution.operations.last().previewTruncated)
        val sent = UIMessagePart.Tool("parent", "codemode", "{}", output = result.output)
            .withCodemodeExecution(result.execution).withoutCodemodeTrace().toString()
        assertFalse(sent.contains("RAW_ONLY"))
        assertFalse(sent.contains("device_records"))
        InstrumentationRegistry.getInstrumentation().addResults(android.os.Bundle().apply {
            putInt("codemode_input_bytes", raw.toByteArray().size)
            putInt("codemode_output_bytes", result.text().toByteArray().size)
        })
    }

    @Test fun realVmExposesOnlyApiForDiscovery() = runBlocking {
        val result = run("""
            text([typeof api, typeof searchTools, typeof describeTool, typeof describeNamespace, typeof ALL_TOOLS]);
            text(await api());
        """.trimIndent(), listOf(Tool("read", "Read", execute = { error("Must not execute") })))
        assertEquals(CodemodeStatus.SUCCEEDED, result.execution.status)
        assertTrue(result.text().startsWith("[\"function\",\"undefined\",\"undefined\",\"undefined\",\"undefined\"]"))
        assertEquals("api", result.execution.operations.single().toolName)
    }

    @Test fun realVmSupportsParallelCallsAndExceptions() = runBlocking {
        val active = AtomicInteger()
        val release = CompletableDeferred<Unit>()
        val read = Tool("read", "Read", supportsParallelCalls = true, execute = {
            if (active.incrementAndGet() == 4) release.complete(Unit)
            release.await()
            listOf(UIMessagePart.Text("{\"ok\":true}"))
        })
        withTimeout(5000) {
            val result = run("""
                const values = await Promise.all([1,2,3,4].map(() => tools.read({})));
                text(values.filter(x => x.ok).length);
                try { await tools.protected({}); } catch (e) { text(e.message.includes('approval')); }
            """.trimIndent(), listOf(read, Tool("protected", "Approval", needsApproval = { true }, execute = { error("Must not execute") })))
            assertEquals(CodemodeStatus.SUCCEEDED, result.execution.status)
            assertEquals("4\ntrue", result.text())
            assertEquals(CodemodeStatus.FAILED, result.execution.operations.last().status)
        }
    }

    @Test fun realVmStopsTightLoopsAndPromiseLoopsThenAcceptsNextScript() = runBlocking {
        withTimeout(10_000) {
            for (loop in listOf("while(true) {}", "while(true) await null")) {
                val result = run("// @options: {\"timeout_ms\":100}\n$loop")
                assertEquals(result.text(), CodemodeStatus.FAILED, result.execution.status)
                assertTrue(result.text(), result.text().contains("timed out", ignoreCase = true))
            }
            assertEquals("42", run("return 6 * 7").text())
        }
    }

    @Test fun realVmBoundsMemoryOutputAndUnsettleablePromises() = runBlocking {
        withTimeout(10_000) {
            val memory = run("const values=[]; while(true) values.push(new Array(10000).fill(123))")
            assertEquals(CodemodeStatus.FAILED, memory.execution.status)
            val output = run("return 'x'.repeat(300000)")
            assertEquals(CodemodeStatus.FAILED, output.execution.status)
            assertTrue(output.text(), output.text().contains("256 KiB"))
            val stuck = run("await new Promise(() => {})")
            assertEquals(CodemodeStatus.FAILED, stuck.execution.status)
            assertTrue(stuck.text(), stuck.text().contains("never settle"))
            assertEquals("中文😀", run("return '中文😀'").text())
        }
    }

    @Test fun realVmHasNoHostFilesystemNetworkOrModulesAndFreezesBuiltins() = runBlocking {
        val result = run("""
            text([typeof fetch, typeof process, typeof require, typeof setTimeout, typeof std, typeof os]);
            text(Object.isFrozen(Array.prototype));
            text(typeof tools.codemode);
        """.trimIndent())
        // Missing members produce a descriptive error after keeping the preceding output.
        assertEquals(CodemodeStatus.FAILED, result.execution.status)
        assertTrue(result.text().startsWith("[\"undefined\",\"undefined\",\"undefined\",\"undefined\",\"undefined\",\"undefined\"]\ntrue"))
        assertTrue(result.text().contains("does not exist"))
    }

    @Test fun realVmReturnCancelsUnawaitedCallsAndKeepsCompletedWrites() = runBlocking {
        val writes = AtomicInteger()
        val write = Tool("write", "Write", execute = { writes.incrementAndGet(); listOf(UIMessagePart.Text("saved")) })
        val wait = Tool("wait", "Wait", execute = { awaitCancellation() })
        val result = run("await tools.write({}); tools.wait({}); return 'done'", listOf(write, wait))
        assertEquals("done", result.text())
        assertEquals(1, writes.get())
        assertEquals(CodemodeStatus.SUCCEEDED, result.execution.operations.first().status)
        assertEquals(CodemodeStatus.CANCELLED, result.execution.operations.last().status)
    }

    @Test fun realVmCancellationStopsComputingAndClosesBeforeReturning() = runBlocking {
        withTimeout(10_000) {
            val started = CompletableDeferred<Unit>()
            val tool = Tool("started", "Started", execute = { started.complete(Unit); emptyList() })
            val job = launch(Dispatchers.Default) { run("await tools.started({}); while(true) await null", listOf(tool)) }
            started.await()
            job.cancelAndJoin()
            assertEquals("done", run("return 'done'").text())
        }
    }
}
