package me.rerere.rikkahub.data.files

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.random.Random
import kotlin.uuid.Uuid
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkahub.AppScope
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.repository.FilesRepository
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AttachmentMemoryTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun multiChunkPngIsCopiedAndJpegIsConverted() = runBlocking {
        val random = Random(7)
        val bitmap = Bitmap.createBitmap(IntArray(256 * 256) { random.nextInt() }, 256, 256, Bitmap.Config.ARGB_8888)
        val target = File.createTempFile("inline-", ".png", context.cacheDir)
        try {
            for (format in listOf(Bitmap.CompressFormat.PNG, Bitmap.CompressFormat.JPEG)) {
                val bytes = ByteArrayOutputStream().use { output ->
                    assertTrue(bitmap.compress(format, 100, output))
                    output.toByteArray()
                }
                writeImagePng("data:image/$format;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP), target)
                if (format == Bitmap.CompressFormat.PNG) {
                    assertTrue(bytes.size > 48 * 1024)
                    assertArrayEquals(bytes, target.readBytes())
                }
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(target.path, bounds)
                assertEquals("image/png", bounds.outMimeType)
                assertEquals(256, bounds.outWidth)
                assertEquals(256, bounds.outHeight)
            }
            assertTrue(runCatching { writeImagePng("data:image/png;base64,iVBORw0KGgo=", target) }.isFailure)
        } finally {
            bitmap.recycle()
            target.delete()
        }
    }

    @Test fun folderSyncBatchesNewPathsAndKeepsExistingMetadata() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val scope = AppScope()
        val folder = Uuid.random().toString()
        val directory = File(context.filesDir, folder)
        try {
            val repository = FilesRepository(db.managedFileDao())
            val manager = FilesManager(context, repository, scope)
            assertTrue(directory.mkdir())
            repeat(130) { File(directory, "$it.txt").writeText("test") }
            assertEquals(130, manager.syncFolder(folder).inserted)
            val kept = repository.getByPath("$folder/1.txt")!!.copy(displayName = "kept")
            repository.update(kept)
            File(directory, "2.txt").delete()
            assertEquals(SyncResult(0, 1), manager.syncFolder(folder))
            assertEquals(kept, repository.getByPath(kept.relativePath))
            assertEquals(129, repository.folderPaths(folder).size)
        } finally {
            scope.cancel()
            db.close()
            directory.deleteRecursively()
        }
    }
}
