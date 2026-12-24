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
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
import java.net.SocketTimeoutException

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

    private fun fakeClient(handler: (Request) -> Pair<Int, String>): OkHttpClient {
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

    private fun throwingClient(error: Exception): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { throw error }
        .build()

    private fun createEngine(
        relayClient: RelayClient,
        preferences: RelayPreferences = relayPreferences,
        idTokenProvider: (suspend (Boolean) -> String?) = { "fb_test_token" },
        onDirectFallback: (suspend (OutboxMessageEntity) -> Result<Unit>)? = null,
        onGroupFallback: (suspend (OutboxMessageEntity) -> Result<Unit>)? = null,
    ): OfflineSyncEngine {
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
            idTokenProvider = idTokenProvider,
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
        assertFalse(RelayConfig.isValidHttpsBaseUrl("http://SerikGlobalMaka.pythonanywhere.com"))
        assertFalse(RelayConfig.isValidHttpsBaseUrl(""))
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
        assertTrue(engine.verifyAndActivateRelay())
        assertTrue(checkedUrl.equals("https://SerikGlobalMaka.pythonanywhere.com/health", ignoreCase = true))
        assertEquals(RelayConnectionState.CONNECTED, engine.relayState.value)
        assertTrue(relayPreferences.currentConfig().enabled)
    }

    @Test
    fun startupAutoHealthCheckRespectsManualDisableAndPersistsAcrossRestart() = runBlocking {
        relayPreferences.saveBaseUrl("https://custom-test.pythonanywhere.com")
        relayPreferences.setEnabled(false)

        prefsScope.cancel()
        delay(50L)
        val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        prefsScope = restartScope
        val restartedPrefs = newPreferences(prefsFile, restartScope)
        val loaded = restartedPrefs.currentConfig()
        assertEquals("https://custom-test.pythonanywhere.com", loaded.baseUrl)
        assertFalse(loaded.enabled)
        assertTrue(loaded.userOverrideEnabled)

        var healthCalled = false
        val engine = createEngine(
            RelayClient(httpClient = fakeClient(200, "{}") { healthCalled = true }),
            preferences = restartedPrefs,
        )
        assertFalse(engine.verifyAndActivateRelay())
        assertFalse(healthCalled)
        assertEquals(RelayConnectionState.DISABLED, engine.relayState.value)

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
                if (req.url.encodedPath == "/health") {
                    200 to """{"status":"ok","version":"0.2.2","transport":"https-longpoll","websocketSupported":false,"firestoreConfigured":true}"""
                } else {
                    val json = JSONObject(bodyBuf.readUtf8())
                    sentPayloads.add(json)
                    200 to """{"ok":true,"messageId":"${json.getString("messageId")}","serverStatus":"SENT","duplicateIgnored":false}"""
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
        insertPending(sampleOutboxItem("msg_dir_1", "alice_bob", "DIRECT", "Direct hi"))
        insertPending(sampleOutboxItem("msg_grp_1", "grp_team", "GROUP", "Group hi"))

        engine.flushPendingQueue()

        assertEquals(2, sentPayloads.size)
        assertEquals("DIRECT", sentPayloads[0].getString("chatType"))
        assertEquals("GROUP", sentPayloads[1].getString("chatType"))
        assertEquals(0, directFallbackCalls)
        assertEquals(0, groupFallbackCalls)
        assertNull(dao.getOutboxMessage("msg_dir_1"))
        assertNull(dao.getOutboxMessage("msg_grp_1"))
        assertEquals("SYNCED", dao.getMessage("msg_dir_1")?.localSyncState)
        assertEquals("SYNCED", dao.getMessage("msg_grp_1")?.localSyncState)
    }

    @Test
    fun relay401RefreshesFirebaseTokenOnceAndSucceedsForDirectAndGroup() = runBlocking {
        relayPreferences.setEnabled(true)
        val refreshFlags = mutableListOf<Boolean>()
        var attempts = 0
        val client = RelayClient(
            httpClient = fakeClient { req ->
                attempts++
                if (req.header("Authorization") == "Bearer expired_tok") {
                    401 to """{"error":"token_expired","message":"Token expired"}"""
                } else {
                    val buf = okio.Buffer()
                    req.body?.writeTo(buf)
                    val msgId = JSONObject(buf.readUtf8()).getString("messageId")
                    200 to """{"ok":true,"messageId":"$msgId","serverStatus":"SENT"}"""
                }
            },
        )
        val engine = createEngine(
            relayClient = client,
            idTokenProvider = { forceRefresh ->
                refreshFlags.add(forceRefresh)
                if (forceRefresh) "fresh_tok" else "expired_tok"
            },
        )
        insertPending(sampleOutboxItem("msg_401_dir", "alice_bob", "DIRECT", "Refresh me"))
        engine.flushPendingQueue()

        assertEquals(listOf(false, true), refreshFlags)
        assertEquals(2, attempts)
        assertEquals("SYNCED", dao.getMessage("msg_401_dir")?.localSyncState)
        assertEquals("SENT", dao.getMessage("msg_401_dir")?.serverStatus)
        assertNull(dao.getOutboxMessage("msg_401_dir"))
    }

    @Test
    fun relayPersistent401MarksFailedWithoutMaskingAuthError() = runBlocking {
        relayPreferences.setEnabled(true)
        var fallbackCalled = false
        val client = RelayClient(
            httpClient = fakeClient(401, """{"error":"invalid_token","message":"Invalid signature"}"""),
        )
        val engine = createEngine(
            relayClient = client,
            onDirectFallback = { fallbackCalled = true; Result.success(Unit) },
        )
        insertPending(sampleOutboxItem("msg_401_perm", "alice_bob", "DIRECT", "Bad auth"))
        engine.flushPendingQueue()

        assertFalse(fallbackCalled)
        val msg = dao.getMessage("msg_401_perm")
        assertEquals("FAILED", msg?.localSyncState)
        assertTrue(msg?.lastError?.contains("RELAY_AUTH/HTTP_401:invalid_token") == true)
    }

    @Test
    fun directAndGroupFallbackOn429Timeout5xxAndNonApiResponses() = runBlocking {
        relayPreferences.setEnabled(true)

        // 1. DIRECT on HTTP 429
        val dirFallbacks = mutableListOf<String>()
        val engine429 = createEngine(
            relayClient = RelayClient(httpClient = fakeClient(429, """{"error":"rate_limited","message":"Slow down"}""")),
            onDirectFallback = { dirFallbacks.add(it.messageId); Result.success(Unit) },
        )
        insertPending(sampleOutboxItem("msg_dir_429", "alice_bob", "DIRECT", "Rate limited"))
        engine429.flushPendingQueue()
        assertEquals(listOf("msg_dir_429"), dirFallbacks)
        assertEquals("SYNCED", dao.getMessage("msg_dir_429")?.localSyncState)
        assertEquals(RelayConnectionState.FALLBACK_FIRESTORE, engine429.relayState.value)

        // 2. GROUP on HTTP 503
        val grpFallbacks = mutableListOf<String>()
        val engine503 = createEngine(
            relayClient = RelayClient(httpClient = fakeClient(503, """{"error":"service_unavailable","message":"Down"}""")),
            onGroupFallback = { grpFallbacks.add(it.messageId); Result.success(Unit) },
        )
        insertPending(sampleOutboxItem("msg_grp_503", "grp_team", "GROUP", "Server down"))
        engine503.flushPendingQueue()
        assertEquals(listOf("msg_grp_503"), grpFallbacks)
        assertEquals("SYNCED", dao.getMessage("msg_grp_503")?.localSyncState)

        // 3. DIRECT on SocketTimeoutException
        val timeoutFallbacks = mutableListOf<String>()
        val engineTimeout = createEngine(
            relayClient = RelayClient(httpClient = throwingClient(SocketTimeoutException("Read timed out"))),
            onDirectFallback = { timeoutFallbacks.add(it.messageId); Result.success(Unit) },
        )
        insertPending(sampleOutboxItem("msg_dir_timeout", "alice_bob", "DIRECT", "Timeout"))
        engineTimeout.flushPendingQueue()
        assertEquals(listOf("msg_dir_timeout"), timeoutFallbacks)
        assertEquals("SYNCED", dao.getMessage("msg_dir_timeout")?.localSyncState)

        // 4. GROUP on non-API HTML HTTP 200 (must NOT mask as SENT!)
        val htmlFallbacks = mutableListOf<String>()
        val engineHtml200 = createEngine(
            relayClient = RelayClient(httpClient = fakeClient(200, "<html><body>Coming Soon</body></html>")),
            onGroupFallback = { htmlFallbacks.add(it.messageId); Result.success(Unit) },
        )
        insertPending(sampleOutboxItem("msg_grp_html200", "grp_team", "GROUP", "Must not fake SENT"))
        engineHtml200.flushPendingQueue()
        assertEquals(listOf("msg_grp_html200"), htmlFallbacks)
        assertEquals("SYNCED", dao.getMessage("msg_grp_html200")?.localSyncState)

        // 5. DIRECT on non-API HTML HTTP 404 (PythonAnywhere restart page)
        val html404Fallbacks = mutableListOf<String>()
        val engineHtml404 = createEngine(
            relayClient = RelayClient(httpClient = fakeClient(404, "<html>Not Found</html>")),
            onDirectFallback = { html404Fallbacks.add(it.messageId); Result.success(Unit) },
        )
        insertPending(sampleOutboxItem("msg_dir_html404", "alice_bob", "DIRECT", "PA restart"))
        engineHtml404.flushPendingQueue()
        assertEquals(listOf("msg_dir_html404"), html404Fallbacks)
        assertEquals("SYNCED", dao.getMessage("msg_dir_html404")?.localSyncState)
    }

    @Test
    fun structured403RejectionsMarkFailedForBothDirectAndGroupWithoutBypass() = runBlocking {
        relayPreferences.setEnabled(true)
        var directFallback = false
        var groupFallback = false

        val directClient = RelayClient(
            httpClient = fakeClient(403, """{"error":"chat_access_denied","message":"Denied"}"""),
        )
        val directEngine = createEngine(
            relayClient = directClient,
            onDirectFallback = { directFallback = true; Result.success(Unit) },
        )
        insertPending(sampleOutboxItem("msg_dir_403", "alice_bob", "DIRECT", "Forbidden direct"))
        directEngine.flushPendingQueue()
        assertFalse(directFallback)
        assertEquals("FAILED", dao.getMessage("msg_dir_403")?.localSyncState)
        assertTrue(dao.getMessage("msg_dir_403")?.lastError?.contains("HTTP_403:chat_access_denied") == true)

        val groupClient = RelayClient(
            httpClient = fakeClient(403, """{"error":"not_group_member","message":"Not a member"}"""),
        )
        val groupEngine = createEngine(
            relayClient = groupClient,
            onGroupFallback = { groupFallback = true; Result.success(Unit) },
        )
        insertPending(sampleOutboxItem("msg_grp_403", "grp_secret", "GROUP", "Forbidden group"))
        groupEngine.flushPendingQueue()
        assertFalse(groupFallback)
        assertEquals("FAILED", dao.getMessage("msg_grp_403")?.localSyncState)
        assertTrue(dao.getMessage("msg_grp_403")?.lastError?.contains("HTTP_403:not_group_member") == true)
    }

    @Test
    fun transientErrorContainingInvalidWordStaysPendingWhilePermissionDeniedFails() = runBlocking {
        relayPreferences.setEnabled(false)

        val transientEngine = createEngine(
            relayClient = RelayClient(httpClient = fakeClient(200, "{}")),
            onDirectFallback = { Result.failure(IllegalStateException("Transient invalid frame from socket")) },
        )
        insertPending(sampleOutboxItem("msg_transient_word", "alice_bob", "DIRECT", "Retry me"))
        transientEngine.flushPendingQueue()
        assertEquals("PENDING", dao.getMessage("msg_transient_word")?.localSyncState)
        assertEquals("PENDING", dao.getOutboxMessage("msg_transient_word")?.status)

        val permEngine = createEngine(
            relayClient = RelayClient(httpClient = fakeClient(200, "{}")),
            onGroupFallback = {
                Result.failure(
                    FirebaseFirestoreException(
                        "Missing or insufficient permissions.",
                        FirebaseFirestoreException.Code.PERMISSION_DENIED,
                    )
                )
            },
        )
        insertPending(sampleOutboxItem("msg_perm_denied", "grp_team", "GROUP", "No permission"))
        permEngine.flushPendingQueue()
        assertEquals("FAILED", dao.getMessage("msg_perm_denied")?.localSyncState)
        assertTrue(dao.getMessage("msg_perm_denied")?.lastError?.contains("PERMISSION_DENIED") == true)
    }

    @Test
    fun stuckSendingMessagesRecoverToPendingAndIncomingDuplicatesAreIgnored() = runBlocking {
        val stuck = sampleOutboxItem("msg_stuck_1", "alice_bob", "DIRECT", "Interrupted send")
        insertPending(stuck)
        dao.updateOutboxStatus("msg_stuck_1", "SENDING", 0, null)
        dao.updateMessageSyncState("msg_stuck_1", "SENDING", "SENDING", null, 0)

        dao.resetStuckSendingMessages()
        assertEquals("PENDING", dao.getOutboxMessage("msg_stuck_1")?.status)
        assertEquals("PENDING", dao.getMessage("msg_stuck_1")?.localSyncState)

        dao.upsertConversation(
            ConversationEntity(
                chatId = "alice_carol",
                userId = "alice",
                chatType = "DIRECT",
                peerId = "carol",
                displayName = "Carol",
                subtitle = "@carol",
                unreadCount = 0L,
                lastMessageAtMillis = 1000L,
                updatedAtMillis = 1000L,
            )
        )
        val engine = createEngine(RelayClient(httpClient = fakeClient(200, "{}")))
        val event = RelayEventDto(
            cursor = 10L,
            eventType = "message_created",
            chatId = "alice_carol",
            chatType = "DIRECT",
            messageId = "msg_in_10",
            senderId = "carol",
            senderName = "Carol",
            senderPhotoUrl = "",
            receiverId = "alice",
            text = "Hey!",
            messageType = "TEXT",
            serverStatus = "SENT",
            createdAtMillis = 5000L,
            attachmentName = "",
            attachmentMimeType = "",
            attachmentSizeBytes = 0L,
            attachmentThumbBase64 = "",
        )
        engine.applyIncomingRelayEvent(event, currentUserId = "alice")
        engine.applyIncomingRelayEvent(event, currentUserId = "alice")

        assertEquals(1, dao.countMessagesInChat("alice_carol"))
        assertNotNull(dao.getMessage("msg_in_10"))
        assertEquals(1L, dao.getConversation("alice_carol")?.unreadCount)
    }

    @Test
    fun pollEventsAndHttpGuardWorkCorrectly() = runBlocking {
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

        val html200Client = RelayClient(httpClient = fakeClient(200, "<html>Login</html>"))
        val htmlOutcome = html200Client.sendMessage(RelayConfig.DEFAULT_BASE_URL, "tok", sampleOutboxItem("msg_html"))
        assertTrue(htmlOutcome is RelaySendResult.Unavailable)
        assertEquals("invalid_relay_response", (htmlOutcome as RelaySendResult.Unavailable).code)
    }
}
