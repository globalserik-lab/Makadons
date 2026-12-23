package com.example.features.chats

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.GroupAdd
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.NotificationsOff
import androidx.compose.material.icons.outlined.PersonAddAlt
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.common.TimeFormatters
import com.example.core.ui.components.EmptyStateView
import com.example.core.ui.components.MakadonAvatar
import com.example.core.ui.components.MessageStatusIcon
import com.example.domain.model.ChatFilter
import com.example.domain.model.ChatRouteArgs
import com.example.domain.model.ChatType
import com.example.domain.model.MessageStatus
import com.example.domain.model.MessageType
import com.example.domain.model.UiState
import com.example.ui.theme.MakadonThemeExtras

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatsScreen(
    viewModel: ChatsViewModel,
    currentUserId: String,
    onOpenChat: (ChatRouteArgs) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenContacts: () -> Unit,
    onCreateGroup: () -> Unit,
) {
    val state by viewModel.conversationsState.collectAsStateWithLifecycle()
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val pendingOutboxCount by viewModel.pendingOutboxCount.collectAsStateWithLifecycle()
    val filterQuery by viewModel.filterQuery.collectAsStateWithLifecycle()
    val chatFilter by viewModel.chatFilter.collectAsStateWithLifecycle()
    val actionMessage by viewModel.actionMessage.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var showCreateSheet by remember { mutableStateOf(false) }

    LaunchedEffect(actionMessage) {
        actionMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearActionMessage()
        }
    }

    if (showCreateSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showCreateSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
            ) {
                Text(
                    text = "Start a conversation",
                    style = MaterialTheme.typography.titleLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Spacer(Modifier.height(14.dp))
                CreateOptionRow(
                    icon = Icons.Outlined.PersonAddAlt,
                    title = stringResource(R.string.action_new_direct),
                    subtitle = "Choose a contact or search people by @username",
                    testTag = "create_new_direct_option",
                    onClick = {
                        showCreateSheet = false
                        onOpenContacts()
                    },
                )
                Spacer(Modifier.height(10.dp))
                CreateOptionRow(
                    icon = Icons.Outlined.GroupAdd,
                    title = stringResource(R.string.action_new_group),
                    subtitle = "Create a group chat with admins and member controls",
                    testTag = "create_new_group_option",
                    onClick = {
                        showCreateSheet = false
                        onCreateGroup()
                    },
                )
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "Makadon",
                            style = MaterialTheme.typography.headlineMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Spacer(Modifier.width(8.dp))
                        if (!isOnline) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MakadonThemeExtras.colors.warningBanner.copy(alpha = 0.16f),
                            ) {
                                Text(
                                    text = "Offline",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MakadonThemeExtras.colors.warningBanner,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        } else if (pendingOutboxCount > 0) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.clickable { viewModel.flushOutboxNow() },
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Schedule,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(12.dp),
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        text = "$pendingOutboxCount queued",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                },
                actions = {
                    IconButton(
                        onClick = onOpenSearch,
                        modifier = Modifier.testTag("chats_search_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = stringResource(R.string.cd_search),
                            tint = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showCreateSheet = true },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier.testTag("new_chat_fab"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Edit,
                    contentDescription = stringResource(R.string.cd_new_chat),
                )
            }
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
                    .widthIn(max = 680.dp),
            ) {
                AnimatedVisibility(
                    visible = !isOnline,
                    enter = expandVertically(),
                    exit = shrinkVertically(),
                ) {
                    Surface(
                        color = MakadonThemeExtras.colors.warningBanner.copy(alpha = 0.16f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WifiOff,
                                contentDescription = null,
                                tint = MakadonThemeExtras.colors.warningBanner,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(
                                text = stringResource(R.string.offline_banner),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                }

                // Inline filter bar
                OutlinedTextField(
                    value = filterQuery,
                    onValueChange = viewModel::onFilterQueryChanged,
                    placeholder = { Text("Filter conversations…") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                        )
                    },
                    trailingIcon = {
                        if (filterQuery.isNotEmpty()) {
                            IconButton(onClick = { viewModel.onFilterQueryChanged("") }) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = "Clear filter",
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    },
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedContainerColor = MaterialTheme.colorScheme.surface,
                        focusedContainerColor = MaterialTheme.colorScheme.surface,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 6.dp)
                        .testTag("chats_filter_input"),
                )

                // Chat type filter chips (All / Direct / Groups — NO Channels)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    listOf(
                        ChatFilter.ALL to R.string.filter_all,
                        ChatFilter.DIRECT to R.string.filter_direct,
                        ChatFilter.GROUPS to R.string.filter_groups,
                    ).forEach { (filter, labelRes) ->
                        FilterChip(
                            selected = chatFilter == filter,
                            onClick = { viewModel.onChatFilterSelected(filter) },
                            label = {
                                Text(
                                    text = stringResource(labelRes),
                                    style = MaterialTheme.typography.labelLarge,
                                )
                            },
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
                                selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                            ),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.testTag("filter_chip_${filter.name.lowercase()}"),
                        )
                    }
                }

                when (val uiState = state) {
                    is UiState.Loading -> {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center,
                        ) {
                            CircularProgressIndicator()
                        }
                    }

                    is UiState.Error -> {
                        EmptyStateView(
                            title = "Unable to load chats",
                            description = uiState.message,
                            icon = Icons.Outlined.WifiOff,
                            actionLabel = "Search People",
                            onAction = onOpenSearch,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    is UiState.Success -> {
                        if (uiState.data.isEmpty()) {
                            val isGroupTab = chatFilter == ChatFilter.GROUPS
                            EmptyStateView(
                                title = when {
                                    filterQuery.isNotBlank() -> "No matching chats"
                                    isGroupTab -> "No groups yet"
                                    else -> stringResource(R.string.empty_chats_title)
                                },
                                description = when {
                                    filterQuery.isNotBlank() -> "Try a different keyword or search the directory by @username."
                                    isGroupTab -> "Create a group to chat with several contacts and manage admins."
                                    else -> stringResource(R.string.empty_chats_desc)
                                },
                                imageRes = if (filterQuery.isBlank() && !isGroupTab) R.drawable.img_empty_chats else null,
                                imageContentDescription = stringResource(R.string.cd_empty_chats),
                                icon = when {
                                    isGroupTab -> Icons.Outlined.GroupAdd
                                    filterQuery.isNotBlank() -> Icons.Outlined.Search
                                    else -> null
                                },
                                actionLabel = if (isGroupTab) stringResource(R.string.action_new_group)
                                else stringResource(R.string.empty_chats_action),
                                actionTestTag = if (isGroupTab) "empty_groups_create_button" else "empty_chats_find_people",
                                onAction = if (isGroupTab) onCreateGroup else onOpenSearch,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            LazyColumn(
                                contentPadding = PaddingValues(bottom = 96.dp),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("chats_list"),
                            ) {
                                items(
                                    items = uiState.data,
                                    key = { it.conversation.chatId },
                                ) { row ->
                                    ConversationItemRow(
                                        row = row,
                                        currentUserId = currentUserId,
                                        onClick = {
                                            val c = row.conversation
                                            onOpenChat(
                                                ChatRouteArgs(
                                                    chatId = c.chatId,
                                                    chatType = c.resolvedChatType(),
                                                    peerId = c.peerId,
                                                    peerDisplayName = c.peerDisplayName,
                                                    peerUsername = c.peerUsername,
                                                    peerPhotoUrl = c.peerPhotoUrl,
                                                    avatarThumbBase64 = c.avatarThumbBase64,
                                                    memberCount = c.memberCount.toInt().coerceAtLeast(1),
                                                )
                                            )
                                        },
                                        onTogglePin = { viewModel.togglePin(row.conversation) },
                                        onToggleMute = { viewModel.toggleMute(row.conversation) },
                                        onRemove = { viewModel.removeFromList(row.conversation) },
                                    )
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                                        modifier = Modifier.padding(start = 82.dp, end = 16.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CreateOptionRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    testTag: String,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.48f),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
            .testTag(testTag),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp),
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConversationItemRow(
    row: ConversationRowUi,
    currentUserId: String,
    onClick: () -> Unit,
    onTogglePin: () -> Unit,
    onToggleMute: () -> Unit,
    onRemove: () -> Unit,
) {
    val conv = row.conversation
    val isGroup = conv.resolvedChatType() == ChatType.GROUP
    var showMenu by remember { mutableStateOf(false) }
    val isLastMine = conv.lastMessageSenderId == currentUserId
    val resolvedStatus = conv.resolvedStatus()

    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(
                    onClick = onClick,
                    onLongClick = { showMenu = true },
                )
                .background(
                    if (conv.pinned) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)
                    else MaterialTheme.colorScheme.surface
                )
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("chat_row_${conv.chatId}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MakadonAvatar(
                name = conv.peerDisplayName.ifBlank { conv.peerUsername },
                photoUrl = conv.peerPhotoUrl,
                avatarThumbBase64 = conv.avatarThumbBase64,
                isGroup = isGroup,
                size = 54.dp,
                online = if (isGroup) null else row.peerOnline,
            )

            Spacer(Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = conv.peerDisplayName.ifBlank { conv.peerUsername },
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (conv.muted) {
                        Spacer(Modifier.width(5.dp))
                        Icon(
                            imageVector = Icons.Outlined.NotificationsOff,
                            contentDescription = "Muted",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    if (isLastMine) {
                        MessageStatusIcon(
                            status = resolvedStatus,
                            size = 15.dp,
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    Text(
                        text = TimeFormatters.formatConversationTime(conv.lastMessageAt ?: conv.updatedAt),
                        style = MaterialTheme.typography.labelSmall,
                        color = if (conv.unreadCount > 0 && !conv.muted) {
                            MaterialTheme.colorScheme.primary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }

                Spacer(Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    when (conv.resolvedMessageType()) {
                        MessageType.IMAGE -> Icon(
                            imageVector = Icons.Outlined.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )

                        MessageType.FILE -> Icon(
                            imageVector = Icons.Outlined.AttachFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(15.dp),
                        )

                        MessageType.TEXT -> Unit
                    }

                    val previewText = buildAnnotatedString {
                        if (isLastMine && resolvedStatus == MessageStatus.PENDING) {
                            withStyle(SpanStyle(color = MakadonThemeExtras.colors.warningBanner, fontWeight = FontWeight.Medium)) {
                                append("Queued: ")
                            }
                        } else if (isGroup && conv.lastMessageSenderId.isNotBlank()) {
                            val senderPrefix = if (isLastMine) "You"
                            else conv.lastMessageSenderName.ifBlank { "Member" }
                            withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium)) {
                                append("$senderPrefix: ")
                            }
                        }
                        append(conv.lastMessageText.ifBlank { "No messages yet" })
                    }

                    Text(
                        text = previewText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )

                    if (conv.pinned && conv.unreadCount == 0L) {
                        Icon(
                            imageVector = Icons.Outlined.PushPin,
                            contentDescription = "Pinned",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(15.dp),
                        )
                    }

                    if (conv.unreadCount > 0L) {
                        Box(
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(
                                    if (conv.muted) MaterialTheme.colorScheme.outline
                                    else MakadonThemeExtras.colors.unreadBadge
                                )
                                .padding(horizontal = 7.dp, vertical = 2.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = if (conv.unreadCount > 99) "99+" else conv.unreadCount.toString(),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        }
                    }
                }
            }
        }

        DropdownMenu(
            expanded = showMenu,
            onDismissRequest = { showMenu = false },
        ) {
            DropdownMenuItem(
                text = { Text(if (conv.pinned) "Unpin chat" else "Pin chat") },
                leadingIcon = { Icon(Icons.Outlined.PushPin, contentDescription = null) },
                onClick = {
                    showMenu = false
                    onTogglePin()
                },
            )
            DropdownMenuItem(
                text = { Text(if (conv.muted) "Unmute notifications" else "Mute notifications") },
                leadingIcon = {
                    Icon(
                        if (conv.muted) Icons.Outlined.NotificationsActive else Icons.Outlined.NotificationsOff,
                        contentDescription = null,
                    )
                },
                onClick = {
                    showMenu = false
                    onToggleMute()
                },
            )
            DropdownMenuItem(
                text = { Text("Hide from list") },
                leadingIcon = { Icon(Icons.Outlined.DeleteOutline, contentDescription = null) },
                onClick = {
                    showMenu = false
                    onRemove()
                },
            )
        }
    }
}
