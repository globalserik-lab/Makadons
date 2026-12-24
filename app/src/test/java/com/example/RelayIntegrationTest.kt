package com.example

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.common.NetworkMonitor
import com.example.core.datastore.RelayConfig
import com.example.core.datastore.RelayPreferences
import com.example.data.local.ConversationEntity
import com.example.data.local.MakadonDao
import com.example.data.local.MakadonDatabase
import com.example.data.local.MessageEntity
import com.example.data.local.OfflineSyncEngine
import com.example.data.local.OutboxMessageEntity
import com.example.data.local.RelayConnectionState
import com.example.data.relay.RelayClient
import com.example.data.relay.RelayEventDto
import com.example.data.relay.RelayPollResult
import com.example.data.relay.RelaySendResult
import com.example.data.repository.ChatRepository
import com.example.data.repository.GroupRepository
import com.google.firebase.firestore.FirebaseFirestore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RelayIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: MakadonDatabase
    private lateinit var dao: MakadonDao
    private lateinit var prefsFile: File
    private lateinit var prefsScope: CoroutineScope
    private lateinit var relayPreferences: RelayPreferences

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            MakadonDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
        prefsFile = tempFolder.newFile("relay_test.preferences_pb")
        prefsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        relayPreferences = newPreferences(prefsFile, prefsScope)
    }

    @After
    fun teardown() {
        prefsScope.cancel()
        db.close()
    }

    private fun newPreferences(file: File, scope: CoroutineScope): RelayPreferences = RelayPreferences(
        PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { file },
        ),
    )

    private fun fakeClient(
        handler: (Request) -> Pair<Int, String>,
    ): OkHttpClient {
        val interceptor = Interceptor { chain ->
            val request = chain.request()
            val (code, body) = handler(request)
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("Mock")
                .body(body.toResponseBody("application/json; charset=utf-8".toMediaType()))
                .build()
        }
        return OkHttpClient.Builder().addInterceptor(interceptor).build()
    }

    private fun fakeClient(statusCode: Int, jsonBody: String, onRequest: ((Request) -> Unit)? = null): OkHttpClient =
        fakeClient { req ->
            onRequest?.invoke(req)
            statusCode to jsonBody
        }

    private fun createEngine(
        relayClient: RelayClient,
        preferences: RelayPreferences = relayPreferences,
        onDirectFallback: (suspend (OutboxMessageEntity) -> Result<Unit>)? = null,
        onGroupFallback: (suspend (OutboxMessageEntity) -> Result<Unit>)? = null,
    ): OfflineSyncEngine {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val dummyFirestore = null as FirebaseFirestore?
        // Using unsafe constructor bypass only is avoided; instantiate lightweight repositories via reflection-free proxy?
        // ChatRepository/GroupRepository accept FirebaseFirestore non-null; create with Objenesis? Better: instantiate via Sun Unsafe unavailable?
        // Robolectric has Mockito? No, keep zero extra deps: instantiate minimal ChatRepository/GroupRepository subclasses isn't possible since final.
        // Instead use sun.misc.Unsafe only in test OR check constructor.
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        val chatRepo = unsafe.allocateInstance(ChatRepository::class.java) as ChatRepository
        val groupRepo = unsafe.allocateInstance(GroupRepository::class.java) as GroupRepository
        val monitor = unsafe.allocateInstance(NetworkMonitor::class.java) as NetworkMonitor
        return OfflineSyncEngine(
            dao = dao,
            chatRepository = chatRepo,
            groupRepository = groupRepo,
            networkMonitor = monitor,
            relayClient = relayClient,
            relayPreferences = preferences,
            idTokenProvider = { "fb_test_token" },
            currentUidProvider = { "alice" },
            directFallbackSender = { item, _ -> onDirectFallback?.invoke(item) ?: Result.success(Unit) },
            groupFallbackSender = { item, _ -> onGroupFallback?.invoke(item) ?: Result.success(Unit) },
        )
    }

    private fun sampleOutboxItem(
        messageId: String = "msg_test_001",
        chatId: String = "alice_bob",
        chatType: String = "DIRECT",
        text: String = "Hello relay!",
    ): OutboxMessageEntity = OutboxMessageEntity(
        messageId = messageId,
        chatId = chatId,
        chatType = chatType,
        senderId = "alice",
        senderName = "Alice",
        senderPhotoUrl = "",
        peerId = if (chatType == "DIRECT") "bob" else "",
        peerDisplayName = if (chatType == "DIRECT") "Bob" else "",
        peerUsername = if (chatType == "DIRECT") "bob" else "",
        peerPhotoUrl = "",
        text = text,
        messageType = "TEXT",
        attachmentName = "",
        attachmentMimeType = "",
        attachmentSizeBytes = 0L,
        attachmentThumbBase64 = "",
        createdAtMillis = 1_735_000_000_000L,
    )

    private suspend fun insertPending(item: OutboxMessageEntity) {
        dao.upsertMessage(
            MessageEntity(
                messageId = item.messageId,
                chatId = item.chatId,
                chatType = item.chatType,
                senderId = item.senderId,
                senderName = item.senderName,
                receiverId = item.peerId,
                text = item.text,
                messageType = item.messageType,
                serverStatus = "PENDING",
                localSyncState = "PENDING",
                createdAtMillis = item.createdAtMillis,
                updatedAtMillis = item.createdAtMillis,
            )
        )
        dao.enqueueOutboxIfAbsent(item)
    }

    @Test
    fun firstLaunchHasBuiltInDefaultUrlAndValidatesHttps() = runBlocking {
        assertEquals("https://SerikGlobalMaka.pythonanywhere.com", RelayConfig.DEFAULT_BASE_URL)
        val initial = relayPreferences.currentConfig()
        assertEquals("https://SerikGlobalMaka.pythonanywhere.com", initial.baseUrl)
        assertTrue(initial.isUsingDefaultUrl)
        assertFalse(initial.userOverrideEnabled)

        assertTrue(RelayConfig.isValidHttpsBaseUrl("https://SerikGlobalMaka.pythonanywhere.com"))
        assertTrue(RelayConfig.isValidHttpsBaseUrl("https://demo.pythonanywhere.com/"))
        assertFalse(RelayConfig.isValidHttpsBaseUrl("http://SerikGlobalMaka.pythonanywhere.com"))
        assertFalse(RelayConfig.isValidHttpsBaseUrl(""))
        assertFalse(RelayConfig.isValidHttpsBaseUrl("not-a-url"))
    }

    @Test
    fun startupAutoHealthCheckEnablesRelayForNewInstall() = runBlocking {
        var checkedUrl: String? = null
        val client = RelayClient(
            httpClient = fakeClient(
                200,
                """{"status":"ok","version":"0.2.2","transport":"https-longpoll","websocketSupported":false,"firestoreConfigured":true}""",
            ) { req -> checkedUrl = req.url.toString() },
        )
        val engine = createEngine(client)
        val activated = engine.verifyAndActivateRelay()
        assertTrue(activated)
        assertTrue(
            "Expected health check URL for built-in host, got $checkedUrl",
            checkedUrl.equals("https://SerikGlobalMaka.pythonanywhere.com/health", ignoreCase = true),
        )
        assertEquals(RelayConnectionState.CONNECTED, engine.relayState.value)

        val persisted = relayPreferences.currentConfig()
        assertTrue(persisted.enabled)
        assertTrue(persisted.isActive)
        assertEquals("https://SerikGlobalMaka.pythonanywhere.com", persisted.baseUrl)
    }

    @Test
    fun startupAutoHealthCheckRespectsManualDisableAndPersistsAcrossRestart() = runBlocking {
        relayPreferences.saveBaseUrl("https://custom-test.pythonanywhere.com")
        relayPreferences.setEnabled(false)

        // Simulate app restart: shut down first DataStore scope before reopening same file
        prefsScope.cancel()
        kotlinx.coroutines.delay(50L)
        val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        prefsScope = restartScope
        val restartedPrefs = newPreferences(prefsFile, restartScope)
        val loaded = restartedPrefs.currentConfig()
        assertEquals("https://custom-test.pythonanywhere.com", loaded.baseUrl)
        assertFalse(loaded.enabled)
        assertTrue(loaded.userOverrideEnabled)

        var healthCalled = false
        val client = RelayClient(httpClient = fakeClient(200, "{}") { healthCalled = true })
        val engine = createEngine(client, preferences = restartedPrefs)
        val activated = engine.verifyAndActivateRelay()
        assertFalse(activated)
        assertFalse(healthCalled)
        assertEquals(RelayConnectionState.DISABLED, engine.relayState.value)

        // Reset restores the built-in default URL and allows auto-enable again
        val reset = restartedPrefs.resetToDefault()
        assertEquals(RelayConfig.DEFAULT_BASE_URL, reset.baseUrl)
        assertFalse(reset.userOverrideEnabled)
    }

    @Test
    fun directAndGroupMessagesSendViaRelayWithZeroDoubleWrite() = runBlocking {
        val sentPayloads = mutableListOf<JSONObject>()
        val client = RelayClient(
            httpClient = fakeClient { req ->
                val bodyBuf = okio.Buffer()
                req.body?.writeTo(bodyBuf)
                val bodyStr = bodyBuf.readUtf8()
                if (req.url.encodedPath == "/health") {
                    200 to """{"status":"ok","version":"0.2.2","transport":"https-longpoll","websocketSupported":false,"firestoreConfigured":true}"""
                } else {
                    val json = JSONObject(bodyStr)
                    sentPayloads.add(json)
                    200 to """{"messageId":"${json.getString("messageId")}","serverStatus":"SENT","duplicateIgnored":false}"""
                }
            },
        )
        var directFallbackCalls = 0
        var groupFallbackCalls = 0
        val engine = createEngine(
            relayClient = client,
            onDirectFallback = { directFallbackCalls++; Result.success(Unit) },
            onGroupFallback = { groupFallbackCalls++; Result.success(Unit) },
        )

        assertTrue(engine.verifyAndActivateRelay())

        val directMsg = sampleOutboxItem(messageId = "msg_dir_1", chatId = "alice_bob", chatType = "DIRECT", text = "Direct hi")
        val groupMsg = sampleOutboxItem(messageId = "msg_grp_1", chatId = "grp_team", chatType = "GROUP", text = "Group hi")
        insertPending(directMsg)
        insertPending(groupMsg)

        engine.flushPendingQueue()

        assertEquals(2, sentPayloads.size)
        assertEquals("DIRECT", sentPayloads[0].getString("chatType"))
        assertEquals("msg_dir_1", sentPayloads[0].getString("messageId"))
        assertEquals("GROUP", sentPayloads[1].getString("chatType"))
        assertEquals("grp_team", sentPayloads[1].getString("chatId"))
        assertEquals("msg_grp_1", sentPayloads[1].getString("messageId"))

        // Zero double-write to Firestore fallback
        assertEquals(0, directFallbackCalls)
        assertEquals(0, groupFallbackCalls)
        assertNull(dao.getOutboxMessage("msg_dir_1"))
        assertNull(dao.getOutboxMessage("msg_grp_1"))
        assertEquals("SYNCED", dao.getMessage("msg_dir_1")?.localSyncState)
        assertEquals("SYNCED", dao.getMessage("msg_grp_1")?.localSyncState)
    }

    @Test
    fun relayUnavailableFallsBackToFirestoreWithSameMessageId() = runBlocking {
        relayPreferences.saveBaseUrl(RelayConfig.DEFAULT_BASE_URL)
        relayPreferences.setEnabled(true)

        val fallbackMessageIds = mutableListOf<String>()
        val downClient = RelayClient(
            httpClient = fakeClient(503, """{"error":"service_unavailable","message":"Maintenance"}"""),
        )
        val engine = createEngine(
            relayClient = downClient,
            onDirectFallback = { item ->
                fallbackMessageIds.add(item.messageId)
                Result.success(Unit)
            },
        )

        val item = sampleOutboxItem(messageId = "msg_fallback_99", text = "Must not be lost")
        insertPending(item)

        engine.flushPendingQueue()

        assertEquals(RelayConnectionState.FALLBACK_FIRESTORE, engine.relayState.value)
        assertEquals(listOf("msg_fallback_99"), fallbackMessageIds)
        assertNull(dao.getOutboxMessage("msg_fallback_99"))
        assertEquals("SYNCED", dao.getMessage("msg_fallback_99")?.localSyncState)
        assertEquals("SENT", dao.getMessage("msg_fallback_99")?.serverStatus)
    }

    @Test
    fun relayRejectionMarksFailedWithoutBypassingServerRules() = runBlocking {
        relayPreferences.saveBaseUrl(RelayConfig.DEFAULT_BASE_URL)
        relayPreferences.setEnabled(true)

        var fallbackCalled = false
        val forbiddenClient = RelayClient(
            httpClient = fakeClient(403, """{"error":"not_member","message":"Not a member of this group."}"""),
        )
        val engine = createEngine(
            relayClient = forbiddenClient,
            onGroupFallback = { fallbackCalled = true; Result.success(Unit) },
        )

        val item = sampleOutboxItem(messageId = "msg_denied_1", chatId = "grp_secret", chatType = "GROUP", text = "Unauthorized")
        insertPending(item)

        engine.flushPendingQueue()

        assertFalse(fallbackCalled)
        assertEquals("FAILED", dao.getMessage("msg_denied_1")?.localSyncState)
        assertEquals("FAILED", dao.getMessage("msg_denied_1")?.serverStatus)
        assertEquals("FAILED", dao.getOutboxMessage("msg_denied_1")?.status)
    }

    @Test
    fun incomingRelayEventsStoreOnceAndPreventDuplicateUnreadIncrements() = runBlocking {
        dao.upsertConversation(
            ConversationEntity(
                chatId = "alice_bob",
                userId = "alice",
                chatType = "DIRECT",
                peerId = "bob",
                displayName = "Bob",
                subtitle = "@bob",
                unreadCount = 0L,
                lastMessageAtMillis = 1000L,
                updatedAtMillis = 1000L,
            )
        )
        val engine = createEngine(RelayClient(httpClient = fakeClient(200, "{}")))
        val event = RelayEventDto(
            cursor = 10L,
            eventType = "message_created",
            chatId = "alice_bob",
            chatType = "DIRECT",
            messageId = "msg_in_10",
            senderId = "bob",
            senderName = "Bob",
            senderPhotoUrl = "",
            receiverId = "alice",
            text = "Hey from PythonAnywhere!",
            messageType = "TEXT",
            serverStatus = "SENT",
            createdAtMillis = 5000L,
            attachmentName = "",
            attachmentMimeType = "",
            attachmentSizeBytes = 0L,
            attachmentThumbBase64 = "",
        )

        engine.applyIncomingRelayEvent(event, currentUserId = "alice")
        // Deliver the exact same event again (reconnect / replay)
        engine.applyIncomingRelayEvent(event, currentUserId = "alice")

        assertEquals(1, dao.countMessagesInChat("alice_bob"))
        assertNotNull(dao.getMessage("msg_in_10"))
        assertEquals("Hey from PythonAnywhere!", dao.getConversation("alice_bob")?.lastMessageText)
        assertEquals(1L, dao.getConversation("alice_bob")?.unreadCount)
    }

    @Test
    fun pollEventsAndHttpRejectionWorkCorrectly() = runBlocking {
        var httpCalled = false
        val httpGuardClient = RelayClient(httpClient = fakeClient(200, "{}") { httpCalled = true })
        assertTrue(httpGuardClient.checkHealth("http://SerikGlobalMaka.pythonanywhere.com").isFailure)
        assertFalse(httpCalled)

        val pollPayload = """
            {
              "events": [
                {
                  "cursor": 42,
                  "eventType": "message_created",
                  "chatId": "alice_bob",
                  "chatType": "DIRECT",
                  "messageId": "msg_42",
                  "payload": {
                    "senderId": "bob",
                    "senderName": "Bob",
                    "text": "Hi Alice",
                    "messageType": "TEXT",
                    "serverStatus": "SENT",
                    "createdAtMillis": 1735000001000
                  }
                }
              ],
              "nextCursor": 42,
              "resyncRequired": true
            }
        """.trimIndent()
        val pollClient = RelayClient(pollClient = fakeClient(200, pollPayload))
        val pollResult = pollClient.pollEvents(RelayConfig.DEFAULT_BASE_URL, "tok", cursor = 5L, timeoutSeconds = 10)
        assertTrue(pollResult is RelayPollResult.Ok)
        val ok = pollResult as RelayPollResult.Ok
        assertEquals(42L, ok.nextCursor)
        assertTrue(ok.resyncRequired)
        assertEquals("msg_42", ok.events.single().messageId)

        val dupSendClient = RelayClient(
            httpClient = fakeClient(
                200,
                """{"messageId":"msg_dup","serverStatus":"SENT","duplicateIgnored":true}""",
            ),
        )
        val dupOutcome = dupSendClient.sendMessage(RelayConfig.DEFAULT_BASE_URL, "tok", sampleOutboxItem(messageId = "msg_dup"))
        assertTrue(dupOutcome is RelaySendResult.Accepted)
        assertTrue((dupOutcome as RelaySendResult.Accepted).duplicateIgnored)
    }
}
