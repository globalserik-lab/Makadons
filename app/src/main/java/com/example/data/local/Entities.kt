package com.example.data.local

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "conversations",
    indices = [
        Index(value = ["userId", "chatType"]),
        Index(value = ["pinned", "lastMessageAtMillis"]),
    ],
)
data class ConversationEntity(
    @PrimaryKey val chatId: String,
    val userId: String,
    val chatType: String,
    val peerId: String,
    val displayName: String,
    val subtitle: String,
    val photoUrl: String = "",
    val avatarThumbBase64: String = "",
    val memberCount: Int = 2,
    val lastMessageText: String = "",
    val lastMessageSenderId: String = "",
    val lastMessageSenderName: String = "",
    val lastMessageType: String = "TEXT",
    val lastMessageStatus: String = "SENT",
    val lastMessageAtMillis: Long = 0L,
    val unreadCount: Long = 0L,
    val muted: Boolean = false,
    val pinned: Boolean = false,
    val updatedAtMillis: Long = 0L,
)

@Entity(
    tableName = "messages",
    indices = [
        Index(value = ["chatId", "createdAtMillis"]),
        Index(value = ["localSyncState"]),
    ],
)
data class MessageEntity(
    @PrimaryKey val messageId: String,
    val chatId: String,
    val chatType: String,
    val senderId: String,
    val senderName: String = "",
    val senderPhotoUrl: String = "",
    val receiverId: String = "",
    val text: String,
    val messageType: String = "TEXT",
    val serverStatus: String = "SENT",
    val localSyncState: String = "SYNCED", // SYNCED, PENDING, SENDING, FAILED
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val attachmentName: String = "",
    val attachmentMimeType: String = "",
    val attachmentSizeBytes: Long = 0L,
    val attachmentUrl: String = "",
    val attachmentThumbBase64: String = "",
    val replyToMessageId: String = "",
    val replyToSenderId: String = "",
    val replyToSenderName: String = "",
    val replyToText: String = "",
    val replyToType: String = "",
    val createdAtMillis: Long = 0L,
    val deliveredAtMillis: Long = 0L,
    val readAtMillis: Long = 0L,
    val editedAtMillis: Long = 0L,
    val updatedAtMillis: Long = 0L,
    val retryCount: Int = 0,
    val lastError: String? = null,
)

@Entity(tableName = "groups")
data class GroupEntity(
    @PrimaryKey val groupId: String,
    val title: String,
    val description: String = "",
    val avatarUrl: String = "",
    val avatarThumbBase64: String = "",
    val createdBy: String,
    val adminIdsCsv: String,
    val memberIdsCsv: String,
    val createdAtMillis: Long = 0L,
    val updatedAtMillis: Long = 0L,
) {
    fun adminIds(): List<String> = adminIdsCsv.split(",").filter { it.isNotBlank() }
    fun memberIds(): List<String> = memberIdsCsv.split(",").filter { it.isNotBlank() }
}

@Entity(
    tableName = "group_members",
    primaryKeys = ["groupId", "userId"],
)
data class GroupMemberEntity(
    val groupId: String,
    val userId: String,
    val displayName: String,
    val username: String,
    val photoUrl: String = "",
    val isAdmin: Boolean = false,
    val online: Boolean = false,
    val lastSeenMillis: Long = 0L,
)

@Entity(
    tableName = "outbox_messages",
    indices = [
        Index(value = ["status", "createdAtMillis"]),
    ],
)
data class OutboxMessageEntity(
    @PrimaryKey val messageId: String,
    val chatId: String,
    val chatType: String, // DIRECT or GROUP
    val senderId: String,
    val senderName: String,
    val senderPhotoUrl: String = "",
    val peerId: String,
    val peerDisplayName: String,
    val peerUsername: String,
    val peerPhotoUrl: String = "",
    val text: String,
    val messageType: String = "TEXT",
    val attachmentName: String = "",
    val attachmentMimeType: String = "",
    val attachmentSizeBytes: Long = 0L,
    val attachmentThumbBase64: String = "",
    val replyToMessageId: String = "",
    val replyToSenderId: String = "",
    val replyToSenderName: String = "",
    val replyToText: String = "",
    val replyToType: String = "",
    val createdAtMillis: Long = System.currentTimeMillis(),
    val retryCount: Int = 0,
    val lastError: String? = null,
    val status: String = "PENDING", // PENDING, SENDING, FAILED
)
