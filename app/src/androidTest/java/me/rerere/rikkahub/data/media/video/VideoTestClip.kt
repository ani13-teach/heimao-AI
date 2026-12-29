package me.rerere.rikkahub.data.media.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import java.io.File

internal fun createVideoTestClip(directory: File, rotation: Int = 90): File {
    val file = File.createTempFile("video-test-", ".mp4", directory)
    val width = 160
    val height = 96
    val frames = listOf(
        0L to intArrayOf(81, 90, 240), 100_000L to intArrayOf(81, 90, 240),
        700_000L to intArrayOf(145, 54, 34), 1_000_000L to intArrayOf(41, 240, 110),
        1_400_000L to intArrayOf(41, 240, 110), 3_000_000L to intArrayOf(145, 54, 34),
        4_000_000L to intArrayOf(81, 90, 240), 5_000_000L to intArrayOf(81, 90, 240),
    )
    val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        setInteger(MediaFormat.KEY_BIT_RATE, 200_000)
        setInteger(MediaFormat.KEY_FRAME_RATE, 10)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
    }
    val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    var muxing = false
    try {
        muxer.setOrientationHint(rotation)
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        encoder.start()
        var inputIndex = 0
        var inputEnded = false
        var outputEnded = false
        var track = -1
        val info = MediaCodec.BufferInfo()
        val deadline = SystemClock.elapsedRealtime() + 30_000
        while (!outputEnded) {
            check(SystemClock.elapsedRealtime() < deadline) { "Test video encoder stalled" }
            if (!inputEnded) {
                val input = encoder.dequeueInputBuffer(10_000)
                if (input >= 0) {
                    if (inputIndex == frames.size) {
                        encoder.queueInputBuffer(input, 0, 0, 5_100_000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        val (time, colors) = frames[inputIndex++]
                        requireNotNull(encoder.getInputImage(input)).use { image ->
                            image.planes.forEachIndexed { planeIndex, plane ->
                                val columns = if (planeIndex == 0) width else width / 2
                                val rows = if (planeIndex == 0) height else height / 2
                                for (y in 0 until rows) for (x in 0 until columns) {
                                    plane.buffer.put(plane.buffer.position() + y * plane.rowStride + x * plane.pixelStride, colors[planeIndex].toByte())
                                }
                            }
                        }
                        encoder.queueInputBuffer(input, 0, width * height * 3 / 2, time, 0)
                    }
                }
            }
            val output = encoder.dequeueOutputBuffer(info, 10_000)
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                track = muxer.addTrack(encoder.outputFormat)
                muxer.start()
                muxing = true
            } else if (output >= 0) {
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        check(muxing)
                        muxer.writeSampleData(track, requireNotNull(encoder.getOutputBuffer(output)), info)
                    }
                    outputEnded = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                } finally {
                    encoder.releaseOutputBuffer(output, false)
                }
            }
        }
    } finally {
        encoder.release()
        if (muxing) muxer.stop()
        muxer.release()
    }
    return file
}
