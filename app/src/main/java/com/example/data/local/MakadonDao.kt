package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface MakadonDao {

    // ---- Conversations ----
    @Query(
        """
        SELECT * FROM conversations
        WHERE userId = :userId
        ORDER BY pinned DESC, lastMessageAtMillis DESC, updatedAtMillis DESC
        """
    )
    fun observeAllConversations(userId: String): Flow<List<ConversationEntity>>

    @Query(
        """
        SELECT * FROM conversations
        WHERE userId = :userId AND chatType = :chatType
        ORDER BY pinned DESC, lastMessageAtMillis DESC, updatedAtMillis DESC
        """
    )
    fun observeConversationsByType(userId: String, chatType: String): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE chatId = :chatId LIMIT 1")
    suspend fun getConversation(chatId: String): ConversationEntity?

    @Query("SELECT * FROM conversations WHERE userId = :userId ORDER BY pinned DESC, lastMessageAtMillis DESC, updatedAtMillis DESC")
    suspend fun getAllConversationsForUser(userId: String): List<ConversationEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversation(entity: ConversationEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertConversations(entities: List<ConversationEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertConversationsIfAbsent(entities: List<ConversationEntity>)

    @Query("UPDATE conversations SET unreadCount = 0 WHERE chatId = :chatId")
    suspend fun clearConversationUnread(chatId: String)

    @Query("UPDATE conversations SET pinned = :pinned WHERE chatId = :chatId")
    suspend fun updateConversationPinned(chatId: String, pinned: Boolean)

    @Query("UPDATE conversations SET muted = :muted WHERE chatId = :chatId")
    suspend fun updateConversationMuted(chatId: String, muted: Boolean)

    @Query("DELETE FROM conversations WHERE chatId = :chatId")
    suspend fun deleteConversation(chatId: String)

    @Query("DELETE FROM conversations WHERE userId = :userId AND chatId NOT IN (:keepChatIds)")
    suspend fun pruneConversationsNotIn(userId: String, keepChatIds: List<String>)

    @Query("DELETE FROM conversations WHERE userId = :userId")
    suspend fun clearConversationsForUser(userId: String)

    // ---- Messages ----
    @Query(
        """
        SELECT * FROM (
            SELECT * FROM messages
            WHERE chatId = :chatId
            ORDER BY createdAtMillis DESC, messageId DESC
            LIMIT :limit
        ) ORDER BY createdAtMillis ASC, messageId ASC
        """
    )
    fun observeRecentMessages(chatId: String, limit: Int): Flow<List<MessageEntity>>

    @Query("SELECT COUNT(*) FROM messages WHERE chatId = :chatId")
    suspend fun countMessagesInChat(chatId: String): Int

    @Query("SELECT * FROM messages WHERE messageId = :messageId LIMIT 1")
    suspend fun getMessage(messageId: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY createdAtMillis ASC, messageId ASC LIMIT 1")
    suspend fun getOldestMessage(chatId: String): MessageEntity?

    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY createdAtMillis ASC, messageId ASC")
    suspend fun getAllMessagesForChat(chatId: String): List<MessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessage(entity: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertMessages(entities: List<MessageEntity>)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertMessagesIfAbsent(entities: List<MessageEntity>)

    @Query(
        """
        UPDATE messages
        SET localSyncState = :syncState,
            serverStatus = :serverStatus,
            lastError = :lastError,
            retryCount = :retryCount
        WHERE messageId = :messageId
        """
    )
    suspend fun updateMessageSyncState(
        messageId: String,
        syncState: String,
        serverStatus: String,
        lastError: String?,
        retryCount: Int,
    )

    @Query(
        """
        UPDATE messages
        SET text = :newText, edited = 1, editedAtMillis = :editedAtMillis, updatedAtMillis = :editedAtMillis
        WHERE messageId = :messageId
        """
    )
    suspend fun markMessageEditedLocal(messageId: String, newText: String, editedAtMillis: Long)

    @Query(
        """
        UPDATE messages
        SET text = 'Message deleted', deleted = 1, attachmentThumbBase64 = '', attachmentUrl = '', updatedAtMillis = :updatedAtMillis
        WHERE messageId = :messageId
        """
    )
    suspend fun markMessageDeletedLocal(messageId: String, updatedAtMillis: Long)

    // ---- Groups ----
    @Query("SELECT * FROM groups WHERE groupId = :groupId LIMIT 1")
    fun observeGroup(groupId: String): Flow<GroupEntity?>

    @Query("SELECT * FROM groups WHERE groupId = :groupId LIMIT 1")
    suspend fun getGroup(groupId: String): GroupEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGroup(entity: GroupEntity)

    @Query("DELETE FROM groups WHERE groupId = :groupId")
    suspend fun deleteGroup(groupId: String)

    // ---- Group Members ----
    @Query("SELECT * FROM group_members WHERE groupId = :groupId ORDER BY isAdmin DESC, displayName ASC")
    fun observeGroupMembers(groupId: String): Flow<List<GroupMemberEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertGroupMembers(entities: List<GroupMemberEntity>)

    @Query("DELETE FROM group_members WHERE groupId = :groupId")
    suspend fun clearGroupMembers(groupId: String)

    @Transaction
    suspend fun replaceGroupMembers(groupId: String, entities: List<GroupMemberEntity>) {
        clearGroupMembers(groupId)
        if (entities.isNotEmpty()) {
            upsertGroupMembers(entities)
        }
    }

    // ---- Offline Outbox Queue ----
    @Query("SELECT * FROM outbox_messages WHERE status IN ('PENDING', 'FAILED') ORDER BY createdAtMillis ASC")
    suspend fun getQueuedOutboxMessages(): List<OutboxMessageEntity>

    @Query("SELECT * FROM outbox_messages WHERE status = 'PENDING' ORDER BY createdAtMillis ASC")
    suspend fun getPendingOutboxMessages(): List<OutboxMessageEntity>

    @Query("SELECT COUNT(*) FROM outbox_messages WHERE senderId = :userId AND status IN ('PENDING', 'SENDING')")
    fun observePendingOutboxCount(userId: String): Flow<Int>

    @Query("SELECT * FROM outbox_messages WHERE messageId = :messageId LIMIT 1")
    suspend fun getOutboxMessage(messageId: String): OutboxMessageEntity?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun enqueueOutboxIfAbsent(entity: OutboxMessageEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertOutbox(entity: OutboxMessageEntity)

    @Query("UPDATE outbox_messages SET status = :status, retryCount = :retryCount, lastError = :lastError WHERE messageId = :messageId")
    suspend fun updateOutboxStatus(messageId: String, status: String, retryCount: Int, lastError: String?)

    @Query("UPDATE outbox_messages SET status = 'PENDING' WHERE status = 'SENDING'")
    suspend fun resetStuckOutboxSending(): Int

    @Query("UPDATE messages SET localSyncState = 'PENDING', serverStatus = 'PENDING' WHERE localSyncState = 'SENDING'")
    suspend fun resetStuckMessagesSending(): Int

    @Transaction
    suspend fun resetStuckSendingMessages() {
        resetStuckOutboxSending()
        resetStuckMessagesSending()
    }

    @Query("SELECT messageId FROM outbox_messages WHERE chatId = :chatId")
    suspend fun getOutboxMessageIdsForChat(chatId: String): List<String>

    @Transaction
    suspend fun enqueueOutgoingAtomic(
        message: MessageEntity,
        outbox: OutboxMessageEntity,
        chatId: String,
        userId: String,
        chatType: String,
        peerId: String,
        displayName: String,
        subtitle: String,
        photoUrl: String,
        preview: String,
        senderId: String,
        senderName: String,
        messageType: String,
        status: String,
        now: Long,
    ) {
        upsertMessage(message)
        enqueueOutboxIfAbsent(outbox)
        val existingConv = getConversation(chatId)
        upsertConversation(
            (existingConv ?: ConversationEntity(
                chatId = chatId,
                userId = userId,
                chatType = chatType,
                peerId = peerId,
                displayName = displayName,
                subtitle = subtitle,
                photoUrl = photoUrl,
                memberCount = 2,
            )).copy(
                lastMessageText = preview,
                lastMessageSenderId = senderId,
                lastMessageSenderName = senderName,
                lastMessageType = messageType,
                lastMessageStatus = status,
                lastMessageAtMillis = now,
                unreadCount = 0L,
                updatedAtMillis = now,
            )
        )
    }

    @Query("DELETE FROM outbox_messages WHERE messageId = :messageId")
    suspend fun removeOutboxMessage(messageId: String)
}
