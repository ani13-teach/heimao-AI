package me.rerere.rikkahub.utils

import androidx.compose.ui.platform.UriHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SafeUriHandlerTest {
    private val external = mutableListOf<String>()
    private val workspace = mutableListOf<String>()
    private val errors = mutableListOf<String>()
    private val delegate = object : UriHandler {
        override fun openUri(uri: String) { external += uri }
    }
    private val handler = SafeUriHandler(delegate, { workspace += it }, { errors += it })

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
    fun `normal external links keep their original URI`() {
        val links = listOf("https://example.com/a?q=b#c", "http://example.com", "mailto:test@example.com", "tel:123")
        links.forEach(handler::openUri)
        assertEquals(links, external)
        assertTrue(workspace.isEmpty())
        assertTrue(errors.isEmpty())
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
