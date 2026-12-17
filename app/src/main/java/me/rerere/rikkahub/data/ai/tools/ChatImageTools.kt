package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.validationFailure
import me.rerere.ai.ui.withValidationFailure
import kotlin.uuid.Uuid

internal const val IMAGE_RETRY_ACTION = "retry_chat_image"
internal val CHAT_IMAGE_TOOL_NAMES = setOf("generate_image", "edit_image", "list_chat_images")
internal fun isChatImageTool(name: String) = name == "generate_image" || name == "edit_image"
private const val TASK_METADATA = "chat_image_task"
private const val IMAGE_METADATA = "chat_generated_image"
private val imageJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
private const val IMAGE_SIZE_PATTERN = "^(auto|[1-9][0-9]{1,4}x[1-9][0-9]{1,4})$"
private val imageSizeRegex = Regex(IMAGE_SIZE_PATTERN)
private val imageSizeSeparator = Regex("\\s*[xX×]\\s*")

private class ChatImageArgumentException(
    val parameter: String,
    val received: JsonElement?,
    message: String,
) : IllegalArgumentException(message)

@Serializable
data class ChatImageRequest(
    val prompt: String,
    val size: String = "auto",
    val count: Int = 1,
    val referenceIds: List<String> = emptyList(),
    val modelId: String = "",
)

@Serializable
internal data class ChatImageResult(val id: String, val url: String)

@Serializable
internal data class ChatImageTask(
    val id: String,
    val request: ChatImageRequest,
    val status: String = "running",
    val images: List<ChatImageResult> = emptyList(),
    val startedAt: Long = System.currentTimeMillis(),
    val finishedAt: Long? = null,
    val error: String? = null,
    val retryCallId: String? = null,
)

@Serializable
internal data class ChatImageSource(
    val id: String,
    val url: String,
    val request: ChatImageRequest? = null,
    val taskId: String? = null,
)

internal val UIMessagePart.Tool.chatImageTask: ChatImageTask?
    get() = metadata?.get(TASK_METADATA)?.let {
        runCatching { imageJson.decodeFromJsonElement<ChatImageTask>(it) }.getOrNull()
    }

internal fun UIMessagePart.Tool.withChatImageTask(task: ChatImageTask): UIMessagePart.Tool = copy(
    metadata = JsonObject(metadata.orEmpty() + (TASK_METADATA to imageJson.encodeToJsonElement(task))),
    output = task.images.map { result ->
        UIMessagePart.Image(result.url, metadata = buildJsonObject {
            put(IMAGE_METADATA, imageJson.encodeToJsonElement(ChatImageSource(result.id, result.url, task.request, task.id)))
        })
    } + if (task.status == "running") emptyList() else listOf(UIMessagePart.Text(buildJsonObject {
        put("task_id", task.id)
        put("status", task.status)
        put("prompt", task.request.prompt)
        put("size", task.request.size)
        put("images", imageJson.encodeToJsonElement(task.images.map { it.id }))
        task.error?.let { put("error", it) }
    }.toString())),
)

internal fun UIMessagePart.Tool.finishChatImageTask(status: String, error: String): UIMessagePart.Tool {
    val task = chatImageTask ?: return this
    if (task.status != "running") return this
    return withChatImageTask(task.copy(status = status, finishedAt = System.currentTimeMillis(), error = error))
}

internal fun UIMessagePart.Tool.canRetryChatImage(): Boolean = isChatImageTool(toolName) &&
    chatImageTask?.let {
        it.status in setOf("failed", "cancelled", "interrupted", "running") &&
            it.images.size < it.request.count && it.retryCallId == null
    } == true

internal fun UIMessagePart.Tool.chatImageRetryRequest(): ChatImageRequest? {
    if (!canRetryChatImage()) return null
    val task = chatImageTask ?: return null
    return task.request.copy(count = task.request.count - task.images.size)
}

/** Resolve handles from selected originals, including images omitted from the compressed prompt. */
internal fun chatImageSources(messages: List<UIMessage>): List<ChatImageSource> = buildList {
    fun visit(parts: List<UIMessagePart>, messageId: Uuid, prefix: String = "") {
        parts.forEachIndexed { index, part ->
            when (part) {
                is UIMessagePart.Image -> {
                    val stored = part.metadata?.get(IMAGE_METADATA)?.let {
                        runCatching { imageJson.decodeFromJsonElement<ChatImageSource>(it) }.getOrNull()
                    }
                    add(stored?.copy(url = part.url) ?: ChatImageSource("image_${messageId}_${prefix}$index", part.url))
                }
                is UIMessagePart.Tool -> visit(part.output, messageId, "${prefix}${index}_")
                else -> Unit
            }
        }
    }
    messages.filterNot { it.isSynthetic }.forEach { visit(it.parts, it.id) }
}.distinctBy { it.id }

private fun JsonObject.integer(name: String, default: Int): Int {
    val value = get(name) ?: return default
    return (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: error("$name 必须是整数")
}

internal fun resolveChatImageRequest(
    name: String,
    arguments: JsonObject,
    sources: List<ChatImageSource>,
    modelId: String,
): ChatImageRequest {
    fun invalid(parameter: String, message: String): Nothing =
        throw ChatImageArgumentException(parameter, arguments[parameter], message)
    fun text(parameter: String): String? {
        val value = arguments[parameter] ?: return null
        if (value !is JsonPrimitive || !value.isString) invalid(parameter, "$parameter 必须是文字")
        return value.content
    }
    fun find(id: String, parameter: String) = sources.firstOrNull { it.id == id }
        ?: invalid(parameter, "参考图片编号不在当前聊天分支中，请用 list_chat_images 查询有效编号；没有图片时需先上传或生成图片")
    val editing = name == "edit_image"
    val previous = if (editing) text("previous_image_id")?.let { find(it, "previous_image_id") } else null
    val references = if (editing) arguments["reference_image_ids"]?.let { element ->
        if (element !is JsonArray) invalid("reference_image_ids", "reference_image_ids 必须是图片编号列表，不能填写路径或网址")
        element.map {
            (it as? JsonPrimitive)?.takeIf { value -> value.isString }?.content
                ?: invalid("reference_image_ids", "图片编号必须是文字，请用 list_chat_images 查询有效编号")
        }.distinct().also { ids -> ids.forEach { find(it, "reference_image_ids") } }
    } else null
    val ids = when {
        !editing -> emptyList()
        references != null -> references
        else -> listOf((previous ?: sources.lastOrNull())?.id
            ?: invalid("reference_image_ids", "当前聊天没有可修改的图片，请先上传或生成图片"))
    }
    if (ids.size > 16) invalid("reference_image_ids", "一次最多使用 16 张参考图")
    if (editing && ids.isEmpty()) {
        invalid("reference_image_ids", "请指定需要修改的图片编号，或省略 reference_image_ids 使用最近的图片")
    }
    val prompt = text("prompt")?.trim()?.takeIf { it.isNotEmpty() }
        ?: previous?.request?.prompt ?: invalid("prompt", "请提供完整画面要求")
    if (prompt.length > 32_000) invalid("prompt", "画面要求不能超过 32000 个字符")
    val count = arguments["count"]?.let {
        (it as? JsonPrimitive)?.takeUnless { value -> value.isString }?.intOrNull
            ?: invalid("count", "count 必须是 1～4 的整数，不能填写文字")
    } ?: 1
    if (count !in 1..4) invalid("count", "一次可以生成 1～4 张图片")
    val primaryReference = ids.firstOrNull()?.let { find(it, "reference_image_ids") }
    val rawSize = text("size") ?: previous?.request?.size ?: primaryReference?.request?.size ?: "auto"
    val size = if (rawSize.trim().equals("auto", ignoreCase = true)) "auto"
        else rawSize.trim().replace(imageSizeSeparator, "x")
    if (!imageSizeRegex.matches(size)) {
        invalid("size", "图片尺寸应为 auto 或像素宽x高，例如 1024x1024；不能填写 16:9、2K 或附带单位。可省略 size 继承已有尺寸，无已有尺寸时使用 auto；横竖图和清晰度要求写入 prompt")
    }
    return ChatImageRequest(prompt, size, count, ids, modelId)
}

internal fun projectChatImageContext(messages: List<UIMessage>, supportsImages: Boolean): List<UIMessage> {
    if (supportsImages) return messages
    return messages.map { message ->
        message.copy(parts = message.parts.map { part ->
            if (part !is UIMessagePart.Tool || !isChatImageTool(part.toolName)) part
            else part.copy(output = part.output.map { output ->
                if (output !is UIMessagePart.Image) output
                else UIMessagePart.Text("Image saved. Use the image handle in the tool result or list_chat_images to edit it. The current chat model cannot inspect images.")
            })
        })
    }
}

internal fun duplicateChatImageTask(messages: List<UIMessage>, request: ChatImageRequest, callId: String): ChatImageTask? {
    val current = messages.flatMap { it.getTools() }.firstOrNull { it.toolCallId == callId }
    if (current?.metadata?.containsKey("chat_image_retry") == true) return null
    val lastUser = messages.indexOfLast { it.role == me.rerere.ai.core.MessageRole.USER && !it.isSynthetic }
    return messages.drop((lastUser + 1).coerceAtLeast(0)).flatMap { it.getTools() }
        .filter { it.toolCallId != callId }
        .mapNotNull { it.chatImageTask }
        .firstOrNull { it.request == request }
}

internal fun ChatImageRequest.arguments(): JsonObject = buildJsonObject {
    put("prompt", prompt)
    put("size", size)
    put("count", count)
    if (referenceIds.isNotEmpty()) put("reference_image_ids", imageJson.encodeToJsonElement(referenceIds))
}

private fun imageSourceList(sources: List<ChatImageSource>, offset: Int, limit: Int) = buildJsonObject {
    put("total", sources.size)
    put("images", buildJsonArray {
        sources.drop(offset).take(limit).forEachIndexed { index, source ->
            add(buildJsonObject {
                put("number", offset + index + 1)
                put("image_id", source.id)
                source.taskId?.let { put("task_id", it) }
                source.request?.let {
                    put("prompt", it.prompt)
                    put("size", it.size)
                    put("count", it.count)
                }
            })
        }
    })
}

private fun UIMessagePart.Tool.chatImageArgumentFailure(): JsonObject? {
    if (!isChatImageTool(toolName) || chatImageTask != null) return null
    return output.filterIsInstance<UIMessagePart.Text>().firstNotNullOfOrNull { part ->
        (runCatching { imageJson.parseToJsonElement(part.text) }.getOrNull() as? JsonObject)?.takeIf {
            it["status"] == JsonPrimitive("invalid_arguments") && it["request_submitted"] == JsonPrimitive(false)
        }
    }
}

internal fun UIMessagePart.Tool.withChatImageArgumentValidation(): UIMessagePart.Tool {
    val failure = chatImageArgumentFailure() ?: return this
    val reason = (failure["error"] as? JsonPrimitive)?.contentOrNull ?: "图片参数有误"
    return withValidationFailure(reason, buildJsonObject {
        put("tool", toolName)
        failure["parameter"]?.let { put("parameter", it) }
    }).copy(output = output)
}

/** Image arguments get one correction per real user turn, including after a restart. */
internal fun chatImageArgumentRecoveryExhausted(messages: List<UIMessage>): Boolean {
    val start = messages.indexOfLast { it.role == MessageRole.USER && !it.isSynthetic }.coerceAtLeast(0)
    val failedGroups = messages.drop(start).filter { it.role == MessageRole.ASSISTANT }.flatMap { message ->
        message.getTools().filter {
            isChatImageTool(it.toolName) && (it.validationFailure != null || it.chatImageArgumentFailure() != null)
        }.map { it.callGroupId ?: message.id.toString() }
    }.distinct()
    return failedGroups.size >= 2
}

internal fun createChatImageTools(
    modelId: String,
    messages: () -> List<UIMessage>,
    enabled: Boolean = true,
    execute: suspend (ChatImageRequest, List<ChatImageSource>) -> List<UIMessagePart>,
): List<Tool> {
    if (!enabled) return emptyList()
    suspend fun executeImage(name: String, input: JsonElement): List<UIMessagePart> {
        val sources = if (name == "edit_image") chatImageSources(messages()) else emptyList()
        val request = try {
            val arguments = input as? JsonObject
                ?: throw ChatImageArgumentException("arguments", input, "工具参数必须是 JSON 对象")
            resolveChatImageRequest(name, arguments, sources, modelId)
        } catch (error: ChatImageArgumentException) {
            return listOf(UIMessagePart.Text(buildJsonObject {
                put("status", "invalid_arguments")
                put("request_submitted", false)
                put("parameter", error.parameter)
                put("received", error.received ?: JsonNull)
                put("error", error.message)
            }.toString()))
        }
        return execute(request, sources)
    }
    fun schema(edit: Boolean) = InputSchema.Obj(buildJsonObject {
        put("prompt", buildJsonObject {
            put("type", "string")
            put("maxLength", 32_000)
            put("description", if (edit)
                "Complete desired image description, including details to retain and all requested changes. Required unless previous_image_id supplies a saved generation prompt."
            else "Complete description of the image to create.")
        })
        put("size", buildJsonObject {
            put("type", "string")
            put("pattern", IMAGE_SIZE_PATTERN)
            put("description", "Use auto or pixel widthxheight, e.g. 1024x1024. Put aspect ratio and resolution labels in prompt; use only supported dimensions. " +
                if (edit) "If omitted, inherits previous_image_id's saved size, then the first reference's saved size, then auto. Explicit auto overrides inheritance."
                else "Defaults to auto.")
        })
        put("count", buildJsonObject {
            put("type", "integer"); put("minimum", 1); put("maximum", 4); put("default", 1)
            put("description", "Does not inherit the previous image count.")
        })
        if (edit) {
            put("previous_image_id", buildJsonObject {
                put("type", "string")
                put("description", "Source handle supplying saved prompt and size. Uploaded images have no saved generation prompt.")
            })
            put("reference_image_ids", buildJsonObject {
                put("type", "array")
                put("items", buildJsonObject { put("type", "string") })
                put("maxItems", 16)
                put("description", "Nonempty source-handle list in reference order; never paths or URLs. If omitted, uses previous_image_id or the latest image. Multiple references require image-model support.")
            })
        }
    }, required = if (edit) null else listOf("prompt"))
    return listOf(
        Tool(
            name = "generate_image",
            description = "Create new images from text. To preserve an existing image's composition or identity, use edit_image.",
            parameters = { schema(false) },
            systemPrompt = { _, _ ->
                """
                    Generate or edit only when the user requests images; report success only after returned images.
                    Use list_chat_images to resolve real handles and saved requests from this branch, including compressed history. Never guess handles. To redraw with the same text, pass the saved prompt and size explicitly to generate_image.
                    For status=invalid_arguments with request_submitted=false, correct the reported arguments at most once per user request; never repeat unchanged invalid input. Ask if required input is unavailable.
                    After any other failure, cancellation or interruption, retry only at the user's explicit request; the service may already have received the request.
                """.trimIndent()
            },
            execute = { input -> executeImage("generate_image", input) },
        ),
        Tool(
            name = "edit_image",
            description = "Edit uploaded or generated images in this chat.",
            parameters = { schema(true) },
            execute = { input -> executeImage("edit_image", input) },
        ),
        Tool(
            name = "list_chat_images",
            description = "List uploaded and generated images on the current chat branch in chronological order, with stable handles, image numbers and saved generation requests. Use to resolve older images after history compression.",
            parameters = { InputSchema.Obj(buildJsonObject {
                put("offset", buildJsonObject { put("type", "integer"); put("minimum", 0) })
                put("limit", buildJsonObject { put("type", "integer"); put("minimum", 1); put("maximum", 50) })
            }) },
            execute = { input ->
                val args = input.jsonObject
                val offset = args.integer("offset", 0)
                val limit = args.integer("limit", 20)
                require(offset >= 0 && limit in 1..50) { "图片列表范围无效" }
                listOf(UIMessagePart.Text(imageSourceList(chatImageSources(messages()), offset, limit).toString()))
            },
        ),
    )
}
