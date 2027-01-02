package me.rerere.rikkahub.data.db.fts

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.IOException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class MessageSearchRecoveryInstrumentedTest {
    @Test fun cancelledRebuildRestoresTheWholePreviousIndex() = runBlocking {
        SearchRepositoryFixture().use { fixture ->
            repeat(3) {
                fixture.repository.insertConversation(Conversation(
                    assistantId = Uuid.random(),
                    messageNodes = listOf(UIMessage.user("needle $it").toMessageNode()),
                ))
            }
            fixture.sql("UPDATE message_fts SET text = 'old needle'")
            val before = fixture.indexSnapshot()
            val rebuild = launch {
                fixture.repository.rebuildAllIndexes { current, _ ->
                    if (current == 1) cancel()
                }
            }
            rebuild.join()
            assertTrue(rebuild.isCancelled)
            assertEquals(before, fixture.indexSnapshot())
            assertEquals(3, fixture.repository.searchMessages("needle").size)
            fixture.repository.rebuildAllIndexes()
            assertEquals(3, fixture.indexSnapshot().size)
            assertTrue(fixture.indexSnapshot().none { it.first() == "old needle" })
        }
    }

    @Test fun failedRebuildRollsBackAndSuccessfulRetryIncludesEveryConversation() = runBlocking {
        SearchRepositoryFixture().use { fixture ->
            repeat(2) {
                fixture.repository.insertConversation(Conversation(
                    assistantId = Uuid.random(),
                    messageNodes = listOf(UIMessage.user("needle $it").toMessageNode()),
                ))
            }
            fixture.sql("UPDATE message_fts SET text = 'old needle'")
            val before = fixture.indexSnapshot()
            val failure = runCatching {
                fixture.repository.rebuildAllIndexes { current, _ ->
                    if (current == 1) throw IOException("interrupted rebuild")
                }
            }.exceptionOrNull()
            assertTrue(failure is IOException)
            assertEquals(before, fixture.indexSnapshot())
            val progress = mutableListOf<Pair<Int, Int>>()
            fixture.repository.rebuildAllIndexes { current, total -> progress.add(current to total) }
            assertEquals(listOf(1 to 2, 2 to 2), progress)
            assertEquals(2, fixture.repository.searchMessages("needle").size)
            assertTrue(fixture.indexSnapshot().none { it.first() == "old needle" })
        }
    }

    @Test fun readsChronologicalNeighborsWithTheExactHitAndSelectedAdjacentVersions() = runBlocking {
        SearchRepositoryFixture().use { fixture ->
            val owner = Uuid.random()
            val question = UIMessage.user("question before hit")
            val oldHit = UIMessage.assistant("needle old answer")
            val selectedAnswer = UIMessage.assistant("selected answer")
            val oldFollowUp = UIMessage.user("unused follow-up")
            val followUp = UIMessage.user("selected follow-up")
            val hitNode = MessageNode(messages = listOf(oldHit, selectedAnswer), selectIndex = 1)
            val conversation = fixture.repository.insertConversation(Conversation(
                assistantId = owner,
                messageNodes = listOf(
                    question.toMessageNode(), hitNode,
                    MessageNode(messages = listOf(oldFollowUp, followUp), selectIndex = 1),
                ),
            ))
            suspend fun read(radius: Int, assistantId: Uuid = owner, messageId: Uuid = oldHit.id) =
                fixture.repository.readConversationMessageWindow(
                    assistantId, conversation.id, hitNode.id, messageId, radius,
                )
            assertEquals(listOf(question, oldHit, followUp), read(2))
            assertEquals(listOf(oldHit), read(0))
            assertEquals(listOf(question, oldHit, followUp), read(5))
            assertTrue(runCatching { read(1, assistantId = Uuid.random()) }.isFailure)
            assertTrue(runCatching { read(1, messageId = question.id) }.isFailure)
            assertTrue(runCatching { read(6) }.isFailure)
            assertEquals(1, fixture.repository.getConversationById(conversation.id)!!.messageNodes[1].selectIndex)
        }
    }
}
