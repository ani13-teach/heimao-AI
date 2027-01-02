package me.rerere.rikkahub.data.ai.transformers

import kotlinx.datetime.LocalDateTime
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TimeReminderTransformerTest {

    private fun userMessage(text: String, createdAt: LocalDateTime) = UIMessage(
        role = MessageRole.USER,
        parts = listOf(UIMessagePart.Text(text)),
        createdAt = createdAt,
    )

    private fun getMessageText(msg: UIMessage): String =
        msg.parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }

    @Test
    fun `single message should inject current time before first user message`() {
        val messages = listOf(userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)))
        val result = applyTimeReminder(messages)
        assertEquals(2, result.size)
        assertTrue(getMessageText(result[0]).contains("<time_reminder>"))
        assertFalse(getMessageText(result[0]).contains("since last message"))
        assertEquals("Hello", getMessageText(result[1]))
    }

    @Test
    fun `gap less than 1 hour should not inject`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 10, 30, 0)), // 30 分钟
        )
        val result = applyTimeReminder(messages)
        assertEquals(3, result.size)
        assertEquals("World", getMessageText(result[2]))
    }

    @Test
    fun `gap exactly 1 hour should not inject`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 11, 0, 0)), // 恰好 1 小时
        )
        val result = applyTimeReminder(messages)
        assertEquals(3, result.size)
        assertEquals("World", getMessageText(result[2]))
    }

    @Test
    fun `gap more than 1 hour should inject time reminder before second message`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 12, 0, 0)), // 2 小时
        )
        val result = applyTimeReminder(messages)
        assertEquals(4, result.size)
        // 注入消息在原第二条之前
        val injected = getMessageText(result[2])
        assertTrue(injected.contains("<time_reminder>"))
        assertTrue(injected.contains("since last message"))
        assertEquals("World", getMessageText(result[3]))
    }

    @Test
    fun `injected message should contain day of week and gap in hours`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 22, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 12, 0, 0)), // 2 小时
        )
        val result = applyTimeReminder(messages)
        val injected = getMessageText(result[2])
        // 星期几和时间之间有逗号分隔
        assertTrue(injected.contains(","))
        assertTrue(injected.contains("2 h since last message"))
    }

    @Test
    fun `gap in days should format correctly`() {
        val messages = listOf(
            userMessage("Hello", LocalDateTime(2026, 2, 20, 10, 0, 0)),
            userMessage("World", LocalDateTime(2026, 2, 22, 10, 0, 0)), // 2 天
        )
        val result = applyTimeReminder(messages)
        val injected = getMessageText(result[2])
        assertTrue(injected.contains("2 d since last message"))
    }

    @Test
    fun `multiple large gaps should inject multiple reminders`() {
        val messages = listOf(
            userMessage("Msg 1", LocalDateTime(2026, 2, 20, 10, 0, 0)),
            userMessage("Msg 2", LocalDateTime(2026, 2, 21, 10, 0, 0)), // 1 天
            userMessage("Msg 3", LocalDateTime(2026, 2, 22, 10, 0, 0)), // 1 天
        )
        val result = applyTimeReminder(messages)
        assertEquals(6, result.size) // 3 条原始 + 首条时间提醒 + 2 条间隔提醒
        assertTrue(getMessageText(result[0]).contains("<time_reminder>"))
        assertEquals("Msg 1", getMessageText(result[1]))
        assertTrue(getMessageText(result[2]).contains("<time_reminder>"))
        assertEquals("Msg 2", getMessageText(result[3]))
        assertTrue(getMessageText(result[4]).contains("<time_reminder>"))
        assertEquals("Msg 3", getMessageText(result[5]))
    }

    @Test fun `synthetic summaries never receive reminders and real reminder identity is stable`() {
        val summary = UIMessage.user("summary").copy(isSynthetic = true, createdAt = LocalDateTime(1970, 1, 1, 0, 0))
        val source = userMessage("real", LocalDateTime(2026, 2, 22, 10, 0))
        val result = applyTimeReminder(listOf(summary, source))
        assertEquals(listOf(summary), applyTimeReminder(listOf(summary)))
        assertEquals(summary, result.first())
        assertEquals(timeReminderId(source.id), result[1].id)
        assertEquals(source.createdAt, result[1].createdAt)
        assertEquals(result, applyTimeReminder(listOf(summary, source)))
        assertFalse(getMessageText(result[1]).contains("1970"))
    }

    @Test fun `applying reminders twice preserves content order and identity`() {
        val messages = listOf(
            userMessage("first", LocalDateTime(2026, 2, 22, 10, 0)),
            userMessage("later", LocalDateTime(2026, 2, 22, 12, 0)),
        )
        val once = applyTimeReminder(messages)
        assertEquals(once, applyTimeReminder(once))
        assertEquals(2, once.count { it.isSynthetic })
    }

    @Test fun `new turns and tool continuations retain all existing reminders at their original positions`() {
        val first = userMessage("first", LocalDateTime(2026, 2, 22, 10, 0))
        val answer = UIMessage.assistant("answer").copy(createdAt = LocalDateTime(2026, 2, 22, 10, 1))
        val before = applyTimeReminder(listOf(first))
        val withAnswer = applyTimeReminder(listOf(first, answer))
        assertEquals(before, withAnswer.take(before.size))
        val next = userMessage("later", LocalDateTime(2026, 2, 22, 12, 5))
        val after = applyTimeReminder(listOf(first, answer, next))
        assertEquals(withAnswer, after.take(withAnswer.size))
        assertEquals(timeReminderId(next.id), after[after.lastIndex - 1].id)
        assertTrue(after[after.lastIndex - 1].toText().contains("2 h since last message"))
    }

    @Test
    fun `empty messages should return empty`() {
        val result = applyTimeReminder(emptyList())
        assertEquals(0, result.size)
    }
}
