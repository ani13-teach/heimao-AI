package me.rerere.rikkahub.ui.components.ai

import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dokar.sonner.ToastType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.withContext
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.ui.context.LocalSettings
import me.rerere.rikkahub.ui.context.LocalToaster
import me.rerere.rikkahub.ui.hooks.ChatInputState
import org.koin.compose.koinInject

internal class ChatInputContent(
    val transformation: InputTransformation,
    val receiveContentListener: ReceiveContentListener,
    val importing: Boolean,
)

@Composable
internal fun LongTextImportStatus() {
    Text(
        text = "正在将长文本保存为附件…",
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("chat_long_text_importing"),
    )
}

@Composable
internal fun rememberChatInputContent(state: ChatInputState): ChatInputContent {
    val settings = LocalSettings.current.displaySetting
    val filesManager: FilesManager = koinInject()
    val toaster = LocalToaster.current
    val pending by state.longTextInput.pending.collectAsStateWithLifecycle()
    LaunchedEffect(state, filesManager) {
        state.longTextInput.pending.filterNotNull().collect { request ->
            state.longTextInput.process(
                request = request,
                createFile = { text ->
                    withContext(Dispatchers.IO) { filesManager.createChatTextFile(text) }
                },
                discardFiles = { documents ->
                    withContext(Dispatchers.IO) {
                        filesManager.deleteChatFiles(documents.map { it.url.toUri() })
                    }
                },
            ).onFailure {
                toaster.show("长文本转文件失败，文字已保留，请重试", type = ToastType.Error)
            }
        }
    }
    val transformation = remember(state, settings.pasteLongTextAsFile, settings.pasteLongTextThreshold) {
        state.longTextInput.transformation(settings.pasteLongTextAsFile, settings.pasteLongTextThreshold)
    }
    val receiveContentListener = remember(state, filesManager) {
        ReceiveContentListener { content ->
            if (content.hasMediaType(MediaType.Image)) {
                content.consume { item ->
                    val uri = item.uri
                    if (uri != null) {
                        state.addImages(filesManager.createChatFilesByContents(listOf(uri)))
                    }
                    uri != null
                }
            } else {
                content
            }
        }
    }
    return ChatInputContent(transformation, receiveContentListener, pending != null)
}
