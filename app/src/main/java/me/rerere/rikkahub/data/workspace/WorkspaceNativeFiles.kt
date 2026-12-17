package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.*
import me.rerere.workspace.WorkspaceManager
import java.io.Reader
import java.math.BigDecimal
import java.math.MathContext

internal data class NativeFileResult(val data: JsonObject, val outputText: String? = null)

internal fun executeNativeFileOperation(
    manager: WorkspaceManager,
    root: String,
    path: String,
    outputPath: String?,
    operation: (Reader) -> NativeFileResult,
): JsonObject {
    val result = manager.withTextReader(root, path, operation)
    val data = result.data.toMutableMap()
    data["path"] = JsonPrimitive("/workspace/$path")
    data["execution"] = JsonPrimitive("native")
    if (outputPath != null) {
        val text = requireNotNull(result.outputText) { "Operation does not produce an output file" }
        nativeCheck()
        val entry = manager.writeText(root, outputPath, text, overwrite = false)
        val absolute = JsonPrimitive("/workspace/${entry.path}")
        data["outputPath"] = absolute
        data["sizeBytes"] = JsonPrimitive(entry.sizeBytes)
        data["createdFiles"] = JsonArray(listOf(absolute))
        data["generatedFiles"] = JsonArray(listOf(absolute))
    }
    return JsonObject(data)
}

internal const val NATIVE_MAX_RECORDS = 100_000
internal const val NATIVE_MAX_OUTPUT_BYTES = 2 * 1024 * 1024
internal const val NATIVE_SAMPLE_CHARS = 6000
internal const val NATIVE_JSON_BYTES = 32 * 1024 * 1024

internal fun nativeCheck() {
    if (Thread.currentThread().isInterrupted) throw InterruptedException("File operation cancelled")
}

internal fun JsonObject.nativeString(name: String, default: String? = null): String =
    this[name]?.let {
        require(it is JsonPrimitive && it.isString) { "$name must be a string" }
        it.content
    } ?: requireNotNull(default) { "$name is required" }

internal fun JsonObject.nativeInt(name: String, default: Int, range: IntRange): Int {
    val value = this[name]?.let {
        require(it is JsonPrimitive && !it.isString) { "$name must be an integer" }
        requireNotNull(it.intOrNull) { "$name must be an integer" }
    } ?: default
    require(value in range) { "$name must be in ${range.first}..${range.last}" }
    return value
}

internal fun JsonObject.nativeBoolean(name: String, default: Boolean = false): Boolean =
    this[name]?.let {
        require(it is JsonPrimitive && !it.isString) { "$name must be a boolean" }
        requireNotNull(it.booleanOrNull) { "$name must be a boolean" }
    } ?: default

internal fun JsonObject.nativeStrings(name: String, max: Int = 100): List<String> {
    val values = this[name] ?: return emptyList()
    require(values is JsonArray && values.size in 1..max) { "$name must contain 1..$max strings" }
    return values.map {
        require(it is JsonPrimitive && it.isString) { "$name must contain strings" }
        it.content
    }.also { require(it.distinct().size == it.size) { "$name contains duplicates" } }
}

internal fun nativeDecimal(value: String): BigDecimal {
    require(value.length <= 256) { "Numeric value is too long" }
    val number = value.trim().toBigDecimalOrNull() ?: error("Invalid number: ${value.take(80)}")
    require(number.precision() <= 100 && number.scale() in -100..100) { "Number exceeds supported precision" }
    return number
}

internal fun nativeReadText(reader: Reader, maxBytes: Int): String {
    val text = StringBuilder()
    val buffer = CharArray(8192)
    while (true) {
        nativeCheck()
        val count = reader.read(buffer)
        if (count < 0) break
        require(text.length + count <= maxBytes) { "File exceeds $maxBytes bytes; use workspace_python" }
        text.append(buffer, 0, count)
    }
    return text.toString().also {
        require(it.toByteArray(Charsets.UTF_8).size <= maxBytes) { "File exceeds $maxBytes bytes; use workspace_python" }
    }
}

internal class NativeSamples(private val limit: Int) {
    val values = mutableListOf<JsonElement>()
    var truncated = false
        private set
    private var count = 0L
    private var chars = 0
    fun add(value: JsonElement) {
        if (++count > limit.toLong()) return
        var remaining = NATIVE_SAMPLE_CHARS - chars
        fun reserve(size: Int): Boolean {
            if (size > remaining) return false
            remaining -= size
            return true
        }
        fun measure(element: JsonElement): Boolean = when (element) {
            is JsonPrimitive -> element.content.length <= remaining && reserve(element.toString().length)
            is JsonArray -> reserve(2) && element.withIndex().all { (index, item) ->
                (index == 0 || reserve(1)) && measure(item)
            }
            is JsonObject -> reserve(2) && element.entries.withIndex().all { (index, entry) ->
                (index == 0 || reserve(1)) && entry.key.length <= remaining &&
                    reserve(JsonPrimitive(entry.key).toString().length + 1) && measure(entry.value)
            }
        }
        if (measure(value)) {
            values += value
            chars = NATIVE_SAMPLE_CHARS - remaining
        } else truncated = true
    }
}

internal fun nativeTableResult(header: List<String>, records: List<List<String>>, inputCount: Int, matchedCount: Int): NativeFileResult {
    val samples = NativeSamples(20)
    val output = StringBuilder()
    var bytes = 0
    fun writeRow(row: List<String>) {
        nativeCheck()
        val line = row.joinToString(",") { cell ->
            if (cell.any { it == ',' || it == '"' || it == '\r' || it == '\n' })
                "\"${cell.replace("\"", "\"\"")}\"" else cell
        } + "\r\n"
        bytes += line.toByteArray(Charsets.UTF_8).size
        require(bytes <= NATIVE_MAX_OUTPUT_BYTES) { "Result exceeds 2 MiB; use workspace_python" }
        output.append(line)
    }
    writeRow(header)
    records.forEach { writeRow(it); samples.add(JsonArray(it.map(::JsonPrimitive))) }
    return NativeFileResult(buildJsonObject {
        put("inputRowCount", inputCount)
        put("matchedRowCount", matchedCount)
        put("rowCount", records.size)
        put("header", JsonArray(header.map(::JsonPrimitive)))
        put("rows", JsonArray(samples.values))
        put("previewTruncated", samples.truncated || records.size > samples.values.size)
    }, output.toString())
}

internal fun nativeFilterList(params: JsonObject): List<JsonObject> {
    val filters = params["filters"] ?: return emptyList()
    require(filters is JsonArray && filters.size in 1..10) { "filters must contain 1..10 conditions" }
    return filters.map { condition ->
        require(condition is JsonObject) { "Each filter must be an object" }
        condition.nativeString("column")
        require(condition.nativeString("operator", "eq") in setOf("eq", "ne", "contains", "gt", "gte", "lt", "lte", "exists", "missing")) {
            "Unsupported filter operator"
        }
        if (condition.nativeString("operator", "eq") !in setOf("exists", "missing")) {
            require("value" in condition && condition["value"] is JsonPrimitive) { "Filter value must be a scalar or null" }
        }
        condition
    }
}

internal fun nativeMatches(value: JsonElement?, condition: JsonObject): Boolean {
    val operator = condition.nativeString("operator", "eq")
    if (operator == "exists") return value != null
    if (operator == "missing") return value == null
    if (value == null) return false
    val expected = condition.getValue("value")
    fun equal(): Boolean {
        if (value is JsonPrimitive && expected is JsonPrimitive && value != JsonNull && expected != JsonNull &&
            !value.isString && !expected.isString && value.booleanOrNull == null && expected.booleanOrNull == null) {
            return nativeDecimal(value.content).compareTo(nativeDecimal(expected.content)) == 0
        }
        return value == expected
    }
    return when (operator) {
        "eq" -> equal()
        "ne" -> !equal()
        "contains" -> value is JsonPrimitive && value.isString && expected is JsonPrimitive && expected.isString &&
            value.content.contains(expected.content)
        else -> {
            if (value == JsonNull || expected == JsonNull) return false
            require(value is JsonPrimitive && expected is JsonPrimitive) { "Numeric filter requires scalar values" }
            val order = nativeDecimal(value.content).compareTo(nativeDecimal(expected.content))
            when (operator) { "gt" -> order > 0; "gte" -> order >= 0; "lt" -> order < 0; else -> order <= 0 }
        }
    }
}

internal fun nativeMean(sum: BigDecimal, count: Int): String =
    sum.divide(BigDecimal(count), MathContext.DECIMAL128).stripTrailingZeros().toPlainString()
