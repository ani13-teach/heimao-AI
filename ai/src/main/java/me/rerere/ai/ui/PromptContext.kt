package me.rerere.ai.ui

import kotlinx.serialization.Serializable
import me.rerere.ai.core.MessageRole
import kotlin.uuid.Uuid

@Serializable
data class PromptContextEntry(
    val id: Uuid = Uuid.random(),
    val role: MessageRole,
    val text: String,
    val beforeMessageId: Uuid? = null,
)

@Serializable
data class PromptContextEvent(
    val scope: String,
    val contextKey: String,
    val kind: String,
    val sourceHash: String,
    val contentKey: String,
    val entries: List<PromptContextEntry>,
    val id: Uuid = Uuid.random(),
    val afterPartCount: Int? = null,
    val ordinal: Int = 0,
)
