package me.rerere.rikkahub.data.workspace

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceReadWriteLockTest {
    @Test
    fun `readers overlap and a writer waits for all readers`() = runBlocking {
        withTimeout(5_000) {
            val lock = WorkspaceReadWriteLock()
            val first = CompletableDeferred<Unit>()
            val second = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val reader1 = launch { lock.withReadLock { first.complete(Unit); releaseFirst.await() } }
            first.await()
            val reader2 = launch { lock.withReadLock { second.complete(Unit); releaseSecond.await() } }
            second.await()
            val writer = async(start = CoroutineStart.UNDISPATCHED) { lock.withLock { "written" } }
            assertFalse(writer.isCompleted)
            releaseFirst.complete(Unit)
            reader1.join()
            assertFalse(writer.isCompleted)
            releaseSecond.complete(Unit)
            reader2.join()
            assertEquals("written", writer.await())
        }
    }

    @Test
    fun `queued writer precedes later readers`() = runBlocking {
        withTimeout(5_000) {
            val lock = WorkspaceReadWriteLock()
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val events = mutableListOf<String>()
            val reader = launch { lock.withReadLock { held.complete(Unit); release.await() } }
            held.await()
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { lock.withLock { events += "write" } }
            val later = launch(start = CoroutineStart.UNDISPATCHED) { lock.withReadLock { events += "read" } }
            assertTrue(events.isEmpty())
            release.complete(Unit)
            reader.join()
            writer.join()
            later.join()
            assertEquals(listOf("write", "read"), events)
        }
    }

    @Test
    fun `cancelling readers and waiting writers releases every gate`() = runBlocking {
        withTimeout(5_000) {
            val lock = WorkspaceReadWriteLock()
            val held = CompletableDeferred<Unit>()
            val reader = launch { lock.withReadLock { held.complete(Unit); awaitCancellation() } }
            held.await()
            assertFalse(lock.tryLock())
            val writer = launch(start = CoroutineStart.UNDISPATCHED) { lock.withLock { error("Cancelled writer ran") } }
            writer.cancel()
            writer.join()
            val second = async { lock.withReadLock { "read" } }
            assertEquals("read", second.await())
            reader.cancel()
            reader.join()
            assertTrue(lock.tryLock())
            lock.unlock()
            assertEquals("write", lock.withLock { "write" })
        }
    }

    @Test
    fun `writer failure and cancelled waiting reader do not leak access`() = runBlocking {
        withTimeout(5_000) {
            val lock = WorkspaceReadWriteLock()
            assertTrue(lock.tryLock())
            val reader = launch(start = CoroutineStart.UNDISPATCHED) { lock.withReadLock { error("Cancelled reader ran") } }
            reader.cancel()
            reader.join()
            lock.unlock()
            assertTrue(runCatching { lock.withLock { error("write failed") } }.isFailure)
            assertEquals("read", lock.withReadLock { "read" })
            assertTrue(lock.tryLock())
            lock.unlock()
        }
    }

    @Test
    fun `workspace revocation waits for reads and rejects subsequent access`() = runBlocking {
        withTimeout(5_000) {
            var binding: String? = "workspace"
            val gate = AssistantWorkspaceAccessGate(
                readConversationOwner = { "assistant" },
                readAssistantBinding = { binding },
            )
            val held = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val reader = launch {
                gate.withWorkspaceReadAccess("assistant", "conversation", "workspace") {
                    held.complete(Unit)
                    release.await()
                }
            }
            held.await()
            assertEquals("shared", gate.withWorkspaceReadAccess("assistant", "conversation", "workspace") { "shared" })
            val mutation = launch(start = CoroutineStart.UNDISPATCHED) {
                gate.withAssistantMutation("assistant") { binding = null }
            }
            assertEquals("workspace", binding)
            release.complete(Unit)
            reader.join()
            mutation.join()
            val failure = runCatching {
                gate.withWorkspaceReadAccess("assistant", "conversation", "workspace") { error("Revoked read ran") }
            }.exceptionOrNull()
            assertTrue(failure is WorkspaceAccessRevokedException)
        }
    }
}
