package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.workspace.*

internal fun createWorkspaceSearchTool(
    workspaceId: String,
    assistantId: String,
    conversationId: String,
    gate: AssistantWorkspaceAccessGate,
    search: suspend (String, NativeSearchOptions) -> JsonObject,
): Tool = Tool(
    name = "workspace_search",
    description = "Search current UTF-8 text files across a directory or in one file, natively and read-only. Defaults: recursive, literal, case-sensitive, ALL directories and extensions, 50 matching lines, 2 context lines before/after. No directories are excluded by default. Use excludeDirs to skip directory names at any depth and extensions to select suffixes. Set regex=true for RE2 regular expressions, evaluated per line; lookaround and backreferences are unsupported and rejected. Returns matches with absolute paths, 1-based line/UTF-16 column and zero-based contextBlock indexes into contextBlocks. contextBlocks merge overlapping/adjacent context ranges per file; each source line appears once in those blocks, with a bounded excerpt and truncation/startColumn fields. One result per matching line. Binary/invalid UTF-8 files, symbolic links and files over maxFileBytes (default 8 MiB, max 10 MiB) are skipped with reasons. Limits: 100 results, 500 characters per excerpt, 24000 serialized match/context characters, 64 MiB read, 10000 entries, 10 seconds, bounded regex work. Counts are exact only when countsComplete=true; coverageComplete also requires no unsupported/unreadable files. scannedFiles counts UTF-8 files whose content search began, examinedFilesCount also includes skipped candidate files, skippedFilesCount counts skipped files/links, and skippedDirectoriesCount counts pruned directories (their contents are not counted). Inspect truncated, scanComplete, skippedFilesCount and skippedCounts before asserting absence. Read full source with workspace_read_file.",
    supportsParallelCalls = true,
    parameters = { InputSchema.Obj(
        properties = buildJsonObject {
            fun field(type: String, description: String) = buildJsonObject { put("type", type); put("description", description) }
            fun strings(description: String) = buildJsonObject {
                put("type", "array"); put("description", description); put("maxItems", 30)
                put("items", field("string", "Value."))
            }
            put("path", field("string", "Absolute file or directory under /workspace; use /workspace to search the whole workspace."))
            put("query", field("string", "Non-empty single-line literal or regex, up to 1000 characters."))
            put("regex", field("boolean", "Interpret query as an RE2 regular expression; default false. Lookaround and backreferences are rejected."))
            put("ignoreCase", field("boolean", "Unicode case-insensitive matching; default false."))
            put("recursive", field("boolean", "Search subdirectories; default true."))
            put("excludeDirs", strings("Optional exact, case-sensitive DIRECTORY NAMES to skip at any depth, e.g. [.git, .tmp, memory_backup]. All subdirectories with that name are excluded. These are not relative paths; path separators are rejected. Default empty."))
            put("extensions", strings("Optional file suffixes such as [.md, .csv, .json], case-insensitive. Default empty (all extensions)."))
            put("limit", field("integer", "Maximum returned matching lines, 1..100; default 50."))
            put("contextLines", field("integer", "Context lines before and after each match, 0..5; default 2."))
            put("maxFileBytes", field("integer", "Skip larger files; 1..10485760 bytes, default 8388608."))
        }, required = listOf("path", "query"),
    ) },
    needsApproval = { WORKSPACE_TOOL_REQUIRES_APPROVAL },
    deferToCodemode = !WORKSPACE_TOOL_REQUIRES_APPROVAL,
    execute = { input ->
        gate.withWorkspaceReadAccess(assistantId, conversationId, workspaceId) {
            val params = input.jsonObject
            val path = normalizeAiWorkspacePath(params.nativeString("path"))
            fun strings(name: String): List<String> {
                val value = params[name] ?: return emptyList()
                require(value is JsonArray && value.size <= 30) { "$name must contain up to 30 strings" }
                return value.map { item ->
                    require(item is JsonPrimitive && item.isString) { "$name must contain strings" }
                    item.content
                }
            }
            val options = NativeSearchOptions(
                query = params.nativeString("query"), regex = params.nativeBoolean("regex"),
                ignoreCase = params.nativeBoolean("ignoreCase"), recursive = params.nativeBoolean("recursive", true),
                excludeDirs = strings("excludeDirs"), extensions = strings("extensions"),
                limit = params.nativeInt("limit", 50, 1..100), contextLines = params.nativeInt("contextLines", 2, 0..5),
                maxFileBytes = params.nativeInt("maxFileBytes", 8 * 1024 * 1024, 1..SEARCH_MAX_FILE_BYTES),
            )
            val result = try {
                search(path.relative, options)
            } catch (error: com.google.re2j.PatternSyntaxException) {
                throw IllegalArgumentException(searchRegexHint(error), error)
            }
            listOf(UIMessagePart.Text(result.toString(), metadata = buildJsonObject { put("workspace_id", workspaceId) }))
        }
    },
)

internal fun searchRegexHint(error: com.google.re2j.PatternSyntaxException): String = buildString {
    append("RE2 正则表达式无效：").append(error.message)
    if (error.pattern == "**") append("。匹配 Markdown 加粗标记时，请将 ** 写成 \\*\\*")
    append("。仅搜索普通文本可设置 regex=false；需要分组或多选时请保留 regex=true 并修正表达式。")
}
