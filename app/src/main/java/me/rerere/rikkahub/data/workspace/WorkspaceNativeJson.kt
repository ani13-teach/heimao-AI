package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.*
import java.io.BufferedReader
import java.io.Reader

private val jsonNumber = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

private fun parseNativeJson(source: String): JsonElement {
    var depth = 0
    var quoted = false
    var escaped = false
    var primitive = false
    var tokens = 0
    source.forEachIndexed { index, c ->
        if (index % 4096 == 0) nativeCheck()
        if (quoted) {
            if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
        } else when (c) {
            '"' -> { quoted = true; primitive = false; tokens++ }
            '[', '{' -> { require(++depth <= 64) { "JSON exceeds 64 nesting levels; use workspace_python" }; primitive = false; tokens++ }
            ']', '}' -> { depth--; primitive = false }
            ',', ':' -> primitive = false
            else -> if (c.isWhitespace()) primitive = false else if (!primitive) { tokens++; primitive = true }
        }
        require(tokens <= 250000) { "JSON exceeds 250000 tokens; use workspace_python" }
    }
    val value = Json.parseToJsonElement(source)
    fun validate(element: JsonElement) {
        nativeCheck()
        when (element) {
            is JsonObject -> element.values.forEach(::validate)
            is JsonArray -> element.forEach(::validate)
            is JsonPrimitive -> require(element.isString || element == JsonNull || element.content in setOf("true", "false") ||
                jsonNumber.matches(element.content)) { "Invalid JSON value" }
        }
    }
    validate(value)
    return value
}

internal fun nativeJsonKind(value: JsonElement): String = when (value) {
    JsonNull -> "null"
    is JsonObject -> "object"
    is JsonArray -> "array"
    is JsonPrimitive -> when {
        value.isString -> "string"
        value.booleanOrNull != null -> "boolean"
        value.content.any { it in ".eE" } -> "number"
        else -> "integer"
    }
}

private fun readJsonLine(reader: BufferedReader): String? {
    val line = StringBuilder()
    while (true) {
        val c = reader.read()
        if (c < 0) { if (line.isEmpty()) return null else break }
        if (c == '\n'.code) break
        if (line.length % 4096 == 0) nativeCheck()
        require(line.length < NATIVE_JSON_BYTES) { "JSONL line exceeds 32 MiB; use workspace_python" }
        line.append(c.toChar())
    }
    return line.toString().also {
        require(it.toByteArray(Charsets.UTF_8).size <= NATIVE_JSON_BYTES) { "JSONL line exceeds 32 MiB; use workspace_python" }
    }
}

private fun forNativeJsonRecords(reader: Reader, path: String, start: (String, List<String>, Boolean) -> Unit,
                                 record: (JsonElement) -> Unit) {
    if (path.endsWith(".jsonl", ignoreCase = true)) {
        start("jsonl", emptyList(), false)
        val buffered = reader.buffered()
        var lineNumber = 0L
        while (true) {
            nativeCheck()
            val source = readJsonLine(buffered) ?: break
            lineNumber++
            val text = if (lineNumber == 1L) source.removePrefix("\uFEFF") else source
            if (text.isBlank()) continue
            val value = try { parseNativeJson(text) } catch (error: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid JSONL at line $lineNumber: ${error.message}", error)
            }
            record(value)
        }
    } else {
        val value = parseNativeJson(nativeReadText(reader, NATIVE_JSON_BYTES).removePrefix("\uFEFF"))
        val keys = (value as? JsonObject)?.keys.orEmpty().filter { it.length <= 256 }.take(100)
        start(nativeJsonKind(value), keys, value is JsonObject && keys.size < value.size)
        if (value is JsonArray) value.forEach { nativeCheck(); record(it) } else record(value)
    }
}

internal fun previewNativeJson(reader: Reader, path: String, params: JsonObject): NativeFileResult {
    val samples = NativeSamples(params.nativeInt("rows", 5, 0..20))
    var count = 0L
    var inspected = 0
    var topType = ""
    var keys = emptyList<String>()
    var keysTruncated = false
    var fieldsTruncated = false
    data class Field(var present: Int = 0, val types: MutableMap<String, Int> = linkedMapOf())
    val fields = linkedMapOf<String, Field>()
    val recordTypes = linkedMapOf<String, Int>()
    forNativeJsonRecords(reader, path, { type, names, truncated -> topType = type; keys = names; keysTruncated = truncated }) { value ->
        count++
        samples.add(value)
        if (inspected < 1000) {
            inspected++
            val kind = nativeJsonKind(value)
            recordTypes[kind] = (recordTypes[kind] ?: 0) + 1
            if (value is JsonObject) value.forEach { (name, item) ->
                if (name.length > 256 || (name !in fields && fields.size >= 100)) fieldsTruncated = true else {
                    val field = fields.getOrPut(name) { Field() }
                    field.present++
                    val type = nativeJsonKind(item)
                    field.types[type] = (field.types[type] ?: 0) + 1
                }
            }
        }
    }
    fun counts(values: Map<String, Int>) = buildJsonObject { values.forEach { (name, count) -> put(name, count) } }
    return NativeFileResult(buildJsonObject {
        put("path", path)
        put("topLevelType", topType)
        put("recordCount", count)
        put("topLevelKeys", JsonArray(keys.map(::JsonPrimitive)))
        put("keysTruncated", keysTruncated)
        put("fields", buildJsonObject { fields.forEach { (name, field) -> put(name, buildJsonObject {
            put("present", field.present); put("types", counts(field.types))
        }) } })
        put("inspectedRecords", inspected)
        put("recordTypes", counts(recordTypes))
        put("summaryComplete", inspected.toLong() == count && !fieldsTruncated)
        put("fieldsTruncated", fieldsTruncated)
        put("samples", JsonArray(samples.values))
        put("previewTruncated", samples.truncated)
    })
}

internal fun processNativeJson(reader: Reader, path: String, params: JsonObject): NativeFileResult {
    val columns = params.nativeStrings("columns")
    val filters = nativeFilterList(params)
    val format = params.nativeString("format", "json")
    require(format in setOf("json", "jsonl")) { "format must be json or jsonl" }
    val output = StringBuilder(if (format == "json") "[" else "")
    val samples = NativeSamples(20)
    var bytes = if (format == "json") 2 else 0
    var count = 0
    var matched = 0
    forNativeJsonRecords(reader, path, { _, _, _ -> }) { value ->
        require(++count <= NATIVE_MAX_RECORDS) { "JSON exceeds 100000 records; use workspace_python" }
        require(value is JsonObject) { "JSON query requires object records" }
        if (filters.all { nativeMatches(value[it.nativeString("column")], it) }) {
            val result = if (columns.isEmpty()) value else JsonObject(columns.mapNotNull { name -> value[name]?.let { name to it } }.toMap())
            val encoded = result.toString()
            val separator = if (format == "jsonl") "\n" else if (matched == 0) "" else ","
            bytes += encoded.toByteArray(Charsets.UTF_8).size + separator.length
            require(bytes <= NATIVE_MAX_OUTPUT_BYTES) { "Result exceeds 2 MiB; use workspace_python" }
            if (format == "jsonl") output.append(encoded).append(separator) else output.append(separator).append(encoded)
            matched++
            samples.add(result)
        }
    }
    if (format == "json") output.append(']')
    return NativeFileResult(buildJsonObject {
        put("inputRecordCount", count)
        put("recordCount", matched)
        put("samples", JsonArray(samples.values))
        put("previewTruncated", samples.truncated || matched > samples.values.size)
        put("format", format)
    }, output.toString())
}
