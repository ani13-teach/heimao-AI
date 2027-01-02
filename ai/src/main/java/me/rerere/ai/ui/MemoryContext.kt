package me.rerere.ai.ui

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class MemoryContextEntry(val id: Int, val content: String)

/** Local request history, persisted with its source message and never sent as wire metadata. */
@Serializable
data class MemoryContextEvent(
    val id: Uuid = Uuid.random(),
    val scope: String,
    val contextKey: String,
    val partCount: Int,
    val sourceHash: String,
    val text: String,
    val base: List<MemoryContextEntry>? = null,
    val upsert: List<MemoryContextEntry> = emptyList(),
    val deleted: List<Int> = emptyList(),
    val ordinal: Int = 0,
)
