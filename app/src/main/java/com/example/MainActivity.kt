package com.example

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.People
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.PeopleOutline
import androidx.compose.material.icons.outlined.PersonOutline
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.example.core.common.NetworkMonitor
import com.example.core.common.NotificationHelper
import com.example.core.datastore.RelayPreferences
import com.example.core.datastore.ThemePreferences
import com.example.data.attachment.AttachmentProcessor
import com.example.data.local.MakadonDatabase
import com.example.data.local.OfflineSyncEngine
import com.example.data.relay.RelayClient
import com.example.data.repository.AuthRepository
import com.example.data.repository.ChatRepository
import com.example.data.repository.GroupRepository
import com.example.data.repository.UserRepository
import com.example.domain.model.ChatRouteArgs
import com.example.domain.model.ChatType
import com.example.features.auth.AuthScreen
import com.example.features.chat.ChatScreen
import com.example.features.chat.ChatViewModel
import com.example.features.chats.ChatsScreen
import com.example.features.chats.ChatsViewModel
import com.example.features.contacts.ContactsScreen
import com.example.features.contacts.ContactsViewModel
import com.example.features.groups.CreateGroupScreen
import com.example.features.groups.CreateGroupViewModel
import com.example.features.groups.GroupInfoScreen
import com.example.features.groups.GroupInfoViewModel
import com.example.features.profile.ProfileScreen
import com.example.features.profile.ProfileViewModel
import com.example.features.search.SearchScreen
import com.example.features.search.SearchViewModel
import com.example.features.settings.SettingsScreen
import com.example.features.settings.SettingsViewModel
import com.example.ui.theme.MakadonTheme
import com.example.ui.theme.ThemeMode
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreSettings
import com.google.firebase.firestore.PersistentCacheSettings
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var pendingChatRoute by mutableStateOf<ChatRouteArgs?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        NotificationHelper.ensureChannel(this)
        pendingChatRoute = extractChatRoute(intent)

        val appContext = applicationContext
        val databaseId = appContext.getString(R.string.firestore_database_id)
        val firestore = FirebaseFirestore.getInstance(databaseId).apply {
            runCatching {
                firestoreSettings = FirebaseFirestoreSettings.Builder()
                    .setLocalCacheSettings(PersistentCacheSettings.newBuilder().build())
                    .build()
            }
        }

        val localDb = MakadonDatabase.getInstance(appContext)
        val dao = localDb.dao()

        val authRepository = AuthRepository()
        val userRepository = UserRepository(firestore)
        val chatRepository = ChatRepository(firestore, dao)
        val groupRepository = GroupRepository(firestore, dao)
        val attachmentProcessor = AttachmentProcessor(appContext)
        val networkMonitor = NetworkMonitor(appContext)
        val relayPreferences = RelayPreferences(appContext)
        val relayClient = RelayClient()
        val offlineSyncEngine = OfflineSyncEngine(
            dao = dao,
            chatRepository = chatRepository,
            groupRepository = groupRepository,
            networkMonitor = networkMonitor,
            relayClient = relayClient,
            relayPreferences = relayPreferences,
        ).also { it.startAutoSync() }
        val themePreferences = ThemePreferences(appContext)

        setContent {
            val themeMode by themePreferences.themeMode.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            val compactBubbles by themePreferences.compactBubbles.collectAsStateWithLifecycle(initialValue = false)

            MakadonTheme(themeMode = themeMode) {
                MakadonRootApp(
                    authRepository = authRepository,
                    userRepository = userRepository,
                    chatRepository = chatRepository,
                    groupRepository = groupRepository,
                    offlineSyncEngine = offlineSyncEngine,
                    attachmentProcessor = attachmentProcessor,
                    networkMonitor = networkMonitor,
                    themePreferences = themePreferences,
                    relayPreferences = relayPreferences,
                    relayClient = relayClient,
                    compactBubbles = compactBubbles,
                    pendingChatRoute = pendingChatRoute,
                    onConsumePendingChat = { pendingChatRoute = null },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractChatRoute(intent)?.let { pendingChatRoute = it }
    }

    private fun extractChatRoute(intent: Intent?): ChatRouteArgs? {
        val chatId = intent?.getStringExtra(NotificationHelper.EXTRA_CHAT_ID) ?: return null
        val peerId = intent.getStringExtra(NotificationHelper.EXTRA_PEER_ID) ?: return null
        val peerName = intent.getStringExtra(NotificationHelper.EXTRA_PEER_NAME).orEmpty().ifBlank { "Conversation" }
        val peerUsername = intent.getStringExtra(NotificationHelper.EXTRA_PEER_USERNAME).orEmpty()
        val chatType = ChatType.fromRaw(intent.getStringExtra(NotificationHelper.EXTRA_CHAT_TYPE))
        return ChatRouteArgs(
            chatId = chatId,
            chatType = chatType,
            peerId = peerId,
            peerDisplayName = peerName,
            peerUsername = peerUsername,
        )
    }
}

private enum class HomeTab(
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String,
) {
    CHATS("Chats", Icons.Filled.ChatBubble, Icons.Outlined.ChatBubbleOutline, "nav_chats"),
    CONTACTS("Contacts", Icons.Filled.People, Icons.Outlined.PeopleOutline, "nav_contacts"),
    PROFILE("Profile", Icons.Filled.Person, Icons.Outlined.PersonOutline, "nav_profile"),
    SETTINGS("Settings", Icons.Filled.Settings, Icons.Outlined.Settings, "nav_settings"),
}

@Composable
private fun MakadonRootApp(
    authRepository: AuthRepository,
    userRepository: UserRepository,
    chatRepository: ChatRepository,
    groupRepository: GroupRepository,
    offlineSyncEngine: OfflineSyncEngine,
    attachmentProcessor: AttachmentProcessor,
    networkMonitor: NetworkMonitor,
    themePreferences: ThemePreferences,
    relayPreferences: RelayPreferences,
    relayClient: RelayClient,
    compactBubbles: Boolean,
    pendingChatRoute: ChatRouteArgs?,
    onConsumePendingChat: () -> Unit,
) {
    val currentUser by authRepository.observeAuthState()
        .collectAsStateWithLifecycle(initialValue = authRepository.currentUser)

    val user = currentUser
    if (user == null) {
        AuthScreen(
            authRepository = authRepository,
            onSignedIn = { /* AuthStateListener drives navigation */ },
        )
    } else {
        key(user.uid) {
            AuthenticatedMessengerShell(
                currentUserId = user.uid,
                firebaseUser = user,
                authRepository = authRepository,
                userRepository = userRepository,
                chatRepository = chatRepository,
                groupRepository = groupRepository,
                offlineSyncEngine = offlineSyncEngine,
                attachmentProcessor = attachmentProcessor,
                networkMonitor = networkMonitor,
                themePreferences = themePreferences,
                relayPreferences = relayPreferences,
                relayClient = relayClient,
                compactBubbles = compactBubbles,
                pendingChatRoute = pendingChatRoute,
                onConsumePendingChat = onConsumePendingChat,
            )
        }
    }
}

@Composable
private fun AuthenticatedMessengerShell(
    currentUserId: String,
    firebaseUser: com.google.firebase.auth.FirebaseUser,
    authRepository: AuthRepository,
    userRepository: UserRepository,
    chatRepository: ChatRepository,
    groupRepository: GroupRepository,
    offlineSyncEngine: OfflineSyncEngine,
    attachmentProcessor: AttachmentProcessor,
    networkMonitor: NetworkMonitor,
    themePreferences: ThemePreferences,
    relayPreferences: RelayPreferences,
    relayClient: RelayClient,
    compactBubbles: Boolean,
    pendingChatRoute: ChatRouteArgs?,
    onConsumePendingChat: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current

    var selectedTab by remember { mutableStateOf(HomeTab.CHATS) }
    var activeChat by remember { mutableStateOf<ChatRouteArgs?>(null) }
    var showSearch by remember { mutableStateOf(false) }
    var showCreateGroup by remember { mutableStateOf(false) }
    var activeGroupInfoId by remember { mutableStateOf<String?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { /* Gracefully continue regardless of grant state */ }

    LaunchedEffect(currentUserId) {
        userRepository.ensureUserInitialized(firebaseUser)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    LaunchedEffect(pendingChatRoute) {
        if (pendingChatRoute != null) {
            showSearch = false
            showCreateGroup = false
            activeGroupInfoId = null
            activeChat = pendingChatRoute
            onConsumePendingChat()
        }
    }

    // Track foreground/background presence safely
    DisposableEffect(lifecycleOwner, currentUserId) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> scope.launch {
                    userRepository.updatePresence(true)
                    offlineSyncEngine.flushPendingQueue()
                }
                Lifecycle.Event.ON_STOP -> scope.launch { userRepository.updatePresence(false) }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val chatsViewModel: ChatsViewModel = viewModel(
        key = "chats_$currentUserId",
        factory = viewModelFactory {
            initializer {
                ChatsViewModel(
                    chatRepository = chatRepository,
                    userRepository = userRepository,
                    offlineSyncEngine = offlineSyncEngine,
                    networkMonitor = networkMonitor,
                    currentUserId = currentUserId,
                    appContext = context.applicationContext,
                )
            }
        },
    )

    val contactsViewModel: ContactsViewModel = viewModel(
        key = "contacts_$currentUserId",
        factory = viewModelFactory {
            initializer { ContactsViewModel(userRepository, currentUserId) }
        },
    )

    val searchViewModel: SearchViewModel = viewModel(
        key = "search_$currentUserId",
        factory = viewModelFactory {
            initializer { SearchViewModel(userRepository, currentUserId) }
        },
    )

    val profileViewModel: ProfileViewModel = viewModel(
        key = "profile_$currentUserId",
        factory = viewModelFactory {
            initializer { ProfileViewModel(userRepository, currentUserId) }
        },
    )

    val settingsViewModel: SettingsViewModel = viewModel(
        key = "settings_$currentUserId",
        factory = viewModelFactory {
            initializer {
                SettingsViewModel(
                    userRepository = userRepository,
                    themePreferences = themePreferences,
                    relayPreferences = relayPreferences,
                    relayClient = relayClient,
                    relayState = offlineSyncEngine.relayState,
                    relayAutoStatus = offlineSyncEngine.relayStatusMessage,
                    onVerifyRelay = { overrideUrl -> offlineSyncEngine.verifyAndActivateRelay(overrideUrl) },
                    currentUserId = currentUserId,
                )
            }
        },
    )

    LaunchedEffect(activeChat?.chatId) {
        chatsViewModel.setActiveChatId(activeChat?.chatId)
    }

    val totalUnread by chatsViewModel.totalUnread.collectAsStateWithLifecycle()

    val openChat: (ChatRouteArgs) -> Unit = { args ->
        showSearch = false
        showCreateGroup = false
        activeGroupInfoId = null
        activeChat = args
    }

    val currentGroupInfoId = activeGroupInfoId
    if (currentGroupInfoId != null) {
        key("group_info_$currentGroupInfoId") {
            val groupInfoViewModel: GroupInfoViewModel = viewModel(
                key = "group_info_${currentUserId}_$currentGroupInfoId",
                factory = viewModelFactory {
                    initializer {
                        GroupInfoViewModel(
                            groupRepository = groupRepository,
                            userRepository = userRepository,
                            attachmentProcessor = attachmentProcessor,
                            groupId = currentGroupInfoId,
                            currentUserId = currentUserId,
                        )
                    }
                },
            )
            GroupInfoScreen(
                viewModel = groupInfoViewModel,
                onBack = { activeGroupInfoId = null },
                onLeftGroup = {
                    activeGroupInfoId = null
                    activeChat = null
                },
            )
        }
        return
    }

    val currentChat = activeChat
    if (currentChat != null) {
        key(currentChat.chatId) {
            val chatViewModel: ChatViewModel = viewModel(
                key = "chat_${currentUserId}_${currentChat.chatId}",
                factory = viewModelFactory {
                    initializer {
                        ChatViewModel(
                            chatRepository = chatRepository,
                            groupRepository = groupRepository,
                            userRepository = userRepository,
                            offlineSyncEngine = offlineSyncEngine,
                            attachmentProcessor = attachmentProcessor,
                            networkMonitor = networkMonitor,
                            currentUserId = currentUserId,
                            routeArgs = currentChat,
                        )
                    }
                },
            )
            ChatScreen(
                viewModel = chatViewModel,
                attachmentProcessor = attachmentProcessor,
                currentUserId = currentUserId,
                compactBubbles = compactBubbles,
                onBack = { activeChat = null },
                onOpenGroupInfo = { gid -> activeGroupInfoId = gid },
            )
        }
        return
    }

    if (showCreateGroup) {
        key("create_group_$currentUserId") {
            val createGroupViewModel: CreateGroupViewModel = viewModel(
                key = "create_group_vm_$currentUserId",
                factory = viewModelFactory {
                    initializer {
                        CreateGroupViewModel(
                            groupRepository = groupRepository,
                            userRepository = userRepository,
                            attachmentProcessor = attachmentProcessor,
                            currentUserId = currentUserId,
                        )
                    }
                },
            )
            CreateGroupScreen(
                viewModel = createGroupViewModel,
                onBack = { showCreateGroup = false },
                onGroupCreated = openChat,
            )
        }
        return
    }

    if (showSearch) {
        SearchScreen(
            viewModel = searchViewModel,
            currentUserId = currentUserId,
            onBack = { showSearch = false },
            onOpenChat = openChat,
        )
        return
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useRail = maxWidth >= 600.dp

        if (useRail) {
            Row(modifier = Modifier.fillMaxSize()) {
                NavigationRail(containerColor = MaterialTheme.colorScheme.surface) {
                    HomeTab.entries.forEach { tab ->
                        val selected = selectedTab == tab
                        NavigationRailItem(
                            selected = selected,
                            onClick = { selectedTab = tab },
                            icon = {
                                TabIconWithBadge(
                                    tab = tab,
                                    selected = selected,
                                    totalUnread = totalUnread,
                                )
                            },
                            label = { Text(tab.label) },
                            modifier = Modifier.testTag(tab.testTag),
                        )
                    }
                }
                Box(modifier = Modifier.weight(1f)) {
                    TabDestination(
                        selectedTab = selectedTab,
                        currentUserId = currentUserId,
                        chatsViewModel = chatsViewModel,
                        contactsViewModel = contactsViewModel,
                        profileViewModel = profileViewModel,
                        settingsViewModel = settingsViewModel,
                        onOpenChat = openChat,
                        onOpenSearch = { showSearch = true },
                        onOpenContacts = { selectedTab = HomeTab.CONTACTS },
                        onCreateGroup = { showCreateGroup = true },
                        onSignOut = {
                            scope.launch {
                                userRepository.updatePresence(false)
                                authRepository.signOut(context)
                            }
                        },
                    )
                }
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                bottomBar = {
                    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                        HomeTab.entries.forEach { tab ->
                            val selected = selectedTab == tab
                            NavigationBarItem(
                                selected = selected,
                                onClick = { selectedTab = tab },
                                icon = {
                                    TabIconWithBadge(
                                        tab = tab,
                                        selected = selected,
                                        totalUnread = totalUnread,
                                    )
                                },
                                label = { Text(tab.label) },
                                modifier = Modifier.testTag(tab.testTag),
                            )
                        }
                    }
                },
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(bottom = innerPadding.calculateBottomPadding()),
                ) {
                    TabDestination(
                        selectedTab = selectedTab,
                        currentUserId = currentUserId,
                        chatsViewModel = chatsViewModel,
                        contactsViewModel = contactsViewModel,
                        profileViewModel = profileViewModel,
                        settingsViewModel = settingsViewModel,
                        onOpenChat = openChat,
                        onOpenSearch = { showSearch = true },
                        onOpenContacts = { selectedTab = HomeTab.CONTACTS },
                        onCreateGroup = { showCreateGroup = true },
                        onSignOut = {
                            scope.launch {
                                userRepository.updatePresence(false)
                                authRepository.signOut(context)
                            }
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun TabIconWithBadge(
    tab: HomeTab,
    selected: Boolean,
    totalUnread: Long,
) {
    val icon = if (selected) tab.selectedIcon else tab.unselectedIcon
    if (tab == HomeTab.CHATS && totalUnread > 0L) {
        BadgedBox(
            badge = {
                Badge {
                    Text(if (totalUnread > 99) "99+" else totalUnread.toString())
                }
            }
        ) {
            Icon(imageVector = icon, contentDescription = tab.label)
        }
    } else {
        Icon(imageVector = icon, contentDescription = tab.label)
    }
}

@Composable
private fun TabDestination(
    selectedTab: HomeTab,
    currentUserId: String,
    chatsViewModel: ChatsViewModel,
    contactsViewModel: ContactsViewModel,
    profileViewModel: ProfileViewModel,
    settingsViewModel: SettingsViewModel,
    onOpenChat: (ChatRouteArgs) -> Unit,
    onOpenSearch: () -> Unit,
    onOpenContacts: () -> Unit,
    onCreateGroup: () -> Unit,
    onSignOut: () -> Unit,
) {
    when (selectedTab) {
        HomeTab.CHATS -> ChatsScreen(
            viewModel = chatsViewModel,
            currentUserId = currentUserId,
            onOpenChat = onOpenChat,
            onOpenSearch = onOpenSearch,
            onOpenContacts = onOpenContacts,
            onCreateGroup = onCreateGroup,
        )

        HomeTab.CONTACTS -> ContactsScreen(
            viewModel = contactsViewModel,
            currentUserId = currentUserId,
            onOpenChat = onOpenChat,
            onOpenSearch = onOpenSearch,
        )

        HomeTab.PROFILE -> ProfileScreen(viewModel = profileViewModel)
        HomeTab.SETTINGS -> SettingsScreen(viewModel = settingsViewModel, onSignOut = onSignOut)
    }
}
