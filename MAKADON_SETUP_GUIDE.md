# MAKADON MESSENGER (v0.2.0) — Setup, Architecture & Build Guide

## 1. Architecture Overview (Local-First)
Makadon v0.2.0 is a native Android messenger built with **Kotlin, Jetpack Compose, Material 3, Room (SQLite), Cloud Firestore, and Google Sign-In (Credential Manager)**.

Package structure (`app/src/main/java/com/example/`):
- `core/common/` — `FirestoreErrorHandler`, `NetworkMonitor`, `NotificationHelper` (deep-links for Direct & Group chats), `TimeFormatters`
- `core/datastore/` — `ThemePreferences` (local theme mode & bubble density)
- `core/ui/components/` — `MakadonAvatar` (remote photo + Base64 group avatar thumbnails + group badge), `MessageStatusIcon` (`PENDING`/`SENDING`/`SENT`/`DELIVERED`/`READ`/`FAILED`), `EmptyStateView`
- `domain/model/` — Firestore-safe `@Keep @IgnoreExtraProperties` models (`PrivateUser`, `PublicProfile`, `ContactEntry`, `ChatSummary`, `ChatMessage`, `GroupDoc`, `GroupMessageDoc`, `UserConversation`, `ChatType`, `ChatFilter`)
- `data/local/` — Room Local-First database:
  - `Entities.kt` — `ConversationEntity`, `MessageEntity`, `GroupEntity`, `GroupMemberEntity`, `OutboxMessageEntity`
  - `MakadonDao.kt` — reactive `Flow` queries for conversations (All/Direct/Groups), paginated messages, group metadata/members, and durable FIFO outbox queue
  - `MakadonDatabase.kt` — singleton SQLite database (`makadon_local_v2.db`)
  - `OfflineSyncEngine.kt` — `Mutex`-guarded background outbox processor that drains FIFO on reconnect with retry cap and permanent-error detection
- `data/repository/` — `AuthRepository`, `UserRepository`, `ChatRepository` (Local-First), `GroupRepository` (Local-First + Firestore atomic batches)
- `data/attachment/` — `AttachmentProcessor` (zero-permission Photo Picker & SAF document reader)
- `features/` — `auth`, `chats` (filters + New Direct/Group bottom sheet), `chat` (redesigned grouped bubbles + scroll-to-bottom + group sender headers + pending/retry states), `groups` (`CreateGroupScreen`, `GroupInfoScreen`), `contacts`, `search`, `profile`, `settings`

> **Note:** Channels are intentionally NOT part of the database schema or UI.

## 2. Firestore Database Schema
Database ID is configured in `app/src/main/res/values/firebase_applet_config.xml` (`firestore_database_id`).
- `users/{userId}` — Private account metadata & settings (owner-only; stores `email`, notification/receipt preferences)
- `users/{userId}/contacts/{contactId}` — Owner-only saved contacts
- `publicProfiles/{userId}` — PII-free searchable profile (`username`, `displayName`, `bio`, `online`, `discoverable`, `lastSeen`)
- `chats/{chatId}` — Shared 1:1 conversation metadata keyed by sorted UID pair (`uidA_uidB`)
- `chats/{chatId}/messages/{messageId}` — Direct messages with denormalized `participantIds`, server timestamps, delivery/read timestamps, edit/soft-delete state, and compact attachment metadata
- `groups/{groupId}` — Group metadata (`title`, `description`, `avatarThumbBase64`, `createdBy`, `adminIds`, `memberIds`, last message preview)
- `groups/{groupId}/messages/{messageId}` — Group messages with denormalized `memberIds`, sender name/photo, edit/terminal soft-delete lock, and attachment metadata
- `userChats/{userId}/conversations/{chatId}` — Unified per-user inbox summary (`chatType`: `DIRECT` or `GROUP`) with unread counter, pin/mute flags, member count, sender name preview, and cached avatar thumbnail

## 3. Local-First & Offline Delivery Flow
1. On screen open, the UI observes **Room SQLite** immediately so cached chats, groups, and messages open with zero network delay and survive app restarts.
2. Only active screen listeners attach to Firestore and cancel automatically when leaving the screen.
3. Sending a message writes it to Room (`messages` + `outbox_messages`) with `localSyncState = "PENDING"` and displays **"Pending send"**.
4. `OfflineSyncEngine` automatically drains `outbox_messages` FIFO whenever `NetworkMonitor.isOnline` emits `true` (and on foreground resume), using unique `msg_<uuid>` IDs to prevent duplicate sends across retries.
5. Permanent failures (e.g., removed from group, permission denied) or exceeded auto-retries mark the message `FAILED` with a tappable **"Failed — tap to retry"** action.
6. Messages never display `DELIVERED` or `READ` prior to server confirmation.

## 4. Security Rules
See `firestore.rules` (and tests in `firestore.test.js`).
- Default-deny catch-all at root.
- Strict authentication check (`request.auth != null`) and PII isolation (`users/{uid}` owner-only).
- Direct chats restrict reads/writes to the two `participantIds`; soft-deleted messages enforce a terminal tombstone lock.
- Group chats enforce:
  - Only `memberIds` can read group metadata or read/send messages.
  - Only `adminIds` can edit group title/description/avatar, add/remove members, change roles, or delete a group.
  - `memberIds.hasAll(adminIds)` invariant enforced on every write.
  - Regular members can leave by removing **only themselves** from `memberIds`/`adminIds`.
  - Group message edits/deletes are restricted to the message sender with terminal tombstone lock.

## 5. Manual Firebase Console Setup (Not Auto-Provisioned)
Cloud Firestore and Google Sign-In are provisioned automatically in AI Studio. The following require manual configuration in the Firebase Console:

### Firebase App Check (Recommended Hardening)
- Register the Android app with **Play Integrity** under **Firebase Console → App Check**.
- Add `firebase-appcheck-playintegrity` to Gradle and initialize it before Firestore calls once Play Integrity SHA-256 fingerprints are registered.
- Enable **Enforce** mode on Firestore after verifying real device traffic.

### Background Push Notifications (FCM Server Dispatch)
- Enable **Firebase Cloud Messaging** in your Firebase Console project.
- To deliver push notifications when the app is closed/killed, deploy a trusted server or Cloud Function triggered on `chats/{chatId}/messages/{messageId}` and `groups/{groupId}/messages/{messageId}` creation that reads recipient FCM tokens and calls the Firebase Admin SDK.
- **Never** embed Firebase Admin service account credentials in the Android APK.
- **Billing note:** Firebase Cloud Functions triggers require the **Blaze (pay-as-you-go)** billing plan (with free-tier invocation quotas).
- While the app is running, Makadon displays local Android notifications with deep-linking to both Direct and Group chats (respecting `POST_NOTIFICATIONS` on Android 13+).

### Full-Size File & Video Attachments (Firebase Storage)
- Makadon currently embeds compact compressed JPEG previews in Firestore (well below the 1 MB document limit) plus file metadata.
- For arbitrary large files/videos, enable **Firebase Storage** in the Firebase Console, add `firebase-storage`, configure Storage Security Rules aligned with `chats/{chatId}` / `groups/{groupId}` members, and save download URLs to `attachmentUrl`.

## 6. Build & Test Instructions
```bash
# Run Room Local-First & unit tests (Robolectric)
./gradlew :app:testDebugUnitTest

# Run Firestore Security Rules tests (requires emulator on port 8085)
FIRESTORE_EMULATOR_HOST="127.0.0.1:8085" node --test firestore.test.js

# Build debug APK
./gradlew assembleDebug
```
Outputs:
- Standard Gradle output: `app/build/outputs/apk/debug/app-debug.apk`
- Deliverable copies: `.build-outputs/app-debug.apk` and `APK_DOWNLOAD/app-debug.apk`
