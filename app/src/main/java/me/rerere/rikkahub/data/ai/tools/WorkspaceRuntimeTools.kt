package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.*
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceManager

internal fun workspaceCapabilities(): JsonObject = buildJsonObject {
    put("runtime", "portable_command_runner")
    put("workspaceRoot", "/workspace")
    put("temporaryRoot", "/workspace/.tmp")
    put("temporaryPolicy", "Python scratch files live outside /workspace and are removed after execution. Only non-empty failure or truncated stream copies are retained under temporaryRoot for file-tool access.")
    put("shell", buildJsonObject {
        put("commands", buildJsonArray {
            listOf("true", "false", "pwd", "cd", "echo", "printf", "cat", "ls", "mkdir", "touch", "rm",
                "cp", "mv", "head", "tail", "wc", "grep", "sort", "uniq", "cut", "tee", "find", "python", "python3")
                .forEach { add(JsonPrimitive(it)) }
        })
        put("pipelines", true)
        put("commandSeparators", buildJsonArray { add(JsonPrimitive("&&")); add(JsonPrimitive(";")) })
        put("redirection", buildJsonArray { listOf("<", ">", ">>").forEach { add(JsonPrimitive(it)) } })
        put("loops", false)
        put("heredoc", false)
        put("globExpansion", false)
        put("commandSubstitution", false)
        put("stderrRedirection", false)
        put("packageInstallation", true)
        put("systemPackageInstallation", false)
        put("maxCommandChars", MAX_WORKSPACE_SHELL_COMMAND_CHARS)
    })
    put("python", buildJsonObject {
        put("tool", "workspace_python")
        put("multilineCode", true)
        put("scriptPath", true)
        put("executionModel", "embedded")
        put("sysExecutableSubprocessSupported", false)
        put("scriptExecutionPolicy", "Run an existing script by passing its /workspace .py path directly to workspace_python. Starting Python through subprocess with sys.executable is unsupported in this Android embedded runtime.")
        put("maxCodeBytes", 1024 * 1024)
        put("maxTimeoutSeconds", WorkspaceManager.MAX_COMMAND_TIMEOUT_MS / 1000)
        put("maxSavedStreamBytes", 8 * 1024 * 1024)
        put("isSecuritySandbox", false)
        put("thirdPartyPackagesPreinstalled", false)
        put("packagesSharedAcrossWorkspaces", true)
        put("packagesPersistAcrossAppUpdates", true)
        put("packageCommands", buildJsonArray {
            add(JsonPrimitive("python3 -m pip list"))
            add(JsonPrimitive("python3 -m pip install PACKAGE[==VERSION]"))
            add(JsonPrimitive("python3 -m pip install --force-reinstall PACKAGE"))
        })
        put("packagePolicy", "Online installation of compatible wheels only; no source compilation. Packages are shared across all workspaces and retained across app updates and temporary cleanup. Incompatible environments are retained and reported by pip list. Reuse installed packages; upgrade or repair only when needed.")
    })
    put("files", buildJsonObject {
        put("listTool", "workspace_list_files")
        put("readTool", "workspace_read_file")
        put("videoReadTool", "read_video")
        put("videoPolicy", "Local MP4 overview and presentation-timestamp frames through codemode; no skill, Python or audio analysis. Visual operations require image input. Workspace input limit 512 MiB; frame dimensions up to 4K.")
        put("csvPreviewTool", "workspace_preview_csv")
        put("jsonPreviewTool", "workspace_preview_json")
        put("moveTool", "workspace_move_files")
        put("csvTool", "workspace_csv")
        put("jsonTool", "workspace_json")
        put("textTool", "workspace_text")
        put("searchTool", "workspace_search")
        put("search", buildJsonObject {
            put("recursive", true); put("regex", false); put("ignoreCase", false)
            put("excludedDirectories", buildJsonArray {})
            put("defaultLimit", 50); put("maxResults", SEARCH_MAX_RESULTS); put("defaultContextLines", 2)
            put("defaultMaxFileBytes", 8 * 1024 * 1024); put("maxFileBytes", SEARCH_MAX_FILE_BYTES)
            put("policy", "Read-only UTF-8 search. Optional excludeDirs and extensions; no exclusions by default. Binary/invalid UTF-8 files, symbolic links and oversized files are skipped with reasons. Inspect truncated, scanComplete, countsComplete, coverageComplete and skippedCounts.")
        })
        put("nativeOperations", true)
        put("maxTransformRecords", NATIVE_MAX_RECORDS)
        put("maxOutputBytes", NATIVE_MAX_OUTPUT_BYTES)
        put("outputPolicy", "Native transformations save to a new outputPath; existing files are rejected. Without outputPath only bounded samples and exact counts are returned.")
        put("readOffsetUnit", "UTF-16 characters, zero-based")
        put("maxReadPageChars", WORKSPACE_READ_PAGE_MAX_CHARS)
        put("maxListPageEntries", WORKSPACE_LIST_PAGE_MAX_ENTRIES)
        put("pageLimitPolicy", "Positive integer read/list limits above the page maximum are capped. Follow nextOffset while hasMore is true.")
        put("argumentAliases", buildJsonObject {
            put("workspace_write_file", buildJsonObject { put("content", "text") })
            put("workspace_edit_file", buildJsonObject {
                put("oldText", "old_text"); put("newText", "new_text"); put("replaceAll", "replace_all")
            })
        })
        put("recommendedReadPageChars", 1000)
        put("readOutputPolicy", "Inside codemode, start with limit=1000 and return one page with offset, nextOffset and hasMore. Output includes JSON escaping and metadata. If codemode truncates output, retry the same offset with a smaller limit or a larger max_output_tokens budget before advancing.")
        put("savedOutputPaths", "Returned stdoutPath/stderrPath are readable with workspace_read_file. outputComplete reports whether all output was saved.")
    })
}

internal fun WorkspaceCommandResult.toWorkspaceJson(): JsonObject = buildJsonObject {
    put("exitCode", exitCode)
    put("stdout", stdout)
    put("stderr", stderr)
    put("timedOut", timedOut)
    put("terminationPending", terminationPending)
    put("truncated", truncated)
    put("outputComplete", outputComplete && !timedOut && !terminationPending &&
        (!truncated || ((stdoutPath != null || stderrPath != null) &&
            (stdout.isEmpty() || stdoutPath != null) && (stderr.isEmpty() || stderrPath != null))))
    stdoutPath?.let { put("stdoutPath", it) }
    stderrPath?.let { put("stderrPath", it) }
    exceptionType?.let { put("exceptionType", it) }
    exceptionLine?.let { put("exceptionLine", it) }
    put("generatedFiles", buildJsonArray { generatedFiles.forEach { add(JsonPrimitive(it)) } })
    put("createdFiles", buildJsonArray { createdFiles.forEach { add(JsonPrimitive(it)) } })
    put("modifiedFiles", buildJsonArray { modifiedFiles.forEach { add(JsonPrimitive(it)) } })
    put("deletedFiles", buildJsonArray { deletedFiles.forEach { add(JsonPrimitive(it)) } })
    put("movedFiles", buildJsonArray { movedFiles.forEach { move ->
        add(buildJsonObject { put("source", move.source); put("target", move.target) })
    } })
    put("fileListTruncated", fileListTruncated)
}

internal fun createWorkspaceRuntimeTools(
    workspaceId: String,
    repository: WorkspaceRepository,
    assistantId: String,
    conversationId: String,
    defaultCwd: String,
    gate: AssistantWorkspaceAccessGate,
): List<Tool> {
    fun tool(
        name: String, description: String, properties: JsonObject = buildJsonObject {},
        required: List<String> = emptyList(), readOnly: Boolean = false,
        execute: suspend (JsonObject) -> JsonObject,
    ) = Tool(
        name = name,
        description = description,
        supportsParallelCalls = readOnly,
        parameters = { InputSchema.Obj(properties = properties, required = required) },
        needsApproval = { WORKSPACE_TOOL_REQUIRES_APPROVAL },
        deferToCodemode = !WORKSPACE_TOOL_REQUIRES_APPROVAL,
        execute = { input ->
            val action: suspend () -> List<UIMessagePart> = {
                val params = input.jsonObject
                val result = execute(params)
                listOf(UIMessagePart.Text(result.toString(), metadata = buildJsonObject { put("workspace_id", workspaceId) }))
            }
            if (readOnly) gate.withWorkspaceReadAccess(assistantId, conversationId, workspaceId) { action() }
            else gate.withWorkspaceAccess(assistantId, conversationId, workspaceId) { action() }
        },
    )
    return listOf(
        tool("workspace_capabilities", "Return the actual portable workspace capabilities, supported commands, limits and file paths.", readOnly = true) {
            workspaceCapabilities()
        },
        tool("workspace_list_files", "List a directory's direct children without shell commands. Returns absolute paths, names, sizes, modification times and directory flags. At most 100 entries per page; larger limits are capped. Use nextOffset while hasMore is true.",
            workspaceListFileParameters(), readOnly = true) { params ->
            val path = normalizeAiWorkspacePath(params["path"]?.jsonPrimitive?.content ?: "/workspace")
            val offset = params.integer("offset", 0, 0..Int.MAX_VALUE)
            val limit = params.integer("limit", WORKSPACE_LIST_PAGE_MAX_ENTRIES, 1..WORKSPACE_LIST_PAGE_MAX_ENTRIES)
            val page = repository.listFilePage(workspaceId, path.relative, offset, limit)
            buildJsonObject {
                put("path", path.absolute)
                put("totalEntries", page.totalEntries)
                put("entries", buildJsonArray { page.entries.forEach { entry ->
                    add(buildJsonObject {
                        put("name", entry.name)
                        put("path", "/workspace/${entry.path}")
                        put("sizeBytes", entry.sizeBytes)
                        put("modifiedAt", entry.updatedAt)
                        put("isDirectory", entry.isDirectory)
                    })
                } })
                val next = offset.toLong() + page.entries.size
                put("hasMore", next < page.totalEntries)
                if (next < page.totalEntries) put("nextOffset", next)
            }
        },
        tool("workspace_python", "Run inline Python code or an existing .py script, supplying exactly one of code or path. For an existing script, pass path directly. This Android runtime embeds Python; launching Python through subprocess with sys.executable is unsupported. Returns stdout, stderr, exception details and created/modified/moved/deleted files. Small successful output is inline; non-empty failure or truncated streams are saved under /workspace/.tmp. Scratch files are automatically removed. cwd stays under /workspace. Python shares the app UID. Check exitCode, timedOut, outputComplete and fileListTruncated.",
            buildJsonObject {
                put("code", field("string", "Multiline Python source, at most 1 MiB in UTF-8. Mutually exclusive with path."))
                put("path", field("string", "Absolute existing .py script under /workspace; pass directly to run it without spawning Python. Mutually exclusive with code."))
                put("cwd", field("string", "Working directory under /workspace; defaults to the conversation directory."))
                put("timeout", field("integer", "Timeout in seconds; defaults to 30."))
            }) { params ->
            val invocation = workspacePythonInvocation(params)
            invocation.path?.let { path ->
                require(repository.fileSize(workspaceId, me.rerere.workspace.WorkspaceStorageArea.FILES, path.relative) <= 1024 * 1024) {
                    "Python script exceeds 1 MiB"
                }
            }
            val cwd = normalizeAiWorkspaceCwd(params["cwd"]?.jsonPrimitive?.contentOrNull ?: defaultCwd)
            val timeout = params.integer("timeout", 30, 1..(WorkspaceManager.MAX_COMMAND_TIMEOUT_MS / 1000).toInt())
            repository.executeAiPackageCommand(workspaceId, invocation.command, cwd, timeout * 1000L, invocation.stdin).toWorkspaceJson()
        },
        tool("workspace_move_files", "Rename or organize up to 100 files or directories using exact source/target paths under /workspace, without Python. Parent directories are created. Existing targets are never overwritten. All paths are validated before moving; each move then reports success or failure independently, so inspect failedMoves before retrying. Pure moves are not generated artifacts.",
            buildJsonObject {
                put("moves", buildJsonObject {
                    put("type", "array"); put("minItems", 1); put("maxItems", 100)
                    put("items", buildJsonObject {
                        put("type", "object")
                        put("properties", buildJsonObject {
                            put("source", field("string", "Absolute existing source path under /workspace."))
                            put("target", field("string", "Absolute new target path under /workspace."))
                        })
                        put("required", buildJsonArray { add("source"); add("target") })
                    })
                })
            }, listOf("moves")) { params ->
            executeWorkspaceFileMoves(params) { source, target ->
                repository.moveFile(workspaceId, source.relative, target.relative, overwrite = false)
            }
        },
    ) + createWorkspaceNativeTools(workspaceId, assistantId, conversationId, gate,
        executeSearch = { path, options -> repository.searchNativeFiles(workspaceId, path, options) },
    ) { path, output, operation ->
        repository.executeNativeFileOperation(workspaceId, path, output, operation)
    }
}

internal data class WorkspacePythonInvocation(val command: String, val stdin: ByteArray?, val path: AiWorkspacePath? = null)

internal fun workspacePythonInvocation(params: JsonObject): WorkspacePythonInvocation {
    val code = params["code"]?.jsonPrimitive?.contentOrNull
    val rawPath = params["path"]?.jsonPrimitive?.contentOrNull
    require((code != null) xor (rawPath != null)) { "Supply exactly one of code or path" }
    if (code != null) {
        require(code.isNotBlank() && code.toByteArray().size <= 1024 * 1024) { "code must be non-empty and at most 1 MiB" }
        return WorkspacePythonInvocation("python3 -", code.toByteArray())
    }
    val path = normalizeAiWorkspacePath(requireNotNull(rawPath))
    require(path.absolute.endsWith(".py", ignoreCase = true)) { "path must name a .py script" }
    val quoted = "'" + path.absolute.replace("'", "'\\''") + "'"
    return WorkspacePythonInvocation("python3 $quoted", null, path)
}

internal fun workspaceFileMoves(params: JsonObject): List<Pair<AiWorkspacePath, AiWorkspacePath>> {
    val entries = requireNotNull(params["moves"] as? JsonArray) { "moves must be an array" }
    require(entries.size in 1..100) { "moves must contain 1..100 entries" }
    val moves = entries.map { entry ->
        val value = entry.jsonObject
        val source = normalizeAiWorkspacePath(requireNotNull(value["source"]?.jsonPrimitive?.contentOrNull))
        val target = normalizeAiWorkspacePath(requireNotNull(value["target"]?.jsonPrimitive?.contentOrNull))
        require(source.relative.isNotBlank() && target.relative.isNotBlank() && source != target) { "Cannot move workspace root or a path onto itself" }
        source to target
    }
    require(moves.map { it.first }.distinct().size == moves.size && moves.map { it.second }.distinct().size == moves.size) {
        "Duplicate source or target paths"
    }
    return moves
}

internal suspend fun executeWorkspaceFileMoves(
    params: JsonObject,
    move: suspend (AiWorkspacePath, AiWorkspacePath) -> Unit,
): JsonObject {
    val moves = workspaceFileMoves(params)
    val failures = mutableListOf<JsonObject>()
    val moved = buildJsonArray {
        moves.forEach { (source, target) ->
            try {
                move(source, target)
                add(buildJsonObject { put("source", source.absolute); put("target", target.absolute) })
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (error: Exception) {
                failures.add(buildJsonObject {
                    put("source", source.absolute); put("target", target.absolute)
                    put("error", error.message ?: "Move failed")
                })
            }
        }
    }
    return buildJsonObject { put("movedFiles", moved); put("failedMoves", JsonArray(failures)) }
}

internal fun workspaceListFileParameters(): JsonObject = buildJsonObject {
    put("path", field("string", "Absolute directory under /workspace. Defaults to /workspace."))
    put("offset", buildJsonObject {
        put("type", "integer"); put("minimum", 0)
        put("description", "Zero-based entry offset. Defaults to 0.")
    })
    put("limit", buildJsonObject {
        put("type", "integer"); put("minimum", 1); put("maximum", WORKSPACE_LIST_PAGE_MAX_ENTRIES)
        put("description", "Entries per page, 1..100. Defaults to 100. Larger limits are capped; follow nextOffset while hasMore is true.")
    })
}

private fun field(type: String, description: String) = buildJsonObject {
    put("type", type)
    put("description", description)
}

private fun JsonObject.integer(name: String, default: Int, range: IntRange): Int {
    val value = this[name]?.let { requireNotNull(it.jsonPrimitive.intOrNull) { "$name must be an integer" } } ?: default
    require(value in range) { "$name must be in ${range.first}..${range.last}" }
    return value
}
