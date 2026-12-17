package me.rerere.rikkahub.data.workspace

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import me.rerere.rikkahub.data.datastore.Settings
import me.rerere.rikkahub.utils.JsonInstant

internal fun writePortableDatabaseArchiveForTest(archive: File, database: File, version: Int) {
    val bytes = database.readBytes()
    val path = "database/rikka_hub.db"
    val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    val manifest = WorkspaceArchiveManifest(
        createdAt = 1,
        databaseVersion = version,
        databaseEntries = listOf(path),
        databasePayloads = listOf(WorkspaceArchivePayload(path, bytes.size.toLong(), hash)),
        snapshotsExcluded = true,
    )
    ZipOutputStream(archive.outputStream()).use { zip ->
        listOf(
            "manifest.json" to JsonInstant.encodeToString(manifest).toByteArray(),
            "settings.json" to JsonInstant.encodeToString(Settings(assistants = emptyList())).toByteArray(),
            path to bytes,
        ).forEach { (name, content) ->
            zip.putNextEntry(ZipEntry(name))
            zip.write(content)
            zip.closeEntry()
        }
    }
}
