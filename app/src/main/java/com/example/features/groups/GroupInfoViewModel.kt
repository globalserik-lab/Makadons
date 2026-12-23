package com.example.features.groups

import android.net.Uri
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.common.extractFirestoreRootError
import com.example.data.attachment.AttachmentProcessor
import com.example.data.local.GroupEntity
import com.example.data.local.GroupMemberEntity
import com.example.data.repository.GroupRepository
import com.example.data.repository.UserRepository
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

class GroupInfoViewModel(
    private val groupRepository: GroupRepository,
    private val userRepository: UserRepository,
    private val attachmentProcessor: AttachmentProcessor,
    private val groupId: String,
    val currentUserId: String,
) : ViewModel() {

    val groupEntity: StateFlow<GroupEntity?> = groupRepository.observeGroupLocal(groupId)
        .catch { emit(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), null)

    val members: StateFlow<List<GroupMemberEntity>> = groupRepository.observeGroupMembersLocal(groupId)
        .catch { emit(emptyList()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    private val _isBusy = MutableStateFlow(false)
    val isBusy: StateFlow<Boolean> = _isBusy.asStateFlow()

    private val _feedback = MutableStateFlow<String?>(null)
    val feedback: StateFlow<String?> = _feedback.asStateFlow()

    private val discoverableFlow = userRepository.observeDiscoverableProfiles(excludeUserId = currentUserId)
        .catch { error ->
            if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
            emit(emptyList())
        }

    private val contactsFlow = userRepository.observeContacts(currentUserId)
        .catch { error ->
            if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
            emit(emptyList())
        }

    val addableCandidates: StateFlow<List<PublicProfile>> = combine(
        contactsFlow,
        discoverableFlow,
        members,
    ) { contacts, discoverable, currentMembers ->
        val existingIds = currentMembers.map { it.userId }.toSet()
        val merged = linkedMapOf<String, PublicProfile>()
        contacts.forEach { contact ->
            if (contact.peerId !in existingIds) {
                merged[contact.peerId] = PublicProfile(
                    userId = contact.peerId,
                    displayName = contact.displayName.ifBlank { contact.username },
                    displayNameLower = contact.displayName.lowercase(),
                    username = contact.username,
                    usernameLower = contact.username.lowercase(),
                    photoUrl = contact.photoUrl,
                )
            }
        }
        discoverable.forEach { profile ->
            if (profile.userId !in existingIds) {
                merged[profile.userId] = profile
            }
        }
        merged.values.toList()
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), emptyList())

    init {
        viewModelScope.launch {
            groupRepository.observeAndSyncGroup(groupId, currentUserId)
                .catch { error ->
                    val root = extractFirestoreRootError(error)
                    if (root == null && error is CancellationException) throw error
                    Log.w("GroupInfoVM", "Group sync skipped", root ?: error)
                }
                .collect {}
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }

    fun updateGroupDetails(title: String, description: String) {
        _isBusy.value = true
        viewModelScope.launch {
            groupRepository.updateGroupInfo(groupId, title, description, null)
                .onSuccess { _feedback.value = "Group details updated." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to update group." }
            _isBusy.value = false
        }
    }

    fun updateGroupAvatar(uri: Uri) {
        _isBusy.value = true
        viewModelScope.launch {
            attachmentProcessor.prepareImage(uri)
                .onSuccess { prepared ->
                    val group = groupEntity.value
                    groupRepository.updateGroupInfo(
                        groupId = groupId,
                        title = group?.title.orEmpty().ifBlank { "Group" },
                        description = group?.description.orEmpty(),
                        avatarThumbBase64 = prepared.thumbnailBase64,
                    ).onSuccess {
                        _feedback.value = "Group avatar updated."
                    }.onFailure {
                        _feedback.value = it.localizedMessage ?: "Failed to save avatar."
                    }
                }
                .onFailure {
                    _feedback.value = it.localizedMessage ?: "Failed to process image."
                }
            _isBusy.value = false
        }
    }

    fun addMembers(selectedProfiles: List<PublicProfile>) {
        if (selectedProfiles.isEmpty()) return
        _isBusy.value = true
        viewModelScope.launch {
            groupRepository.addMembers(groupId, selectedProfiles)
                .onSuccess { _feedback.value = "Added ${selectedProfiles.size} member(s)." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to add members." }
            _isBusy.value = false
        }
    }

    fun removeMember(targetUserId: String) {
        _isBusy.value = true
        viewModelScope.launch {
            groupRepository.removeMember(groupId, targetUserId)
                .onSuccess { _feedback.value = "Member removed." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to remove member." }
            _isBusy.value = false
        }
    }

    fun promoteToAdmin(targetUserId: String) {
        _isBusy.value = true
        viewModelScope.launch {
            groupRepository.toggleAdminRole(groupId, targetUserId, makeAdmin = true, transferOnly = false)
                .onSuccess { _feedback.value = "Promoted to admin." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to update role." }
            _isBusy.value = false
        }
    }

    fun demoteFromAdmin(targetUserId: String) {
        _isBusy.value = true
        viewModelScope.launch {
            groupRepository.toggleAdminRole(groupId, targetUserId, makeAdmin = false, transferOnly = false)
                .onSuccess { _feedback.value = "Removed admin privileges." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to update role." }
            _isBusy.value = false
        }
    }

    fun transferAdminOnly(targetUserId: String) {
        _isBusy.value = true
        viewModelScope.launch {
            groupRepository.toggleAdminRole(groupId, targetUserId, makeAdmin = true, transferOnly = true)
                .onSuccess { _feedback.value = "Admin role transferred." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to transfer admin role." }
            _isBusy.value = false
        }
    }

    fun leaveGroup(onLeft: () -> Unit) {
        _isBusy.value = true
        viewModelScope.launch {
            groupRepository.leaveGroup(groupId)
                .onSuccess {
                    _isBusy.value = false
                    onLeft()
                }
                .onFailure {
                    _feedback.value = it.localizedMessage ?: "Unable to leave group."
                    _isBusy.value = false
                }
        }
    }
}
