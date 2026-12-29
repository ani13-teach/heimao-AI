package me.rerere.rikkahub.data.media.video

import android.graphics.Color
import androidx.core.net.toUri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.net.URI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.ui.CodemodeStatus
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.codemode.AndroidCodemodeVm
import me.rerere.rikkahub.data.ai.codemode.CodemodeRunner
import me.rerere.rikkahub.data.ai.tools.ChatVideoReader
import me.rerere.rikkahub.data.ai.tools.ChatVideoInput
import me.rerere.rikkahub.data.ai.tools.normalizeAiWorkspacePath
import me.rerere.rikkahub.data.repository.WorkspaceRepository
import me.rerere.rikkahub.data.workspace.AssistantWorkspaceAccessGate
import me.rerere.rikkahub.data.workspace.WorkspaceAccessRevokedException
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.rikkahub.data.ai.tools.chatVideoSources
import me.rerere.rikkahub.data.ai.tools.createChatVideoTools
import me.rerere.rikkahub.data.files.FileFolders
import me.rerere.rikkahub.data.files.FilesManager
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.java.KoinJavaComponent.getKoin

@RunWith(AndroidJUnit4::class)
class VideoObservationInstrumentedTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val files get() = getKoin().get<FilesManager>()
    private lateinit var clip: File
    private val results = mutableListOf<UIMessagePart.Image>()
    private val ownedFiles = mutableListOf<Long>()

    @Before fun prepare() { clip = createVideoTestClip(context.cacheDir) }

    @After fun clean() = runBlocking {
        results.map { File(URI(it.url)) }.distinct().forEach { file ->
            files.getByRelativePath(file.relativeTo(context.filesDir).invariantSeparatorsPath)?.let { files.delete(it.id) }
        }
        ownedFiles.forEach { files.delete(it) }
        clip.delete()
        Unit
    }

    private fun request(json: String = "{}") = VideoReadRequest.parse(Json.parseToJsonElement(json).jsonObject)
    private fun List<UIMessagePart>.report(): JsonObject = Json.parseToJsonElement(filterIsInstance<UIMessagePart.Text>().first().text).jsonObject
    private fun retain(parts: List<UIMessagePart>): List<UIMessagePart> = parts.also { results += it.filterIsInstance<UIMessagePart.Image>() }

    @Test fun decoderPreservesVariableFrameTimesColorsAndPortraitRotation() = runBlocking {
        AndroidVideoDecoder(clip).use { decoder ->
            assertEquals(96, decoder.info.width)
            assertEquals(160, decoder.info.height)
            assertEquals(90, decoder.info.rotation)
            assertEquals(0, decoder.info.audioTracks)
            val times = mutableListOf<Long>()
            decoder.sample(listOf(50_000, 500_000, 700_000, 1_100_000, 1_900_000), 360) { time, bitmap ->
                try {
                    times += time
                    assertEquals(96, bitmap.width)
                    assertEquals(160, bitmap.height)
                    val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
                    when (time) {
                        0L, 100_000L -> assertTrue(Color.red(pixel) > Color.green(pixel) + 100)
                        700_000L -> assertTrue(Color.green(pixel) > Color.red(pixel) + 100)
                        else -> assertTrue(Color.blue(pixel) > Color.red(pixel) + 100)
                    }
                } finally { bitmap.recycle() }
            }
            assertEquals(listOf(0L, 100_000L, 700_000L, 1_000_000L, 1_400_000L), times)
        }
    }

    @Test fun decoderDeduplicatesHeldFramesAndSeeksSparseSamples() = runBlocking {
        AndroidVideoDecoder(clip).use { decoder ->
            val times = mutableListOf<Long>()
            decoder.sample(listOf(1_000, 50_000, 99_000, 3_200_000, 4_100_000), 128) { time, bitmap ->
                times += time
                bitmap.recycle()
            }
            assertEquals(listOf(0L, 3_000_000L, 4_000_000L), times)
        }
    }

    @Test fun serviceReturnsManagedOverviewFramesAndReusesIdenticalRequests() = runBlocking {
        val service = VideoObservationService(files)
        val overview = retain(service.read("video", clip, request()))
        assertEquals(1, overview.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(false, overview.report()["audio_analyzed"]!!.jsonPrimitive.boolean)
        assertEquals("decoded_presentation_time", overview.report()["timestamp_accuracy"]!!.jsonPrimitive.content)
        assertEquals(overview, service.read("video", clip, request()))
        val frames = retain(service.read("video", clip, request("""{"operation":"frames","timestamps_s":[0.05,0.75]}""")))
        assertEquals(2, frames.filterIsInstance<UIMessagePart.Image>().size)
        assertEquals(listOf(0.0, 0.7), frames.report()["frames"]!!.jsonArray.map { it.jsonObject["time_s"]!!.jsonPrimitive.double })
        (overview + frames).filterIsInstance<UIMessagePart.Image>().forEach { image ->
            assertTrue(File(URI(image.url)).isFile)
            assertTrue(File(URI(image.url)).length() > 0)
        }
    }

    @Test fun serviceReportsCandidateChangesAndUnscannedIntervals() = runBlocking {
        val service = VideoObservationService(files)
        val changes = service.read("video", clip, request("""{"operation":"changes","fps":10}""")).report()
        assertTrue(changes["candidate_intervals_only"]!!.jsonPrimitive.boolean)
        assertTrue(changes["changes"]!!.jsonArray.any { it.jsonObject["after_s"]!!.jsonPrimitive.double == 0.7 })
        val limited = retain(service.read("video", clip, request("""{"operation":"frames","start_s":0,"end_s":2,"fps":10,"limit":2}"""))).report()
        assertTrue(limited["truncated"]!!.jsonPrimitive.boolean)
        assertEquals(0.2, limited["next_start_s"]!!.jsonPrimitive.double, 0.000001)
    }

    @Test fun workspaceVideoReadChecksOwnershipAndRemovesItsStagedInput() = runBlocking<Unit> {
        val repository = getKoin().get<WorkspaceRepository>()
        val workspace = repository.create("video-test-${java.util.UUID.randomUUID()}")
        var binding: String? = workspace.id
        val gate = AssistantWorkspaceAccessGate({ "assistant" }, { binding })
        val reader = ChatVideoReader(context, files, repository, gate, workspace.id, "assistant", "conversation")
        val input = ChatVideoInput.Workspace(normalizeAiWorkspacePath("/workspace/clip.mp4"))
        fun stagedInputs() = context.cacheDir.listFiles().orEmpty().filter { it.name.startsWith("video-input-") }.map { it.name }.toSet()
        val before = stagedInputs()
        try {
            clip.inputStream().use { repository.importFile(workspace.id, WorkspaceStorageArea.FILES, "", "clip.mp4", it) }
            val output = retain(reader.read(input, request("""{"operation":"frames","timestamps_s":[0.05]}""")))
            assertEquals(1, output.filterIsInstance<UIMessagePart.Image>().size)
            assertEquals(before, stagedInputs())
            binding = null
            assertThrows(WorkspaceAccessRevokedException::class.java) {
                runBlocking { reader.read(input, request("""{"operation":"probe"}""")) }
            }
            assertEquals(before, stagedInputs())
        } finally { repository.delete(workspace.id) }
    }

    @Test fun nativeCodemodeLooksUpVideoAndDeliversImagesWithTimingMetadata() = runBlocking {
        val saved = files.saveManagedFromUri(FileFolders.UPLOAD, clip.toUri(), "test.mp4", "video/mp4")
        ownedFiles += saved.id
        val message = UIMessage.user("inspect").copy(parts = listOf(UIMessagePart.Video(files.getFile(saved).toUri().toString())))
        val source = chatVideoSources(listOf(message)).single()
        val reader = ChatVideoReader(context, files, getKoin().get(), getKoin().get(), null, "assistant", "conversation")
        val tools = createChatVideoTools({ listOf(message) }, true) { input, request -> retain(reader.read(input, request)) }
        val result = CodemodeRunner({ AndroidCodemodeVm.create(context, it) }, { tool, input, _ -> tool.execute(input) }, {})
            .run("""
                const definitions = await api('read_video');
                if (!definitions[0].inputSchema.properties.timestamps_s) throw new Error('schema missing');
                const blocks = await tools.read_video({video_id:'${source.id}',operation:'frames',timestamps_s:[0.05,0.75]});
                const report = JSON.parse(blocks.find(block => block.type === 'text').text);
                text(report.frames);
            """.trimIndent(), tools, "video-test")
        assertEquals(result.output.toString(), CodemodeStatus.SUCCEEDED, result.execution.status)
        assertEquals(2, result.output.filterIsInstance<UIMessagePart.Image>().size)
        val text = result.output.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        assertTrue(text, text.contains("0.7"))
        assertFalse(text.contains("file:///"))
    }

    @Test fun cancellationReleasesDecoderAndRejectsNonMp4() = runBlocking<Unit> {
        try {
            AndroidVideoDecoder(clip).use { decoder ->
                decoder.sample(listOf(0L, 100_000L), 128) { _, bitmap ->
                    bitmap.recycle()
                    throw CancellationException("test cancellation")
                }
            }
            fail("Cancellation should propagate")
        } catch (_: CancellationException) { }
        AndroidVideoDecoder(clip).use { decoder ->
            var count = 0
            decoder.sample(listOf(0L), 128) { _, bitmap -> count++; bitmap.recycle() }
            assertEquals(1, count)
        }
        val invalid = File.createTempFile("invalid-video-", ".mp4", context.cacheDir)
        try {
            invalid.writeText("not a video")
            assertThrows(Exception::class.java) { AndroidVideoDecoder(invalid).close() }
        } finally { invalid.delete() }
    }
}
