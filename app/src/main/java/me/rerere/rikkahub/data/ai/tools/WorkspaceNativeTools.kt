package me.rerere.rikkahub.data.ai.tools

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.workspace.*

internal fun createWorkspaceNativeTools(
    workspaceId: String,
    assistantId: String,
    conversationId: String,
    gate: AssistantWorkspaceAccessGate,
    executeSearch: suspend (String, NativeSearchOptions) -> JsonObject,
    executeFile: suspend (String, String?, (java.io.Reader) -> NativeFileResult) -> JsonObject,
): List<Tool> {
    fun tool(name: String, description: String, properties: JsonObject, required: List<String>,
             readOnly: Boolean = false, run: (java.io.Reader, String, JsonObject) -> NativeFileResult): Tool = Tool(
        name = name,
        description = description,
        supportsParallelCalls = readOnly,
        parameters = { InputSchema.Obj(properties = properties, required = required) },
        needsApproval = { WORKSPACE_TOOL_REQUIRES_APPROVAL },
        deferToCodemode = !WORKSPACE_TOOL_REQUIRES_APPROVAL,
        execute = { input ->
            val action: suspend () -> List<UIMessagePart> = {
                val params = input.jsonObject
                val (path, output) = nativeToolPaths(name, params)
                val result = executeFile(path.relative, output?.relative) { reader ->
                    run(reader, path.absolute, params)
                }
                listOf(UIMessagePart.Text(result.toString(), metadata = buildJsonObject {
                    put("workspace_id", workspaceId)
                    output?.let { put("workspace_path", it.relative) }
                }))
            }
            if (readOnly) gate.withWorkspaceReadAccess(assistantId, conversationId, workspaceId) { action() }
            else gate.withWorkspaceAccess(assistantId, conversationId, workspaceId) { action() }
        },
    )
    return listOf(
        createWorkspaceSearchTool(workspaceId, assistantId, conversationId, gate, executeSearch),
        tool("workspace_preview_csv",
            "Preview UTF-8/BOM CSV directly without Python. Handles quoted separators and multiline records. Returns header, exact data record count and samples; the first record is the header and blank records count. At most 1000 columns and 1 MiB characters per record.",
            buildJsonObject {
                put("path", nativeField("string", "Absolute CSV file under /workspace."))
                put("rows", nativeField("integer", "Sample records, 0..20; default 5. Samples are limited to 6000 characters."))
                put("delimiter", nativeField("string", "Single separator character; default comma."))
            }, listOf("path"), readOnly = true, run = ::previewNativeCsv),
        tool("workspace_preview_json",
            "Preview UTF-8/BOM JSON/JSONL directly without Python. Returns type, exact record count, keys, samples and field presence/type counts over the first 1000 records (100 fields). An object/scalar counts as one record; arrays use their elements; JSONL ignores blank lines. Missing fields and explicit null differ. JSON files/JSONL lines are limited to 32 MiB, 64 nesting levels and 250000 tokens. Check summaryComplete and truncation flags.",
            buildJsonObject {
                put("path", nativeField("string", "Absolute .json or .jsonl file under /workspace."))
                put("rows", nativeField("integer", "Sample records, 0..20; default 5. Samples are limited to 6000 characters."))
            }, listOf("path"), readOnly = true, run = ::previewNativeJson),
        tool("workspace_csv",
            "Filter, select columns, sort or summarize UTF-8/BOM CSV directly without Python. Use query for filtering/selection/sorting; summarize for count/sum/mean/min/max, optionally by group. Filters are ANDed. Headers must be unique/non-empty and all data records must match header width. Numeric aggregates skip blank cells, report numericCount/missingCount and reject invalid numbers. Empty sum is 0; empty mean/min/max is blank. Up to 100000 records, 10000 groups; bounded memory and 2 MiB output. Returns counts and up to 20 sample rows. Set outputPath to save the COMPLETE comma-separated CSV as a new file; existing files are rejected. Originals stay unchanged. Use Python for larger inputs, joins, Excel and charts.",
            buildJsonObject {
                put("path", nativeField("string", "Absolute source CSV under /workspace."))
                put("outputPath", nativeField("string", "Optional absolute NEW .csv file. Required when delivering all result rows."))
                put("action", nativeEnum("query or summarize; default query.", "query", "summarize"))
                put("delimiter", nativeField("string", "Input separator; default comma. Output always uses comma."))
                put("filters", nativeFiltersSchema())
                put("columns", nativeStringArray("Columns to select, in order; default all. query only."))
                put("sortBy", nativeField("string", "Column to sort by; query only."))
                put("numericSort", nativeField("boolean", "Sort using decimal values instead of text; default false. Blank/non-numeric values cause an error."))
                put("descending", nativeField("boolean", "Descending sort; default false."))
                put("groupBy", nativeStringArray("Group columns; omit for an overall summary. summarize only; up to 10."))
                put("aggregate", nativeEnum("Summary operation; default count.", "count", "sum", "mean", "min", "max"))
                put("valueColumn", nativeField("string", "Numeric column for sum/mean/min/max."))
            }, listOf("path"), run = { reader, _, params -> processNativeCsv(reader, params) }),
        tool("workspace_json",
            "Filter object records, select top-level fields and convert between JSON array and JSONL without Python. Accepts a JSON object/array of objects or JSONL object records. Filters are ANDed; equality preserves JSON types and null differs from a missing field. Selection preserves absent fields. Up to 100000 records, 32 MiB and 250000 tokens per JSON file/JSONL line, 64 nesting levels and 2 MiB output. Returns exact counts and up to 20 samples. Set outputPath to save ALL results as a new file; existing files are rejected. Use Python for joins, nested transformations or larger files.",
            buildJsonObject {
                put("path", nativeField("string", "Absolute source .json or .jsonl under /workspace."))
                put("outputPath", nativeField("string", "Optional absolute NEW output file. Extension must match format."))
                put("columns", nativeStringArray("Top-level fields to keep, in order; default all. Dots are literal field-name characters."))
                put("filters", nativeFiltersSchema())
                put("format", nativeEnum("Output format; default json (an array).", "json", "jsonl"))
            }, listOf("path"), run = ::processNativeJson),
        tool("workspace_text",
            "Search literal text, replace literal occurrences or remove duplicate exact lines in a UTF-8 file without Python. Search returns exact counts and bounded excerpts with 1-based line/UTF-16 column numbers. replace replaces all non-overlapping occurrences. deduplicate keeps the first occurrence and original newline style/trailing newline. Search is read-only; replace/deduplicate REQUIRE outputPath naming a NEW file. Existing files and originals are preserved. Input limit 8 MiB; output 2 MiB; deduplicate limit 100000 lines. Use workspace_edit_file for editing an original file.",
            buildJsonObject {
                put("path", nativeField("string", "Absolute source text file under /workspace."))
                put("action", nativeEnum("Operation to perform.", "search", "replace", "deduplicate"))
                put("query", nativeField("string", "Literal non-empty search/replacement text. Search query must be one line."))
                put("replacement", nativeField("string", "Replacement text for replace; may be empty."))
                put("ignoreCase", nativeField("boolean", "Ignore case for search/replace; default false. deduplicate uses exact lines."))
                put("limit", nativeField("integer", "Search excerpts, 0..100; default 20, at most 6000 characters in total."))
                put("outputPath", nativeField("string", "Absolute NEW output file; required for replace/deduplicate, omitted for search."))
            }, listOf("path", "action"), run = ::processNativeText),
    )
}

internal val workspaceNativeToolExamples: List<JsonObject> = listOf(
    """{"tool":"workspace_search","arguments":{"path":"/workspace","query":"故障","contextLines":2}}""",
    """{"tool":"workspace_search","arguments":{"path":"/workspace","query":"error|warning","regex":true,"ignoreCase":true,"extensions":[".md",".txt"],"excludeDirs":[".git",".tmp"],"limit":50}}""",
    """{"tool":"workspace_preview_csv","arguments":{"path":"/workspace/data.csv","rows":5}}""",
    """{"tool":"workspace_csv","arguments":{"path":"/workspace/data.csv","action":"query","columns":["设备","金额"],"filters":[{"column":"金额","operator":"gte","value":10}],"sortBy":"金额","numericSort":true,"outputPath":"/workspace/filtered.csv"}}""",
    """{"tool":"workspace_csv","arguments":{"path":"/workspace/data.csv","action":"summarize","groupBy":["设备"],"aggregate":"sum","valueColumn":"金额","outputPath":"/workspace/summary.csv"}}""",
    """{"tool":"workspace_preview_json","arguments":{"path":"/workspace/data.jsonl","rows":5}}""",
    """{"tool":"workspace_json","arguments":{"path":"/workspace/data.jsonl","columns":["id","status"],"filters":[{"column":"status","value":"ok"}],"format":"json","outputPath":"/workspace/selected.json"}}""",
    """{"tool":"workspace_text","arguments":{"path":"/workspace/notes.txt","action":"search","query":"故障","limit":20}}""",
    """{"tool":"workspace_text","arguments":{"path":"/workspace/notes.txt","action":"deduplicate","outputPath":"/workspace/unique.txt"}}""",
    """{"tool":"workspace_text","arguments":{"path":"/workspace/notes.txt","action":"replace","query":"故障","replacement":"已修复","outputPath":"/workspace/replaced.txt"}}""",
).map { Json.parseToJsonElement(it).jsonObject }

internal fun nativeToolPaths(name: String, params: JsonObject): Pair<AiWorkspacePath, AiWorkspacePath?> {
    val path = normalizeAiWorkspacePath(params.nativeString("path"))
    require(path.relative.isNotEmpty()) { "path must name a file" }
    val output = params["outputPath"]?.let { normalizeAiWorkspacePath(params.nativeString("outputPath")) }
    require(output == null || (output.relative.isNotEmpty() && output != path)) { "outputPath must name a different new file" }
    if (name in setOf("workspace_preview_json", "workspace_json")) {
        require(path.absolute.substringAfterLast('.').lowercase() in setOf("json", "jsonl")) { "path must end with .json or .jsonl" }
    }
    if (name.startsWith("workspace_preview_")) require(output == null) { "Preview does not write files" }
    if (name == "workspace_text") {
        val action = params.nativeString("action")
        require(action in setOf("search", "replace", "deduplicate")) { "Unsupported text action" }
        require((action == "search") == (output == null)) { "Search omits outputPath; replace/deduplicate require outputPath" }
    }
    if (output != null && name == "workspace_csv") require(output.absolute.endsWith(".csv", true)) { "outputPath must end with .csv" }
    if (output != null && name == "workspace_json") require(output.absolute.endsWith(".${params.nativeString("format", "json")}", true)) {
        "outputPath extension must match format"
    }
    return path to output
}

private fun nativeField(type: String, description: String): JsonObject = buildJsonObject {
    put("type", type); put("description", description)
}

private fun nativeEnum(description: String, vararg values: String): JsonObject = buildJsonObject {
    put("type", "string"); put("description", description); put("enum", JsonArray(values.map(::JsonPrimitive)))
}

private fun nativeStringArray(description: String): JsonObject = buildJsonObject {
    put("type", "array"); put("description", description); put("items", nativeField("string", "Column name."))
    put("minItems", 1); put("maxItems", 100)
}

private fun nativeFiltersSchema(): JsonObject = buildJsonObject {
    put("type", "array"); put("description", "Up to 10 conditions, ANDed. CSV eq/ne/contains use literal text; gt/gte/lt/lte compare decimal values. JSON eq/ne preserve scalar types; missing never matches eq/ne. exists includes explicit null.")
    put("minItems", 1); put("maxItems", 10)
    put("items", buildJsonObject {
        put("type", "object")
        put("properties", buildJsonObject {
            put("column", nativeField("string", "Exact top-level field or CSV column name."))
            put("operator", nativeEnum("Comparison; default eq.", "eq", "ne", "contains", "gt", "gte", "lt", "lte", "exists", "missing"))
            put("value", buildJsonObject {
                put("description", "Scalar comparison value; required except for exists/missing. Use strings for CSV text equality.")
                put("anyOf", buildJsonArray {
                    listOf("string", "number", "boolean", "null").forEach { type -> add(buildJsonObject { put("type", type) }) }
                })
            })
        })
        put("required", buildJsonArray { add(JsonPrimitive("column")) })
    })
}
