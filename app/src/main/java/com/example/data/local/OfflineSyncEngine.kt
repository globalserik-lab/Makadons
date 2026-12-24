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

enum class RelayConnectionState {
    DISABLED,
    CONNECTING,
    CONNECTED,
    FALLBACK_FIRESTORE,
}

/**
 * Durable offline-first outbox processor backed by Room SQLite (v0.2.2).
 *
 * Single-source-of-truth routing:
 * - On fresh installs, seeds the built-in PythonAnywhere HTTPS relay URL and automatically runs
 *   a /health verification check. When healthy & configured, enables the relay automatically
 *   (unless the user explicitly disabled it in Settings).
 * - When PythonAnywhere HTTPS relay is enabled & reachable, Android sends ONLY to the relay
 *   with a verified Firebase ID Token; the relay transactionally writes Firestore and notifies
 *   connected peers (zero double-write).
 * - If the relay rejects a message for auth/permission/validation (400/401/403/404/409/413),
 *   it marks FAILED immediately without bypassing server rules.
 * - If the relay is disabled or unreachable (offline, timeout, 5xx), OfflineSyncEngine falls
 *   back gracefully to direct Firestore write using the exact same deterministic messageId
 *   (idempotency checks prevent duplicates).
 */
class OfflineSyncEngine(
    private val dao: MakadonDao,
    private val chatRepository: ChatRepository,
    private val groupRepository: GroupRepository,
    private val networkMonitor: NetworkMonitor,
    private val relayClient: RelayClient? = null,
    private val relayPreferences: RelayPreferences? = null,
    private val auth: FirebaseAuth? = null,
    private val idTokenProvider: (suspend () -> String?)? = null,
    private val currentUidProvider: (() -> String?)? = null,
    private val directFallbackSender: (suspend (OutboxMessageEntity, PreparedAttachment?) -> Result<Unit>)? = null,
    private val groupFallbackSender: (suspend (OutboxMessageEntity, PreparedAttachment?) -> Result<Unit>)? = null,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val flushMutex = Mutex()
    private val healthCheckMutex = Mutex()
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
        if (idTokenProvider != null) return idTokenProvider.invoke()
        val user = resolveAuth()?.currentUser ?: return null
        return runCatching { user.getIdToken(forceRefresh).await().token }.getOrNull()
    }

    fun startAutoSync() {
        if (started) return
        started = true
        scope.launch {
            relayPreferences?.ensureDefaultSeeded()
            networkMonitor.isOnline.collectLatest { online ->
                if (online) {
                    verifyAndActivateRelay()
                    flushPendingQueue()
                }
            }
        }
        startRelayEventLoop()
    }

    /**
     * Automatically validates the configured relay URL and runs /health.
     * - Seeds the built-in default URL if missing.
     * - On new installations (no explicit user override), enables the relay automatically
     *   if configuration is valid and /health reports ok + firestoreConfigured.
     * - If the relay is temporarily unreachable, sets FALLBACK_FIRESTORE so messaging
     *   continues seamlessly via direct Firestore without blocking or losing messages.
     */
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
                        true
                    } else {
                        val detail = if (!health.firestoreConfigured) {
                            "Firestore NOT configured on server"
                        } else {
                            "Relay reported unhealthy status"
                        }
                        _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                        _relayStatusMessage.value = "$detail — using direct Firestore fallback."
                        false
                    }
                },
                onFailure = { error ->
                    _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                    _relayStatusMessage.value =
                        "Relay unavailable (${error.localizedMessage ?: "Unreachable"}) — using direct Firestore fallback."
                    Log.w("OfflineSync", "Auto relay health check failed: ${error.localizedMessage}")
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
                        Log.i("OfflineSync", "Relay cursor reset — Firestore snapshots will reconcile missed items.")
                    }
                }

                is RelayPollResult.Unauthorized -> {
                    _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                    resolveIdToken(true)
                    delay(backoffMs)
                    backoffMs = (backoffMs * 2).coerceAtMost(30_000L)
                }

                is RelayPollResult.Unavailable -> {
                    _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                    Log.w("OfflineSync", "Relay long-poll disconnected: ${result.reason}")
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

            // 1. Try PythonAnywhere HTTPS relay first when configured & active
            val relayConfig = relayPreferences?.currentConfig()
            val relayOutcome = if (relayClient != null && relayConfig != null && relayConfig.isActive) {
                val idToken = resolveIdToken(false)
                if (!idToken.isNullOrBlank()) {
                    relayClient.sendMessage(relayConfig.baseUrl, idToken, item)
                } else {
                    RelaySendResult.Unavailable("Missing Firebase ID token for relay.")
                }
            } else {
                null
            }

            when (relayOutcome) {
                is RelaySendResult.Accepted -> {
                    _relayState.value = RelayConnectionState.CONNECTED
                    markSyncedAndRemove(item.messageId, relayOutcome.serverStatus, item.retryCount)
                    return
                }

                is RelaySendResult.Rejected -> {
                    // Server explicitly denied (auth/membership/validation) — do NOT bypass via direct write
                    val msg = "${relayOutcome.code}: ${relayOutcome.message}"
                    dao.updateOutboxStatus(item.messageId, "FAILED", item.retryCount + 1, msg)
                    dao.updateMessageSyncState(
                        messageId = item.messageId,
                        syncState = "FAILED",
                        serverStatus = MessageStatus.FAILED.name,
                        lastError = msg,
                        retryCount = item.retryCount + 1,
                    )
                    Log.w("OfflineSync", "Relay rejected ${item.messageId}: $msg")
                    return
                }

                is RelaySendResult.Unavailable -> {
                    _relayState.value = RelayConnectionState.FALLBACK_FIRESTORE
                    Log.w("OfflineSync", "Relay unavailable (${relayOutcome.reason}); falling back to Firestore.")
                }

                null -> Unit // Relay disabled; use direct Firestore normally
            }

            // 2. Direct Firestore path (default when relay disabled, or safe fallback when relay is down)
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
                if (groupFallbackSender != null) {
                    groupFallbackSender.invoke(item, attachment)
                } else {
                    groupRepository.sendGroupMessageRemote(
                        groupId = item.chatId,
                        messageId = item.messageId,
                        senderName = item.senderName,
                        senderPhotoUrl = item.senderPhotoUrl,
                        text = item.text,
                        attachment = attachment,
                    )
                }
            } else {
                if (directFallbackSender != null) {
                    directFallbackSender.invoke(item, attachment)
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
            }

            result.onSuccess {
                markSyncedAndRemove(item.messageId, MessageStatus.SENT.name, item.retryCount)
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
