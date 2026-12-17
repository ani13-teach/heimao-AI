package me.rerere.rikkahub.data.workspace

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArchiveZipDirectoryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `ZIP64 oversized directory is rejected before opening entries`() {
        val file = temporary.newFile()
        org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream(file).use { zip ->
            zip.setUseZip64(org.apache.commons.compress.archivers.zip.Zip64Mode.Always)
            val bytes = "{}".toByteArray()
            zip.putArchiveEntry(org.apache.commons.compress.archivers.zip.ZipArchiveEntry("manifest.json").apply { size = bytes.size.toLong() })
            zip.write(bytes); zip.closeArchiveEntry()
        }
        requireValidArchiveZipDirectory(file)
        java.io.RandomAccessFile(file, "rw").use { raf ->
            val bytes = ByteArray(raf.length().toInt()); raf.readFully(bytes)
            val offset = (0 until bytes.size - 4).first { bytes[it] == 0x50.toByte() && bytes[it + 1] == 0x4b.toByte() && bytes[it + 2] == 0x06.toByte() && bytes[it + 3] == 0x06.toByte() }
            raf.seek((offset + 40).toLong())
            raf.write(java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putLong(64L * 1024 * 1024 + 1).array())
        }
        assertTrue(runCatching { requireValidArchiveZipDirectory(file) }.isFailure)
    }
}
