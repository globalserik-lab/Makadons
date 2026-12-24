package com.example.data.repository

import com.example.core.common.OperationType
import com.example.core.common.handleFirestoreError
import com.example.core.storage.ChatMediaArchive
import com.example.data.attachment.PreparedAttachment
import com.example.data.local.ConversationEntity
import com.example.data.local.GroupEntity
import com.example.data.local.GroupMemberEntity
import com.example.data.local.MakadonDao
import com.example.data.local.MessageEntity
import com.example.domain.model.ChatType
import com.example.domain.model.GroupDoc
import com.example.domain.model.GroupMessageDoc
import com.example.domain.model.MessageStatus
import com.example.domain.model.MessageType
import com.example.domain.model.PublicProfile
import com.example.domain.model.ReplyTarget
import com.google.firebase.Firebase
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.DocumentSnapshot.ServerTimestampBehavior
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.MetadataChanges
import com.google.firebase.firestore.Query
import com.google.firebase.firestore.snapshots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import java.util.UUID

class GroupRepository(
    private val db: FirebaseFirestore,
    private val dao: MakadonDao,
    private val auth: FirebaseAuth = Firebase.auth,
    private val archive: ChatMediaArchive? = null,
) {
    private fun requireUserId(): String =
        auth.currentUser?.uid
            ?: throw IllegalStateException("User must be signed in with Google before accessing groups.")

    fun observeGroupLocal(groupId: String): Flow<GroupEntity?> = dao.observeGroup(groupId)

    fun observeGroupMembersLocal(groupId: String): Flow<List<GroupMemberEntity>> =
        dao.observeGroupMembers(groupId)

    fun observeAndSyncGroup(groupId: String, currentUserId: String): Flow<Unit> =
        db.collection("groups").document(groupId)
            .snapshots()
            .map { snapshot ->
                if (!snapshot.exists()) return@map
                val doc = snapshot.toObject(GroupDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                    ?: return@map
                val entity = GroupEntity(
                    groupId = groupId,
                    title = doc.title,
                    description = doc.description,
                    avatarUrl = doc.avatarUrl,
                    avatarThumbBase64 = doc.avatarThumbBase64,
                    createdBy = doc.createdBy,
                    adminIdsCsv = doc.adminIds.distinct().joinToString(","),
                    memberIdsCsv = doc.memberIds.distinct().joinToString(","),
                    createdAtMillis = doc.createdAt?.toDate()?.time ?: 0L,
                    updatedAtMillis = doc.updatedAt?.toDate()?.time ?: System.currentTimeMillis(),
                )
                dao.upsertGroup(entity)
                syncGroupMembersMetadata(groupId, doc.memberIds, doc.adminIds)
            }
            .catch { error ->
                if (auth.currentUser?.uid == currentUserId) {
                    handleFirestoreError(error, OperationType.GET, "groups/$groupId")
                }
                throw error
            }

    fun observeAndSyncGroupMessages(
        groupId: String,
        currentUserId: String,
        pageSize: Long = 50L,
    ): Flow<Unit> =
        db.collection("groups").document(groupId).collection("messages")
            .whereArrayContains("memberIds", currentUserId)
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(pageSize)
            .snapshots(MetadataChanges.INCLUDE)
            .map { querySnapshot ->
                val pendingIds = dao.getOutboxMessageIdsForChat(groupId).toSet()
                val toUpsert = ArrayList<MessageEntity>(querySnapshot.documents.size)
                val syncedOutboxIds = mutableListOf<String>()

                querySnapshot.documents.forEach { doc ->
                    val msg = doc.toObject(GroupMessageDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                        ?: return@forEach
                    val msgId = doc.id
                    val isInOutbox = msgId in pendingIds
                    val isPendingWrite = doc.metadata.hasPendingWrites()
                    val localState = if (isInOutbox && isPendingWrite) "SENDING" else "SYNCED"

                    toUpsert.add(
                        MessageEntity(
                            messageId = msgId,
                            chatId = groupId,
                            chatType = ChatType.GROUP.name,
                            senderId = msg.senderId,
                            senderName = msg.senderName,
                            senderPhotoUrl = msg.senderPhotoUrl,
                            receiverId = "",
                            text = msg.text,
                            messageType = msg.messageType,
                            serverStatus = msg.status,
                            localSyncState = localState,
                            edited = msg.edited,
                            deleted = msg.deleted,
                            attachmentName = msg.attachmentName,
                            attachmentMimeType = msg.attachmentMimeType,
                            attachmentSizeBytes = msg.attachmentSizeBytes,
                            attachmentUrl = msg.attachmentUrl,
                            attachmentThumbBase64 = msg.attachmentThumbBase64,
                            replyToMessageId = msg.replyToMessageId,
                            replyToSenderId = msg.replyToSenderId,
                            replyToSenderName = msg.replyToSenderName,
                            replyToText = msg.replyToText,
                            replyToType = msg.replyToType,
                            createdAtMillis = msg.createdAt?.toDate()?.time ?: System.currentTimeMillis(),
                            editedAtMillis = msg.editedAt?.toDate()?.time ?: 0L,
                            updatedAtMillis = msg.updatedAt?.toDate()?.time ?: System.currentTimeMillis(),
                        )
                    )
                    if (!isPendingWrite && isInOutbox) {
                        syncedOutboxIds.add(msgId)
                    }
                }
                if (toUpsert.isNotEmpty()) {
                    dao.upsertMessages(toUpsert)
                    syncedOutboxIds.forEach { dao.removeOutboxMessage(it) }
                    archive?.scheduleSaveChat(currentUserId, groupId) { dao.getAllMessagesForChat(groupId) }
                }
            }
            .flowOn(Dispatchers.IO)
            .catch { error ->
                if (auth.currentUser?.uid == currentUserId) {
                    handleFirestoreError(error, OperationType.LIST, "groups/$groupId/messages")
                }
                throw error
            }

    suspend fun loadOlderGroupMessages(
        groupId: String,
        currentUserId: String,
        beforeMillis: Long,
        pageSize: Long = 35L,
    ): Result<Int> {
        return try {
            requireUserId()
            val beforeTs = Timestamp(beforeMillis / 1000L, ((beforeMillis % 1000L) * 1_000_000L).toInt())
            val snapshot = db.collection("groups").document(groupId).collection("messages")
                .whereArrayContains("memberIds", currentUserId)
                .orderBy("createdAt", Query.Direction.DESCENDING)
                .startAfter(beforeTs)
                .limit(pageSize)
                .get()
                .await()

            val entities = snapshot.documents.mapNotNull { doc ->
                val msg = doc.toObject(GroupMessageDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                    ?: return@mapNotNull null
                MessageEntity(
                    messageId = doc.id,
                    chatId = groupId,
                    chatType = ChatType.GROUP.name,
                    senderId = msg.senderId,
                    senderName = msg.senderName,
                    senderPhotoUrl = msg.senderPhotoUrl,
                    text = msg.text,
                    messageType = msg.messageType,
                    serverStatus = msg.status,
                    localSyncState = "SYNCED",
                    edited = msg.edited,
                    deleted = msg.deleted,
                    attachmentName = msg.attachmentName,
                    attachmentMimeType = msg.attachmentMimeType,
                    attachmentSizeBytes = msg.attachmentSizeBytes,
                    attachmentUrl = msg.attachmentUrl,
                    attachmentThumbBase64 = msg.attachmentThumbBase64,
                    replyToMessageId = msg.replyToMessageId,
                    replyToSenderId = msg.replyToSenderId,
                    replyToSenderName = msg.replyToSenderName,
                    replyToText = msg.replyToText,
                    replyToType = msg.replyToType,
                    createdAtMillis = msg.createdAt?.toDate()?.time ?: 0L,
                    editedAtMillis = msg.editedAt?.toDate()?.time ?: 0L,
                    updatedAtMillis = msg.updatedAt?.toDate()?.time ?: 0L,
                )
            }
            if (entities.isNotEmpty()) {
                dao.upsertMessages(entities)
            }
            Result.success(entities.size)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.LIST, "groups/$groupId/messages")
            Result.failure(e)
        }
    }

    suspend fun createGroup(
        title: String,
        description: String,
        avatarThumbBase64: String,
        selectedMembers: List<PublicProfile>,
        creatorProfile: PublicProfile?,
    ): Result<String> {
        val groupId = "grp_${UUID.randomUUID().toString().replace("-", "").take(24)}"
        return try {
            val creatorUid = requireUserId()
            val trimmedTitle = title.trim()
            val trimmedDesc = description.trim()
            require(trimmedTitle.length in 1..80) { "Group name must be 1 to 80 characters." }
            require(trimmedDesc.length <= 240) { "Description must be 240 characters or fewer." }

            val allMemberIds = (listOf(creatorUid) + selectedMembers.map { it.userId })
                .distinct()
                .take(50)
            val adminIds = listOf(creatorUid)

            val groupRef = db.collection("groups").document(groupId)
            val creatorName = creatorProfile?.displayName?.ifBlank { creatorProfile.username }
                ?: auth.currentUser?.displayName?.takeIf { it.isNotBlank() }
                ?: "Admin"

            val groupPayload = buildMap<String, Any> {
                put("title", trimmedTitle)
                if (trimmedDesc.isNotBlank()) put("description", trimmedDesc)
                if (avatarThumbBase64.isNotBlank() && avatarThumbBase64.length <= 120_000) {
                    put("avatarThumbBase64", avatarThumbBase64)
                }
                put("createdBy", creatorUid)
                put("adminIds", adminIds)
                put("memberIds", allMemberIds)
                put("lastMessageText", "$creatorName created this group")
                put("lastMessageSenderId", creatorUid)
                put("lastMessageSenderName", creatorName.take(80))
                put("lastMessageType", MessageType.TEXT.name)
                put("lastMessageStatus", MessageStatus.SENT.name)
                put("lastMessageAt", FieldValue.serverTimestamp())
                put("createdAt", FieldValue.serverTimestamp())
                put("updatedAt", FieldValue.serverTimestamp())
            }

            val batch = db.batch()
            batch.set(groupRef, groupPayload)

            allMemberIds.forEach { memberId ->
                val inboxRef = db.collection("userChats").document(memberId)
                    .collection("conversations").document(groupId)
                batch.set(
                    inboxRef,
                    buildMap<String, Any> {
                        put("userId", memberId)
                        put("chatType", ChatType.GROUP.name)
                        put("peerId", groupId)
                        put("peerDisplayName", trimmedTitle)
                        put("peerUsername", "group")
                        if (avatarThumbBase64.isNotBlank() && avatarThumbBase64.length <= 120_000) {
                            put("avatarThumbBase64", avatarThumbBase64)
                        }
                        put("memberCount", allMemberIds.size.toLong())
                        put("lastMessageText", "$creatorName created this group")
                        put("lastMessageSenderId", creatorUid)
                        put("lastMessageSenderName", creatorName.take(80))
                        put("lastMessageType", MessageType.TEXT.name)
                        put("lastMessageStatus", MessageStatus.SENT.name)
                        put("lastMessageAt", FieldValue.serverTimestamp())
                        put("unreadCount", if (memberId == creatorUid) 0L else 1L)
                        put("muted", false)
                        put("pinned", false)
                        put("updatedAt", FieldValue.serverTimestamp())
                    },
                )
            }

            batch.commit().await()

            val now = System.currentTimeMillis()
            dao.upsertGroup(
                GroupEntity(
                    groupId = groupId,
                    title = trimmedTitle,
                    description = trimmedDesc,
                    avatarThumbBase64 = avatarThumbBase64,
                    createdBy = creatorUid,
                    adminIdsCsv = creatorUid,
                    memberIdsCsv = allMemberIds.joinToString(","),
                    createdAtMillis = now,
                    updatedAtMillis = now,
                )
            )
            dao.upsertConversation(
                ConversationEntity(
                    chatId = groupId,
                    userId = creatorUid,
                    chatType = ChatType.GROUP.name,
                    peerId = groupId,
                    displayName = trimmedTitle,
                    subtitle = "${allMemberIds.size} members",
                    avatarThumbBase64 = avatarThumbBase64,
                    memberCount = allMemberIds.size,
                    lastMessageText = "$creatorName created this group",
                    lastMessageSenderId = creatorUid,
                    lastMessageSenderName = creatorName,
                    lastMessageType = MessageType.TEXT.name,
                    lastMessageStatus = MessageStatus.SENT.name,
                    lastMessageAtMillis = now,
                    unreadCount = 0L,
                    updatedAtMillis = now,
                )
            )
            syncGroupMembersMetadata(groupId, allMemberIds, adminIds)
            Result.success(groupId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.CREATE, "groups/$groupId")
            Result.failure(e)
        }
    }

    suspend fun sendGroupMessageRemote(
        groupId: String,
        messageId: String,
        senderName: String,
        senderPhotoUrl: String,
        text: String,
        attachment: PreparedAttachment?,
        replyTo: ReplyTarget? = null,
        isRetry: Boolean = false,
    ): Result<Unit> {
        val path = "groups/$groupId/messages/$messageId"
        return try {
            val senderUid = requireUserId()
            val groupRef = db.collection("groups").document(groupId)

            // Fast-path: reuse cached group metadata from Room to eliminate 2-3 sequential RTTs.
            val localGroup = dao.getGroup(groupId)
            val cachedMemberIds = localGroup?.memberIds().orEmpty()
            var groupTitle = localGroup?.title.orEmpty()
            var groupAvatarThumb = localGroup?.avatarThumbBase64.orEmpty()
            var memberIds = if (senderUid in cachedMemberIds && !isRetry) {
                cachedMemberIds.distinct()
            } else {
                emptyList()
            }

            if (memberIds.isEmpty()) {
                val groupSnap = groupRef.get().await()
                val groupDoc = groupSnap.toObject(GroupDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                    ?: error("Group no longer exists.")
                memberIds = groupDoc.memberIds.distinct()
                groupTitle = groupDoc.title
                groupAvatarThumb = groupDoc.avatarThumbBase64
            }
            require(senderUid in memberIds) { "You are no longer a member of this group." }

            val trimmedText = text.trim()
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

            val msgRef = groupRef.collection("messages").document(messageId)
            val senderInboxRef = db.collection("userChats").document(senderUid)
                .collection("conversations").document(groupId)

            if (isRetry) {
                val alreadyExists = runCatching { msgRef.get().await().exists() }.getOrDefault(false)
                if (alreadyExists) {
                    return Result.success(Unit)
                }
            }

            var usedCachedGroup = memberIds.isNotEmpty()
            val senderInboxExists = dao.getConversation(groupId) != null ||
                runCatching { senderInboxRef.get().await().exists() }.getOrDefault(false)

            fun buildGroupMessagePayload(activeMembers: List<String>) = buildMap<String, Any> {
                put("groupId", groupId)
                put("memberIds", activeMembers)
                put("senderId", senderUid)
                put("senderName", senderName.ifBlank { "Member" }.take(80))
                if (senderPhotoUrl.isNotBlank()) put("senderPhotoUrl", senderPhotoUrl.take(1000))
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

            var messagePayload = buildGroupMessagePayload(memberIds)

            // NOTE: Sender cannot read other members' userChats/{memberId}/conversations/{groupId}
            // due to owner-only privacy rules. Always update() other members' inbox rows using only
            // rule-allowed fields; if a member deleted their row (NOT_FOUND), switch that member to
            // set() and retry the atomic batch.
            val membersToCreate = mutableSetOf<String>()
            if (!senderInboxExists) {
                membersToCreate.add(senderUid)
            }

            val maxAttempts = (memberIds.size.coerceAtMost(5)) + 1
            var lastError: Exception? = null
            for (attempt in 0 until maxAttempts) {
                val batch = db.batch()
                batch.set(msgRef, messagePayload)
                batch.update(
                    groupRef,
                    mapOf(
                        "lastMessageId" to messageId,
                        "lastMessageText" to preview,
                        "lastMessageSenderId" to senderUid,
                        "lastMessageSenderName" to senderName.ifBlank { "Member" }.take(80),
                        "lastMessageType" to messageType.name,
                        "lastMessageStatus" to MessageStatus.SENT.name,
                        "lastMessageAt" to FieldValue.serverTimestamp(),
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )

                memberIds.forEach { memberId ->
                    val inboxRef = db.collection("userChats").document(memberId)
                        .collection("conversations").document(groupId)
                    if (memberId in membersToCreate) {
                        batch.set(
                            inboxRef,
                            buildMap<String, Any> {
                                put("userId", memberId)
                                put("chatType", ChatType.GROUP.name)
                                put("peerId", groupId)
                                put("peerDisplayName", groupTitle.take(80))
                                put("peerUsername", "group")
                                if (groupAvatarThumb.isNotBlank()) {
                                    put("avatarThumbBase64", groupAvatarThumb.take(120_000))
                                }
                                put("memberCount", memberIds.size.toLong())
                                put("lastMessageText", preview)
                                put("lastMessageSenderId", senderUid)
                                put("lastMessageSenderName", senderName.ifBlank { "Member" }.take(80))
                                put("lastMessageType", messageType.name)
                                put("lastMessageStatus", MessageStatus.SENT.name)
                                put("lastMessageAt", FieldValue.serverTimestamp())
                                put("unreadCount", if (memberId == senderUid) 0L else 1L)
                                put("muted", false)
                                put("pinned", false)
                                put("updatedAt", FieldValue.serverTimestamp())
                            },
                        )
                    } else {
                        batch.update(
                            inboxRef,
                            buildMap<String, Any> {
                                put("peerDisplayName", groupTitle.take(80))
                                put("memberCount", memberIds.size.toLong())
                                put("lastMessageText", preview)
                                put("lastMessageSenderId", senderUid)
                                put("lastMessageSenderName", senderName.ifBlank { "Member" }.take(80))
                                put("lastMessageType", messageType.name)
                                put("lastMessageStatus", MessageStatus.SENT.name)
                                put("lastMessageAt", FieldValue.serverTimestamp())
                                if (memberId == senderUid) {
                                    put("unreadCount", 0L)
                                } else {
                                    put("unreadCount", FieldValue.increment(1L))
                                }
                                put("updatedAt", FieldValue.serverTimestamp())
                            },
                        )
                    }
                }

                try {
                    batch.commit().await()
                    return Result.success(Unit)
                } catch (e: com.google.firebase.firestore.FirebaseFirestoreException) {
                    lastError = e
                    if (usedCachedGroup &&
                        (e.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.PERMISSION_DENIED ||
                            e.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.FAILED_PRECONDITION)
                    ) {
                        usedCachedGroup = false
                        val freshDoc = runCatching {
                            groupRef.get().await().toObject(GroupDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                        }.getOrNull()
                        if (freshDoc != null && senderUid in freshDoc.memberIds) {
                            memberIds = freshDoc.memberIds.distinct()
                            groupTitle = freshDoc.title
                            groupAvatarThumb = freshDoc.avatarThumbBase64
                            messagePayload = buildGroupMessagePayload(memberIds)
                            continue
                        }
                    }
                    if (e.code == com.google.firebase.firestore.FirebaseFirestoreException.Code.NOT_FOUND) {
                        val missingMember = memberIds.firstOrNull { uid ->
                            uid !in membersToCreate && e.message?.contains("userChats/$uid/conversations/$groupId") == true
                        }
                        if (missingMember != null) {
                            membersToCreate.add(missingMember)
                            continue
                        }
                    }
                    throw e
                }
            }
            throw (lastError ?: IllegalStateException("Failed to commit group message batch."))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.WRITE, path)
            Result.failure(e)
        }
    }

    suspend fun editGroupMessage(groupId: String, messageId: String, newText: String): Result<Unit> {
        val path = "groups/$groupId/messages/$messageId"
        return try {
            requireUserId()
            val trimmed = newText.trim()
            require(trimmed.length in 1..4000) { "Message must be 1 to 4,000 characters." }
            db.document(path).update(
                mapOf(
                    "text" to trimmed,
                    "edited" to true,
                    "editedAt" to FieldValue.serverTimestamp(),
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            dao.markMessageEditedLocal(messageId, trimmed, System.currentTimeMillis())
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun deleteGroupMessage(groupId: String, messageId: String): Result<Unit> {
        val path = "groups/$groupId/messages/$messageId"
        return try {
            requireUserId()
            db.document(path).update(
                mapOf(
                    "text" to "Message deleted",
                    "deleted" to true,
                    "attachmentThumbBase64" to "",
                    "attachmentUrl" to "",
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            dao.markMessageDeletedLocal(messageId, System.currentTimeMillis())
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun updateGroupInfo(
        groupId: String,
        title: String,
        description: String,
        avatarThumbBase64: String? = null,
    ): Result<Unit> {
        val path = "groups/$groupId"
        return try {
            requireUserId()
            val trimmedTitle = title.trim()
            val trimmedDesc = description.trim()
            require(trimmedTitle.length in 1..80) { "Group name must be 1 to 80 characters." }
            require(trimmedDesc.length <= 240) { "Description must be 240 characters or fewer." }

            val updates = buildMap<String, Any> {
                put("title", trimmedTitle)
                put("description", trimmedDesc)
                if (avatarThumbBase64 != null && avatarThumbBase64.length <= 120_000) {
                    put("avatarThumbBase64", avatarThumbBase64)
                }
                put("updatedAt", FieldValue.serverTimestamp())
            }
            db.document(path).update(updates).await()

            val existing = dao.getGroup(groupId)
            if (existing != null) {
                dao.upsertGroup(
                    existing.copy(
                        title = trimmedTitle,
                        description = trimmedDesc,
                        avatarThumbBase64 = avatarThumbBase64 ?: existing.avatarThumbBase64,
                        updatedAtMillis = System.currentTimeMillis(),
                    )
                )
                existing.memberIds().forEach { memberId ->
                    runCatching {
                        db.collection("userChats").document(memberId)
                            .collection("conversations").document(groupId)
                            .update(
                                buildMap<String, Any> {
                                    put("peerDisplayName", trimmedTitle)
                                    if (avatarThumbBase64 != null && avatarThumbBase64.length <= 120_000) {
                                        put("avatarThumbBase64", avatarThumbBase64)
                                    }
                                    put("updatedAt", FieldValue.serverTimestamp())
                                }
                            )
                            .await()
                    }
                }
            }
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun addMembers(groupId: String, newUsers: List<PublicProfile>): Result<Unit> {
        val path = "groups/$groupId"
        return try {
            val uid = requireUserId()
            val groupSnap = db.document(path).get().await()
            val doc = groupSnap.toObject(GroupDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                ?: error("Group not found.")
            require(uid in doc.adminIds) { "Only admins can add members." }

            val addedIds = newUsers.map { it.userId }.filter { it !in doc.memberIds }.distinct()
            if (addedIds.isEmpty()) return Result.success(Unit)
            val updatedMembers = (doc.memberIds + addedIds).distinct().take(50)

            val batch = db.batch()
            batch.update(
                db.document(path),
                mapOf(
                    "memberIds" to updatedMembers,
                    "adminIds" to doc.adminIds,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            addedIds.forEach { newMemberId ->
                val inboxRef = db.collection("userChats").document(newMemberId)
                    .collection("conversations").document(groupId)
                batch.set(
                    inboxRef,
                    buildMap<String, Any> {
                        put("userId", newMemberId)
                        put("chatType", ChatType.GROUP.name)
                        put("peerId", groupId)
                        put("peerDisplayName", doc.title.take(80))
                        put("peerUsername", "group")
                        if (doc.avatarThumbBase64.isNotBlank()) {
                            put("avatarThumbBase64", doc.avatarThumbBase64.take(120_000))
                        }
                        put("memberCount", updatedMembers.size.toLong())
                        put("lastMessageText", doc.lastMessageText.ifBlank { "Added to group" }.take(500))
                        put("lastMessageSenderId", uid)
                        put("lastMessageType", MessageType.TEXT.name)
                        put("lastMessageStatus", MessageStatus.SENT.name)
                        put("lastMessageAt", FieldValue.serverTimestamp())
                        put("unreadCount", 1L)
                        put("muted", false)
                        put("pinned", false)
                        put("updatedAt", FieldValue.serverTimestamp())
                    },
                )
            }
            batch.commit().await()
            syncGroupMembersMetadata(groupId, updatedMembers, doc.adminIds)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun removeMember(groupId: String, targetUserId: String): Result<Unit> {
        val path = "groups/$groupId"
        return try {
            val uid = requireUserId()
            val groupSnap = db.document(path).get().await()
            val doc = groupSnap.toObject(GroupDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                ?: error("Group not found.")
            require(uid in doc.adminIds) { "Only admins can remove members." }
            require(targetUserId != uid) { "Use Leave Group to remove yourself." }

            val updatedMembers = doc.memberIds.filter { it != targetUserId }
            val updatedAdmins = doc.adminIds.filter { it != targetUserId }
            require(updatedMembers.isNotEmpty() && updatedAdmins.isNotEmpty()) {
                "Group must keep at least one admin."
            }

            val batch = db.batch()
            batch.update(
                db.document(path),
                mapOf(
                    "memberIds" to updatedMembers,
                    "adminIds" to updatedAdmins,
                    "updatedAt" to FieldValue.serverTimestamp(),
                ),
            )
            batch.delete(
                db.collection("userChats").document(targetUserId)
                    .collection("conversations").document(groupId)
            )
            batch.commit().await()
            syncGroupMembersMetadata(groupId, updatedMembers, updatedAdmins)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun toggleAdminRole(
        groupId: String,
        targetUserId: String,
        makeAdmin: Boolean,
        transferOnly: Boolean = false,
    ): Result<Unit> {
        val path = "groups/$groupId"
        return try {
            val uid = requireUserId()
            val groupSnap = db.document(path).get().await()
            val doc = groupSnap.toObject(GroupDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                ?: error("Group not found.")
            require(uid in doc.adminIds) { "Only admins can change roles." }
            require(targetUserId in doc.memberIds) { "User is not a member of this group." }

            val updatedAdmins = when {
                transferOnly -> listOf(targetUserId)
                makeAdmin -> (doc.adminIds + targetUserId).distinct().take(20)
                else -> doc.adminIds.filter { it != targetUserId }
            }
            require(updatedAdmins.isNotEmpty()) { "At least one admin is required." }

            db.document(path).update(
                mapOf(
                    "memberIds" to doc.memberIds,
                    "adminIds" to updatedAdmins,
                    "updatedAt" to FieldValue.serverTimestamp(),
                )
            ).await()
            syncGroupMembersMetadata(groupId, doc.memberIds, updatedAdmins)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    suspend fun leaveGroup(groupId: String): Result<Unit> {
        val path = "groups/$groupId"
        return try {
            val uid = requireUserId()
            val groupSnap = db.document(path).get().await()
            val doc = groupSnap.toObject(GroupDoc::class.java, ServerTimestampBehavior.ESTIMATE)
                ?: error("Group not found.")
            val updatedMembers = doc.memberIds.filter { it != uid }
            val updatedAdmins = doc.adminIds.filter { it != uid }

            if (updatedMembers.isEmpty()) {
                // Sole member leaving deletes the group
                val batch = db.batch()
                batch.delete(db.document(path))
                batch.delete(
                    db.collection("userChats").document(uid)
                        .collection("conversations").document(groupId)
                )
                batch.commit().await()
            } else {
                require(updatedAdmins.isNotEmpty()) {
                    "Transfer admin role to another member before leaving."
                }
                val batch = db.batch()
                batch.update(
                    db.document(path),
                    mapOf(
                        "memberIds" to updatedMembers,
                        "adminIds" to updatedAdmins,
                        "updatedAt" to FieldValue.serverTimestamp(),
                    ),
                )
                batch.delete(
                    db.collection("userChats").document(uid)
                        .collection("conversations").document(groupId)
                )
                batch.commit().await()
            }

            dao.deleteGroup(groupId)
            dao.clearGroupMembers(groupId)
            dao.deleteConversation(groupId)
            Result.success(Unit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            handleFirestoreError(e, OperationType.UPDATE, path)
            Result.failure(e)
        }
    }

    private suspend fun syncGroupMembersMetadata(
        groupId: String,
        memberIds: List<String>,
        adminIds: List<String>,
    ) {
        val adminSet = adminIds.toSet()
        val entities = memberIds.map { uid ->
            val profile = runCatching {
                db.collection("publicProfiles").document(uid).get().await()
                    .toObject(PublicProfile::class.java, ServerTimestampBehavior.ESTIMATE)
            }.getOrNull()
            GroupMemberEntity(
                groupId = groupId,
                userId = uid,
                displayName = profile?.displayName?.ifBlank { profile.username } ?: "Member ${uid.takeLast(4)}",
                username = profile?.username ?: "user",
                photoUrl = profile?.photoUrl.orEmpty(),
                isAdmin = uid in adminSet,
                online = profile?.online == true,
                lastSeenMillis = profile?.lastSeen?.toDate()?.time ?: 0L,
            )
        }
        dao.replaceGroupMembers(groupId, entities)
    }
}
