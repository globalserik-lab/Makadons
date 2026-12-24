package com.example.data.repository

import com.example.core.common.OperationType
import com.example.core.common.handleFirestoreError
import com.example.core.storage.ChatMediaArchive
import com.example.data.attachment.PreparedAttachment
import com.example.data.local.ConversationEntity
import com.example.data.local.MakadonDao
import com.example.data.local.MessageEntity
import com.example.data.local.OutboxMessageEntity
import com.example.domain.model.ChatFilter
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatType
import com.example.domain.model.MessageStatus
import com.example.domain.model.MessageType
import com.example.domain.model.MessageUiModel
import com.example.domain.model.PublicProfile
import com.example.domain.model.ReplyTarget
import com.example.domain.model.UserConversation
import com.example.domain.model.buildChatId
import com.example.domain.model.sortedParticipants
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentReference
import com.google.firebase.firestore.DocumentSnapshot.ServerTimestampBehavior
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.Source
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.util.UUID

/**
 * Local-First ChatRepository (v0.2.2).
 * Room SQLite (`MakadonDao`) is the single source of truth rendered by the UI.
 * Cloud Firestore synchronizes changes incrementally and receives queued outbox writes.
 * ChatMediaArchive mirrors conversations & messages under `Android/media/<pkg>/Makadon/`.
 */
class ChatRepository(
    private val db: FirebaseFirestore,
    private val dao: MakadonDao,
    private val auth: FirebaseAuth = Firebase.auth,
    private val archive: ChatMediaArchive? = null,
) {
    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing chats.")

    // ---- Room Local-First Flows ----
    fun observeConversationsLocal(userId: String, filter: ChatFilter): Flow<List<UserConversation>> {
        val source = when (filter) {
            ChatFilter.ALL -> dao.observeAllConversations(userId)
            ChatFilter.DIRECT -> dao.observeConversationsByType(userId, ChatType.DIRECT.name)
            ChatFilter.GROUPS -> dao.observeConversationsByType(userId, ChatType.GROUP.name)
        }
        return source.map { list -> list.map { it.toDomain() } }
    }

    fun observeMessagesLocal(chatId: String, limit: Int): Flow<List<MessageUiModel>> =
        dao.observeRecentMessages(chatId, limit).map { entities ->
            entities.map { it.toUiModel() }
        }

    suspend fun getOldestLocalMessageTimestampMillis(chatId: String): Long? =
        dao.getOldestMessage(chatId)?.createdAtMillis?.takeIf { it > 0L }

    suspend fun restoreArchivedConversations(userId: String) {
        val archived = archive?.loadArchivedConversations(userId).orEmpty()
        if (archived.isNotEmpty()) {
            dao.insertConversationsIfAbsent(archived)
        }
    }

    suspend fun restoreArchivedChatMessages(userId: String, chatId: String) {
        val archived = archive?.loadArchivedChatMessages(userId, chatId).orEmpty()
        if (archived.isNotEmpty()) {
            dao.insertMessagesIfAbsent(archived)
        }
    }

    // ---- Firestore -> Room Sync Streams ----
    fun syncConversationsFromCloud(
        userId: String,
        onSnapshot: (List<UserConversation>) -> Unit,
    ): Flow<Unit> =
        db.collection("userChats").document(userId).collection("conversations")
            .snapshots()
            .map { snapshot ->
                val remoteList = snapshot.toObjects(UserConversation::class.java, ServerTimestampBehavior.ESTIMATE)
                val entities = remoteList.map { conv ->
                    val chatType = conv.resolvedChatType()
                    ConversationEntity(
                        chatId = conv.chatId,
                        userId = userId,
                        chatType = chatType.name,
                        peerId = conv.peerId,
                        displayName = conv.peerDisplayName,
                        subtitle = if (chatType == ChatType.GROUP) {
                            "${conv.memberCount.coerceAtLeast(1)} members"
                        } else {
                            "@${conv.peerUsername}"
                        },
                        photoUrl = conv.peerPhotoUrl,
                        avatarThumbBase64 = conv.avatarThumbBase64,
                        memberCount = conv.memberCount.toInt().coerceAtLeast(if (chatType == ChatType.GROUP) 1 else 2),
                        lastMessageText = conv.lastMessageText,
                        lastMessageSenderId = conv.lastMessageSenderId,
                        lastMessageSenderName = conv.lastMessageSenderName,
                        lastMessageType = conv.lastMessageType,
                        lastMessageStatus = conv.lastMessageStatus,
                        lastMessageAtMillis = (conv.lastMessageAt ?: conv.updatedAt)?.toDate()?.time ?: 0L,
                        unreadCount = conv.unreadCount,
                        muted = conv.muted,
                        pinned = conv.pinned,
                        updatedAtMillis = conv.updatedAt?.toDate()?.time ?: System.currentTimeMillis(),
                    )
                }
                if (entities.isNotEmpty()) {
                    dao.upsertConversations(entities)
                    dao.pruneConversationsNotIn(userId, entities.map { it.chatId })
                } else {
                    // Only clear if we didn't have offline cached rows or server genuinely returned empty
                    if (!snapshot.metadata.isFromCache) {
                        dao.clearConversationsForUser(userId)
                    }
                }
                archive?.scheduleSaveConversations(userId) { dao.getAllConversationsForUser(userId) }
                onSnapshot(remoteList)
            }
            .flowOn(Dispatchers.IO)
            .catch { error ->
                if (auth.currentUser?.uid == userId) {
                    handleFirestoreError(error, OperationType.LIST, "userChats/$userId/conversations")
                }
                throw error
            }

    fun syncDirectMessagesFromCloud(
        chatId: String,
        currentUserId: String,
        pageSize: Long = 50L,
        onIncomingLoaded: (List<ChatMessage>) -> Unit,
    ): Flow<Unit> =
        db.collection("chats").document(chatId).collection("messages")
            .whereArrayContains("participantIds", currentUserId)
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(pageSize)
            .snapshots(MetadataChanges.INCLUDE)
            .map { querySnapshot ->
                val pendingIds = dao.getOutboxMessageIdsForChat(chatId).toSet()
                val toUpsert = ArrayList<MessageEntity>(querySnapshot.documents.size)
                val serverMessages = mutableListOf<ChatMessage>()
                val syncedOutboxIds = mutableListOf<String>()

                querySnapshot.documents.forEach { doc ->
                    val message = doc.toObject(ChatMessage::class.java, ServerTimestampBehavior.ESTIMATE)
                        ?: return@forEach
                    val msgId = doc.id
                    val isInOutbox = msgId in pendingIds
                    val hasPending = doc.metadata.hasPendingWrites()
                    val localState = if (isInOutbox && hasPending) "SENDING" else "SYNCED"

                    toUpsert.add(
                        MessageEntity(
                            messageId = msgId,
                            chatId = chatId,
                            chatType = ChatType.DIRECT.name,
                            senderId = message.senderId,
                            senderName = message.senderName,
                            senderPhotoUrl = message.senderPhotoUrl,
                            receiverId = message.receiverId,
                            text = message.text,
                            messageType = message.messageType,
                            serverStatus = message.status,
                            localSyncState = localState,
                            edited = message.edited,
                            deleted = message.deleted,
                            attachmentName = message.attachmentName,
                            attachmentMimeType = message.attachmentMimeType,
                            attachmentSizeBytes = message.attachmentSizeBytes,
                            attachmentUrl = message.attachmentUrl,
                            attachmentThumbBase64 = message.attachmentThumbBase64,
                            replyToMessageId = message.replyToMessageId,
                            replyToSenderId = message.replyToSenderId,
                            replyToSenderName = message.replyToSenderName,
                            replyToText = message.replyToText,
                            replyToType = message.replyToType,
                            createdAtMillis = message.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                            deliveredAtMillis = message.deliveredAt?.toDate()?.time ?: 0L,
                            readAtMillis = message.readAt?.toDate()?.time ?: 0L,
                            editedAtMillis = message.editedAt?.toDate()?.time ?: 0L,
                            updatedAtMillis = message.updatedAt?.toDate()?.time ?: System.currentTimeMillis(),
                        )
                    )
                    if (!hasPending) {
                        serverMessages.add(message.copy(messageId = msgId))
                        if (isInOutbox) syncedOutboxIds.add(msgId)
                    }
                }
                if (toUpsert.isNotEmpty()) {
                    dao.upsertMessages(toUpsert)
                    syncedOutboxIds.forEach { dao.removeOutboxMessage(it) }
                    archive?.scheduleSaveChat(currentUserId, chatId) { dao.getAllMessagesForChat(chatId) }
                }
                if (serverMessages.isNotEmpty()) {
                    onIncomingLoaded(serverMessages)
                }
            }
            .flowOn(Dispatchers.IO)
            .catch { error ->
                if (auth.currentUser?.uid == currentUserId) {
                    handleFirestoreError(error, OperationType.LIST, "chats/$chatId/messages")
                }
                throw error
            }

    suspend fun loadOlderDirectMessages(
        chatId: String,
        currentUserId: String,
        beforeMillis: Long,
        pageSize: Long = 35L,
    ): Result<Int> {
        return try {
            requireUserId()
            val beforeTs = Timestamp(beforeMillis / 1000L, ((beforeMillis % 1000L) * 1_000_000L).toInt())
            val snapshot = db.collection("chats").document(chatId).collection("messages")
                .whereArrayContains("participantIds", currentUserId)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .startAfter(beforeTs)
                .limit(pageSize)
                .get()
                .await()

            val entities = snapshot.documents.mapNotNull { doc ->
                val message = doc.toObject(ChatMessage::class.java, ServerTimestampBehavior.ESTIMATE)
                    ?: return@mapNotNull null
                MessageEntity(
                    messageId = doc.id,
                    chatId = chatId,
                    chatType = ChatType.DIRECT.name,
                    senderId = message.senderId,
                    receiverId = message.receiverId,
                    text = message.text,
                    messageType = message.messageType,
                    serverStatus = message.status,
                    localSyncState = "SYNCED",
                    edited = message.edited,
                    deleted = message.deleted,
                    attachmentName = message.attachmentName,
                    attachmentMimeType = message.attachmentMimeType,
                    attachmentSizeBytes = message.attachmentSizeBytes,
                    attachmentUrl = message.attachmentUrl,
                    attachmentThumbBase64 = message.attachmentThumbBase64,
                    replyToMessageId = message.replyToMessageId,
                    replyToSenderId = message.replyToSenderId,
                    replyToSenderName = message.replyToSenderName,
                    replyToText = message.replyToText,
                    replyToType = message.replyToType,
                    createdAtMillis = message.createdAt?.toDate()?.time ?: 0L,
                    deliveredAtMillis = message.deliveredAt?.toDate()?.time ?: 0L,
                    readAtMillis = message.readAt?.toDate()?.time ?: 0L,
                    editedAtMillis = message.editedAt?.toDate()?.time ?: 0L,
                    updatedAtMillis = message.updatedAt?.toDate()?.time ?: 0L,
                )
            }
            if (entities.isNotEmpty()) {
                dao.upsertMessages(entities)
            }
            Result.success(entities.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "chats/$chatId/messages")
            Result.failure(e)
        }
    }

    // ---- Local-First Outgoing Enqueue (Direct & Group) ----
    suspend fun enqueueOutgoingMessage(
        chatId: String,
        chatType: ChatType,
        peerId: String,
        peerDisplayName: String,
        peerUsername: String,
        peerPhotoUrl: String,
        myProfile: PublicProfile?,
        text: String,
        attachment: PreparedAttachment? = null,
        replyTo: ReplyTarget? = null,
    ): Result<String> {
        return try {
            val senderUid = requireUserId()
            val trimmed = text.trim()
            require(trimmed.isNotEmpty() || attachment != null) { "Message cannot be empty." }
            require(trimmed.length <= 4000) { "Message exceeds 4,000 characters." }

            val messageId = "msg_${UUID.randomUUID().toString().replace("-", "")}"
            val now = System.currentTimeMillis()
            val messageType = when {
                attachment?.isImage == true -> MessageType.IMAGE
                attachment != null -> MessageType.FILE
                else -> MessageType.TEXT
            }
            val senderName = myProfile?.displayName?.ifBlank { myProfile.username }
                ?: auth.currentUser?.displayName?.takeIf { it.isNotBlank() }
                ?: "Makadon User"
            val senderPhoto = myProfile?.photoUrl?.takeIf { it.isNotBlank() }
                ?: auth.currentUser?.photoUrl?.toString().orEmpty()

            val messageEntity = MessageEntity(
                messageId = messageId,
                chatId = chatId,
                chatType = chatType.name,
                senderId = senderUid,
                senderName = senderName,
                senderPhotoUrl = senderPhoto,
                receiverId = if (chatType == ChatType.DIRECT) peerId else "",
                text = trimmed,
                messageType = messageType.name,
                serverStatus = MessageStatus.PENDING.name,
                localSyncState = "PENDING",
                attachmentName = attachment?.name.orEmpty(),
                attachmentMimeType = attachment?.mimeType.orEmpty(),
                attachmentSizeBytes = attachment?.sizeBytes ?: 0L,
                attachmentThumbBase64 = attachment?.thumbnailBase64.orEmpty(),
                replyToMessageId = replyTo?.messageId.orEmpty(),
                replyToSenderId = replyTo?.senderId.orEmpty(),
                replyToSenderName = replyTo?.senderName.orEmpty().take(80),
                replyToText = replyTo?.previewText.orEmpty().take(500),
                replyToType = if (replyTo != null) MessageType.fromRaw(replyTo.messageType).name else "",
                createdAtMillis = now,
                updatedAtMillis = now,
            )

            val outboxEntity = OutboxMessageEntity(
                messageId = messageId,
                chatId = chatId,
                chatType = chatType.name,
                senderId = senderUid,
                senderName = senderName,
                senderPhotoUrl = senderPhoto,
                peerId = peerId,
                peerDisplayName = peerDisplayName,
                peerUsername = peerUsername,
                peerPhotoUrl = peerPhotoUrl,
                text = trimmed,
                messageType = messageType.name,
                attachmentName = attachment?.name.orEmpty(),
                attachmentMimeType = attachment?.mimeType.orEmpty(),
                attachmentSizeBytes = attachment?.sizeBytes ?: 0L,
                attachmentThumbBase64 = attachment?.thumbnailBase64.orEmpty(),
                replyToMessageId = replyTo?.messageId.orEmpty(),
                replyToSenderId = replyTo?.senderId.orEmpty(),
                replyToSenderName = replyTo?.senderName.orEmpty().take(80),
                replyToText = replyTo?.previewText.orEmpty().take(500),
                replyToType = if (replyTo != null) MessageType.fromRaw(replyTo.messageType).name else "",
                createdAtMillis = now,
                status = "PENDING",
            )

            val preview = when {
                trimmed.isNotEmpty() -> trimmed.take(500)
                messageType == MessageType.IMAGE -> "Photo"
                else -> "File: ${attachment?.name.orEmpty().take(120)}"
            }

            if (attachment != null) {
                if (attachment.isImage && attachment.thumbnailBase64.isNotBlank()) {
                    archive?.scheduleSaveImagePreview(senderUid, messageId, attachment.thumbnailBase64)
                } else if (attachment.localStagedFilePath.isNotBlank()) {
                    archive?.adoptStagedFile(senderUid, messageId, attachment.name, attachment.localStagedFilePath)
                }
            }

            dao.enqueueOutgoingAtomic(
                message = messageEntity,
                outbox = outboxEntity,
                chatId = chatId,
                userId = senderUid,
                chatType = chatType.name,
                peerId = peerId,
                displayName = peerDisplayName.ifBlank { peerUsername },
                subtitle = if (chatType == ChatType.GROUP) "Group" else "@$peerUsername",
                photoUrl = peerPhotoUrl,
                preview = preview,
                senderId = senderUid,
                senderName = senderName,
                messageType = messageType.name,
                status = MessageStatus.PENDING.name,
                now = now,
            )

            archive?.scheduleSaveChat(senderUid, chatId) { dao.getAllMessagesForChat(chatId) }
            archive?.scheduleSaveConversations(senderUid) { dao.getAllConversationsForUser(senderUid) }

            Result.success(messageId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    // ---- Remote Direct Send (called by OfflineSyncEngine) ----
    suspend fun sendDirectMessageRemote(
        peerId: String,
        peerDisplayName: String,
        peerUsername: String,
        peerPhotoUrl: String,
        senderName: String,
        senderPhotoUrl: String,
        text: String,
        attachment: PreparedAttachment? = null,
        replyTo: ReplyTarget? = null,
        explicitMessageId: String,
        isRetry: Boolean = false,
    ): Result<Unit> {
        val currentUid = auth.currentUser?.uid
        val chatId = if (currentUid != null) buildChatId(currentUid, peerId) else "unknown"
        return try {
            val senderUid = requireUserId()
            require(peerId.isNotBlank() && peerId != senderUid) { "Invalid recipient." }

            val trimmedText = text.trim()
            val resolvedChatId = buildChatId(senderUid, peerId)
            val participants = sortedParticipants(senderUid, peerId)

            val messageType = when {
                attachment?.isImage == true -> MessageType.IMAGE
                attachment != null -> MessageType.FILE
                else -> MessageType.TEXT
            }
            val preview = when {
                trimmedText.isNotEmpty() -> trimmedText.take(500)
                messageType == MessageType.IMAGE -> "Photo"
                else -> "File: ${attachment?.name.orEmpty().take(120)}"
            }

            val chatRef = db.collection("chats").document(resolvedChatId)
            val messageRef = chatRef.collection("messages").document(explicitMessageId)
            val senderInboxRef = db.collection("userChats").document(senderUid)
                .collection("conversations").document(resolvedChatId)
            val peerInboxRef = db.collection("userChats").document(peerId)
                .collection("conversations").document(resolvedChatId)

            // Fast-path: skip extra network round trips on first attempt when we already know
            // the conversation exists locally (cuts send latency from 4 RTTs down to 1 RTT).
            if (isRetry && existsBestEffort(messageRef)) {
                return Result.success(Unit)
            }

            val knownLocalConv = dao.getConversation(resolvedChatId) != null
            val hasCachedChat = knownLocalConv || existsInCacheOnly(chatRef)
            var chatExists = if (hasCachedChat) true else existsBestEffort(chatRef)
            var senderInboxExists = if (knownLocalConv || existsInCacheOnly(senderInboxRef)) {
                true
            } else if (!chatExists) {
                false
            } else {
                existsBestEffort(senderInboxRef)
            }

            val myUsername = "user_${senderUid.takeLast(4)}"
            val messagePayload = buildMap<String, Any> {
                put("chatId", resolvedChatId)
                put("participantIds", participants)
                put("senderId", senderUid)
                put("receiverId", peerId)
                put("text", trimmedText)
                put("messageType", messageType.name)
                put("status", MessageStatus.SENT.name)
                put("edited", false)
                put("deleted", false)
                if (attachment != null) {
                    put("attachmentName", attachment.name.take(255))
                    put("attachmentMimeType", attachment.mimeType.take(128))
                    put("attachmentSizeBytes", attachment.sizeBytes.coerceIn(0L, 52_428_800L))
                    if (attachment.thumbnailBase64.isNotBlank() && attachment.thumbnailBase64.length <= 120_000) {
                        put("attachmentThumbBase64", attachment.thumbnailBase64)
                    }
                }
                if (replyTo != null && replyTo.messageId.isNotBlank()) {
                    put("replyToMessageId", replyTo.messageId.take(128))
                    put("replyToSenderId", replyTo.senderId.take(128))
                    put("replyToSenderName", replyTo.senderName.take(80))
                    put("replyToText", replyTo.previewText.take(500))
                    put("replyToType", MessageType.fromRaw(replyTo.messageType).name)
                }
                put("createdAt", FieldValue.serverTimestamp())
                put("updatedAt", FieldValue.serverTimestamp())
            }

            // NOTE: Sender cannot read userChats/{peerId}/conversations/{chatId} due to owner-only
            // privacy rules. When the chat already exists, assume peer inbox exists and use update()
            // with ONLY the rule-allowed preview keys (never overwriting muted/pinned/display fields).
            // If peer deleted their inbox entry (NOT_FOUND), retry atomically with set().
            val peerInboxCreateDoc = buildMap<String, Any> {
                put("userId", peerId)
                put("chatType", ChatType.DIRECT.name)
                put("peerId", senderUid)
                put("peerDisplayName", senderName.ifBlank { "Makadon User" }.take(80))
                put("peerUsername", myUsername.take(40))
                if (senderPhotoUrl.isNotBlank()) put("peerPhotoUrl", senderPhotoUrl.take(1000))
                put("lastMessageText", preview)
                put("lastMessageSenderId", senderUid)
                put("lastMessageType", messageType.name)
                put("lastMessageStatus", MessageStatus.SENT.name)
                put("lastMessageAt", FieldValue.serverTimestamp())
                put("unreadCount", 1L)
                put("muted", false)
                put("pinned", false)
                put("updatedAt", FieldValue.serverTimestamp())
            }
            val peerInboxUpdateDoc = mapOf(
                "lastMessageText" to preview,
                "lastMessageSenderId" to senderUid,
                "lastMessageType" to messageType.name,
                "lastMessageStatus" to MessageStatus.SENT.name,
                "lastMessageAt" to FieldValue.serverTimestamp(),
                "unreadCount" to FieldValue.increment(1L),
                "updatedAt" to FieldValue.serverTimestamp(),
            )

            suspend fun commitDirectBatch(createPeerInbox: Boolean) {
                val batch = db.batch()
                if (!chatExists) {
                    batch.set(
                        chatRef,
                        mapOf(
                            "participantIds" to participants,
                            "createdBy" to senderUid,
                            "lastMessageId" to explicitMessageId,
                            "lastMessageText" to preview,
                            "lastMessageSenderId" to senderUid,
                            "lastMessageType" to messageType.name,
                            "lastMessageStatus" to MessageStatus.SENT.name,
                            "lastMessageAt" to FieldValue.serverTimestamp(),
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    )
                } else {
                    batch.update(
                        chatRef,
                        mapOf(
                            "lastMessageId" to explicitMessageId,
                            "lastMessageText" to preview,
                            "lastMessageSenderId" to senderUid,
                            "lastMessageType" to messageType.name,
                            "lastMessageStatus" to MessageStatus.SENT.name,
                            "lastMessageAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp(),
                        ),
                    )
                }

                batch.set(messageRef, messagePayload)

                if (!senderInboxExists) {
                    batch.set(
                        senderInboxRef,
                        buildMap<String, Any> {
                            put("userId", senderUid)
                            put("chatType", ChatType.DIRECT.name)
                            put("peerId", peerId)
                            put("peerDisplayName", peerDisplayName.ifBlank { peerUsername }.take(80))
                            put("peerUsername", peerUsername.ifBlank { "user" }.take(40))
                            if (peerPhotoUrl.isNotBlank()) put("peerPhotoUrl", peerPhotoUrl.take(1000))
                            put("lastMessageText", preview)
                            put("lastMessageSenderId", senderUid)
                            put("lastMessageType", messageType.name)
                            put("lastMessageStatus", MessageStatus.SENT.name)
                            put("lastMessageAt", FieldValue.serverTimestamp())
                            put("unreadCount", 0L)
                            put("muted", false)
                            put("pinned", false)
                            put("updatedAt", FieldValue.serverTimestamp())
                        },
                    )
                } else {
                    batch.update(
                        senderInboxRef,
                        buildMap<String, Any> {
                            put("chatType", ChatType.DIRECT.name)
                            put("peerDisplayName", peerDisplayName.ifBlank { peerUsername }.take(80))
                            put("peerUsername", peerUsername.ifBlank { "user" }.take(40))
                            if (peerPhotoUrl.isNotBlank()) put("peerPhotoUrl", peerPhotoUrl.take(1000))
                            put("lastMessageText", preview)
                            put("lastMessageSenderId", senderUid)
                            put("lastMessageType", messageType.name)
                            put("lastMessageStatus", MessageStatus.SENT.name)
                            put("lastMessageAt", FieldValue.serverTimestamp())
                            put("unreadCount", 0L)
                            put("updatedAt", FieldValue.serverTimestamp(),)
                        },
                    )
                }

                if (createPeerInbox) {
                    batch.set(peerInboxRef, peerInboxCreateDoc)
                } else {
                    batch.update(peerInboxRef, peerInboxUpdateDoc)
                }

                batch.commit().await()
            }

            try {
                commitDirectBatch(createPeerInbox = !chatExists)
            } catch (e: FirebaseFirestoreException) {
                if (e.code == FirebaseFirestoreException.Code.NOT_FOUND) {
                    val serverChatExists = existsBestEffort(chatRef)
                    val serverSenderInboxExists = existsBestEffort(senderInboxRef)
                    chatExists = serverChatExists
                    senderInboxExists = serverSenderInboxExists
                    commitDirectBatch(createPeerInbox = true)
                } else {
                    throw e
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, "chats/$chatId/messages")
            Result.failure(e)
        }
    }

    suspend fun editMessage(chatId: String, messageId: String, newText: String): Result<Unit> {
        val path = "chats/$chatId/messages/$messageId"
        return try {
            requireUserId()
            val trimmed = newText.trim()
            require(trimmed.isNotEmpty() && trimmed.length <= 4000) {
                "Edited message must be 1 to 4,000 characters."
            }
            db.document(path)
                .update(
                    mapOf(
                        "text" to trimmed,
                        "edited" to true,
                        "editedAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    )
                )
                .await()
            dao.markMessageEditedLocal(messageId, trimmed, System.currentTimeMillis())
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteMessage(chatId: String, messageId: String): Result<Unit> {
        val path = "chats/$chatId/messages/$messageId"
        return try {
            requireUserId()
            db.document(path)
                .update(
                    mapOf(
                        "text" to "Message deleted",
                        "deleted" to true,
                        "attachmentThumbBase64" to "",
                        "attachmentUrl" to "",
                        "updatedAt" to FieldValue.serverTimestamp(),
                    )
                )
                .await()
            dao.markMessageDeletedLocal(messageId, System.currentTimeMillis())
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun markMessagesDeliveredAndRead(
        chatId: String,
        peerId: String,
        messages: List<ChatMessage>,
        sendReadReceipts: Boolean,
    ): Result<Unit> {
        val uid = auth.currentUser?.uid ?: return Result.success(Unit)
        val pendingIncoming = messages.filter {
            it.receiverId == uid &&
                it.messageId.isNotBlank() &&
                (it.status == MessageStatus.SENT.name ||
                    (sendReadReceipts && it.status == MessageStatus.DELIVERED.name))
        }
        if (pendingIncoming.isEmpty()) return Result.success(Unit)

        return try {
            val batch = db.batch()
            val targetStatus = if (sendReadReceipts) MessageStatus.READ else MessageStatus.DELIVERED

            pendingIncoming.take(40).forEach { message ->
                val ref = db.collection("chats").document(chatId)
                    .collection("messages").document(message.messageId)
                val updates = buildMap<String, Any> {
                    put("status", targetStatus.name)
                    if (message.deliveredAt == null) put("deliveredAt", FieldValue.serverTimestamp())
                    if (sendReadReceipts && message.readAt == null) put("readAt", FieldValue.serverTimestamp())
                    put("updatedAt", FieldValue.serverTimestamp())
                }
                batch.update(ref, updates)
            }

            val myInboxRef = db.collection("userChats").document(uid)
                .collection("conversations").document(chatId)
            if (existsBestEffort(myInboxRef)) {
                batch.update(
                    myInboxRef,
                    mapOf("unreadCount" to 0L, "updatedAt" to FieldValue.serverTimestamp()),
                )
            }

            val peerInboxRef = db.collection("userChats").document(peerId)
                .collection("conversations").document(chatId)
            if (existsBestEffort(peerInboxRef)) {
                batch.update(
                    peerInboxRef,
                    mapOf("lastMessageStatus" to targetStatus.name, "updatedAt" to FieldValue.serverTimestamp()),
                )
            }

            val chatRef = db.collection("chats").document(chatId)
            if (existsBestEffort(chatRef)) {
                batch.update(
                    chatRef,
                    mapOf("lastMessageStatus" to targetStatus.name, "updatedAt" to FieldValue.serverTimestamp()),
                )
            }

            batch.commit().await()
            dao.clearConversationUnread(chatId)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, "chats/$chatId/messages")
            Result.failure(e)
        }
    }

    suspend fun clearUnread(chatId: String): Result<Unit> {
        dao.clearConversationUnread(chatId)
        val uid = auth.currentUser?.uid ?: return Result.success(Unit)
        val ref = db.collection("userChats").document(uid).collection("conversations").document(chatId)
        return try {
            if (existsBestEffort(ref)) {
                ref.update(
                    mapOf("unreadCount" to 0L, "updatedAt" to FieldValue.serverTimestamp())
                ).await()
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, ref.path)
            Result.failure(e)
        }
    }

    suspend fun togglePin(chatId: String, pinned: Boolean): Result<Unit> {
        dao.updateConversationPinned(chatId, pinned)
        val uid = auth.currentUser?.uid
        val path = "userChats/${uid ?: "unauthenticated"}/conversations/$chatId"
        return try {
            val currentUid = requireUserId()
            db.collection("userChats").document(currentUid)
                .collection("conversations").document(chatId)
                .update(mapOf("pinned" to pinned, "updatedAt" to FieldValue.serverTimestamp()))
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun toggleMute(chatId: String, muted: Boolean): Result<Unit> {
        dao.updateConversationMuted(chatId, muted)
        val uid = auth.currentUser?.uid
        val path = "userChats/${uid ?: "unauthenticated"}/conversations/$chatId"
        return try {
            val currentUid = requireUserId()
            db.collection("userChats").document(currentUid)
                .collection("conversations").document(chatId)
                .update(mapOf("muted" to muted, "updatedAt" to FieldValue.serverTimestamp()))
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun removeConversationFromList(chatId: String): Result<Unit> {
        dao.deleteConversation(chatId)
        val uid = auth.currentUser?.uid
        val path = "userChats/${uid ?: "unauthenticated"}/conversations/$chatId"
        return try {
            val currentUid = requireUserId()
            db.collection("userChats").document(currentUid)
                .collection("conversations").document(chatId)
                .delete()
                .await()
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.DELETE, path)
            Result.failure(e)
        }
    }

    private suspend fun existsInCacheOnly(ref: DocumentReference): Boolean =
        try {
            ref.get(Source.CACHE).await().exists()
        } catch (_: Exception) {
            false
        }

    private suspend fun existsBestEffort(ref: DocumentReference): Boolean {
        return try {
            ref.get(Source.DEFAULT).await().exists()
        } catch (_: Exception) {
            existsInCacheOnly(ref)
        }
    }

    private fun ConversationEntity.toDomain(): UserConversation = UserConversation(
        chatId = chatId,
        userId = userId,
        chatType = chatType,
        peerId = peerId,
        peerDisplayName = displayName,
        peerUsername = subtitle.removePrefix("@"),
        peerPhotoUrl = photoUrl,
        avatarThumbBase64 = avatarThumbBase64,
        memberCount = memberCount.toLong(),
        lastMessageText = lastMessageText,
        lastMessageSenderId = lastMessageSenderId,
        lastMessageSenderName = lastMessageSenderName,
        lastMessageType = lastMessageType,
        lastMessageStatus = lastMessageStatus,
        lastMessageAt = lastMessageAtMillis.toTimestampOrNull(),
        unreadCount = unreadCount,
        muted = muted,
        pinned = pinned,
        updatedAt = updatedAtMillis.toTimestampOrNull(),
    )

    private fun MessageEntity.toUiModel(): MessageUiModel = MessageUiModel(
        message = ChatMessage(
            messageId = messageId,
            chatId = chatId,
            senderId = senderId,
            senderName = senderName,
            senderPhotoUrl = senderPhotoUrl,
            receiverId = receiverId,
            text = text,
            messageType = messageType,
            status = serverStatus,
            edited = edited,
            deleted = deleted,
            attachmentName = attachmentName,
            attachmentMimeType = attachmentMimeType,
            attachmentSizeBytes = attachmentSizeBytes,
            attachmentUrl = attachmentUrl,
            attachmentThumbBase64 = attachmentThumbBase64,
            replyToMessageId = replyToMessageId,
            replyToSenderId = replyToSenderId,
            replyToSenderName = replyToSenderName,
            replyToText = replyToText,
            replyToType = replyToType,
            createdAt = createdAtMillis.toTimestampOrNull(),
            deliveredAt = deliveredAtMillis.toTimestampOrNull(),
            readAt = readAtMillis.toTimestampOrNull(),
            editedAt = editedAtMillis.toTimestampOrNull(),
            updatedAt = updatedAtMillis.toTimestampOrNull(),
        ),
        localSyncState = localSyncState,
        hasPendingWrites = localSyncState == "SENDING",
        isFailed = localSyncState == "FAILED",
        lastError = lastError,
    )

    private fun Long.toTimestampOrNull(): Timestamp? =
        if (this <= 0L) null else Timestamp(this / 1000L, ((this % 1000L) * 1_000_000L).toInt())
}
