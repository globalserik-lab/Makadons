package com.example.features.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.common.extractFirestoreRootError
import com.example.data.repository.UserRepository
import com.example.domain.model.PublicProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch

class ProfileViewModel(
    private val userRepository: UserRepository,
    val currentUserId: String,
) : ViewModel() {

    private val _profile = MutableStateFlow<PublicProfile?>(null)
    val profile: StateFlow<PublicProfile?> = _profile.asStateFlow()

    private val _displayName = MutableStateFlow("")
    val displayName: StateFlow<String> = _displayName.asStateFlow()

    private val _username = MutableStateFlow("")
    val username: StateFlow<String> = _username.asStateFlow()

    private val _bio = MutableStateFlow("")
    val bio: StateFlow<String> = _bio.asStateFlow()

    private val _discoverable = MutableStateFlow(true)
    val discoverable: StateFlow<Boolean> = _discoverable.asStateFlow()

    private val _isSaving = MutableStateFlow(false)
    val isSaving: StateFlow<Boolean> = _isSaving.asStateFlow()

    private val _feedback = MutableStateFlow<String?>(null)
    val feedback: StateFlow<String?> = _feedback.asStateFlow()

    private var formSeeded = false

    init {
        viewModelScope.launch {
            userRepository.observePublicProfile(currentUserId)
                .catch { error ->
                    if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
                }
                .collect { loaded ->
                    _profile.value = loaded
                    if (loaded != null && !formSeeded) {
                        formSeeded = true
                        _displayName.value = loaded.displayName
                        _username.value = loaded.username
                        _bio.value = loaded.bio
                        _discoverable.value = loaded.discoverable
                    }
                }
        }
    }

    fun onDisplayNameChanged(value: String) {
        if (value.length <= 80) _displayName.value = value
    }

    fun onUsernameChanged(value: String) {
        if (value.length <= 40) _username.value = value
    }

    fun onBioChanged(value: String) {
        if (value.length <= 240) _bio.value = value
    }

    fun onDiscoverableChanged(value: Boolean) {
        _discoverable.value = value
    }

    fun saveProfile() {
        _isSaving.value = true
        viewModelScope.launch {
            userRepository.updatePublicProfile(
                displayName = _displayName.value,
                username = _username.value,
                bio = _bio.value,
                discoverable = _discoverable.value,
            ).onSuccess {
                _username.value = UserRepository.sanitizeUsername(_username.value)
                _feedback.value = "Profile saved."
            }.onFailure {
                _feedback.value = it.localizedMessage ?: "Failed to save profile."
            }
            _isSaving.value = false
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }
}
