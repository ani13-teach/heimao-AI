package me.rerere.rikkahub.data.media.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.Image
import android.media.MediaFormat
import java.io.ByteArrayOutputStream
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal fun videoBitmap(image: Image, edge: Int, rotation: Int, format: MediaFormat): Bitmap {
    val crop = image.cropRect
    val scale = minOf(1.0, edge.toDouble() / maxOf(crop.width(), crop.height()))
    val width = (crop.width() * scale).roundToInt().coerceAtLeast(1)
    val height = (crop.height() * scale).roundToInt().coerceAtLeast(1)
    val planes = image.planes
    require(planes.size == 3) { "Decoder returned an unsupported pixel format" }
    val fullRange = format.containsKey(MediaFormat.KEY_COLOR_RANGE) &&
        format.getInteger(MediaFormat.KEY_COLOR_RANGE) == MediaFormat.COLOR_RANGE_FULL
    val bt709 = format.containsKey(MediaFormat.KEY_COLOR_STANDARD) &&
        format.getInteger(MediaFormat.KEY_COLOR_STANDARD) == MediaFormat.COLOR_STANDARD_BT709
    fun channel(plane: Int, x: Int, y: Int): Int {
        val data = planes[plane]
        return data.buffer.get(data.buffer.position() + y * data.rowStride + x * data.pixelStride).toInt() and 255
    }
    val pixels = IntArray(width * height)
    for (y in 0 until height) {
        val sy = crop.top + y * crop.height() / height
        for (x in 0 until width) {
            val sx = crop.left + x * crop.width() / width
            val luma = channel(0, sx, sy)
            val u = channel(1, sx / 2, sy / 2) - 128.0
            val v = channel(2, sx / 2, sy / 2) - 128.0
            val level = if (fullRange) luma.toDouble() else (luma - 16) * 255.0 / 219
            val chroma = if (fullRange) 1.0 else 255.0 / 224
            val red = level + (if (bt709) 1.5748 else 1.402) * v * chroma
            val green = level - ((if (bt709) 0.1873 else 0.3441) * u + (if (bt709) 0.4681 else 0.7141) * v) * chroma
            val blue = level + (if (bt709) 1.8556 else 1.772) * u * chroma
            pixels[y * width + x] = Color.rgb(
                red.roundToInt().coerceIn(0, 255), green.roundToInt().coerceIn(0, 255), blue.roundToInt().coerceIn(0, 255),
            )
        }
    }
    val raw = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    if (rotation % 360 == 0) return raw
    return try {
        Bitmap.createBitmap(raw, 0, 0, width, height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
    } finally {
        raw.recycle()
    }
}

internal fun videoContactSheet(frames: List<Pair<Long, Bitmap>>): Bitmap {
    require(frames.isNotEmpty()) { "No readable video frames" }
    val columns = minOf(4, ceil(sqrt(frames.size.toDouble())).toInt())
    val rows = (frames.size + columns - 1) / columns
    val cellWidth = frames.maxOf { it.second.width }.coerceAtLeast(200) + 12
    val cellHeight = frames.maxOf { it.second.height } + 40
    val board = Bitmap.createBitmap(cellWidth * columns, cellHeight * rows, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(board)
    canvas.drawColor(Color.rgb(21, 27, 35))
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 17f }
    frames.forEachIndexed { index, (time, bitmap) ->
        val left = index % columns * cellWidth
        val top = index / columns * cellHeight
        canvas.drawBitmap(bitmap, left + (cellWidth - bitmap.width) / 2f, top + (cellHeight - 32 - bitmap.height) / 2f, null)
        canvas.drawText("${index + 1}   ${videoTimestamp(time)}", left + 7f, top + cellHeight - 10f, paint)
    }
    return board
}

internal fun videoLabeledFrame(time: Long, bitmap: Bitmap): Bitmap {
    val board = Bitmap.createBitmap(bitmap.width.coerceAtLeast(240), bitmap.height + 36, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(board)
    canvas.drawColor(Color.rgb(21, 27, 35))
    canvas.drawBitmap(bitmap, (board.width - bitmap.width) / 2f, 0f, null)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 18f }
    canvas.drawText(videoTimestamp(time), 8f, board.height - 10f, paint)
    return board
}

internal fun videoTimestamp(timeUs: Long): String {
    val millis = timeUs / 1000
    return String.format(Locale.ROOT, "%02d:%02d:%02d.%03d", millis / 3_600_000, millis / 60_000 % 60, millis / 1000 % 60, millis % 1000)
}

internal fun Bitmap.videoJpeg(): ByteArray = ByteArrayOutputStream().use { output ->
    check(compress(Bitmap.CompressFormat.JPEG, 92, output)) { "Failed to encode video frame" }
    output.toByteArray()
}

internal fun Bitmap.videoPixels(): IntArray {
    val small = Bitmap.createScaledBitmap(this, 80, 48, true)
    return try {
        IntArray(80 * 48).also { small.getPixels(it, 0, 80, 0, 0, 80, 48) }
    } finally {
        if (small !== this) small.recycle()
    }
}

internal fun videoChangeScore(before: IntArray, after: IntArray): Double {
    var sum = 0L
    for (index in before.indices) {
        val a = before[index]
        val b = after[index]
        sum += kotlin.math.abs(Color.red(a) - Color.red(b)) + kotlin.math.abs(Color.green(a) - Color.green(b)) +
            kotlin.math.abs(Color.blue(a) - Color.blue(b))
    }
    return sum.toDouble() / (before.size * 3 * 255)
}
