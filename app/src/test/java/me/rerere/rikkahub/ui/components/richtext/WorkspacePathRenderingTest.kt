package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import me.rerere.rikkahub.utils.workspaceLinkPath
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspacePathRenderingTest {
    private val colors = lightColorScheme()
    private val style = TextStyle(fontSize = 16.sp)

    private fun render(source: String, html: Boolean): AnnotatedString = buildAnnotatedString {
        if (html) {
            appendHtmlInlineElement(
                element = Jsoup.parse(generateMarkdownHtml(source)).body(),
                colorScheme = colors,
                inlineContents = mutableMapOf(),
                density = Density(1f),
                style = style,
                enableLatexRendering = false,
                onClickCitation = {},
            )
        } else {
            val parsed = parseMarkdown(source)
            appendMarkdownNodeContent(
                node = parsed.astTree,
                content = parsed.preprocessed,
                inlineContents = mutableMapOf(),
                colorScheme = colors,
                density = Density(1f),
                style = style,
                enableLatexRendering = false,
            )
        }
    }

    private fun AnnotatedString.targets(): List<String> = getLinkAnnotations(0, length)
        .map { (it.item as LinkAnnotation.Url).url }

    @Test
    fun `screenshot path is clickable in both renderers and preserves displayed text`() {
        val path = "docs/主动耦合技术支持_标准面试提问脚本与带教指南.md"
        listOf(false, true).forEach { html ->
            val rendered = render("完整版已保存至工作区：`$path`", html)
            assertTrue(rendered.text.contains(path))
            assertEquals(listOf("docs/主动耦合技术支持_标准面试提问脚本与带教指南.md"),
                rendered.targets().map { workspaceLinkPath(it) })
        }
    }

    @Test
    fun `file and directory paths support absolute relative and dot prefixes`() {
        val paths = listOf("/workspace", "/workspace/docs", "docs/", "docs/result.md", "./docs/result.md", "report.csv")
        listOf(false, true).forEach { html ->
            paths.forEach { path -> assertEquals(1, render("`$path`", html).targets().size) }
        }
    }

    @Test
    fun `literal percent hash spaces and Chinese names survive URI encoding once`() {
        val path = "docs/结果 100% #1.md"
        listOf(false, true).forEach { html ->
            val target = render("`$path`", html).targets().single()
            assertEquals(path, workspaceLinkPath(target))
            assertEquals("项目/$path", workspaceLinkPath(target, "/workspace/项目"))
        }
    }

    @Test
    fun `commands expressions URLs and escaping paths remain plain code`() {
        val samples = listOf("python3 docs/run.py", "a / b", "hello", "x.y()", "https://example.com/a.md",
            "../private.txt", "/data/private.txt", "/workspace/../private.txt", "docs/../../private.txt", "x\\y.md")
        listOf(false, true).forEach { html ->
            samples.forEach { code -> assertEquals(code, emptyList<String>(), render("`$code`", html).targets()) }
        }
    }

    @Test
    fun `HTML fallback keeps the explicit destination around code labels`() {
        val rendered = render("<span>文件：</span>[`docs/result.md`](https://example.com/file)", true)
        assertEquals(listOf("https://example.com/file"), rendered.targets())
    }
}
