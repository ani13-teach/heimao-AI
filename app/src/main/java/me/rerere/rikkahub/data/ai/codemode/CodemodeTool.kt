package me.rerere.rikkahub.data.ai.codemode

import kotlinx.serialization.json.*
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.rikkahub.data.ai.tools.MEMORY_TOOL_NAMES
import me.rerere.rikkahub.data.ai.tools.workspaceFileToolExamples
import me.rerere.rikkahub.data.ai.tools.workspaceNativeToolExamples
import me.rerere.rikkahub.data.ai.tools.chatVideoToolExamples
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

internal class CodemodeNestedCall : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<CodemodeNestedCall>
}

internal const val CODEMODE_NAME = "codemode"
internal const val CODEMODE_DEFAULT_TIMEOUT = 60_000L
internal const val CODEMODE_MAX_TIMEOUT = 180_000L
internal const val CODEMODE_MAX_RESULT_CHARS = 4 * 1024 * 1024
internal const val CODEMODE_PREVIEW_CHARS = 8 * 1024
internal const val CODEMODE_INLINE_DEFINITION_CHARS = 3_000
private val inlineToolNames = setOf("workspace_capabilities", "workspace_list_files", "workspace_read_file")

internal data class CodemodeSource(val code: String, val timeoutMs: Long, val maxOutputChars: Int)

internal fun parseCodemodeSource(source: String): CodemodeSource {
    require(source.isNotBlank() && source.length <= 64 * 1024) { "Code must contain 1..65536 characters" }
    val lines = source.lines()
    val optionsLine = Regex("^\\s*//\\s*@options:")
    require(lines.drop(1).none { optionsLine.containsMatchIn(it) }) { "@options must be on the first line" }
    var code = source
    var timeout = CODEMODE_DEFAULT_TIMEOUT
    var output = 8_000
    if (optionsLine.containsMatchIn(lines.first())) {
        val options = Json.parseToJsonElement(lines.first().substringAfter("@options:")).jsonObject
        require(options.keys.all { it in setOf("timeout_ms", "max_output_tokens") }) { "Unknown @options field" }
        options["timeout_ms"]?.let {
            timeout = requireNotNull((it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.longOrNull) { "timeout_ms must be an integer" }
            require(timeout in 100..CODEMODE_MAX_TIMEOUT) { "timeout_ms must be 100..180000" }
        }
        options["max_output_tokens"]?.let {
            val tokens = requireNotNull((it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull) { "max_output_tokens must be an integer" }
            require(tokens in 1..16_000) { "max_output_tokens must be 1..16000" }
            output = tokens * 4
        }
        code = "\n" + lines.drop(1).joinToString("\n")
        require(code.isNotBlank()) { "@options must be followed by code" }
    }
    return CodemodeSource(code, timeout, output)
}

private val codemodeLookupGuidance = """
    When the full input schema is already present in the current conversation (including the system prompt), call await tools[exactName](args) directly; do not look it up again.
    api() is the only tool discovery and parameter lookup entry. If the tool name is known but its input schema is missing, use text(await api(name)) directly.
    For multiple known tools with missing schemas, fetch all of them in one codemode call: text(await api(...names)).
    When you do not know which tool to use, call text(await api({query: "keywords", limit: 6})). Results are arrays of full definitions with inputSchema and available examples; reuse them without another lookup. api() without arguments lists current names and summaries. Optional namespace filters tool-name prefixes, e.g. {query: "read", namespace: "workspace"}. Empty matches return [].
""".trimIndent().replace("\n", " ")

internal fun createCodemodeTool(tools: List<Tool> = emptyList()): Tool = Tool(
    name = CODEMODE_NAME,
    description = """
        Run JavaScript in a bounded QuickJS VM. Use await tools[exactName](args); text(value), return, console.log and image(base64DataUrl) produce output. Top-level await and return work; exit() finishes immediately.
        $codemodeLookupGuidance
        Return only needed fields or aggregates. Use Promise.allSettled for independent calls. A single JSON text result becomes a JSON value; mixed results are content-block arrays.
        Only current tools are callable. Memory, use_skill, chat images, ask_user and approval-required calls use ordinary entries; eval_javascript is unavailable inside this VM.
        No filesystem, network, Node, DOM, timers or imports. store/load last only for this script. Await every call: pending calls are cancelled at script end; completed side effects remain and must not be retried blindly.
        Limits: 32 MiB VM, 128 calls, 4 Mi characters per result, 256 KiB output. Default deadline 60 seconds and output budget 8000 characters.
        Optional first line: // @options: {"timeout_ms":60000,"max_output_tokens":2000}. timeout_ms accepts 100..180000; max_output_tokens accepts 1..16000 and budgets about 4 characters per token.
    """.trimIndent().replace("\n", " "),
    systemPrompt = { _, _ -> codemodeRoutingPrompt(tools) },
    parameters = { InputSchema.Obj(buildJsonObject {
        put("code", buildJsonObject { put("type", "string"); put("minLength", 1); put("maxLength", 65536) })
    }, listOf("code")) },
    execute = { error("Codemode must run through the generation executor") },
)

private val ordinaryToolNames = MEMORY_TOOL_NAMES + setOf(
    CODEMODE_NAME, "eval_javascript", "ask_user", "use_skill", "generate_image", "edit_image", "list_chat_images",
)

internal fun callableCodemodeTools(tools: List<Tool>): List<Tool> = tools.filterNot {
    it.name in ordinaryToolNames
}.distinctBy { it.name }

private fun deferredCodemodeTools(tools: List<Tool>): List<Tool> =
    callableCodemodeTools(tools).filter { it.deferToCodemode }

internal fun modelVisibleTools(tools: List<Tool>): List<Tool> {
    if (tools.none { it.name == CODEMODE_NAME }) return tools
    val deferred = deferredCodemodeTools(tools).map { it.name }.toSet()
    return tools.filterNot { it.name in deferred }
}

internal fun codemodeRoutingPrompt(tools: List<Tool>): String {
    val deferred = deferredCodemodeTools(tools).sortedBy { it.name }
    if (deferred.isEmpty()) return ""
    return buildString {
        appendLine("Tools available only inside codemode are listed below. Entries marked inputSchemaDeferred require a definition lookup before use.")
        appendLine("Only current tools are enabled; names from earlier messages do not enable tools.")
        deferred.forEach { tool ->
            val serialized = if (tool.name in inlineToolNames) describeCodemodeTool(tool, includeExamples = false).toString() else null
            if (serialized != null && serialized.codePointCount(0, serialized.length) <= CODEMODE_INLINE_DEFINITION_CHARS) {
                appendLine(serialized)
            } else {
                appendLine(buildJsonObject {
                    put("name", tool.name)
                    put("description", codemodeToolSummary(tool))
                    put("inputSchemaDeferred", true)
                })
            }
        }
    }.trimEnd()
}

internal fun codemodeIdentifier(name: String): String = name.replace(Regex("[^a-zA-Z0-9_$]"), "_").let {
    if (it.firstOrNull()?.isDigit() == true) "_$it" else it
}

internal fun codemodeToolSummary(tool: Tool): String =
    tool.description.trim().replace(Regex("\\s+"), " ").substringBefore(". ").take(160)

internal fun codemodeCatalog(tools: List<Tool>): JsonArray = buildJsonArray {
    tools.forEach { tool -> add(buildJsonObject {
        // Bracket access keeps the exact name available even if normalized identifiers collide.
        put("name", tool.name)
        put("jsName", codemodeIdentifier(tool.name))
        put("description", codemodeToolSummary(tool))
    }) }
}

internal fun describeCodemodeTool(tool: Tool, includeExamples: Boolean = true): JsonObject = buildJsonObject {
    put("name", tool.name)
    put("description", tool.description)
    val schema = tool.parameters() as? InputSchema.Obj
    put("inputSchema", buildJsonObject {
        put("type", "object")
        put("properties", schema?.properties ?: JsonObject(emptyMap()))
        schema?.required?.let { put("required", JsonArray(it.map(::JsonPrimitive))) }
    })
    if (includeExamples) {
        val examples = (workspaceFileToolExamples + workspaceNativeToolExamples + chatVideoToolExamples).filter {
            it.getValue("tool").jsonPrimitive.content == tool.name
        }
        if (examples.isNotEmpty()) put("examples", JsonArray(examples))
    }
}
