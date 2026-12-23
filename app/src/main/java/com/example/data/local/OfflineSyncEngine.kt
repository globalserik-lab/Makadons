package com.example.data.local

import android.util.Log
import com.example.core.common.NetworkMonitor
import com.example.data.attachment.PreparedAttachment
import com.example.data.repository.ChatRepository
import com.example.data.repository.GroupRepository
import com.example.domain.model.ChatType
import com.example.domain.model.MessageStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Durable offline-first outbox processor backed by Room SQLite.
 * Drains queued messages FIFO when connectivity is restored, using deterministic
 * message IDs to prevent duplicates across retries or app restarts.
 */
class OfflineSyncEngine(
    private val dao: MakadonDao,
    private val chatRepository: ChatRepository,
    private val groupRepository: GroupRepository,
    private val networkMonitor: NetworkMonitor,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushMutex = Mutex()
    private var started = false

    fun startAutoSync() {
        if (started) return
        started = true
        scope.launch {
            networkMonitor.isOnline.collectLatest { online ->
                if (online) {
                    flushPendingQueue()
                }
            }
        }
    }

    fun observePendingCount(userId: String): Flow<Int> = dao.observePendingOutboxCount(userId)

    suspend fun flushPendingQueue() {
        if (!flushMutex.tryLock()) return
        try {
            val queued = dao.getPendingOutboxMessages()
            for (item in queued) {
                dispatchSingle(item)
            }
        } finally {
            flushMutex.unlock()
        }
    }

    suspend fun retryMessage(messageId: String) {
        val item = dao.getOutboxMessage(messageId) ?: return
        dao.updateOutboxStatus(messageId, "PENDING", item.retryCount, null)
        dao.updateMessageSyncState(messageId, "PENDING", MessageStatus.PENDING.name, null, item.retryCount)
        flushMutex.withLock {
            val latest = dao.getOutboxMessage(messageId) ?: return@withLock
            dispatchSingle(latest)
        }
    }

    private suspend fun dispatchSingle(item: OutboxMessageEntity) {
        try {
            dao.updateOutboxStatus(item.messageId, "SENDING", item.retryCount, null)
            dao.updateMessageSyncState(item.messageId, "SENDING", MessageStatus.SENDING.name, null, item.retryCount)

            val attachment = if (item.attachmentName.isNotBlank() || item.attachmentThumbBase64.isNotBlank()) {
                PreparedAttachment(
                    name = item.attachmentName,
                    mimeType = item.attachmentMimeType,
                    sizeBytes = item.attachmentSizeBytes,
                    thumbnailBase64 = item.attachmentThumbBase64,
                    isImage = item.messageType == "IMAGE",
                )
            } else {
                null
            }

            val result = if (item.chatType == ChatType.GROUP.name) {
                groupRepository.sendGroupMessageRemote(
                    groupId = item.chatId,
                    messageId = item.messageId,
                    senderName = item.senderName,
                    senderPhotoUrl = item.senderPhotoUrl,
                    text = item.text,
                    attachment = attachment,
                )
            } else {
                chatRepository.sendDirectMessageRemote(
                    peerId = item.peerId,
                    peerDisplayName = item.peerDisplayName,
                    peerUsername = item.peerUsername,
                    peerPhotoUrl = item.peerPhotoUrl,
                    senderName = item.senderName,
                    senderPhotoUrl = item.senderPhotoUrl,
                    text = item.text,
                    attachment = attachment,
                    explicitMessageId = item.messageId,
                )
            }

            result.onSuccess {
                dao.removeOutboxMessage(item.messageId)
                dao.updateMessageSyncState(
                    messageId = item.messageId,
                    syncState = "SYNCED",
                    serverStatus = MessageStatus.SENT.name,
                    lastError = null,
                    retryCount = item.retryCount,
                )
            }.onFailure { error ->
                val nextRetry = item.retryCount + 1
                val msg = error.localizedMessage ?: "Failed to sync message"
                val permanent = isPermanentError(msg) || nextRetry >= MAX_AUTO_RETRIES
                val nextState = if (permanent) "FAILED" else "PENDING"
                dao.updateOutboxStatus(item.messageId, nextState, nextRetry, msg)
                dao.updateMessageSyncState(
                    messageId = item.messageId,
                    syncState = nextState,
                    serverStatus = if (permanent) MessageStatus.FAILED.name else MessageStatus.PENDING.name,
                    lastError = msg,
                    retryCount = nextRetry,
                )
                Log.w("OfflineSync", "Message ${item.messageId} sync failed ($nextState): $msg")
            }
        } catch (e: CancellationException) {
            dao.updateOutboxStatus(item.messageId, "PENDING", item.retryCount, null)
            throw e
        }
    }

    private fun isPermanentError(message: String): Boolean {
        val lower = message.lowercase()
        return lower.contains("permission_denied") ||
            lower.contains("no longer a member") ||
            lower.contains("no longer exists") ||
            lower.contains("invalid")
    }

    companion object {
        private const val MAX_AUTO_RETRIES = 4
    }
}
