package me.rerere.ai.provider

import kotlinx.serialization.json.*
import me.rerere.ai.core.UsageNormalizer
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test

class ClaudeCachePrefixDiagnosticsTest {
    private val records = mutableListOf<CacheRequestRecord>()
    private val diagnostics = CacheRequestDiagnostics(CacheWireTracker(), "session", records::add)
    private val control = buildJsonObject { put("type", "ephemeral") }

    private fun text(value: String, cached: Boolean = false, ttl: String? = null) = buildJsonObject {
        put("type", "text"); put("text", value)
        if (cached) put("cache_control", buildJsonObject {
            put("type", "ephemeral"); ttl?.let { put("ttl", it) }
        })
    }

    private fun body(
        content: List<JsonObject>, system: String = "private system", role: String = "user", automatic: Boolean = false,
    ) = buildJsonObject {
        put("model", "test")
        put("tools", buildJsonArray { add(buildJsonObject { put("name", "private-tool-name") }) })
        put("system", buildJsonArray { add(text(system, cached = true)) })
        put("messages", buildJsonArray { add(buildJsonObject {
            put("role", role); put("content", JsonArray(content))
        }) })
        if (automatic) put("cache_control", control)
    }

    private fun record(body: JsonObject): CacheRequestRecord {
        val request = Request.Builder().url("https://relay.example/v1/messages").build()
        diagnostics.begin(request, body, ProviderSetting.Claude(promptCaching = true), PromptCacheApi.CLAUDE,
            TextGenerationParams(Model(modelId = "test")))!!.apply {
            usage(UsageNormalizer.normalize(totalInputTokens = 100, cacheReadTokens = 0))
            finish(CacheRequestOutcome.SUCCESS)
        }
        return records.last()
    }

    @Test
    fun `appending after old boundary keeps its prefix despite whole prompt changing`() {
        record(body(listOf(text("private question", cached = true))))
        val result = record(body(listOf(text("private question"), text("private result", cached = true))))
        assertEquals(CacheReadAssessment.NO_READ, result.assessment)
        assertTrue(result.comparison.promptChanged!!)
        assertEquals(2, result.comparison.previousCacheBoundaries.size)
        assertTrue(result.comparison.previousCacheBoundaries.none { it.prefixChanged })
        assertFalse(result.comparison.previousCacheBoundaries.last().currentBoundaryAtPrefix)
        assertEquals("messages[0].content[0]", result.comparison.previousCacheBoundaries.last().currentPrefixEndPath)
        assertEquals(false, result.policy.automaticCacheControlPresent)
        assertEquals(2, result.policy.cacheControlCount)
        assertEquals(false, result.policy.cacheControlLimitExceeded)
        assertTrue(result.comparison.cacheBoundaries.last().prefixBytes > 0)
        val encoded = Json.encodeToString(CacheRequestRecord.serializer(), result)
        assertEquals("private-tool-name", result.tools?.definitions?.single()?.name)
        for (secret in listOf("private question", "private result", "private system")) {
            assertFalse(secret, encoded.contains(secret))
        }
    }

    @Test
    fun `suffix edits do not invalidate earlier system boundary`() {
        record(body(listOf(text("before", cached = true))))
        val result = record(body(listOf(text("after", cached = true))))
        assertFalse(result.comparison.previousCacheBoundaries.first().prefixChanged)
        assertTrue(result.comparison.previousCacheBoundaries.last().prefixChanged)
    }

    @Test
    fun `system edits change every later boundary prefix and role edits affect message prefix`() {
        record(body(listOf(text("question", cached = true))))
        val changedSystem = record(body(listOf(text("question", cached = true)), system = "rewritten system"))
        assertTrue(changedSystem.comparison.previousCacheBoundaries.all { it.prefixChanged })
        val changedRole = record(body(listOf(text("question", cached = true)), system = "rewritten system", role = "assistant"))
        assertFalse(changedRole.comparison.previousCacheBoundaries.first().prefixChanged)
        assertTrue(changedRole.comparison.previousCacheBoundaries.last().prefixChanged)
    }

    @Test
    fun `shorter prompt has no corresponding old tail prefix`() {
        record(body(listOf(text("one"), text("two", cached = true))))
        val result = record(body(listOf(text("one", cached = true))))
        val tail = result.comparison.previousCacheBoundaries.last()
        assertTrue(tail.prefixChanged)
        assertNull(tail.currentPrefixEndPath)
        assertFalse(tail.currentBoundaryAtPrefix)
    }

    @Test
    fun `TTL changes are separate from prefix content changes`() {
        record(body(listOf(text("question", cached = true))))
        val result = record(body(listOf(text("question", cached = true, ttl = "1h"))))
        assertTrue(result.comparison.promptChanged!!)
        assertEquals(false, result.comparison.promptContentChanged)
        assertEquals(true, result.comparison.cacheControlChanged)
        assertNull(result.comparison.firstChangedPath)
        assertTrue(result.comparison.previousCacheBoundaries.none { it.prefixChanged })
        assertTrue(result.comparison.previousCacheBoundaries.all { it.currentBoundaryAtPrefix })
        assertEquals(listOf("default", "1h"), result.policy.actualCacheTtls)
    }

    @Test
    fun `automatic cache is counted and its moving target is compared independently`() {
        val first = record(body(listOf(text("question")), automatic = true))
        assertEquals(listOf("cache_control", "system[0].cache_control"), first.policy.cacheControlPaths)
        assertEquals(2, first.policy.cacheControlCount)
        assertEquals(true, first.policy.automaticCacheControlPresent)
        assertEquals("cache_control", first.comparison.cacheBoundaries.last().path)
        val next = record(body(listOf(text("question"), text("result")), automatic = true))
        val oldAutomatic = next.comparison.previousCacheBoundaries.last()
        assertEquals("cache_control", oldAutomatic.previousPath)
        assertFalse(oldAutomatic.prefixChanged)
        assertFalse(oldAutomatic.currentBoundaryAtPrefix)
        assertEquals("messages[0].content[0]", oldAutomatic.currentPrefixEndPath)
    }

    @Test
    fun `configured slot count includes top level and flags excess without altering caller body`() {
        val four = record(body(List(2) { text("text-$it", cached = true) }, automatic = true))
        assertEquals(4, four.policy.cacheControlCount)
        assertEquals(false, four.policy.cacheControlLimitExceeded)
        val five = record(body(List(3) { text("text-$it", cached = true) }, automatic = true))
        assertEquals(5, five.policy.cacheControlCount)
        assertEquals(true, five.policy.cacheControlLimitExceeded)
        val many = record(body(List(70) { text("text-$it", cached = true) }, automatic = true))
        assertEquals(72, many.policy.cacheControlCount)
        assertEquals(64, many.policy.cacheControlPaths.size)
        assertEquals(64, many.comparison.cacheBoundaries.size)
        assertTrue(many.policy.cacheControlScanTruncated)
    }

    @Test
    fun `boundary comparison beyond structural limit still detects retained and edited prefixes`() {
        val content = List(5000) { text("text-$it", cached = it == 4999) }
        record(body(content))
        val appended = content.map { JsonObject(it - "cache_control") } + text("new tail", cached = true)
        val result = record(body(appended))
        assertTrue(result.comparison.prefixComparisonTruncated)
        assertTrue(result.comparison.previousCacheBoundaries.none { it.prefixChanged })
        val edited = appended.toMutableList().apply { this[4500] = text("edited") }
        val changed = record(body(edited))
        assertFalse(changed.comparison.previousCacheBoundaries.first().prefixChanged)
        assertTrue(changed.comparison.previousCacheBoundaries.last().prefixChanged)
    }

    @Test
    fun `legacy records decode without added fields and preserve legacy assessment`() {
        val result = record(body(listOf(text("question", cached = true))))
        val encoded = Json.encodeToJsonElement(CacheRequestRecord.serializer(), result).jsonObject
        val legacy = JsonObject(encoded + mapOf(
            "assessment" to JsonPrimitive("CLIENT_PROMPT_CHANGED_NO_READ"),
            "comparison" to JsonObject(encoded["comparison"]!!.jsonObject - setOf("cacheBoundaries", "previousCacheBoundaries")),
            "policy" to JsonObject(encoded["policy"]!!.jsonObject - setOf("cacheControlCount", "automaticCacheControlPresent", "cacheControlLimitExceeded")),
        ))
        val decoded = Json.decodeFromJsonElement(CacheRequestRecord.serializer(), legacy)
        assertEquals(CacheReadAssessment.CLIENT_PROMPT_CHANGED_NO_READ, decoded.assessment)
        assertTrue(decoded.comparison.cacheBoundaries.isEmpty())
        assertNull(decoded.policy.cacheControlCount)
        assertNull(decoded.policy.automaticCacheControlPresent)
    }
}
