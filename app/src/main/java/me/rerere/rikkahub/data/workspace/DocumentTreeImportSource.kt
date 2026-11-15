package me.rerere.rikkahub.data.workspace

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import me.rerere.workspace.WorkspaceImportDocument
import java.io.InputStream

internal class DocumentTreeImportSource private constructor(
    private val resolver: ContentResolver,
    private val uri: Uri,
    override val name: String,
    override val isDirectory: Boolean,
) : WorkspaceImportDocument {
    override fun children(): List<WorkspaceImportDocument> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
            uri, DocumentsContract.getDocumentId(uri),
        )
        val cursor = resolver.query(childrenUri, COLUMNS, null, null, null)
            ?: error("无法读取文件夹：$name")
        return cursor.use {
            check(!it.extras.getBoolean(DocumentsContract.EXTRA_LOADING)) { "文件夹正在加载，请稍后重试：$name" }
            val error = it.extras.getString(DocumentsContract.EXTRA_ERROR)
            check(error.isNullOrBlank()) { "无法读取文件夹：$name，$error" }
            buildList {
                while (it.moveToNext()) {
                    val documentId = it.getString(0) ?: error("无法读取文件夹项目：$name")
                    add(DocumentTreeImportSource(
                        resolver = resolver,
                        uri = DocumentsContract.buildDocumentUriUsingTree(uri, documentId),
                        name = it.getString(1) ?: error("无法读取文件名：$name"),
                        isDirectory = it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                    ))
                }
            }
        }
    }

    override fun openInputStream(): InputStream =
        resolver.openInputStream(uri) ?: error("无法读取文件：$name")

    companion object {
        private val COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )

        fun fromTreeUri(resolver: ContentResolver, treeUri: Uri): WorkspaceImportDocument {
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
            val cursor = resolver.query(uri, COLUMNS, null, null, null) ?: error("无法读取所选文件夹")
            return cursor.use {
                check(it.moveToFirst()) { "所选文件夹不存在或无法读取" }
                DocumentTreeImportSource(
                    resolver = resolver,
                    uri = uri,
                    name = it.getString(1) ?: error("无法读取文件夹名称"),
                    isDirectory = it.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                )
            }
        }
    }
}
