package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.ai.tools.chatImageTask
import me.rerere.rikkahub.ui.components.richtext.ZoomableAsyncImage

internal class ChatImageToolUI(override val toolName: String) : ToolUIRenderer {
    @Composable
    override fun title(context: ToolUIContext): String {
        val editing = context.tool.chatImageTask?.request?.referenceIds?.isNotEmpty() == true || toolName == "edit_image"
        return when (context.tool.chatImageTask?.status) {
            "completed" -> if (editing) "图片修改完成" else "图片生成完成"
            "failed" -> "图片生成失败"
            "cancelled" -> "图片生成已停止"
            "interrupted" -> "图片生成已中断"
            "running" -> if (context.loading) {
                if (editing) "正在修改图片" else "正在生成图片"
            } else "图片生成已中断"
            else -> if (context.content.getStringContent("status") == "invalid_arguments") "图片参数有误"
                else if (context.tool.isExecuted) "图片生成失败" else if (editing) "修改图片" else "生成图片"
        }
    }

    override fun hasSummary(context: ToolUIContext) = true

    @Composable
    override fun Summary(context: ToolUIContext) {
        val task = context.tool.chatImageTask
        if (task?.error != null) {
            Text(task.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        } else if (task == null && context.tool.isExecuted) {
            context.content.getStringContent("error")?.let {
                Text(it.substringBefore('\n'), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        task?.let {
            Text(
                "${it.images.size}/${it.request.count} 张 · ${if (it.request.size == "auto") "自动尺寸" else it.request.size}",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }

    @Composable
    override fun Preview(context: ToolUIContext, onDismissRequest: () -> Unit) {
        Column(
            modifier = Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(title(context), style = MaterialTheme.typography.titleMedium)
            Summary(context)
            val prompt = context.tool.chatImageTask?.request?.prompt ?: context.arguments.getStringContent("prompt")
            prompt?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            context.tool.output.filterIsInstance<me.rerere.ai.ui.UIMessagePart.Image>().forEach { image ->
                ZoomableAsyncImage(model = image.url, contentDescription = "生成的图片", modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
