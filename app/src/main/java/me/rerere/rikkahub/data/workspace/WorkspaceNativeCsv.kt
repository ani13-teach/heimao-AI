package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.*
import java.io.PushbackReader
import java.io.Reader
import java.math.BigDecimal

/** Reads CSV records, including quoted separators/newlines, without splitting on physical lines. */
internal class NativeCsvReader(reader: Reader, private val delimiter: Char = ',') {
    private val input = PushbackReader(reader, 1)
    init {
        require(delimiter !in "\r\n\u0000\"\uFEFF" && !delimiter.isSurrogate()) { "Invalid CSV delimiter" }
        val first = input.read()
        if (first >= 0 && first != 0xFEFF) input.unread(first)
    }

    fun next(): List<String>? {
        nativeCheck()
        val fields = mutableListOf<String>()
        val field = StringBuilder()
        var quoted = false
        var closed = false
        var touched = false
        var chars = 0
        fun finishField() {
            require(fields.size < 1000) { "CSV exceeds 1000 columns; use workspace_python" }
            fields += field.toString()
            field.setLength(0)
            closed = false
        }
        while (true) {
            val raw = input.read()
            if (raw < 0) {
                require(!quoted) { "Unclosed CSV quote" }
                if (!touched) return null
                finishField()
                return fields
            }
            if (++chars % 4096 == 0) nativeCheck()
            require(chars <= 1024 * 1024) { "CSV record exceeds 1 MiB characters; use workspace_python" }
            val c = raw.toChar()
            if (quoted) {
                if (c == '"') { quoted = false; closed = true } else field.append(c)
                continue
            }
            if (closed && c == '"') { field.append('"'); quoted = true; closed = false; continue }
            if (c == '\r' || c == '\n') {
                if (c == '\r') { val next = input.read(); if (next >= 0 && next != '\n'.code) input.unread(next) }
                if (touched) finishField()
                return fields
            }
            if (c == delimiter) { finishField(); touched = true; continue }
            require(!closed) { "Unexpected character after closing CSV quote" }
            if (c == '"') {
                require(field.isEmpty()) { "Quote inside unquoted CSV field" }
                quoted = true
            } else field.append(c)
            touched = true
        }
    }
}

internal fun nativeDelimiter(params: JsonObject): Char {
    val delimiter = params.nativeString("delimiter", ",")
    require(delimiter.length == 1) { "delimiter must be one character" }
    return delimiter.single()
}

internal fun previewNativeCsv(reader: Reader, path: String, params: JsonObject): NativeFileResult {
    val csv = NativeCsvReader(reader, nativeDelimiter(params))
    val header = csv.next().orEmpty()
    require(JsonArray(header.map(::JsonPrimitive)).toString().length <= 12000) { "CSV header is too large; use workspace_python" }
    val samples = NativeSamples(params.nativeInt("rows", 5, 0..20))
    var count = 0L
    while (true) {
        val row = csv.next() ?: break
        count++
        samples.add(JsonArray(row.map(::JsonPrimitive)))
    }
    return NativeFileResult(buildJsonObject {
        put("path", path)
        put("header", JsonArray(header.map(::JsonPrimitive)))
        put("rowCount", count)
        put("rows", JsonArray(samples.values))
        put("previewTruncated", samples.truncated)
    })
}

internal fun processNativeCsv(reader: Reader, params: JsonObject): NativeFileResult {
    val action = params.nativeString("action", "query")
    require(action in setOf("query", "summarize")) { "action must be query or summarize" }
    val csv = NativeCsvReader(reader, nativeDelimiter(params))
    val header = csv.next() ?: error("CSV has no header")
    require(JsonArray(header.map(::JsonPrimitive)).toString().length <= 12000) { "CSV header is too large; use workspace_python" }
    require(header.isNotEmpty() && header.distinct().size == header.size && header.none { it.isBlank() }) {
        "CSV requires unique non-empty column names"
    }
    fun column(name: String): Int = header.indexOf(name).also { require(it >= 0) { "Unknown CSV column: $name" } }
    val filters = nativeFilterList(params).map { column(it.nativeString("column")) to it }
    val columns = params.nativeStrings("columns").ifEmpty { header }
    val selected = columns.map(::column)
    val groups = params.nativeStrings("groupBy", 10)
    val groupIndices = groups.map(::column)
    val aggregate = params.nativeString("aggregate", "count")
    require(aggregate in setOf("count", "sum", "mean", "min", "max")) { "Unsupported aggregate" }
    val valueIndex = if (action == "summarize" && aggregate != "count") column(params.nativeString("valueColumn")) else -1
    val sortIndex = params["sortBy"]?.let { column(params.nativeString("sortBy")) }
    val numericSort = params.nativeBoolean("numericSort")
    val descending = params.nativeBoolean("descending")
    if (action == "query") require(listOf("groupBy", "aggregate", "valueColumn").none { it in params }) {
        "groupBy, aggregate and valueColumn require summarize"
    } else require(listOf("columns", "sortBy", "numericSort", "descending").none { it in params }) {
        "columns and sorting require query"
    }
    require(sortIndex != null || (!numericSort && !descending)) { "numericSort/descending require sortBy" }
    require(action != "summarize" || aggregate != "count" || "valueColumn" !in params) { "count does not use valueColumn" }
    val rows = mutableListOf<List<String>>()
    var inputCount = 0
    var matchedCount = 0
    var retainedChars = 0
    data class Stats(var count: Int = 0, var numericCount: Int = 0, var missingCount: Int = 0,
                     var sum: BigDecimal = BigDecimal.ZERO, var min: BigDecimal? = null, var max: BigDecimal? = null)
    val statistics = linkedMapOf<List<String>, Stats>()
    if (action == "summarize" && groups.isEmpty()) statistics[emptyList()] = Stats()
    while (true) {
        nativeCheck()
        val row = csv.next() ?: break
        require(++inputCount <= NATIVE_MAX_RECORDS) { "CSV exceeds 100000 records; use workspace_python" }
        require(row.size == header.size) { "CSV record $inputCount has ${row.size} fields; expected ${header.size}" }
        if (!filters.all { (index, condition) ->
                val rawExpected = condition["value"]
                val normalized = if (rawExpected is JsonPrimitive && rawExpected != JsonNull && !rawExpected.isString)
                    JsonObject(condition + ("value" to JsonPrimitive(rawExpected.content))) else condition
                nativeMatches(JsonPrimitive(row[index]), normalized)
            }) continue
        matchedCount++
        if (action == "query") {
            retainedChars += row.sumOf { it.length }
            require(retainedChars <= 8 * 1024 * 1024 && rows.sumOfColumnsBound(row.size)) {
                "CSV query exceeds memory limit; use workspace_python"
            }
            rows += row
        } else {
            val key = groupIndices.map { row[it] }
            if (key !in statistics) {
                retainedChars += key.sumOf { it.length }
                require(statistics.size < 10000 && retainedChars <= 2 * 1024 * 1024) { "Too many or oversized groups; use workspace_python" }
            }
            val stats = statistics.getOrPut(key) { Stats() }
            stats.count++
            if (valueIndex >= 0) {
                val text = row[valueIndex]
                if (text.isBlank()) stats.missingCount++ else {
                    val value = nativeDecimal(text)
                    stats.numericCount++
                    stats.sum += value
                    if (stats.min == null || value < stats.min!!) stats.min = value
                    if (stats.max == null || value > stats.max!!) stats.max = value
                }
            }
        }
    }
    if (action == "query") {
        if (sortIndex != null) {
            val comparator = if (numericSort) {
                val numbers = rows.associate { it[sortIndex] to nativeDecimal(it[sortIndex]) }
                compareBy<List<String>> { numbers.getValue(it[sortIndex]) }
            } else compareBy { row: List<String> -> row[sortIndex] }
            rows.sortWith(if (descending) comparator.reversed() else comparator)
        }
        return nativeTableResult(columns, rows.map { row -> selected.map { row[it] } }, inputCount, matchedCount)
    }
    val metricNames = if (aggregate == "count") listOf("count") else listOf("count", "numericCount", "missingCount", aggregate)
    require(groups.none { it in metricNames }) { "Group column conflicts with output metric name" }
    val result = statistics.map { (key, stats) ->
        key + if (aggregate == "count") listOf(stats.count.toString()) else listOf(
            stats.count.toString(), stats.numericCount.toString(), stats.missingCount.toString(),
            when (aggregate) {
                "sum" -> stats.sum.stripTrailingZeros().toPlainString()
                "mean" -> if (stats.numericCount == 0) "" else nativeMean(stats.sum, stats.numericCount)
                "min" -> stats.min?.stripTrailingZeros()?.toPlainString().orEmpty()
                else -> stats.max?.stripTrailingZeros()?.toPlainString().orEmpty()
            },
        )
    }
    return nativeTableResult(groups + metricNames, result, inputCount, matchedCount)
}

private fun List<List<String>>.sumOfColumnsBound(columns: Int): Boolean = (size.toLong() + 1) * columns <= 1_000_000
