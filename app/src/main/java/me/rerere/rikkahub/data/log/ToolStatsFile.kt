package me.rerere.rikkahub.data.log

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Persist only minute aggregates, without IDs, arguments, or return values. */
internal class ToolStatsFile(private val file: File) {
    @Serializable
    private data class Bucket(val minute: Long, val tools: MutableMap<String, ToolCounters> = mutableMapOf())

    private val pending = mutableMapOf<Long, Bucket>()

    @Synchronized
    fun add(name: String, ms: Long, failure: ToolFailureStage?, timing: McpTiming?, now: Long) {
        val minute = now / 60_000
        pending.getOrPut(minute) { Bucket(minute) }.tools.getOrPut(name) { ToolCounters() }.add(ms, failure, timing)
    }

    @Synchronized
    fun flush() {
        if (pending.isEmpty()) return
        runCatching {
            file.parentFile?.mkdirs()
            file.appendText(encode(pending.values))
        }
        pending.clear()
    }

    @Synchronized
    fun summary(now: Long): List<ToolStatistics> {
        val totals = mutableMapOf<String, ToolCounters>()
        forEachBucket(now) { bucket ->
            bucket.tools.forEach { (name, counts) -> totals.getOrPut(name) { ToolCounters() }.merge(counts) }
        }
        return totals.mapNotNull { (name, counts) -> counts.summary(name) }
            .sortedWith(compareByDescending<ToolStatistics> { it.failures }.thenByDescending { it.calls }.thenBy { it.toolName })
    }

    @Synchronized
    fun prune(now: Long) {
        if (!file.isFile) return
        val compact = mutableMapOf<Long, Bucket>()
        runCatching {
            readBuckets(now) { bucket ->
                val tools = compact.getOrPut(bucket.minute) { Bucket(bucket.minute) }.tools
                bucket.tools.forEach { (name, counts) -> tools.getOrPut(name) { ToolCounters() }.merge(counts) }
            }
            val temp = File(file.parentFile, file.name + ".tmp")
            temp.writeText(encode(compact.values))
            if (!temp.renameTo(file)) temp.delete()
        }
    }

    private fun forEachBucket(now: Long, consume: (Bucket) -> Unit) {
        runCatching { readBuckets(now, consume) }
        pending.values.forEach(consume)
    }

    private fun readBuckets(now: Long, consume: (Bucket) -> Unit) {
        if (!file.isFile) return
        file.forEachLine { line ->
            val bucket = runCatching { Json.decodeFromString<Bucket>(line) }.getOrNull() ?: return@forEachLine
            if (now - bucket.minute * 60_000 < ChatLogStore.RETENTION_MILLIS) consume(bucket)
        }
    }

    private fun encode(buckets: Collection<Bucket>) = buildString {
        buckets.forEach { appendLine(Json.encodeToString(it)) }
    }

    @Synchronized
    fun clear() {
        pending.clear()
        runCatching { file.delete() }
    }
}
