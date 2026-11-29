package me.rerere.rikkahub.data.repository

import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.data.db.dao.MemoryDAO
import me.rerere.rikkahub.data.db.entity.MemoryEntity
import me.rerere.rikkahub.data.model.AssistantMemory
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryRepositoryPromptTest {
    @Test
    fun `ordinary assistant and global prompt reads discard layered fields`() = runBlocking {
        val scopes = mutableListOf<String>()
        val dao = Proxy.newProxyInstance(
            MemoryDAO::class.java.classLoader, arrayOf(MemoryDAO::class.java),
        ) { _, method, args ->
            check(method.name == "getMemoriesOfAssistantForPrompt")
            scopes += args!![0] as String
            listOf(MemoryEntity(
                id = 7, assistantId = args[0] as String, content = "body", title = "PRIVATE TITLE",
                category = "ACTIVE", updated = "2026-08-20", confidenceFlags = "[\"PRIVATE\"]",
                tags = "[\"PRIVATE\"]", product = "PRIVATE PRODUCT", status = "archived",
            ))
        } as MemoryDAO
        val repository = MemoryRepository(dao)
        val expected = listOf(AssistantMemory(id = 7, content = "body"))
        assertEquals(expected, repository.getMemoriesOfAssistantForPrompt("assistant-a"))
        assertEquals(expected, repository.getGlobalMemoriesForPrompt())
        assertEquals(listOf("assistant-a", MemoryRepository.GLOBAL_MEMORY_ID), scopes)
    }

    @Test
    fun `prompt memory budget keeps newest entries and truncates at boundary`() {
        val memories = listOf(
            AssistantMemory(id = 3, content = "newest"),
            AssistantMemory(id = 2, content = "middle"),
            AssistantMemory(id = 1, content = "oldest"),
        )

        val bounded = memories.boundedForPrompt(maxCharacters = 10)

        assertEquals(listOf(3, 2), bounded.map { it.id })
        assertEquals("newest", bounded[0].content)
        assertEquals("midd", bounded[1].content)
        assertEquals(10, bounded.sumOf { it.content.length })
    }

    @Test
    fun `blank memories do not consume prompt entries`() {
        val bounded = listOf(
            AssistantMemory(id = 2, content = "  "),
            AssistantMemory(id = 1, content = "kept"),
        ).boundedForPrompt(maxCharacters = 10)

        assertEquals(listOf(1), bounded.map { it.id })
        assertTrue(bounded.single().content == "kept")
    }
}
