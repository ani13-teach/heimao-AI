package me.rerere.rikkahub.data.workspace

import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.model.WorkspaceRuntimeMetadata
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class WorkspaceArchiveRestoreCompatibilityTest {
    @get:Rule val temporary = TemporaryFolder()
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val linuxBytes = "synthetic-linux".toByteArray()
    private val linux = WorkspaceArchivePayload(
        "environments/shared-linux.tar", linuxBytes.size.toLong(),
        MessageDigest.getInstance("SHA-256").digest(linuxBytes).joinToString("") { "%02x".format(it) },
    )

    private fun payload(value: WorkspaceArchivePayload) = json.encodeToJsonElement(WorkspaceArchivePayload.serializer(), value)
    private fun legacy(label: String = "base"): JsonObject {
        val workspaces = listOf("one", "two").map { id ->
            val workspace = WorkspaceArchiveWorkspace(id, "工作区 $id", id, createdAt = 10, updatedAt = 20, lastAccessAt = 30,
                runtimeMetadata = WorkspaceRuntimeMetadata(sourceUrl = "old-source", detectedArchitecture = "old-abi"),
                files = linux.copy(path = "workspaces/$id/files.tar"), home = linux.copy(path = "workspaces/$id/home.tar"))
            JsonObject(json.encodeToJsonElement(WorkspaceArchiveWorkspace.serializer(), workspace).jsonObject + ("linux" to payload(linux)))
        }
        val portable = WorkspaceArchiveManifest(createdAt = 1, appVersion = label, workspaces = emptyList())
        return JsonObject(json.encodeToJsonElement(WorkspaceArchiveManifest.serializer(), portable).jsonObject + mapOf(
            "workspaces" to JsonArray(workspaces), "sharedLinuxPayloads" to JsonArray(listOf(payload(linux))),
            "excluded" to JsonArray(listOf(JsonPrimitive("workspaces/*/tmp"))),
        ))
    }
    private fun alterWorkspace(manifest: JsonObject, block: (JsonObject) -> JsonObject): JsonObject =
        JsonObject(manifest + ("workspaces" to JsonArray(manifest.getValue("workspaces").jsonArray.mapIndexed { index, element ->
            if (index == 0) block(element.jsonObject) else element
        })))

    @Test fun `legacy full manifests project HOME and identity while clearing Linux environment`() {
        val result = decodeWorkspaceArchiveForRestore(legacy().toString(), json)
        assertTrue(result.isLegacyLinux)
        assertEquals(mapOf(linux.path to linux), result.ignoredLinuxPayloads)
        assertEquals(listOf("one", "two"), result.portable.workspaces.map { it.id })
        result.portable.workspaces.forEach { workspace ->
            assertEquals(WorkspaceRuntimeMetadata(), workspace.runtimeMetadata)
            assertEquals("READY", workspace.shellStatus)
            assertEquals(10L, workspace.createdAt)
            assertEquals(20L, workspace.updatedAt)
            assertEquals(30L, workspace.lastAccessAt)
            assertEquals("workspaces/${workspace.root}/home.tar", workspace.home.path)
        }
        assertTrue(result.portable.excluded.containsAll(WorkspaceArchiveManifest.DEFAULT_EXCLUDED))
        result.portable.validate()
        assertTrue(runCatching { requireWorkspaceManifestVersion(legacy().toString(), json, WorkspaceArchiveManifest.FORMAT) }.isFailure)
    }

    @Test fun `legacy descriptors can be inline without a shared descriptor table`() {
        val original = legacy()
        val inline = JsonObject(original - "sharedLinuxPayloads")
        assertEquals(mapOf(linux.path to linux), decodeWorkspaceArchiveForRestore(inline.toString(), json).ignoredLinuxPayloads)
        val independent = JsonObject(inline + ("workspaces" to JsonArray(inline.getValue("workspaces").jsonArray.map { element ->
            val workspace = element.jsonObject
            JsonObject(workspace + ("linux" to payload(linux.copy(path = "workspaces/${workspace.getValue("root").jsonPrimitive.content}/linux.tar"))))
        })))
        assertEquals(setOf("workspaces/one/linux.tar", "workspaces/two/linux.tar"),
            decodeWorkspaceArchiveForRestore(independent.toString(), json).ignoredLinuxPayloads.keys)
    }

    @Test fun `portable manifests remain unchanged`() {
        val portable = WorkspaceArchiveManifest(createdAt = 1)
        val result = decodeWorkspaceArchiveForRestore(json.encodeToString(portable), json)
        assertEquals(portable, result.portable)
        assertFalse(result.isLegacyLinux)
    }

    @Test fun `null missing HOME null Linux and fake Linux headers reject`() {
        val original = legacy()
        val invalid = listOf(
            alterWorkspace(original) { JsonObject(it - "home") },
            alterWorkspace(original) { JsonObject(it + ("home" to JsonNull)) },
            alterWorkspace(original) { JsonObject(it + ("linux" to JsonNull)) },
            alterWorkspace(original) { JsonObject(it - "linux") },
            JsonObject(original + ("sharedLinuxPayloads" to JsonNull)),
            JsonObject(json.encodeToJsonElement(WorkspaceArchiveManifest.serializer(), WorkspaceArchiveManifest(createdAt = 1)).jsonObject +
                ("sharedLinuxPayloads" to JsonArray(emptyList()))),
            JsonObject(original + ("formatVersion" to JsonPrimitive(1))),
        )
        invalid.forEach { manifest -> assertTrue(runCatching { decodeWorkspaceArchiveForRestore(manifest.toString(), json) }.isFailure) }
    }

    @Test fun `duplicate workspace escaping paths conflicting and unused Linux descriptors reject`() {
        val original = legacy()
        val invalid = listOf(
            JsonObject(original + ("workspaces" to JsonArray(List(2) { original.getValue("workspaces").jsonArray.first() }))),
            alterWorkspace(original) { JsonObject(it + ("linux" to payload(linux.copy(path = "environments/../outside")))) },
            alterWorkspace(original) { JsonObject(it + ("linux" to payload(linux.copy(length = linux.length + 1)))) },
            alterWorkspace(original) { JsonObject(it + ("linux" to payload(linux.copy(sha256 = "0".repeat(64))))) },
            alterWorkspace(original) { JsonObject(it + ("linux" to payload(linux.copy(length = -1)))) },
            JsonObject(original + ("sharedLinuxPayloads" to JsonArray(listOf(payload(linux), payload(linux))))),
            JsonObject(original + ("sharedLinuxPayloads" to JsonArray(emptyList()))),
        )
        invalid.forEach { manifest -> assertTrue(runCatching { decodeWorkspaceArchiveForRestore(manifest.toString(), json) }.isFailure) }
    }

    private fun zip(entries: Map<String, ByteArray>): File = temporary.newFile().also { file ->
        ZipOutputStream(file.outputStream()).use { zip -> entries.forEach { (path, bytes) ->
            zip.putNextEntry(ZipEntry(path)); zip.write(bytes); zip.closeEntry()
        } }
    }

    @Test fun `only restore entry accepts legacy Linux full backups`() {
        val file = zip(linkedMapOf("manifest.json" to legacy().toString().toByteArray(), linux.path to linuxBytes))
        requireRestorableWorkspaceArchive(file, json, 2L * 1024 * 1024)
        assertTrue(runCatching { requireCurrentWorkspaceArchive(file, json, 2L * 1024 * 1024) }.isFailure)
    }

    @Test fun `portable full backups pass both manifest checks`() {
        val manifest = json.encodeToString(WorkspaceArchiveManifest(createdAt = 1)).toByteArray()
        val file = zip(mapOf("manifest.json" to manifest))
        requireCurrentWorkspaceArchive(file, json, 2L * 1024 * 1024)
        requireRestorableWorkspaceArchive(file, json, 2L * 1024 * 1024)
    }

    @Test fun `incremental backups are rejected even with a valid v2 manifest`() {
        val manifest = json.encodeToString(WorkspaceArchiveManifest(createdAt = 1)).toByteArray()
        val file = zip(linkedMapOf("incremental.json" to "{}".toByteArray(), "manifest.json" to manifest))
        val message = "仅支持完整备份，请选择完整备份文件"
        assertEquals(message, assertThrows(IllegalArgumentException::class.java) {
            requireRestorableWorkspaceArchive(file, json, 2L * 1024 * 1024)
        }.message)
        assertEquals(message, assertThrows(IllegalArgumentException::class.java) {
            requireCurrentWorkspaceArchive(file, json, 2L * 1024 * 1024)
        }.message)
    }
}
