package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonNull
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.CodemodeExecution
import me.rerere.ai.ui.CodemodeOperation
import me.rerere.ai.ui.CodemodeStatus
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.codemodeExecution
import me.rerere.ai.ui.withCodemodeExecution
import me.rerere.rikkahub.data.ai.tools.WorkspaceAptToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

class ToolInvocationExecutorTest {
    private val output = listOf(UIMessagePart.Text("result"))

    private fun call(id: String, name: String = "search_web") = UIMessagePart.Tool(
        toolCallId = id, toolName = name, input = "{}", approvalState = ToolApprovalState.Approved,
    )

    @Test
    fun `publication failures abort checkpoints without retry or nested wrapping`() = runBlocking {
        val failed = IOException("consumer stopped")
        var saves = 0
        var publications = 0
        val failure = runCatching {
            withToolCheckpoint {
                withToolCheckpoint {
                    saves++
                    publications++
                    throw failed
                }
            }
        }.exceptionOrNull()
        assertTrue(failure is ToolCheckpointException)
        assertSame(failed, failure?.cause)
        assertEquals(1, saves)
        assertEquals(1, publications)
    }

    @Test
    fun `checkpoint cancellation propagates unchanged`() = runBlocking {
        val stopped = CancellationException("stop")
        val failure = runCatching { withToolCheckpoint { throw stopped } }.exceptionOrNull()
        assertSame(stopped, failure)
    }

    @Test
    fun `raw invocation preserves call context and cancellation`() = runBlocking {
        val cancellation = CancellationException("stop")
        val tool = Tool(name = "workspace_write_file", description = "", execute = {
            assertEquals("parent-1", currentCoroutineContext()[WorkspaceAptToolCall]?.id)
            throw cancellation
        })
        val failure = runCatching { invokeToolRaw(tool, JsonNull, "parent-1") }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals(cancellation.message, failure?.message)
    }

    @Test
    fun `parallel calls overlap and respect the concurrency limit`() = runBlocking {
        withTimeout(5_000) {
            val active = AtomicInteger()
            val peak = AtomicInteger()
            val release = CompletableDeferred<Unit>()
            val completed = mutableListOf<String>()
            executeToolCalls(
                calls = (1..9).map { call(it.toString()) },
                canRunInParallel = { true },
                execute = {
                    val count = active.incrementAndGet()
                    peak.updateAndGet { previous -> maxOf(previous, count) }
                    if (count == MAX_PARALLEL_TOOL_CALLS) release.complete(Unit)
                    release.await()
                    active.decrementAndGet()
                    it.copy(output = output)
                },
                onCompleted = { completed += it.toolCallId },
            )
            assertEquals(MAX_PARALLEL_TOOL_CALLS, peak.get())
            assertEquals((1..9).map(Int::toString).toSet(), completed.toSet())
            assertEquals(0, active.get())
        }
    }

    @Test
    fun `completion publishes immediately on the collecting flow context`() = runBlocking {
        withTimeout(5_000) {
            val fastSaved = CompletableDeferred<Unit>()
            val values = flow {
                executeToolCalls(
                    calls = listOf(call("slow"), call("fast")),
                    canRunInParallel = { true },
                    execute = {
                        if (it.toolCallId == "slow") fastSaved.await()
                        it.copy(output = output)
                    },
                    onCompleted = {
                        emit(it.toolCallId)
                        if (it.toolCallId == "fast") fastSaved.complete(Unit)
                    },
                )
            }.toList()
            assertEquals(listOf("fast", "slow"), values)
        }
    }

    @Test
    fun `mutations and unknown tools are barriers between read batches`() = runBlocking {
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val names = listOf("workspace_read_file", "workspace_write_file", "workspace_read_file", "external", "workspace_shell")
        executeToolCalls(
            calls = names.mapIndexed { index, name -> call(index.toString(), name) },
            canRunInParallel = { it.toolName == "workspace_read_file" },
            execute = { events += "execute " + it.toolCallId; it.copy(output = output) },
            onCompleted = { events += "save " + it.toolCallId },
        )
        assertEquals(names.indices.flatMap { listOf("execute $it", "save $it") }, events)
        assertFalse(Tool(name = "external", description = "", execute = { output }).supportsParallelCalls)
    }

    @Test
    fun `failed checkpoint prevents following mutations`() = runBlocking {
        val executed = mutableListOf<String>()
        val diskFailure = IOException("disk unavailable")
        val failure = runCatching {
            executeToolCalls(
                calls = listOf(call("read"), call("write", "workspace_write_file")),
                canRunInParallel = { it.toolName == "search_web" },
                execute = { executed += it.toolCallId; it.copy(output = output) },
                onCompleted = { throw ToolCheckpointException(diskFailure) },
            )
        }.exceptionOrNull()
        assertTrue(failure is ToolCheckpointException)
        assertSame(diskFailure, generateSequence(failure) { it.cause }.last())
        assertEquals(listOf("read"), executed)
    }

    @Test
    fun `cancellation stops pending work and retains a completed result being saved`() = runBlocking {
        withTimeout(5_000) {
            val waiting = CompletableDeferred<Unit>()
            val saving = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val retained = mutableListOf<String>()
            val job = launch {
                executeToolCalls(
                    calls = listOf(call("finished"), call("waiting"), call("never", "workspace_write_file")),
                    canRunInParallel = { it.toolName == "search_web" },
                    execute = {
                        if (it.toolCallId == "waiting") {
                            waiting.complete(Unit)
                            try { awaitCancellation() } finally { stopped.complete(Unit) }
                        }
                        check(it.toolCallId != "never")
                        waiting.await()
                        it.copy(output = output)
                    },
                    onCompleted = { saving.complete(Unit); awaitCancellation() },
                    onCancelled = { results -> retained += results.map { it.toolCallId } },
                )
            }
            saving.await()
            job.cancel()
            job.join()
            assertTrue(stopped.isCompleted)
            assertEquals(listOf("finished"), retained)
        }
    }

    @Test
    fun `cancelled save after a mutation retains its completed result`() = runBlocking {
        withTimeout(5_000) {
            val saving = CompletableDeferred<Unit>()
            val retained = mutableListOf<String>()
            val job = launch {
                executeToolCalls(
                    calls = listOf(call("written", "workspace_write_file"), call("never")),
                    canRunInParallel = { false },
                    execute = {
                        check(it.toolCallId == "written")
                        it.copy(output = output)
                    },
                    onCompleted = { saving.complete(Unit); awaitCancellation() },
                    onCancelled = { results -> retained += results.map { it.toolCallId } },
                )
            }
            saving.await()
            job.cancel()
            job.join()
            assertEquals(listOf("written"), retained)
        }
    }

    @Test
    fun `tool cancellation propagates without waiting forever for a result`() = runBlocking {
        val failure = runCatching {
            withTimeout(5_000) {
                executeToolCalls(
                    calls = listOf(call("cancel")),
                    canRunInParallel = { true },
                    execute = { throw CancellationException("tool stopped") },
                    onCompleted = { error("No successful result") },
                )
            }
        }.exceptionOrNull()
        assertTrue(failure is CancellationException)
        assertEquals("tool stopped", failure?.message)
    }

    @Test
    fun `recovered execution cannot replay and preserves completed steps`() {
        val succeeded = CodemodeOperation("1", "workspace_write_file", JsonNull, 1,
            status = CodemodeStatus.SUCCEEDED, finishedAt = 2)
        val active = CodemodeOperation("2", "workspace_edit_file", JsonNull, 3)
        val running = CodemodeExecution(startedAt = 1, operations = listOf(succeeded, active))
        val tool = call("parent", "codemode").withCodemodeExecution(running)
        val recovered = listOf(UIMessage.assistant("").copy(parts = listOf(tool)))
            .interruptRunningCodemode().single().getTools().single()
        assertTrue(recovered.isExecuted)
        assertFalse(recovered.canResumeExecution)
        assertEquals(CodemodeStatus.INTERRUPTED, recovered.codemodeExecution!!.status)
        assertEquals(succeeded, recovered.codemodeExecution!!.operations.first())
        assertEquals(CodemodeStatus.INTERRUPTED, recovered.codemodeExecution!!.operations.last().status)

        val cancelled = tool.cancelRunningCodemode()
        assertTrue(cancelled.isExecuted)
        assertEquals(CodemodeStatus.CANCELLED, cancelled.codemodeExecution!!.status)
        assertEquals(succeeded, cancelled.codemodeExecution!!.operations.first())
        assertEquals(CodemodeStatus.CANCELLED, cancelled.codemodeExecution!!.operations.last().status)
        assertSame(recovered, recovered.cancelRunningCodemode())
        val successful = tool.withCodemodeExecution(running.copy(status = CodemodeStatus.SUCCEEDED))
            .copy(output = output)
        assertSame(successful, successful.cancelRunningCodemode())
    }
}
