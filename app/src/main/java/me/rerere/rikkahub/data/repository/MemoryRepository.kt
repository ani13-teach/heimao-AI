package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.Json
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.AssistantMemory

internal val memoryListJson = Json { ignoreUnknownKeys = true }

/** 解析 JSON 字符串数组，失败时返回空列表。 */
internal fun parseStringArrayJson(raw: String): List<String> =
    runCatching { memoryListJson.decodeFromString<List<String>>(raw) }.getOrDefault(emptyList())

class MemoryRepository(private val memoryDAO: MemoryDAO) {
    companion object {
        const val GLOBAL_MEMORY_ID = "__global__"
        private const val PROMPT_MEMORY_LIMIT = 200
        private const val PROMPT_MEMORY_CHARACTER_LIMIT = 50_000
    }

    internal fun MemoryEntity.toAssistantMemory(): AssistantMemory = AssistantMemory(
        id = id,
        content = content,
        title = title,
        category = category,
        updated = updated,
        confidenceFlags = parseStringArrayJson(confidenceFlags),
        tags = parseStringArrayJson(tags),
        product = product,
        status = status,
    )

    fun getMemoriesOfAssistantFlow(assistantId: String): Flow<List<AssistantMemory>> =
        memoryDAO.getMemoriesOfAssistantFlow(assistantId)
            .map { entities ->
                entities.map { it.toAssistantMemory() }
            }

    suspend fun getMemoriesOfAssistant(assistantId: String): List<AssistantMemory> {
        return memoryDAO.getMemoriesOfAssistant(assistantId)
            .map { it.toAssistantMemory() }
    }

    suspend fun getMemoriesOfAssistantForPrompt(assistantId: String): List<AssistantMemory> =
        memoryDAO.getMemoriesOfAssistantForPrompt(assistantId, PROMPT_MEMORY_LIMIT)
            .map { AssistantMemory(id = it.id, content = it.content) }
            .boundedForPrompt(PROMPT_MEMORY_CHARACTER_LIMIT)

    fun getGlobalMemoriesFlow(): Flow<List<AssistantMemory>> =
        memoryDAO.getMemoriesOfAssistantFlow(GLOBAL_MEMORY_ID)
            .map { entities ->
                entities.map { it.toAssistantMemory() }
            }

    suspend fun getGlobalMemories(): List<AssistantMemory> {
        return memoryDAO.getMemoriesOfAssistant(GLOBAL_MEMORY_ID)
            .map { it.toAssistantMemory() }
    }

    suspend fun getGlobalMemoriesForPrompt(): List<AssistantMemory> =
        getMemoriesOfAssistantForPrompt(GLOBAL_MEMORY_ID)

    suspend fun deleteMemoriesOfAssistant(assistantId: String) {
        memoryDAO.deleteMemoriesOfAssistant(assistantId)
    }

    suspend fun updateContent(id: Int, content: String, assistantId: String? = null): AssistantMemory {
        val old = memoryDAO.getMemoryById(id) ?: error("Memory record #$id not found")
        require(assistantId == null || old.assistantId == assistantId) {
            "Memory record #$id does not belong to this assistant"
        }
        val newMemory = old.copy(
            content = content
        )
        memoryDAO.updateMemory(newMemory)
        return newMemory.toAssistantMemory()
    }

    suspend fun addMemory(assistantId: String, content: String): AssistantMemory {
        val memory = AssistantMemory(
            id = 0,
            content = content,
        )
        val newMemory = memory.copy(
            id = memoryDAO.insertMemory(
                MemoryEntity(
                    assistantId = assistantId,
                    content = memory.content
                )
            ).toInt()
        )
        return newMemory
    }

    suspend fun deleteMemory(id: Int, assistantId: String? = null) {
        if (assistantId != null) {
            val old = memoryDAO.getMemoryById(id) ?: error("Memory record #$id not found")
            require(old.assistantId == assistantId) { "Memory record #$id does not belong to this assistant" }
        }
        memoryDAO.deleteMemory(id)
    }
}

internal fun List<AssistantMemory>.boundedForPrompt(maxCharacters: Int): List<AssistantMemory> {
    require(maxCharacters > 0) { "maxCharacters must be positive" }
    var remaining = maxCharacters
    return buildList {
        for (memory in this@boundedForPrompt) {
            if (remaining <= 0) break
            val content = memory.content.take(remaining)
            if (content.isNotBlank()) {
                add(memory.copy(content = content))
                remaining -= content.length
            }
        }
    }
}
