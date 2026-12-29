package me.rerere.rikkahub.ui.components.richtext

import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.html.HtmlGenerator
import org.intellij.markdown.parser.MarkdownParser
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMarkdownFlavourDescriptorTest {
    private val flavour = ChatMarkdownFlavourDescriptor()

    @Test
    fun `download label converts workspace sandbox link to app download route`() {
        assertEquals(
            "workspace-download:/workspace/docs/result.pptx",
            workspaceDownloadLink("下载《结果.pptx》", "sandbox:/workspace/docs/result.pptx")
        )
    }

    @Test
    fun `ordinary file link keeps workspace navigation behavior`() {
        assertEquals(null, workspaceDownloadLink("打开文件", "sandbox:/workspace/docs/result.pptx"))
    }

    private fun tree(content: String): ASTNode = MarkdownParser(flavour).buildMarkdownTreeFromString(content)

    private fun ASTNode.descendants(): List<ASTNode> = listOf(this) + children.flatMap { it.descendants() }

    private fun strikes(content: String): List<String> = tree(content).descendants()
        .filter { it.type == GFMElementTypes.STRIKETHROUGH }
        .map { content.substring(it.startOffset, it.endOffset) }

    private fun html(content: String): String = HtmlGenerator(content, tree(content), flavour).generateHtml()

    @Test
    fun `legacy parser reproduces numeric range strikethrough`() {
        val source = "**光栅耦合**：通常偏离法线 8°~12° 射出，由带对应研磨斜角的 FA（或带 40~45° 全反射斜面）接收。"
        val legacy = GFMFlavourDescriptor(makeHttpsAutoLinks = true, useSafeLinks = true)
        val ast = MarkdownParser(legacy).buildMarkdownTreeFromString(source)
        assertEquals(listOf("~12° 射出，由带对应研磨斜角的 FA（或带 40~"), ast.descendants()
            .filter { it.type == GFMElementTypes.STRIKETHROUGH }
            .map { source.substring(it.startOffset, it.endOffset) })
        assertEquals(1, Jsoup.parse(HtmlGenerator(source, ast, legacy).generateHtml()).select(".user-del").size)
    }

    @Test
    fun `single tildes remain literal everywhere in prose`() {
        listOf(
            "~普通文字~", "前~中~后", "a~b~c", "8°~12°，40~45°", "400~500 nm，600~700 nm",
            "~未闭合", "未开始~", "~第一行\n第二行~", "约 ~ 5 nm，约 ~ 8 nm",
        ).forEach { source ->
            assertEquals(source, emptyList<String>(), strikes(source))
            assertFalse(source, html(source).contains("<del>"))
            assertEquals(source, Jsoup.parse(html(source)).body().wholeText())
        }
    }

    @Test
    fun `only exact double tildes create strikethrough`() {
        listOf("~~删除文字~~", "前~~旧值~~后", "~~**旧值**~~", "**~~旧值~~**", "~~8°~12°~~").forEach { source ->
            assertEquals(source, 1, strikes(source).size)
            assertEquals(source, 1, Jsoup.parse(html(source)).select("del").size)
        }
        listOf("~~~文字~~~", "~~~~文字~~~~", "~~文字~", "~文字~~", "~~未闭合", "文字~~").forEach { source ->
            assertEquals(source, emptyList<String>(), strikes(source))
            assertFalse(source, html(source).contains("<del>"))
        }
    }

    @Test
    fun `numeric ranges cannot become delimiters even with double tildes`() {
        listOf(
            "8°~~12°，40~~45°", "400~~500 nm，600~~700 nm", "-2.5 ~~ +3.5 μm，-1~~2 mm",
            "1e-3~~2e-3 m，3E+2~~4E+2 m", ".5~~.8 mm，.9~~1.2 mm", "8 度 ~~ 12 度，40 度~~45 度",
            "20℃~~30℃，40%~~50%", "8°～12°，40～45°", "8°〜12°，40〜45°",
        ).forEach { source ->
            assertEquals(source, emptyList<String>(), strikes(source))
            assertFalse(source, html(source).contains("<del>"))
            assertEquals(source, Jsoup.parse(html(source)).body().wholeText())
        }
    }

    @Test
    fun `literal ranges and intentional strikes can coexist`() {
        val source = "角度 8°~12°，~~旧方案~~，40~~45°，长度 400~500 nm，~~400~500 nm~~。"
        assertEquals(listOf("~~旧方案~~", "~~400~500 nm~~"), strikes(source))
        assertEquals(listOf("旧方案", "400~500 nm"), Jsoup.parse(html(source)).select("del").eachText())
        assertTrue(Jsoup.parse(html(source)).body().text().contains("40~~45°"))
    }

    @Test
    fun `code math escapes links tables and horizontal rules retain their meaning`() {
        val source = """
            `8~~12，40~~45，~~code~~`

            ```text
            8~~12，40~~45，~~code~~
            ```

            ~~~text
            8~~12，40~~45，~~code~~
            ~~~

            ${'$'}8~12 + 40~45${'$'}

            ${'$'}${'$'}8~~12 + 40~~45${'$'}${'$'}

            \~\~转义\~\~

            [8~12](https://example.test/a~b) 和 ~~[旧链接](https://example.test)~~

            | 角度 | 长度 |
            | --- | --- |
            | 8°~12° | 400~500 nm |

            ---
        """.trimIndent()
        val nodes = tree(source).descendants()
        assertEquals(listOf("~~[旧链接](https://example.test)~~"), strikes(source))
        assertTrue(nodes.any { it.type == MarkdownElementTypes.CODE_SPAN })
        assertEquals(2, nodes.count { it.type == MarkdownElementTypes.CODE_FENCE })
        assertTrue(nodes.any { it.type == GFMElementTypes.INLINE_MATH })
        assertTrue(nodes.any { it.type == GFMElementTypes.BLOCK_MATH })
        assertTrue(nodes.any { it.type == GFMElementTypes.TABLE })
        assertTrue(nodes.any { it.type == MarkdownTokenTypes.HORIZONTAL_RULE })
        val document = Jsoup.parse(html(source))
        assertEquals(1, document.select("del").size)
        assertEquals("https://example.test/a~b", document.select("a").first()!!.attr("href"))
        assertTrue(document.select("code").all { it.text().contains("~~code~~") })
    }

    @Test
    fun `both production entry points use the same strict rules`() {
        val plain = "**光栅耦合**：8°~12°，40~45°，400~~500 nm，600~~700 nm，~~旧方案~~。"
        listOf(plain, "<span>光栅耦合</span>：$plain").forEach { source ->
            val parsed = parseMarkdown(source)
            assertEquals(source.startsWith("<span>"), parsed.hasHtml)
            assertEquals(source, parsed.preprocessed)
            assertEquals(listOf("~~旧方案~~"), parsed.astTree.descendants()
                .filter { it.type == GFMElementTypes.STRIKETHROUGH }
                .map { parsed.preprocessed.substring(it.startOffset, it.endOffset) })
            val document = Jsoup.parse(generateMarkdownHtml(source))
            assertEquals(listOf("旧方案"), document.select("del").eachText())
            assertTrue(document.body().text().contains("8°~12°，40~45°，400~~500 nm，600~~700 nm"))
        }
        val explicitHtml = Jsoup.parse(generateMarkdownHtml("<s>旧值</s> 和 <del>旧方案</del>，8~12，40~45"))
        assertEquals(listOf("旧值", "旧方案"), explicitHtml.select("s, del").eachText())
    }

    @Test
    fun `streaming prefixes never strike numeric ranges`() {
        val source = "**光栅耦合**：通常偏离法线 8°~12° 射出，由带对应研磨斜角的 FA（或带 40~45° 全反射斜面）接收。"
        val doubleRanges = "温度 -2.5℃~~+3.5℃，长度 400~~500 nm。"
        listOf(source, doubleRanges).forEach { full ->
            full.indices.forEach { end ->
                val prefix = full.take(end + 1)
                assertEquals(prefix, emptyList<String>(), strikes(prefix))
                assertFalse(prefix, html(prefix).contains("<del>"))
            }
        }
    }
}
