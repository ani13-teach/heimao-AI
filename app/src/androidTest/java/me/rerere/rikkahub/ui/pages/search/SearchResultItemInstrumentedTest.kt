package me.rerere.rikkahub.ui.pages.search

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.fts.SearchRepositoryFixture
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.uuid.Uuid

class SearchResultItemInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun originalBracketsRemainVisibleAndOnlyBodyMatchesReceiveHighlights() {
        SearchRepositoryFixture().use { fixture ->
            val owner = Uuid.random()
            val results = runBlocking {
                fixture.repository.insertConversation(Conversation(
                    assistantId = owner, title = "body",
                    messageNodes = listOf(UIMessage.assistant("project[accepted]plan [needle] [end]").toMessageNode()),
                ))
                fixture.repository.insertConversation(Conversation(assistantId = owner, title = "needle[title]", messageNodes = emptyList()))
                fixture.repository.searchMessages("needle", assistantId = owner)
            }
            compose.setContent {
                MaterialExpressiveTheme(
                    colorScheme = PresetThemes[0].getColorScheme(dark = false),
                    typography = Typography,
                ) {
                    Column { results.forEach { SearchResultItem(it, onClick = {}) } }
                }
            }
            val body = results.single { it.nodeId != null }
            val snippetNode = compose.onNodeWithText(body.snippet, useUnmergedTree = true).assertIsDisplayed()
            val annotated = snippetNode.fetchSemanticsNode().config[SemanticsProperties.Text].single()
            assertEquals(body.snippet, annotated.text)
            assertTrue(annotated.text.contains("project[accepted]plan [needle] [end]"))
            assertEquals(listOf("needle"), annotated.spanStyles.map { annotated.text.substring(it.start, it.end) })
            val title = results.single { it.nodeId == null }
            val titleNodes = compose.onAllNodesWithText(title.snippet, useUnmergedTree = true).assertCountEquals(2)
            assertTrue(titleNodes.fetchSemanticsNodes().all { node ->
                node.config[SemanticsProperties.Text].all { it.spanStyles.isEmpty() }
            })
        }
    }
}
