package com.example

import android.graphics.Bitmap
import android.util.Base64
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.common.NetworkMonitor
import com.example.core.storage.ChatMediaArchive
import com.example.data.attachment.AttachmentProcessor
import com.example.data.local.ConversationEntity
import com.example.data.local.GroupEntity
import com.example.data.local.GroupMemberEntity
import com.example.data.local.MakadonDao
import com.example.data.local.MakadonDatabase
import com.example.data.local.MessageEntity
import com.example.data.local.OfflineSyncEngine
import com.example.data.local.OutboxMessageEntity
import com.example.data.repository.ChatRepository
import com.example.data.repository.GroupRepository
import com.example.domain.model.ChatType
import com.example.domain.model.ReplyTarget
import com.google.firebase.firestore.FirebaseFirestoreException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MakadonLocalFirstTest {

    private lateinit var db: MakadonDatabase
    private lateinit var dao: MakadonDao

    @Before
    fun setup() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            MakadonDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        dao = db.dao()
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun conversationsFilterByAllDirectAndGroups() = runBlocking {
        val uid = "alice_1"
        dao.upsertConversations(
            listOf(
                ConversationEntity(
                    chatId = "alice_1_bob_2",
                    userId = uid,
                    chatType = ChatType.DIRECT.name,
                    peerId = "bob_2",
                    displayName = "Bob",
                    subtitle = "@bob",
                    lastMessageText = "Hi!",
                    lastMessageAtMillis = 2000L,
                    updatedAtMillis = 2000L,
                ),
                ConversationEntity(
                    chatId = "grp_team_1",
                    userId = uid,
                    chatType = ChatType.GROUP.name,
                    peerId = "grp_team_1",
                    displayName = "Team Alpha",
                    subtitle = "3 members",
                    memberCount = 3,
                    lastMessageText = "Sprint planning at 10",
                    lastMessageAtMillis = 3000L,
                    updatedAtMillis = 3000L,
                ),
                ConversationEntity(
                    chatId = "alice_1_carol_3",
                    userId = uid,
                    chatType = ChatType.DIRECT.name,
                    peerId = "carol_3",
                    displayName = "Carol",
                    subtitle = "@carol",
                    lastMessageText = "See you tomorrow",
                    lastMessageAtMillis = 1000L,
                    pinned = true,
                    updatedAtMillis = 1000L,
                ),
            )
        )

        val all = dao.observeAllConversations(uid).first()
        val direct = dao.observeConversationsByType(uid, ChatType.DIRECT.name).first()
        val groups = dao.observeConversationsByType(uid, ChatType.GROUP.name).first()

        assertEquals(3, all.size)
        assertEquals("alice_1_carol_3", all.first().chatId)
        assertEquals(2, direct.size)
        assertEquals(1, groups.size)
        assertEquals("grp_team_1", groups.first().chatId)
    }

    @Test
    fun messagesDeduplicateByUniqueMessageIdAndPaginateChronologically() = runBlocking {
        val chatId = "chat_dedup_1"
        val msg1 = MessageEntity(
            messageId = "msg_001",
            chatId = chatId,
            chatType = ChatType.DIRECT.name,
            senderId = "alice",
            receiverId = "bob",
            text = "First draft",
            messageType = "TEXT",
            serverStatus = "PENDING",
            localSyncState = "PENDING",
            createdAtMillis = 1000L,
            updatedAtMillis = 1000L,
        )
        val msg1Synced = msg1.copy(
            text = "First draft",
            serverStatus = "SENT",
            localSyncState = "SYNCED",
            updatedAtMillis = 1200L,
        )
        val msg2 = msg1.copy(
            messageId = "msg_002",
            text = "Second message",
            serverStatus = "SENT",
            localSyncState = "SYNCED",
            createdAtMillis = 2000L,
            updatedAtMillis = 2000L,
        )
        val msg3 = msg1.copy(
            messageId = "msg_003",
            text = "Third message",
            serverStatus = "READ",
            localSyncState = "SYNCED",
            createdAtMillis = 3000L,
            updatedAtMillis = 3000L,
        )

        dao.upsertMessage(msg1)
        dao.upsertMessages(listOf(msg1Synced, msg2, msg3))

        assertEquals(3, dao.countMessagesInChat(chatId))
        val synced = dao.getMessage("msg_001")
        assertNotNull(synced)
        assertEquals("SYNCED", synced?.localSyncState)
        assertEquals("SENT", synced?.serverStatus)

        val recentTwo = dao.observeRecentMessages(chatId, limit = 2).first()
        assertEquals(listOf("msg_002", "msg_003"), recentTwo.map { it.messageId })
        assertEquals("msg_001", dao.getOldestMessage(chatId)?.messageId)
    }

    @Test
    fun offlineOutboxQueuePreventsDuplicatesAndTracksLifecycle() = runBlocking {
        val item1 = OutboxMessageEntity(
            messageId = "out_001",
            chatId = "chat_1",
            chatType = ChatType.DIRECT.name,
            senderId = "alice",
            senderName = "Alice",
            peerId = "bob",
            peerDisplayName = "Bob",
            peerUsername = "bob",
            text = "Offline hello",
            messageType = "TEXT",
            createdAtMillis = 1000L,
            status = "PENDING",
        )
        val item2 = item1.copy(messageId = "out_002", text = "Follow up", createdAtMillis = 2000L)

        val firstInsert = dao.enqueueOutboxIfAbsent(item1)
        val dupInsert = dao.enqueueOutboxIfAbsent(item1.copy(text = "Should be ignored"))
        dao.enqueueOutboxIfAbsent(item2)

        assertTrue(firstInsert > 0L)
        assertEquals(-1L, dupInsert)
        assertEquals(2, dao.observePendingOutboxCount("alice").first())

        val fifo = dao.getPendingOutboxMessages()
        assertEquals(listOf("out_001", "out_002"), fifo.map { it.messageId })

        dao.updateOutboxStatus("out_001", "FAILED", 4, "No connection")
        assertEquals(1, dao.getPendingOutboxMessages().size)
        assertEquals(2, dao.getQueuedOutboxMessages().size)
        assertEquals("FAILED", dao.getOutboxMessage("out_001")?.status)

        dao.removeOutboxMessage("out_001")
        assertNull(dao.getOutboxMessage("out_001"))
    }

    @Test
    fun groupMetadataAndMembersReplaceTransactionOrdersAdminsFirst() = runBlocking {
        val groupId = "grp_alpha"
        dao.upsertGroup(
            GroupEntity(
                groupId = groupId,
                title = "Core Team",
                description = "Daily sync",
                createdBy = "alice",
                adminIdsCsv = "alice,carol",
                memberIdsCsv = "alice,bob,carol",
                createdAtMillis = 100L,
                updatedAtMillis = 200L,
            )
        )

        dao.replaceGroupMembers(
            groupId,
            listOf(
                GroupMemberEntity(groupId, "bob", "Bob", "bob", isAdmin = false),
                GroupMemberEntity(groupId, "carol", "Carol", "carol", isAdmin = true),
                GroupMemberEntity(groupId, "alice", "Alice", "alice", isAdmin = true),
            ),
        )

        val members = dao.observeGroupMembers(groupId).first()
        assertEquals(listOf("alice", "carol", "bob"), members.map { it.userId })

        dao.replaceGroupMembers(
            groupId,
            listOf(
                GroupMemberEntity(groupId, "alice", "Alice", "alice", isAdmin = true),
                GroupMemberEntity(groupId, "carol", "Carol", "carol", isAdmin = true),
            ),
        )
        val afterRemoval = dao.observeGroupMembers(groupId).first()
        assertEquals(2, afterRemoval.size)
        assertEquals(listOf("alice", "carol"), dao.observeGroup(groupId).first()?.adminIds())
    }

    @Test
    fun replyMetadataPersistsInRoomAndDispatchesToDirectAndGroupSenders() = runBlocking {
        val directMsgId = "msg_reply_direct_1"
        val groupMsgId = "msg_reply_group_1"

        val directOutbox = OutboxMessageEntity(
            messageId = directMsgId,
            chatId = "alice_bob",
            chatType = ChatType.DIRECT.name,
            senderId = "alice",
            senderName = "Alice",
            peerId = "bob",
            peerDisplayName = "Bob",
            peerUsername = "bob",
            text = "Yes, works for me!",
            replyToMessageId = "orig_d1",
            replyToSenderId = "bob",
            replyToSenderName = "Bob",
            replyToText = "Meet at 5?",
            replyToType = "TEXT",
            status = "PENDING",
        )
        val groupOutbox = OutboxMessageEntity(
            messageId = groupMsgId,
            chatId = "grp_1",
            chatType = ChatType.GROUP.name,
            senderId = "alice",
            senderName = "Alice",
            peerId = "grp_1",
            peerDisplayName = "Team",
            peerUsername = "group",
            text = "Great photo!",
            replyToMessageId = "orig_g1",
            replyToSenderId = "carol",
            replyToSenderName = "Carol",
            replyToText = "Photo",
            replyToType = "IMAGE",
            status = "PENDING",
        )

        dao.upsertMessage(
            MessageEntity(
                messageId = directMsgId,
                chatId = "alice_bob",
                chatType = ChatType.DIRECT.name,
                senderId = "alice",
                receiverId = "bob",
                text = directOutbox.text,
                localSyncState = "PENDING",
                serverStatus = "PENDING",
                replyToMessageId = "orig_d1",
                replyToSenderId = "bob",
                replyToSenderName = "Bob",
                replyToText = "Meet at 5?",
                replyToType = "TEXT",
                createdAtMillis = 1000L,
                updatedAtMillis = 1000L,
            )
        )
        dao.upsertMessage(
            MessageEntity(
                messageId = groupMsgId,
                chatId = "grp_1",
                chatType = ChatType.GROUP.name,
                senderId = "alice",
                text = groupOutbox.text,
                localSyncState = "PENDING",
                serverStatus = "PENDING",
                replyToMessageId = "orig_g1",
                replyToSenderId = "carol",
                replyToSenderName = "Carol",
                replyToText = "Photo",
                replyToType = "IMAGE",
                createdAtMillis = 2000L,
                updatedAtMillis = 2000L,
            )
        )
        dao.enqueueOutboxIfAbsent(directOutbox)
        dao.enqueueOutboxIfAbsent(groupOutbox)

        var capturedDirectReply: ReplyTarget? = null
        var capturedGroupReply: ReplyTarget? = null
        val engine = OfflineSyncEngine(
            dao = dao,
            chatRepository = dummyChatRepo(),
            groupRepository = dummyGroupRepo(),
            networkMonitor = NetworkMonitor(ApplicationProvider.getApplicationContext()),
            directSender = { _, _, reply ->
                capturedDirectReply = reply
                Result.success(Unit)
            },
            groupSender = { _, _, reply ->
                capturedGroupReply = reply
                Result.success(Unit)
            },
        )

        engine.flushPendingQueue()

        assertEquals("orig_d1", capturedDirectReply?.messageId)
        assertEquals("bob", capturedDirectReply?.senderId)
        assertEquals("Meet at 5?", capturedDirectReply?.previewText)
        assertEquals("TEXT", capturedDirectReply?.messageType)

        assertEquals("orig_g1", capturedGroupReply?.messageId)
        assertEquals("carol", capturedGroupReply?.senderId)
        assertEquals("Photo", capturedGroupReply?.previewText)
        assertEquals("IMAGE", capturedGroupReply?.messageType)

        assertEquals("SYNCED", dao.getMessage(directMsgId)?.localSyncState)
        assertEquals("SYNCED", dao.getMessage(groupMsgId)?.localSyncState)
        assertEquals("orig_d1", dao.getMessage(directMsgId)?.replyToMessageId)
        assertEquals("orig_g1", dao.getMessage(groupMsgId)?.replyToMessageId)
        assertNull(dao.getOutboxMessage(directMsgId))
        assertNull(dao.getOutboxMessage(groupMsgId))
    }

    @Test
    fun syncEngineRecoversStuckSendingAndDistinguishesTransientVsPermanentErrors() = runBlocking {
        dao.upsertMessage(
            MessageEntity(
                messageId = "m_stuck",
                chatId = "chat_err",
                chatType = ChatType.DIRECT.name,
                senderId = "alice",
                receiverId = "bob",
                text = "Was interrupted",
                serverStatus = "SENDING",
                localSyncState = "SENDING",
            )
        )
        dao.enqueueOutboxIfAbsent(
            OutboxMessageEntity(
                messageId = "m_stuck",
                chatId = "chat_err",
                chatType = ChatType.DIRECT.name,
                senderId = "alice",
                senderName = "Alice",
                peerId = "bob",
                peerDisplayName = "Bob",
                peerUsername = "bob",
                text = "Was interrupted",
                status = "SENDING",
            )
        )
        dao.resetStuckSendingMessages()
        assertEquals("PENDING", dao.getOutboxMessage("m_stuck")?.status)
        assertEquals("PENDING", dao.getMessage("m_stuck")?.localSyncState)

        // Transient error containing the word "invalid" stays PENDING for auto-retry
        val transientEngine = OfflineSyncEngine(
            dao = dao,
            chatRepository = dummyChatRepo(),
            groupRepository = dummyGroupRepo(),
            networkMonitor = NetworkMonitor(ApplicationProvider.getApplicationContext()),
            directSender = { _, _, _ -> Result.failure(RuntimeException("Temporary invalid gateway state")) },
        )
        transientEngine.flushPendingQueue()
        assertEquals("PENDING", dao.getOutboxMessage("m_stuck")?.status)
        assertEquals("PENDING", dao.getMessage("m_stuck")?.localSyncState)
        assertTrue(dao.getMessage("m_stuck")?.lastError?.startsWith("[FIRESTORE_SEND/") == true)

        // Real Firestore PERMISSION_DENIED marks FAILED immediately
        val deniedEngine = OfflineSyncEngine(
            dao = dao,
            chatRepository = dummyChatRepo(),
            groupRepository = dummyGroupRepo(),
            networkMonitor = NetworkMonitor(ApplicationProvider.getApplicationContext()),
            groupSender = { _, _, _ ->
                Result.failure(
                    FirebaseFirestoreException(
                        "Denied",
                        FirebaseFirestoreException.Code.PERMISSION_DENIED,
                    )
                )
            },
        )
        dao.upsertMessage(
            MessageEntity(
                messageId = "m_denied",
                chatId = "grp_err",
                chatType = ChatType.GROUP.name,
                senderId = "alice",
                text = "Not a member",
                serverStatus = "PENDING",
                localSyncState = "PENDING",
            )
        )
        dao.enqueueOutboxIfAbsent(
            OutboxMessageEntity(
                messageId = "m_denied",
                chatId = "grp_err",
                chatType = ChatType.GROUP.name,
                senderId = "alice",
                senderName = "Alice",
                peerId = "grp_err",
                peerDisplayName = "Team",
                peerUsername = "group",
                text = "Not a member",
                status = "PENDING",
            )
        )
        deniedEngine.retryMessage("m_denied")
        assertEquals("FAILED", dao.getOutboxMessage("m_denied")?.status)
        assertEquals("FAILED", dao.getMessage("m_denied")?.localSyncState)
        assertTrue(dao.getMessage("m_denied")?.lastError?.contains("PERMISSION_DENIED") == true)
    }

    @Test
    fun chatMediaArchiveRoundTripsConversationsMessagesAndSanitizesPaths() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val archive = ChatMediaArchive(context)
        val uid = "alice/../evil"
        val chatId = "chat_alice/bob..1"

        val sampleBmp = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val baos = ByteArrayOutputStream()
        sampleBmp.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        val thumbBase64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        sampleBmp.recycle()

        val conv = ConversationEntity(
            chatId = chatId,
            userId = uid,
            chatType = ChatType.DIRECT.name,
            peerId = "bob",
            displayName = "Bob",
            subtitle = "@bob",
            lastMessageText = "Old archived message",
            lastMessageAtMillis = 5000L,
            updatedAtMillis = 5000L,
        )
        val msg = MessageEntity(
            messageId = "msg_arch_1",
            chatId = chatId,
            chatType = ChatType.DIRECT.name,
            senderId = "bob",
            senderName = "Bob",
            receiverId = uid,
            text = "Hello from archive",
            messageType = "IMAGE",
            serverStatus = "READ",
            localSyncState = "SYNCED",
            attachmentName = "receipt.jpg",
            attachmentMimeType = "image/jpeg",
            attachmentSizeBytes = baos.size().toLong(),
            attachmentThumbBase64 = thumbBase64,
            replyToMessageId = "orig_0",
            replyToSenderId = uid,
            replyToSenderName = "Alice",
            replyToText = "Send photo",
            replyToType = "TEXT",
            createdAtMillis = 5000L,
            updatedAtMillis = 5000L,
        )

        // Stage a file and adopt into media/
        val staged = File(context.cacheDir, "test_report.pdf").apply { writeText("PDF-DATA") }
        val adopted = archive.adoptStagedFile(uid, "msg_file_1", "../../report?.pdf", staged.absolutePath)
        assertTrue(adopted.isSuccess)
        val foundFile = archive.findLocalMediaFile(uid, "msg_file_1", "../../report?.pdf", isImage = false)
        assertNotNull(foundFile)
        assertEquals("PDF-DATA", foundFile?.readText())

        archive.saveConversationsNow(uid, listOf(conv))
        archive.saveChatNow(uid, chatId, listOf(msg))

        // Restore into a fresh Room DB (empty table)
        val restoredConvs = archive.loadArchivedConversations(uid)
        val restoredMsgs = archive.loadArchivedChatMessages(uid, chatId)
        assertEquals(1, restoredConvs.size)
        assertEquals(1, restoredMsgs.size)
        dao.insertConversationsIfAbsent(restoredConvs)
        dao.insertMessagesIfAbsent(restoredMsgs)

        assertEquals("Old archived message", dao.getConversation(chatId)?.lastMessageText)
        val savedMsg = dao.getMessage("msg_arch_1")
        assertNotNull(savedMsg)
        assertEquals("Hello from archive", savedMsg?.text)
        assertEquals("orig_0", savedMsg?.replyToMessageId)
        assertNotNull(archive.findLocalMediaFile(uid, "msg_arch_1", "receipt.jpg", isImage = true))

        // Ensure sanitization never escapes path
        val safeSeg = ChatMediaArchive.sanitizeSegment("../../etc/passwd", "fallback")
        assertTrue(!safeSeg.contains("..") && !safeSeg.contains("/") && !safeSeg.contains("\\"))
    }

    @Test
    fun atomicOutgoingEnqueueAndBatchedOutboxIdsWork() = runBlocking {
        val msg = MessageEntity(
            messageId = "msg_fast_1",
            chatId = "alice_bob",
            chatType = ChatType.DIRECT.name,
            senderId = "alice",
            receiverId = "bob",
            text = "Fast send",
            serverStatus = "PENDING",
            localSyncState = "PENDING",
            createdAtMillis = 9000L,
            updatedAtMillis = 9000L,
        )
        val outbox = OutboxMessageEntity(
            messageId = "msg_fast_1",
            chatId = "alice_bob",
            chatType = ChatType.DIRECT.name,
            senderId = "alice",
            senderName = "Alice",
            peerId = "bob",
            peerDisplayName = "Bob",
            peerUsername = "bob",
            text = "Fast send",
            createdAtMillis = 9000L,
            status = "PENDING",
        )
        dao.enqueueOutgoingAtomic(
            message = msg,
            outbox = outbox,
            chatId = "alice_bob",
            userId = "alice",
            chatType = ChatType.DIRECT.name,
            peerId = "bob",
            displayName = "Bob",
            subtitle = "@bob",
            photoUrl = "",
            preview = "Fast send",
            senderId = "alice",
            senderName = "Alice",
            messageType = "TEXT",
            status = "PENDING",
            now = 9000L,
        )

        assertEquals(listOf("msg_fast_1"), dao.getOutboxMessageIdsForChat("alice_bob"))
        assertEquals("Fast send", dao.getConversation("alice_bob")?.lastMessageText)
        assertEquals("PENDING", dao.getMessage("msg_fast_1")?.localSyncState)
        assertEquals(1, dao.getAllConversationsForUser("alice").size)
        assertEquals(1, dao.getAllMessagesForChat("alice_bob").size)
    }

    @Test
    fun attachmentProcessorCachesDecodedThumbnail() {
        AttachmentProcessor.clearCacheForTests()
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val processor = AttachmentProcessor(context)
        val bmp = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val baos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        val encoded = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        bmp.recycle()

        assertNull(processor.getCachedThumbnail(encoded))
        val decoded = processor.decodeThumbnail(encoded)
        assertNotNull(decoded)
        val cached = processor.getCachedThumbnail(encoded)
        assertNotNull(cached)
        assertTrue(decoded === cached)
    }

    private fun dummyChatRepo(): ChatRepository = unsafeStub()
    private fun dummyGroupRepo(): GroupRepository = unsafeStub()

    @Suppress("UNCHECKED_CAST")
    private inline fun <reified T> unsafeStub(): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, T::class.java) as T
    }
}
