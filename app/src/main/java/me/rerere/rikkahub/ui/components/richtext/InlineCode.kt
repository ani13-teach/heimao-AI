package me.rerere.rikkahub.ui.components.richtext

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import me.rerere.rikkahub.utils.workspaceLinkPath
import java.net.URI

internal fun workspaceCodeLink(code: String): String? {
    if (code.isBlank() || code != code.trim()) return null
    if (code.any { it.isISOControl() || it in "\\<>:\"|?*=(){};" }) return null
    val relative = code.removePrefix("./")
    if (relative.substringBefore('/').any(Char::isWhitespace)) return null
    if (!relative.contains('/') && !Regex("[^\\s/]+\\.[\\p{L}\\p{N}]+").matches(relative)) return null
    val link = URI(null, null, code, null).toASCIIString()
    return runCatching { workspaceLinkPath(link); link }.getOrNull()
}

internal fun AnnotatedString.Builder.appendInlineCode(
    code: String,
    style: SpanStyle,
    linkEnabled: Boolean = true,
) {
    val target = if (linkEnabled) workspaceCodeLink(code) else null
    withStyle(style) {
        append(' ')
        if (target != null) {
            withLink(LinkAnnotation.Url(target)) {
                withStyle(SpanStyle(textDecoration = TextDecoration.Underline)) { append(code) }
            }
        } else {
            append(code)
        }
        append(' ')
    }
}
