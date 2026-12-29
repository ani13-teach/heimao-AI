package me.rerere.rikkahub.utils

import androidx.compose.ui.platform.UriHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeUriHandlerTest {
    private val external = mutableListOf<String>()
    private val workspace = mutableListOf<String>()
    private val errors = mutableListOf<String>()
    private val downloads = mutableListOf<String>()
    private val delegate = object : UriHandler {
        override fun openUri(uri: String) { external += uri }
    }
    private val handler = SafeUriHandler(
        delegate = delegate,
        onWorkspaceLink = { workspace += it },
        onError = { errors += it },
        onWorkspaceDownload = { downloads += it },
    )

    @Test
    fun `crashing directory link stays inside the workspace`() {
        handler.openUri("file:///workspace/docs/knowledge/diagnosis")
        assertEquals(listOf("docs/knowledge/diagnosis"), workspace)
        assertTrue(external.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `file links decode names once and ignore query and fragment`() {
        handler.openUri("FILE:///workspace/docs/%E8%AF%8A%E6%96%AD%20a+b.md?download=1#section")
        handler.openUri("file:///workspace/docs/percent%2520.md")
        assertEquals(listOf("docs/诊断 a+b.md", "docs/percent%20.md"), workspace)
        assertTrue(external.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `workspace root and absolute paths are handled internally`() {
        listOf("file:///workspace", "file:///workspace/", "/workspace", "/workspace/docs/result.csv").forEach(handler::openUri)
        assertEquals(listOf("", "", "", "docs/result.csv"), workspace)
        assertTrue(external.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `invalid file links never reach Android or workspace navigation`() {
        val invalid = listOf(
            "file:///data/data/private", "file:///workspace-other/file",
            "file://remote/workspace/docs", "file:relative",
            "file:///workspace/../private", "file:///workspace/%2e%2e/private",
            "file:///workspace/docs/./file", "file:///workspace/docs/%00file",
            "file:///workspace/docs/%5c..%5cprivate", "file:///workspace/bad%ZZ",
            "file:///workspace%2f..%2fprivate",
        )
        invalid.forEach(handler::openUri)
        assertEquals(invalid.size, errors.size)
        assertTrue(workspace.isEmpty())
        assertTrue(external.isEmpty())
    }

    @Test
    fun `file links outside chat report missing workspace without launching an intent`() {
        val noWorkspace = SafeUriHandler(delegate, onError = { errors += it })
        noWorkspace.openUri("file:///workspace/docs/knowledge/diagnosis")
        assertEquals(1, errors.size)
        assertTrue(external.isEmpty())
    }

    @Test
    fun `sandbox links open the matching workspace file`() {
        handler.openUri("sandbox:/workspace/docs/result.xlsx")
        assertEquals(listOf("docs/result.xlsx"), workspace)
        assertTrue(downloads.isEmpty())
        assertTrue(external.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `download links use the download callback`() {
        handler.openUri("workspace-download:/workspace/docs/result.xlsx")
        assertEquals(listOf("docs/result.xlsx"), downloads)
        assertTrue(workspace.isEmpty())
        assertTrue(external.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `normal external links keep their original URI`() {
        val links = listOf("https://example.com/a?q=b#c", "http://example.com", "mailto:test@example.com", "tel:123")
        links.forEach(handler::openUri)
        assertEquals(links, external)
        assertTrue(workspace.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `relative links resolve against the current chat directory`() {
        val inSubdirectory = SafeUriHandler(
            delegate, { workspace += it }, { errors += it }, workspaceCwd = "/workspace/项目",
        )
        inSubdirectory.openUri("docs/%E9%9D%A2%E8%AF%95.md")
        inSubdirectory.openUri("./docs/result.md")
        inSubdirectory.openUri("/workspace/root.md")
        assertEquals(listOf("项目/docs/面试.md", "项目/docs/result.md", "root.md"), workspace)
        assertTrue(external.isEmpty())
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `relative links default to workspace root and preserve encoded filename characters`() {
        handler.openUri("docs/result%20%231%2520.md?download=1#heading")
        handler.openUri("report.csv")
        assertEquals(listOf("docs/result #1%20.md", "report.csv"), workspace)
        assertTrue(errors.isEmpty())
        assertTrue(external.isEmpty())
    }

    @Test
    fun `relative escaping and authority links never launch outside the app`() {
        listOf("../private", "docs/%2e%2e/private", "docs/%5cprivate", "docs/%00private", "//remote/workspace/file")
            .forEach(handler::openUri)
        assertEquals(5, errors.size)
        assertTrue(workspace.isEmpty())
        assertTrue(external.isEmpty())
    }

    @Test
    fun `relative link without a workspace reports an error`() {
        SafeUriHandler(delegate, onError = { errors += it }).openUri("docs/result.md")
        assertEquals(1, errors.size)
        assertTrue(external.isEmpty())
    }

    @Test
    fun `relative links reject an invalid current directory`() {
        val inInvalidDirectory = SafeUriHandler(
            delegate, { workspace += it }, { errors += it }, workspaceCwd = "/workspace/../private",
        )
        inInvalidDirectory.openUri("docs/result.md")
        assertEquals(1, errors.size)
        assertTrue(workspace.isEmpty())
        assertTrue(external.isEmpty())
    }

    @Test
    fun `external launch failures are reported instead of escaping the click handler`() {
        val failing = SafeUriHandler(object : UriHandler {
            override fun openUri(uri: String) { throw SecurityException("Permission denied") }
        }, onError = { errors += it })
        failing.openUri("https://example.com")
        assertEquals(listOf("Permission denied"), errors)
    }

    @Test
    fun `workspace callback failure does not fall back to an external intent`() {
        val failing = SafeUriHandler(delegate, { error("工作区不存在") }, { errors += it })
        failing.openUri("file:///workspace/docs")
        assertEquals(listOf("工作区不存在"), errors)
        assertTrue(external.isEmpty())
    }
}
