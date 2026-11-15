package me.rerere.rikkahub.data.workspace

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Readers share access; a queued writer prevents later readers from overtaking it. */
internal class WorkspaceReadWriteLock {
    private val entrance = Mutex()
    private val resource = Mutex()
    private val readerCountLock = Mutex()
    private var readers = 0

    suspend fun <T> withReadLock(block: suspend () -> T): T {
        entrance.withLock {
            readerCountLock.withLock {
                if (readers == 0) resource.lock()
                readers++
            }
        }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                readerCountLock.withLock {
                    readers--
                    if (readers == 0) resource.unlock()
                }
            }
        }
    }

    suspend fun <T> withLock(block: suspend () -> T): T {
        entrance.lock()
        try {
            return resource.withLock { block() }
        } finally {
            entrance.unlock()
        }
    }

    fun tryLock(): Boolean {
        if (!entrance.tryLock()) return false
        if (resource.tryLock()) return true
        entrance.unlock()
        return false
    }

    fun unlock() {
        resource.unlock()
        entrance.unlock()
    }
}
