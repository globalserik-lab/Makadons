package com.example.data.local

import android.util.Log
import com.example.core.common.NetworkMonitor
import com.example.data.attachment.PreparedAttachment
import com.example.data.repository.ChatRepository
import com.example.data.repository.GroupRepository
import com.example.domain.model.ChatType
import com.example.domain.model.MessageStatus
import com.example.domain.model.ReplyTarget
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Durable offline-first outbox processor backed by Room SQLite + direct Cloud Firestore.
 *
 * Guarantees:
 * - Never drops concurrent sends: `pendingFlushRequested` re-drains newly queued rows before releasing.
 * - Never cancels in-flight sends when leaving a chat screen: `requestFlush()` runs on the engine scope.
 * - Never leaves rows stuck in `SENDING` on cancellation or unexpected exception.
 * - Preserves reply metadata cleanly on retries for both DIRECT and GROUP chats.
 * - Never masks permanent Firestore rejections (`PERMISSION_DENIED`, `INVALID_ARGUMENT`, etc.).
 * - Logs structured diagnostics under tag `MakadonSync`.
 */
class OfflineSyncEngine(
    private val dao: MakadonDao,
    private val chatRepository: ChatRepository,
    private val groupRepository: GroupRepository,
    private val networkMonitor: NetworkMonitor,
    private val directSender: (suspend (OutboxMessageEntity, PreparedAttachment?, ReplyTarget?) -> Result<Unit>)? = null,
    private val groupSender: (suspend (OutboxMessageEntity, PreparedAttachment?, ReplyTarget?) -> Result<Unit>)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushMutex = Mutex()
    private val pendingFlushRequested = AtomicBoolean(false)
    private var started = false

    fun startAutoSync() {
        if (started) return
        started = true
        scope.launch {
            // Recover any rows left in SENDING from a prior process kill
            dao.resetStuckSendingMessages()
            networkMonitor.isOnline.collectLatest { online ->
                if (online) {
                    flushPendingQueue()
                }
            }
        }
    }

    /** Fire-and-forget flush running on the engine's SupervisorJob scope (survives screen close). */
    fun requestFlush() {
        scope.launch {
            flushPendingQueue()
        }
    }

    /** Fire-and-forget manual retry running on the engine's SupervisorJob scope. */
    fun requestRetry(messageId: String) {
        scope.launch {
            retryMessage(messageId)
        }
    }

    fun observePendingCount(userId: String): Flow<Int> = dao.observePendingOutboxCount(userId)

    suspend fun flushPendingQueue() {
        pendingFlushRequested.set(true)
        if (!flushMutex.tryLock()) return
        try {
            while (pendingFlushRequested.getAndSet(false)) {
                val queued = dao.getPendingOutboxMessages()
                for (item in queued) {
                    dispatchSingle(item)
                }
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
        flushPendingQueue()
    }

    private suspend fun dispatchSingle(item: OutboxMessageEntity) {
        val stage = "FIRESTORE_SEND"
        try {
            val liveItem = dao.getOutboxMessage(item.messageId) ?: return
            if (liveItem.status == "SYNCED") return

            if (liveItem.status != "SENDING") {
                dao.updateOutboxStatus(liveItem.messageId, "SENDING", liveItem.retryCount, null)
                dao.updateMessageSyncState(liveItem.messageId, "SENDING", MessageStatus.SENDING.name, null, liveItem.retryCount)
            }

            val attachment = if (liveItem.attachmentName.isNotBlank() || liveItem.attachmentThumbBase64.isNotBlank()) {
                PreparedAttachment(
                    name = liveItem.attachmentName,
                    mimeType = liveItem.attachmentMimeType,
                    sizeBytes = liveItem.attachmentSizeBytes,
                    thumbnailBase64 = liveItem.attachmentThumbBase64,
                    isImage = liveItem.messageType == "IMAGE",
                )
            } else {
                null
            }

            val replyTarget = if (liveItem.replyToMessageId.isNotBlank()) {
                ReplyTarget(
                    messageId = liveItem.replyToMessageId,
                    senderId = liveItem.replyToSenderId,
                    senderName = liveItem.replyToSenderName,
                    previewText = liveItem.replyToText,
                    messageType = liveItem.replyToType.ifBlank { "TEXT" },
                )
            } else {
                null
            }

            val isRetryAttempt = liveItem.retryCount > 0
            val result = if (liveItem.chatType == ChatType.GROUP.name) {
                if (groupSender != null) {
                    groupSender.invoke(liveItem, attachment, replyTarget)
                } else {
                    groupRepository.sendGroupMessageRemote(
                        groupId = liveItem.chatId,
                        messageId = liveItem.messageId,
                        senderName = liveItem.senderName,
                        senderPhotoUrl = liveItem.senderPhotoUrl,
                        text = liveItem.text,
                        attachment = attachment,
                        replyTo = replyTarget,
                        isRetry = isRetryAttempt,
                    )
                }
            } else {
                if (directSender != null) {
                    directSender.invoke(liveItem, attachment, replyTarget)
                } else {
                    chatRepository.sendDirectMessageRemote(
                        peerId = liveItem.peerId,
                        peerDisplayName = liveItem.peerDisplayName,
                        peerUsername = liveItem.peerUsername,
                        peerPhotoUrl = liveItem.peerPhotoUrl,
                        senderName = liveItem.senderName,
                        senderPhotoUrl = liveItem.senderPhotoUrl,
                        text = liveItem.text,
                        attachment = attachment,
                        replyTo = replyTarget,
                        explicitMessageId = liveItem.messageId,
                        isRetry = isRetryAttempt,
                    )
                }
            }

            result.onSuccess {
                logStage(liveItem, stage, "OK:SENT", "synced")
                markSyncedAndRemove(liveItem.messageId, MessageStatus.SENT.name, liveItem.retryCount)
            }.onFailure { error ->
                handleFirestoreFailure(liveItem, stage, error)
            }
        } catch (e: CancellationException) {
            dao.updateOutboxStatus(item.messageId, "PENDING", item.retryCount, null)
            dao.updateMessageSyncState(item.messageId, "PENDING", MessageStatus.PENDING.name, null, item.retryCount)
            throw e
        } catch (e: Exception) {
            handleFirestoreFailure(item, stage, e)
        }
    }

    private suspend fun handleFirestoreFailure(item: OutboxMessageEntity, stage: String, error: Throwable) {
        val nextRetry = item.retryCount + 1
        val errorCode = classifyErrorCode(error)
        val rawMsg = error.localizedMessage ?: error.javaClass.simpleName
        val diagnostic = "[$stage/$errorCode] $rawMsg"
        val permanent = isPermanentFirestoreError(error) || nextRetry >= MAX_AUTO_RETRIES
        val nextState = if (permanent) "FAILED" else "PENDING"

        dao.updateOutboxStatus(item.messageId, nextState, nextRetry, diagnostic)
        dao.updateMessageSyncState(
            messageId = item.messageId,
            syncState = nextState,
            serverStatus = if (permanent) MessageStatus.FAILED.name else MessageStatus.PENDING.name,
            lastError = diagnostic,
            retryCount = nextRetry,
        )
        logStage(item, stage, "$errorCode:$nextState", "attempt=$nextRetry detail=$rawMsg")

        if (!permanent) {
            val delayMs = (2_000L * (1L shl (nextRetry - 1).coerceAtMost(3))).coerceAtMost(16_000L)
            scope.launch {
                delay(delayMs)
                flushPendingQueue()
            }
        }
    }

    private suspend fun markSyncedAndRemove(messageId: String, serverStatus: String, retryCount: Int) {
        dao.removeOutboxMessage(messageId)
        dao.updateMessageSyncState(
            messageId = messageId,
            syncState = "SYNCED",
            serverStatus = serverStatus,
            lastError = null,
            retryCount = retryCount,
        )
    }

    private fun classifyErrorCode(error: Throwable): String = when (error) {
        is FirebaseFirestoreException -> error.code.name
        else -> error.javaClass.simpleName
    }

    private fun isPermanentFirestoreError(error: Throwable): Boolean {
        if (error is FirebaseFirestoreException) {
            return when (error.code) {
                FirebaseFirestoreException.Code.PERMISSION_DENIED,
                FirebaseFirestoreException.Code.INVALID_ARGUMENT,
                FirebaseFirestoreException.Code.NOT_FOUND,
                FirebaseFirestoreException.Code.FAILED_PRECONDITION,
                FirebaseFirestoreException.Code.UNAUTHENTICATED -> true
                else -> false
            }
        }
        val lower = (error.message ?: "").lowercase()
        return lower.contains("permission_denied") ||
            lower.contains("no longer a member") ||
            lower.contains("no longer exists") ||
            lower.contains("invalid recipient") ||
            lower.contains("must be signed in")
    }

    private fun logStage(item: OutboxMessageEntity, stage: String, code: String, detail: String) {
        Log.i(
            TAG,
            "stage=$stage chatType=${item.chatType} chatId=${item.chatId} msg=${item.messageId} code=$code detail=$detail"
        )
    }

    companion object {
        private const val TAG = "MakadonSync"
        private const val MAX_AUTO_RETRIES = 4
    }
}
