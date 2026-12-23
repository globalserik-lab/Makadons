package com.example.features.groups

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.common.extractFirestoreRootError
import com.example.data.attachment.AttachmentProcessor
import com.example.data.repository.GroupRepository
import com.example.data.repository.UserRepository
import com.example.domain.model.ChatRouteArgs
import com.example.domain.model.ChatType
import com.example.domain.model.PublicProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class CreateGroupViewModel(
    private val groupRepository: GroupRepository,
    private val userRepository: UserRepository,
    private val attachmentProcessor: AttachmentProcessor,
    private val currentUserId: String,
) : ViewModel() {

    private val _groupName = MutableStateFlow("")
    val groupName: StateFlow<String> = _groupName.asStateFlow()

    private val _groupDescription = MutableStateFlow("")
    val groupDescription: StateFlow<String> = _groupDescription.asStateFlow()

    private val _avatarThumbBase64 = MutableStateFlow("")
    val avatarThumbBase64: StateFlow<String> = _avatarThumbBase64.asStateFlow()

    private val _searchQuery = MutableStateFlow("")
    val searchQuery: StateFlow<String> = _searchQuery.asStateFlow()

    private val _selectedMemberIds = MutableStateFlow<Set<String>>(emptySet())
    val selectedMemberIds: StateFlow<Set<String>> = _selectedMemberIds.asStateFlow()

    private val _isCreating = MutableStateFlow(false)
    val isCreating: StateFlow<Boolean> = _isCreating.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _myProfile = MutableStateFlow<PublicProfile?>(null)

    private val contactsFlow = userRepository.observeContacts(currentUserId)
        .catch { error ->
            if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
            emit(emptyList())
        }

    private val discoverableFlow = userRepository.observeDiscoverableProfiles(excludeUserId = currentUserId)
        .catch { error ->
            if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
            Log.w("CreateGroupVM", "Discoverable users fetch skipped", error)
            emit(emptyList())
        }

    private val allCandidates: StateFlow<List<PublicProfile>> = combine(
        contactsFlow,
        discoverableFlow,
    ) { contacts, discoverable ->
        val merged = linkedMapOf<String, PublicProfile>()
        // Prioritize saved contacts first
        contacts.forEach { contact ->
            merged[contact.peerId] = PublicProfile(
                userId = contact.peerId,
                displayName = contact.displayName.ifBlank { contact.username },
                displayNameLower = contact.displayName.lowercase(),
                username = contact.username,
                usernameLower = contact.username.lowercase(),
                photoUrl = contact.photoUrl,
            )
        }
        discoverable.forEach { profile ->
            merged[profile.userId] = profile
        }
        merged.values.toList()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    val filteredCandidates: StateFlow<List<PublicProfile>> = combine(
        allCandidates,
        _searchQuery,
    ) { list, query ->
        val q = query.trim().removePrefix("@").lowercase()
        if (q.isEmpty()) list
        else list.filter {
            it.displayNameLower.contains(q) || it.usernameLower.contains(q)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    init {
        viewModelScope.launch {
            userRepository.observePublicProfile(currentUserId)
                .catch { error ->
                    if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
                }
                .collect { _myProfile.value = it }
        }
    }

    fun onNameChanged(value: String) {
        if (value.length <= 80) _groupName.value = value
    }

    fun onDescriptionChanged(value: String) {
        if (value.length <= 240) _groupDescription.value = value
    }

    fun onSearchQueryChanged(value: String) {
        _searchQuery.value = value
    }

    fun onAvatarPicked(uri: Uri) {
        viewModelScope.launch {
            attachmentProcessor.prepareImage(uri)
                .onSuccess { prepared -> _avatarThumbBase64.value = prepared.thumbnailBase64 }
                .onFailure { _errorMessage.value = it.localizedMessage ?: "Failed to load image." }
        }
    }

    fun clearAvatar() {
        _avatarThumbBase64.value = ""
    }

    fun toggleMember(userId: String) {
        val current = _selectedMemberIds.value
        _selectedMemberIds.value = if (userId in current) current - userId else current + userId
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun createGroup(onCreated: (ChatRouteArgs) -> Unit) {
        val title = _groupName.value.trim()
        if (title.isEmpty()) {
            _errorMessage.value = "Please enter a group name."
            return
        }
        val selectedProfiles = allCandidates.value.filter { it.userId in _selectedMemberIds.value }
        _isCreating.value = true
        _errorMessage.value = null

        viewModelScope.launch {
            val result = groupRepository.createGroup(
                title = title,
                description = _groupDescription.value.trim(),
                avatarThumbBase64 = _avatarThumbBase64.value,
                selectedMembers = selectedProfiles,
                creatorProfile = _myProfile.value,
            )
            _isCreating.value = false
            result.onSuccess { groupId ->
                onCreated(
                    ChatRouteArgs(
                        chatId = groupId,
                        chatType = ChatType.GROUP,
                        peerId = groupId,
                        peerDisplayName = title,
                        peerUsername = "group",
                        avatarThumbBase64 = _avatarThumbBase64.value,
                        memberCount = selectedProfiles.size + 1,
                    )
                )
            }.onFailure { error ->
                _errorMessage.value = error.localizedMessage ?: "Failed to create group."
            }
        }
    }
}
