package me.rerere.rikkahub.data.ai.tools

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import org.junit.Assert.*
import org.junit.Test

class WorkspaceSearchHintTest {
    @Test fun markdownHintIsSpecificAndKeepsRegexSemantics() {
        fun hint(pattern: String) = searchRegexHint(assertThrows(PatternSyntaxException::class.java) { Pattern.compile(pattern) })
        val message = hint("^## (one|two)|title**")
        assertTrue(message, message.contains("\\*\\*"))
        assertTrue(message.contains("regex=false"))
        assertTrue(message.contains("regex=true"))
        assertFalse(hint("[").contains("Markdown"))
    }
}
