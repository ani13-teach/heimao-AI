package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.Model
import me.rerere.rikkahub.data.model.Conversation

fun Settings.getChatModel(conversation: Conversation): Model? {
    val assistant = getAssistantById(conversation.assistantId) ?: return null
    return findModelById(conversation.chatModelId ?: assistant.chatModelId ?: chatModelId)
}
