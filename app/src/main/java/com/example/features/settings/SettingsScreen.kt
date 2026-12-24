package com.example.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Logout
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudSync
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import androidx.compose.material3.TextButton
import com.example.core.datastore.RelayConfig
import com.example.data.local.RelayConnectionState
import com.example.ui.theme.MakadonThemeExtras
import com.example.ui.theme.ThemeMode

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onSignOut: () -> Unit,
) {
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val compactBubbles by viewModel.compactBubbles.collectAsStateWithLifecycle()
    val privateUser by viewModel.privateUser.collectAsStateWithLifecycle()
    val relayConfig by viewModel.relayConfig.collectAsStateWithLifecycle()
    val relayState by viewModel.relayState.collectAsStateWithLifecycle()
    val relayTesting by viewModel.relayTesting.collectAsStateWithLifecycle()
    val relayTestStatus by viewModel.relayTestStatus.collectAsStateWithLifecycle()
    val relayAutoStatus by viewModel.relayAutoStatus.collectAsStateWithLifecycle()
    val feedback by viewModel.feedback.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var relayUrlDraft by remember(relayConfig.baseUrl) { mutableStateOf(relayConfig.baseUrl) }
    val statusToShow = relayTestStatus ?: relayAutoStatus

    LaunchedEffect(feedback) {
        feedback?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearFeedback()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                title = {
                    Text(
                        text = stringResource(R.string.nav_settings),
                        style = MaterialTheme.typography.headlineMedium,
                    )
                },
            )
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 580.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                // Appearance
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Appearance",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ThemeMode.entries.forEach { mode ->
                                FilterChip(
                                    selected = themeMode == mode,
                                    onClick = { viewModel.setThemeMode(mode) },
                                    label = { Text(mode.name.lowercase().replaceFirstChar { it.uppercase() }) },
                                    modifier = Modifier.testTag("theme_chip_${mode.name.lowercase()}"),
                                )
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Spacer(Modifier.height(10.dp))
                        SettingSwitchRow(
                            title = "Compact Message Bubbles",
                            subtitle = "Show more messages on screen at once",
                            checked = compactBubbles,
                            onCheckedChange = viewModel::setCompactBubbles,
                            testTag = "settings_compact_bubbles_switch",
                        )
                    }
                }

                // Privacy & Notifications
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Text(
                            text = "Privacy & Notifications",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.height(12.dp))
                        SettingSwitchRow(
                            title = "Message Notifications",
                            subtitle = "Show alerts for incoming messages when another chat is open",
                            checked = privateUser?.notificationsEnabled ?: true,
                            onCheckedChange = viewModel::setNotificationsEnabled,
                            testTag = "settings_notifications_switch",
                        )
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = 10.dp),
                        )
                        SettingSwitchRow(
                            title = "Read Receipts",
                            subtitle = "Send double-check read confirmations to recipients",
                            checked = privateUser?.readReceiptsEnabled ?: true,
                            onCheckedChange = viewModel::setReadReceiptsEnabled,
                            testTag = "settings_receipts_switch",
                        )
                        HorizontalDivider(
                            color = MaterialTheme.colorScheme.outlineVariant,
                            modifier = Modifier.padding(vertical = 10.dp),
                        )
                        SettingSwitchRow(
                            title = "Share Online Status",
                            subtitle = "Display when you are actively connected",
                            checked = privateUser?.showOnlineStatus ?: true,
                            onCheckedChange = viewModel::setShowOnlineStatus,
                            testTag = "settings_online_switch",
                        )
                    }
                }

                // Message Relay (PythonAnywhere HTTPS)
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CloudSync,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Message Relay (PythonAnywhere)",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                            val (badgeLabel, badgeContainer, badgeContent) = when (relayState) {
                                RelayConnectionState.CONNECTED -> Triple(
                                    "Connected",
                                    MakadonThemeExtras.colors.onlineIndicator.copy(alpha = 0.16f),
                                    MakadonThemeExtras.colors.onlineIndicator,
                                )
                                RelayConnectionState.CONNECTING -> Triple(
                                    "Connecting",
                                    MaterialTheme.colorScheme.primaryContainer,
                                    MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                RelayConnectionState.FALLBACK_FIRESTORE -> Triple(
                                    "Fallback",
                                    MaterialTheme.colorScheme.tertiaryContainer,
                                    MaterialTheme.colorScheme.onTertiaryContainer,
                                )
                                RelayConnectionState.DISABLED -> Triple(
                                    "Disabled",
                                    MaterialTheme.colorScheme.surfaceVariant,
                                    MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = badgeContainer,
                            ) {
                                Text(
                                    text = badgeLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = badgeContent,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }

                        SettingSwitchRow(
                            title = "Use HTTPS Relay for Messaging",
                            subtitle = "Routes outgoing messages through your PythonAnywhere relay first, with safe Firestore fallback if unreachable.",
                            checked = relayConfig.enabled,
                            onCheckedChange = viewModel::setRelayEnabled,
                            testTag = "relay_enable_switch",
                        )

                        OutlinedTextField(
                            value = relayUrlDraft,
                            onValueChange = { relayUrlDraft = it },
                            label = { Text("Relay Base URL (HTTPS)") },
                            placeholder = { Text(RelayConfig.DEFAULT_BASE_URL) },
                            supportingText = {
                                Text(
                                    if (relayConfig.isUsingDefaultUrl) {
                                        "Built-in default server pre-configured automatically."
                                    } else {
                                        "Custom URL active for testing."
                                    }
                                )
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("relay_url_input"),
                        )

                        Button(
                            onClick = { viewModel.saveAndTestRelay(relayUrlDraft) },
                            enabled = !relayTesting,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("relay_test_button"),
                        ) {
                            if (relayTesting) {
                                CircularProgressIndicator(
                                    color = MaterialTheme.colorScheme.onPrimary,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text("Testing Relay…")
                            } else {
                                Text("Save & Test Health")
                            }
                        }

                        if (!relayConfig.isUsingDefaultUrl || relayConfig.userOverrideEnabled) {
                            TextButton(
                                onClick = {
                                    relayUrlDraft = RelayConfig.DEFAULT_BASE_URL
                                    viewModel.resetRelayToDefault()
                                },
                                enabled = !relayTesting,
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .testTag("relay_reset_default_button"),
                            ) {
                                Text("Reset to Built-in Default")
                            }
                        }

                        if (!statusToShow.isNullOrBlank()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    text = statusToShow,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                )
                            }
                        }

                        Text(
                            text = "Standard PythonAnywhere WSGI plans do not support native WebSockets, so this relay uses HTTPS long-polling with Firebase ID token verification. Auth, profiles, contacts, groups, and permanent message history always remain in Firebase.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                // Cloud Backend Status (Honest Reporting)
                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = MaterialTheme.colorScheme.surface,
                    tonalElevation = 1.dp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Cloud Services Status",
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        ServiceStatusRow(
                            label = "Room Local-First Cache & Outbox Queue",
                            active = true,
                            detail = "Active • SQLite caches chats, groups, messages & offline queue",
                        )
                        ServiceStatusRow(
                            label = "Cloud Firestore & Real-Time Sync",
                            active = true,
                            detail = "Active • Permanent history & hardened rules for direct & group chats",
                        )
                        ServiceStatusRow(
                            label = "Google Sign-In Authentication",
                            active = true,
                            detail = "Active • Credential Manager + Firebase ID Token verification",
                        )
                        ServiceStatusRow(
                            label = "PythonAnywhere HTTPS Relay",
                            active = relayState == RelayConnectionState.CONNECTED,
                            detail = when (relayState) {
                                RelayConnectionState.CONNECTED -> "Connected • HTTPS long-polling active (zero double-write)"
                                RelayConnectionState.CONNECTING -> "Connecting • Establishing HTTPS long-poll session"
                                RelayConnectionState.FALLBACK_FIRESTORE -> "Fallback • Relay unreachable; using direct Firestore sync"
                                RelayConnectionState.DISABLED -> "Disabled • Tap switch or reset to default to re-enable"
                            },
                        )
                        ServiceStatusRow(
                            label = "Firebase App Check",
                            active = false,
                            detail = "Optional hardening • Register Play Integrity provider in Firebase Console to enforce.",
                        )
                        ServiceStatusRow(
                            label = "Background FCM Push Dispatch",
                            active = false,
                            detail = "Requires Firebase Console FCM setup & trusted server trigger (Blaze billing for Cloud Functions).",
                        )
                        ServiceStatusRow(
                            label = "Full-Size Firebase Storage",
                            active = false,
                            detail = "Compact image previews sync in Firestore; enable Storage in Console for large raw files.",
                        )
                    }
                }

                // Sign Out
                OutlinedButton(
                    onClick = onSignOut,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.outlinedButtonColors(
                        contentColor = MaterialTheme.colorScheme.error,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .testTag("settings_sign_out_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.Logout,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.settings_sign_out))
                }

                Text(
                    text = "Makadon Messenger • v0.2.2",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )

                Spacer(Modifier.height(96.dp))
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(12.dp))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(testTag),
        )
    }
}

@Composable
private fun ServiceStatusRow(
    label: String,
    active: Boolean,
    detail: String,
) {
    Row(verticalAlignment = Alignment.Top) {
        Icon(
            imageVector = if (active) Icons.Outlined.CheckCircle else Icons.Outlined.Info,
            contentDescription = null,
            tint = if (active) MakadonThemeExtras.colors.onlineIndicator
            else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .padding(top = 2.dp)
                .size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(text = label, style = MaterialTheme.typography.titleSmall)
            Text(
                text = detail,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
