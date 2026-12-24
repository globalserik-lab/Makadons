package com.example.domain.model

import androidx.annotation.Keep
import com.google.firebase.Timestamp
import com.google.firebase.firestore.DocumentId
import com.google.firebase.firestore.IgnoreExtraProperties
import com.google.firebase.firestore.ServerTimestamp

sealed interface UiState<out T> {
    data object Loading : UiState<Nothing>
    data class Success<T>(val data: T) : UiState<T>
    data class Error(val message: String) : UiState<Nothing>
}

enum class ChatType {
    DIRECT,
    GROUP;

    companion object {
        fun fromRaw(raw: String?): ChatType =
            entries.firstOrNull { it.name == raw } ?: DIRECT
    }
}

enum class ChatFilter {
    ALL,
    DIRECT,
    GROUPS,
}

enum class MessageType {
    TEXT,
    IMAGE,
    FILE;

    companion object {
        fun fromRaw(raw: String?): MessageType =
            entries.firstOrNull { it.name == raw } ?: TEXT
    }
}

enum class MessageStatus {
    PENDING,
    SENDING,
    SENT,
    DELIVERED,
    READ,
    FAILED;

    companion object {
        fun fromRaw(raw: String?): MessageStatus =
            entries.firstOrNull { it.name == raw } ?: SENT
    }
}

@Keep
@IgnoreExtraProperties
data class PrivateUser(
    @DocumentId val id: String = "",
    val userId: String = "",
    val email: String = "",
    val notificationsEnabled: Boolean = true,
    val readReceiptsEnabled: Boolean = true,
    val showOnlineStatus: Boolean = true,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ContactEntry(
    @DocumentId val id: String = "",
    val peerId: String = "",
    val displayName: String = "",
    val username: String = "",
    val photoUrl: String = "",
    @ServerTimestamp val addedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class PublicProfile(
    @DocumentId val id: String = "",
    val userId: String = "",
    val username: String = "",
    val usernameLower: String = "",
    val displayName: String = "",
    val displayNameLower: String = "",
    val bio: String = "",
    val photoUrl: String = "",
    val online: Boolean = false,
    val discoverable: Boolean = true,
    @ServerTimestamp val lastSeen: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ChatSummary(
    @DocumentId val chatId: String = "",
    val participantIds: List<String> = emptyList(),
    val createdBy: String = "",
    val lastMessageId: String = "",
    val lastMessageText: String = "",
    val lastMessageSenderId: String = "",
    val lastMessageType: String = MessageType.TEXT.name,
    val lastMessageStatus: String = MessageStatus.SENT.name,
    @ServerTimestamp val lastMessageAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class ChatMessage(
    @DocumentId val messageId: String = "",
    val chatId: String = "",
    val participantIds: List<String> = emptyList(),
    val senderId: String = "",
    val receiverId: String = "",
    val senderName: String = "",
    val senderPhotoUrl: String = "",
    val text: String = "",
    val messageType: String = MessageType.TEXT.name,
    val status: String = MessageStatus.SENT.name,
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
    @ServerTimestamp val createdAt: Timestamp? = null,
    val deliveredAt: Timestamp? = null,
    val readAt: Timestamp? = null,
    val editedAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    fun hasReply(): Boolean = replyToMessageId.isNotBlank()
    fun resolvedType(): MessageType = MessageType.fromRaw(messageType)
    fun resolvedStatus(
        localSyncState: String = "SYNCED",
        hasPendingWrites: Boolean = false,
        isFailed: Boolean = false,
    ): MessageStatus = when {
        isFailed || localSyncState == "FAILED" -> MessageStatus.FAILED
        localSyncState == "PENDING" -> MessageStatus.PENDING
        localSyncState == "SENDING" || hasPendingWrites -> MessageStatus.SENDING
        else -> MessageStatus.fromRaw(status)
    }
}

@Keep
@IgnoreExtraProperties
data class GroupDoc(
    @DocumentId val groupId: String = "",
    val title: String = "",
    val description: String = "",
    val avatarUrl: String = "",
    val avatarThumbBase64: String = "",
    val createdBy: String = "",
    val adminIds: List<String> = emptyList(),
    val memberIds: List<String> = emptyList(),
    val lastMessageId: String = "",
    val lastMessageText: String = "",
    val lastMessageSenderId: String = "",
    val lastMessageSenderName: String = "",
    val lastMessageType: String = MessageType.TEXT.name,
    val lastMessageStatus: String = MessageStatus.SENT.name,
    @ServerTimestamp val lastMessageAt: Timestamp? = null,
    @ServerTimestamp val createdAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

@Keep
@IgnoreExtraProperties
data class GroupMessageDoc(
    @DocumentId val messageId: String = "",
    val groupId: String = "",
    val memberIds: List<String> = emptyList(),
    val senderId: String = "",
    val senderName: String = "",
    val senderPhotoUrl: String = "",
    val text: String = "",
    val messageType: String = MessageType.TEXT.name,
    val status: String = MessageStatus.SENT.name,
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
    @ServerTimestamp val createdAt: Timestamp? = null,
    val editedAt: Timestamp? = null,
    @ServerTimestamp val updatedAt: Timestamp? = null,
)

data class ReplyTarget(
    val messageId: String,
    val senderId: String,
    val senderName: String,
    val previewText: String,
    val messageType: String = MessageType.TEXT.name,
)

data class MessageUiModel(
    val message: ChatMessage,
    val localSyncState: String = "SYNCED",
    val hasPendingWrites: Boolean = false,
    val isFailed: Boolean = false,
    val lastError: String? = null,
) {
    val effectiveStatus: MessageStatus
        get() = message.resolvedStatus(
            localSyncState = localSyncState,
            hasPendingWrites = hasPendingWrites,
            isFailed = isFailed,
        )
}

@Keep
@IgnoreExtraProperties
data class UserConversation(
    @DocumentId val chatId: String = "",
    val userId: String = "",
    val chatType: String = ChatType.DIRECT.name,
    val peerId: String = "",
    val peerDisplayName: String = "",
    val peerUsername: String = "",
    val peerPhotoUrl: String = "",
    val avatarThumbBase64: String = "",
    val memberCount: Long = 0L,
    val lastMessageText: String = "",
    val lastMessageSenderId: String = "",
    val lastMessageSenderName: String = "",
    val lastMessageType: String = MessageType.TEXT.name,
    val lastMessageStatus: String = MessageStatus.SENT.name,
    @ServerTimestamp val lastMessageAt: Timestamp? = null,
    val unreadCount: Long = 0L,
    val muted: Boolean = false,
    val pinned: Boolean = false,
    @ServerTimestamp val updatedAt: Timestamp? = null,
) {
    fun resolvedChatType(): ChatType = ChatType.fromRaw(chatType)
    fun resolvedMessageType(): MessageType = MessageType.fromRaw(lastMessageType)
    fun resolvedStatus(): MessageStatus = MessageStatus.fromRaw(lastMessageStatus)
}

data class ChatRouteArgs(
    val chatId: String,
    val chatType: ChatType = ChatType.DIRECT,
    val peerId: String,
    val peerDisplayName: String,
    val peerUsername: String,
    val peerPhotoUrl: String = "",
    val avatarThumbBase64: String = "",
    val memberCount: Int = 2,
)

data class GroupMemberUi(
    val userId: String,
    val displayName: String,
    val username: String,
    val photoUrl: String = "",
    val isAdmin: Boolean = false,
    val online: Boolean = false,
    val lastSeenMillis: Long = 0L,
)

fun buildChatId(uidA: String, uidB: String): String =
    listOf(uidA, uidB).sorted().joinToString("_")

fun sortedParticipants(uidA: String, uidB: String): List<String> =
    listOf(uidA, uidB).sorted()
