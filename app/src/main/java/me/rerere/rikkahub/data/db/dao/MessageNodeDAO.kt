package me.rerere.rikkahub.data.db.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.RawQuery
import androidx.room.Update
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import me.rerere.rikkahub.data.db.entity.MessageNodeEntity

@Dao
interface MessageNodeDAO {
    // 用与 messages 相同的 JSON 编码来查，保守地把所有分支里出现过的 URL 都算作引用
    @Query("SELECT EXISTS(SELECT 1 FROM message_node WHERE instr(messages, :encodedFileUrl) > 0)")
    suspend fun hasFileReference(encodedFileUrl: String): Boolean

    @Query("SELECT COUNT(*) FROM message_node WHERE conversation_id = :id")
    suspend fun countNodes(id: String): Int

    @Query("SELECT * FROM message_node WHERE conversation_id = :conversationId ORDER BY node_index ASC")
    suspend fun getNodesOfConversation(conversationId: String): List<MessageNodeEntity>

    @Query(
        "SELECT * FROM message_node WHERE id IN (" +
            "SELECT id FROM message_node WHERE conversation_id = :conversationId " +
            "ORDER BY node_index, rowid LIMIT :limit OFFSET :offset) ORDER BY node_index, rowid"
    )
    suspend fun getNodesOfConversationPaged(
        conversationId: String,
        limit: Int,
        offset: Int
    ): List<MessageNodeEntity>

    @Query("SELECT * FROM message_node WHERE id = :nodeId AND conversation_id = :conversationId LIMIT 1")
    suspend fun getNodeByIdOfConversation(nodeId: String, conversationId: String): MessageNodeEntity?

    @Query(
        "SELECT * FROM message_node WHERE conversation_id = :conversationId " +
            "AND node_index BETWEEN :startIndex AND :endIndex ORDER BY node_index ASC"
    )
    suspend fun getNodesInRange(
        conversationId: String,
        startIndex: Int,
        endIndex: Int,
    ): List<MessageNodeEntity>

    @Query("SELECT COALESCE(SUM(length(messages)), 0) FROM message_node WHERE conversation_id IN (:conversationIds)")
    suspend fun getSerializedLengthOfConversations(conversationIds: List<String>): Long

    @Query(
        "SELECT COALESCE(SUM(length(messages)), 0) AS serializedLength, " +
            "COALESCE(SUM(select_index), 0) AS selectIndexSum, " +
            "COUNT(*) AS nodeCount " +
            "FROM message_node WHERE conversation_id IN (:conversationIds)"
    )
    suspend fun getMessageNodeContentVersion(conversationIds: List<String>): MessageNodeContentVersion

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(nodes: List<MessageNodeEntity>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(node: MessageNodeEntity)

    @Update
    suspend fun update(node: MessageNodeEntity)

    @Query("SELECT id, node_index AS position, select_index AS selected FROM message_node WHERE conversation_id = :id")
    suspend fun layout(id: String): List<NodeLayout>

    @Query("UPDATE message_node SET node_index = :position, select_index = :selected WHERE id = :id AND conversation_id = :owner")
    suspend fun setLayout(owner: String, id: String, position: Int, selected: Int)

    @Query("DELETE FROM message_node WHERE conversation_id = :owner AND id IN (:ids)")
    suspend fun deleteNodes(owner: String, ids: List<String>)

    @Query("SELECT * FROM message_node WHERE conversation_id = :owner AND id IN (:ids)")
    suspend fun loadNodes(owner: String, ids: List<String>): List<MessageNodeEntity>

    @Insert
    suspend fun insertNew(nodes: List<MessageNodeEntity>)

    @Query("DELETE FROM message_node WHERE conversation_id = :conversationId")
    suspend fun deleteByConversation(conversationId: String)

    @Query("DELETE FROM message_node WHERE id = :nodeId")
    suspend fun deleteById(nodeId: String)

    // 使用 @RawQuery 绕过 Room 编译期校验，以便使用 json_each() 虚拟表
    @RawQuery
    suspend fun getTokenStatsRaw(query: SupportSQLiteQuery): MessageTokenStats

    @RawQuery
    suspend fun getMessageCountPerDayRaw(query: SupportSQLiteQuery): List<MessageDayCount>
}

data class NodeLayout(val id: String, val position: Int, val selected: Int)

data class MessageTokenStats(
    val totalMessages: Int = 0,
    val promptTokens: Long = 0,
    val completionTokens: Long = 0,
    val cachedTokens: Long = 0,
)

/**
 * 消息节点内容版本指纹（SQL 聚合，不读取大消息正文）：
 * - [serializedLength]：消息序列化总长度；
 * - [selectIndexSum]：各节点当前选中分支 select_index 之和。分支切换（selectMessageNode）
 *   只改写 select_index，消息长度与 conversation.update_at 都可能不变，必须纳入版本；
 * - [nodeCount]：节点总数。
 */
data class MessageNodeContentVersion(
    val serializedLength: Long,
    val selectIndexSum: Long,
    val nodeCount: Long,
) {
    companion object {
        val EMPTY = MessageNodeContentVersion(0L, 0L, 0L)
    }
}

data class MessageDayCount(val day: String, val count: Int)

// SQLite json_each() 展开 messages JSON 数组，json_extract() 提取 Token 字段并聚合
private val TOKEN_STATS_SQL = SimpleSQLiteQuery(
    "SELECT COUNT(*) AS totalMessages, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.promptTokens') AS INTEGER)), 0) AS promptTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.completionTokens') AS INTEGER)), 0) AS completionTokens, " +
        "COALESCE(SUM(CAST(json_extract(j.value, '$.usage.cachedTokens') AS INTEGER)), 0) AS cachedTokens " +
        "FROM message_node mn, json_each(mn.messages) j"
)

suspend fun MessageNodeDAO.getTokenStats(): MessageTokenStats = getTokenStatsRaw(TOKEN_STATS_SQL)

// 按用户消息的 createdAt 字段（LocalDateTime ISO 字符串前10位即日期）统计每日消息数
suspend fun MessageNodeDAO.getMessageCountPerDay(startDate: String): List<MessageDayCount> =
    getMessageCountPerDayRaw(
        SimpleSQLiteQuery(
            "SELECT substr(json_extract(j.value, '$.createdAt'), 1, 10) AS day, " +
                "COUNT(*) AS count " +
                "FROM message_node mn, json_each(mn.messages) j " +
                "WHERE json_extract(j.value, '$.role') = 'user' " +
                "AND json_extract(j.value, '$.createdAt') >= ? " +
                "GROUP BY day",
            arrayOf(startDate)
        )
    )

