package com.example.features.chats

import android.content.Context
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.common.NetworkMonitor
import com.example.core.common.NotificationHelper
import com.example.core.common.extractFirestoreRootError
import com.example.data.local.OfflineSyncEngine
import com.example.data.repository.ChatRepository
import com.example.data.repository.UserRepository
import com.example.domain.model.ChatFilter
import com.example.domain.model.ChatType
import com.example.domain.model.PublicProfile
import com.example.domain.model.UiState
import com.example.domain.model.UserConversation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ConversationRowUi(
    val conversation: UserConversation,
    val peerOnline: Boolean = false,
)

@OptIn(ExperimentalCoroutinesApi::class)
class ChatsViewModel(
    private val chatRepository: ChatRepository,
    private val userRepository: UserRepository,
    private val offlineSyncEngine: OfflineSyncEngine,
    networkMonitor: NetworkMonitor,
    private val currentUserId: String,
    private val appContext: Context,
) : ViewModel() {

    private var activeChatId: String? = null
    private var notificationsEnabled: Boolean = true
    private val lastNotifiedFingerprint: MutableMap<String, String> = mutableMapOf()
    private var initialSnapshotProcessed = false

    val isOnline: StateFlow<Boolean> = networkMonitor.isOnline
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), true)

    val pendingOutboxCount: StateFlow<Int> = offlineSyncEngine.observePendingCount(currentUserId)
        .catch { emit(0) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), 0)

    private val _filterQuery = MutableStateFlow("")
    val filterQuery: StateFlow<String> = _filterQuery.asStateFlow()

    private val _chatFilter = MutableStateFlow(ChatFilter.ALL)
    val chatFilter: StateFlow<ChatFilter> = _chatFilter.asStateFlow()

    private val _actionMessage = MutableStateFlow<String?>(null)
    val actionMessage: StateFlow<String?> = _actionMessage.asStateFlow()

    private val _syncError = MutableStateFlow<String?>(null)
    val syncError: StateFlow<String?> = _syncError.asStateFlow()

    private val discoverableProfiles: StateFlow<Map<String, PublicProfile>> =
        userRepository.observeDiscoverableProfiles(excludeUserId = currentUserId)
            .map { list -> list.associateBy { it.userId } }
            .catch { error ->
                val root = extractFirestoreRootError(error)
                if (root == null && error is CancellationException) throw error
                Log.w("ChatsVM", "Presence lookup skipped", root ?: error)
                emit(emptyMap())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyMap())

    // All local conversations from Room for unread count badges & notification diffing
    private val allLocalConversations: StateFlow<List<UserConversation>> =
        chatRepository.observeConversationsLocal(currentUserId, ChatFilter.ALL)
            .catch { error ->
                Log.w("ChatsVM", "Local Room read failed", error)
                emit(emptyList())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    // Filtered conversations directly from Room (Local-First)
    private val filteredLocalConversations: StateFlow<List<UserConversation>> =
        _chatFilter.flatMapLatest { filter ->
            chatRepository.observeConversationsLocal(currentUserId, filter)
        }
            .catch { error ->
                Log.w("ChatsVM", "Filtered Room read failed", error)
                emit(emptyList())
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val conversationsState: StateFlow<UiState<List<ConversationRowUi>>> = combine(
        filteredLocalConversations,
        discoverableProfiles,
        _filterQuery,
        _syncError,
    ) { localList, profiles, query, syncErr ->
        val trimmed = query.trim().lowercase()
        val mapped = localList
            .filter { conv ->
                trimmed.isEmpty() ||
                    conv.peerDisplayName.lowercase().contains(trimmed) ||
                    conv.peerUsername.lowercase().contains(trimmed) ||
                    conv.lastMessageText.lowercase().contains(trimmed) ||
                    conv.lastMessageSenderName.lowercase().contains(trimmed)
            }
            .map { conv ->
                ConversationRowUi(
                    conversation = conv,
                    peerOnline = conv.resolvedChatType() == ChatType.DIRECT &&
                        profiles[conv.peerId]?.online == true,
                )
            }
        if (mapped.isEmpty() && syncErr != null && localList.isEmpty()) {
            UiState.Error(syncErr)
        } else {
            UiState.Success(mapped)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), UiState.Loading)

    val totalUnread: StateFlow<Long> = allLocalConversations
        .map { list -> list.sumOf { if (it.muted) 0L else it.unreadCount } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), 0L)

    init {
        // Cloud -> Room incremental sync listener (keeps Room up to date while online)
        viewModelScope.launch {
            chatRepository.syncConversationsFromCloud(currentUserId) { remoteList ->
                _syncError.value = null
                handleIncomingNotifications(remoteList)
            }
                .catch { error ->
                    val root = extractFirestoreRootError(error)
                    if (root == null && error is CancellationException) throw error
                    val err = root ?: error
                    Log.w("ChatsVM", "Cloud conversation sync error", err)
                    _syncError.value = err.message ?: "Unable to sync conversations"
                }
                .collect {}
        }

        viewModelScope.launch {
            userRepository.observePrivateUser(currentUserId)
                .catch { error ->
                    val root = extractFirestoreRootError(error)
                    if (root == null && error is CancellationException) throw error
                }
                .collect { privateUser ->
                    if (privateUser != null) {
                        notificationsEnabled = privateUser.notificationsEnabled
                    }
                }
        }
    }

    fun setActiveChatId(chatId: String?) {
        activeChatId = chatId
    }

    fun onFilterQueryChanged(value: String) {
        _filterQuery.value = value
    }

    fun onChatFilterSelected(filter: ChatFilter) {
        _chatFilter.value = filter
    }

    fun clearActionMessage() {
        _actionMessage.value = null
    }

    fun flushOutboxNow() {
        viewModelScope.launch {
            offlineSyncEngine.flushPendingQueue()
        }
    }

    fun togglePin(conv: UserConversation) {
        viewModelScope.launch {
            chatRepository.togglePin(conv.chatId, !conv.pinned)
                .onFailure { _actionMessage.value = it.localizedMessage ?: "Failed to update pin." }
        }
    }

    fun toggleMute(conv: UserConversation) {
        viewModelScope.launch {
            chatRepository.toggleMute(conv.chatId, !conv.muted)
                .onFailure { _actionMessage.value = it.localizedMessage ?: "Failed to update mute." }
        }
    }

    fun removeFromList(conv: UserConversation) {
        viewModelScope.launch {
            chatRepository.removeConversationFromList(conv.chatId)
                .onSuccess { _actionMessage.value = "Conversation hidden from list." }
                .onFailure { _actionMessage.value = it.localizedMessage ?: "Failed to remove chat." }
        }
    }

    private fun handleIncomingNotifications(list: List<UserConversation>) {
        if (!initialSnapshotProcessed) {
            list.forEach { conv ->
                lastNotifiedFingerprint[conv.chatId] = fingerprint(conv)
            }
            initialSnapshotProcessed = true
            return
        }

        if (!notificationsEnabled) return

        list.forEach { conv ->
            val fp = fingerprint(conv)
            val prev = lastNotifiedFingerprint[conv.chatId]
            lastNotifiedFingerprint[conv.chatId] = fp

            val isIncoming = conv.lastMessageSenderId.isNotBlank() &&
                conv.lastMessageSenderId != currentUserId
            val hasNewMessage = prev != null && prev != fp && conv.unreadCount > 0
            if (isIncoming && hasNewMessage && !conv.muted && activeChatId != conv.chatId) {
                val preview = if (conv.resolvedChatType() == ChatType.GROUP && conv.lastMessageSenderName.isNotBlank()) {
                    "${conv.lastMessageSenderName}: ${conv.lastMessageText}"
                } else {
                    conv.lastMessageText
                }
                NotificationHelper.showIncomingMessageNotification(
                    context = appContext,
                    chatId = conv.chatId,
                    peerId = conv.peerId,
                    peerName = conv.peerDisplayName,
                    peerUsername = conv.peerUsername,
                    preview = preview,
                    chatType = conv.resolvedChatType().name,
                )
            }
        }
    }

    private fun fingerprint(conv: UserConversation): String =
        "${conv.lastMessageSenderId}|${conv.lastMessageAt?.seconds ?: 0}|${conv.lastMessageText}|${conv.unreadCount}"
}
