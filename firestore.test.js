const {
  initializeTestEnvironment,
  assertFails,
  assertSucceeds,
} = require("@firebase/rules-unit-testing");
const { test, before, after, beforeEach } = require("node:test");
const fs = require("node:fs");

let testEnv;
const PROJECT_ID = process.env.GCP_PROJECT || "demo-no-project";
const ALICE_UID = "alice_uid_001";
const BOB_UID = "bob_uid_002";
const CAROL_UID = "carol_uid_003";
const EVE_UID = "eve_uid_004";
const CHAT_ID = [ALICE_UID, BOB_UID].sort().join("_");
const GROUP_ID = "grp_team_alpha_001";
const PARTICIPANTS = [ALICE_UID, BOB_UID].sort();

const [emulatorHost, emulatorPortStr] = (
  process.env.FIRESTORE_EMULATOR_HOST || "127.0.0.1:8085"
).split(":");
const emulatorPort = parseInt(emulatorPortStr, 10);

const pastTs = (msAgo = 2000) => new Date(Date.now() - msAgo);
const futureTs = () => new Date(Date.now() + 60000);

before(async () => {
  const rules = fs.readFileSync("./firestore.rules", "utf8");
  testEnv = await initializeTestEnvironment({
    projectId: PROJECT_ID,
    firestore: {
      rules,
      host: emulatorHost,
      port: emulatorPort,
    },
  });
});

after(async () => {
  if (testEnv) {
    await testEnv.cleanup();
  }
});

beforeEach(async () => {
  if (testEnv) {
    await testEnv.clearFirestore();
  }
});

test("Unauthenticated users are denied across all collections", async () => {
  const db = testEnv.unauthenticatedContext().firestore();
  await assertFails(db.collection("users").doc(ALICE_UID).get());
  await assertFails(db.collection("publicProfiles").where("discoverable", "==", true).get());
  await assertFails(db.collection("chats").where("participantIds", "array-contains", ALICE_UID).get());
  await assertFails(db.collection("chats").doc(CHAT_ID).collection("messages").get());
  await assertFails(db.collection("groups").doc(GROUP_ID).get());
  await assertFails(db.collection("groups").doc(GROUP_ID).collection("messages").get());
  await assertFails(db.collection("userChats").doc(ALICE_UID).collection("conversations").get());
});

test("Private users/{uid} enforces strict PII isolation", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = pastTs();

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).set({
      userId: ALICE_UID,
      email: "alice@example.com",
      notificationsEnabled: true,
      readReceiptsEnabled: true,
      showOnlineStatus: true,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertFails(bobDb.collection("users").doc(ALICE_UID).get());
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).update({
      notificationsEnabled: false,
      updatedAt: pastTs(500),
    })
  );
  await assertFails(
    aliceDb.collection("users").doc(ALICE_UID).update({
      notificationsEnabled: false,
      updatedAt: futureTs(),
    })
  );
  await assertFails(aliceDb.collection("users").get());
});

test("Public profiles support discoverable search and block cross-user edits", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = pastTs();

  await assertSucceeds(
    aliceDb.collection("publicProfiles").doc(ALICE_UID).set({
      userId: ALICE_UID,
      username: "alice_mkd",
      usernameLower: "alice_mkd",
      displayName: "Alice",
      displayNameLower: "alice",
      bio: "Hello Makadon",
      online: true,
      discoverable: true,
      lastSeen: ts,
      createdAt: ts,
      updatedAt: ts,
    })
  );

  await assertSucceeds(
    bobDb.collection("publicProfiles").where("discoverable", "==", true).get()
  );
  await assertFails(bobDb.collection("publicProfiles").get());
  await assertFails(
    bobDb.collection("publicProfiles").doc(ALICE_UID).update({
      displayName: "Hijacked",
      displayNameLower: "hijacked",
      updatedAt: pastTs(500),
    })
  );
  await assertFails(
    aliceDb.collection("publicProfiles").doc(ALICE_UID).update({
      isAdmin: true,
      updatedAt: pastTs(500),
    })
  );
});

test("Atomic direct chat + message + userChats batch works for participants and blocks outsiders", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const eveDb = testEnv.authenticatedContext(EVE_UID).firestore();
  const ts = pastTs(3000);

  const batch = aliceDb.batch();
  const chatRef = aliceDb.collection("chats").doc(CHAT_ID);
  const msgRef = chatRef.collection("messages").doc("msg_001");
  const aliceInboxRef = aliceDb.collection("userChats").doc(ALICE_UID).collection("conversations").doc(CHAT_ID);
  const bobInboxRef = aliceDb.collection("userChats").doc(BOB_UID).collection("conversations").doc(CHAT_ID);

  batch.set(chatRef, {
    participantIds: PARTICIPANTS,
    createdBy: ALICE_UID,
    lastMessageId: "msg_001",
    lastMessageText: "Hey Bob!",
    lastMessageSenderId: ALICE_UID,
    lastMessageType: "TEXT",
    lastMessageStatus: "SENT",
    lastMessageAt: ts,
    createdAt: ts,
    updatedAt: ts,
  });

  batch.set(msgRef, {
    chatId: CHAT_ID,
    participantIds: PARTICIPANTS,
    senderId: ALICE_UID,
    receiverId: BOB_UID,
    text: "Hey Bob!",
    messageType: "TEXT",
    status: "SENT",
    edited: false,
    deleted: false,
    createdAt: ts,
    updatedAt: ts,
  });

  batch.set(aliceInboxRef, {
    userId: ALICE_UID,
    peerId: BOB_UID,
    peerDisplayName: "Bob",
    peerUsername: "bob_mkd",
    lastMessageText: "Hey Bob!",
    lastMessageSenderId: ALICE_UID,
    lastMessageType: "TEXT",
    lastMessageStatus: "SENT",
    lastMessageAt: ts,
    unreadCount: 0,
    muted: false,
    pinned: false,
    updatedAt: ts,
  });

  batch.set(bobInboxRef, {
    userId: BOB_UID,
    peerId: ALICE_UID,
    peerDisplayName: "Alice",
    peerUsername: "alice_mkd",
    lastMessageText: "Hey Bob!",
    lastMessageSenderId: ALICE_UID,
    lastMessageType: "TEXT",
    lastMessageStatus: "SENT",
    lastMessageAt: ts,
    unreadCount: 1,
    muted: false,
    pinned: false,
    updatedAt: ts,
  });

  await assertSucceeds(batch.commit());

  await assertSucceeds(
    bobDb.collection("chats").doc(CHAT_ID).collection("messages")
      .where("participantIds", "array-contains", BOB_UID)
      .get()
  );
  await assertSucceeds(
    bobDb.collection("userChats").doc(BOB_UID).collection("conversations").get()
  );

  await assertFails(eveDb.collection("chats").doc(CHAT_ID).get());
  await assertFails(eveDb.collection("chats").doc(CHAT_ID).collection("messages").doc("msg_001").get());
  await assertFails(eveDb.collection("chats").doc(CHAT_ID).collection("messages").get());
  await assertFails(
    eveDb.collection("chats").doc(CHAT_ID).collection("messages")
      .where("participantIds", "array-contains", ALICE_UID)
      .get()
  );
  const eveSelfSnap = await assertSucceeds(
    eveDb.collection("chats").doc(CHAT_ID).collection("messages")
      .where("participantIds", "array-contains", EVE_UID)
      .get()
  );
  if (eveSelfSnap.size !== 0) {
    throw new Error(`Expected 0 docs for Eve, got ${eveSelfSnap.size}`);
  }
  await assertFails(eveDb.collection("userChats").doc(BOB_UID).collection("conversations").get());

  // Read receipt allowed for recipient
  await assertSucceeds(
    bobDb.collection("chats").doc(CHAT_ID).collection("messages").doc("msg_001").update({
      status: "READ",
      deliveredAt: pastTs(1000),
      readAt: pastTs(500),
      updatedAt: pastTs(500),
    })
  );

  // Tamper blocked
  await assertFails(
    bobDb.collection("chats").doc(CHAT_ID).collection("messages").doc("msg_001").update({
      text: "Tampered",
      edited: true,
      updatedAt: pastTs(400),
    })
  );

  // Edit + terminal soft-delete lock
  await assertSucceeds(
    aliceDb.collection("chats").doc(CHAT_ID).collection("messages").doc("msg_001").update({
      text: "Hey Bob! (updated)",
      edited: true,
      editedAt: pastTs(300),
      updatedAt: pastTs(300),
    })
  );
  await assertSucceeds(
    aliceDb.collection("chats").doc(CHAT_ID).collection("messages").doc("msg_001").update({
      text: "Message deleted",
      deleted: true,
      attachmentThumbBase64: "",
      attachmentUrl: "",
      updatedAt: pastTs(200),
    })
  );
  await assertFails(
    aliceDb.collection("chats").doc(CHAT_ID).collection("messages").doc("msg_001").update({
      text: "Restore attempt",
      edited: true,
      updatedAt: pastTs(100),
    })
  );
});

test("Group creation batch, messaging, edit/delete, and outsider denial work securely", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const eveDb = testEnv.authenticatedContext(EVE_UID).firestore();
  const ts = pastTs(4000);

  const createBatch = aliceDb.batch();
  const groupRef = aliceDb.collection("groups").doc(GROUP_ID);
  createBatch.set(groupRef, {
    title: "Team Alpha",
    description: "Product launch crew",
    createdBy: ALICE_UID,
    adminIds: [ALICE_UID],
    memberIds: [ALICE_UID, BOB_UID],
    lastMessageText: "Alice created this group",
    lastMessageSenderId: ALICE_UID,
    lastMessageSenderName: "Alice",
    lastMessageType: "TEXT",
    lastMessageStatus: "SENT",
    lastMessageAt: ts,
    createdAt: ts,
    updatedAt: ts,
  });

  for (const uid of [ALICE_UID, BOB_UID]) {
    const inboxRef = aliceDb.collection("userChats").doc(uid).collection("conversations").doc(GROUP_ID);
    createBatch.set(inboxRef, {
      userId: uid,
      chatType: "GROUP",
      peerId: GROUP_ID,
      peerDisplayName: "Team Alpha",
      peerUsername: "group",
      memberCount: 2,
      lastMessageText: "Alice created this group",
      lastMessageSenderId: ALICE_UID,
      lastMessageSenderName: "Alice",
      lastMessageType: "TEXT",
      lastMessageStatus: "SENT",
      lastMessageAt: ts,
      unreadCount: uid === ALICE_UID ? 0 : 1,
      muted: false,
      pinned: false,
      updatedAt: ts,
    });
  }

  await assertSucceeds(createBatch.commit());

  // Outsider Eve cannot read group doc or messages
  await assertFails(eveDb.collection("groups").doc(GROUP_ID).get());
  await assertFails(eveDb.collection("groups").doc(GROUP_ID).collection("messages").get());

  // Regular member Bob can send a group message & update preview
  const msgBatch = bobDb.batch();
  const msgRef = bobDb.collection("groups").doc(GROUP_ID).collection("messages").doc("gmsg_001");
  msgBatch.set(msgRef, {
    groupId: GROUP_ID,
    memberIds: [ALICE_UID, BOB_UID],
    senderId: BOB_UID,
    senderName: "Bob",
    text: "Hello Team Alpha!",
    messageType: "TEXT",
    status: "SENT",
    edited: false,
    deleted: false,
    createdAt: pastTs(2000),
    updatedAt: pastTs(2000),
  });
  msgBatch.update(bobDb.collection("groups").doc(GROUP_ID), {
    lastMessageId: "gmsg_001",
    lastMessageText: "Hello Team Alpha!",
    lastMessageSenderId: BOB_UID,
    lastMessageSenderName: "Bob",
    lastMessageType: "TEXT",
    lastMessageStatus: "SENT",
    lastMessageAt: pastTs(2000),
    updatedAt: pastTs(2000),
  });
  msgBatch.update(bobDb.collection("userChats").doc(ALICE_UID).collection("conversations").doc(GROUP_ID), {
    peerDisplayName: "Team Alpha",
    memberCount: 2,
    lastMessageText: "Hello Team Alpha!",
    lastMessageSenderId: BOB_UID,
    lastMessageSenderName: "Bob",
    lastMessageType: "TEXT",
    lastMessageStatus: "SENT",
    lastMessageAt: pastTs(2000),
    unreadCount: 1,
    updatedAt: pastTs(2000),
  });
  await assertSucceeds(msgBatch.commit());

  // Alice can read Bob's group message via participant query
  await assertSucceeds(
    aliceDb.collection("groups").doc(GROUP_ID).collection("messages")
      .where("memberIds", "array-contains", ALICE_UID)
      .get()
  );

  // Outsider Eve cannot send into group
  await assertFails(
    eveDb.collection("groups").doc(GROUP_ID).collection("messages").doc("gmsg_eve").set({
      groupId: GROUP_ID,
      memberIds: [ALICE_UID, BOB_UID],
      senderId: EVE_UID,
      senderName: "Eve",
      text: "Intruder!",
      messageType: "TEXT",
      status: "SENT",
      edited: false,
      deleted: false,
      createdAt: pastTs(1500),
      updatedAt: pastTs(1500),
    })
  );

  // Bob can edit and terminal soft-delete his own group message
  await assertSucceeds(
    bobDb.collection("groups").doc(GROUP_ID).collection("messages").doc("gmsg_001").update({
      text: "Hello Team Alpha! (edited)",
      edited: true,
      editedAt: pastTs(1000),
      updatedAt: pastTs(1000),
    })
  );
  await assertFails(
    aliceDb.collection("groups").doc(GROUP_ID).collection("messages").doc("gmsg_001").update({
      text: "Admin hijack text",
      edited: true,
      updatedAt: pastTs(900),
    })
  );
  await assertSucceeds(
    bobDb.collection("groups").doc(GROUP_ID).collection("messages").doc("gmsg_001").update({
      text: "Message deleted",
      deleted: true,
      attachmentThumbBase64: "",
      attachmentUrl: "",
      updatedAt: pastTs(800),
    })
  );
  await assertFails(
    bobDb.collection("groups").doc(GROUP_ID).collection("messages").doc("gmsg_001").update({
      text: "Resurrect",
      edited: true,
      updatedAt: pastTs(700),
    })
  );
});

test("Group admin permissions restrict metadata edits, add/remove, role transfer, and allow self-leave", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const carolDb = testEnv.authenticatedContext(CAROL_UID).firestore();
  const ts = pastTs(5000);

  await assertSucceeds(
    aliceDb.collection("groups").doc(GROUP_ID).set({
      title: "Core Devs",
      createdBy: ALICE_UID,
      adminIds: [ALICE_UID],
      memberIds: [ALICE_UID, BOB_UID],
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Non-admin Bob CANNOT rename group
  await assertFails(
    bobDb.collection("groups").doc(GROUP_ID).update({
      title: "Bob's Group",
      updatedAt: pastTs(3000),
    })
  );

  // Non-admin Bob CANNOT add Carol or promote himself
  await assertFails(
    bobDb.collection("groups").doc(GROUP_ID).update({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      adminIds: [ALICE_UID],
      updatedAt: pastTs(2900),
    })
  );
  await assertFails(
    bobDb.collection("groups").doc(GROUP_ID).update({
      memberIds: [ALICE_UID, BOB_UID],
      adminIds: [ALICE_UID, BOB_UID],
      updatedAt: pastTs(2800),
    })
  );

  // Non-admin Bob CANNOT delete the group
  await assertFails(bobDb.collection("groups").doc(GROUP_ID).delete());

  // Admin Alice CAN rename group
  await assertSucceeds(
    aliceDb.collection("groups").doc(GROUP_ID).update({
      title: "Core Engineers",
      description: "Architecture & mobile",
      updatedAt: pastTs(2500),
    })
  );

  // Admin Alice CAN add Carol and create Carol's inbox entry atomically
  const addBatch = aliceDb.batch();
  addBatch.update(aliceDb.collection("groups").doc(GROUP_ID), {
    memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
    adminIds: [ALICE_UID],
    updatedAt: pastTs(2000),
  });
  addBatch.set(aliceDb.collection("userChats").doc(CAROL_UID).collection("conversations").doc(GROUP_ID), {
    userId: CAROL_UID,
    chatType: "GROUP",
    peerId: GROUP_ID,
    peerDisplayName: "Core Engineers",
    peerUsername: "group",
    memberCount: 3,
    unreadCount: 1,
    muted: false,
    pinned: false,
    updatedAt: pastTs(2000),
  });
  await assertSucceeds(addBatch.commit());

  // Admin Alice CANNOT make non-member Eve an admin (invariant: memberIds.hasAll(adminIds))
  await assertFails(
    aliceDb.collection("groups").doc(GROUP_ID).update({
      memberIds: [ALICE_UID, BOB_UID, CAROL_UID],
      adminIds: [ALICE_UID, EVE_UID],
      updatedAt: pastTs(1800),
    })
  );

  // Regular member Bob CAN leave the group by removing ONLY himself
  const leaveBatch = bobDb.batch();
  leaveBatch.update(bobDb.collection("groups").doc(GROUP_ID), {
    memberIds: [ALICE_UID, CAROL_UID],
    adminIds: [ALICE_UID],
    updatedAt: pastTs(1500),
  });
  await assertSucceeds(leaveBatch.commit());

  // Carol is still a member, Bob is removed and can no longer read
  await assertSucceeds(carolDb.collection("groups").doc(GROUP_ID).get());
  await assertFails(bobDb.collection("groups").doc(GROUP_ID).get());

  // Admin Alice CAN transfer admin to Carol and remove Carol later
  await assertSucceeds(
    aliceDb.collection("groups").doc(GROUP_ID).update({
      memberIds: [ALICE_UID, CAROL_UID],
      adminIds: [CAROL_UID],
      updatedAt: pastTs(1000),
    })
  );

  // Alice (no longer admin) cannot edit title anymore
  await assertFails(
    aliceDb.collection("groups").doc(GROUP_ID).update({
      title: "Unauthorized rename",
      updatedAt: pastTs(800),
    })
  );

  // Carol (new admin) CAN remove Alice and delete Alice's inbox doc
  const removeBatch = carolDb.batch();
  removeBatch.update(carolDb.collection("groups").doc(GROUP_ID), {
    memberIds: [CAROL_UID],
    adminIds: [CAROL_UID],
    updatedAt: pastTs(500),
  });
  removeBatch.delete(
    carolDb.collection("userChats").doc(ALICE_UID).collection("conversations").doc(GROUP_ID)
  );
  await assertSucceeds(removeBatch.commit());
});

test("Contacts subcollection is strictly owner-only", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();

  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("contacts").doc(BOB_UID).set({
      peerId: BOB_UID,
      displayName: "Bob",
      username: "bob_mkd",
      addedAt: pastTs(),
    })
  );
  await assertSucceeds(
    aliceDb.collection("users").doc(ALICE_UID).collection("contacts").get()
  );
  await assertFails(
    bobDb.collection("users").doc(ALICE_UID).collection("contacts").get()
  );
});

test("Optional reply metadata is allowed on create and immutable on update for DIRECT and GROUP chats", async () => {
  const aliceDb = testEnv.authenticatedContext(ALICE_UID).firestore();
  const bobDb = testEnv.authenticatedContext(BOB_UID).firestore();
  const ts = pastTs(3000);

  // Direct chat setup + reply message
  const directBatch = aliceDb.batch();
  const chatRef = aliceDb.collection("chats").doc(CHAT_ID);
  directBatch.set(chatRef, {
    participantIds: PARTICIPANTS,
    createdBy: ALICE_UID,
    createdAt: ts,
    updatedAt: ts,
  });
  directBatch.set(chatRef.collection("messages").doc("reply_d1"), {
    chatId: CHAT_ID,
    participantIds: PARTICIPANTS,
    senderId: ALICE_UID,
    receiverId: BOB_UID,
    text: "Agreed, see you at 5!",
    messageType: "TEXT",
    status: "SENT",
    edited: false,
    deleted: false,
    replyToMessageId: "orig_d1",
    replyToSenderId: BOB_UID,
    replyToSenderName: "Bob",
    replyToText: "Can we meet at 5?",
    replyToType: "TEXT",
    createdAt: ts,
    updatedAt: ts,
  });
  await assertSucceeds(directBatch.commit());

  // Invalid replyToType rejected in DIRECT chat
  await assertFails(
    chatRef.collection("messages").doc("reply_d_bad").set({
      chatId: CHAT_ID,
      participantIds: PARTICIPANTS,
      senderId: ALICE_UID,
      receiverId: BOB_UID,
      text: "Bad type",
      messageType: "TEXT",
      status: "SENT",
      edited: false,
      deleted: false,
      replyToMessageId: "orig_d1",
      replyToType: "VOICE_INVALID",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Mutating replyToText on edit is denied
  await assertFails(
    chatRef.collection("messages").doc("reply_d1").update({
      text: "Edited text",
      replyToText: "Spoofed quote",
      edited: true,
      editedAt: pastTs(500),
      updatedAt: pastTs(500),
    })
  );

  // Group setup + reply message
  const groupBatch = aliceDb.batch();
  const groupRef = aliceDb.collection("groups").doc(GROUP_ID);
  groupBatch.set(groupRef, {
    title: "Reply Squad",
    createdBy: ALICE_UID,
    adminIds: [ALICE_UID],
    memberIds: [ALICE_UID, BOB_UID],
    createdAt: ts,
    updatedAt: ts,
  });
  groupBatch.set(groupRef.collection("messages").doc("reply_g1"), {
    groupId: GROUP_ID,
    memberIds: [ALICE_UID, BOB_UID],
    senderId: ALICE_UID,
    senderName: "Alice",
    text: "Nice shot!",
    messageType: "TEXT",
    status: "SENT",
    edited: false,
    deleted: false,
    replyToMessageId: "orig_g1",
    replyToSenderId: BOB_UID,
    replyToSenderName: "Bob",
    replyToText: "Photo",
    replyToType: "IMAGE",
    createdAt: ts,
    updatedAt: ts,
  });
  await assertSucceeds(groupBatch.commit());

  // Invalid replyToType rejected in GROUP chat
  await assertFails(
    bobDb.collection("groups").doc(GROUP_ID).collection("messages").doc("reply_g_bad").set({
      groupId: GROUP_ID,
      memberIds: [ALICE_UID, BOB_UID],
      senderId: BOB_UID,
      senderName: "Bob",
      text: "Bad type",
      messageType: "TEXT",
      status: "SENT",
      edited: false,
      deleted: false,
      replyToMessageId: "orig_g1",
      replyToType: "STICKER",
      createdAt: ts,
      updatedAt: ts,
    })
  );

  // Mutating reply metadata on group edit is denied
  await assertFails(
    aliceDb.collection("groups").doc(GROUP_ID).collection("messages").doc("reply_g1").update({
      text: "Edited group reply",
      replyToSenderName: "Spoofed",
      edited: true,
      editedAt: pastTs(500),
      updatedAt: pastTs(500),
    })
  );
});
