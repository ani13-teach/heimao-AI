package me.rerere.rikkahub.data.media.video

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.math.ceil
import kotlin.math.roundToLong

internal enum class VideoOperation { PROBE, SHEET, FRAMES, CHANGES }

internal data class VideoReadRequest(
    val operation: VideoOperation = VideoOperation.SHEET,
    val startSeconds: Double = 0.0,
    val endSeconds: Double? = null,
    val timestamps: List<Double>? = null,
    val count: Int = 16,
    val fps: Double = 2.0,
    val limit: Int = 24,
    val edge: Int = 960,
    val top: Int = 8,
) {
    companion object {
        fun parse(args: JsonObject): VideoReadRequest {
            val operation = args.text("operation")?.let { value ->
                requireNotNull(VideoOperation.entries.firstOrNull { it.name.equals(value, ignoreCase = true) }) {
                    "operation must be probe, sheet, frames or changes"
                }
            } ?: VideoOperation.SHEET
            val timestamps = args["timestamps_s"]?.let { value ->
                require(value is JsonArray && value.size in 1..60) { "timestamps_s must contain 1..60 times" }
                value.map { it.number("timestamps_s").also { time -> require(time >= 0) { "Times must be non-negative" } } }
            }
            val request = VideoReadRequest(
                operation = operation,
                startSeconds = args.number("start_s", 0.0),
                endSeconds = args["end_s"]?.number("end_s"),
                timestamps = timestamps,
                count = args.integer("count", 16, 1..16),
                fps = args.number("fps", 2.0),
                limit = args.integer("limit", 24, 1..60),
                edge = args.integer("edge", if (operation == VideoOperation.SHEET) 360 else 960, 128..1920),
                top = args.integer("top", 8, 1..20),
            )
            require(request.startSeconds >= 0 && (request.endSeconds == null || request.endSeconds > request.startSeconds)) {
                "Require 0 <= start_s < end_s"
            }
            require(request.fps in 0.1..30.0) { "fps must be 0.1..30; use timestamps_s for individual frames" }
            require(timestamps == null || operation == VideoOperation.FRAMES) { "timestamps_s is only available for frames" }
            require(timestamps == null || ("start_s" !in args && "end_s" !in args && "fps" !in args)) {
                "Use timestamps_s or a start_s/end_s/fps interval, not both"
            }
            require(operation != VideoOperation.SHEET || request.edge <= 480) { "sheet edge must be 128..480" }
            return request
        }
    }
}

internal data class VideoInfo(
    val durationUs: Long,
    val width: Int,
    val height: Int,
    val rotation: Int,
    val codec: String,
    val audioTracks: Int,
)

internal data class VideoSamplePlan(
    val targetsUs: List<Long>,
    val startUs: Long,
    val endUs: Long,
    val truncated: Boolean = false,
    val nextStartUs: Long? = null,
)

internal fun VideoReadRequest.plan(durationUs: Long): VideoSamplePlan {
    require(durationUs > 0) { "Video duration is unavailable" }
    val duration = durationUs / 1_000_000.0
    if (timestamps != null) {
        require(timestamps.all { it < duration }) { "timestamps_s must be before the video end ($duration seconds)" }
        val targets = timestamps.map { (it * 1_000_000).roundToLong().coerceAtMost(durationUs - 1) }.distinct().sorted()
        return VideoSamplePlan(targets, targets.first(), targets.last() + 1)
    }
    val end = endSeconds ?: duration
    require(startSeconds < duration && end <= duration + 0.000001) { "Interval must remain within the video ($duration seconds)" }
    val startUs = (startSeconds * 1_000_000).roundToLong()
    val endUs = (end * 1_000_000).roundToLong().coerceAtMost(durationUs)
    require(endUs > startUs) { "Interval is shorter than one microsecond" }
    if (operation == VideoOperation.PROBE) return VideoSamplePlan(emptyList(), startUs, endUs)
    if (operation == VideoOperation.SHEET) {
        val targets = (0 until count).map { index ->
            startUs + ((endUs - startUs - 1) * (index.toDouble() / (count - 1).coerceAtLeast(1))).roundToLong()
        }.distinct()
        return VideoSamplePlan(targets, startUs, endUs)
    }
    val budget = if (operation == VideoOperation.CHANGES) 240 else limit
    val total = ceil((endUs - startUs) / 1_000_000.0 * fps).coerceAtLeast(1.0)
    val targets = (0 until minOf(total, budget.toDouble()).toInt()).map { index ->
        startUs + (index * 1_000_000.0 / fps).roundToLong()
    }.filter { it < endUs }.distinct()
    val truncated = total > budget
    val next = if (truncated) startUs + (budget * 1_000_000.0 / fps).roundToLong() else null
    return VideoSamplePlan(targets, startUs, endUs, truncated, next)
}

internal fun JsonObject.text(name: String): String? = get(name)?.let {
    require(it is JsonPrimitive && it.isString && it.content.isNotBlank()) { "$name must be nonempty text" }
    it.content
}

internal fun JsonObject.integer(name: String, default: Int, range: IntRange): Int {
    val value = get(name) ?: return default
    require(value is JsonPrimitive && !value.isString) { "$name must be an integer" }
    return requireNotNull(value.intOrNull) { "$name must be an integer" }.also {
        require(it in range) { "$name must be ${range.first}..${range.last}" }
    }
}

private fun JsonObject.number(name: String, default: Double): Double = get(name)?.number(name) ?: default

private fun kotlinx.serialization.json.JsonElement.number(name: String): Double {
    require(this is JsonPrimitive && !isString) { "$name must be a finite number" }
    return requireNotNull(doubleOrNull?.takeIf { it.isFinite() }) { "$name must be a finite number" }
}
