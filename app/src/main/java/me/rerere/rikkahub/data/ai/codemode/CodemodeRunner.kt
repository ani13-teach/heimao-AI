package me.rerere.rikkahub.data.ai.codemode

import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.ToolCheckpointException
import me.rerere.rikkahub.data.ai.withToolCheckpoint
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.validateToolArguments
import me.rerere.rikkahub.data.ai.tools.normalizeWorkspaceToolArguments
import me.rerere.ai.ui.*
import me.rerere.rikkahub.utils.JsonInstant

internal data class CodemodeResult(val output: List<UIMessagePart>, val execution: CodemodeExecution)

/** Checkpoint callbacks only persist; onProgress publishes on the caller, never during cleanup. */
internal class CodemodeRunner(
    private val createVm: suspend (Long) -> CodemodeVm,
    private val invoke: suspend (Tool, JsonElement, String) -> List<UIMessagePart>,
    private val checkpoint: suspend (CodemodeExecution) -> Unit,
    private val observeTool: suspend (String, JsonElement, String, suspend () -> JsonElement) -> JsonElement =
        { _, _, _, execute -> execute() },
    private val onFinished: suspend (CodemodeResult) -> Unit = { checkpoint(it.execution) },
    private val onProgress: suspend () -> Unit = {},
) {
    private data class Request(val id: Int, val name: String, val args: JsonElement, val global: Boolean)
    private data class Completion(
        val request: Request, val result: Result<JsonElement>, val saved: CompletableDeferred<Unit>,
        val images: List<UIMessagePart.Image> = emptyList(),
    )

    suspend fun run(source: String, tools: List<Tool>, parentId: String): CodemodeResult {
        val parsed = parseCodemodeSource(source)
        val available = callableCodemodeTools(tools)
        var trace = CodemodeExecution(startedAt = System.currentTimeMillis())
        val output = mutableListOf<UIMessagePart>()
        var outputChars = 0
        fun append(part: UIMessagePart, chars: Int) {
            require(output.size < 1000 && outputChars + chars <= 256 * 1024) { "Script output limit exceeded" }
            outputChars += chars
            output += part
        }
        suspend fun save(next: CodemodeExecution, publish: Boolean = true) {
            trace = next
            withToolCheckpoint {
                checkpoint(trace)
                if (publish) onProgress()
            }
        }
        suspend fun completed(item: Completion, publish: Boolean = true) {
            val id = "$parentId:${item.request.id}"
            val rendered = item.result.getOrNull()?.toString().orEmpty()
            save(trace.copy(operations = trace.operations.map { operation ->
                if (operation.id != id) operation else operation.copy(
                    status = if (item.result.isSuccess) CodemodeStatus.SUCCEEDED else CodemodeStatus.FAILED,
                    finishedAt = System.currentTimeMillis(),
                    result = item.result.getOrNull()?.let { if (rendered.length > CODEMODE_PREVIEW_CHARS) JsonPrimitive(rendered.take(CODEMODE_PREVIEW_CHARS)) else it },
                    previewTruncated = operation.previewTruncated || rendered.length > CODEMODE_PREVIEW_CHARS,
                    error = item.result.exceptionOrNull()?.message?.take(4096),
                )
            }), publish)
            item.images.forEach { append(it, 0) }
            item.saved.complete(Unit)
        }
        fun resultOutput(): List<UIMessagePart> = if (trace.status == CodemodeStatus.SUCCEEDED) {
            limitCodemodeOutput(output, parsed.maxOutputChars)
        } else recoverCodemodeOutput(output, trace, parsed.maxOutputChars)
        suspend fun finish(status: CodemodeStatus, error: String? = null, publish: Boolean = true) {
            trace = trace.copy(status = status, finishedAt = System.currentTimeMillis(), error = error?.take(4096),
                operations = trace.operations.map {
                    if (it.status != CodemodeStatus.RUNNING) it else it.copy(
                        status = CodemodeStatus.CANCELLED, finishedAt = System.currentTimeMillis(),
                        error = "Unawaited or interrupted operation; completed side effects remain",
                    )
                })
            withToolCheckpoint {
                onFinished(CodemodeResult(resultOutput(), trace))
                if (publish) onProgress()
            }
        }
        save(trace)
        var vm: CodemodeVm? = null
        val completions = Channel<Completion>(Channel.UNLIMITED)
        try {
            withTimeout(parsed.timeoutMs) {
                workers.withPermit {
                    vm = createVm(parsed.timeoutMs)
                    try { coroutineScope {
                        currentCoroutineContext().ensureActive()
                        val requests = Channel<Request>(128)
                        val scheduler = launch {
                            suspend fun execute(request: Request) {
                                var images = emptyList<UIMessagePart.Image>()
                                val result = try {
                                    Result.success(if (request.global) helper(request.name, request.args, available) else
                                        observeTool(request.name, request.args, "$parentId:${request.id}") {
                                        val definition = available.find { it.name == request.name }
                                            ?: error("Tool ${request.name} is unavailable")
                                        val arguments = normalizeWorkspaceToolArguments(definition.name, request.args)
                                        validateToolArguments(arguments, definition.parameters() as? InputSchema.Obj)?.let { error(it) }
                                        check(!definition.needsApproval(arguments)) {
                                            "Tool ${request.name} requires approval. Call it through its ordinary tool entry."
                                        }
                                        val parts = invoke(definition, arguments, "$parentId:${request.id}")
                                        val value = codemodeValue(parts)
                                        // File tools can return image URIs; retain model-visible images outside the JS value.
                                        images = parts.filterIsInstance<UIMessagePart.Image>()
                                        value
                                    })
                                } catch (error: CancellationException) {
                                    currentCoroutineContext().ensureActive()
                                    Result.failure(error)
                                } catch (error: Exception) {
                                    if (error is ToolCheckpointException) throw error
                                    Result.failure(error)
                                }
                                val saved = CompletableDeferred<Unit>()
                                completions.send(Completion(request, result, saved, images))
                                saved.await()
                            }
                            val permits = Semaphore(4)
                            val reads = mutableListOf<Job>()
                            for (request in requests) {
                                val parallel = request.global || available.find { it.name == request.name }?.supportsParallelCalls == true
                                if (parallel) {
                                    permits.acquire()
                                    reads.removeAll { it.isCompleted }
                                    reads += launch { try { execute(request) } finally { permits.release() } }
                                } else {
                                    reads.joinAll()
                                    reads.clear()
                                    execute(request)
                                }
                            }
                        }
                        val active = mutableSetOf<Int>()
                        var packet = Json.parseToJsonElement(vm!!.start(codemodeCatalog(available).toString(), parsed.code)).jsonObject
                        var finished = false
                        var scriptError: String? = null
                        try {
                            while (!finished) {
                                currentCoroutineContext().ensureActive()
                                for (event in packet["events"]!!.jsonArray) {
                                    val e = event.jsonObject
                                    when (e["kind"]!!.jsonPrimitive.content) {
                                        "call", "global" -> {
                                            val request = Request(e["a"]!!.jsonPrimitive.int, e["b"]!!.jsonPrimitive.content,
                                                e["c"]?.jsonPrimitive?.contentOrNull?.let { Json.parseToJsonElement(it) } ?: JsonObject(emptyMap()),
                                                e["kind"]!!.jsonPrimitive.content == "global")
                                            require(active.add(request.id) && trace.operations.size < 128) { "Too many or duplicate tool calls" }
                                            val args = request.args.toString()
                                            save(trace.copy(operations = trace.operations + CodemodeOperation(
                                                id = "$parentId:${request.id}", toolName = request.name,
                                                arguments = if (args.length > CODEMODE_PREVIEW_CHARS) JsonPrimitive(args.take(CODEMODE_PREVIEW_CHARS)) else request.args,
                                                previewTruncated = args.length > CODEMODE_PREVIEW_CHARS,
                                                startedAt = System.currentTimeMillis(),
                                            )))
                                            requests.send(request)
                                        }
                                        "output" -> {
                                            val data = e["b"]!!.jsonPrimitive.content
                                            if (e["a"]!!.jsonPrimitive.content == "image") {
                                                append(UIMessagePart.Image("data:${e["c"]!!.jsonPrimitive.content};base64,$data"), data.length)
                                            } else append(UIMessagePart.Text(data), data.length)
                                        }
                                        "done" -> {
                                            finished = true
                                            if (e["a"]!!.jsonPrimitive.boolean) {
                                                e["b"]?.jsonPrimitive?.contentOrNull?.let {
                                                    val value = Json.parseToJsonElement(it)
                                                    val text = if (value is JsonPrimitive && value.isString) value.content else value.toString()
                                                    append(UIMessagePart.Text(text), text.length)
                                                }
                                            } else scriptError = e["b"]?.jsonPrimitive?.contentOrNull?.let { raw ->
                                                runCatching { Json.parseToJsonElement(raw).jsonObject.let { it["stack"] ?: it["message"] }?.jsonPrimitive?.content }.getOrNull() ?: raw
                                            } ?: "Script failed"
                                        }
                                        "crash" -> { finished = true; scriptError = e["a"]!!.jsonPrimitive.content }
                                    }
                                }
                                if (finished) break
                                val ready = completions.tryReceive().getOrNull()
                                if (ready != null) {
                                    (ready.result.exceptionOrNull() as? CancellationException)?.let { throw it }
                                    completed(ready)
                                    active.remove(ready.request.id)
                                    packet = Json.parseToJsonElement(vm!!.deliver(ready.request.id, ready.result.isSuccess,
                                        ready.result.fold({ it.toString() }, { it.message ?: it.javaClass.simpleName }))).jsonObject
                                } else if (packet["pending"]?.jsonPrimitive?.booleanOrNull == true) {
                                    yield()
                                    packet = Json.parseToJsonElement(vm!!.pump()).jsonObject
                                } else {
                                    check(active.isNotEmpty()) { "Script stalled without pending calls" }
                                    val item = completions.receive()
                                    (item.result.exceptionOrNull() as? CancellationException)?.let { throw it }
                                    completed(item)
                                    active.remove(item.request.id)
                                    packet = Json.parseToJsonElement(vm!!.deliver(item.request.id, item.result.isSuccess,
                                        item.result.fold({ it.toString() }, { it.message ?: it.javaClass.simpleName }))).jsonObject
                                }
                            }
                        } finally {
                            withContext(NonCancellable) {
                                scheduler.cancelAndJoin()
                                requests.close()
                                // Preserve completed calls even when the script did not await them.
                                while (true) completed(completions.tryReceive().getOrNull() ?: break, publish = false)
                            }
                        }
                        if (scriptError != null) {
                            append(UIMessagePart.Text("Script failed: $scriptError"), scriptError.length + 15)
                            finish(CodemodeStatus.FAILED, scriptError)
                        } else finish(CodemodeStatus.SUCCEEDED)
                    } } finally {
                        val closing = vm
                        vm = null
                        closing?.close()
                    }
                }
            }
        } catch (error: TimeoutCancellationException) {
            vm?.interrupt()
            output += UIMessagePart.Text("Script timed out. Completed side effects remain; inspect results before retrying.")
            withContext(NonCancellable) { finish(CodemodeStatus.FAILED, "Execution timed out", publish = false) }
        } catch (error: CancellationException) {
            vm?.interrupt()
            output += UIMessagePart.Text("Script cancelled. Completed side effects remain; inspect results before retrying.")
            withContext(NonCancellable) { finish(CodemodeStatus.CANCELLED, "Execution cancelled", publish = false) }
            throw error
        } catch (error: Exception) {
            if (error is ToolCheckpointException) throw error
            output += UIMessagePart.Text("Script failed: ${error.message?.take(4096) ?: error.javaClass.simpleName}")
            withContext(NonCancellable) { finish(CodemodeStatus.FAILED, error.message ?: error.javaClass.simpleName, publish = false) }
        } finally {
            vm?.close()
            completions.close()
        }
        return CodemodeResult(resultOutput(), trace)
    }

    companion object { private val workers = Semaphore(2) }
}

internal fun codemodeValue(parts: List<UIMessagePart>): JsonElement {
    val value = if (parts.size == 1 && parts.single() is UIMessagePart.Text) {
        val text = (parts.single() as UIMessagePart.Text).text
        require(text.length <= CODEMODE_MAX_RESULT_CHARS) { "Tool result exceeds 4 Mi characters; request a smaller page" }
        runCatching { Json.parseToJsonElement(text) }.getOrNull()?.takeIf(::isStandardJson) ?: JsonPrimitive(text)
    } else JsonInstant.encodeToJsonElement(parts)
    require(value.toString().length <= CODEMODE_MAX_RESULT_CHARS) { "Tool result exceeds 4 Mi characters; request a smaller page" }
    return value
}

private val jsonNumber = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

// Kotlin's element parser accepts bare literals such as saved/NaN; JSON.parse in the VM rejects them.
private fun isStandardJson(value: JsonElement): Boolean = when (value) {
    is JsonObject -> value.values.all(::isStandardJson)
    is JsonArray -> value.all(::isStandardJson)
    is JsonPrimitive -> value.isString || value is JsonNull || value.booleanOrNull != null || jsonNumber.matches(value.content)
}

private fun helper(name: String, args: JsonElement, tools: List<Tool>): JsonElement {
    require(name == "api") { "Unknown Codemode helper $name; use api()" }
    return lookupCodemodeApi(args, tools)
}

/** Reserve space for every completed result even when earlier script output fills its budget. */
internal fun recoverCodemodeOutput(
    output: List<UIMessagePart>, execution: CodemodeExecution, maxChars: Int,
): List<UIMessagePart> {
    val successes = execution.operations.filter { it.status == CodemodeStatus.SUCCEEDED && it.result != null }
    if (successes.isEmpty()) return limitCodemodeOutput(output, maxChars)
    val header = "Recovered tool results. Use completed results; retry only failed independent reads.\n"
    val skeleton = execution.operations.map { operation -> buildJsonObject {
        put("id", operation.id)
        put("tool", operation.toolName.take(160))
        put("status", operation.status.name)
        operation.error?.let { put("error", it.take(256)) }
        if (operation in successes) {
            put("result", "")
            put("resultTruncated", false)
        }
    } }
    val recoveryBudget = if (output.any { it is UIMessagePart.Text }) maxChars * 3 / 4 else maxChars
    val perResult = ((recoveryBudget - header.length - JsonArray(skeleton).toString().length) / successes.size).coerceAtLeast(0)
    val recovered = execution.operations.zip(skeleton).map { (operation, fields) ->
        if (operation !in successes) fields else {
            val value = requireNotNull(operation.result)
            val rendered = value.toString()
            var excerpt: JsonElement = value
            if (rendered.length > perResult + 2) {
                // JSON escaping also counts toward the output budget.
                var low = 0
                var high = minOf(rendered.length, perResult)
                while (low < high) {
                    val middle = (low + high + 1) / 2
                    if (JsonPrimitive(rendered.take(middle)).toString().length <= perResult + 2) low = middle else high = middle - 1
                }
                excerpt = JsonPrimitive(rendered.take(low))
            }
            JsonObject(fields + mapOf(
                "result" to excerpt,
                "resultTruncated" to JsonPrimitive(operation.previewTruncated || rendered.length > perResult + 2),
            ))
        }
    }
    val recovery = header + JsonArray(recovered).toString()
    val recoveryParts = limitCodemodeOutput(listOf(UIMessagePart.Text(recovery)), recoveryBudget)
    val used = recoveryParts.filterIsInstance<UIMessagePart.Text>().sumOf { it.text.length }
    // Keep script output first, with recovery space reserved before trimming it.
    val scriptParts = if (maxChars > used && output.isNotEmpty()) limitCodemodeOutput(output, maxChars - used)
        else output.filterNot { it is UIMessagePart.Text }
    return scriptParts + recoveryParts
}

internal fun limitCodemodeOutput(parts: List<UIMessagePart>, maxChars: Int): List<UIMessagePart> {
    var remaining = maxChars
    var truncated = false
    val result = buildList {
        parts.forEach { part ->
            if (part is UIMessagePart.Text) {
                if (part.text.length > remaining) truncated = true
                if (remaining > 0) add(part.copy(text = part.text.take(remaining)))
                remaining = (remaining - part.text.length).coerceAtLeast(0)
            } else add(part)
        }
    }
    return if (truncated) result + UIMessagePart.Text("[Codemode output truncated; return fewer fields or aggregate the data.]") else result.ifEmpty { listOf(UIMessagePart.Text("Script completed with no output")) }
}
