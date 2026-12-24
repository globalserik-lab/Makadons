package com.example.core.storage

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.example.data.local.ConversationEntity
import com.example.data.local.MessageEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-user durable chat archive stored in app-specific external media storage:
 * `Android/media/<packageName>/Makadon/users/<uid>/`
 *
 * Requires zero runtime storage permissions on Android 8.0–16+.
 * Writes are atomic (temp file + rename), strictly path-sanitized, and debounced on IO
 * so archiving never blocks message sending or UI scrolling.
 */
class ChatMediaArchive(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingChatJobs = ConcurrentHashMap<String, Job>()
    @Volatile
    private var pendingIndexJob: Job? = null

    fun displayPath(): String = "Android/media/${context.packageName}/Makadon"

    private fun rootDir(): File {
        val base = context.externalMediaDirs.firstOrNull { it != null }
            ?: context.getExternalFilesDir(null)
            ?: context.filesDir
        return File(base, "Makadon").apply { if (!exists()) mkdirs() }
    }

    private fun userDir(userId: String): File {
        val safeUid = sanitizeSegment(userId, fallback = "user")
        val usersRoot = File(rootDir(), "users")
        val dir = safeChild(usersRoot, safeUid)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun chatsDir(userId: String): File =
        File(userDir(userId), "chats").apply { if (!exists()) mkdirs() }

    private fun mediaDir(userId: String): File =
        File(userDir(userId), "media").apply { if (!exists()) mkdirs() }

    private fun indexFile(userId: String): File =
        File(userDir(userId), "index.json")

    private fun chatFile(userId: String, chatId: String): File {
        val safeChat = sanitizeSegment(chatId, fallback = "chat")
        return safeChild(chatsDir(userId), "$safeChat.json")
    }

    fun mediaFileForFile(userId: String, messageId: String, originalName: String): File {
        val safeMsg = sanitizeSegment(messageId, fallback = "msg")
        val safeName = sanitizeFileName(originalName, fallback = "file")
        return safeChild(mediaDir(userId), "${safeMsg}_$safeName")
    }

    fun mediaFileForImage(userId: String, messageId: String): File {
        val safeMsg = sanitizeSegment(messageId, fallback = "img")
        return safeChild(mediaDir(userId), "$safeMsg.jpg")
    }

    /** Looks up a locally archived file copy (or image jpg) if it exists and is non-empty. */
    fun findLocalMediaFile(
        userId: String,
        messageId: String,
        originalName: String,
        isImage: Boolean,
    ): File? {
        if (userId.isBlank() || messageId.isBlank()) return null
        return runCatching {
            if (isImage) {
                val img = mediaFileForImage(userId, messageId)
                if (img.exists() && img.length() > 0L) img else null
            } else {
                val exact = mediaFileForFile(userId, messageId, originalName)
                if (exact.exists() && exact.length() > 0L) {
                    exact
                } else {
                    val safeMsg = sanitizeSegment(messageId, fallback = "msg")
                    val prefix = "${safeMsg}_"
                    mediaDir(userId).listFiles()?.firstOrNull {
                        it.isFile && it.name.startsWith(prefix) && it.length() > 0L
                    }
                }
            }
        }.getOrNull()
    }

    /** Copies a picked content URI into the per-user media archive so it can be downloaded later. */
    suspend fun copyUriToMedia(
        userId: String,
        messageId: String,
        fileName: String,
        uri: Uri,
        maxBytes: Long = MAX_ARCHIVED_FILE_BYTES,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val target = mediaFileForFile(userId, messageId, fileName)
            val tmp = File(target.parentFile, "${target.name}.tmp")
            var total = 0L
            val input = context.contentResolver.openInputStream(uri)
                ?: error("Unable to open selected file")
            input.use { stream ->
                FileOutputStream(tmp).use { out ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = stream.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > maxBytes) {
                            tmp.delete()
                            error("File exceeds 50 MB archive limit")
                        }
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                }
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            target
        }
    }

    /** Copies a staged local temp file into its permanent `media/<msgId>_<name>` slot. */
    suspend fun adoptStagedFile(
        userId: String,
        messageId: String,
        fileName: String,
        stagedPath: String,
    ): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            val source = File(stagedPath)
            require(source.exists() && source.isFile) { "Staged file missing" }
            val target = mediaFileForFile(userId, messageId, fileName)
            if (target.exists()) target.delete()
            if (!source.renameTo(target)) {
                source.copyTo(target, overwrite = true)
                source.delete()
            }
            target
        }
    }

    /** Saves an image preview JPEG from base64 into `media/<msgId>.jpg` if not already archived. */
    fun scheduleSaveImagePreview(userId: String, messageId: String, base64: String) {
        if (userId.isBlank() || messageId.isBlank() || base64.isBlank()) return
        scope.launch {
            runCatching {
                val target = mediaFileForImage(userId, messageId)
                if (target.exists() && target.length() > 0L) return@runCatching
                val bytes = Base64.decode(base64, Base64.DEFAULT)
                if (bytes.isNotEmpty()) {
                    atomicWriteBytes(target, bytes)
                }
            }.onFailure {
                Log.w(TAG, "Failed to archive image preview $messageId", it)
            }
        }
    }

    /** Debounced async archive of the user's conversation list index. */
    fun scheduleSaveConversations(userId: String, provider: suspend () -> List<ConversationEntity>) {
        if (userId.isBlank()) return
        pendingIndexJob?.cancel()
        pendingIndexJob = scope.launch {
            delay(SAVE_DEBOUNCE_MS)
            runCatching {
                val list = provider()
                saveConversationsNow(userId, list)
            }.onFailure {
                Log.w(TAG, "Failed to archive conversation index", it)
            }
        }
    }

    /** Debounced async archive of a specific chat's messages. */
    fun scheduleSaveChat(
        userId: String,
        chatId: String,
        provider: suspend () -> List<MessageEntity>,
    ) {
        if (userId.isBlank() || chatId.isBlank()) return
        val key = "$userId|$chatId"
        pendingChatJobs.remove(key)?.cancel()
        val job = scope.launch {
            try {
                delay(SAVE_DEBOUNCE_MS)
                runCatching {
                    val messages = provider()
                    saveChatNow(userId, chatId, messages)
                }.onFailure {
                    Log.w(TAG, "Failed to archive chat $chatId", it)
                }
            } finally {
                pendingChatJobs.remove(key)
            }
        }
        pendingChatJobs[key] = job
    }

    suspend fun saveConversationsNow(userId: String, conversations: List<ConversationEntity>) =
        withContext(Dispatchers.IO) {
            val array = JSONArray()
            conversations.forEach { conv ->
                array.put(
                    JSONObject().apply {
                        put("chatId", conv.chatId)
                        put("userId", conv.userId)
                        put("chatType", conv.chatType)
                        put("peerId", conv.peerId)
                        put("displayName", conv.displayName)
                        put("subtitle", conv.subtitle)
                        put("photoUrl", conv.photoUrl)
                        put("avatarThumbBase64", conv.avatarThumbBase64)
                        put("memberCount", conv.memberCount)
                        put("lastMessageText", conv.lastMessageText)
                        put("lastMessageSenderId", conv.lastMessageSenderId)
                        put("lastMessageSenderName", conv.lastMessageSenderName)
                        put("lastMessageType", conv.lastMessageType)
                        put("lastMessageStatus", conv.lastMessageStatus)
                        put("lastMessageAtMillis", conv.lastMessageAtMillis)
                        put("unreadCount", conv.unreadCount)
                        put("muted", conv.muted)
                        put("pinned", conv.pinned)
                        put("updatedAtMillis", conv.updatedAtMillis)
                    }
                )
            }
            val rootObj = JSONObject().apply {
                put("version", ARCHIVE_VERSION)
                put("savedAtMillis", System.currentTimeMillis())
                put("conversations", array)
            }
            atomicWriteText(indexFile(userId), rootObj.toString())
        }

    suspend fun saveChatNow(userId: String, chatId: String, messages: List<MessageEntity>) =
        withContext(Dispatchers.IO) {
            val array = JSONArray()
            messages.forEach { msg ->
                if (msg.messageType == "IMAGE" && msg.attachmentThumbBase64.isNotBlank() && !msg.deleted) {
                    val imgTarget = mediaFileForImage(userId, msg.messageId)
                    if (!imgTarget.exists()) {
                        runCatching {
                            val bytes = Base64.decode(msg.attachmentThumbBase64, Base64.DEFAULT)
                            if (bytes.isNotEmpty()) atomicWriteBytes(imgTarget, bytes)
                        }
                    }
                }
                val localMediaName = findLocalMediaFile(
                    userId = userId,
                    messageId = msg.messageId,
                    originalName = msg.attachmentName,
                    isImage = msg.messageType == "IMAGE",
                )?.name.orEmpty()

                array.put(
                    JSONObject().apply {
                        put("messageId", msg.messageId)
                        put("chatId", msg.chatId)
                        put("chatType", msg.chatType)
                        put("senderId", msg.senderId)
                        put("senderName", msg.senderName)
                        put("senderPhotoUrl", msg.senderPhotoUrl)
                        put("receiverId", msg.receiverId)
                        put("text", msg.text)
                        put("messageType", msg.messageType)
                        put("serverStatus", msg.serverStatus)
                        put("localSyncState", msg.localSyncState)
                        put("edited", msg.edited)
                        put("deleted", msg.deleted)
                        put("attachmentName", msg.attachmentName)
                        put("attachmentMimeType", msg.attachmentMimeType)
                        put("attachmentSizeBytes", msg.attachmentSizeBytes)
                        put("attachmentUrl", msg.attachmentUrl)
                        put("attachmentThumbBase64", msg.attachmentThumbBase64)
                        if (localMediaName.isNotBlank()) put("localMediaFile", localMediaName)
                        put("replyToMessageId", msg.replyToMessageId)
                        put("replyToSenderId", msg.replyToSenderId)
                        put("replyToSenderName", msg.replyToSenderName)
                        put("replyToText", msg.replyToText)
                        put("replyToType", msg.replyToType)
                        put("createdAtMillis", msg.createdAtMillis)
                        put("deliveredAtMillis", msg.deliveredAtMillis)
                        put("readAtMillis", msg.readAtMillis)
                        put("editedAtMillis", msg.editedAtMillis)
                        put("updatedAtMillis", msg.updatedAtMillis)
                    }
                )
            }
            val rootObj = JSONObject().apply {
                put("version", ARCHIVE_VERSION)
                put("chatId", chatId)
                put("savedAtMillis", System.currentTimeMillis())
                put("messages", array)
            }
            atomicWriteText(chatFile(userId, chatId), rootObj.toString())
        }

    suspend fun loadArchivedConversations(userId: String): List<ConversationEntity> =
        withContext(Dispatchers.IO) {
            val file = indexFile(userId)
            if (!file.exists()) return@withContext emptyList()
            runCatching {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("conversations") ?: return@runCatching emptyList()
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val chatId = obj.optString("chatId")
                        if (chatId.isBlank()) continue
                        add(
                            ConversationEntity(
                                chatId = chatId,
                                userId = obj.optString("userId", userId).ifBlank { userId },
                                chatType = obj.optString("chatType", "DIRECT"),
                                peerId = obj.optString("peerId"),
                                displayName = obj.optString("displayName"),
                                subtitle = obj.optString("subtitle"),
                                photoUrl = obj.optString("photoUrl"),
                                avatarThumbBase64 = obj.optString("avatarThumbBase64"),
                                memberCount = obj.optInt("memberCount", 2),
                                lastMessageText = obj.optString("lastMessageText"),
                                lastMessageSenderId = obj.optString("lastMessageSenderId"),
                                lastMessageSenderName = obj.optString("lastMessageSenderName"),
                                lastMessageType = obj.optString("lastMessageType", "TEXT"),
                                lastMessageStatus = obj.optString("lastMessageStatus", "SENT"),
                                lastMessageAtMillis = obj.optLong("lastMessageAtMillis", 0L),
                                unreadCount = obj.optLong("unreadCount", 0L),
                                muted = obj.optBoolean("muted", false),
                                pinned = obj.optBoolean("pinned", false),
                                updatedAtMillis = obj.optLong("updatedAtMillis", 0L),
                            )
                        )
                    }
                }
            }.getOrElse {
                Log.w(TAG, "Failed to read archived conversations", it)
                emptyList()
            }
        }

    suspend fun loadArchivedChatMessages(userId: String, chatId: String): List<MessageEntity> =
        withContext(Dispatchers.IO) {
            val file = chatFile(userId, chatId)
            if (!file.exists()) return@withContext emptyList()
            runCatching {
                val root = JSONObject(file.readText(Charsets.UTF_8))
                val arr = root.optJSONArray("messages") ?: return@runCatching emptyList()
                buildList(arr.length()) {
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val messageId = obj.optString("messageId")
                        if (messageId.isBlank()) continue
                        var thumb = obj.optString("attachmentThumbBase64")
                        val messageType = obj.optString("messageType", "TEXT")
                        if (thumb.isBlank() && messageType == "IMAGE" && !obj.optBoolean("deleted", false)) {
                            val imgFile = mediaFileForImage(userId, messageId)
                            if (imgFile.exists() && imgFile.length() in 1..100_000L) {
                                thumb = runCatching {
                                    Base64.encodeToString(imgFile.readBytes(), Base64.NO_WRAP)
                                }.getOrDefault("")
                            }
                        }
                        add(
                            MessageEntity(
                                messageId = messageId,
                                chatId = obj.optString("chatId", chatId).ifBlank { chatId },
                                chatType = obj.optString("chatType", "DIRECT"),
                                senderId = obj.optString("senderId"),
                                senderName = obj.optString("senderName"),
                                senderPhotoUrl = obj.optString("senderPhotoUrl"),
                                receiverId = obj.optString("receiverId"),
                                text = obj.optString("text"),
                                messageType = messageType,
                                serverStatus = obj.optString("serverStatus", "SENT"),
                                localSyncState = obj.optString("localSyncState", "SYNCED")
                                    .let { if (it == "SENDING") "PENDING" else it },
                                edited = obj.optBoolean("edited", false),
                                deleted = obj.optBoolean("deleted", false),
                                attachmentName = obj.optString("attachmentName"),
                                attachmentMimeType = obj.optString("attachmentMimeType"),
                                attachmentSizeBytes = obj.optLong("attachmentSizeBytes", 0L),
                                attachmentUrl = obj.optString("attachmentUrl"),
                                attachmentThumbBase64 = thumb,
                                replyToMessageId = obj.optString("replyToMessageId"),
                                replyToSenderId = obj.optString("replyToSenderId"),
                                replyToSenderName = obj.optString("replyToSenderName"),
                                replyToText = obj.optString("replyToText"),
                                replyToType = obj.optString("replyToType"),
                                createdAtMillis = obj.optLong("createdAtMillis", 0L),
                                deliveredAtMillis = obj.optLong("deliveredAtMillis", 0L),
                                readAtMillis = obj.optLong("readAtMillis", 0L),
                                editedAtMillis = obj.optLong("editedAtMillis", 0L),
                                updatedAtMillis = obj.optLong("updatedAtMillis", 0L),
                            )
                        )
                    }
                }
            }.getOrElse {
                Log.w(TAG, "Failed to read archived chat $chatId", it)
                emptyList()
            }
        }

    private fun atomicWriteText(target: File, content: String) {
        atomicWriteBytes(target, content.toByteArray(Charsets.UTF_8))
    }

    private fun atomicWriteBytes(target: File, bytes: ByteArray) {
        val parent = target.parentFile ?: return
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, "${target.name}.tmp")
        FileOutputStream(tmp).use {
            it.write(bytes)
            it.flush()
        }
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun safeChild(parent: File, childName: String): File {
        val candidate = File(parent, childName)
        val parentCanonical = parent.canonicalPath + File.separator
        val candidateCanonical = candidate.canonicalPath
        require(candidateCanonical.startsWith(parentCanonical)) {
            "Unsafe archive path rejected"
        }
        return candidate
    }

    companion object {
        private const val TAG = "MakadonArchive"
        private const val ARCHIVE_VERSION = 1
        private const val SAVE_DEBOUNCE_MS = 650L
        const val MAX_ARCHIVED_FILE_BYTES = 50L * 1024L * 1024L

        private val UNSAFE_SEGMENT_REGEX = Regex("[^A-Za-z0-9._-]")
        private val DOTS_REGEX = Regex("\\.{2,}")

        fun sanitizeSegment(raw: String, fallback: String): String {
            val cleaned = raw.trim()
                .replace(UNSAFE_SEGMENT_REGEX, "_")
                .replace(DOTS_REGEX, "_")
                .trim('.', '_')
                .take(96)
            return cleaned.ifBlank { fallback }
        }

        fun sanitizeFileName(raw: String, fallback: String): String {
            val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
            val cleaned = base
                .replace(UNSAFE_SEGMENT_REGEX, "_")
                .replace(DOTS_REGEX, "_")
                .trim('.', '_')
                .take(120)
            return cleaned.ifBlank { fallback }
        }
    }
}
