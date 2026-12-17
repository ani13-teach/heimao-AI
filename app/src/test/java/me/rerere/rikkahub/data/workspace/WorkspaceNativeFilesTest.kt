package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import java.io.StringReader

class WorkspaceNativeFilesTest {
    private fun params(source: String = "{}") = Json.parseToJsonElement(source).jsonObject
    private fun csv(source: String, options: String = "{}") = processNativeCsv(StringReader(source), params(options))
    private fun previewCsv(source: String, options: String = "{}") =
        previewNativeCsv(StringReader(source), "/workspace/数据.csv", params(options)).data
    private fun previewJson(source: String, path: String = "/workspace/data.json", options: String = "{}") =
        previewNativeJson(StringReader(source), path, params(options)).data
    private fun text(source: String, options: String) = processNativeText(StringReader(source), "/workspace/文本.txt", params(options))
    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.int

    @Test fun `CSV preview handles BOM escaped quotes multiline CRLF blank records and final empty cells`() {
        val result = previewCsv("\uFEFF设备,备注\r\nA,\"第一行\r\n第二行,\"\"引用\"\"\"\r\n\r\nB,\r\n")
        assertEquals(3, result.number("rowCount"))
        assertEquals(params("""{"header":["设备","备注"]}""")["header"], result["header"])
        assertEquals(JsonArray(listOf(JsonPrimitive("A"), JsonPrimitive("第一行\r\n第二行,\"引用\""))), result["rows"]!!.jsonArray[0])
        assertEquals(JsonArray(emptyList()), result["rows"]!!.jsonArray[1])
        assertEquals(JsonPrimitive(""), result["rows"]!!.jsonArray[2].jsonArray[1])
    }

    @Test fun `CSV preview counts all records when sample count is zero or samples overflow`() {
        assertEquals(2, previewCsv("x\n1\n2", """{"rows":0}""").number("rowCount"))
        val result = previewCsv("x\n${"中".repeat(7000)}\nsmall\n")
        assertEquals(2, result.number("rowCount"))
        assertTrue(result["previewTruncated"]!!.jsonPrimitive.boolean)
        assertEquals(JsonPrimitive("small"), result["rows"]!!.jsonArray.single().jsonArray.single())
    }

    @Test fun `CSV preview accepts empty and header only inputs and alternate delimiters`() {
        assertEquals(0, previewCsv("").number("rowCount"))
        assertEquals(0, previewCsv("x\r\n").number("rowCount"))
        assertEquals(1, previewCsv("a;b\n1;2", """{"delimiter":";"}""").number("rowCount"))
        assertEquals(listOf(""), NativeCsvReader(StringReader("\"\"")).next())
        assertEquals(listOf("", ""), NativeCsvReader(StringReader(",")).next())
    }

    @Test fun `malformed CSV and invalid delimiters fail`() {
        listOf("a\n\"broken", "a\n\"closed\"x", "a\na\"b").forEach {
            assertThrows(IllegalArgumentException::class.java) { previewCsv(it) }
        }
        listOf("\n", "\r", "\"", "\u0000", "\uFEFF").forEach {
            assertThrows(IllegalArgumentException::class.java) { previewCsv("a", buildJsonObject { put("delimiter", it) }.toString()) }
        }
    }

    @Test fun `CSV query filters sorts numeric values selects columns and exports escaped CSV`() {
        val result = csv("设备,次数,说明\nA,10,\"换行\n说明\"\nB,2,\"带,逗号\"\nA,1,x\n", """{
            "filters":[{"column":"次数","operator":"gte","value":2}],
            "sortBy":"次数","numericSort":true,"columns":["说明","设备"]
        }""")
        assertEquals(3, result.data.number("inputRowCount"))
        assertEquals(2, result.data.number("matchedRowCount"))
        assertEquals("说明,设备\r\n\"带,逗号\",B\r\n\"换行\n说明\",A\r\n", result.outputText)
        assertEquals(2, previewCsv(result.outputText!!).number("rowCount"))
    }

    @Test fun `CSV grouping reconciles group counts blanks zero and exact decimal sums`() {
        val result = csv("设备,金额\nA,0.1\nA,0.2\nA,\nB,0\nB,\n", """{
            "action":"summarize","groupBy":["设备"],"aggregate":"sum","valueColumn":"金额"
        }""")
        assertEquals("设备,count,numericCount,missingCount,sum\r\nA,3,2,1,0.3\r\nB,2,1,1,0\r\n", result.outputText)
        assertEquals(5, result.data.number("matchedRowCount"))
        assertEquals(2, result.data.number("rowCount"))
    }

    @Test fun `CSV mean min max count and empty overall summary have defined results`() {
        val source = "x\n-2\n0\n5\n"
        mapOf("mean" to "1", "min" to "-2", "max" to "5").forEach { (aggregate, expected) ->
            val result = csv(source, """{"action":"summarize","aggregate":"$aggregate","valueColumn":"x"}""")
            assertEquals(expected, result.data["rows"]!!.jsonArray.single().jsonArray.last().jsonPrimitive.content)
        }
        assertEquals("count\r\n0\r\n", csv("x\n", """{"action":"summarize"}""").outputText)
        val empty = csv("x\n\"\"\n", """{"action":"summarize","aggregate":"mean","valueColumn":"x"}""")
        assertEquals("count,numericCount,missingCount,mean\r\n1,0,1,\r\n", empty.outputText)
    }

    @Test fun `CSV transforms reject ambiguous headers ragged records invalid numbers and irrelevant options`() {
        listOf("a,a\n1,2", "a,\n1,2", "a,b\n1", "a\n\n").forEach {
            assertThrows(IllegalArgumentException::class.java) { csv(it) }
        }
        assertThrows(IllegalStateException::class.java) {
            csv("a\nwrong", """{"action":"summarize","aggregate":"sum","valueColumn":"a"}""")
        }
        listOf("""{"columns":["unknown"]}""", """{"groupBy":["a"]}""",
            """{"descending":true}""", """{"action":"summarize","sortBy":"a"}""").forEach {
            assertThrows(IllegalArgumentException::class.java) { csv("a\n1", it) }
        }
    }

    @Test fun `CSV count grouping supports filtered results and literal text equality`() {
        val result = csv("设备,值\nA,001\nA,1\nB,001", """{
            "action":"summarize","groupBy":["设备"],"filters":[{"column":"值","value":"001"}]
        }""")
        assertEquals("设备,count\r\nA,1\r\nB,1\r\n", result.outputText)
    }

    @Test fun `JSON preview distinguishes missing null zero and booleans and retains large integers`() {
        val result = previewJson("""[{"值":null,"开":true},{"值":0},{"large":123456789012345678901234567890}]""")
        assertEquals(3, result.number("recordCount"))
        assertEquals(2, result["fields"]!!.jsonObject["值"]!!.jsonObject.number("present"))
        assertEquals(params("""{"null":1,"integer":1}"""), result["fields"]!!.jsonObject["值"]!!.jsonObject["types"])
        assertEquals("123456789012345678901234567890", result["samples"]!!.jsonArray[2].jsonObject["large"]!!.jsonPrimitive.content)
        assertTrue(result["summaryComplete"]!!.jsonPrimitive.boolean)
    }

    @Test fun `JSONL preview ignores blanks accepts BOM and counts beyond summary sample`() {
        val source = "\uFEFF\n" + (1..1002).joinToString("\n") { "{\"x\":$it}" } + "\n\n"
        val result = previewJson(source, "/workspace/log.JSONL", """{"rows":2}""")
        assertEquals(1002, result.number("recordCount"))
        assertEquals(1000, result.number("inspectedRecords"))
        assertEquals(2, result["samples"]!!.jsonArray.size)
        assertFalse(result["summaryComplete"]!!.jsonPrimitive.boolean)
    }

    @Test fun `JSON preview supports scalars empty arrays and bounded field names`() {
        assertEquals("null", previewJson("null")["topLevelType"]!!.jsonPrimitive.content)
        assertEquals(1, previewJson("false").number("recordCount"))
        assertEquals(0, previewJson("[]").number("recordCount"))
        val result = previewJson(buildJsonObject { (1..101).forEach { put("f$it", it) } }.toString())
        assertTrue(result["keysTruncated"]!!.jsonPrimitive.boolean)
        assertTrue(result["fieldsTruncated"]!!.jsonPrimitive.boolean)
        assertEquals(100, result["fields"]!!.jsonObject.size)
    }

    @Test fun `malformed JSON unknown literals excessive nesting and bad JSONL identify failure`() {
        listOf("{\"x\":}", "garbage", "NaN", "[01]", "[".repeat(65) + "0" + "]".repeat(65)).forEach {
            assertThrows(IllegalArgumentException::class.java) { previewJson(it) }
        }
        val error = assertThrows(IllegalArgumentException::class.java) { previewJson("{}\n\ninvalid", "/workspace/a.jsonl") }
        assertTrue(error.message!!.contains("line 3"))
    }

    @Test fun `JSON query preserves missing fields and null types and writes full JSONL`() {
        val result = processNativeJson(StringReader("""[{"x":null,"id":1},{"id":2},{"x":0,"id":3}]"""),
            "/workspace/a.json", params("""{"columns":["id","x"],"format":"jsonl"}"""))
        assertEquals("{\"id\":1,\"x\":null}\n{\"id\":2}\n{\"id\":3,\"x\":0}\n", result.outputText)
        assertEquals(3, result.data.number("recordCount"))
    }

    @Test fun `JSON filters distinguish null missing strings and numbers`() {
        val source = """[{"x":null},{},{"x":0},{"x":"0"}]"""
        mapOf("""{"column":"x","value":null}""" to 1,
            """{"column":"x","operator":"missing"}""" to 1,
            """{"column":"x","operator":"exists"}""" to 3,
            """{"column":"x","value":0}""" to 1).forEach { (condition, count) ->
            val result = processNativeJson(StringReader(source), "/workspace/a.json", params("""{"filters":[$condition]}"""))
            assertEquals(count, result.data.number("recordCount"))
        }
    }

    @Test fun `JSON queries do not deliver sample rows as a full file`() {
        val source = (1..30).joinToString("\n") { "{\"id\":$it}" }
        val result = processNativeJson(StringReader(source), "/workspace/a.jsonl", params())
        assertEquals(30, result.data.number("recordCount"))
        assertEquals(20, result.data["samples"]!!.jsonArray.size)
        assertTrue(result.data["previewTruncated"]!!.jsonPrimitive.boolean)
        assertEquals(30, Json.parseToJsonElement(result.outputText!!).jsonArray.size)
    }

    @Test fun `text search counts non-overlapping matches and reports bounded Chinese excerpts`() {
        val result = text("设备A 故障故障\r\n正常\r\n故障\r\n", """{"action":"search","query":"故障","limit":1}""")
        assertEquals(3, result.data.number("lineCount"))
        assertEquals(2, result.data.number("matchingLines"))
        assertEquals(3, result.data.number("occurrences"))
        assertEquals(1, result.data["matches"]!!.jsonArray.size)
        assertTrue(result.data["previewTruncated"]!!.jsonPrimitive.boolean)
        assertNull(result.outputText)
    }

    @Test fun `text replacement preserves newlines and supports literal deletion and case-insensitive match`() {
        val result = text("Aa.*\r\naA", """{"action":"replace","query":"aa","replacement":"中","ignoreCase":true}""")
        assertEquals("中.*\r\n中", result.outputText)
        assertEquals(2, result.data.number("replacements"))
        assertEquals("ab", text("a.*b", """{"action":"replace","query":".*","replacement":""}""").outputText)
    }

    @Test fun `text deduplication preserves order empty lines CRLF and trailing newline`() {
        val result = text("A\r\n\r\nA\r\n中\r\n\r\n", """{"action":"deduplicate"}""")
        assertEquals("A\r\n\r\n中\r\n", result.outputText)
        assertEquals(5, result.data.number("inputLineCount"))
        assertEquals(2, result.data.number("removedLines"))
        assertEquals("", text("", """{"action":"deduplicate"}""").outputText)
        assertEquals("A\nB", text("A\nB\nA", """{"action":"deduplicate"}""").outputText)
    }

    @Test fun `native limits reject oversized output and records before returning a result`() {
        assertThrows(IllegalArgumentException::class.java) {
            text("x".repeat(100), buildJsonObject { put("action", "replace"); put("query", "x"); put("replacement", "a".repeat(30000)) }.toString())
        }
        assertThrows(IllegalArgumentException::class.java) { previewCsv("x\n" + "a".repeat(1024 * 1024 + 1)) }
        assertThrows(IllegalArgumentException::class.java) { csv("x\n" + "1\n".repeat(100001)) }
        assertThrows(IllegalArgumentException::class.java) { nativeDecimal("1e1000000") }
    }

    @Test fun `JSON numeric equality ignores representation while preserving scalar types`() {
        val result = processNativeJson(StringReader("""[{"x":1},{"x":1.0},{"x":1e0},{"x":"1"},{"x":true}]"""),
            "/workspace/a.json", params("""{"filters":[{"column":"x","value":1.00}]}"""))
        assertEquals(3, result.data.number("recordCount"))
    }

    @Test fun `JSON token limits and unterminated multibyte JSONL byte limits are enforced`() {
        assertThrows(IllegalArgumentException::class.java) { previewJson("[" + "0,".repeat(250000) + "0]") }
        val oversized = "\"" + "中".repeat(NATIVE_JSON_BYTES / 3 + 1) + "\""
        assertThrows(IllegalArgumentException::class.java) { previewJson(oversized, "/workspace/a.jsonl", """{"rows":0}""") }
    }

    @Test fun `native operations honor interruption`() {
        Thread.currentThread().interrupt()
        try {
            assertThrows(InterruptedException::class.java) { previewCsv("x\n1") }
            assertThrows(InterruptedException::class.java) { previewJson("[]") }
            assertThrows(InterruptedException::class.java) { text("abc", """{"action":"search","query":"a"}""") }
        } finally { Thread.interrupted() }
    }
}
