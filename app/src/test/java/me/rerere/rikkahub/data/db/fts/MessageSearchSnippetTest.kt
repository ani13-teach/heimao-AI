package me.rerere.rikkahub.data.db.fts

import org.junit.Assert.*
import org.junit.Test

class MessageSearchSnippetTest {
    @Test
    fun `original brackets and markup survive while only inserted markers become highlights`() {
        val result = parseMessageSearchSnippet("项目[验收] <b>needle</b> [tail]", "<b>", "</b>")
        assertEquals("项目[验收] needle [tail]", result.text)
        assertEquals(listOf("needle"), result.highlights.map { result.text.substring(it) })
    }

    @Test
    fun `multiple matches retain Unicode positions including surrogate pairs`() {
        val result = parseMessageSearchSnippet("🐈[one] {+}猫咪{-} and {+}needle{-}[end]", "{+}", "{-}")
        assertEquals("🐈[one] 猫咪 and needle[end]", result.text)
        assertEquals(listOf("猫咪", "needle"), result.highlights.map { result.text.substring(it) })
    }

    @Test
    fun `unmarked titles and empty snippets remain unchanged`() {
        for (text in listOf("project[accepted]plan", "[needle]", "", "[unclosed")) {
            val result = parseMessageSearchSnippet(text, "<match>", "</match>")
            assertEquals(text, result.text)
            assertTrue(result.highlights.isEmpty())
        }
    }
}
