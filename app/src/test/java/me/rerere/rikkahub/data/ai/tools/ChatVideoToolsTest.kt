package me.rerere.rikkahub.data.ai.tools

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.validateToolArguments
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.CodemodeStatus
import me.rerere.rikkahub.data.ai.codemode.*
import me.rerere.rikkahub.data.media.video.VideoOperation
import org.junit.Assert.*
import org.junit.Test

class ChatVideoToolsTest {
    private fun args(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun videoMessage(url: String = "file:///upload/recording.mp4") = UIMessage.user("Look here").copy(
        parts = listOf(UIMessagePart.Text("Look here"), UIMessagePart.Video(url)),
    )

    @Test fun `request projection exposes stable handles without changing stored attachments or other content`() {
        val message = videoMessage()
        val originals = listOf(message)
        val source = chatVideoSources(originals).single()
        val first = projectChatVideoContext(originals, true)
        val second = projectChatVideoContext(originals, true)
        assertEquals(first, second)
        assertEquals(source.id, args((first.single().parts[1] as UIMessagePart.Text).text)["video_id"]!!.jsonPrimitive.content)
        assertTrue(message.parts[1] is UIMessagePart.Video)
        assertEquals(message.id, first.single().id)
        assertSame(message.parts[0], first.single().parts[0])
        assertSame(originals, projectChatVideoContext(originals, false))
        assertFalse(first.toString().contains(source.url))
    }

    @Test fun `nested video output and mp4 documents use the same handles for lookup and projection`() {
        val message = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool("call", "source", "{}", output = listOf(UIMessagePart.Video("file:///nested.mp4"))),
            UIMessagePart.Document("file:///uploaded.mp4", "录屏.MP4", "application/octet-stream"),
            UIMessagePart.Image("file:///animation.gif"),
        ))
        val sources = chatVideoSources(listOf(message))
        assertEquals(2, sources.size)
        val projected = projectChatVideoContext(listOf(message), true).single().parts
        val nested = (projected[0] as UIMessagePart.Tool).output.single() as UIMessagePart.Text
        assertEquals(sources[0].id, args(nested.text)["video_id"]!!.jsonPrimitive.content)
        assertEquals(sources[1].id, args((projected[1] as UIMessagePart.Text).text)["video_id"]!!.jsonPrimitive.content)
        assertSame(message.parts[2], projected[2])
    }

    @Test fun `listing pages selected originals excludes synthetic attachments and internal paths`() = runBlocking {
        val originals = List(3) { videoMessage("file:///private/$it.mp4") }
        val tools = createChatVideoTools({ originals + videoMessage().copy(isSynthetic = true) }, true) { _, _ -> error("No decoding") }
        val output = tools.single { it.name == "list_chat_videos" }.execute(args("""{"offset":1,"limit":1}""")).single() as UIMessagePart.Text
        val result = args(output.text)
        assertEquals(3, result["total"]!!.jsonPrimitive.int)
        assertTrue(result["has_more"]!!.jsonPrimitive.boolean)
        assertEquals(chatVideoSources(originals)[1].id, result["videos"]!!.jsonArray.single().jsonObject["video_id"]!!.jsonPrimitive.content)
        assertFalse(output.text.contains("file:///"))
        assertFalse(output.text.contains("private"))
    }

    @Test fun `tool definitions are deferred and examples validate and execute without a skill or workspace shell`() = runBlocking {
        var reads = 0
        val tools = createChatVideoTools({ emptyList() }, true) { input, _ ->
            assertTrue(input is ChatVideoInput.Workspace)
            reads++
            listOf(UIMessagePart.Text("{}"))
        }
        val all = tools + createCodemodeTool(tools)
        assertEquals(listOf("codemode"), modelVisibleTools(all).map { it.name })
        val prompt = codemodeRoutingPrompt(all)
        assertFalse(prompt.contains("timestamps_s"))
        assertFalse(prompt.contains("inputSchema\""))
        assertTrue(prompt.contains("inputSchemaDeferred"))
        assertTrue(tools.all { it.deferToCodemode && !it.needsApproval(args("{}")) })
        assertFalse(tools.single { it.name == "read_video" }.supportsParallelCalls)
        for (example in chatVideoToolExamples) {
            val tool = tools.single { it.name == example["tool"]!!.jsonPrimitive.content }
            val input = example["arguments"]!!.jsonObject
            assertNull(validateToolArguments(input, tool.parameters()))
            assertTrue(describeCodemodeTool(tool)["examples"]!!.jsonArray.contains(example))
            tool.execute(input)
        }
        assertEquals(3, reads)
        assertEquals("read_video", workspaceCapabilities()["files"]!!.jsonObject["videoReadTool"]!!.jsonPrimitive.content)
    }

    @Test fun `branch changes revoke old video handles and invalid paths never reach the decoder`() = runBlocking {
        var originals = listOf(videoMessage())
        val id = chatVideoSources(originals).single().id
        var reads = 0
        val tool = createChatVideoTools({ originals }, true) { _, _ -> reads++; listOf(UIMessagePart.Text("ok")) }.first()
        tool.execute(args("""{"video_id":"$id","operation":"probe"}"""))
        originals = listOf(videoMessage())
        val invalid = listOf(
            """{"video_id":"$id"}""", """{}""", """{"video_id":"$id","path":"/workspace/a.mp4"}""",
            """{"path":"/data/user/0/private.mp4"}""", """{"path":"/workspace/../private.mp4"}""",
            """{"path":"https://example.com/video.mp4"}""", """{"path":"/workspace/a.mp4","edge":3000}""",
        )
        invalid.forEach { input -> assertThrows(Exception::class.java) { runBlocking { tool.execute(args(input)) } } }
        assertEquals(1, reads)
    }

    @Test fun `text only models can probe but cannot trigger frame decoding`() = runBlocking {
        var reads = 0
        val tool = createChatVideoTools({ emptyList() }, false) { _, request ->
            assertEquals(VideoOperation.PROBE, request.operation)
            reads++
            listOf(UIMessagePart.Text("{}"))
        }.first()
        tool.execute(args("""{"path":"/workspace/a.mp4","operation":"probe"}"""))
        for (operation in listOf("sheet", "frames", "changes")) {
            assertThrows(IllegalArgumentException::class.java) {
                runBlocking { tool.execute(args("""{"path":"/workspace/a.mp4","operation":"$operation"}""")) }
            }
        }
        assertEquals(1, reads)
    }

    @Test fun `codemode discovers video schema and retains actual images when script returns only timing metadata`() = runBlocking {
        val message = videoMessage()
        val id = chatVideoSources(listOf(message)).single().id
        val image = UIMessagePart.Image("file:///frame.jpg")
        val tools = createChatVideoTools({ listOf(message) }, true) { input, request ->
            assertEquals(id, (input as ChatVideoInput.Attachment).source.id)
            assertEquals(VideoOperation.FRAMES, request.operation)
            listOf(UIMessagePart.Text("""{"frames":[{"time_s":0.1}]}"""), image)
        }
        fun packet(event: JsonObject) = buildJsonObject { put("pending", false); put("events", JsonArray(listOf(event))) }.toString()
        fun call(kind: String, callId: Int, name: String, arguments: String) = packet(buildJsonObject {
            put("kind", kind); put("a", callId); put("b", name); put("c", arguments)
        })
        val vm = object : CodemodeVm {
            override suspend fun start(tools: String, code: String) = call("global", 1, "api", "[\"read_video\"]")
            override suspend fun deliver(id: Int, ok: Boolean, payload: String): String {
                assertTrue(payload, ok)
                if (id == 1) {
                    val definition = Json.parseToJsonElement(payload).jsonArray.single().jsonObject
                    assertTrue("timestamps_s" in definition["inputSchema"]!!.jsonObject["properties"]!!.jsonObject)
                    return call("call", 2, "read_video", """{"video_id":"${chatVideoSources(listOf(message)).single().id}","operation":"frames","timestamps_s":[0.1]}""")
                }
                val report = Json.parseToJsonElement(payload).jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
                return packet(buildJsonObject { put("kind", "done"); put("a", true); put("b", report) })
            }
            override suspend fun pump(): String = error("No pending jobs")
            override fun interrupt() = Unit
            override suspend fun close() = Unit
        }
        val result = CodemodeRunner({ vm }, { tool, input, _ -> tool.execute(input) }, {}).run("return timing", tools, "video-test")
        assertEquals(CodemodeStatus.SUCCEEDED, result.execution.status)
        assertEquals(listOf(image), result.output.filterIsInstance<UIMessagePart.Image>())
        assertEquals("""{"frames":[{"time_s":0.1}]}""", result.output.filterIsInstance<UIMessagePart.Text>().single().text)
    }
}
