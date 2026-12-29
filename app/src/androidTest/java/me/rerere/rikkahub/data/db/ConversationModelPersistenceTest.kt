package me.rerere.rikkahub.data.db

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.toMessageNode
import me.rerere.rikkahub.data.repository.ConversationRepository
import me.rerere.rikkahub.data.repository.FilesRepository
import me.rerere.rikkahub.data.repository.GenerationConversationCommitState
import me.rerere.rikkahub.service.selectConversationModel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class ConversationModelPersistenceTest {
    private suspend fun withRepository(name: String, test: suspend (ConversationRepository) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        val scope = AppScope()
        try {
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TABLE IF NOT EXISTS message_fts(text TEXT, node_id TEXT, message_id TEXT, conversation_id TEXT, title TEXT, update_at INTEGER)",
                )
            }
            test(ConversationRepository(
                db.conversationDao(), db.messageNodeDao(), db.favoriteDao(), db,
                FilesManager(context, FilesRepository(db.managedFileDao()), scope), MessageFtsManager(db),
            ))
        } finally {
            scope.cancel()
            db.close()
        }
    }

    @Test fun selectionsSurviveReopeningAndStaleGenerationSaves() = runBlocking {
        val name = "conversation-model-${System.nanoTime()}"
        val firstModel = Uuid.random()
        val secondModel = Uuid.random()
        val a = Conversation(assistantId = Uuid.random(), messageNodes = emptyList(), newConversation = true)
        val c = a.copy(id = Uuid.random())
        try {
            withRepository(name) { repo ->
                val first = MutableStateFlow(a)
                val second = MutableStateFlow(c)
                val rememberDefault: suspend (Uuid, Uuid) -> Unit = { owner, _ ->
                    assertEquals(a.assistantId, owner)
                }
                selectConversationModel(first, firstModel, rememberDefault, repo::updateConversationChatModel)
                selectConversationModel(second, secondModel, rememberDefault, repo::updateConversationChatModel)
                assertTrue(first.value.conversationNumber > 0)
                assertNotEquals(first.value.conversationNumber, second.value.conversationNumber)
                val stale = first.value
                selectConversationModel(first, secondModel, rememberDefault, repo::updateConversationChatModel)
                val saved = repo.commitGenerationConversation(
                    stale.copy(messageNodes = listOf(UIMessage.assistant("completed response").toMessageNode())),
                    GenerationConversationCommitState(true),
                )
                assertEquals(secondModel, saved.chatModelId)
                selectConversationModel(first, firstModel, rememberDefault, repo::updateConversationChatModel)
            }
            withRepository(name) { repo ->
                assertEquals(firstModel, repo.getConversationById(a.id)!!.chatModelId)
                assertEquals(secondModel, repo.getConversationById(c.id)!!.chatModelId)
                assertEquals("completed response", repo.getConversationById(a.id)!!.currentMessages.single().toText())
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().targetContext.deleteDatabase(name)
        }
    }

    @Test fun staleModelSelectionCannotRecreateDeletedOrChangeOtherOwner() = runBlocking {
        val name = "conversation-model-reject-${System.nanoTime()}"
        val original = Conversation(assistantId = Uuid.random(), messageNodes = emptyList(), newConversation = true)
        try {
            withRepository(name) { repo ->
                val saved = repo.insertConversation(original)
                val selected = saved.copy(chatModelId = Uuid.random())
                assertTrue(runCatching { repo.updateConversationChatModel(selected.copy(assistantId = Uuid.random())) }.isFailure)
                assertNull(repo.getConversationById(saved.id)!!.chatModelId)
                repo.deleteConversation(saved)
                assertTrue(runCatching { repo.updateConversationChatModel(selected) }.isFailure)
                assertNull(repo.getConversationById(saved.id))
            }
        } finally {
            InstrumentationRegistry.getInstrumentation().targetContext.deleteDatabase(name)
        }
    }
}
