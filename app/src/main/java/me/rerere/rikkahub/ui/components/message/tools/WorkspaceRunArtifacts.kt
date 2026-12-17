package me.rerere.rikkahub.ui.components.message.tools

import androidx.compose.runtime.Composable

internal object PythonWorkspaceToolUI : ToolUIRenderer by ShellToolUI {
    override val toolName: String = "workspace_python"
    @Composable override fun title(context: ToolUIContext): String = "运行 Python"
}
