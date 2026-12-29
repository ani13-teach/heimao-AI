package me.rerere.rikkahub.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import me.rerere.rikkahub.data.model.Conversation
import kotlin.uuid.Uuid

internal suspend fun selectConversationModel(
    state: MutableStateFlow<Conversation>,
    modelId: Uuid,
    rememberDefault: suspend (Uuid, Uuid) -> Unit,
    persist: suspend (Conversation) -> Long,
) {
    val assistantId = state.value.assistantId
    val previousModelId = state.value.chatModelId
    state.update { it.copy(chatModelId = modelId) }
    try {
        val number = persist(state.value)
        state.update { it.copy(conversationNumber = number) }
    } catch (error: Throwable) {
        state.update { if (it.chatModelId == modelId) it.copy(chatModelId = previousModelId) else it }
        throw error
    }
    rememberDefault(assistantId, modelId)
}
