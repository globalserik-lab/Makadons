package com.example.features.groups

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ExitToApp
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PersonAddAlt
import androidx.compose.material.icons.outlined.PersonRemove
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.core.ui.components.MakadonAvatar
import com.example.data.local.GroupMemberEntity

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GroupInfoScreen(
    viewModel: GroupInfoViewModel,
    onBack: () -> Unit,
    onLeftGroup: () -> Unit,
) {
    BackHandler(onBack = onBack)

    val group by viewModel.groupEntity.collectAsStateWithLifecycle()
    val members by viewModel.members.collectAsStateWithLifecycle()
    val addableCandidates by viewModel.addableCandidates.collectAsStateWithLifecycle()
    val isBusy by viewModel.isBusy.collectAsStateWithLifecycle()
    val feedback by viewModel.feedback.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    val currentUid = viewModel.currentUserId
    val amAdmin = remember(group, currentUid) {
        group?.adminIds()?.contains(currentUid) == true
    }
    val adminCount = remember(group) { group?.adminIds()?.size ?: 0 }

    var showEditDialog by remember { mutableStateOf(false) }
    var showAddMembersSheet by remember { mutableStateOf(false) }
    var showLeaveDialog by remember { mutableStateOf(false) }

    val avatarPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) viewModel.updateGroupAvatar(uri)
    }

    LaunchedEffect(feedback) {
        feedback?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearFeedback()
        }
    }

    if (showEditDialog && group != null) {
        var titleDraft by remember(group) { mutableStateOf(group!!.title) }
        var descDraft by remember(group) { mutableStateOf(group!!.description) }
        AlertDialog(
            onDismissRequest = { showEditDialog = false },
            title = { Text("Edit group info") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = titleDraft,
                        onValueChange = { if (it.length <= 80) titleDraft = it },
                        label = { Text("Group name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = descDraft,
                        onValueChange = { if (it.length <= 240) descDraft = it },
                        label = { Text("Description") },
                        maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        showEditDialog = false
                        viewModel.updateGroupDetails(titleDraft, descDraft)
                    },
                    enabled = titleDraft.trim().isNotEmpty(),
                ) {
                    Text("Save")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEditDialog = false }) { Text("Cancel") }
            },
        )
    }

    if (showLeaveDialog) {
        val isSoleAdminWithOthers = amAdmin && adminCount <= 1 && members.size > 1
        AlertDialog(
            onDismissRequest = { showLeaveDialog = false },
            title = { Text(if (isSoleAdminWithOthers) "Transfer admin first" else "Leave group?") },
            text = {
                Text(
                    when {
                        isSoleAdminWithOthers -> "You are the only admin. Promote another member or transfer admin privileges before leaving."
                        members.size <= 1 -> "You are the last member. Leaving will delete this group."
                        else -> "You will stop receiving messages from this group and lose access to its history."
                    }
                )
            },
            confirmButton = {
                if (!isSoleAdminWithOthers) {
                    Button(
                        onClick = {
                            showLeaveDialog = false
                            viewModel.leaveGroup(onLeftGroup)
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text("Leave")
                    }
                } else {
                    Button(onClick = { showLeaveDialog = false }) {
                        Text("Got it")
                    }
                }
            },
            dismissButton = {
                if (!isSoleAdminWithOthers) {
                    TextButton(onClick = { showLeaveDialog = false }) { Text("Cancel") }
                }
            },
        )
    }

    if (showAddMembersSheet) {
        var pickedIds by remember { mutableStateOf<Set<String>>(emptySet()) }
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAddMembersSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 24.dp),
            ) {
                Text(
                    text = "Add members",
                    style = MaterialTheme.typography.titleLarge,
                )
                Spacer(Modifier.height(10.dp))
                if (addableCandidates.isEmpty()) {
                    Text(
                        text = "No additional discoverable users or contacts available right now.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 20.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.height(260.dp)) {
                        items(addableCandidates, key = { it.userId }) { profile ->
                            val selected = profile.userId in pickedIds
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        pickedIds = if (selected) pickedIds - profile.userId else pickedIds + profile.userId
                                    }
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                MakadonAvatar(
                                    name = profile.displayName.ifBlank { profile.username },
                                    photoUrl = profile.photoUrl,
                                    size = 42.dp,
                                )
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(profile.displayName.ifBlank { profile.username }, style = MaterialTheme.typography.titleMedium)
                                    Text("@${profile.username}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Checkbox(
                                    checked = selected,
                                    onCheckedChange = {
                                        pickedIds = if (selected) pickedIds - profile.userId else pickedIds + profile.userId
                                    },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Button(
                        onClick = {
                            val chosen = addableCandidates.filter { it.userId in pickedIds }
                            showAddMembersSheet = false
                            viewModel.addMembers(chosen)
                        },
                        enabled = pickedIds.isNotEmpty(),
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                    ) {
                        Text("Add (${pickedIds.size})")
                    }
                }
            }
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface),
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("group_info_back"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                        )
                    }
                },
                title = { Text("Group Info", style = MaterialTheme.typography.titleLarge) },
                actions = {
                    if (amAdmin) {
                        IconButton(
                            onClick = { showEditDialog = true },
                            modifier = Modifier.testTag("group_info_edit_button"),
                        ) {
                            Icon(Icons.Outlined.Edit, contentDescription = "Edit group")
                        }
                    }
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
                    .widthIn(max = 640.dp),
            ) {
                if (isBusy) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    modifier = Modifier.fillMaxSize(),
                ) {
                    // Header card
                    item(key = "group_header") {
                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = MaterialTheme.colorScheme.surface,
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                modifier = Modifier.padding(20.dp),
                            ) {
                                Box(
                                    modifier = Modifier.clickable(enabled = amAdmin) {
                                        avatarPicker.launch(
                                            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                        )
                                    }
                                ) {
                                    MakadonAvatar(
                                        name = group?.title ?: "Group",
                                        avatarThumbBase64 = group?.avatarThumbBase64.orEmpty(),
                                        isGroup = true,
                                        size = 84.dp,
                                    )
                                }
                                Spacer(Modifier.height(12.dp))
                                Text(
                                    text = group?.title.orEmpty().ifBlank { "Group" },
                                    style = MaterialTheme.typography.headlineSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                if (!group?.description.isNullOrBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = group!!.description,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = "${members.size} ${if (members.size == 1) "member" else "members"}" +
                                        if (amAdmin) " • You are an Admin" else "",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }

                    // Members section
                    item(key = "members_card") {
                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = MaterialTheme.colorScheme.surface,
                            tonalElevation = 1.dp,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(modifier = Modifier.padding(vertical = 12.dp)) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = "Members (${members.size})",
                                        style = MaterialTheme.typography.titleMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    if (amAdmin) {
                                        TextButton(
                                            onClick = { showAddMembersSheet = true },
                                            modifier = Modifier.testTag("group_add_members_button"),
                                        ) {
                                            Icon(
                                                imageVector = Icons.Outlined.PersonAddAlt,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                            Spacer(Modifier.width(6.dp))
                                            Text("Add")
                                        }
                                    }
                                }

                                members.forEachIndexed { idx, member ->
                                    GroupMemberRow(
                                        member = member,
                                        isSelf = member.userId == currentUid,
                                        canManage = amAdmin && member.userId != currentUid,
                                        onPromote = { viewModel.promoteToAdmin(member.userId) },
                                        onDemote = { viewModel.demoteFromAdmin(member.userId) },
                                        onTransferAdmin = { viewModel.transferAdminOnly(member.userId) },
                                        onRemove = { viewModel.removeMember(member.userId) },
                                    )
                                    if (idx < members.lastIndex) {
                                        HorizontalDivider(
                                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                            modifier = Modifier.padding(start = 72.dp, end = 16.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Leave group button
                    item(key = "leave_action") {
                        OutlinedButton(
                            onClick = { showLeaveDialog = true },
                            shape = RoundedCornerShape(16.dp),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.error,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(50.dp)
                                .testTag("group_leave_button"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ExitToApp,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("Leave Group")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupMemberRow(
    member: GroupMemberEntity,
    isSelf: Boolean,
    canManage: Boolean,
    onPromote: () -> Unit,
    onDemote: () -> Unit,
    onTransferAdmin: () -> Unit,
    onRemove: () -> Unit,
) {
    var showMenu by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        MakadonAvatar(
            name = member.displayName.ifBlank { member.username },
            photoUrl = member.photoUrl,
            size = 44.dp,
            online = member.online,
        )
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = if (isSelf) "${member.displayName} (You)" else member.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (member.isAdmin) {
                    Spacer(Modifier.width(6.dp))
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = MaterialTheme.colorScheme.primaryContainer,
                    ) {
                        Text(
                            text = "Admin",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
            }
            Text(
                text = "@${member.username}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }

        if (canManage) {
            Box {
                IconButton(
                    onClick = { showMenu = true },
                    modifier = Modifier.testTag("member_menu_${member.userId}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MoreVert,
                        contentDescription = "Manage member",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                DropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                ) {
                    if (!member.isAdmin) {
                        DropdownMenuItem(
                            text = { Text("Make Admin") },
                            leadingIcon = { Icon(Icons.Outlined.AdminPanelSettings, contentDescription = null) },
                            onClick = {
                                showMenu = false
                                onPromote()
                            },
                        )
                    } else {
                        DropdownMenuItem(
                            text = { Text("Remove Admin") },
                            leadingIcon = { Icon(Icons.Outlined.AdminPanelSettings, contentDescription = null) },
                            onClick = {
                                showMenu = false
                                onDemote()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Transfer Admin Only") },
                        leadingIcon = { Icon(Icons.Outlined.SwapHoriz, contentDescription = null) },
                        onClick = {
                            showMenu = false
                            onTransferAdmin()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("Remove from Group") },
                        leadingIcon = {
                            Icon(
                                Icons.Outlined.PersonRemove,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                            )
                        },
                        onClick = {
                            showMenu = false
                            onRemove()
                        },
                    )
                }
            }
        }
    }
}
