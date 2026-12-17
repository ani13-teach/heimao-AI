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
    val promptContentChanged: Boolean? = null,
    val cacheControlChanged: Boolean? = null,
    val toolDefinitionsChanged: Boolean? = null,
    val toolHistoryChanged: Boolean? = null,
    val toolChoiceChanged: Boolean? = null,
    val assistantSettingsChanged: Boolean? = null,
)

@Serializable
data class SuccessfulCacheReference(
    val comparison: CacheWireComparison,
    val completedAt: Long,
    val elapsedSinceCompletionMillis: Long,
    val cacheReadTokens: Int,
    val cacheWriteTokens: Int,
)

@Serializable
data class CacheRequestPolicy(
    val api: PromptCacheApi,
    val claudeCachingEnabled: Boolean? = null,
    val claudeTtl: String? = null,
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
    val successfulCacheReference: SuccessfulCacheReference? = null,
    val responseModel: String? = null,
    val usageEvents: List<CacheUsageEvent> = emptyList(),
    val usageEventCount: Int = 0,
    val usageEventsTruncated: Boolean = false,
    val assistantContext: CacheAssistantContext? = null,
    val tools: CacheToolTrace? = null,
    val usageObservation: CacheUsageObservation? = null,
    val toolWireEvents: List<CacheToolWireEvent> = emptyList(),
    val toolWireEventCount: Int = 0,
    val toolWireEventsTruncated: Boolean = false,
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
    val promptContent: String,
    val cacheControl: String?,
    val cacheBoundaries: List<WireCacheBoundary> = emptyList(),
    val tools: CacheToolSnapshot? = null,
    val assistantSettings: String? = null,
)

internal data class CacheWireObservation(
    val snapshot: CacheWireSnapshot,
    val comparison: CacheWireComparison,
    val successfulCacheReference: SuccessfulCacheReference?,
    val epoch: Long,
    val previousTools: CacheToolSnapshot? = null,
)

private data class SuccessfulCacheSnapshot(
    val snapshot: CacheWireSnapshot,
    val completedAt: Long,
    val cacheReadTokens: Int,
    val cacheWriteTokens: Int,
)

/** Keyed digests remain process-local. Only comparisons and structural sizes leave this class. */
class CacheWireTracker(private val maxEntries: Int = 64) {
    private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "HmacSHA256")
    private val previous = object : LinkedHashMap<String, CacheWireSnapshot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheWireSnapshot>) = size > maxEntries
    }
    private val successful = object : LinkedHashMap<String, SuccessfulCacheSnapshot>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, SuccessfulCacheSnapshot>) = size > maxEntries
    }
    private var epoch = 0L
    private val aliases = object : LinkedHashMap<String, String>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>) = size > 128
    }
    init { require(maxEntries > 0) }

    internal fun digest(text: String): String = Mac.getInstance("HmacSHA256").run {
        init(key)
        doFinal(text.toByteArray(Charsets.UTF_8)).promptCacheHex()
    }

    @Synchronized
    internal fun observe(scope: String, current: CacheWireSnapshot, claudeBody: JsonObject? = null): CacheWireObservation {
        val old = previous[scope]
        val (boundaries, boundaryComparisons) = if (claudeBody != null) {
            compareClaudeBoundaries(claudeBody, old?.cacheBoundaries.orEmpty())
        } else emptyList<WireCacheBoundary>() to emptyList<CacheBoundaryComparison>()
        val snapshot = current.copy(cacheBoundaries = boundaries)
        previous[scope] = snapshot
        val reference = successful["$scope:${current.credential}"]?.let { success ->
            val comparisons = when {
                success.snapshot.requestId == old?.requestId -> boundaryComparisons
                claudeBody != null -> compareClaudeBoundaries(claudeBody, success.snapshot.cacheBoundaries).second
                else -> emptyList()
            }
            SuccessfulCacheReference(
                comparison(success.snapshot, current, boundaries, comparisons), success.completedAt,
                (current.startedAt - success.completedAt).coerceAtLeast(0), success.cacheReadTokens, success.cacheWriteTokens,
            )
        }
        return CacheWireObservation(snapshot, comparison(old, current, boundaries, boundaryComparisons), reference, epoch, old?.tools)
    }

    @Synchronized
    internal fun complete(scope: String, observation: CacheWireObservation, outcome: CacheRequestOutcome,
                          usage: TokenUsage?, completedAt: Long) {
        if (observation.epoch != epoch || outcome != CacheRequestOutcome.SUCCESS || usage?.cacheUsageReported != true ||
            (usage.cacheReadTokens <= 0 && usage.cacheWriteTokens <= 0)) return
        val snapshot = observation.snapshot
        val key = "$scope:${snapshot.credential}"
        // A slower, older request must not replace evidence from a newer successful request.
        if ((successful[key]?.snapshot?.startedAt ?: Long.MIN_VALUE) > snapshot.startedAt) return
        successful[key] = SuccessfulCacheSnapshot(snapshot, completedAt, usage.cacheReadTokens, usage.cacheWriteTokens)
    }

    private fun comparison(old: CacheWireSnapshot?, current: CacheWireSnapshot,
                           boundaries: List<WireCacheBoundary>, boundaryComparisons: List<CacheBoundaryComparison>): CacheWireComparison {
        val prefix = old?.items?.zip(current.items)?.takeWhile { (a, b) -> a == b }?.size
        return CacheWireComparison(
            toolDefinitionsChanged = old?.tools?.let { it.definitionsHash != current.tools?.definitionsHash },
            toolHistoryChanged = old?.tools?.let { it.historyHash != current.tools?.historyHash },
            toolChoiceChanged = old?.tools?.let { it.choiceHash != current.tools?.choiceHash },
            assistantSettingsChanged = old?.assistantSettings?.let { it != current.assistantSettings },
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
            firstChangedPath = if (old != null && old.promptContent != current.promptContent) {
                current.items.getOrNull(prefix ?: 0)?.path ?: old.items.getOrNull(prefix ?: 0)?.path
            } else null,
            previousPromptItems = old?.items?.size,
            promptItems = current.items.size,
            prefixComparisonTruncated = current.truncated || old?.truncated == true,
            sections = current.sections,
            cacheBoundaries = boundaries.map { it.coverage },
            previousCacheBoundaries = boundaryComparisons,
            promptContentChanged = old?.let { it.promptContent != current.promptContent },
            cacheControlChanged = if (current.cacheControl != null) old?.let { it.cacheControl != current.cacheControl } else null,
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
        successful.clear()
        epoch++
        aliases.clear()
    }
}

private fun JsonObject.withoutClaudeCacheControls(): JsonObject {
    fun strip(value: JsonElement): JsonElement = (value as? JsonObject)?.let { JsonObject(it - "cache_control") } ?: value
    return JsonObject(mapValues { (field, value) ->
        when (field) {
            "tools", "system" -> (value as? JsonArray)?.let { JsonArray(it.map(::strip)) } ?: value
            "messages" -> (value as? JsonArray)?.let { messages -> JsonArray(messages.map { value ->
                val message = value as? JsonObject
                val content = message?.get("content") as? JsonArray
                if (message != null && content != null) JsonObject(message + ("content" to JsonArray(content.map(::strip)))) else value
            }) } ?: value
            else -> value
        }
    } - "cache_control")
}

private fun JsonElement.canonical(): JsonElement = when (this) {
    is JsonObject -> JsonObject(toSortedMap().mapValues { it.value.canonical() })
    is JsonArray -> JsonArray(map { it.canonical() })
    else -> this
}

private val promptFields = listOf("tools", "system", "systemInstruction", "instructions", "messages", "input", "contents")
private val affinityFields = listOf("session_id", "session-id", "x-client-request-id", "x-session-affinity", "x-session-id")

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
            val controlValues = linkedMapOf<String, JsonElement>()
            fun readControl(value: JsonElement, path: String) {
                val control = (value as? JsonObject)?.get("cache_control") as? JsonObject ?: return
                controlCount++
                controlValues[path] = control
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
            // Strip only protocol-level Claude markers; identically named tool input keys remain content.
            val contentBody = if (api == PromptCacheApi.CLAUDE) body.withoutClaudeCacheControls() else body
            promptFields.forEach { field -> contentBody[field]?.let { value ->
                val before = items.size
                visit(value, field)
                sections[field] = WireSectionSize(items.size - before, body[field].toString().toByteArray(Charsets.UTF_8).size)
            } }
            // Exact whole-prompt comparison remains valid even when item traversal is capped.
            val prompt = JsonObject(body.filterKeys { it in promptFields }).canonical().toString()
            val content = JsonObject(contentBody.filterKeys { it in promptFields }).canonical().toString()
            items += WireItem("prompt.end", tracker.digest(content))
            val headers = request.headers.toMultimap().mapKeys { it.key.lowercase() }.toSortedMap()
            val credential = tracker.digest(headers.filterKeys { it in setOf("authorization", "x-api-key", "x-goog-api-key") }.toString() +
                listOf("key", "api_key", "access_token").associateWith { request.url.queryParameterValues(it) }.toString())
            val routing = tracker.digest(headers.filterKeys { it in affinityFields }.toString() +
                listOf(body["prompt_cache_key"], body["promptCacheKey"]).toString())
            val configuration = tracker.digest(request.url.toString() + headers.toString() +
                JsonObject(body.filterKeys { it !in promptFields }).canonical().toString())
            val secrets = listOfNotNull(request.header("Authorization"), request.header("Authorization")?.substringAfter(' '),
                request.header("x-api-key"), request.header("x-goog-api-key")) +
                listOf("key", "api_key", "access_token").flatMap { request.url.queryParameterValues(it).filterNotNull() }
            fun safeLabel(value: String): String {
                val redacted = secrets.filter { it.isNotEmpty() }.fold(value) { text, secret -> text.replace(secret, "[REDACTED]") }
                return if (redacted.length <= 200 && redacted.matches(Regex("[A-Za-z0-9_.:/@+\\-]+"))) redacted else "[REDACTED]"
            }
            val toolSnapshot = captureCacheTools(contentBody, params, tracker, ::safeLabel)
            val snapshot = CacheWireSnapshot(id, started, tracker.digest(body.canonical().toString()), tracker.digest(prompt),
                configuration, credential, routing, items, sections, truncated, tracker.digest(content),
                if (api == PromptCacheApi.CLAUDE) tracker.digest(JsonObject(controlValues).canonical().toString()) else null,
                tools = toolSnapshot, assistantSettings = params.cacheAssistantContext?.let {
                    tracker.digest(Json.encodeToString(CacheAssistantContext.serializer(), it) + params.cacheAssistantSettingsSource.orEmpty())
                })
            val observationScope = "$scope:$api"
            val observation = tracker.observe(observationScope, snapshot, body.takeIf { api == PromptCacheApi.CLAUDE })
            val policy = CacheRequestPolicy(
                api = api,
                claudeCachingEnabled = (provider as? ProviderSetting.Claude)?.promptCaching,
                claudeTtl = (provider as? ProviderSetting.Claude)?.promptCacheTtl?.name,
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
            val toolTrace = toolSnapshot.trace(observation.previousTools)
            CacheRequestCall(id, stepId, sequence.incrementAndGet(), params.cacheAttempt, started, observation.comparison, policy, report,
                if (captureReasoning) ReasoningCapture(body, params,
                    streaming ?: ((body["stream"] as? JsonPrimitive)?.booleanOrNull == true || request.url.encodedPath.contains(":streamGenerateContent")),
                    secrets = secrets) else null,
                assistantContext = params.cacheAssistantContext, toolTrace = toolTrace,
                responseTools = CacheResponseToolCapture(::safeLabel),
                evidence = CacheUsageEvidence(api, secrets), successfulCacheReference = observation.successfulCacheReference,
                completed = { outcome, usage, completedAt -> tracker.complete(observationScope, observation, outcome, usage, completedAt) })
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
    private val evidence: CacheUsageEvidence,
    private val successfulCacheReference: SuccessfulCacheReference?,
    private val assistantContext: CacheAssistantContext?,
    private val toolTrace: CacheToolTrace,
    private val responseTools: CacheResponseToolCapture,
    private val completed: (CacheRequestOutcome, TokenUsage?, Long) -> Unit,
) {
    private val monotonicStart = System.nanoTime()
    private val wireAliasSalt = UUID.randomUUID().toString()
    private val toolWireEvidence = CacheToolWireEvidence { value ->
        // Correlate within this request without retaining service-provided identifiers.
        UUID.nameUUIDFromBytes((wireAliasSalt + value).toByteArray(Charsets.UTF_8)).toString()
    }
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
        if (!finished) {
            runCatching { evidence.wire(data, event) }
            if (policy.api == PromptCacheApi.GEMINI) runCatching { toolWireEvidence.wire(data) }
            runCatching { reasoning?.wire(data, event, id) }
        }
    }

    @Synchronized
    fun message(message: me.rerere.ai.ui.UIMessage) {
        if (!finished) {
            runCatching { reasoning?.message(message) }
            runCatching { responseTools.message(message) }
        }
    }

    @Synchronized
    fun chunks(chunks: Iterable<StreamChunk>) {
        chunks.filterIsInstance<StreamChunk.Usage>().forEach { usage(it.usage) }
        if (!finished) {
            runCatching { reasoning?.chunks(chunks) }
            runCatching { responseTools.chunks(chunks) }
        }
    }

    @Synchronized
    fun finish(outcome: CacheRequestOutcome, error: Throwable? = null) {
        if (finished) return
        finished = true
        val durationMillis = (System.nanoTime() - monotonicStart) / 1_000_000
        runCatching { completed(outcome, usage, started + durationMillis) }
        runCatching {
            report(CacheRequestRecord(id, stepId, CacheRequestDiagnostics.processId, index, attempt, started,
                durationMillis, outcome, status, serverId, error?.javaClass?.simpleName,
                usage, assessCacheRead(outcome, usage, comparison), comparison, policy, reasoning?.snapshot(),
                successfulCacheReference, evidence.responseModel, evidence.events(), evidence.eventCount, evidence.eventCount > 64,
                assistantContext, responseTools.finish(toolTrace), evidence.observation(),
                toolWireEvidence.events(), toolWireEvidence.count, toolWireEvidence.count > 128))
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
