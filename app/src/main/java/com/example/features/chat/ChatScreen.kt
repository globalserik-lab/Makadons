package com.example.features.chat

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.outlined.Reply
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SmallFloatingActionButton
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.common.TimeFormatters
import com.example.core.ui.components.EmptyStateView
import com.example.core.ui.components.MakadonAvatar
import com.example.core.ui.components.MessageStatusIcon
import com.example.data.attachment.AttachmentProcessor
import com.example.domain.model.ChatMessage
import com.example.domain.model.MessageStatus
import com.example.domain.model.MessageType
import com.example.domain.model.MessageUiModel
import com.example.domain.model.ReplyTarget
import com.example.domain.model.UiState
import com.example.ui.theme.MakadonThemeExtras
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private val SenderNamePalette = listOf(
    Color(0xFF0A5960),
    Color(0xFF1F6F8B),
    Color(0xFF2D6A4F),
    Color(0xFF7C3AED),
    Color(0xFFB45309),
    Color(0xFFBE185D),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    viewModel: ChatViewModel,
    attachmentProcessor: AttachmentProcessor,
    currentUserId: String,
    compactBubbles: Boolean,
    onBack: () -> Unit,
    onOpenGroupInfo: (String) -> Unit,
) {
    BackHandler(onBack = onBack)

    val messagesState by viewModel.messagesState.collectAsStateWithLifecycle()
    val peerProfile by viewModel.peerProfile.collectAsStateWithLifecycle()
    val groupEntity by viewModel.groupEntity.collectAsStateWithLifecycle()
    val groupMembers by viewModel.groupMembers.collectAsStateWithLifecycle()
    val isOnline by viewModel.isOnline.collectAsStateWithLifecycle()
    val draftText by viewModel.draftText.collectAsStateWithLifecycle()
    val editingMessage by viewModel.editingMessage.collectAsStateWithLifecycle()
    val replyingToMessage by viewModel.replyingToMessage.collectAsStateWithLifecycle()
    val pendingAttachment by viewModel.pendingAttachment.collectAsStateWithLifecycle()
    val isSending by viewModel.isSending.collectAsStateWithLifecycle()
    val errorBanner by viewModel.errorBanner.collectAsStateWithLifecycle()
    val snackbarMessage by viewModel.snackbarMessage.collectAsStateWithLifecycle()
    val pendingSafDownload by viewModel.pendingSafDownload.collectAsStateWithLifecycle()
    val isLoadingOlder by viewModel.isLoadingOlder.collectAsStateWithLifecycle()
    val hasMoreOlder by viewModel.hasMoreOlder.collectAsStateWithLifecycle()

    val isGroup = viewModel.isGroup
    val listState = rememberLazyListState()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    var showAttachMenu by remember { mutableStateOf(false) }
    var previewImageMessage by remember { mutableStateOf<ChatMessage?>(null) }
    var highlightedMessageId by remember { mutableStateOf<String?>(null) }

    val safCreateDocLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("*/*")
    ) { uri ->
        if (uri != null) {
            viewModel.completeSafDownload(uri)
        } else {
            viewModel.clearPendingSafDownload()
        }
    }

    LaunchedEffect(snackbarMessage) {
        snackbarMessage?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearSnackbar()
        }
    }

    LaunchedEffect(pendingSafDownload) {
        val pending = pendingSafDownload
        if (pending != null) {
            safCreateDocLauncher.launch(pending.suggestedName)
        }
    }

    LaunchedEffect(highlightedMessageId) {
        if (highlightedMessageId != null) {
            delay(1400L)
            highlightedMessageId = null
        }
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) viewModel.onImagePicked(uri)
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.onFilePicked(uri)
    }

    val displayName = if (isGroup) {
        groupEntity?.title?.ifBlank { viewModel.routeArgs.peerDisplayName } ?: viewModel.routeArgs.peerDisplayName
    } else {
        peerProfile?.displayName?.ifBlank { viewModel.routeArgs.peerDisplayName } ?: viewModel.routeArgs.peerDisplayName
    }
    val photoUrl = if (isGroup) "" else (peerProfile?.photoUrl?.ifBlank { viewModel.routeArgs.peerPhotoUrl } ?: viewModel.routeArgs.peerPhotoUrl)
    val avatarThumbBase64 = if (isGroup) {
        groupEntity?.avatarThumbBase64?.ifBlank { viewModel.routeArgs.avatarThumbBase64 } ?: viewModel.routeArgs.avatarThumbBase64
    } else ""

    val memberCount = if (isGroup) {
        groupMembers.size.takeIf { it > 0 }
            ?: groupEntity?.memberIds()?.size?.takeIf { it > 0 }
            ?: viewModel.routeArgs.memberCount.coerceAtLeast(1)
    } else 2
    val adminIdSet = remember(groupEntity) { groupEntity?.adminIds()?.toSet().orEmpty() }
    val memberMap = remember(groupMembers) { groupMembers.associateBy { it.userId } }

    val statusText = when {
        isGroup && !isOnline -> "$memberCount members • Offline"
        isGroup -> "$memberCount ${if (memberCount == 1) "member" else "members"}"
        !isOnline -> "Offline • cached history"
        peerProfile != null -> TimeFormatters.formatLastSeen(peerProfile!!.online, peerProfile!!.lastSeen)
        else -> "@${viewModel.routeArgs.peerUsername}"
    }

    val messages = (messagesState as? UiState.Success)?.data.orEmpty()

    val showScrollToBottom by remember {
        derivedStateOf {
            val total = listState.layoutInfo.totalItemsCount
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            total > 6 && lastVisible < total - 3
        }
    }

    val lastMessageId = messages.lastOrNull()?.message?.messageId
    LaunchedEffect(lastMessageId) {
        if (messages.isNotEmpty()) {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (lastVisible == 0 || lastVisible >= messages.size - 4) {
                listState.scrollToItem(messages.lastIndex)
            }
        }
    }

    val activePreviewMsg = previewImageMessage
    if (activePreviewMsg != null) {
        val base64 = activePreviewMsg.attachmentThumbBase64
        val cached = remember(base64) { attachmentProcessor.getCachedThumbnail(base64) }
        val bitmap by produceState(initialValue = cached, key1 = base64) {
            value = attachmentProcessor.decodeThumbnailCached(base64)
        }
        Dialog(onDismissRequest = { previewImageMessage = null }) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.Black,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Box {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap!!.asImageBitmap(),
                            contentDescription = "Photo preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp),
                        )
                    }
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        IconButton(
                            onClick = { viewModel.downloadMessageAttachment(activePreviewMsg) },
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.55f))
                                .testTag("preview_download_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Download,
                                contentDescription = stringResource(R.string.cd_download_image),
                                tint = Color.White,
                            )
                        }
                        IconButton(
                            onClick = { previewImageMessage = null },
                            modifier = Modifier
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.55f)),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Close preview",
                                tint = Color.White,
                            )
                        }
                    }
                }
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MakadonThemeExtras.colors.chatBackdrop,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("chat_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                        )
                    }
                },
                title = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = isGroup) { onOpenGroupInfo(viewModel.routeArgs.chatId) }
                            .padding(vertical = 4.dp)
                            .testTag("chat_header_info_trigger"),
                    ) {
                        MakadonAvatar(
                            name = displayName,
                            photoUrl = photoUrl,
                            avatarThumbBase64 = avatarThumbBase64,
                            isGroup = isGroup,
                            size = 40.dp,
                            online = if (isGroup) null else peerProfile?.online,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = displayName,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = statusText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (!isGroup && peerProfile?.online == true && isOnline) {
                                    MakadonThemeExtras.colors.onlineIndicator
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 1,
                            )
                        }
                    }
                },
                actions = {
                    if (isGroup) {
                        IconButton(
                            onClick = { onOpenGroupInfo(viewModel.routeArgs.chatId) },
                            modifier = Modifier.testTag("chat_group_info_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = stringResource(R.string.cd_group_info),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
                shadowElevation = 4.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .imePadding(),
                ) {
                    AnimatedVisibility(visible = replyingToMessage != null && editingMessage == null) {
                        val reply = replyingToMessage
                        if (reply != null) {
                            ReplyComposerBar(
                                reply = reply,
                                currentUserId = currentUserId,
                                onCancel = viewModel::cancelReplying,
                            )
                        }
                    }

                    AnimatedVisibility(visible = editingMessage != null) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f))
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Edit,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Editing message",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                Text(
                                    text = editingMessage?.text.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            IconButton(onClick = viewModel::cancelEditing) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = stringResource(R.string.cd_cancel_edit),
                                )
                            }
                        }
                    }

                    AnimatedVisibility(visible = pendingAttachment != null) {
                        val att = pendingAttachment
                        if (att != null) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f))
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = if (att.isImage) Icons.Outlined.Image else Icons.Outlined.InsertDriveFile,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                                Spacer(Modifier.width(10.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = att.name,
                                        style = MaterialTheme.typography.labelMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = TimeFormatters.formatFileSize(att.sizeBytes) +
                                            if (att.isImage) " • Compressed preview"
                                            else if (att.localStagedFilePath.isNotBlank()) " • Ready & archived locally"
                                            else " • File metadata",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(onClick = viewModel::clearPendingAttachment) {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = "Remove attachment",
                                    )
                                }
                            }
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.Bottom,
                    ) {
                        Surface(
                            shape = RoundedCornerShape(26.dp),
                            color = MaterialTheme.colorScheme.background,
                            tonalElevation = 1.dp,
                            modifier = Modifier.weight(1f),
                        ) {
                            Row(
                                verticalAlignment = Alignment.Bottom,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Box {
                                    IconButton(
                                        onClick = { showAttachMenu = true },
                                        enabled = editingMessage == null,
                                        modifier = Modifier.testTag("chat_attach_button"),
                                    ) {
                                        Icon(
                                            imageVector = Icons.Outlined.AttachFile,
                                            contentDescription = stringResource(R.string.cd_attach),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    DropdownMenu(
                                        expanded = showAttachMenu,
                                        onDismissRequest = { showAttachMenu = false },
                                    ) {
                                        DropdownMenuItem(
                                            text = { Text("Photo (Gallery)") },
                                            leadingIcon = { Icon(Icons.Outlined.Image, contentDescription = null) },
                                            onClick = {
                                                showAttachMenu = false
                                                imagePickerLauncher.launch(
                                                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                                )
                                            },
                                        )
                                        DropdownMenuItem(
                                            text = { Text("File Attachment") },
                                            leadingIcon = { Icon(Icons.Outlined.InsertDriveFile, contentDescription = null) },
                                            onClick = {
                                                showAttachMenu = false
                                                filePickerLauncher.launch(arrayOf("*/*"))
                                            },
                                        )
                                    }
                                }

                                OutlinedTextField(
                                    value = draftText,
                                    onValueChange = viewModel::onDraftChanged,
                                    placeholder = { Text(stringResource(R.string.message_hint)) },
                                    maxLines = 5,
                                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        unfocusedContainerColor = Color.Transparent,
                                        focusedContainerColor = Color.Transparent,
                                        unfocusedBorderColor = Color.Transparent,
                                        focusedBorderColor = Color.Transparent,
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("chat_message_input"),
                                )
                            }
                        }

                        Spacer(Modifier.width(8.dp))

                        val canSend = draftText.trim().isNotEmpty() || pendingAttachment != null
                        Surface(
                            shape = CircleShape,
                            color = if (canSend) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.surfaceVariant,
                            shadowElevation = if (canSend) 2.dp else 0.dp,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .clickable(enabled = canSend && !isSending) { viewModel.sendOrSaveEdit() }
                                .testTag("chat_send_button"),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                if (isSending) {
                                    CircularProgressIndicator(
                                        strokeWidth = 2.dp,
                                        color = MaterialTheme.colorScheme.onPrimary,
                                        modifier = Modifier.size(20.dp),
                                    )
                                } else {
                                    Icon(
                                        imageVector = if (editingMessage != null) Icons.Outlined.Check
                                        else Icons.AutoMirrored.Filled.Send,
                                        contentDescription = stringResource(R.string.cd_send_message),
                                        tint = if (canSend) MaterialTheme.colorScheme.onPrimary
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(modifier = Modifier.fillMaxSize()) {
                AnimatedVisibility(
                    visible = !isOnline || errorBanner != null,
                    enter = expandVertically(),
                    exit = shrinkVertically(),
                ) {
                    Surface(
                        color = if (errorBanner != null) {
                            MaterialTheme.colorScheme.errorContainer
                        } else {
                            MakadonThemeExtras.colors.warningBanner.copy(alpha = 0.18f)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WifiOff,
                                contentDescription = null,
                                tint = if (errorBanner != null) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MakadonThemeExtras.colors.warningBanner
                                },
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = errorBanner ?: stringResource(R.string.offline_banner),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (errorBanner != null) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurface
                                },
                                modifier = Modifier.weight(1f),
                            )
                            if (errorBanner != null) {
                                IconButton(onClick = viewModel::dismissError) {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = "Dismiss error",
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                when (val uiState = messagesState) {
                    is UiState.Loading -> {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator()
                        }
                    }

                    is UiState.Error -> {
                        EmptyStateView(
                            title = "Unable to load messages",
                            description = uiState.message,
                            icon = Icons.Outlined.WifiOff,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }

                    is UiState.Success -> {
                        val itemsList = uiState.data
                        if (itemsList.isEmpty()) {
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.Center,
                            ) {
                                Surface(
                                    shape = RoundedCornerShape(22.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                                    tonalElevation = 1.dp,
                                    modifier = Modifier.padding(24.dp),
                                ) {
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 22.dp),
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(52.dp)
                                                .clip(CircleShape)
                                                .background(MaterialTheme.colorScheme.primaryContainer),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = if (isGroup) Icons.Outlined.Group else Icons.Outlined.Lock,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(26.dp),
                                            )
                                        }
                                        Spacer(Modifier.height(12.dp))
                                        Text(
                                            text = if (isGroup) "Group ready — say hello!"
                                            else "Start chatting with $displayName",
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            text = "Messages save locally in SQLite first and sync securely to Firestore when online.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        } else {
                            LazyColumn(
                                state = listState,
                                contentPadding = PaddingValues(
                                    start = 12.dp,
                                    end = 12.dp,
                                    top = 10.dp,
                                    bottom = 14.dp,
                                ),
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("chat_messages_list"),
                            ) {
                                if (hasMoreOlder && itemsList.size >= 35) {
                                    item(key = "load_older_header") {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 6.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            if (isLoadingOlder) {
                                                CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                                            } else {
                                                Surface(
                                                    shape = RoundedCornerShape(16.dp),
                                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                                                ) {
                                                    TextButton(
                                                        onClick = viewModel::loadOlderMessages,
                                                        modifier = Modifier.testTag("load_older_messages_button"),
                                                    ) {
                                                        Text("Load older messages")
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }

                                itemsIndexed(
                                    items = itemsList,
                                    key = { _, item -> item.message.messageId },
                                ) { index, item ->
                                    val prevItem = itemsList.getOrNull(index - 1)
                                    val nextItem = itemsList.getOrNull(index + 1)

                                    val prevDate = prevItem?.let { TimeFormatters.dateKey(it.message.createdAt) }
                                    val currentDate = TimeFormatters.dateKey(item.message.createdAt)
                                    val nextDate = nextItem?.let { TimeFormatters.dateKey(it.message.createdAt) }
                                    val showDivider = prevDate != currentDate

                                    val sameSenderPrev = !showDivider && prevItem != null && prevItem.message.senderId == item.message.senderId
                                    val sameSenderNext = nextDate == currentDate && nextItem != null && nextItem.message.senderId == item.message.senderId

                                    if (showDivider) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 10.dp),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(14.dp),
                                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                                                shadowElevation = 0.5.dp,
                                            ) {
                                                Text(
                                                    text = TimeFormatters.formatDateDivider(item.message.createdAt),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                                )
                                            }
                                        }
                                    }

                                    Spacer(
                                        Modifier.height(
                                            when {
                                                sameSenderPrev -> if (compactBubbles) 2.dp else 3.dp
                                                else -> if (compactBubbles) 6.dp else 8.dp
                                            }
                                        )
                                    )

                                    val senderId = item.message.senderId
                                    val isOutgoing = senderId == currentUserId
                                    val member = memberMap[senderId]
                                    val resolvedSenderName = member?.displayName
                                        ?: item.message.senderName.ifBlank {
                                            if (!isGroup && !isOutgoing) displayName else "Member"
                                        }
                                    val resolvedSenderPhoto = member?.photoUrl ?: item.message.senderPhotoUrl
                                    val onReplyAction = {
                                        viewModel.startReplying(item.message, resolvedSenderName)
                                    }
                                    val hasOlderHeader = hasMoreOlder && itemsList.size >= 35

                                    MessageBubbleRow(
                                        item = item,
                                        currentUserId = currentUserId,
                                        isOutgoing = isOutgoing,
                                        isGroup = isGroup,
                                        isHighlighted = highlightedMessageId == item.message.messageId,
                                        showSenderHeader = isGroup && !isOutgoing && !sameSenderPrev,
                                        showGroupAvatar = isGroup && !isOutgoing && !sameSenderNext,
                                        sameSenderPrev = sameSenderPrev,
                                        sameSenderNext = sameSenderNext,
                                        senderDisplayName = resolvedSenderName,
                                        senderPhotoUrl = resolvedSenderPhoto,
                                        senderIsAdmin = senderId in adminIdSet,
                                        compact = compactBubbles,
                                        attachmentProcessor = attachmentProcessor,
                                        onImageClick = { msg -> previewImageMessage = msg },
                                        onDownload = { viewModel.downloadMessageAttachment(item.message) },
                                        onReply = onReplyAction,
                                        onJumpToMessage = { targetId ->
                                            val targetIdx = itemsList.indexOfFirst { it.message.messageId == targetId }
                                            scope.launch {
                                                if (targetIdx >= 0) {
                                                    val lazyIdx = targetIdx + if (hasOlderHeader) 1 else 0
                                                    listState.animateScrollToItem(lazyIdx)
                                                    highlightedMessageId = targetId
                                                } else {
                                                    snackbarHostState.showSnackbar("Original message is earlier in history")
                                                }
                                            }
                                        },
                                        onCopy = { text -> clipboard.setText(AnnotatedString(text)) },
                                        onEdit = { viewModel.startEditing(item.message) },
                                        onDelete = { viewModel.deleteMessage(item.message) },
                                        onRetry = { viewModel.retryMessage(item.message.messageId) },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // Floating scroll-to-bottom button
            AnimatedVisibility(
                visible = showScrollToBottom,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 14.dp, bottom = 14.dp),
            ) {
                SmallFloatingActionButton(
                    onClick = {
                        if (messages.isNotEmpty()) {
                            scope.launch { listState.animateScrollToItem(messages.lastIndex) }
                        }
                    },
                    shape = CircleShape,
                    containerColor = MaterialTheme.colorScheme.surface,
                    contentColor = MaterialTheme.colorScheme.primary,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("scroll_to_bottom_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.KeyboardArrowDown,
                        contentDescription = stringResource(R.string.cd_scroll_bottom),
                    )
                }
            }
        }
    }
}

@Composable
private fun ReplyComposerBar(
    reply: ReplyTarget,
    currentUserId: String,
    onCancel: () -> Unit,
) {
    val youLabel = stringResource(R.string.label_reply_you)
    val targetName = if (reply.senderId == currentUserId) youLabel else reply.senderName.ifBlank { "Member" }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f))
            .height(IntrinsicSize.Min)
            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp)
            .testTag("chat_reply_bar"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(2.dp))
                .background(MaterialTheme.colorScheme.primary),
        )
        Spacer(Modifier.width(10.dp))
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.Reply,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.label_replying_to, targetName),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                when (MessageType.fromRaw(reply.messageType)) {
                    MessageType.IMAGE -> {
                        Icon(
                            imageVector = Icons.Outlined.Image,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    MessageType.FILE -> {
                        Icon(
                            imageVector = Icons.Outlined.InsertDriveFile,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(13.dp),
                        )
                        Spacer(Modifier.width(4.dp))
                    }
                    MessageType.TEXT -> Unit
                }
                Text(
                    text = reply.previewText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(
            onClick = onCancel,
            modifier = Modifier.testTag("chat_cancel_reply_button"),
        ) {
            Icon(
                imageVector = Icons.Outlined.Close,
                contentDescription = stringResource(R.string.cd_cancel_reply),
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageBubbleRow(
    item: MessageUiModel,
    currentUserId: String,
    isOutgoing: Boolean,
    isGroup: Boolean,
    isHighlighted: Boolean,
    showSenderHeader: Boolean,
    showGroupAvatar: Boolean,
    sameSenderPrev: Boolean,
    sameSenderNext: Boolean,
    senderDisplayName: String,
    senderPhotoUrl: String,
    senderIsAdmin: Boolean,
    compact: Boolean,
    attachmentProcessor: AttachmentProcessor,
    onImageClick: (ChatMessage) -> Unit,
    onDownload: () -> Unit,
    onReply: () -> Unit,
    onJumpToMessage: (String) -> Unit,
    onCopy: (String) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onRetry: () -> Unit,
) {
    val msg = item.message
    val extended = MakadonThemeExtras.colors
    var showMenu by remember { mutableStateOf(false) }
    val effectiveStatus = item.effectiveStatus
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val maxSwipePx = remember(density) { with(density) { 74.dp.toPx() } }
    val triggerSwipePx = remember(density) { with(density) { 52.dp.toPx() } }
    val swipeOffsetX = remember { Animatable(0f) }
    var hapticFired by remember { mutableStateOf(false) }

    val highlightColor by animateColorAsState(
        targetValue = if (isHighlighted) {
            MaterialTheme.colorScheme.primary.copy(alpha = 0.22f)
        } else {
            Color.Transparent
        },
        animationSpec = tween(durationMillis = 320),
        label = "reply_highlight",
    )

    val bubbleColor = if (isOutgoing) extended.outgoingBubble else extended.incomingBubble
    val textColor = if (isOutgoing) extended.outgoingText else MaterialTheme.colorScheme.onSurface

    val bigCorner = 18.dp
    val tightCorner = 6.dp
    val tailCorner = 4.dp
    val bubbleShape = if (isOutgoing) {
        RoundedCornerShape(
            topStart = bigCorner,
            topEnd = if (sameSenderPrev) tightCorner else bigCorner,
            bottomStart = bigCorner,
            bottomEnd = if (sameSenderNext) tightCorner else tailCorner,
        )
    } else {
        RoundedCornerShape(
            topStart = if (sameSenderPrev) tightCorner else bigCorner,
            topEnd = bigCorner,
            bottomStart = if (sameSenderNext) tightCorner else tailCorner,
            bottomEnd = bigCorner,
        )
    }

    val senderColor = remember(msg.senderId) {
        SenderNamePalette[abs(msg.senderId.hashCode()) % SenderNamePalette.size]
    }
    val replyAccentColor = remember(msg.replyToSenderId, isOutgoing) {
        when {
            msg.replyToSenderId == currentUserId -> null // resolved from theme below
            isGroup && msg.replyToSenderId.isNotBlank() ->
                SenderNamePalette[abs(msg.replyToSenderId.hashCode()) % SenderNamePalette.size]
            else -> null
        }
    }

    val swipeProgress = (abs(swipeOffsetX.value) / triggerSwipePx).coerceIn(0f, 1f)

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(highlightColor)
            .draggable(
                orientation = Orientation.Horizontal,
                enabled = !msg.deleted,
                state = rememberDraggableState { delta ->
                    val next = (swipeOffsetX.value + delta).coerceIn(-maxSwipePx, 0f)
                    if (!hapticFired && abs(next) >= triggerSwipePx) {
                        hapticFired = true
                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    } else if (hapticFired && abs(next) < triggerSwipePx * 0.85f) {
                        hapticFired = false
                    }
                    scope.launch { swipeOffsetX.snapTo(next) }
                },
                onDragStopped = {
                    val shouldReply = abs(swipeOffsetX.value) >= triggerSwipePx
                    hapticFired = false
                    scope.launch {
                        swipeOffsetX.animateTo(0f, animationSpec = spring(stiffness = 650f))
                    }
                    if (shouldReply) {
                        onReply()
                    }
                },
            ),
    ) {
        if (swipeProgress > 0.05f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 10.dp)
                    .size(34.dp)
                    .alpha(swipeProgress)
                    .graphicsLayer {
                        val s = 0.72f + (0.28f * swipeProgress)
                        scaleX = s
                        scaleY = s
                    }
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.primaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.Reply,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .offset { IntOffset(swipeOffsetX.value.roundToInt(), 0) },
            horizontalAlignment = if (isOutgoing) Alignment.End else Alignment.Start,
        ) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = if (isOutgoing) Arrangement.End else Arrangement.Start,
            ) {
                if (isGroup && !isOutgoing) {
                    Box(modifier = Modifier.width(34.dp), contentAlignment = Alignment.BottomStart) {
                        if (showGroupAvatar) {
                            MakadonAvatar(
                                name = senderDisplayName,
                                photoUrl = senderPhotoUrl,
                                size = 28.dp,
                            )
                        }
                    }
                }

                Box {
                    Surface(
                        shape = bubbleShape,
                        color = bubbleColor,
                        tonalElevation = if (isOutgoing) 0.dp else 1.dp,
                        shadowElevation = if (isOutgoing) 0.dp else 0.7.dp,
                        modifier = Modifier
                            .widthIn(max = 304.dp)
                            .combinedClickable(
                                onClick = {
                                    if (msg.resolvedType() == MessageType.IMAGE && msg.attachmentThumbBase64.isNotBlank() && !msg.deleted) {
                                        onImageClick(msg)
                                    }
                                },
                                onLongClick = { showMenu = true },
                            ),
                    ) {
                        Column(
                            modifier = Modifier.padding(
                                horizontal = if (compact) 10.dp else 13.dp,
                                vertical = if (compact) 6.dp else 8.dp,
                            )
                        ) {
                            if (showSenderHeader) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(bottom = 2.dp),
                                ) {
                                    Text(
                                        text = senderDisplayName,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = senderColor,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (senderIsAdmin) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = "Admin",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }

                            if (!msg.deleted && msg.hasReply()) {
                                val resolvedReplyColor = replyAccentColor ?: MaterialTheme.colorScheme.primary
                                val replyAuthor = if (msg.replyToSenderId == currentUserId) {
                                    stringResource(R.string.label_reply_you)
                                } else {
                                    msg.replyToSenderName.ifBlank { "Message" }
                                }
                                Row(
                                    modifier = Modifier
                                        .padding(bottom = 6.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(
                                            if (isOutgoing) {
                                                MaterialTheme.colorScheme.primary.copy(alpha = 0.12f)
                                            } else {
                                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.72f)
                                            }
                                        )
                                        .clickable { onJumpToMessage(msg.replyToMessageId) }
                                        .height(IntrinsicSize.Min)
                                        .padding(end = 10.dp)
                                        .testTag("reply_quote_${msg.messageId}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(3.dp)
                                            .fillMaxHeight()
                                            .background(resolvedReplyColor),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(
                                        modifier = Modifier.padding(vertical = 5.dp),
                                    ) {
                                        Text(
                                            text = replyAuthor,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.SemiBold,
                                            color = resolvedReplyColor,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            when (MessageType.fromRaw(msg.replyToType)) {
                                                MessageType.IMAGE -> {
                                                    Icon(
                                                        imageVector = Icons.Outlined.Image,
                                                        contentDescription = null,
                                                        tint = extended.subtleMeta,
                                                        modifier = Modifier.size(12.dp),
                                                    )
                                                    Spacer(Modifier.width(4.dp))
                                                }
                                                MessageType.FILE -> {
                                                    Icon(
                                                        imageVector = Icons.Outlined.InsertDriveFile,
                                                        contentDescription = null,
                                                        tint = extended.subtleMeta,
                                                        modifier = Modifier.size(12.dp),
                                                    )
                                                    Spacer(Modifier.width(4.dp))
                                                }
                                                MessageType.TEXT -> Unit
                                            }
                                            Text(
                                                text = msg.replyToText.ifBlank { "Message" },
                                                style = MaterialTheme.typography.bodySmall,
                                                color = extended.subtleMeta,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }

                            if (!msg.deleted && msg.resolvedType() == MessageType.IMAGE && msg.attachmentThumbBase64.isNotBlank()) {
                                val cachedThumb = remember(msg.attachmentThumbBase64) {
                                    attachmentProcessor.getCachedThumbnail(msg.attachmentThumbBase64)
                                }
                                val bitmap by produceState(initialValue = cachedThumb, key1 = msg.attachmentThumbBase64) {
                                    value = attachmentProcessor.decodeThumbnailCached(msg.attachmentThumbBase64)
                                }
                                if (bitmap != null) {
                                    Image(
                                        bitmap = bitmap!!.asImageBitmap(),
                                        contentDescription = msg.attachmentName.ifBlank { "Image attachment" },
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(196.dp)
                                            .clip(RoundedCornerShape(13.dp)),
                                    )
                                    Spacer(Modifier.height(6.dp))
                                } else {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(196.dp)
                                            .clip(RoundedCornerShape(13.dp))
                                            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)),
                                    )
                                    Spacer(Modifier.height(6.dp))
                                }
                            }

                            if (!msg.deleted && msg.resolvedType() == MessageType.FILE) {
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.72f),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(start = 10.dp, top = 6.dp, bottom = 6.dp, end = 2.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(38.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(MaterialTheme.colorScheme.primaryContainer),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.InsertDriveFile,
                                                contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(19.dp),
                                            )
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = msg.attachmentName.ifBlank { "Attachment" },
                                                style = MaterialTheme.typography.titleSmall,
                                                color = textColor,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                text = TimeFormatters.formatFileSize(msg.attachmentSizeBytes),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = extended.subtleMeta,
                                            )
                                        }
                                        IconButton(
                                            onClick = onDownload,
                                            modifier = Modifier.testTag("download_file_${msg.messageId}"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.Download,
                                                contentDescription = stringResource(R.string.cd_download_file),
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(20.dp),
                                            )
                                        }
                                    }
                                }
                                if (msg.text.isNotBlank()) Spacer(Modifier.height(6.dp))
                            }

                            if (msg.text.isNotBlank() || msg.deleted) {
                                Text(
                                    text = if (msg.deleted) "Message deleted" else msg.text,
                                    style = if (msg.deleted) {
                                        MaterialTheme.typography.bodyMedium.copy(fontStyle = FontStyle.Italic)
                                    } else {
                                        MaterialTheme.typography.bodyLarge
                                    },
                                    color = if (msg.deleted) extended.subtleMeta else textColor,
                                )
                            }

                            Spacer(Modifier.height(3.dp))

                            Row(
                                modifier = Modifier.align(Alignment.End),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (msg.edited && !msg.deleted) {
                                    Text(
                                        text = "edited",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = extended.subtleMeta,
                                    )
                                }
                                Text(
                                    text = TimeFormatters.formatMessageTime(msg.createdAt),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = extended.subtleMeta,
                                )
                                if (isOutgoing) {
                                    MessageStatusIcon(status = effectiveStatus, size = 14.dp)
                                }
                            }
                        }
                    }

                    DropdownMenu(
                        expanded = showMenu,
                        onDismissRequest = { showMenu = false },
                    ) {
                        if (!msg.deleted) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_reply)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.AutoMirrored.Outlined.Reply,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onReply()
                                },
                                modifier = Modifier.testTag("reply_menu_item"),
                            )
                        }
                        if (!msg.deleted && msg.resolvedType() != MessageType.TEXT) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_download)) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Outlined.Download,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    showMenu = false
                                    onDownload()
                                },
                                modifier = Modifier.testTag("download_menu_item"),
                            )
                        }
                        if (!msg.deleted && msg.text.isNotBlank()) {
                            DropdownMenuItem(
                                text = { Text("Copy text") },
                                leadingIcon = { Icon(Icons.Outlined.ContentCopy, contentDescription = null) },
                                onClick = {
                                    showMenu = false
                                    onCopy(msg.text)
                                },
                            )
                        }
                        if (isOutgoing && effectiveStatus == MessageStatus.FAILED) {
                            DropdownMenuItem(
                                text = { Text("Retry send") },
                                leadingIcon = { Icon(Icons.Outlined.Refresh, contentDescription = null) },
                                onClick = {
                                    showMenu = false
                                    onRetry()
                                },
                            )
                        }
                        if (isOutgoing && !msg.deleted && msg.resolvedType() == MessageType.TEXT && effectiveStatus != MessageStatus.PENDING && effectiveStatus != MessageStatus.FAILED) {
                            DropdownMenuItem(
                                text = { Text("Edit") },
                                leadingIcon = { Icon(Icons.Outlined.Edit, contentDescription = null) },
                                onClick = {
                                    showMenu = false
                                    onEdit()
                                },
                            )
                        }
                        if (isOutgoing && !msg.deleted && effectiveStatus != MessageStatus.PENDING && effectiveStatus != MessageStatus.FAILED) {
                            DropdownMenuItem(
                                text = { Text("Delete") },
                                leadingIcon = { Icon(Icons.Outlined.DeleteOutline, contentDescription = null) },
                                onClick = {
                                    showMenu = false
                                    onDelete()
                                },
                            )
                        }
                    }
                }
            }

        // Honest local-first status badges for queued or failed outgoing messages
        if (isOutgoing && effectiveStatus == MessageStatus.PENDING) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 2.dp, end = 4.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Schedule,
                    contentDescription = null,
                    tint = extended.warningBanner,
                    modifier = Modifier.size(12.dp),
                )
                Spacer(Modifier.width(4.dp))
                Text(
                    text = stringResource(R.string.status_pending),
                    style = MaterialTheme.typography.labelSmall,
                    color = extended.warningBanner,
                )
            }
        } else if (isOutgoing && effectiveStatus == MessageStatus.FAILED) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier
                    .padding(top = 3.dp, end = 2.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onRetry)
                    .testTag("retry_message_${msg.messageId}"),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.size(13.dp),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = stringResource(R.string.status_failed),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }
            }
        }
        }
    }
}
