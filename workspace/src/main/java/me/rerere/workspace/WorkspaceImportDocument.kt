package me.rerere.workspace

import java.io.InputStream

interface WorkspaceImportDocument {
    val name: String
    val isDirectory: Boolean
    fun children(): List<WorkspaceImportDocument>
    fun openInputStream(): InputStream
}
