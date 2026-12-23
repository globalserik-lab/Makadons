package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.ConversationEntity
import com.example.data.local.GroupEntity
import com.example.data.local.GroupMemberEntity
import com.example.data.local.MakadonDao
import com.example.data.local.MakadonDatabase
import com.example.data.local.MessageEntity
import com.example.data.local.OutboxMessageEntity
import com.example.domain.model.ChatType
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
        // Pinned conversation comes first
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

        // Replace after removing Bob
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
}
