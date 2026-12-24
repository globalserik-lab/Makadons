package com.example.features.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.core.common.extractFirestoreRootError
import com.example.core.datastore.RelayConfig
import com.example.core.datastore.RelayPreferences
import com.example.core.datastore.ThemePreferences
import com.example.data.local.RelayConnectionState
import com.example.data.relay.RelayClient
import com.example.data.repository.UserRepository
import com.example.domain.model.PrivateUser
import com.example.ui.theme.ThemeMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class SettingsViewModel(
    private val userRepository: UserRepository,
    private val themePreferences: ThemePreferences,
    private val relayPreferences: RelayPreferences,
    private val relayClient: RelayClient,
    val relayState: StateFlow<RelayConnectionState>,
    val relayAutoStatus: StateFlow<String?> = MutableStateFlow(null),
    private val onVerifyRelay: (suspend (String?) -> Boolean)? = null,
    currentUserId: String,
) : ViewModel() {

    val themeMode: StateFlow<ThemeMode> = themePreferences.themeMode
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), ThemeMode.SYSTEM)

    val compactBubbles: StateFlow<Boolean> = themePreferences.compactBubbles
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), false)

    val relayConfig: StateFlow<RelayConfig> = relayPreferences.configFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000L), RelayConfig())

    private val _relayTesting = MutableStateFlow(false)
    val relayTesting: StateFlow<Boolean> = _relayTesting.asStateFlow()

    private val _relayTestStatus = MutableStateFlow<String?>(null)
    val relayTestStatus: StateFlow<String?> = _relayTestStatus.asStateFlow()

    private val _privateUser = MutableStateFlow<PrivateUser?>(null)
    val privateUser: StateFlow<PrivateUser?> = _privateUser.asStateFlow()

    private val _feedback = MutableStateFlow<String?>(null)
    val feedback: StateFlow<String?> = _feedback.asStateFlow()

    init {
        viewModelScope.launch {
            userRepository.observePrivateUser(currentUserId)
                .catch { error ->
                    if (extractFirestoreRootError(error) == null && error is CancellationException) throw error
                }
                .collect { _privateUser.value = it }
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { themePreferences.setThemeMode(mode) }
    }

    fun setCompactBubbles(compact: Boolean) {
        viewModelScope.launch { themePreferences.setCompactBubbles(compact) }
    }

    fun setRelayEnabled(enabled: Boolean) {
        viewModelScope.launch {
            val current = relayPreferences.currentConfig()
            if (enabled && !RelayConfig.isValidHttpsBaseUrl(current.baseUrl)) {
                _relayTestStatus.value = "Save a valid https:// relay URL before enabling."
                _feedback.value = "Enter a valid https:// relay URL first."
                return@launch
            }
            relayPreferences.setEnabled(enabled)
            _relayTestStatus.value = if (enabled) {
                "Relay enabled (HTTPS long-polling with Firestore fallback)."
            } else {
                "Relay disabled — messages use direct Firestore sync."
            }
            if (enabled) {
                onVerifyRelay?.invoke(current.baseUrl)
            }
        }
    }

    fun saveAndTestRelay(rawUrl: String) {
        if (_relayTesting.value) return
        viewModelScope.launch {
            val cleaned = RelayConfig.normalizeBaseUrl(rawUrl)
            val saveResult = relayPreferences.saveBaseUrl(cleaned)
            saveResult.onFailure { error ->
                _relayTestStatus.value = error.localizedMessage ?: "Invalid relay URL."
                return@launch
            }
            if (cleaned.isEmpty()) {
                _relayTestStatus.value = "Relay URL cleared. Direct Firestore mode active."
                return@launch
            }

            _relayTesting.value = true
            _relayTestStatus.value = "Checking $cleaned/health…"
            relayClient.checkHealth(cleaned)
                .onSuccess { health ->
                    val wsNote = if (health.websocketSupported) "WebSocket" else "HTTPS long-poll"
                    val fsNote = if (health.firestoreConfigured) "Firestore OK" else "Firestore NOT configured"
                    _relayTestStatus.value = if (health.ok) {
                        "Online • v${health.version} • $wsNote • $fsNote"
                    } else {
                        "Reachable, but relay reported unhealthy status."
                    }
                    if (health.ok && health.firestoreConfigured) {
                        onVerifyRelay?.invoke(cleaned)
                    }
                }
                .onFailure { error ->
                    _relayTestStatus.value = "Health check failed: ${error.localizedMessage ?: "Unreachable"}"
                }
            _relayTesting.value = false
        }
    }

    fun resetRelayToDefault() {
        if (_relayTesting.value) return
        viewModelScope.launch {
            _relayTesting.value = true
            relayPreferences.resetToDefault()
            _relayTestStatus.value = "Restored default URL. Verifying ${RelayConfig.DEFAULT_BASE_URL}/health…"
            val ok = onVerifyRelay?.invoke(RelayConfig.DEFAULT_BASE_URL) ?: false
            if (ok) {
                _relayTestStatus.value = "Default relay verified and enabled automatically."
            } else if (onVerifyRelay == null) {
                relayClient.checkHealth(RelayConfig.DEFAULT_BASE_URL)
                    .onSuccess { health ->
                        if (health.ok && health.firestoreConfigured) {
                            relayPreferences.enableAutomaticallyIfAllowed()
                            _relayTestStatus.value = "Default relay online • v${health.version} • HTTPS long-poll"
                        } else {
                            _relayTestStatus.value = "Default relay saved, but server reported unavailable."
                        }
                    }
                    .onFailure { error ->
                        _relayTestStatus.value = "Default URL saved; server unreachable (${error.localizedMessage ?: "Offline"})."
                    }
            } else {
                _relayTestStatus.value = relayAutoStatus.value
                    ?: "Default URL saved; relay unavailable — Firestore fallback active."
            }
            _relayTesting.value = false
        }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        val current = _privateUser.value ?: PrivateUser()
        updateCloudPrefs(enabled, current.readReceiptsEnabled, current.showOnlineStatus)
    }

    fun setReadReceiptsEnabled(enabled: Boolean) {
        val current = _privateUser.value ?: PrivateUser()
        updateCloudPrefs(current.notificationsEnabled, enabled, current.showOnlineStatus)
    }

    fun setShowOnlineStatus(enabled: Boolean) {
        val current = _privateUser.value ?: PrivateUser()
        updateCloudPrefs(current.notificationsEnabled, current.readReceiptsEnabled, enabled)
        viewModelScope.launch {
            userRepository.updatePresence(enabled)
        }
    }

    fun clearFeedback() {
        _feedback.value = null
    }

    private fun updateCloudPrefs(
        notifications: Boolean,
        readReceipts: Boolean,
        showOnline: Boolean,
    ) {
        viewModelScope.launch {
            userRepository.updatePreferences(notifications, readReceipts, showOnline)
                .onFailure { _feedback.value = it.localizedMessage ?: "Failed to save preference." }
        }
    }
}
