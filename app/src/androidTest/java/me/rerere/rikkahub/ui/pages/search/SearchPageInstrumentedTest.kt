package me.rerere.rikkahub.ui.pages.search

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.ViewModelStore
import androidx.navigation3.runtime.NavKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.R
import me.rerere.rikkahub.Screen
import me.rerere.rikkahub.data.db.fts.MAX_MESSAGE_SEARCH_QUERY_LENGTH
import me.rerere.rikkahub.data.db.fts.SearchRepositoryFixture
import me.rerere.rikkahub.data.db.fts.ensureCurrentMessageFtsSchema
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.ui.context.LocalNavController
import me.rerere.rikkahub.ui.context.Navigator
import me.rerere.rikkahub.ui.theme.PresetThemes
import me.rerere.rikkahub.ui.theme.Typography
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.uuid.Uuid

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
class SearchPageInstrumentedTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>(effectContext = Dispatchers.Main)

    private fun withPage(test: (SearchRepositoryFixture, SearchVM, MutableList<NavKey>, Conversation) -> Unit) {
        SearchRepositoryFixture().use { fixture ->
            val hit = UIMessage.assistant("needle old answer")
            val saved = runBlocking {
                fixture.repository.insertConversation(Conversation(
                    assistantId = Uuid.random(),
                    title = "search fixture",
                    messageNodes = listOf(MessageNode(
                        messages = listOf(hit, UIMessage.assistant("current answer")), selectIndex = 1,
                    )),
                ))
            }
            val vm = SearchVM(fixture.context, fixture.repository, fixture.settingsStore)
            val store = ViewModelStore().apply { put("search", vm) }
            val stack = mutableStateListOf<NavKey>(Screen.MessageSearch)
            try {
                compose.runOnIdle { vm.onScopeChange(MessageSearchScope.ALL_ASSISTANTS) }
                compose.setContent {
                    CompositionLocalProvider(LocalNavController provides Navigator(stack)) {
                        MaterialExpressiveTheme(
                            colorScheme = PresetThemes[0].getColorScheme(dark = false),
                            typography = Typography,
                        ) { SearchPage(vm) }
                    }
                }
                test(fixture, vm, stack, saved)
            } finally {
                compose.runOnIdle { store.clear() }
            }
        }
    }

    @Test fun oversizedQueryShowsErrorAndNextSearchNavigatesToTheExactAlternative() = withPage { fixture, vm, stack, saved ->
        val input = compose.onNode(hasSetTextAction())
        input.performTextInput("x".repeat(MAX_MESSAGE_SEARCH_QUERY_LENGTH + 1))
        compose.waitUntil(10_000) { vm.error == MessageSearchError.QUERY_TOO_LONG && !vm.isLoading }
        compose.onNodeWithText(fixture.context.getString(R.string.search_page_query_too_long, MAX_MESSAGE_SEARCH_QUERY_LENGTH))
            .assertIsDisplayed()
        assertEquals(MAX_MESSAGE_SEARCH_QUERY_LENGTH + 1, vm.searchQuery.length)
        input.performTextClearance()
        input.performTextInput("needle")
        input.performImeAction()
        compose.waitUntil(10_000) { !vm.isLoading && vm.results.size == 1 }
        assertNull(vm.error)
        compose.onNodeWithText(saved.title).performClick()
        compose.runOnIdle {
            val route = stack.last() as Screen.Chat
            assertEquals(saved.id.toString(), route.id)
            assertEquals(saved.messageNodes.single().id.toString(), route.nodeId)
            assertEquals(saved.messageNodes.single().messages.first().id.toString(), route.messageId)
        }
    }

    @Test fun queryFailureShowsErrorAndTheSamePageCanSearchAgain() = withPage { fixture, vm, _, saved ->
        runBlocking { fixture.sql("DROP TABLE message_fts") }
        compose.onNode(hasSetTextAction()).performTextInput("needle")
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitUntil(10_000) { vm.error == MessageSearchError.SEARCH_FAILED && !vm.isLoading }
        compose.onNodeWithText(fixture.context.getString(R.string.search_page_search_failed)).assertIsDisplayed()
        runBlocking {
            withContext(Dispatchers.IO) { ensureCurrentMessageFtsSchema(fixture.database.openHelper.writableDatabase) }
            fixture.fts.indexConversation(saved)
        }
        compose.runOnIdle { vm.search() }
        compose.waitUntil(10_000) { !vm.isLoading && vm.results.size == 1 }
        assertNull(vm.error)
    }

    @Test fun rebuildRefreshesTheQueryAndReportsFailureWithoutReplacingThePreviousIndex() = withPage { fixture, vm, _, saved ->
        runBlocking { fixture.fts.deleteAll() }
        compose.onNode(hasSetTextAction()).performTextInput("needle")
        compose.onNode(hasSetTextAction()).performImeAction()
        compose.waitUntil(10_000) { !vm.isLoading && vm.searchQuery == "needle" }
        assertTrue(vm.results.isEmpty())
        compose.runOnIdle {
            vm.rebuildIndex()
            vm.rebuildIndex()
        }
        compose.waitUntil(10_000) { !vm.isRebuilding && !vm.isLoading && vm.results.size == 1 }
        val before = runBlocking { fixture.indexSnapshot() }
        runBlocking { fixture.sql("UPDATE message_node SET messages = 'broken'") }
        compose.runOnIdle { vm.rebuildIndex() }
        compose.waitUntil(10_000) { !vm.isRebuilding && vm.error == MessageSearchError.REBUILD_FAILED }
        compose.onNodeWithText(fixture.context.getString(R.string.search_page_rebuild_failed)).assertIsDisplayed()
        assertEquals(before, runBlocking { fixture.indexSnapshot() })
        runBlocking { fixture.repository.updateConversation(saved) }
        compose.runOnIdle { vm.rebuildIndex() }
        compose.waitUntil(10_000) { !vm.isRebuilding && !vm.isLoading && vm.results.size == 1 }
        assertNull(vm.error)
    }
}
