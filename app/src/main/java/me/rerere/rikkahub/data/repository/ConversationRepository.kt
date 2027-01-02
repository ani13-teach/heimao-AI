package me.rerere.rikkahub.data.repository

import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.PagingSource
import androidx.paging.map
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.db.AppDatabase
import me.rerere.rikkahub.data.db.fts.MessageFtsManager
import me.rerere.rikkahub.data.db.fts.MessageSearchSort
import me.rerere.rikkahub.data.db.dao.ConversationDAO
import me.rerere.rikkahub.data.db.dao.FavoriteDAO
import me.rerere.rikkahub.data.db.dao.MessageNodeContentVersion
import me.rerere.rikkahub.data.db.dao.MessageNodeDAO
import me.rerere.rikkahub.data.db.entity.ConversationEntity
import me.rerere.rikkahub.data.files.FilesManager
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.ContextBlock
import me.rerere.rikkahub.data.model.MessageNode
import me.rerere.rikkahub.utils.JsonInstant
import java.time.Instant
import kotlin.uuid.Uuid

internal fun mergeConversationForRegularUpdate(
    incoming: Conversation,
    existing: ConversationEntity,
): Conversation = incoming.copy(
    assistantId = Uuid.parse(existing.assistantId),
    isPinned = existing.isPinned,
    folderId = existing.folderId.ifEmpty { null }?.let(Uuid::parse),
    conversationNumber = existing.conversationNumber,
    workspaceCwd = existing.workspaceCwd.ifEmpty { null },
    chatModelId = existing.chatModelId?.let(Uuid::parse),
)

/** Shared by checkpoints and their NonCancellable compensation within one generation. */
internal class GenerationConversationCommitState(initiallyPersisted: Boolean) {
    var requiresExisting: Boolean = initiallyPersisted
        private set

    fun requireValidTarget(conversation: Conversation, existingAssistantId: String?) {
        if (existingAssistantId == null) {
            if (requiresExisting || !conversation.newConversation || conversation.conversationNumber != 0L) {
                throw CancellationException("Generation conversation no longer exists")
            }
        } else if (existingAssistantId != conversation.assistantId.toString()) {
            throw CancellationException("Generation conversation owner changed")
        }
    }

    fun recordPersisted() {
        requiresExisting = true
    }
}

class ConversationRepository(
    private val conversationDAO: ConversationDAO,
    private val messageNodeDAO: MessageNodeDAO,
    private val favoriteDAO: FavoriteDAO,
    private val database: AppDatabase,
    private val filesManager: FilesManager,
    private val messageFtsManager: MessageFtsManager,
) {
    companion object {
        private const val HISTORY_PAGE = 64
        private const val PAGE_SIZE = 20
        private const val INITIAL_LOAD_SIZE = 40
        private const val SUMMARY_QUERY_BATCH_SIZE = 500
        private const val SUMMARY_MAX_SERIALIZED_SOURCE_CHARACTERS = 16_000_000L
    }

    suspend fun hasFileReference(fileUrl: String): Boolean =
        messageNodeDAO.hasFileReference(JsonInstant.encodeToString(fileUrl))

    suspend fun getRecentConversations(assistantId: Uuid, limit: Int = 10): List<Conversation> =
        conversationDAO.getRecentConversationsOfAssistant(
            assistantId = assistantId.toString(),
            limit = limit,
        ).map(::conversationSummaryToConversation)

    fun getConversationsOfAssistant(assistantId: Uuid): Flow<List<Conversation>> =
        conversationDAO.getConversationSummariesOfAssistant(assistantId.toString())
            .map { entities -> entities.map(::conversationSummaryToConversation) }

    fun getConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getUnfiledConversationsOfAssistantPaging(assistantId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun getConversationsOfFolderPaging(folderId: Uuid): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.getConversationsOfFolderPaging(folderId.toString()) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    suspend fun getConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.getConversationsOfAssistantPaging(assistantId.toString())
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun searchConversationsOfAssistantPage(
        assistantId: Uuid,
        titleKeyword: String,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        val pagingSource = conversationDAO.searchConversationsOfAssistantPaging(
            assistantId = assistantId.toString(),
            searchText = titleKeyword
        )
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    suspend fun getUnfiledConversationsOfAssistantPage(
        assistantId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getUnfiledConversationsOfAssistantPaging(assistantId.toString()),
        offset,
        limit,
    )

    suspend fun getConversationsOfFolderPage(
        folderId: Uuid,
        offset: Int,
        limit: Int,
    ): ConversationPageResult = loadConversationPage(
        conversationDAO.getConversationsOfFolderPaging(folderId.toString()),
        offset,
        limit,
    )

    private suspend fun loadConversationPage(
        pagingSource: PagingSource<Int, LightConversationEntity>,
        offset: Int,
        limit: Int,
    ): ConversationPageResult {
        return try {
            when (
                val result = pagingSource.load(
                    PagingSource.LoadParams.Refresh(
                        key = if (offset == 0) null else offset,
                        loadSize = limit,
                        placeholdersEnabled = false
                    )
                )
            ) {
                is PagingSource.LoadResult.Page -> ConversationPageResult(
                    items = result.data.map { entity ->
                        conversationSummaryToConversation(entity)
                    },
                    nextOffset = result.nextKey
                )

                is PagingSource.LoadResult.Error -> throw result.throwable
                is PagingSource.LoadResult.Invalid -> ConversationPageResult(emptyList(), null)
            }
        } finally {
            pagingSource.invalidate()
        }
    }

    fun searchConversations(titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversations(titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsPaging(titleKeyword: String): Flow<PagingData<Conversation>> = Pager(
        config = PagingConfig(
            pageSize = PAGE_SIZE,
            initialLoadSize = INITIAL_LOAD_SIZE,
            enablePlaceholders = false
        ),
        pagingSourceFactory = { conversationDAO.searchConversationsPaging(titleKeyword) }
    ).flow.map { pagingData ->
        pagingData.map { entity ->
            conversationSummaryToConversation(entity)
        }
    }

    fun searchConversationsOfAssistant(assistantId: Uuid, titleKeyword: String): Flow<List<Conversation>> {
        return conversationDAO
            .searchConversationsOfAssistant(assistantId.toString(), titleKeyword)
            .map { flow ->
                flow.map { entity ->
                    conversationEntityToConversation(entity, emptyList())
                }
            }
    }

    fun searchConversationsOfAssistantPaging(assistantId: Uuid, titleKeyword: String): Flow<PagingData<Conversation>> =
        Pager(
            config = PagingConfig(
                pageSize = PAGE_SIZE,
                initialLoadSize = INITIAL_LOAD_SIZE,
                enablePlaceholders = false
            ),
            pagingSourceFactory = {
                conversationDAO.searchConversationsOfAssistantPaging(
                    assistantId.toString(),
                    titleKeyword
                )
            }
        ).flow.map { pagingData ->
            pagingData.map { entity ->
                conversationSummaryToConversation(entity)
            }
        }

    internal suspend fun ownerOf(id: Uuid): Uuid? = conversationDAO.getAssistantId(id.toString())?.let(Uuid::parse)

    suspend fun getConversationById(uuid: Uuid): Conversation? {
        val entity = conversationDAO.getConversationById(uuid.toString())
        return if (entity != null) {
            val nodes = loadMessageNodes(entity.id)
            conversationEntityToConversation(entity, nodes)
        } else null
    }

    internal suspend fun openHistory(id: Uuid): Conversation? = database.withTransaction {
        val entity = conversationDAO.getConversationById(id.toString()) ?: return@withTransaction null
        val count = messageNodeDAO.countNodes(entity.id)
        val start = (count - HISTORY_PAGE).coerceAtLeast(0)
        val tail = loadMessageNodes(entity.id, start, count)
        check(tail.size == count - start) { "Incomplete history window" }
        if (tail.any { it.messages.isEmpty() }) return@withTransaction getConversationById(id)
        conversationEntityToConversation(entity, tail).copy(historyStart = start)
    }

    internal suspend fun loadHistoryBefore(current: Conversation, all: Boolean): List<MessageNode> =
        database.withTransaction {
            val id = current.id.toString()
            check(ownerOf(current.id) == current.assistantId) { "Conversation owner changed" }
            check(messageNodeDAO.countNodes(id) == current.historyStart + current.messageNodes.size) {
                "Conversation history changed"
            }
            val start = if (all) 0 else (current.historyStart - HISTORY_PAGE).coerceAtLeast(0)
            val page = loadMessageNodes(id, start, current.historyStart)
            check(page.size == current.historyStart - start) { "Incomplete history page" }
            // Empty legacy nodes are filtered by the session, so don't reuse a filtered count as a SQL offset.
            if (start > 0 && page.any { it.messages.isEmpty() }) loadMessageNodes(id, 0, start) + page else page
        }

    suspend fun getConversationSummariesOfAssistantByIds(
        assistantId: Uuid,
        conversationIds: List<Uuid>,
    ): List<Conversation> {
        if (conversationIds.isEmpty()) return emptyList()
        val summaries = getLightConversationEntitiesByIdsOfAssistant(
            assistantId = assistantId,
            conversationIds = conversationIds,
        ).associateBy { it.id }
        return conversationIds.mapNotNull { id ->
            summaries[id.toString()]?.let(::conversationSummaryToConversation)
        }
    }

    suspend fun getFullConversationsOfAssistantByIds(
        assistantId: Uuid,
        conversationIds: List<Uuid>,
        maxSerializedCharacters: Long = SUMMARY_MAX_SERIALIZED_SOURCE_CHARACTERS,
    ): List<Conversation> {
        if (conversationIds.isEmpty()) return emptyList()
        require(maxSerializedCharacters > 0) { "maxSerializedCharacters must be positive" }
        val entities = getConversationEntitiesByIdsOfAssistant(
            assistantId = assistantId,
            conversationIds = conversationIds,
        ).associateBy { it.id }
        val orderedEntities = conversationIds.mapNotNull { entities[it.toString()] }
        if (orderedEntities.size == conversationIds.size) {
            val serializedLength = messageNodeDAO.getSerializedLengthOfConversations(
                orderedEntities.map { it.id }
            )
            require(serializedLength <= maxSerializedCharacters) {
                "Conversation summary source exceeds the serialized size limit"
            }
        }
        return orderedEntities.map { entity ->
            conversationEntityToConversation(entity, loadMessageNodes(entity.id))
        }
    }

    /**
     * 轻量内容版本字段：指定会话消息节点的序列化总长度（SQL 聚合，不读取大内容）。
     * 用于 summaryContext 缓存写入前的一致性校验；等长内容替换无法区分，不作为内容指纹。
     */
    suspend fun getSerializedLengthOfConversations(conversationIds: List<Uuid>): Long {
        if (conversationIds.isEmpty()) return 0L
        return messageNodeDAO.getSerializedLengthOfConversations(conversationIds.map { it.toString() })
    }

    /**
     * 轻量内容版本指纹：指定会话消息节点的 [MessageNodeContentVersion]（SQL 聚合，不读取大内容）。
     * 除序列化总长度外还包含 select_index 之和与节点数：分支切换只改 select_index，
     * 长度与 update_at 都可能不变，必须纳入版本用于 summaryContext 缓存写入前的一致性校验；
     * 等长内容替换无法区分，不作为内容指纹。
     */
    suspend fun getMessageNodeContentVersion(conversationIds: List<Uuid>): MessageNodeContentVersion {
        if (conversationIds.isEmpty()) return MessageNodeContentVersion.EMPTY
        return messageNodeDAO.getMessageNodeContentVersion(conversationIds.map { it.toString() })
    }

    private suspend fun getLightConversationEntitiesByIdsOfAssistant(
        assistantId: Uuid,
        conversationIds: List<Uuid>,
    ): List<LightConversationEntity> = conversationIds
        .distinct()
        .chunked(SUMMARY_QUERY_BATCH_SIZE)
        .flatMap { batch ->
            conversationDAO.getConversationSummariesByIdsOfAssistant(
                assistantId = assistantId.toString(),
                ids = batch.map { it.toString() },
            )
        }

    private suspend fun getConversationEntitiesByIdsOfAssistant(
        assistantId: Uuid,
        conversationIds: List<Uuid>,
    ): List<ConversationEntity> = conversationIds
        .distinct()
        .chunked(SUMMARY_QUERY_BATCH_SIZE)
        .flatMap { batch ->
            conversationDAO.getConversationsByIdsOfAssistant(
                assistantId = assistantId.toString(),
                ids = batch.map { it.toString() },
            )
        }

    suspend fun createSummaryConversation(
        sourceAssistantId: Uuid,
        summarizerAssistantId: Uuid,
        sourceConversationIds: List<Uuid>,
        title: String,
    ): Conversation {
        val normalizedIds = sourceConversationIds.distinct()
        require(normalizedIds.isNotEmpty()) { "At least one source conversation is required" }
        val sources = getConversationSummariesOfAssistantByIds(sourceAssistantId, normalizedIds)
        require(sources.size == normalizedIds.size) {
            "One or more source conversations do not belong to the selected assistant"
        }

        val summaryConversation = Conversation(
            assistantId = summarizerAssistantId,
            title = title,
            messageNodes = emptyList(),
            summarySourceAssistantId = sourceAssistantId,
            summarySourceConversationIds = normalizedIds,
        )
        insertConversation(summaryConversation)
        return getConversationById(summaryConversation.id)
            ?: error("Failed to load created summary conversation")
    }

    suspend fun existsConversationById(uuid: Uuid): Boolean {
        return conversationDAO.existsById(uuid.toString())
    }

    suspend fun countConversations(): Int {
        return conversationDAO.countAll()
    }

    private val nodeWriter = ConversationNodeWriter(database, messageNodeDAO, messageFtsManager)

    suspend fun insertConversation(conversation: Conversation): Conversation {
        val persistedConversation = nodeWriter.write {
            val numberedConversation = assignConversationNumber(conversation.copy(workspaceCwd = null))
            conversationDAO.insert(
                conversationToConversationEntity(numberedConversation)
            )
            numberedConversation
        }
        return persistedConversation
    }

    suspend fun updateConversation(conversation: Conversation): Conversation {
        val persistedConversation = nodeWriter.write {
            val existing = conversationDAO.getConversationById(conversation.id.toString())
                ?: error("Conversation no longer exists")
            val numberedConversation = mergeConversationForRegularUpdate(conversation, existing)
            conversationDAO.update(
                conversationToConversationEntity(numberedConversation)
            )
            numberedConversation
        }
        return persistedConversation
    }

    /** Existence, owner, originals and immutable blocks are checked/written in one transaction. */
    internal suspend fun commitGenerationConversation(
        conversation: Conversation,
        commitState: GenerationConversationCommitState,
        contextBlocks: List<ContextBlock> = emptyList(),
    ): Conversation {
        val persisted = nodeWriter.write {
            val existing = conversationDAO.getConversationById(conversation.id.toString())
            commitState.requireValidTarget(conversation, existing?.assistantId)
            val value = if (existing == null) {
                assignConversationNumber(conversation.copy(workspaceCwd = null))
            } else mergeConversationForRegularUpdate(conversation, existing)
            if (existing == null) conversationDAO.insert(conversationToConversationEntity(value))
            else conversationDAO.update(conversationToConversationEntity(value))
            require(contextBlocks.all { it.conversationId == value.id && it.assistantId == value.assistantId }) {
                "Context block does not belong to generation conversation"
            }
            val blocks = ContextBlockRepository(database)
            val stored = blocks.getBlocks(value.id).associateBy { it.id }
            check(contextBlocks.all { block -> stored[block.id]?.let { it == block } ?: true }) {
                "Stored context block differs from request"
            }
            blocks.insertBlocks(contextBlocks.filterNot { it.id in stored })
            value
        }
        commitState.recordPersisted()
        return persisted
    }

    private suspend fun assignConversationNumber(conversation: Conversation): Conversation {
        conversationDAO.ensureConversationNumberSequence()
        if (conversation.conversationNumber > 0) {
            val numberOwner = conversationDAO.getConversationIdByNumber(conversation.conversationNumber)
            if (numberOwner == null || numberOwner == conversation.id.toString()) {
                require(conversation.conversationNumber < Long.MAX_VALUE) {
                    "Conversation number is too large"
                }
                conversationDAO.ensureNextConversationNumber(conversation.conversationNumber + 1)
                return conversation
            }
        }

        val number = conversationDAO.getNextConversationNumber()
            ?: throw IllegalStateException("Conversation number sequence is unavailable")
        require(number < Long.MAX_VALUE) { "Conversation number sequence is exhausted" }
        conversationDAO.incrementConversationNumber()
        return conversation.copy(conversationNumber = number)
    }

    suspend fun deleteConversation(conversation: Conversation) {
        // 获取完整的 Conversation（包含 messageNodes）以正确清理文件
        val fullConversation = if (conversation.historyStart != 0 || conversation.messageNodes.isEmpty()) {
            getConversationById(conversation.id) ?: conversation
        } else {
            conversation
        }
        database.withTransaction {
            nodeWriter.invalidate()
            messageFtsManager.deleteConversation(conversation.id.toString())
            // message_node 会通过 CASCADE 自动删除
            conversationDAO.delete(
                conversationToConversationEntity(fullConversation)
            )
        }
        filesManager.deleteChatFiles(fullConversation.files)
    }

    suspend fun searchMessages(
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        limit: Int = 50,
        assistantId: Uuid? = null,
    ) = messageFtsManager.search(keyword, sort, limit, assistantId?.toString())

    suspend fun searchMessagesOfAssistant(
        assistantId: Uuid,
        keyword: String,
        sort: MessageSearchSort = MessageSearchSort.RELEVANCE,
        limit: Int = 50,
        excludeConversationId: Uuid? = null,
    ) = messageFtsManager.searchForAssistant(
        assistantId = assistantId.toString(),
        keyword = keyword,
        sort = sort,
        limit = limit,
        excludeConversationId = excludeConversationId?.toString(),
    )

    suspend fun readConversationMessageWindow(
        assistantId: Uuid,
        conversationId: Uuid,
        nodeId: Uuid,
        messageId: Uuid,
        radius: Int,
    ): List<UIMessage> = database.readConversationMessageWindow(
        assistantId, conversationId, nodeId, messageId, radius,
    )

    suspend fun rebuildAllIndexes(onProgress: (current: Int, total: Int) -> Unit = { _, _ -> }) {
        database.withTransaction {
            messageFtsManager.deleteAll()
            val allIds = conversationDAO.getAllIds()
            val total = allIds.size
            allIds.forEachIndexed { index, id ->
                currentCoroutineContext().ensureActive()
                val entity = conversationDAO.getConversationById(id) ?: return@forEachIndexed
                val nodes = loadMessageNodes(entity.id)
                val conversation = conversationEntityToConversation(entity, nodes)
                messageFtsManager.indexConversation(conversation)
                onProgress(index + 1, total)
            }
            currentCoroutineContext().ensureActive()
        }
    }

    suspend fun deleteConversationOfAssistant(assistantId: Uuid) {
        getConversationsOfAssistant(assistantId).first().forEach { conversation ->
            deleteConversation(conversation)
        }
    }

    fun conversationToConversationEntity(conversation: Conversation): ConversationEntity {
        require(conversation.historyStart == 0) { "Cannot persist a partial conversation" }
        require(conversation.messageNodes.none { it.messages.any { message -> message.hasBase64Part() } })
        return ConversationEntity(
            id = conversation.id.toString(),
            title = conversation.title,
            nodes = "[]",  // nodes 现在存储在单独的表中
            createAt = conversation.createAt.toEpochMilli(),
            updateAt = conversation.updateAt.toEpochMilli(),
            assistantId = conversation.assistantId.toString(),
            chatSuggestions = JsonInstant.encodeToString(conversation.chatSuggestions),
            isPinned = conversation.isPinned,
            customSystemPrompt = conversation.customSystemPrompt ?: "",
            modeInjectionIds = JsonInstant.encodeToString(conversation.modeInjectionIds),
            workspaceId = null,
            workspaceCwd = conversation.workspaceCwd ?: "",
            folderId = conversation.folderId?.toString() ?: "",
            conversationNumber = conversation.conversationNumber,
            summarySourceAssistantId = conversation.summarySourceAssistantId?.toString() ?: "",
            summarySourceConversationIds = JsonInstant.encodeToString(
                conversation.summarySourceConversationIds.map { it.toString() }
            ),
            summaryContext = conversation.summaryContext,
            chatModelId = conversation.chatModelId?.toString(),
        )
    }

    fun conversationEntityToConversation(
        conversationEntity: ConversationEntity,
        messageNodes: List<MessageNode>
    ): Conversation {
        return Conversation(
            id = Uuid.parse(conversationEntity.id),
            title = conversationEntity.title,
            messageNodes = messageNodes.filter { it.messages.isNotEmpty() },
            createAt = Instant.ofEpochMilli(conversationEntity.createAt),
            updateAt = Instant.ofEpochMilli(conversationEntity.updateAt),
            assistantId = Uuid.parse(conversationEntity.assistantId),
            chatSuggestions = JsonInstant.decodeFromString(conversationEntity.chatSuggestions),
            isPinned = conversationEntity.isPinned,
            customSystemPrompt = conversationEntity.customSystemPrompt.ifEmpty { null },
            modeInjectionIds = JsonInstant.decodeFromString(conversationEntity.modeInjectionIds),
            workspaceCwd = conversationEntity.workspaceCwd.ifEmpty { null },
            folderId = conversationEntity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
            conversationNumber = conversationEntity.conversationNumber,
            summarySourceAssistantId = conversationEntity.summarySourceAssistantId
                .ifEmpty { null }
                ?.let { runCatching { Uuid.parse(it) }.getOrNull() },
            summarySourceConversationIds = runCatching {
                JsonInstant.decodeFromString<List<String>>(conversationEntity.summarySourceConversationIds)
                    .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            }.getOrDefault(emptyList()),
            summaryContext = conversationEntity.summaryContext,
            chatModelId = conversationEntity.chatModelId?.let(Uuid::parse),
        )
    }

    fun getPinnedConversations(): Flow<List<Conversation>> {
        return conversationDAO
            .getPinnedConversations()
            .map { flow ->
                flow.map { entity ->
                    conversationSummaryToConversation(entity)
                }
            }
    }

    suspend fun togglePinStatus(conversationId: Uuid) {
        conversationDAO.togglePin(conversationId.toString())
    }

    /**
     * 单列更新会话的文件夹归属，folderId 为 null 表示移出文件夹（未归类）。
     */
    suspend fun updateConversationFolderId(conversationId: Uuid, folderId: Uuid?) {
        conversationDAO.updateFolderId(
            id = conversationId.toString(),
            folderId = folderId?.toString() ?: ""
        )
    }

    private fun conversationSummaryToConversation(entity: LightConversationEntity): Conversation {
        return Conversation(
            id = Uuid.parse(entity.id),
            assistantId = Uuid.parse(entity.assistantId),
            title = entity.title,
            isPinned = entity.isPinned,
            createAt = Instant.ofEpochMilli(entity.createAt),
            updateAt = Instant.ofEpochMilli(entity.updateAt),
            conversationNumber = entity.conversationNumber,
            messageNodes = emptyList(),
            folderId = entity.folderId.ifEmpty { null }?.let { Uuid.parse(it) },
        )
    }

    internal suspend fun updateConversationChatModel(conversation: Conversation): Long {
        val modelId = requireNotNull(conversation.chatModelId)
        val existing = conversationDAO.getConversationById(conversation.id.toString())
        return if (existing == null) {
            check(conversation.newConversation && conversation.conversationNumber == 0L) {
                "Conversation no longer exists"
            }
            insertConversation(conversation).conversationNumber
        } else {
            check(conversationDAO.updateChatModel(
                conversation.id.toString(), conversation.assistantId.toString(), modelId.toString(),
            ) == 1) { "Conversation owner changed while selecting model" }
            existing.conversationNumber
        }
    }

    suspend fun updateConversationWorkspaceCwd(conversationId: Uuid, workspaceCwd: String?) {
        conversationDAO.updateWorkspaceCwd(conversationId.toString(), workspaceCwd.orEmpty())
    }

    suspend fun moveConversationToAssistant(conversationId: Uuid, assistantId: Uuid) {
        require(conversationDAO.moveToAssistant(conversationId.toString(), assistantId.toString()) == 1) {
            "Conversation not found"
        }
    }

    private suspend fun loadMessageNodes(
        conversationId: String,
        start: Int = 0,
        end: Int = Int.MAX_VALUE,
    ): List<MessageNode> {
        val favoriteNodeIds = favoriteDAO
            .getFavoriteNodeIdsOfConversation(conversationId)
            .mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            .toSet()

        return database.withTransaction {
            val nodes = mutableListOf<MessageNode>()
            var offset = start
            while (offset < end) {
                val page = messageNodeDAO.getNodesOfConversationPaged(conversationId, minOf(HISTORY_PAGE, end - offset), offset)
                if (page.isEmpty()) break
                page.forEach { entity ->
                    val messages = JsonInstant.decodeFromString<List<UIMessage>>(entity.messages)
                    val nodeId = Uuid.parse(entity.id)
                    nodes.add(
                        MessageNode(
                            id = nodeId,
                            messages = messages,
                            selectIndex = entity.selectIndex,
                            isFavorite = favoriteNodeIds.contains(nodeId)
                        )
                    )
                }
                offset += page.size
                if (page.size < HISTORY_PAGE) break
            }
            nodes
        }
    }

}

/**
 * 轻量级的会话查询结果，不包含 nodes 和 suggestions 字段
 */
data class LightConversationEntity(
    val id: String,
    val assistantId: String,
    val title: String,
    val isPinned: Boolean,
    val createAt: Long,
    val updateAt: Long,
    val conversationNumber: Long = 0,
    val folderId: String = "",
)

data class ConversationPageResult(
    val items: List<Conversation>,
    val nextOffset: Int?,
)
