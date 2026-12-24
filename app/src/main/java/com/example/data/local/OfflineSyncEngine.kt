package com.example.data.local

import android.util.Log
import com.example.core.common.NetworkMonitor
import com.example.core.datastore.RelayConfig
import com.example.core.datastore.RelayPreferences
import com.example.data.attachment.PreparedAttachment
import com.example.data.relay.RelayClient
import com.example.data.relay.RelayEventDto
import com.example.data.relay.RelayPollResult
import com.example.data.relay.RelaySendResult
import com.example.data.repository.ChatRepository
import com.example.data.repository.GroupRepository
import com.example.domain.model.ChatType
import com.example.domain.model.MessageStatus
import com.google.firebase.Firebase
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import java.util.concurrent.atomic.AtomicBoolean

enum class RelayConnectionState {
    DISABLED,
    CONNECTING,
    CONNECTED,
    FALLBACK_FIRESTORE,
}

/**
 * Durable offline-first outbox processor backed by Room SQLite (v0.2.2).
 *
 * Guarantees:
 * - Never drops concurrent sends: `pendingFlushRequested` re-drains newly queued rows before releasing.
 * - Never cancels in-flight sends when leaving a chat screen: `requestFlush()` runs on the engine scope.
 * - Never leaves rows stuck in `SENDING` on cancellation or unexpected exception.
 * - Refreshes expired Firebase ID Tokens once on relay HTTP 401 before reporting auth failure.
 * - Falls back cleanly to Firestore with the exact same `messageId` on timeout, 429, 5xx, DNS/TLS,
 *   or non-API proxy responses (both DIRECT and GROUP chats).
 * - Never masks genuine server domain rejections (400/403/404/409/413) or `PERMISSION_DENIED`.
 * - Logs structured diagnostics: `stage`, `chatType`, `chatId`, `messageId`, `code`, `attempt`.
 */
class OfflineSyncEngine(
    private val dao: MakadonDao,
    private val chatRepository: ChatRepository,
    private val groupRepository: GroupRepository,
    private val networkMonitor: NetworkMonitor,
    private val relayClient: RelayClient? = null,
    private val relayPreferences: RelayPreferences? = null,
    private val auth: FirebaseAuth? = null,
    private val idTokenProvider: (suspend (Boolean) -> String?)? = null,
    private val currentUidProvider: (() -> String?)? = null,
    private val directFallbackSender: (suspend (OutboxMessageEntity, PreparedAttachment?) -> Result<Unit>)? = null,
    private val groupFallbackSender: (suspend (OutboxMessageEntity, PreparedAttachment?) -> Result<Unit>)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushMutex = Mutex()
    private val healthCheckMutex = Mutex()
    private val pendingFlushRequested = AtomicBoolean(false)
    private var started = false
    private var relayLoopStarted = false

    private val _relayState = MutableStateFlow(RelayConnectionState.DISABLED)
    val relayState: StateFlow<RelayConnectionState> = _relayState.asStateFlow()

    private val _relayStatusMessage = MutableStateFlow<String?>(null)
    val relayStatusMessage: StateFlow<String?> = _relayStatusMessage.asStateFlow()

    private fun resolveAuth(): FirebaseAuth? = auth ?: runCatching { Firebase.auth }.getOrNull()

    private fun resolveCurrentUid(): String? =
        currentUidProvider?.invoke() ?: resolveAuth()?.currentUser?.uid

    private suspend fun resolveIdToken(forceRefresh: Boolean = false): String? {
        if (idTokenProvider != null) return idTokenProvider.invoke(forceRefresh)
        val user = resolveAuth()?.currentUser ?: return null
        return runCatching { user.getIdToken(forceRefresh).await().token }.getOrNull()
    }

    fun startAutoSync() {
        if (started) return
        started = true
        scope.launch {
            relayPreferences?.ensureDefaultSeeded()
            // Recover any rows left in SENDING from a prior process kill
            dao.resetStuckSendingMessages()
            networkMonitor.isOnline.collectLatest { online ->
                if (online) {
                    verifyAndActivateRelay()
                    flushPendingQueue()
                }
            }
        }
        startRelayEventLoop()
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

    suspend fun verifyAndActivateRelay(rawOverrideUrl: String? = null): Boolean {
        val client = relayClient ?: return false
        val prefs = relayPreferences ?: return false
        if (!healthCheckMutex.tryLock()) return false
        return try {
            val seeded = prefs.ensureDefaultSeeded()
            val targetUrl = rawOverrideUrl?.let { RelayConfig.normalizeBaseUrl(it) } ?: seeded.baseUrl

            if (!RelayConfig.isValidHttpsBaseUrl(targetUrl)) {
                _relayStatusMessage.value = "Invalid relay URL — must start with https://. Using direct Firestore."
                _relayState.value = RelayConnectionState.DISABLED
                return false
            }

            if (seeded.userOverrideEnabled && !seeded.enabled && rawOverrideUrl == null) {
                _relayStatusMessage.value = "Relay disabled manually — direct Firestore sync active."
                _relayState.value = RelayConnectionState.DISABLED
                return false
            }

            _relayState.value = RelayConnectionState.CONNECTING
            _relayStatusMessage.value = "Checking $targetUrl/health…"

            val healthResult = client.checkHealth(targetUrl)
            healthResult.fold(
                onSuccess = { health ->
                    val wsNote = if (health.websocketSupported) "WebSocket" else "HTTPS long-poll"
                    if (health.ok && health.firestoreConfigured) {
                        val autoEnabled = prefs.enableAutomaticallyIfAllowed()
                        val latest = prefs.currentConfig()
                        val activeNow = latest.enabled || autoEnabled
                        _relayState.value = if (activeNow) {
                            RelayConnectionState.CONNECTED
                        } else {
                            RelayConnectionState.DISABLED
                        }
                        _relayStatusMessage.value = if (autoEnabled) {
                            "Auto-enabled • v${health.version} • $wsNote • Firestore OK"
                        } else {
                            "Online • v${health.version} • $wsNote • Firestore OK"
                        }
                        Log.i(TAG, "stage=RELAY_HEALTH outcome=OK url=$targetUrl version=${health.version} autoEnabled=$autoEnabled")
                        true
                    } else {
                        val detail = if (!health.firestoreConfigured) {
                            "Firestore NOT configured on server"
                        } else {
                            "Relay reported unhealthy status"
                        }
                        _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                        _relayStatusMessage.value = "$detail — using direct Firestore fallback."
                        Log.w(TAG, "stage=RELAY_HEALTH outcome=DEGRADED url=$targetUrl detail=$detail")
                        false
                    }
                },
                onFailure = { error ->
                    _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                    _relayStatusMessage.value =
                        "Relay unavailable (${error.localizedMessage ?: "Unreachable"}) — using direct Firestore fallback."
                    Log.w(TAG, "stage=RELAY_HEALTH outcome=UNAVAILABLE url=$targetUrl detail=${error.localizedMessage}")
                    false
                },
            )
        } finally {
            healthCheckMutex.unlock()
        }
    }

    private fun startRelayEventLoop() {
        if (relayLoopStarted || relayClient == null || relayPreferences == null) return
        relayLoopStarted = true
        scope.launch {
            combine(
                networkMonitor.isOnline,
                relayPreferences.configFlow,
            ) { online, config -> online to config }
                .collectLatest { (online, config) ->
                    if (!config.isActive) {
                        if (config.userOverrideEnabled && !config.enabled) {
                            _relayState.value = RelayConnectionState.DISABLED
                        }
                        return@collectLatest
                    }
                    if (!online) {
                        _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                        return@collectLatest
                    }
                    runLongPollLoop(config)
                }
        }
    }

    private suspend fun runLongPollLoop(config: RelayConfig) {
        val client = relayClient ?: return
        var cursor = 0L
        var backoffMs = 2_000L

        while (true) {
            val uid = resolveCurrentUid()
            if (uid == null) {
                _relayState.value = RelayConnectionState.DISABLED
                delay(3_000L)
                continue
            }
            val idToken = resolveIdToken(false)
            if (idToken.isNullOrBlank()) {
                _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                Log.w(TAG, "stage=RELAY_POLL_AUTH code=missing_token outcome=BACKOFF")
                delay(backoffMs)
                backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                continue
            }

            _relayState.value = if (backoffMs == 2_000L && cursor > 0L) {
                RelayConnectionState.CONNECTED
            } else {
                RelayConnectionState.CONNECTING
            }

            when (val result = client.pollEvents(config.baseUrl, idToken, cursor, timeoutSeconds = 10)) {
                is RelayPollResult.Ok -> {
                    _relayState.value = RelayConnectionState.CONNECTED
                    backoffMs = 2_000L
                    cursor = result.nextCursor
                    result.events.forEach { ev ->
                        applyIncomingRelayEvent(ev, uid)
                    }
                    if (result.resyncRequired) {
                        Log.i(TAG, "stage=RELAY_POLL outcome=RESYNC_REQUIRED nextCursor=$cursor")
                    }
                }

                is RelayPollResult.Unauthorized -> {
                    _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                    Log.w(TAG, "stage=RELAY_POLL code=UNAUTHORIZED detail=${result.reason}")
                    resolveIdToken(true)
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                }

                is RelayPollResult.Unavailable -> {
                    _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                    Log.w(TAG, "stage=RELAY_POLL code=${result.httpCode ?: "net"} detail=${result.reason}")
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                }
            }
        }
    }

    internal suspend fun applyIncomingRelayEvent(ev: RelayEventDto, currentUserId: String) {
        if (ev.chatId.isBlank() || ev.messageId.isBlank()) return
        when (ev.eventType) {
            "message_created" -> {
                val existing = dao.getMessage(ev.messageId)
                if (existing != null && existing.localSyncState == "SYNCED") return

                val entity = MessageEntity(
                    messageId = ev.messageId,
                    chatId = ev.chatId,
                    chatType = ev.chatType,
                    senderId = ev.senderId,
                    senderName = ev.senderName,
                    senderPhotoUrl = ev.senderPhotoUrl,
                    receiverId = ev.receiverId,
                    text = ev.text,
                    messageType = ev.messageType,
                    serverStatus = ev.serverStatus,
                    localSyncState = "SYNCED",
                    attachmentName = ev.attachmentName,
                    attachmentMimeType = ev.attachmentMimeType,
                    attachmentSizeBytes = ev.attachmentSizeBytes,
                    attachmentThumbBase64 = ev.attachmentThumbBase64,
                    createdAtMillis = ev.createdAtMillis.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    updatedAtMillis = System.currentTimeMillis(),
                )
                dao.upsertMessage(entity)

                val existingConv = dao.getConversation(ev.chatId)
                if (existingConv != null && ev.createdAtMillis >= existingConv.lastMessageAtMillis) {
                    val preview = when {
                        ev.text.isNotBlank() -> ev.text.take(500)
                        ev.messageType == "IMAGE" -> "Photo"
                        else -> "File: ${ev.attachmentName.take(120)}"
                    }
                    dao.upsertConversation(
                        existingConv.copy(
                            lastMessageText = preview,
                            lastMessageSenderId = ev.senderId,
                            lastMessageSenderName = ev.senderName,
                            lastMessageType = ev.messageType,
                            lastMessageStatus = ev.serverStatus,
                            lastMessageAtMillis = ev.createdAtMillis,
                            unreadCount = if (ev.senderId == currentUserId) 0L else existingConv.unreadCount + 1L,
                            updatedAtMillis = System.currentTimeMillis(),
                        )
                    )
                }
            }

            "message_status" -> {
                val existing = dao.getMessage(ev.messageId) ?: return
                if (ev.serverStatus.isNotBlank()) {
                    dao.updateMessageSyncState(
                        messageId = ev.messageId,
                        syncState = "SYNCED",
                        serverStatus = ev.serverStatus,
                        lastError = null,
                        retryCount = existing.retryCount,
                    )
                }
            }
        }
    }

    fun observePendingCount(userId: String): Flow<Int> = dao.observePendingOutboxCount(userId)

    suspend fun flushPendingQueue() {
        // Record flush request so concurrent sends inserted during an active flush are never dropped.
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
        // Drain anything else queued concurrently
        flushPendingQueue()
    }

    private suspend fun dispatchSingle(item: OutboxMessageEntity) {
        var stage = "OUTBOX_PREP"
        try {
            // Re-read in case a Firestore snapshot already confirmed & deleted this row
            val liveItem = dao.getOutboxMessage(item.messageId) ?: return
            if (liveItem.status == "SYNCED") return

            dao.updateOutboxStatus(liveItem.messageId, "SENDING", liveItem.retryCount, null)
            dao.updateMessageSyncState(liveItem.messageId, "SENDING", MessageStatus.SENDING.name, null, liveItem.retryCount)

            // 1. Try PythonAnywhere HTTPS relay first when configured & active
            var usedRelayFallback = false
            val relayConfig = relayPreferences?.currentConfig()
            val relayOutcome: RelaySendResult? = if (relayClient != null && relayConfig != null && relayConfig.isActive) {
                stage = "RELAY_AUTH"
                val idToken = resolveIdToken(false)
                if (!idToken.isNullOrBlank()) {
                    stage = "RELAY_SEND"
                    val firstAttempt = relayClient.sendMessage(relayConfig.baseUrl, idToken, liveItem)
                    if (firstAttempt is RelaySendResult.Unauthorized) {
                        // Token may be expired or stale — force refresh ONCE and retry against relay
                        Log.w(
                            TAG,
                            "stage=RELAY_AUTH_REFRESH chatType=${liveItem.chatType} chatId=${liveItem.chatId} " +
                                "msg=${liveItem.messageId} code=HTTP_${firstAttempt.httpCode}:${firstAttempt.code}"
                        )
                        stage = "RELAY_AUTH_RETRY"
                        val refreshedToken = resolveIdToken(true)
                        if (!refreshedToken.isNullOrBlank()) {
                            relayClient.sendMessage(relayConfig.baseUrl, refreshedToken, liveItem)
                        } else {
                            firstAttempt
                        }
                    } else {
                        firstAttempt
                    }
                } else {
                    if (resolveCurrentUid() == null) {
                        markFailed(liveItem, "RELAY_AUTH", "NO_SESSION", "Please sign in with Google again.")
                        return
                    }
                    RelaySendResult.Unavailable(
                        reason = "Missing Firebase ID token for relay.",
                        code = "token_unavailable",
                    )
                }
            } else {
                null
            }

            when (relayOutcome) {
                is RelaySendResult.Accepted -> {
                    _relayState.value = RelayConnectionState.CONNECTED
                    logStage(liveItem, "RELAY_SEND", "OK:${relayOutcome.serverStatus}", "dup=${relayOutcome.duplicateIgnored}")
                    markSyncedAndRemove(liveItem.messageId, relayOutcome.serverStatus, liveItem.retryCount)
                    return
                }

                is RelaySendResult.Unauthorized -> {
                    // Token still rejected after forced refresh — report honestly without masking as SENT
                    val code = "HTTP_${relayOutcome.httpCode}:${relayOutcome.code}"
                    markFailed(liveItem, "RELAY_AUTH", code, relayOutcome.message)
                    return
                }

                is RelaySendResult.Rejected -> {
                    // Server explicitly denied (authz/membership/validation) — do NOT bypass server rules
                    val code = "HTTP_${relayOutcome.httpCode}:${relayOutcome.code}"
                    markFailed(liveItem, "RELAY_SEND", code, relayOutcome.message)
                    return
                }

                is RelaySendResult.Unavailable -> {
                    usedRelayFallback = true
                    _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                    val code = relayOutcome.httpCode?.let { "HTTP_${it}:${relayOutcome.code}" } ?: relayOutcome.code
                    logStage(liveItem, "FIRESTORE_FALLBACK", code, relayOutcome.reason)
                }

                null -> Unit // Relay disabled; use direct Firestore normally
            }

            // 2. Direct Firestore path (default when relay disabled, or safe fallback when relay is down)
            stage = if (usedRelayFallback) "FIRESTORE_FALLBACK" else "FIRESTORE_DIRECT"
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

            val result = if (liveItem.chatType == ChatType.GROUP.name) {
                if (groupFallbackSender != null) {
                    groupFallbackSender.invoke(liveItem, attachment)
                } else {
                    groupRepository.sendGroupMessageRemote(
                        groupId = liveItem.chatId,
                        messageId = liveItem.messageId,
                        senderName = liveItem.senderName,
                        senderPhotoUrl = liveItem.senderPhotoUrl,
                        text = liveItem.text,
                        attachment = attachment,
                    )
                }
            } else {
                if (directFallbackSender != null) {
                    directFallbackSender.invoke(liveItem, attachment)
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
                        explicitMessageId = liveItem.messageId,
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
            // Reset BOTH outbox and message entity back to PENDING so UI never gets stuck in SENDING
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
            // Schedule bounded backoff retry so transient glitches recover automatically
            val delayMs = (2_000L * (1L shl (nextRetry - 1).coerceAtMost(3))).coerceAtMost(16_000L)
            scope.launch {
                delay(delayMs)
                flushPendingQueue()
            }
        }
    }

    private suspend fun markFailed(item: OutboxMessageEntity, stage: String, code: String, message: String) {
        val diagnostic = "[$stage/$code] $message"
        val nextRetry = item.retryCount + 1
        dao.updateOutboxStatus(item.messageId, "FAILED", nextRetry, diagnostic)
        dao.updateMessageSyncState(
            messageId = item.messageId,
            syncState = "FAILED",
            serverStatus = MessageStatus.FAILED.name,
            lastError = diagnostic,
            retryCount = nextRetry,
        )
        logStage(item, stage, "$code:FAILED", "attempt=$nextRetry detail=$message")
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
