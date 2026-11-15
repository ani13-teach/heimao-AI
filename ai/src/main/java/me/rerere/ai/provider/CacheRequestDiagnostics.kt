package me.rerere.ai.provider

import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.merge
import me.rerere.ai.ui.StreamChunk
import okhttp3.Request
import okhttp3.Response

@Serializable
enum class CacheRequestOutcome { SUCCESS, FAILED, CANCELLED }

@Serializable
enum class CacheReadAssessment {
    HIT, USAGE_NOT_REPORTED, CACHE_USAGE_NOT_REPORTED, CACHE_READ_NOT_REPORTED, BASELINE_NO_READ,
    CLIENT_PROMPT_CHANGED_NO_READ, CLIENT_CONFIGURATION_CHANGED_NO_READ, UNCHANGED_NO_READ,
    REQUEST_FAILED, REQUEST_CANCELLED, NO_READ,
}

@Serializable
data class WireSectionSize(val items: Int, val bytes: Int)

@Serializable
data class CacheBoundaryCoverage(
    val path: String,
    val prefixBlocks: Int,
    val prefixBytes: Int,
)

@Serializable
data class CacheBoundaryComparison(
    val previousPath: String,
    val previousPrefixBlocks: Int,
    val currentPrefixEndPath: String?,
    val prefixChanged: Boolean,
    val currentBoundaryAtPrefix: Boolean,
)

@Serializable
data class CacheWireComparison(
    val baseline: Boolean,
    val previousRequestId: String? = null,
    val intervalMillis: Long? = null,
    val requestChanged: Boolean? = null,
    val promptChanged: Boolean? = null,
    val configurationChanged: Boolean? = null,
    val credentialChanged: Boolean? = null,
    val routingChanged: Boolean? = null,
    val credentialAlias: String? = null,
    val routingAlias: String? = null,
    val commonPrefixItems: Int? = null,
    val firstChangedPath: String? = null,
    val previousPromptItems: Int? = null,
    val promptItems: Int,
    val prefixComparisonTruncated: Boolean = false,
    val sections: Map<String, WireSectionSize>,
    val cacheBoundaries: List<CacheBoundaryCoverage> = emptyList(),
    val previousCacheBoundaries: List<CacheBoundaryComparison> = emptyList(),
)

@Serializable
data class CacheRequestPolicy(
    val api: PromptCacheApi,
    val claudeCachingEnabled: Boolean? = null,
    val claudeTtl: String? = null,
    val cacheKeyMode: String? = null,
    val cacheKeySent: Boolean,
    val affinityMode: String? = null,
    val affinityHeadersSent: List<String>,
    val customPromptLayout: Boolean,
    val cacheControlPaths: List<String>,
    val automaticBoundaryStatus: String,
    val actualCacheTtls: List<String>,
    val cacheControlScanTruncated: Boolean = false,
    val cacheControlCount: Int? = null,
    val automaticCacheControlPresent: Boolean? = null,
    val cacheControlLimitExceeded: Boolean? = null,
)

@Serializable
data class CacheRequestRecord(
    val requestId: String,
    val stepId: String,
    val processId: String,
    val requestIndex: Int,
    val attempt: Int,
    val startedAt: Long,
    val durationMillis: Long,
    val outcome: CacheRequestOutcome,
    val httpStatus: Int?,
    val serverRequestId: String?,
    val errorType: String?,
    val usage: TokenUsage?,
    val assessment: CacheReadAssessment,
    val comparison: CacheWireComparison,
    val policy: CacheRequestPolicy,
    val reasoning: ReasoningTrace? = null,
)

internal data class WireItem(val path: String, val hash: String)
internal data class WireCacheBoundary(val coverage: CacheBoundaryCoverage, val hash: String)
internal data class CacheWireSnapshot(
    val requestId: String,
    val startedAt: Long,
    val body: String,
    val prompt: String,
    val configuration: String,
    val credential: String,
    val routing: String,
    val items: List<WireItem>,
    val sections: Map<String, WireSectionSize>,
    val truncated: Boolean,
    val cacheBoundaries: List<WireCacheBoundary> = emptyList(),
)

/** Keyed digests remain process-local. Only comparisons and structural sizes leave this class. */
class CacheWireTracker(private val maxEntries: Int = 64) {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")
    private val previous = object : LinkedHashMap<String, CacheWireSnapshot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheWireSnapshot>) = size > maxEntries
    }
    private val aliases = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 128
    }
    init { require(maxEntries > 0) }

    internal fun digest(text: String): String = Mac.getInstance("HmacSHA256").run {
        init(key)
        doFinal(text.toByteArray(Charsets.UTF_8)).promptCacheHex()
    }

    @Synchronized
    internal fun compare(scope: String, current: CacheWireSnapshot, claudeBody: JsonObject? = null): CacheWireComparison {
        val old = previous[scope]
        val (boundaries, boundaryComparisons) = if (claudeBody != null) {
            compareClaudeBoundaries(claudeBody, old?.cacheBoundaries.orEmpty())
        } else emptyList<WireCacheBoundary>() to emptyList<CacheBoundaryComparison>()
        previous[scope] = current.copy(cacheBoundaries = boundaries)
        val prefix = old?.items?.zip(current.items)?.takeWhile { (a, b) -> a == b }?.size
        return CacheWireComparison(
            baseline = old == null,
            previousRequestId = old?.requestId,
            intervalMillis = old?.let { (current.startedAt - it.startedAt).coerceAtLeast(0) },
            requestChanged = old?.let { it.body != current.body || it.configuration != current.configuration },
            promptChanged = old?.let { it.prompt != current.prompt },
            configurationChanged = old?.let { it.configuration != current.configuration },
            credentialChanged = old?.let { it.credential != current.credential },
            routingChanged = old?.let { it.routing != current.routing },
            credentialAlias = aliases.getOrPut("credential:${current.credential}") { UUID.randomUUID().toString() },
            routingAlias = aliases.getOrPut("routing:${current.routing}") { UUID.randomUUID().toString() },
            commonPrefixItems = prefix,
            firstChangedPath = if (old != null && old.prompt != current.prompt) {
                current.items.getOrNull(prefix ?: 0)?.path ?: old.items.getOrNull(prefix ?: 0)?.path
            } else null,
            previousPromptItems = old?.items?.size,
            promptItems = current.items.size,
            prefixComparisonTruncated = current.truncated || old?.truncated == true,
            sections = current.sections,
            cacheBoundaries = boundaries.map { it.coverage },
            previousCacheBoundaries = boundaryComparisons,
        )
    }

    private fun compareClaudeBoundaries(
        body: JsonObject,
        old: List<WireCacheBoundary>,
    ): Pair<List<WireCacheBoundary>, List<CacheBoundaryComparison>> {
        val boundaries = mutableListOf<WireCacheBoundary>()
        val oldPositions = old.map { it.coverage.prefixBlocks }.toSet()
        val checkpoints = mutableMapOf<Int, WireCacheBoundary>()
        var hash = digest("claude-prefix")
        var blocks = 0
        var bytes = 0
        var automaticTarget: WireCacheBoundary? = null
        fun extend(value: JsonElement, section: String = "message") {
            val encoded = value.canonical().toString()
            hash = digest("$hash:$section:$encoded")
            bytes += encoded.toByteArray(Charsets.UTF_8).size
        }
        fun block(value: JsonElement, path: String) {
            val objectValue = value as? JsonObject
            extend(objectValue?.let { JsonObject(it - "cache_control") } ?: value, path.substringBefore('['))
            blocks++
            val checkpoint = WireCacheBoundary(CacheBoundaryCoverage("$path.cache_control", blocks, bytes), hash)
            if (blocks in oldPositions) checkpoints[blocks] = checkpoint
            val type = (objectValue?.get("type") as? JsonPrimitive)?.contentOrNull
            if (!path.startsWith("messages") || type in setOf("text", "image", "document", "tool_use", "tool_result", "server_tool_use") ||
                type?.endsWith("_tool_use") == true || type?.endsWith("_tool_result") == true || value is JsonPrimitive) {
                automaticTarget = checkpoint
            }
            if (objectValue?.get("cache_control") is JsonObject && boundaries.size < 64) boundaries += checkpoint
        }
        for (field in listOf("tools", "system")) {
            (body[field] as? JsonArray)?.forEachIndexed { i, value -> block(value, "$field[$i]") }
        }
        (body["messages"] as? JsonArray)?.forEachIndexed { i, value ->
            val message = value as? JsonObject ?: return@forEachIndexed
            // Message metadata is included once, so appending content does not change its earlier prefix.
            extend(JsonObject(message - "content"))
            when (val content = message["content"]) {
                is JsonArray -> content.forEachIndexed { j, item -> block(item, "messages[$i].content[$j]") }
                null -> Unit
                else -> block(content, "messages[$i].content")
            }
        }
        if (body["cache_control"] is JsonObject && boundaries.size < 64) {
            automaticTarget?.let { target ->
                boundaries += target.copy(coverage = target.coverage.copy(path = "cache_control"))
            }
        }
        val comparisons = old.map { before ->
            val now = checkpoints[before.coverage.prefixBlocks]
            CacheBoundaryComparison(
                previousPath = before.coverage.path,
                previousPrefixBlocks = before.coverage.prefixBlocks,
                currentPrefixEndPath = now?.coverage?.path?.removeSuffix(".cache_control"),
                prefixChanged = now == null || before.hash != now.hash,
                currentBoundaryAtPrefix = boundaries.any { it.coverage.prefixBlocks == before.coverage.prefixBlocks },
            )
        }
        return boundaries to comparisons
    }

    @Synchronized
    fun clear() {
        previous.clear()
        aliases.clear()
    }
}

private fun JsonElement.canonical(): JsonElement = when (this) {
    is JsonObject -> JsonObject(toSortedMap().mapValues { it.value.canonical() })
    is JsonArray -> JsonArray(map { it.canonical() })
    else -> this
}

private val promptFields = listOf("tools", "system", "systemInstruction", "instructions", "messages", "input", "contents")
private val affinityFields = listOf("session_id", "x-client-request-id", "x-session-affinity", "x-session-id")

/** One instance per generation step, shared by retries and native continuations. */
class CacheRequestDiagnostics(
    private val tracker: CacheWireTracker,
    private val scope: String,
    private val report: (CacheRequestRecord) -> Unit,
) {
    val stepId: String = UUID.randomUUID().toString()
    private val sequence = AtomicInteger()
    var captureReasoning: Boolean = false

    fun begin(request: Request, body: JsonObject, provider: ProviderSetting, api: PromptCacheApi, params: TextGenerationParams,
              streaming: Boolean? = null): CacheRequestCall? =
        runCatching {
            val started = System.currentTimeMillis()
            val id = UUID.randomUUID().toString()
            val sections = linkedMapOf<String, WireSectionSize>()
            val items = ArrayList<WireItem>()
            val controls = ArrayList<String>()
            val ttls = linkedSetOf<String>()
            var controlsTruncated = false
            var controlCount = 0
            fun readControl(value: JsonElement, path: String) {
                val control = (value as? JsonObject)?.get("cache_control") as? JsonObject ?: return
                controlCount++
                if (controls.size >= 64) { controlsTruncated = true; return }
                controls += if (path.isEmpty()) "cache_control" else "$path.cache_control"
                val ttl = (control["ttl"] as? JsonPrimitive)?.contentOrNull
                ttls += when (ttl) { null -> "default"; "5m", "1h" -> ttl; else -> "custom" }
            }
            // The top-level automatic cache configuration also occupies a breakpoint slot.
            readControl(body, "")
            // Explicit Claude markers are legal on tools, system blocks and message content blocks.
            for (field in listOf("tools", "system")) {
                (body[field] as? JsonArray)?.forEachIndexed { i, v -> readControl(v, "$field[$i]") }
            }
            (body["messages"] as? JsonArray)?.forEachIndexed { i, message ->
                ((message as? JsonObject)?.get("content") as? JsonArray)?.forEachIndexed { j, v ->
                    readControl(v, "messages[$i].content[$j]")
                }
            }
            var truncated = false
            fun visit(value: JsonElement, path: String, depth: Int = 0) {
                if (depth > 32 || items.size >= 4096) {
                    truncated = true
                    return
                }
                when (value) {
                    is JsonArray -> {
                        items += WireItem("$path.begin", tracker.digest("array"))
                        value.forEachIndexed { i, v -> visit(v, "$path[$i]", depth + 1) }
                    }
                    is JsonObject -> value.toSortedMap().entries.forEachIndexed { i, (name, v) ->
                        // Unknown object keys can be caller-owned data; never persist them.
                        val safe = if (name in setOf("role", "content", "parts", "text", "type", "cache_control", "ttl")) name else "field$i"
                        if (items.size >= 4096) {
                            truncated = true
                            return@forEachIndexed
                        }
                        items += WireItem("$path.$safe.key", tracker.digest(name))
                        visit(v, "$path.$safe", depth + 1)
                    }
                    else -> items += WireItem(path, tracker.digest(value.toString()))
                }
            }
            promptFields.forEach { field -> body[field]?.let { value ->
                val before = items.size
                visit(value, field)
                sections[field] = WireSectionSize(items.size - before, value.toString().toByteArray(Charsets.UTF_8).size)
            } }
            // Exact whole-prompt comparison remains valid even when item traversal is capped.
            val prompt = JsonObject(body.filterKeys { it in promptFields }).canonical().toString()
            items += WireItem("prompt.end", tracker.digest(prompt))
            val headers = request.headers.toMultimap().mapKeys { it.key.lowercase() }.toSortedMap()
            val credential = tracker.digest(headers.filterKeys { it in setOf("authorization", "x-api-key", "x-goog-api-key") }.toString() +
                listOf("key", "api_key", "access_token").associateWith { request.url.queryParameterValues(it) }.toString())
            val routing = tracker.digest(headers.filterKeys { it in affinityFields }.toString() +
                listOf(body["prompt_cache_key"], body["promptCacheKey"]).toString())
            val configuration = tracker.digest(request.url.toString() + headers.toString() +
                JsonObject(body.filterKeys { it !in promptFields }).canonical().toString())
            val snapshot = CacheWireSnapshot(id, started, tracker.digest(body.canonical().toString()), tracker.digest(prompt),
                configuration, credential, routing, items, sections, truncated)
            val comparison = tracker.compare("$scope:$api", snapshot, body.takeIf { api == PromptCacheApi.CLAUDE })
            val policy = CacheRequestPolicy(
                api = api,
                claudeCachingEnabled = (provider as? ProviderSetting.Claude)?.promptCaching,
                claudeTtl = (provider as? ProviderSetting.Claude)?.promptCacheTtl?.name,
                cacheKeyMode = (provider as? ProviderSetting.OpenAI)?.let {
                    params.model.promptCacheKeyEnabled?.let { enabled -> if (enabled) "MODEL_ENABLED" else "MODEL_DISABLED" } ?: it.promptCacheKeyMode.name
                },
                cacheKeySent = listOf("prompt_cache_key", "promptCacheKey").any { (body[it] as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true },
                affinityMode = when (provider) {
                    is ProviderSetting.Claude -> provider.sessionAffinity.name
                    is ProviderSetting.OpenAI -> provider.sessionAffinity.name
                    else -> null
                },
                affinityHeadersSent = affinityFields.filter { request.header(it) != null },
                customPromptLayout = params.customBody.any { it.key in promptFields },
                cacheControlPaths = controls,
                automaticBoundaryStatus = when {
                    api != PromptCacheApi.CLAUDE -> "NOT_APPLICABLE"
                    (provider as? ProviderSetting.Claude)?.promptCaching != true -> "DISABLED"
                    params.customBody.any { it.key in setOf("messages", "system", "tools") } -> "CUSTOM_LAYOUT_SKIPPED"
                    controlCount == (if (body["cache_control"] is JsonObject) 1 else 0) -> "NO_ELIGIBLE_BOUNDARY"
                    else -> "APPLIED"
                },
                actualCacheTtls = ttls.toList(),
                cacheControlScanTruncated = controlsTruncated,
                cacheControlCount = controlCount,
                automaticCacheControlPresent = if (api == PromptCacheApi.CLAUDE) body["cache_control"] is JsonObject else null,
                cacheControlLimitExceeded = if (api == PromptCacheApi.CLAUDE) controlCount > 4 else null,
            )
            CacheRequestCall(id, stepId, sequence.incrementAndGet(), params.cacheAttempt, started, comparison, policy, report,
                if (captureReasoning) ReasoningCapture(body, params,
                    streaming ?: ((body["stream"] as? JsonPrimitive)?.booleanOrNull == true || request.url.encodedPath.contains(":streamGenerateContent")),
                    secrets = listOfNotNull(request.header("Authorization"), request.header("Authorization")?.substringAfter(' '),
                        request.header("x-api-key"), request.header("x-goog-api-key")) +
                        listOf("key", "api_key", "access_token").flatMap { request.url.queryParameterValues(it).filterNotNull() }) else null)
        }.getOrNull()

    companion object { internal val processId: String = UUID.randomUUID().toString() }
}

class CacheRequestCall internal constructor(
    private val id: String,
    private val stepId: String,
    private val index: Int,
    private val attempt: Int,
    private val started: Long,
    private val comparison: CacheWireComparison,
    private val policy: CacheRequestPolicy,
    private val report: (CacheRequestRecord) -> Unit,
    private val reasoning: ReasoningCapture? = null,
) {
    private val monotonicStart = System.nanoTime()
    private var finished = false
    private var usage: TokenUsage? = null
    private var status: Int? = null
    private var serverId: String? = null

    @Synchronized
    fun response(response: Response) {
        status = response.code
        // Strict identifiers only: never copy arbitrary response headers into exported logs.
        serverId = listOf("x-request-id", "request-id", "x-amzn-requestid").firstNotNullOfOrNull { response.header(it) }
            ?.takeIf { it.length <= 200 && it.matches(Regex("[A-Za-z0-9_.:-]+")) }
    }

    @Synchronized
    fun usage(value: TokenUsage?) { if (value != null) usage = usage.merge(value).copy(provider = null, model = null) }

    @Synchronized
    fun wireEvent(data: String, event: String? = null, id: String? = null) {
        if (!finished) runCatching { reasoning?.wire(data, event, id) }
    }

    @Synchronized
    fun message(message: me.rerere.ai.ui.UIMessage) {
        if (!finished) runCatching { reasoning?.message(message) }
    }

    @Synchronized
    fun chunks(chunks: Iterable<StreamChunk>) {
        chunks.filterIsInstance<StreamChunk.Usage>().forEach { usage(it.usage) }
        if (!finished) runCatching { reasoning?.chunks(chunks) }
    }

    @Synchronized
    fun finish(outcome: CacheRequestOutcome, error: Throwable? = null) {
        if (finished) return
        finished = true
        runCatching {
            report(CacheRequestRecord(id, stepId, CacheRequestDiagnostics.processId, index, attempt, started,
                (System.nanoTime() - monotonicStart) / 1_000_000, outcome, status, serverId, error?.javaClass?.simpleName,
                usage, assessCacheRead(outcome, usage, comparison), comparison, policy, reasoning?.snapshot()))
        }
    }
}

@Suppress("UNUSED_PARAMETER")
fun assessCacheRead(outcome: CacheRequestOutcome, usage: TokenUsage?, comparison: CacheWireComparison): CacheReadAssessment = when {
    outcome == CacheRequestOutcome.FAILED -> CacheReadAssessment.REQUEST_FAILED
    outcome == CacheRequestOutcome.CANCELLED -> CacheReadAssessment.REQUEST_CANCELLED
    usage == null -> CacheReadAssessment.USAGE_NOT_REPORTED
    usage.cacheUsageReported != true -> CacheReadAssessment.CACHE_USAGE_NOT_REPORTED
    usage.cacheReadReported == false -> CacheReadAssessment.CACHE_READ_NOT_REPORTED
    usage.cacheReadTokens > 0 -> CacheReadAssessment.HIT
    else -> CacheReadAssessment.NO_READ
}

internal suspend fun <T> CacheRequestCall?.observe(block: suspend () -> T): T = try {
    block().also { this?.finish(CacheRequestOutcome.SUCCESS) }
} catch (error: Throwable) {
    this?.finish(if (error is CancellationException) CacheRequestOutcome.CANCELLED else CacheRequestOutcome.FAILED, error)
    throw error
}
