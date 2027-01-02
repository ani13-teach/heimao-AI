package me.rerere.rikkahub.data.model

import java.lang.management.ManagementFactory
import kotlin.uuid.Uuid
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Test

class LongConversationProbeTest {
    @Test fun stream() {
        val mx = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        for (size in listOf(100, 1000)) {
            val original = Conversation(assistantId = Uuid.random(), messageNodes = List(size) {
                UIMessage.user("历史消息 $it".repeat(32)).toMessageNode()
            })
            val reply = UIMessage.assistant("answer")
            repeat(5) { run ->
                var snap = GenerationMessageSnapshot.capture(original)
                val bytes = mx.currentThreadAllocatedBytes
                val start = System.nanoTime()
                repeat(100) { i ->
                    val messages = snap.input + reply.copy(parts = listOf(UIMessagePart.Text("a".repeat(i+1))))
                    snap = snap.copy(expected = snap.applyTo(snap.expected, messages))
                }
                val nanos = System.nanoTime() - start
                val allocated = mx.currentThreadAllocatedBytes - bytes
                check(snap.expected.messageNodes.size == size+1)
                println("probe $size $run $nanos $allocated")
            }
        }
    }
}
