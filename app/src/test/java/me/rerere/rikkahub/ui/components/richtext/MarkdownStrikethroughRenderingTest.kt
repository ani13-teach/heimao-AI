package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownStrikethroughRenderingTest {
    private val colors = lightColorScheme()
    private val density = Density(1f)
    private val style = TextStyle(fontSize = 16.sp)

    private fun nativeText(source: String): AnnotatedString {
        val parsed = parseMarkdown(source)
        return buildAnnotatedString {
            parsed.astTree.children.forEach { node ->
                appendMarkdownNodeContent(
                    node = node,
                    content = parsed.preprocessed,
                    inlineContents = mutableMapOf(),
                    colorScheme = colors,
                    density = density,
                    style = style,
                    enableLatexRendering = false,
                )
            }
        }
    }

    private fun htmlText(source: String): AnnotatedString = buildAnnotatedString {
        appendHtmlInlineElement(
            element = Jsoup.parse(generateMarkdownHtml(source)).body(),
            colorScheme = colors,
            inlineContents = mutableMapOf(),
            density = density,
            style = style,
            enableLatexRendering = false,
            onClickCitation = {},
        )
    }

    private fun AnnotatedString.struckText(): List<String> = spanStyles
        .filter { it.item.textDecoration?.contains(TextDecoration.LineThrough) == true }
        .map { text.substring(it.start, it.end) }

    @Test
    fun `screenshot shaped prose has no strike spans in either renderer`() {
        val source = "**光栅耦合（Grating Coupling）**：PIC 表面刻蚀有光栅耦合器，光从芯片**顶面**以特定角度（通常偏离法线 8°~12°）射出，由带对应研磨斜角的 FA（或带 40~45° 全反射斜面的水平出纤 FA）在芯片上方接收。"
        listOf(nativeText(source), htmlText(source)).forEach { rendered ->
            assertEquals(emptyList<String>(), rendered.struckText())
            assertTrue(rendered.text.contains("8°~12°"))
            assertTrue(rendered.text.contains("40~45°"))
            assertFalse(rendered.text.contains("**"))
        }
        assertEquals(nativeText(source).text, htmlText(source).text)
    }

    @Test
    fun `numeric ranges preserve every tilde in both renderers`() {
        val source = "8°~12°，40~~45°，-2.5 μm~~+3.5 μm，400~500 nm，600~~700 nm，8°～12°，40〜45°"
        listOf(nativeText(source), htmlText(source)).forEach { rendered ->
            assertEquals(source, rendered.text)
            assertEquals(emptyList<String>(), rendered.struckText())
        }
    }

    @Test
    fun `only intentional deleted words receive strike spans`() {
        val source = "**角度**：8°~12°，~~旧方案~~，40~~45°，~~**废弃值**~~，~~400~500 nm~~。"
        val expected = "角度：8°~12°，旧方案，40~~45°，废弃值，400~500 nm。"
        listOf(nativeText(source), htmlText(source)).forEach { rendered ->
            assertEquals(expected, rendered.text)
            assertEquals(listOf("旧方案", "废弃值", "400~500 nm"), rendered.struckText())
        }
    }

    @Test
    fun `html content retains explicit deletion and literal ranges`() {
        val rendered = htmlText("<span>角度</span>：8°~12°，40~~45°，<del>旧方案</del>，<s>旧值</s>，~~废弃~~")
        assertEquals("角度：8°~12°，40~~45°，旧方案，旧值，废弃", rendered.text)
        assertEquals(listOf("旧方案", "旧值", "废弃"), rendered.struckText())
    }

    @Test
    fun `streaming renders ranges without transient strike spans`() {
        val source = "**角度**：8°~12°，40~45°，长度 400~~500 nm，600~~700 nm。"
        source.indices.forEach { end ->
            val prefix = source.take(end + 1)
            assertEquals(prefix, emptyList<String>(), nativeText(prefix).struckText())
            assertEquals(prefix, emptyList<String>(), htmlText(prefix).struckText())
        }
        val intentional = "**角度**：8°~12°，~~旧方案~~"
        intentional.indices.forEach { end ->
            val prefix = intentional.take(end + 1)
            val expected = if (prefix == intentional) listOf("旧方案") else emptyList()
            assertEquals(prefix, expected, nativeText(prefix).struckText())
            assertEquals(prefix, expected, htmlText(prefix).struckText())
        }
    }
}
