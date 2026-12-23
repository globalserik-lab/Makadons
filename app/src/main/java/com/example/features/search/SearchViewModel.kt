package com.example.features.search

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.repository.UserRepository
import com.example.domain.model.PublicProfile
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class SearchViewModel(
    private val userRepository: UserRepository,
    private val currentUserId: String,
) : ViewModel() {

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()

    private val _results = MutableStateFlow<List<PublicProfile>>(emptyList())
    val results: StateFlow<List<PublicProfile>> = _results.asStateFlow()

    private val _isSearching = MutableStateFlow(false)
    val isSearching: StateFlow<Boolean> = _isSearching.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private val _feedback = MutableStateFlow<String?>(null)
    val feedback: StateFlow<String?> = _feedback.asStateFlow()

    private var searchJob: Job? = null

    init {
        executeSearch("")
    }

    fun onQueryChanged(value: String) {
        _query.value = value
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            delay(250)
            executeSearch(value)
        }
    }

    fun addContact(profile: PublicProfile) {
        viewModelScope.launch {
            userRepository.addContact(profile)
                .onSuccess { _feedback.value = "Saved ${profile.displayName} to contacts." }
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to save contact." }
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }

    private fun executeSearch(rawQuery: String) {
        _isSearching.value = true
        _error.value = null
        viewModelScope.launch {
            userRepository.searchProfiles(rawQuery, excludeUserId = currentUserId)
                .onSuccess { _results.value = it }
                .onFailure { _error.value = it.localizedMessage ?: "Search failed." }
            _isSearching.value = false
        }
    }
}
