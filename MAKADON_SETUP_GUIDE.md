# MAKADON MESSENGER (v0.2.2) — Setup, Architecture & Build Guide

## 1. Architecture Overview (Local-First + Direct Cloud Firestore)
Makadon v0.2.2 is a native Android messenger built with **Kotlin, Jetpack Compose, Material 3, Room (SQLite), Cloud Firestore, and Google Sign-In (Credential Manager)**.

Package structure (`app/src/main/java/com/example/`):
- `core/common/` — `FirestoreErrorHandler`, `NetworkMonitor`, `NotificationHelper` (deep-links for Direct & Group chats), `TimeFormatters`
- `core/datastore/` — `ThemePreferences` (local theme mode & bubble density)
- `core/ui/components/` — `MakadonAvatar` (remote photo + Base64 group avatar thumbnails + group badge), `MessageStatusIcon` (`PENDING`/`SENDING`/`SENT`/`DELIVERED`/`READ`/`FAILED`), `EmptyStateView`
- `domain/model/` — Firestore-safe `@Keep @IgnoreExtraProperties` models (`PrivateUser`, `PublicProfile`, `ContactEntry`, `ChatSummary`, `ChatMessage`, `GroupDoc`, `GroupMessageDoc`, `ReplyTarget`, `UserConversation`, `ChatType`, `ChatFilter`)
- `data/local/` — Room Local-First database (v2 with `MIGRATION_1_2` for reply columns):
  - `Entities.kt` — `ConversationEntity`, `MessageEntity`, `GroupEntity`, `GroupMemberEntity`, `OutboxMessageEntity`
  - `MakadonDao.kt` — reactive `Flow` queries for conversations (All/Direct/Groups), paginated messages, group metadata/members, and durable FIFO outbox queue
  - `MakadonDatabase.kt` — singleton SQLite database (`makadon_local_v2.db`)
  - `OfflineSyncEngine.kt` — `Mutex`-guarded background outbox processor syncing directly to Cloud Firestore with bounded exponential backoff retries, startup recovery of stuck `SENDING` rows, and structured `MakadonSync` diagnostic logging
- `data/repository/` — `AuthRepository`, `UserRepository`, `ChatRepository` (Local-First + idempotent send + reply metadata), `GroupRepository` (Local-First + Firestore atomic batches + idempotent send + reply metadata)
- `data/attachment/` — `AttachmentProcessor` (zero-permission Photo Picker & SAF document reader)
- `features/` — `auth`, `chats` (filters + New Direct/Group bottom sheet), `chat` (grouped bubbles, reply composer bar, swipe-to-reply, long-press reply menu, tap-to-jump highlight, scroll-to-bottom), `groups` (`CreateGroupScreen`, `GroupInfoScreen`), `contacts`, `search`, `profile`, `settings`

> **Note:** Channels and PythonAnywhere relay are intentionally NOT part of this project.

## 2. Firestore Database Schema
Database ID is configured in `app/src/main/res/values/firebase_applet_config.xml` (`firestore_database_id`).
- `users/{userId}` — Private account metadata & settings (owner-only)
- `users/{userId}/contacts/{contactId}` — Owner-only saved contacts
- `publicProfiles/{userId}` — PII-free searchable profile
- `chats/{chatId}` — Shared 1:1 conversation metadata keyed by sorted UID pair (`uidA_uidB`)
- `chats/{chatId}/messages/{messageId}` — Direct messages with denormalized `participantIds`, optional immutable `replyTo*` quote fields, server timestamps, delivery/read timestamps, edit/soft-delete state, and compact attachment metadata
- `groups/{groupId}` — Group metadata (`title`, `description`, `avatarThumbBase64`, `createdBy`, `adminIds`, `memberIds`, last message preview)
- `groups/{groupId}/messages/{messageId}` — Group messages with denormalized `memberIds`, optional immutable `replyTo*` quote fields, sender name/photo, edit/terminal soft-delete lock, and attachment metadata
- `userChats/{userId}/conversations/{chatId}` — Unified per-user inbox summary (`chatType`: `DIRECT` or `GROUP`) with unread counter, pin/mute flags, member count, sender name preview, and cached avatar thumbnail

## 3. Build & Test Instructions
```bash
# Run Room Local-First, Reply & OfflineSyncEngine unit tests (Robolectric)
./gradlew :app:testDebugUnitTest

# Run Firestore Security Rules tests (requires emulator on port 8085)
FIRESTORE_EMULATOR_HOST="127.0.0.1:8085" node --test firestore.test.js

# Build debug APK
./gradlew assembleDebug
```
Outputs:
- Standard Gradle output: `app/build/outputs/apk/debug/app-debug.apk`
- Deliverable copies: `.build-outputs/app-debug.apk` and `APK_DOWNLOAD/app-debug.apk`
