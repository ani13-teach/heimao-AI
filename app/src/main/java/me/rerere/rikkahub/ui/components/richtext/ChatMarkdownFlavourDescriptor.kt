package me.rerere.rikkahub.ui.components.richtext

import org.intellij.markdown.IElementType
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.html.EqualDelimiterTrimmingInlineTagProvider
import org.intellij.markdown.html.GeneratingProvider
import org.intellij.markdown.parser.LinkMap
import org.intellij.markdown.parser.sequentialparsers.DelimiterParser
import org.intellij.markdown.parser.sequentialparsers.EmphasisLikeParser
import org.intellij.markdown.parser.sequentialparsers.SequentialParser
import org.intellij.markdown.parser.sequentialparsers.SequentialParserManager
import org.intellij.markdown.parser.sequentialparsers.TokensCache
import org.intellij.markdown.parser.sequentialparsers.impl.EmphStrongDelimiterParser
import java.net.URI

internal class ChatMarkdownFlavourDescriptor : GFMFlavourDescriptor(
    makeHttpsAutoLinks = true,
    useSafeLinks = true,
) {
    private val baseParserSequence = super.sequentialParserManager.getParserSequence()

    override fun createHtmlGeneratingProviders(linkMap: LinkMap, baseURI: URI?): Map<IElementType, GeneratingProvider> =
        super.createHtmlGeneratingProviders(linkMap, baseURI) + (
            GFMElementTypes.STRIKETHROUGH to EqualDelimiterTrimmingInlineTagProvider("del", GFMTokenTypes.TILDE)
        )

    override val sequentialParserManager: SequentialParserManager = object : SequentialParserManager() {
        override fun getParserSequence(): List<SequentialParser> = baseParserSequence.map { parser ->
            if (parser is EmphasisLikeParser) {
                EmphasisLikeParser(EmphStrongDelimiterParser(), DoubleTildeDelimiterParser())
            } else {
                parser
            }
        }
    }
}

private class DoubleTildeDelimiterParser : DelimiterParser() {
    override fun scan(
        tokens: TokensCache,
        iterator: TokensCache.Iterator,
        delimiters: MutableList<Info>,
    ): Int {
        if (iterator.type != GFMTokenTypes.TILDE) return 0
        val start = iterator.start
        if (tokens.getRawCharAt(start - 1) == '~' ||
            tokens.getRawCharAt(start + 1) != '~' ||
            tokens.getRawCharAt(start + 2) == '~' ||
            iterator.rawLookup(1) != GFMTokenTypes.TILDE
        ) return 0
        if (isNumericRange(tokens, start)) return 0

        val (canOpen, canClose) = canOpenClose(tokens, iterator, iterator.advance(), true)
        // Keep each double tilde indivisible so it cannot pair with half of another delimiter.
        delimiters.add(Info(GFMTokenTypes.TILDE, iterator.index, 2, canOpen, canClose, '~'))
        return 2
    }

    override fun process(
        tokens: TokensCache,
        iterator: TokensCache.Iterator,
        delimiters: MutableList<Info>,
        result: SequentialParser.ParsingResultBuilder,
    ) {
        delimiters.forEach { opening ->
            if (opening.marker == '~' && opening.closerIndex >= 0) {
                val closing = delimiters[opening.closerIndex]
                result.withNode(
                    SequentialParser.Node(opening.position..(closing.position + 2), GFMElementTypes.STRIKETHROUGH)
                )
            }
        }
    }

    private fun isNumericRange(tokens: TokensCache, start: Int): Boolean {
        var left = start - 1
        while (tokens.getRawCharAt(left).let { it.isHorizontalSpace() || it.isRangeUnit() }) left--
        if (!tokens.getRawCharAt(left).isDigit()) return false

        var right = start + 2
        while (tokens.getRawCharAt(right).isHorizontalSpace()) right++
        if (tokens.getRawCharAt(right) in "+-−") right++
        if (tokens.getRawCharAt(right) == '.') right++
        return tokens.getRawCharAt(right).isDigit()
    }

    private fun Char.isHorizontalSpace(): Boolean = this == ' ' || this == '\t' || this == '\u00a0'

    private fun Char.isRangeUnit(): Boolean = isLetter() || this in "°℃℉%‰′″µμΩ"
}
