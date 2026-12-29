package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.JsonNull
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.DiffMetadata
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.AssistantWorkspaceAccessGate
import me.rerere.rikkahub.data.workspace.WorkspaceAptPlanService
import me.rerere.rikkahub.data.workspace.WorkspaceAptRequest
import me.rerere.rikkahub.data.workspace.MAX_WORKSPACE_SHELL_COMMAND_CHARS
import me.rerere.rikkahub.utils.generateUnifiedDiff
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceStorageArea
import org.koin.java.KoinJavaComponent.getKoin
import java.io.ByteArrayOutputStream

private const val SHELL_TIMEOUT_MAX_SECONDS = WorkspaceManager.MAX_COMMAND_TIMEOUT_MS / 1_000L
private const val MAX_READ_FILE_BYTES = 8L * 1024 * 1024
private const val WORKSPACE_ROOT = "/workspace"

internal const val WORKSPACE_TOOL_REQUIRES_APPROVAL = false

suspend fun createWorkspaceTools(
    workspaceId: String?,
    workspaceRepository: WorkspaceRepository,
    cwd: String? = null,
    assistantId: String? = null,
    conversationId: String? = null,
    accessGate: AssistantWorkspaceAccessGate,
): List<Tool> {
    if (workspaceId.isNullOrBlank()) return emptyList()
    require(!assistantId.isNullOrBlank() && !conversationId.isNullOrBlank()) {
        "Workspace tools require an assistant and conversation owner"
    }
    val shellCwd = normalizeAiWorkspaceCwd(cwd)

    return listOf(
        createReadFileTool(workspaceId, workspaceRepository, assistantId, conversationId, accessGate),
        createWriteFileTool(workspaceId, workspaceRepository, assistantId, conversationId, accessGate),
        createEditFileTool(workspaceId, workspaceRepository, assistantId, conversationId, accessGate),
        createShellTool(
            workspaceId = workspaceId,
            workspaceRepository = workspaceRepository,
            defaultCwd = shellCwd,
            assistantId = assistantId,
            conversationId = conversationId,
            accessGate = accessGate,
        ),
    ) + createWorkspaceRuntimeTools(
        workspaceId, workspaceRepository, assistantId, conversationId, shellCwd, accessGate,
    )
}

private val IMAGE_EXTENSIONS = setOf(
    "png", "jpg", "jpeg", "gif", "webp", "bmp", "svg", "heic", "heif", "avif", "ico",
)

private fun String.isImagePath(): Boolean =
    substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS

internal fun workspaceReadFileParameters(): InputSchema.Obj = InputSchema.Obj(
    properties = buildJsonObject {
        putPathProperty()
        put("offset", buildJsonObject {
            put("type", "integer")
            put("minimum", 0)
            put("description", "Zero-based UTF-16 character offset for text; defaults to 0. Use the returned nextOffset.")
        })
        put("limit", buildJsonObject {
            put("type", "integer")
            put("minimum", 1)
            put("maximum", WORKSPACE_READ_PAGE_MAX_CHARS)
            put("description", "Text characters per page, 1..12000; defaults to 12000. Larger values are capped at 12000; follow nextOffset while hasMore is true. Ignored for images.")
        })
    },
    required = listOf("path"),
)

internal fun workspaceWriteFileParameters(): InputSchema.Obj = InputSchema.Obj(
    properties = buildJsonObject {
        putPathProperty()
        put("text", buildJsonObject {
            put("type", "string")
            put("description", "UTF-8 text content to write. Use text; content is accepted as an alias.")
        })
        put("overwrite", buildJsonObject {
            put("type", "boolean")
            put("description", "Whether to overwrite an existing file. Defaults to true.")
        })
    },
    required = listOf("path", "text"),
)

internal fun workspaceEditFileParameters(): InputSchema.Obj = InputSchema.Obj(
    properties = buildJsonObject {
        putPathProperty()
        put("old_text", buildJsonObject {
            put("type", "string")
            put("description", "Exact text to replace")
        })
        put("new_text", buildJsonObject {
            put("type", "string")
            put("description", "Replacement text")
        })
        put("replace_all", buildJsonObject {
            put("type", "boolean")
            put("description", "Whether to replace every occurrence. Defaults to false.")
        })
    },
    required = listOf("path", "old_text", "new_text"),
)

private fun createReadFileTool(
    workspaceId: String,
    workspaceRepository: WorkspaceRepository,
    assistantId: String,
    conversationId: String,
    accessGate: AssistantWorkspaceAccessGate,
) = Tool(
    name = "workspace_read_file",
    deferToCodemode = !WORKSPACE_TOOL_REQUIRES_APPROVAL,
    supportsParallelCalls = true,
    description = """
        Read a file from the current conversation's workspace. Paths must be absolute and remain under /workspace.
        Supports UTF-8 text and image files. Text is paged by zero-based UTF-16 character offset; defaults to 12000 characters. Larger limits are capped at 12000.
        Use nextOffset while hasMore is true. Inside codemode, start with limit=1000 and return one page with offset, nextOffset and hasMore.
        If codemode truncates output, retry the same offset with a smaller limit or a larger max_output_tokens budget before advancing.
        Large files do not need to fit in memory. Use workspace_preview_csv for CSV header, record count and sample rows.
    """.trimIndent().replace("\n", " "),
    parameters = ::workspaceReadFileParameters,
    needsApproval = { WORKSPACE_TOOL_REQUIRES_APPROVAL },
    execute = { input ->
        accessGate.withWorkspaceReadAccess(assistantId, conversationId, workspaceId) {
            val params = input.jsonObject
            val path = normalizeAiWorkspacePath(params.string("path") ?: error("path is required"))
            val parts = if (path.absolute.isImagePath()) {
                val buffer = workspaceRepository.readWorkspaceBuffer(workspaceId, path)
                val filesManager = getKoin().get<FilesManager>()
                val uris = filesManager.createChatFilesByByteArrays(listOf(buffer.toByteArray()))
                listOf(
                    UIMessagePart.Image(url = uris.first().toString()),
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("path", path.absolute)
                            put("description", "Image file read successfully")
                        }.toString()
                    ),
                )
            } else {
                val offset = params["offset"]?.jsonPrimitive?.content?.toLongOrNull() ?: if ("offset" in params) error("offset must be a non-negative integer") else 0L
                val limit = params["limit"]?.jsonPrimitive?.content?.toIntOrNull() ?: if ("limit" in params) error("limit must be an integer in 1..12000") else WORKSPACE_READ_PAGE_MAX_CHARS
                val page = workspaceRepository.readTextPage(workspaceId, path.relative, offset, limit)
                listOf(
                    UIMessagePart.Text(
                        buildJsonObject {
                            put("path", path.absolute)
                            put("text", page.text)
                            put("offset", page.offset)
                            put("nextOffset", page.nextOffset)
                            put("hasMore", page.hasMore)
                        }.toString()
                    )
                )
            }
            parts
        }
    },
)

private fun createWriteFileTool(
    workspaceId: String,
    workspaceRepository: WorkspaceRepository,
    assistantId: String,
    conversationId: String,
    accessGate: AssistantWorkspaceAccessGate,
) = Tool(
    name = "workspace_write_file",
    deferToCodemode = !WORKSPACE_TOOL_REQUIRES_APPROVAL,
    description = """
        Write a UTF-8 text file in the current conversation's workspace. Supply path and text; content is accepted as an alias for text. Paths must be absolute and remain under /workspace.
    """.trimIndent().replace("\n", " "),
    parameters = ::workspaceWriteFileParameters,
    needsApproval = { WORKSPACE_TOOL_REQUIRES_APPROVAL },
    execute = { input ->
        accessGate.withWorkspaceAccess(assistantId, conversationId, workspaceId) {
            val params = input.jsonObject
            val overwrite = params.boolean("overwrite", default = true)
            val path = normalizeAiWorkspacePath(params.string("path") ?: error("path is required"))
            val text = params.string("text") ?: error("text is required")
            val entry = workspaceRepository.writeTextInWorkspace(workspaceId, path, text, overwrite)
            listOf(UIMessagePart.Text(entry.toJson().toString(), metadata = buildJsonObject { put("workspace_id", workspaceId); put("workspace_path", entry.path) }))
        }
    },
)

private fun createEditFileTool(
    workspaceId: String,
    workspaceRepository: WorkspaceRepository,
    assistantId: String,
    conversationId: String,
    accessGate: AssistantWorkspaceAccessGate,
) = Tool(
    name = "workspace_edit_file",
    deferToCodemode = !WORKSPACE_TOOL_REQUIRES_APPROVAL,
    description = """
        Edit a UTF-8 text file in the current conversation's workspace. Paths must be absolute and remain under /workspace.
        Provide old_text and new_text. Aliases oldText, newText and replaceAll are accepted. By default old_text must occur exactly once; set replace_all=true to replace every occurrence.
        If no exact match is found, whitespace-tolerant line matching is attempted automatically.
    """.trimIndent().replace("\n", " "),
    parameters = ::workspaceEditFileParameters,
    needsApproval = { WORKSPACE_TOOL_REQUIRES_APPROVAL },
    execute = { input ->
        accessGate.withWorkspaceAccess(assistantId, conversationId, workspaceId) {
            val params = input.jsonObject
            val replaceAll = params.boolean("replace_all", default = false)
            val path = normalizeAiWorkspacePath(params.string("path") ?: error("path is required"))
            val oldText = params.string("old_text") ?: error("old_text is required")
            val newText = params.string("new_text") ?: error("new_text is required")
            require(oldText.isNotEmpty()) { "old_text must not be empty" }

            val original = workspaceRepository.readTextInWorkspace(workspaceId, path)
            val result = try {
                replaceText(original, oldText, newText, replaceAll)
            } catch (e: IllegalArgumentException) {
                error("${e.message} (path: ${path.absolute})")
            }
            val entry = workspaceRepository.writeTextInWorkspace(
                workspaceId = workspaceId,
                path = path,
                text = result.updated,
                overwrite = true,
            )
            val diff = generateUnifiedDiff(original, result.updated, entry.path)
            listOf(
                UIMessagePart.Text(
                    text = buildJsonObject {
                        put("path", entry.path)
                        put("replacements", result.replacements)
                        if (result.strategy != ExactReplacer.name) put("matchStrategy", result.strategy)
                        put("sizeBytes", entry.sizeBytes)
                        put("updatedAt", entry.updatedAt)
                    }.toString(),
                    metadata = buildJsonObject {
                        diff?.let { value -> DiffMetadata(diff = value).toMetadata().forEach { (key, element) -> put(key, element) } }
                        put("workspace_id", workspaceId)
                        put("workspace_path", entry.path)
                    },
                )
            )
        }
    },
)

internal fun workspaceShellDescription(defaultCwd: String = ""): String = buildString {
    append("Run a shell command in the current workspace. ")
    append("The working directory is always /workspace or one of its subdirectories. ")
    append("Supports common file and text commands, Python, pipelines, redirection (<, >, >>) and command combinations (&&, ;). ")
    append("Shell loops, heredoc, wildcard expansion, command substitution, user variables and stderr redirection (2>) are unsupported. ")
    append("Use workspace_search for cross-file literal/regex search (all directories by default; optional excludeDirs and extensions). Prefer workspace_csv, workspace_json and workspace_text for routine file processing; use workspace_python for complex analysis and multiline code. Use workspace_list_files to get exact file paths. ")
    append("Use python3 -m pip list and python3 -m pip install PACKAGE[==VERSION] for online third-party Python dependencies, shared across all workspaces and retained across app upgrades. Only compatible wheels are supported. ")
    append("stdout and stderr are returned separately; avoid /dev/null redirection. ")
    append("This portable command runner is not a complete Bash or Linux distribution; apt and system package installation are unavailable. ")
    append("The workspace does not mount or expose /skills, /upload, /tool_outputs, /proc, /sys, or external app directories. ")
    if (defaultCwd.isNotBlank()) {
        append("Defaults to '$defaultCwd'. ")
    }
    append("Workspace tools do not require per-call approval. Commands are limited to $MAX_WORKSPACE_SHELL_COMMAND_CHARS characters. Requires the workspace shell to be ready.")
}

internal fun workspaceShellParametersSchema(defaultCwd: String = ""): JsonObject = buildJsonObject {
    put("command", buildJsonObject {
        put("type", "string")
        put("description", "Shell command to run (maximum $MAX_WORKSPACE_SHELL_COMMAND_CHARS characters)")
    })
    put("cwd", buildJsonObject {
        put("type", "string")
        put(
            "description",
            if (defaultCwd.isNotBlank()) {
                "Working directory under /workspace; accepts a relative path or an absolute /workspace path. Defaults to '$defaultCwd'."
            } else {
                "Working directory under /workspace; accepts a relative path or an absolute /workspace path. Defaults to /workspace."
            }
        )
    })
    put("timeout", buildJsonObject {
        put("type", "integer")
        put(
            "description",
            "Command timeout in seconds. Defaults to 30, max $SHELL_TIMEOUT_MAX_SECONDS."
        )
    })
}

internal fun validateWorkspaceShellCommand(command: String): String {
    require(command.isNotBlank()) { "command is required" }
    require(command.length <= MAX_WORKSPACE_SHELL_COMMAND_CHARS) {
        "command is too long (max $MAX_WORKSPACE_SHELL_COMMAND_CHARS characters)"
    }
    return command
}

private fun createShellTool(
    workspaceId: String,
    workspaceRepository: WorkspaceRepository,
    defaultCwd: String = "",
    assistantId: String,
    conversationId: String,
    accessGate: AssistantWorkspaceAccessGate,
) = Tool(
    name = "workspace_shell",
    deferToCodemode = !WORKSPACE_TOOL_REQUIRES_APPROVAL,
    description = workspaceShellDescription(defaultCwd),
    parameters = {
        InputSchema.Obj(
            properties = workspaceShellParametersSchema(defaultCwd),
            required = listOf("command"),
        )
    },
    needsApproval = { WORKSPACE_TOOL_REQUIRES_APPROVAL },
    execute = { input ->
        accessGate.withWorkspaceAccess(assistantId, conversationId, workspaceId) {
            val params = input.jsonObject
            val command = validateWorkspaceShellCommand(
                params.string("command") ?: error("command is required")
            )
            val cwd = normalizeAiWorkspaceCwd(params.string("cwd") ?: defaultCwd)
            val timeoutMillis = params.string("timeout")?.toLongOrNull()
                ?.coerceIn(1L, SHELL_TIMEOUT_MAX_SECONDS)
                ?.times(1_000L)
                ?: WorkspaceManager.DEFAULT_COMMAND_TIMEOUT_MS
            val result = workspaceRepository.executeAiPackageCommand(workspaceId, command, cwd, timeoutMillis)
            listOf(
                UIMessagePart.Text(
                    result.toWorkspaceJson().toString(),
                    metadata = buildJsonObject { put("workspace_id", workspaceId) },
                )
            )
        }
    },
)

private fun createAptPlanTool(
    workspaceId: String,
    assistantId: String,
    conversationId: String,
    accessGate: AssistantWorkspaceAccessGate,
) = Tool(
    name = "workspace_apt_plan",
    description = "Simulate a public Linux apt package change for review. No packages are changed. Requires a shared workspace. Use workspace_apt_execute with its planId and planFingerprint to request explicit user approval for the exact plan.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("action", buildJsonObject {
                    put("type", "string")
                    put("enum", buildJsonArray { listOf("install", "remove", "upgrade").forEach { add(JsonPrimitive(it)) } })
                })
                put("packages", buildJsonObject {
                    put("type", "array")
                    put("items", buildJsonObject { put("type", "string") })
                })
                put("purge", buildJsonObject { put("type", "boolean") })
            },
            required = listOf("action", "packages"),
        )
    },
    needsApproval = { false },
    execute = { input ->
        accessGate.withWorkspaceAccess(assistantId, conversationId, workspaceId) {
            val params = input.jsonObject
            val action = requireNotNull(params.string("action")) { "action is required" }
            val packages = params["packages"]?.jsonArray?.map { it.jsonPrimitive.content }
                ?: error("packages are required")
            val request = WorkspaceAptRequest.fromWireName(action, packages, params.boolean("purge", false))
            val plan = getKoin().get<WorkspaceAptPlanService>()
                .createPlan(workspaceId, assistantId, conversationId, request)
            listOf(UIMessagePart.Text(buildJsonObject {
                put("planId", plan.planId)
                put("action", plan.action)
                put("summary", plan.summaryJson)
                put("planFingerprint", plan.planFingerprint)
                put("expiresAt", plan.expiresAt)
                put("status", "simulation_only")
            }.toString()))
        }
    },
)

private fun createAptExecuteTool(
    workspaceId: String,
    assistantId: String,
    conversationId: String,
    accessGate: AssistantWorkspaceAccessGate,
) = Tool(
    name = "workspace_apt_execute",
    description = "Request user approval to execute a previously simulated public apt plan. Pass only its planId and planFingerprint. Approval is bound to this specific plan and tool call; stale plans are rejected.",
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("planId", buildJsonObject { put("type", "string") })
                put("planFingerprint", buildJsonObject { put("type", "string") })
            },
            required = listOf("planId", "planFingerprint"),
        )
    },
    needsApproval = { true },
    execute = { input ->
        accessGate.withWorkspaceAccess(assistantId, conversationId, workspaceId) {
            val planId = input.jsonObject.string("planId") ?: error("planId is required")
            val fingerprint = input.jsonObject.string("planFingerprint") ?: error("planFingerprint is required")
            val toolCallId = currentCoroutineContext()[WorkspaceAptToolCall]?.id
                ?: error("Public apt execution requires a bound tool call")
            val service = getKoin().get<WorkspaceAptPlanService>()
            // Confirmation is persisted by ChatService before the tool resumes; never trust the
            // model's fingerprint as the final permission check.
            val result = service.execute(
                planId, workspaceId, assistantId, conversationId, toolCallId,
                planFingerprint = fingerprint,
            )
            listOf(UIMessagePart.Text(buildJsonObject {
                put("planId", planId)
                put("operationId", result.operationId)
                put("state", result.state)
                result.exitCode?.let { put("exitCode", it) }
            }.toString()))
        }
    },
)

private fun kotlinx.serialization.json.JsonObject.string(name: String): String? = runCatching {
    this[name]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
}.getOrNull()

private fun kotlinx.serialization.json.JsonObject.boolean(name: String, default: Boolean): Boolean =
    runCatching {
        this[name]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
    }.getOrNull() ?: default

private suspend fun WorkspaceRepository.readTextInWorkspace(
    workspaceId: String,
    path: AiWorkspacePath,
): String = readWorkspaceBuffer(workspaceId, path).toString(Charsets.UTF_8.name())

private suspend fun WorkspaceRepository.readWorkspaceBuffer(
    workspaceId: String,
    path: AiWorkspacePath,
): ByteArrayOutputStream {
    val size = fileSize(workspaceId, WorkspaceStorageArea.FILES, path.relative)
    require(size <= MAX_READ_FILE_BYTES) {
        "File is too large to read: ${path.absolute} (${size / 1024 / 1024}MB, max ${MAX_READ_FILE_BYTES / 1024 / 1024}MB). Use shell commands like head, tail, or grep to read parts of it."
    }
    return ByteArrayOutputStream(size.toInt()).also { output ->
        exportFile(workspaceId, WorkspaceStorageArea.FILES, path.relative, output)
    }
}

private suspend fun WorkspaceRepository.writeTextInWorkspace(
    workspaceId: String,
    path: AiWorkspacePath,
    text: String,
    overwrite: Boolean,
): WorkspaceFileEntry = writeText(
    id = workspaceId,
    path = path.relative,
    text = text,
    overwrite = overwrite,
).withWorkspaceAbsolutePath()

private fun WorkspaceFileEntry.withWorkspaceAbsolutePath(): WorkspaceFileEntry {
    val relative = path.replace('\\', '/').trimStart('/')
    return copy(path = if (relative.isBlank()) WORKSPACE_ROOT else "$WORKSPACE_ROOT/$relative")
}

internal data class AiWorkspacePath(
    val absolute: String,
    val relative: String,
)

internal fun normalizeAiWorkspacePath(rawPath: String): AiWorkspacePath {
    val path = rawPath.replace('\\', '/').trim()
    require(path.isNotBlank()) { "path is required" }
    require(!path.contains('\u0000')) { "path contains invalid character" }
    require(path == WORKSPACE_ROOT || path.startsWith("$WORKSPACE_ROOT/")) {
        "path must remain inside $WORKSPACE_ROOT. Android internal paths are not file-tool paths. " +
            "Use workspace_list_files to locate the file under /workspace; if Python created it in a temporary directory, " +
            "save it to /workspace before reading. Do not retry the same internal path."
    }
    val relative = normalizeRelativeWorkspacePath(path.removePrefix(WORKSPACE_ROOT).trimStart('/'))
    return AiWorkspacePath(
        absolute = if (relative.isBlank()) WORKSPACE_ROOT else "$WORKSPACE_ROOT/$relative",
        relative = relative,
    )
}

internal fun normalizeAiWorkspaceCwd(rawPath: String?): String {
    val path = rawPath?.replace('\\', '/')?.trim().orEmpty()
    if (path.isBlank()) return ""
    require(!path.contains('\u0000')) { "cwd contains invalid character" }
    return if (path.startsWith('/')) {
        normalizeAiWorkspacePath(path).relative
    } else {
        normalizeRelativeWorkspacePath(path)
    }
}

private fun normalizeRelativeWorkspacePath(path: String): String {
    val segments = path.split('/').filter { it.isNotBlank() && it != "." }
    require(segments.none { it == ".." }) { "path must remain inside $WORKSPACE_ROOT" }
    return segments.joinToString("/")
}

private fun JsonObjectBuilder.putPathProperty() {
    put("path", buildJsonObject {
        put("type", "string")
        put("description", "Absolute path under /workspace, for example /workspace/notes.md.")
    })
}

private fun WorkspaceFileEntry.toJson() = buildJsonObject {
    put("path", path)
    put("name", name)
    put("isDirectory", isDirectory)
    put("sizeBytes", sizeBytes)
    put("updatedAt", updatedAt)
}
