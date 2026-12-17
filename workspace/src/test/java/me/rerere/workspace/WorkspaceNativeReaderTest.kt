package me.rerere.workspace

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.Reader
import java.nio.charset.CharacterCodingException
import java.nio.file.Files

class WorkspaceNativeReaderTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun manager() = WorkspaceManager(temporary.newFolder(),
        shellRunner = object : WorkspaceShellRunner {
            override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult =
                error("Native file reads must not execute shell or Python")
        },
        portableRuntime = true)

    @Test fun streamsLargeUnicodeFilesWithoutInvokingPython() {
        val manager = manager()
        manager.ensureWorkspaceFiles("native")
        val source = "设备🙂,0.1\r\n".repeat(100000)
        File(manager.filesDir("native"), "数据.csv").writeText(source)
        assertEquals(source, manager.withTextReader("native", "数据.csv", Reader::readText))
    }

    @Test fun rejectsEscapesDirectoriesMissingFilesAndMalformedUtf8() {
        val manager = manager()
        manager.ensureWorkspaceFiles("native")
        File(manager.filesDir("native"), "broken.txt").writeBytes(byteArrayOf(0xC3.toByte(), 0x28))
        listOf("../outside", "/../../outside", "", "missing.txt").forEach { path ->
            assertThrows(IllegalArgumentException::class.java) { manager.withTextReader("native", path, Reader::readText) }
        }
        assertThrows(CharacterCodingException::class.java) { manager.withTextReader("native", "broken.txt", Reader::readText) }
    }

    @Test fun closesReaderOnSuccessAndOnFailure() {
        val manager = manager()
        manager.ensureWorkspaceFiles("native")
        File(manager.filesDir("native"), "source.txt").writeText("keep")
        lateinit var successful: Reader
        manager.withTextReader("native", "source.txt") { successful = it; it.read() }
        assertThrows(java.io.IOException::class.java) { successful.read() }
        lateinit var failed: Reader
        assertThrows(IllegalStateException::class.java) {
            manager.withTextReader("native", "source.txt") { failed = it; error("stop") }
        }
        assertThrows(java.io.IOException::class.java) { failed.read() }
        assertEquals("keep", File(manager.filesDir("native"), "source.txt").readText())
    }

    @Test fun nativeResultSavingRejectsExistingOutputsAndKeepsOriginal() {
        val manager = manager()
        manager.ensureWorkspaceFiles("native")
        val original = File(manager.filesDir("native"), "source.txt").apply { writeText("keep") }
        val output = manager.writeText("native", "results/new.txt", "result", overwrite = false)
        assertEquals("results/new.txt", output.path)
        assertThrows(IllegalArgumentException::class.java) { manager.writeText("native", "results/new.txt", "overwrite", overwrite = false) }
        assertThrows(IllegalArgumentException::class.java) { manager.writeText("native", "source.txt", "overwrite", overwrite = false) }
        assertEquals("keep", original.readText())
        assertEquals("result", File(manager.filesDir("native"), output.path).readText())
    }

    @Test fun rejectsSymbolicLinksEscapingWorkspaceWhenSupported() {
        val manager = manager()
        manager.ensureWorkspaceFiles("native")
        val outside = temporary.newFile().apply { writeText("private") }
        val link = File(manager.filesDir("native"), "link.txt")
        try { Files.createSymbolicLink(link.toPath(), outside.toPath()) }
        catch (unsupported: UnsupportedOperationException) { org.junit.Assume.assumeNoException(unsupported); return }
        catch (denied: java.nio.file.FileSystemException) { org.junit.Assume.assumeNoException(denied); return }
        assertThrows(IllegalArgumentException::class.java) { manager.withTextReader("native", "link.txt", Reader::readText) }
    }
}
