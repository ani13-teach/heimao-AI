package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.media.video.VideoOperation
import me.rerere.rikkahub.data.media.video.VideoReadRequest
import me.rerere.rikkahub.data.media.video.integer
import me.rerere.rikkahub.data.media.video.text

internal val CHAT_VIDEO_TOOL_NAMES = setOf("read_video", "list_chat_videos")

internal val chatVideoToolExamples: List<JsonObject> = listOf(
    """{"tool":"list_chat_videos","arguments":{}}""",
    """{"tool":"read_video","arguments":{"path":"/workspace/recording.mp4"}}""",
    """{"tool":"read_video","arguments":{"path":"/workspace/recording.mp4","operation":"frames","start_s":3,"end_s":5,"fps":10,"limit":20,"edge":1280}}""",
    """{"tool":"read_video","arguments":{"path":"/workspace/recording.mp4","operation":"changes","start_s":0,"end_s":10,"fps":2,"top":4}}""",
).map { Json.parseToJsonElement(it).jsonObject }

internal data class ChatVideoSource(val id: String, val url: String, val name: String)

internal sealed interface ChatVideoInput {
    data class Attachment(val source: ChatVideoSource) : ChatVideoInput
    data class Workspace(val path: AiWorkspacePath) : ChatVideoInput
}

private fun videoSource(part: UIMessagePart, messageId: String, position: String): ChatVideoSource? {
    val url = when (part) {
        is UIMessagePart.Video -> part.url
        is UIMessagePart.Document -> if (part.mime == "video/mp4" || part.fileName.endsWith(".mp4", ignoreCase = true)) part.url else return null
        else -> return null
    }
    val name = if (part is UIMessagePart.Document) part.fileName else url.substringBefore('?').substringAfterLast('/').ifBlank { "video.mp4" }
    return ChatVideoSource("video_${messageId}_$position", url, name)
}

internal fun chatVideoSources(messages: List<UIMessage>): List<ChatVideoSource> = buildList {
    fun visit(parts: List<UIMessagePart>, messageId: String, prefix: String = "") {
        parts.forEachIndexed { index, part ->
            videoSource(part, messageId, "$prefix$index")?.let { add(it) }
            if (part is UIMessagePart.Tool) visit(part.output, messageId, "${prefix}${index}_")
        }
    }
    messages.filterNot { it.isSynthetic }.forEach { visit(it.parts, it.id.toString()) }
}.distinctBy { it.id }

internal fun projectChatVideoContext(messages: List<UIMessage>, enabled: Boolean): List<UIMessage> {
    if (!enabled) return messages
    fun project(parts: List<UIMessagePart>, messageId: String, prefix: String = ""): List<UIMessagePart> = parts.mapIndexed { index, part ->
        val source = videoSource(part, messageId, "$prefix$index")
        when {
            source != null -> UIMessagePart.Text(buildJsonObject {
                put("video_id", source.id)
                put("name", source.name)
                put("inspection_tool", "read_video")
            }.toString())
            part is UIMessagePart.Tool -> part.copy(output = project(part.output, messageId, "${prefix}${index}_"))
            else -> part
        }
    }
    return messages.map { message ->
        if (message.isSynthetic) message else message.copy(parts = project(message.parts, message.id.toString()))
    }
}

internal fun createChatVideoTools(
    messages: () -> List<UIMessage>,
    supportsImages: Boolean,
    read: suspend (ChatVideoInput, VideoReadRequest) -> List<UIMessagePart>,
): List<Tool> = listOf(
    Tool(
        name = "read_video",
        deferToCodemode = true,
        description = """
            Inspect local MP4 video through timestamped overview images or selected frames.
            Runs locally without a skill or video-model service. Default sheet returns metadata and up to 16 overview frames in one image.
            Start with sheet, then inspect a suspicious interval with frames; changes only identifies candidates and cannot prove an event absent.
            Times are seconds from the first video sample. Images show actual decoded presentation times; repeated source frames are returned once.
            Visual operations require the current model to support image input. Audio is never transcribed or analyzed.
            Use text(await tools.read_video(args)) to expose timing metadata; returned images are forwarded to the model automatically.
            For older attachments use list_chat_videos. Supply exactly one of video_id or an absolute path under /workspace.
            For truncated interval results, continue at next_start_s. Narrow the interval for brief events; increase edge to read small text.
        """.trimIndent().replace("\n", " "),
        parameters = { videoReadParameters() },
        execute = { input ->
            val args = input.jsonObject
            val videoId = args.text("video_id")
            val path = args.text("path")
            require((videoId != null) xor (path != null)) { "Supply exactly one of video_id or path" }
            val request = VideoReadRequest.parse(args)
            require(request.operation == VideoOperation.PROBE || supportsImages) {
                "The current model cannot inspect images; select a model with image input to analyze video frames"
            }
            val source = if (videoId != null) {
                ChatVideoInput.Attachment(chatVideoSources(messages()).firstOrNull { it.id == videoId }
                    ?: error("Video is not on the current chat branch; use list_chat_videos for valid IDs"))
            } else ChatVideoInput.Workspace(normalizeAiWorkspacePath(requireNotNull(path)))
            read(source, request)
        },
    ),
    Tool(
        name = "list_chat_videos",
        deferToCodemode = true,
        supportsParallelCalls = true,
        description = "List video attachments from the current selected chat branch, including originals omitted by context compression. Returns stable video IDs for read_video.",
        parameters = { InputSchema.Obj(buildJsonObject {
            put("offset", buildJsonObject { put("type", "integer"); put("minimum", 0) })
            put("limit", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 50) })
        }) },
        execute = { input ->
            val args = input.jsonObject
            val offset = args.integer("offset", 0, 0..Int.MAX_VALUE)
            val limit = args.integer("limit", 20, 1..50)
            val sources = chatVideoSources(messages())
            val page = sources.drop(offset).take(limit)
            listOf(UIMessagePart.Text(buildJsonObject {
                put("total", sources.size)
                put("offset", offset)
                put("has_more", offset.toLong() + page.size < sources.size)
                put("videos", buildJsonArray { page.forEach { source -> add(buildJsonObject {
                    put("video_id", source.id)
                    put("name", source.name)
                }) } })
            }.toString()))
        },
    ),
)

private fun videoReadParameters(): InputSchema.Obj = InputSchema.Obj(buildJsonObject {
    put("video_id", buildJsonObject { put("type", "string"); put("description", "Stable ID shown on an attachment or returned by list_chat_videos. Never a URL or guessed ID.") })
    put("path", buildJsonObject { put("type", "string"); put("description", "Alternative to video_id: absolute MP4 path inside the current /workspace.") })
    put("operation", buildJsonObject {
        put("type", "string")
        put("enum", JsonArray(listOf("probe", "sheet", "frames", "changes").map(::JsonPrimitive)))
        put("default", "sheet")
        put("description", "probe: metadata; sheet: overview; frames: clear individual images; changes: ranked visual-change intervals, sampled at fps, max 240 samples.")
    })
    put("start_s", buildJsonObject { put("type", "number"); put("minimum", 0); put("description", "Interval start, defaults to 0. A frame already on screen at this time can have an earlier actual timestamp.") })
    put("end_s", buildJsonObject { put("type", "number"); put("exclusiveMinimum", 0); put("description", "Exclusive interval end; defaults to video duration.") })
    put("timestamps_s", buildJsonObject {
        put("type", "array"); put("minItems", 1); put("maxItems", 60)
        put("items", buildJsonObject { put("type", "number"); put("minimum", 0) })
        put("description", "For frames only: individual times before the video end. Cannot combine with start_s, end_s or fps. Sorted and deduplicated.")
    })
    put("count", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 16); put("default", 16); put("description", "sheet sample count.") })
    put("fps", buildJsonObject { put("type", "number"); put("minimum", 0.1); put("maximum", 30); put("default", 2); put("description", "Sampling density for frames intervals and changes; not the source video's frame rate.") })
    put("limit", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 60); put("default", 24); put("description", "Maximum interval sampling targets for frames. Follow next_start_s when truncated.") })
    put("edge", buildJsonObject { put("type", "integer"); put("minimum", 128); put("maximum", 1920); put("description", "Maximum image side before timestamp labeling. sheet: default 360, max 480; frames: default 960, max 1920. Does not upscale the source.") })
    put("top", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 20); put("default", 8); put("description", "Maximum candidate intervals returned by changes.") })
})
