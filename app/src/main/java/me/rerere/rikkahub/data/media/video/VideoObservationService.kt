package me.rerere.rikkahub.data.media.video

import android.graphics.Bitmap
import androidx.core.net.toUri
import java.io.File
import java.util.PriorityQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager

internal class VideoObservationService(private val files: FilesManager) {
    private data class CacheKey(val source: String, val path: String, val size: Long, val modified: Long, val request: VideoReadRequest)
    private val cache = LinkedHashMap<CacheKey, List<UIMessagePart>>()

    suspend fun read(source: String, file: File, request: VideoReadRequest): List<UIMessagePart> {
        val created = mutableListOf<Long>()
        try {
            return withContext(Dispatchers.IO) {
                workers.withPermit {
                    withTimeout(120_000) {
                        require(file.isFile && file.length() > 0) { "Video file is missing or empty" }
                        val key = CacheKey(source, file.canonicalPath, file.length(), file.lastModified(), request)
                        cache[key]?.takeIf { result ->
                            result.filterIsInstance<UIMessagePart.Image>().all { File(java.net.URI(it.url)).isFile }
                        }?.let { return@withTimeout it }
                        val result = AndroidVideoDecoder(file).use { decoder ->
                            observe(source, decoder, request, created)
                        }
                        currentCoroutineContext().ensureActive()
                        cache[key] = result
                        while (cache.size > 8) cache.remove(cache.keys.first())
                        result
                    }
                }
            }
        } catch (error: Throwable) {
            withContext(NonCancellable + Dispatchers.IO) { created.forEach { files.delete(it) } }
            throw error
        }
    }

    private suspend fun observe(
        source: String,
        decoder: AndroidVideoDecoder,
        request: VideoReadRequest,
        created: MutableList<Long>,
    ): List<UIMessagePart> {
        val plan = request.plan(decoder.info.durationUs)
        val images = mutableListOf<UIMessagePart.Image>()
        val frames = mutableListOf<JsonObject>()
        val tiles = mutableListOf<Pair<Long, Bitmap>>()
        val changes = PriorityQueue<VideoChange>(compareBy { it.score })
        var previous: IntArray? = null
        var previousTime = 0L
        var outputBytes = 0L
        suspend fun save(bitmap: Bitmap, times: List<Long>) {
            currentCoroutineContext().ensureActive()
            val bytes = bitmap.videoJpeg()
            outputBytes += bytes.size
            require(outputBytes <= 24L * 1024 * 1024) { "Video image budget exceeded; use fewer or smaller frames" }
            val saved = withContext(NonCancellable) {
                files.saveManagedFromBytes(FileFolders.UPLOAD, bytes, "video_frame.jpg", "image/jpeg").also { created += it.id }
            }
            images += UIMessagePart.Image(files.getFile(saved).toUri().toString(), metadata = buildJsonObject {
                put("video_source", source)
                put("times_s", JsonArray(times.map { JsonPrimitive(it / 1_000_000.0) }))
            })
        }
        try {
            if (request.operation != VideoOperation.PROBE) decoder.sample(
                plan.targetsUs, if (request.operation == VideoOperation.CHANGES) 160 else request.edge,
            ) { time, bitmap ->
                var keep = false
                try {
                    currentCoroutineContext().ensureActive()
                    frames += buildJsonObject { put("time_s", time / 1_000_000.0); put("timestamp", videoTimestamp(time)) }
                    when (request.operation) {
                        VideoOperation.SHEET -> { tiles += time to bitmap; keep = true }
                        VideoOperation.FRAMES -> {
                            val labeled = videoLabeledFrame(time, bitmap)
                            try { save(labeled, listOf(time)) } finally { labeled.recycle() }
                        }
                        VideoOperation.CHANGES -> {
                            val pixels = bitmap.videoPixels()
                            previous?.let { before ->
                                val score = videoChangeScore(before, pixels)
                                if (score > 0) {
                                    changes += VideoChange(previousTime, time, score)
                                    if (changes.size > request.top) changes.poll()
                                }
                            }
                            previous = pixels
                            previousTime = time
                        }
                        VideoOperation.PROBE -> Unit
                    }
                } finally {
                    if (!keep) bitmap.recycle()
                }
            }
            if (request.operation == VideoOperation.SHEET) {
                val sheet = videoContactSheet(tiles)
                try { save(sheet, tiles.map { it.first }) } finally { sheet.recycle() }
            }
        } finally {
            tiles.forEach { it.second.recycle() }
        }
        return listOf(UIMessagePart.Text(report(source, decoder.info, request.operation, plan, frames, changes).toString())) + images
    }

    private fun report(
        source: String,
        info: VideoInfo,
        operation: VideoOperation,
        plan: VideoSamplePlan,
        frames: List<JsonObject>,
        changes: Collection<VideoChange>,
    ): JsonObject = buildJsonObject {
        put("source", source)
        put("operation", operation.name.lowercase())
        put("duration_s", info.durationUs / 1_000_000.0)
        put("width", info.width)
        put("height", info.height)
        put("rotation", info.rotation)
        put("codec", info.codec)
        put("audio_tracks", info.audioTracks)
        put("audio_analyzed", false)
        put("time_origin", "first_video_sample")
        put("timestamp_accuracy", "decoded_presentation_time")
        if (operation != VideoOperation.PROBE) {
            put("start_s", plan.startUs / 1_000_000.0)
            put("end_s", plan.endUs / 1_000_000.0)
            put("sampling", "frame_on_screen_at_target; duplicate source frames returned once; samples do not establish full-video absence")
            put("sampled_frames", frames.size)
            put("truncated", plan.truncated)
            plan.nextStartUs?.let { put("next_start_s", it / 1_000_000.0) }
            if (operation == VideoOperation.CHANGES) {
                put("changes", buildJsonArray {
                    changes.sortedByDescending { it.score }.forEach { change -> add(buildJsonObject {
                        put("before_s", change.before / 1_000_000.0)
                        put("after_s", change.after / 1_000_000.0)
                        put("score", change.score)
                    }) }
                })
                put("candidate_intervals_only", true)
            } else put("frames", JsonArray(frames))
        }
    }

    private data class VideoChange(val before: Long, val after: Long, val score: Double)

    companion object { private val workers = Semaphore(1) }
}
