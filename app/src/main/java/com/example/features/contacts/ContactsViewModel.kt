package com.example.features.contacts

import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.common.extractFirestoreRootError
import com.example.data.repository.UserRepository
import com.example.domain.model.ContactEntry
import com.example.domain.model.PublicProfile
import com.example.domain.model.UiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ContactsUiData(
    val savedContacts: List<ContactEntry> = emptyList(),
    val directoryProfiles: List<PublicProfile> = emptyList(),
    val onlineMap: Map<String, Boolean> = emptyMap(),
)

class ContactsViewModel(
    private val userRepository: UserRepository,
    private val currentUserId: String,
) : ViewModel() {

    private val _feedback = MutableStateFlow<String?>(null)
    val feedback: StateFlow<String?> = _feedback.asStateFlow()

    val contactsState: StateFlow<UiState<ContactsUiData>> = combine(
        userRepository.observeContacts(currentUserId),
        userRepository.observeDiscoverableProfiles(excludeUserId = currentUserId),
    ) { saved, directory ->
        val onlineMap = directory.associate { it.userId to it.online }
        val savedIds = saved.map { it.peerId }.toSet()
        UiState.Success(
            ContactsUiData(
                savedContacts = saved,
                directoryProfiles = directory.filter { it.userId !in savedIds },
                onlineMap = onlineMap,
            )
        ) as UiState<ContactsUiData>
    }.catch { error ->
        val root = extractFirestoreRootError(error)
        if (root == null && error is CancellationException) throw error
        val err = root ?: error
        Log.w("ContactsVM", "Error observing contacts", err)
        emit(UiState.Error(err.message ?: "Failed to load contacts"))
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), UiState.Loading)

    fun addContact(profile: PublicProfile) {
        viewModelScope.launch {
            userRepository.addContact(profile)
                .onSuccess { _feedback.value = "Added ${profile.displayName} to contacts." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to add contact." }
        }
    }

    fun removeContact(entry: ContactEntry) {
        viewModelScope.launch {
            userRepository.removeContact(entry.peerId)
                .onSuccess { _feedback.value = "Removed ${entry.displayName}." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to remove contact." }
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }
}
