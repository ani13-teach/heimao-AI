package me.rerere.rikkahub.data.workspace

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal fun requireValidArchiveZipDirectory(file: File, budget: WorkspaceArchiveBudget? = null) {
    RandomAccessFile(file, "r").use { input ->
        require(input.length() >= 22) { "Truncated ZIP directory" }
        val tail = ByteArray(minOf(input.length(), 65_557).toInt())
        val tailStart = input.length() - tail.size
        input.seek(tailStart)
        input.readFully(tail)
        fun u16(bytes: ByteArray, offset: Int) =
            (bytes[offset].toInt() and 255) or ((bytes[offset + 1].toInt() and 255) shl 8)
        fun u32(bytes: ByteArray, offset: Int) =
            ByteBuffer.wrap(bytes, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL
        fun u64(bytes: ByteArray, offset: Int) =
            ByteBuffer.wrap(bytes, offset, 8).order(ByteOrder.LITTLE_ENDIAN).long
        val end = (tail.size - 22 downTo 0).firstOrNull { offset ->
            u32(tail, offset) == 0x06054b50L && offset + 22 + u16(tail, offset + 20) == tail.size
        } ?: error("ZIP directory is missing")
        require(u16(tail, end + 4) == 0 && u16(tail, end + 6) == 0) { "Multi-disk ZIP is unsupported" }
        var entries = u16(tail, end + 10).toLong()
        var centralBytes = u32(tail, end + 12)
        var centralOffset = u32(tail, end + 16)
        val hasZip64Locator = end >= 20 && u32(tail, end - 20) == 0x07064b50L
        if (hasZip64Locator || entries == 0xffffL || centralBytes == 0xffffffffL || centralOffset == 0xffffffffL) {
            val locatorPosition = tailStart + end - 20
            require(locatorPosition >= 0) { "ZIP64 locator is missing" }
            val locator = ByteArray(20)
            input.seek(locatorPosition); input.readFully(locator)
            require(u32(locator, 0) == 0x07064b50L && u32(locator, 4) == 0L && u32(locator, 16) == 1L) { "Invalid ZIP64 locator" }
            val recordPosition = u64(locator, 8)
            require(recordPosition in 0..locatorPosition - 56) { "Invalid ZIP64 directory offset" }
            val record = ByteArray(56)
            input.seek(recordPosition); input.readFully(record)
            require(u32(record, 0) == 0x06064b50L && u64(record, 4) >= 44 &&
                u32(record, 16) == 0L && u32(record, 20) == 0L) { "Invalid ZIP64 directory" }
            entries = u64(record, 32)
            centralBytes = u64(record, 40)
            centralOffset = u64(record, 48)
        }
        require(entries in 1..200_000 && centralBytes in 1..64L * 1024 * 1024 &&
            centralOffset >= 0 && centralOffset <= input.length() - centralBytes) { "ZIP directory exceeds archive budget" }
        budget?.recordZipCentralDirectoryBytes(centralBytes)
        val centralEnd = Math.addExact(centralOffset, centralBytes)
        require(centralEnd <= tailStart + end) { "ZIP directory overlaps its trailer" }
        var cursor = centralOffset
        var actualEntries = 0L
        val header = ByteArray(46)
        while (cursor < centralEnd) {
            require(centralEnd - cursor >= header.size) { "Truncated ZIP directory entry" }
            input.seek(cursor); input.readFully(header)
            require(u32(header, 0) == 0x02014b50L && u16(header, 34) == 0) { "Invalid ZIP directory entry" }
            require(u16(header, 8) and 1 == 0) { "Encrypted ZIP entries are unsupported" }
            cursor = Math.addExact(cursor, 46L + u16(header, 28) + u16(header, 30) + u16(header, 32))
            actualEntries++
            require(actualEntries <= 200_000 && cursor <= centralEnd) { "ZIP directory exceeds archive budget" }
        }
        require(actualEntries == entries && cursor == centralEnd) { "ZIP entry count does not match directory" }
    }
}
