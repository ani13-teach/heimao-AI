package me.rerere.rikkahub.data.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.OutputStream
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

@OptIn(ExperimentalEncodingApi::class)
internal suspend fun writeImagePng(data: String, target: File) {
    val header = data.indexOf("base64,")
    require(header > 0) { "Missing image encoding" }
    val start = header + 7
    if (data.startsWith("iVBORw0KGgo", start)) {
        target.outputStream().buffered().use { decodeChunks(data, start, it) }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(target.path, bounds)
        require(bounds.outMimeType == "image/png" && bounds.outWidth > 0 && bounds.outHeight > 0) {
            "Invalid PNG image"
        }
        return
    }
    val bytes = Base64.decode(data, start, data.length)
    val bitmap = requireNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size)) { "Invalid image" }
    try {
        target.outputStream().buffered().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally {
        bitmap.recycle()
    }
}

@OptIn(ExperimentalEncodingApi::class)
private suspend fun decodeChunks(data: String, start: Int, output: OutputStream) {
    val buffer = ByteArray(48 * 1024)
    var offset = start
    while (offset < data.length) {
        currentCoroutineContext().ensureActive()
        val end = offset + minOf(64 * 1024, data.length - offset)
        require(end == data.length || data[end - 1] != '=') { "Unexpected Base64 padding" }
        val count = Base64.decodeIntoByteArray(data, buffer, startIndex = offset, endIndex = end)
        output.write(buffer, 0, count)
        offset = end
    }
}
