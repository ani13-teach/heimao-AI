package me.rerere.rikkahub.data.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.tools.*
import me.rerere.rikkahub.data.datastore.Settings
import org.junit.Assert.*
import org.junit.Test

class ChatImageExecutionTest {
    private class Backend(val values: Flow<ImageGenerationItem>) : ChatImageBackend {
        var requests = 0
        var saved = 0
        var references = emptyList<String>()
        override suspend fun images(settings: Settings, request: ChatImageRequest, referencePaths: List<String>): Flow<ImageGenerationItem> {
            requests++
            references = referencePaths
            return values
        }
        override suspend fun referencePath(url: String) = url.removePrefix("file://")
        override suspend fun saveChatImage(item: ImageGenerationItem) = "file:///image_${++saved}.png"
    }
    private val request = ChatImageRequest("black cat", count = 2)
    private val item = ImageGenerationItem("image", "image/png")
    private suspend fun run(backend: Backend, states: MutableList<ChatImageTask>, request: ChatImageRequest = this.request) =
        invokeWithChatImageCheckpoints("call", execute = {
            executeChatImageRequest(backend, Settings(providers = emptyList()), request, listOf(ChatImageSource("source", "file:///upload.png")))
        }, checkpoint = { states += it })

    @Test fun `registered chat tools support creation uploaded edit generated edit and composition repeat`() = runBlocking {
        val backend = Backend(flow { emit(item) })
        val settings = Settings(providers = emptyList())
        var messages = listOf(UIMessage.user("draw a cat"))
        val tools = createChatImageTools("model", { messages }) { request, sources ->
            executeChatImageRequest(backend, settings, request, sources)
        }
        suspend fun invoke(name: String, input: String) {
            val id = "call_${backend.requests}"
            var tool = UIMessagePart.Tool(id, name, input)
            val result = invokeWithChatImageCheckpoints(id, execute = {
                tools.single { it.name == name }.execute(Json.parseToJsonElement(input).jsonObject)
            }, checkpoint = { tool = tool.withChatImageTask(it) })
            messages = messages + UIMessage.assistant("").copy(parts = listOf(tool.copy(output = result)))
        }
        invoke("generate_image", """{"prompt":"black cat","size":"1024x1536"}""")
        assertTrue(backend.references.isEmpty())
        messages = messages + UIMessage.user("replace background").copy(parts = listOf(UIMessagePart.Image("file:///uploaded.png")))
        invoke("edit_image", """{"prompt":"cat by the sea"}""")
        assertEquals(listOf("/uploaded.png"), backend.references)
        invoke("edit_image", """{"prompt":"watercolor cat by the sea"}""")
        assertEquals(listOf("/image_2.png"), backend.references)
        val previous = chatImageSources(messages).last()
        invoke("edit_image", """{"previous_image_id":"${previous.id}"}""")
        assertEquals(listOf("/image_3.png"), backend.references)
        assertEquals("watercolor cat by the sea", messages.last().getTools().single().chatImageTask?.request?.prompt)
        assertEquals(4, backend.requests)
    }

    @Test fun `text generation with stale image handles submits once without any reference file lookup`() = runBlocking {
        val states = mutableListOf<ChatImageTask>()
        var referenceLookups = 0
        var submitted: ChatImageRequest? = null
        var requests = 0
        val backend = object : ChatImageBackend {
            override suspend fun images(settings: Settings, request: ChatImageRequest, referencePaths: List<String>): Flow<ImageGenerationItem> {
                requests++
                submitted = request
                assertTrue(referencePaths.isEmpty())
                return flow { emit(item) }
            }
            override suspend fun referencePath(url: String): String {
                referenceLookups++
                error("Text generation must not load reference files")
            }
            override suspend fun saveChatImage(item: ImageGenerationItem) = "file:///generated.png"
        }
        val tool = createChatImageTools("model", { listOf(UIMessage.user("画一对在面包店雨篷下相拥的情侣")) }) { request, sources ->
            executeChatImageRequest(backend, Settings(providers = emptyList()), request, sources)
        }.single { it.name == "generate_image" }
        val input = """{"prompt":"雨中情侣相拥，横幅手绘电影插画","previous_image_id":"old-image","reference_image_ids":["missing-reference"],"preserve_composition":true}"""
        val result = invokeWithChatImageCheckpoints("call", execute = {
            tool.execute(Json.parseToJsonElement(input))
        }, checkpoint = { states += it })
        assertEquals(1, requests)
        assertEquals(0, referenceLookups)
        assertEquals(ChatImageRequest("雨中情侣相拥，横幅手绘电影插画", modelId = "model"), submitted)
        assertEquals("completed", states.last().status)
        assertEquals(1, result.filterIsInstance<UIMessagePart.Image>().size)
    }

    @Test fun `invalid tool size can be corrected before any backend request or checkpoint`() = runBlocking {
        val backend = Backend(flow { emit(item) })
        val states = mutableListOf<ChatImageTask>()
        val tool = createChatImageTools("model", { emptyList() }) { request, sources ->
            executeChatImageRequest(backend, Settings(providers = emptyList()), request, sources)
        }.single { it.name == "generate_image" }
        suspend fun invoke(size: String) = invokeWithChatImageCheckpoints("call", execute = {
            tool.execute(Json.parseToJsonElement("""{"prompt":"black cat","size":"$size"}"""))
        }, checkpoint = { states += it })
        val rejected = invoke("16:9").filterIsInstance<UIMessagePart.Text>().single().text
        assertTrue(rejected.contains("invalid_arguments"))
        assertEquals(0, backend.requests)
        assertTrue(states.isEmpty())
        val result = invoke("1024 × 1536")
        assertEquals(1, backend.requests)
        assertEquals("1024x1536", states.first().request.size)
        assertEquals("completed", states.last().status)
        assertEquals(1, result.filterIsInstance<UIMessagePart.Image>().size)
    }

    @Test fun `backend argument failure is never returned as correctable tool input`() = runBlocking {
        val backend = Backend(flow { throw IllegalArgumentException("provider rejected size") })
        val states = mutableListOf<ChatImageTask>()
        val tool = createChatImageTools("model", { emptyList() }) { request, sources ->
            executeChatImageRequest(backend, Settings(providers = emptyList()), request, sources)
        }.single { it.name == "generate_image" }
        try {
            invokeWithChatImageCheckpoints("call", execute = {
                tool.execute(Json.parseToJsonElement("""{"prompt":"black cat","size":"1024x1024"}"""))
            }, checkpoint = { states += it })
            fail("Backend failure must propagate")
        } catch (error: IllegalArgumentException) {
            assertEquals("provider rejected size", error.message)
        }
        assertEquals(1, backend.requests)
        assertEquals("running", states.single().status)
    }

    @Test fun `task is persisted before request and each final image before completion`() = runBlocking {
        val states = mutableListOf<ChatImageTask>()
        val backend = Backend(flow {
            assertEquals("running", states.single().status)
            emit(item.copy(partial = true))
            emit(item)
            assertEquals(1, states.last().images.size)
            emit(item)
        })
        val result = run(backend, states)
        assertEquals(listOf(0, 1, 2, 2), states.map { it.images.size })
        assertEquals("completed", states.last().status)
        assertEquals(2, result.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(2, backend.saved)
        assertEquals(1, backend.requests)
    }

    @Test fun `edit uses resolved reference image`() = runBlocking {
        val backend = Backend(flow { emit(item) })
        run(backend, mutableListOf(), request.copy(count = 1, referenceIds = listOf("source")))
        assertEquals(listOf("/upload.png"), backend.references)
    }

    @Test fun `checkpoint failure prevents provider call`() = runBlocking {
        val backend = Backend(flow { emit(item) })
        try {
            withTimeout(2_000) {
                invokeWithChatImageCheckpoints("call", execute = {
                    executeChatImageRequest(backend, Settings(providers = emptyList()), request, emptyList())
                }, checkpoint = { error("database unavailable") })
            }
            fail("Checkpoint failure must abort")
        } catch (_: ToolCheckpointException) {
        }
        assertEquals(0, backend.requests)
    }

    @Test fun `empty and preview-only responses are failures`() = runBlocking {
        listOf(flow<ImageGenerationItem> {}, flow { emit(item.copy(partial = true)) }).forEach { images ->
            val backend = Backend(images)
            val states = mutableListOf<ChatImageTask>()
            try {
                run(backend, states)
                fail("Empty response must not complete")
            } catch (_: IllegalStateException) {
            }
            assertTrue(states.none { it.status == "completed" })
            assertEquals(0, backend.saved)
        }
    }

    @Test fun `failure after first image retains durable result and never retries service`() = runBlocking {
        val states = mutableListOf<ChatImageTask>()
        val backend = Backend(flow { emit(item); error("service disconnected") })
        try {
            run(backend, states)
            fail("Provider failure must propagate")
        } catch (_: IllegalStateException) {
        }
        val failed = UIMessagePart.Tool("call", "generate_image", "{}").withChatImageTask(states.last())
            .finishChatImageTask("failed", "service disconnected")
        assertEquals(1, failed.output.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals("failed", failed.chatImageTask?.status)
        assertEquals(1, backend.requests)
    }

    @Test fun `fewer images than requested retains received images but cannot report completion`() = runBlocking {
        val backend = Backend(flow { emit(item) })
        val states = mutableListOf<ChatImageTask>()
        try {
            run(backend, states)
            fail("Incomplete response must not complete")
        } catch (_: IllegalStateException) {
        }
        assertEquals(1, states.last().images.size)
        assertTrue(states.none { it.status == "completed" })
    }

    @Test fun `provider cancellation propagates without retry or success state`() = runBlocking {
        val backend = Backend(flow { throw CancellationException("stopped") })
        val states = mutableListOf<ChatImageTask>()
        try {
            run(backend, states)
            fail("Cancellation must propagate")
        } catch (_: CancellationException) {
        }
        assertEquals(1, backend.requests)
        assertTrue(states.none { it.status == "completed" })
    }
}
