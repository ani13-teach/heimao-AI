package me.rerere.rikkahub.data.db.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    indices = [Index(value = ["conversation_number"], unique = true)]
)
data class ConversationEntity(
    @PrimaryKey
    val id: String,
    @ColumnInfo("assistant_id", defaultValue = "0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
    val assistantId: String,
    @ColumnInfo("title")
    val title: String,
    @ColumnInfo("nodes")
    val nodes: String,
    @ColumnInfo("create_at")
    val createAt: Long,
    @ColumnInfo("update_at")
    val updateAt: Long,
    @ColumnInfo("suggestions", defaultValue = "[]")
    val chatSuggestions: String,
    @ColumnInfo("is_pinned", defaultValue = "0")
    val isPinned: Boolean,
    @ColumnInfo("custom_system_prompt", defaultValue = "")
    val customSystemPrompt: String = "",
    @ColumnInfo("mode_injection_ids", defaultValue = "[]")
    val modeInjectionIds: String = "[]",
    @ColumnInfo("workspace_id")
    val workspaceId: String? = null,
    @ColumnInfo("workspace_cwd", defaultValue = "")
    val workspaceCwd: String = "",
    @ColumnInfo("folder_id", defaultValue = "")
    val folderId: String = "",
    @ColumnInfo("conversation_number", defaultValue = "0")
    val conversationNumber: Long = 0,
    @ColumnInfo("summary_source_assistant_id", defaultValue = "")
    val summarySourceAssistantId: String = "",
    @ColumnInfo("summary_source_conversation_ids", defaultValue = "[]")
    val summarySourceConversationIds: String = "[]",
    @ColumnInfo("chat_model_id")
    val chatModelId: String? = null,
    @ColumnInfo("summary_context", defaultValue = "")
    val summaryContext: String = "",
)
