package me.rerere.rikkahub.data.ai.codemode

import android.content.Context
import kotlinx.coroutines.*
import me.rerere.workspace.codemode.NativeCodemodeVm
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resumeWithException

internal interface CodemodeVm {
    suspend fun start(tools: String, code: String): String
    suspend fun deliver(id: Int, ok: Boolean, payload: String): String
    suspend fun pump(): String
    fun interrupt()
    suspend fun close()
}

internal class AndroidCodemodeVm private constructor(
    private val native: NativeCodemodeVm,
    private val thread: ExecutorCoroutineDispatcher,
    private val prelude: String,
) : CodemodeVm {
    private val closed = AtomicBoolean(false)
    private suspend fun step(action: () -> String): String = suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { native.interrupt() }
        try {
            thread.executor.execute { continuation.resumeWith(runCatching(action)) }
        } catch (error: Exception) { continuation.resumeWithException(error) }
    }
    override suspend fun start(tools: String, code: String): String = step {
        native.start(prelude, tools, """[{"name":"api","spread":true}]""", code)
    }
    override suspend fun deliver(id: Int, ok: Boolean, payload: String): String = step { native.deliver(id, ok, payload) }
    override suspend fun pump(): String = step { native.pump() }
    override fun interrupt() = native.interrupt()
    override suspend fun close() {
        if (!closed.compareAndSet(false, true)) return
        native.interrupt()
        // Queue disposal after the active native call. Never free a VM while it is computing.
        withContext(NonCancellable) {
            try { withContext(thread) { native.close() } }
            finally { thread.close() }
        }
    }
    companion object {
        suspend fun create(context: Context, timeoutMs: Long): AndroidCodemodeVm {
            val prelude = context.assets.open("codemode/prelude.js").bufferedReader().use { it.readText() }
            val thread = Executors.newSingleThreadExecutor { task ->
                Thread(task, "codemode-vm").apply { isDaemon = true }
            }.asCoroutineDispatcher()
            var created: AndroidCodemodeVm? = null
            return try {
                withContext(NonCancellable + thread) {
                    created = AndroidCodemodeVm(NativeCodemodeVm(timeoutMs), thread, prelude)
                }
                checkNotNull(created)
            } catch (error: Throwable) {
                created?.let { it.close() } ?: thread.close()
                throw error
            }
        }
    }
}
