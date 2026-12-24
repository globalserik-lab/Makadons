package com.example.features.chat

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.common.NetworkMonitor
import com.example.core.common.extractFirestoreRootError
import com.example.core.storage.ChatMediaArchive
import com.example.core.storage.DownloadResult
import com.example.core.storage.FileDownloader
import com.example.data.attachment.AttachmentProcessor
import com.example.data.attachment.PreparedAttachment
import com.example.data.local.GroupEntity
import com.example.data.local.GroupMemberEntity
import com.example.data.local.OfflineSyncEngine
import com.example.data.repository.ChatRepository
import com.example.data.repository.GroupRepository
import com.example.data.repository.UserRepository
import com.example.domain.model.ChatMessage
import com.example.domain.model.ChatRouteArgs
import com.example.domain.model.ChatType
import com.example.domain.model.MessageType
import com.example.domain.model.MessageUiModel
import com.example.domain.model.PublicProfile
import com.example.domain.model.ReplyTarget
import com.example.domain.model.UiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val chatRepository: ChatRepository,
    private val groupRepository: GroupRepository,
    private val userRepository: UserRepository,
    private val offlineSyncEngine: OfflineSyncEngine,
    private val attachmentProcessor: AttachmentProcessor,
    private val chatMediaArchive: ChatMediaArchive,
    private val fileDownloader: FileDownloader,
    networkMonitor: NetworkMonitor,
    private val currentUserId: String,
    val routeArgs: ChatRouteArgs,
) : ViewModel() {

    val isGroup: Boolean = routeArgs.chatType == ChatType.GROUP

    val isOnline: StateFlow<Boolean> = networkMonitor.isOnline
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), true)

    private val _peerProfile = MutableStateFlow<PublicProfile?>(null)
    val peerProfile: StateFlow<PublicProfile?> = _peerProfile.asStateFlow()

    val groupEntity: StateFlow<GroupEntity?> = if (isGroup) {
        groupRepository.observeGroupLocal(routeArgs.chatId)
            .catch { emit(null) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), null)
    } else {
        MutableStateFlow(null)
    }

    val groupMembers: StateFlow<List<GroupMemberEntity>> = if (isGroup) {
        groupRepository.observeGroupMembersLocal(routeArgs.chatId)
            .catch { emit(emptyList()) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())
    } else {
        MutableStateFlow(emptyList())
    }

    private val _myProfile = MutableStateFlow<PublicProfile?>(null)
    private var sendReadReceipts: Boolean = true

    private val _draftText = MutableStateFlow("")
    val draftText: StateFlow<String> = _draftText.asStateFlow()

    private val _editingMessage = MutableStateFlow<ChatMessage?>(null)
    val editingMessage: StateFlow<ChatMessage?> = _editingMessage.asStateFlow()

    private val _replyingToMessage = MutableStateFlow<ReplyTarget?>(null)
    val replyingToMessage: StateFlow<ReplyTarget?> = _replyingToMessage.asStateFlow()

    private val _pendingAttachment = MutableStateFlow<PreparedAttachment?>(null)
    val pendingAttachment: StateFlow<PreparedAttachment?> = _pendingAttachment.asStateFlow()

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _errorBanner = MutableStateFlow<String?>(null)
    val errorBanner: StateFlow<String?> = _errorBanner.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _pendingSafDownload = MutableStateFlow<DownloadResult.NeedsSafPicker?>(null)
    val pendingSafDownload: StateFlow<DownloadResult.NeedsSafPicker?> = _pendingSafDownload.asStateFlow()

    private val _displayLimit = MutableStateFlow(INITIAL_PAGE_SIZE)
    private val _isLoadingOlder = MutableStateFlow(false)
    val isLoadingOlder: StateFlow<Boolean> = _isLoadingOlder.asStateFlow()

    private val _hasMoreOlder = MutableStateFlow(true)
    val hasMoreOlder: StateFlow<Boolean> = _hasMoreOlder.asStateFlow()

    // Local-First Room stream: renders immediately even with zero internet
    val messagesState: StateFlow<UiState<List<MessageUiModel>>> =
        _displayLimit.flatMapLatest { limit ->
            chatRepository.observeMessagesLocal(routeArgs.chatId, limit)
        }
            .map<List<MessageUiModel>, UiState<List<MessageUiModel>>> { list ->
                if (list.isEmpty()) {
                    UiState.Success(emptyList())
                } else {
                    UiState.Success(list)
                }
            }
            .catch { error ->
                Log.w("ChatVM", "Local Room message observe failed", error)
                emit(UiState.Error(error.localizedMessage ?: "Unable to read local message cache"))
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), UiState.Loading)

    init {
        viewModelScope.launch {
            chatRepository.restoreArchivedChatMessages(currentUserId, routeArgs.chatId)
            chatRepository.clearUnread(routeArgs.chatId)
        }
        viewModelScope.launch {
            userRepository.observePublicProfile(currentUserId)
                .catch { error ->
                    if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
                }
                .collect { _myProfile.value = it }
        }
        viewModelScope.launch {
            userRepository.observePrivateUser(currentUserId)
                .catch { error ->
                    if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
                }
                .collect { privateUser ->
                    if (privateUser != null) {
                        sendReadReceipts = privateUser.readReceiptsEnabled
                    }
                }
        }

        if (isGroup) {
            // Attach group metadata & message listeners (scoped to this ViewModel lifecycle)
            viewModelScope.launch {
                groupRepository.observeAndSyncGroup(routeArgs.chatId, currentUserId)
                    .catch { error ->
                        val root = extractFirestoreRootError(error)
                        if (root == null && error is CancellationException) throw error
                        Log.w("ChatVM", "Group metadata sync error", root ?: error)
                    }
                    .collect {}
            }
            viewModelScope.launch {
                groupRepository.observeAndSyncGroupMessages(
                    groupId = routeArgs.chatId,
                    currentUserId = currentUserId,
                    pageSize = INITIAL_PAGE_SIZE.toLong(),
                )
                    .catch { error ->
                        val root = extractFirestoreRootError(error)
                        if (root == null && error is CancellationException) throw error
                        val err = root ?: error
                        Log.w("ChatVM", "Group message sync error", err)
                        _errorBanner.value = "Showing cached messages (${err.localizedMessage ?: "sync paused"})"
                    }
                    .collect {}
            }
        } else {
            // Direct chat peer profile & single message sync listener
            viewModelScope.launch {
                userRepository.observePublicProfile(routeArgs.peerId)
                    .catch { error ->
                        if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
                    }
                    .collect { _peerProfile.value = it }
            }
            viewModelScope.launch {
                chatRepository.syncDirectMessagesFromCloud(
                    chatId = routeArgs.chatId,
                    currentUserId = currentUserId,
                    pageSize = INITIAL_PAGE_SIZE.toLong(),
                    onIncomingLoaded = { serverMessages ->
                        markIncomingSeen(serverMessages)
                    },
                )
                    .catch { error ->
                        val root = extractFirestoreRootError(error)
                        if (root == null && error is CancellationException) throw error
                        val err = root ?: error
                        Log.w("ChatVM", "Direct message sync error", err)
                        _errorBanner.value = "Showing cached messages (${err.localizedMessage ?: "sync paused"})"
                    }
                    .collect {}
            }
        }
    }

    fun onDraftChanged(text: String) {
        if (text.length <= 4000) {
            _draftText.value = text
        }
    }

    fun startEditing(message: ChatMessage) {
        _pendingAttachment.value = null
        _replyingToMessage.value = null
        _editingMessage.value = message
        _draftText.value = message.text
    }

    fun cancelEditing() {
        _editingMessage.value = null
        _draftText.value = ""
    }

    fun startReplying(message: ChatMessage, resolvedSenderName: String) {
        if (message.deleted || message.messageId.isBlank()) return
        if (_editingMessage.value != null) {
            _editingMessage.value = null
            _draftText.value = ""
        }
        val senderName = if (message.senderId == currentUserId) {
            _myProfile.value?.displayName?.ifBlank { _myProfile.value?.username.orEmpty() }
                ?.takeIf { it.isNotBlank() }
                ?: message.senderName.ifBlank { resolvedSenderName }
        } else {
            resolvedSenderName.ifBlank { message.senderName.ifBlank { "Member" } }
        }
        val preview = when {
            message.text.isNotBlank() -> message.text.take(240)
            message.resolvedType() == MessageType.IMAGE -> "Photo"
            else -> "File: ${message.attachmentName.ifBlank { "Attachment" }.take(120)}"
        }
        _replyingToMessage.value = ReplyTarget(
            messageId = message.messageId,
            senderId = message.senderId,
            senderName = senderName.take(80),
            previewText = preview,
            messageType = message.resolvedType().name,
        )
    }

    fun cancelReplying() {
        _replyingToMessage.value = null
    }

    fun clearPendingAttachment() {
        _pendingAttachment.value = null
    }

    fun dismissError() {
        _errorBanner.value = null
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun clearPendingSafDownload() {
        _pendingSafDownload.value = null
    }

    fun downloadMessageAttachment(message: ChatMessage) {
        if (message.deleted) return
        val isImage = message.resolvedType() == MessageType.IMAGE
        viewModelScope.launch {
            val localFile = chatMediaArchive.findLocalMediaFile(
                userId = currentUserId,
                messageId = message.messageId,
                originalName = message.attachmentName,
                isImage = isImage,
            )
            when (
                val result = fileDownloader.downloadAttachment(
                    displayName = message.attachmentName,
                    mimeType = message.attachmentMimeType,
                    isImage = isImage,
                    localFile = localFile,
                    remoteUrl = message.attachmentUrl,
                    thumbnailBase64 = message.attachmentThumbBase64,
                )
            ) {
                is DownloadResult.Saved -> {
                    _snackbarMessage.value = "Saved to ${result.locationLabel}"
                }
                is DownloadResult.NeedsSafPicker -> {
                    _pendingSafDownload.value = result
                }
                is DownloadResult.Error -> {
                    _snackbarMessage.value = result.message
                }
            }
        }
    }

    fun completeSafDownload(uri: Uri) {
        val pending = _pendingSafDownload.value ?: return
        _pendingSafDownload.value = null
        viewModelScope.launch {
            when (val result = fileDownloader.writeSourceToSafUri(uri, pending.suggestedName, pending.source)) {
                is DownloadResult.Saved -> _snackbarMessage.value = "Saved ${result.displayName}"
                is DownloadResult.Error -> _snackbarMessage.value = result.message
                is DownloadResult.NeedsSafPicker -> Unit
            }
        }
    }

    fun onImagePicked(uri: Uri) {
        viewModelScope.launch {
            attachmentProcessor.prepareImage(uri)
                .onSuccess { _pendingAttachment.value = it }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to process image." }
        }
    }

    fun onFilePicked(uri: Uri) {
        viewModelScope.launch {
            attachmentProcessor.prepareFile(uri)
                .onSuccess { _pendingAttachment.value = it }
                .onFailure { _errorBanner.value = it.localizedMessage ?: "Failed to read file." }
        }
    }

    fun sendOrSaveEdit() {
        val editing = _editingMessage.value
        val text = _draftText.value.trim()
        val attachment = _pendingAttachment.value

        if (editing != null) {
            if (text.isEmpty()) return
            _isSending.value = true
            viewModelScope.launch {
                val result = if (isGroup) {
                    groupRepository.editGroupMessage(routeArgs.chatId, editing.messageId, text)
                } else {
                    chatRepository.editMessage(routeArgs.chatId, editing.messageId, text)
                }
                result
                    .onSuccess {
                        _editingMessage.value = null
                        _draftText.value = ""
                    }
                    .onFailure {
                        _errorBanner.value = it.localizedMessage ?: "Failed to edit message."
                    }
                _isSending.value = false
            }
            return
        }

        if (text.isEmpty() && attachment == null) return

        val replyTarget = _replyingToMessage.value
        // Clear composer immediately without locking the send button; users can send rapidly.
        _draftText.value = ""
        _pendingAttachment.value = null
        _replyingToMessage.value = null

        viewModelScope.launch {
            val peer = _peerProfile.value
            val group = groupEntity.value
            val displayName = if (isGroup) {
                group?.title?.ifBlank { routeArgs.peerDisplayName } ?: routeArgs.peerDisplayName
            } else {
                peer?.displayName?.ifBlank { routeArgs.peerDisplayName } ?: routeArgs.peerDisplayName
            }
            val username = if (isGroup) "group" else (peer?.username?.ifBlank { routeArgs.peerUsername } ?: routeArgs.peerUsername)
            val photoUrl = if (isGroup) "" else (peer?.photoUrl?.ifBlank { routeArgs.peerPhotoUrl } ?: routeArgs.peerPhotoUrl)

            chatRepository.enqueueOutgoingMessage(
                chatId = routeArgs.chatId,
                chatType = routeArgs.chatType,
                peerId = if (isGroup) routeArgs.chatId else routeArgs.peerId,
                peerDisplayName = displayName,
                peerUsername = username,
                peerPhotoUrl = photoUrl,
                myProfile = _myProfile.value,
                text = text,
                attachment = attachment,
                replyTo = replyTarget,
            ).onSuccess {
                // Dispatch on engine SupervisorJob scope so leaving ChatScreen never cancels the send
                if (isOnline.value) {
                    offlineSyncEngine.requestFlush()
                }
            }.onFailure { error ->
                _draftText.value = text
                _pendingAttachment.value = attachment
                _replyingToMessage.value = replyTarget
                _errorBanner.value = error.localizedMessage ?: "Failed to queue message locally."
            }
        }
    }

    fun retryMessage(messageId: String) {
        offlineSyncEngine.requestRetry(messageId)
    }

    fun deleteMessage(message: ChatMessage) {
        viewModelScope.launch {
            val result = if (isGroup) {
                groupRepository.deleteGroupMessage(routeArgs.chatId, message.messageId)
            } else {
                chatRepository.deleteMessage(routeArgs.chatId, message.messageId)
            }
            result.onFailure { error ->
                _errorBanner.value = error.localizedMessage ?: "Failed to delete message."
            }
        }
    }

    fun loadOlderMessages() {
        if (_isLoadingOlder.value || !_hasMoreOlder.value) return
        _isLoadingOlder.value = true
        viewModelScope.launch {
            val oldestMillis = chatRepository.getOldestLocalMessageTimestampMillis(routeArgs.chatId)
            if (oldestMillis == null) {
                _hasMoreOlder.value = false
                _isLoadingOlder.value = false
                return@launch
            }
            val result = if (isGroup) {
                groupRepository.loadOlderGroupMessages(
                    groupId = routeArgs.chatId,
                    currentUserId = currentUserId,
                    beforeMillis = oldestMillis,
                    pageSize = OLDER_PAGE_SIZE.toLong(),
                )
            } else {
                chatRepository.loadOlderDirectMessages(
                    chatId = routeArgs.chatId,
                    currentUserId = currentUserId,
                    beforeMillis = oldestMillis,
                    pageSize = OLDER_PAGE_SIZE.toLong(),
                )
            }
            result.onSuccess { fetchedCount ->
                if (fetchedCount == 0) {
                    _hasMoreOlder.value = false
                } else {
                    _displayLimit.value += fetchedCount
                }
            }.onFailure {
                _errorBanner.value = "Offline — unable to fetch older history from cloud."
            }
            _isLoadingOlder.value = false
        }
    }

    private fun markIncomingSeen(messages: List<ChatMessage>) {
        if (isGroup) return
        viewModelScope.launch {
            chatRepository.markMessagesDeliveredAndRead(
                chatId = routeArgs.chatId,
                peerId = routeArgs.peerId,
                messages = messages,
                sendReadReceipts = sendReadReceipts,
            )
        }
    }

    companion object {
        private const val INITIAL_PAGE_SIZE = 50
        private const val OLDER_PAGE_SIZE = 35
    }
}
