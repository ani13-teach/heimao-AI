package me.rerere.rikkahub.data.media.video

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.Closeable
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class AndroidVideoDecoder(file: File) : Closeable {
    private val extractor = MediaExtractor()
    private val format: MediaFormat
    private val originUs: Long
    val info: VideoInfo

    init {
        try {
            val metadata = MediaMetadataRetriever()
            val rotationHint: Int
            try {
                metadata.setDataSource(file.absolutePath)
                val mime = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE)
                require(mime == "video/mp4" || mime == "application/mp4") { "Only local MP4 videos are supported" }
                rotationHint = metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            } finally {
                metadata.release()
            }
            extractor.setDataSource(file.absolutePath)
            val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            val videoIndex = tracks.indexOfFirst { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            require(videoIndex >= 0) { "File has no video track" }
            format = tracks[videoIndex]
            extractor.selectTrack(videoIndex)
            originUs = extractor.sampleTime.coerceAtLeast(0)
            val width = format.getInteger(MediaFormat.KEY_WIDTH)
            val height = format.getInteger(MediaFormat.KEY_HEIGHT)
            require(width > 0 && height > 0 && width.toLong() * height <= 3840L * 2160) {
                "Video dimensions exceed the supported 4K frame budget"
            }
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else rotationHint
            info = VideoInfo(
                durationUs = format.getLong(MediaFormat.KEY_DURATION),
                width = if (rotation % 180 == 0) width else height,
                height = if (rotation % 180 == 0) height else width,
                rotation = rotation,
                codec = requireNotNull(format.getString(MediaFormat.KEY_MIME)),
                audioTracks = tracks.count { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true },
            )
            require(info.durationUs > 0) { "Video duration is unavailable" }
        } catch (error: Throwable) {
            extractor.release()
            throw error
        }
    }

    suspend fun sample(targetsUs: List<Long>, edge: Int, consume: suspend (Long, Bitmap) -> Unit) {
        val groups = mutableListOf<MutableList<Long>>()
        targetsUs.forEach { target ->
            if (groups.isEmpty() || target - groups.last().last() > 2_000_000) groups += mutableListOf(target)
            else groups.last() += target
        }
        var lastTime = Long.MIN_VALUE
        groups.forEach { targets ->
            decodeGroup(targets, edge) { time, bitmap ->
                if (time == lastTime) bitmap.recycle() else {
                    lastTime = time
                    consume(time, bitmap)
                }
            }
        }
    }

    private suspend fun decodeGroup(targets: List<Long>, edge: Int, consume: suspend (Long, Bitmap) -> Unit) {
        extractor.seekTo(targets.first() + originUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val codec = MediaCodec.createDecoderByType(info.codec)
        try {
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            format.setInteger(MediaFormat.KEY_ROTATION, 0)
            codec.configure(format, null, null, 0)
            codec.start()
            readGroup(codec, targets, edge, consume)
        } finally {
            codec.release()
        }
    }

    private suspend fun readGroup(
        codec: MediaCodec,
        targets: List<Long>,
        edge: Int,
        consume: suspend (Long, Bitmap) -> Unit,
    ) {
        val bufferInfo = MediaCodec.BufferInfo()
        var inputEnded = false
        var previous = -1
        var previousTime = 0L
        var cursor = 0
        var lastDelivered = Long.MIN_VALUE
        suspend fun deliver(index: Int, time: Long) {
            if (time == lastDelivered) return
            val image = requireNotNull(codec.getOutputImage(index)) { "Decoder cannot provide readable video frames" }
            val bitmap = image.use { videoBitmap(it, edge, info.rotation, codec.outputFormat) }
            lastDelivered = time
            consume(time, bitmap)
        }
        try {
            while (cursor < targets.size) {
                currentCoroutineContext().ensureActive()
                if (!inputEnded) {
                    val input = codec.dequeueInputBuffer(10_000)
                    if (input >= 0) {
                        val buffer = requireNotNull(codec.getInputBuffer(input))
                        val size = extractor.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputEnded = true
                        } else {
                            codec.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val output = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                if (output < 0) continue
                var retain = false
                try {
                    val time = (bufferInfo.presentationTimeUs - originUs).coerceAtLeast(0)
                    if (bufferInfo.size > 0 && bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        if (time > targets[cursor]) {
                            deliver(if (previous >= 0) previous else output, if (previous >= 0) previousTime else time)
                            while (cursor < targets.size && targets[cursor] < time) cursor++
                        }
                        if (previous >= 0) {
                            codec.releaseOutputBuffer(previous, false)
                            previous = -1
                        }
                        if (cursor < targets.size) {
                            previous = output
                            previousTime = time
                            retain = true
                        }
                    }
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        if (cursor < targets.size && previous >= 0) {
                            deliver(previous, previousTime)
                            cursor = targets.size
                        }
                        check(cursor == targets.size) { "No readable frame in the selected video interval" }
                    }
                } finally {
                    if (!retain) codec.releaseOutputBuffer(output, false)
                }
            }
        } finally {
            if (previous >= 0) codec.releaseOutputBuffer(previous, false)
        }
    }

    override fun close() = extractor.release()
}
