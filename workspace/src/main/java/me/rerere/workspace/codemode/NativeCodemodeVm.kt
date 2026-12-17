package me.rerere.workspace.codemode

import androidx.annotation.Keep
import java.io.Closeable

/** All methods except interrupt must run on the owning VM thread. Uses UTF-8 across JNI. */
@Keep
class NativeCodemodeVm(timeoutMs: Long) : Closeable {
    private val handle = create(timeoutMs).also { check(it != 0L) { "Unable to create Codemode VM" } }

    fun start(prelude: String, tools: String, globals: String, code: String): String =
        startNative(handle, prelude.toByteArray(), tools.toByteArray(), globals.toByteArray(), code.toByteArray())
            .toString(Charsets.UTF_8)
    fun deliver(id: Int, ok: Boolean, payload: String): String =
        deliverNative(handle, id, ok, payload.toByteArray()).toString(Charsets.UTF_8)
    fun pump(): String = pumpNative(handle).toString(Charsets.UTF_8)
    fun interrupt() = interruptNative(handle)
    override fun close() = closeNative(handle)

    private external fun create(timeoutMs: Long): Long
    private external fun startNative(handle: Long, prelude: ByteArray, tools: ByteArray, globals: ByteArray, code: ByteArray): ByteArray
    private external fun deliverNative(handle: Long, id: Int, ok: Boolean, payload: ByteArray): ByteArray
    private external fun pumpNative(handle: Long): ByteArray
    private external fun interruptNative(handle: Long)
    private external fun closeNative(handle: Long)

    companion object {
        init { System.loadLibrary("codemode") }
    }
}
