package com.example.data.relay

import com.example.core.datastore.RelayConfig
import com.example.data.local.OutboxMessageEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

data class RelayHealth(
    val ok: Boolean,
    val version: String,
    val transport: String,
    val websocketSupported: Boolean,
    val firestoreConfigured: Boolean,
)

sealed interface RelaySendResult {
    data class Accepted(
        val messageId: String,
        val serverStatus: String,
        val duplicateIgnored: Boolean,
    ) : RelaySendResult

    data class Rejected(
        val httpCode: Int,
        val code: String,
        val message: String,
    ) : RelaySendResult

    data class Unavailable(
        val reason: String,
    ) : RelaySendResult
}

data class RelayEventDto(
    val cursor: Long,
    val eventType: String,
    val chatId: String,
    val chatType: String,
    val messageId: String,
    val senderId: String,
    val senderName: String,
    val senderPhotoUrl: String,
    val receiverId: String,
    val text: String,
    val messageType: String,
    val serverStatus: String,
    val createdAtMillis: Long,
    val attachmentName: String,
    val attachmentMimeType: String,
    val attachmentSizeBytes: Long,
    val attachmentThumbBase64: String,
)

sealed interface RelayPollResult {
    data class Ok(
        val events: List<RelayEventDto>,
        val nextCursor: Long,
        val resyncRequired: Boolean,
    ) : RelayPollResult

    data class Unauthorized(val reason: String) : RelayPollResult
    data class Unavailable(val reason: String) : RelayPollResult
}

/**
 * HTTPS Relay client for the PythonAnywhere Flask backend (v0.2.1).
 * Uses OkHttp with strict TLS (`https://` enforced by RelayConfig) and bounded timeouts.
 * Does NOT bypass Firebase security: every request attaches a short-lived Firebase ID Token.
 */
class RelayClient(
    private val httpClient: OkHttpClient = defaultClient(),
    private val pollClient: OkHttpClient = defaultPollClient(),
) {
    suspend fun checkHealth(rawBaseUrl: String): Result<RelayHealth> = withContext(Dispatchers.IO) {
        val baseUrl = RelayConfig.normalizeBaseUrl(rawBaseUrl)
        if (!RelayConfig.isValidHttpsBaseUrl(baseUrl)) {
            return@withContext Result.failure(IllegalArgumentException("Relay URL must use https://"))
        }
        val req = Request.Builder()
            .url("$baseUrl/health")
            .get()
            .build()
        try {
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IOException("HTTP ${resp.code} from relay health check"))
                }
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                Result.success(
                    RelayHealth(
                        ok = json.optString("status") == "ok",
                        version = json.optString("version", "unknown"),
                        transport = json.optString("transport", "https-longpoll"),
                        websocketSupported = json.optBoolean("websocketSupported", false),
                        firestoreConfigured = json.optBoolean("firestoreConfigured", false),
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun sendMessage(
        baseUrl: String,
        idToken: String,
        item: OutboxMessageEntity,
    ): RelaySendResult = withContext(Dispatchers.IO) {
        val normalized = RelayConfig.normalizeBaseUrl(baseUrl)
        if (!RelayConfig.isValidHttpsBaseUrl(normalized)) {
            return@withContext RelaySendResult.Unavailable("Relay URL is not valid HTTPS.")
        }
        val json = JSONObject().apply {
            put("chatType", item.chatType)
            put("chatId", item.chatId)
            put("messageId", item.messageId)
            put("senderId", item.senderId)
            put("senderName", item.senderName)
            put("messageType", item.messageType)
            put("text", item.text)
            if (item.chatType == "DIRECT") {
                put("peerId", item.peerId)
                put("peerDisplayName", item.peerDisplayName)
                put("peerUsername", item.peerUsername)
                if (item.peerPhotoUrl.isNotBlank()) put("peerPhotoUrl", item.peerPhotoUrl)
            }
            if (item.attachmentName.isNotBlank() || item.attachmentThumbBase64.isNotBlank()) {
                put(
                    "attachment",
                    JSONObject().apply {
                        put("name", item.attachmentName)
                        put("mimeType", item.attachmentMimeType)
                        put("sizeBytes", item.attachmentSizeBytes)
                        if (item.attachmentThumbBase64.isNotBlank()) {
                            put("thumbnailBase64", item.attachmentThumbBase64)
                        }
                    },
                )
            }
        }

        val req = Request.Builder()
            .url("$normalized/api/v1/messages/send")
            .header("Authorization", "Bearer $idToken")
            .header("Content-Type", "application/json")
            .post(json.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(rawBody) }.getOrNull()
                    RelaySendResult.Accepted(
                        messageId = obj?.optString("messageId", item.messageId) ?: item.messageId,
                        serverStatus = obj?.optString("serverStatus", "SENT") ?: "SENT",
                        duplicateIgnored = obj?.optBoolean("duplicateIgnored", false) ?: false,
                    )
                } else {
                    val errObj = runCatching { JSONObject(rawBody) }.getOrNull()
                    val code = errObj?.optString("error", "http_${resp.code}") ?: "http_${resp.code}"
                    val message = errObj?.optString("message", "Relay returned HTTP ${resp.code}")
                        ?: "Relay returned HTTP ${resp.code}"
                    // Hard auth / permission / validation rejections must NOT fall back to bypass server rules
                    if (resp.code in setOf(400, 401, 403, 404, 409, 413)) {
                        RelaySendResult.Rejected(resp.code, code, message)
                    } else {
                        // 429, 5xx -> transient relay unavailability -> safe Firestore fallback with same messageId
                        RelaySendResult.Unavailable(message)
                    }
                }
            }
        } catch (e: Exception) {
            RelaySendResult.Unavailable(e.localizedMessage ?: "Relay unreachable")
        }
    }

    suspend fun pollEvents(
        baseUrl: String,
        idToken: String,
        cursor: Long,
        timeoutSeconds: Int = 10,
    ): RelayPollResult = withContext(Dispatchers.IO) {
        val normalized = RelayConfig.normalizeBaseUrl(baseUrl)
        if (!RelayConfig.isValidHttpsBaseUrl(normalized)) {
            return@withContext RelayPollResult.Unavailable("Invalid relay URL")
        }
        val clampedTimeout = timeoutSeconds.coerceIn(0, 20)
        val req = Request.Builder()
            .url("$normalized/api/v1/events/poll?cursor=$cursor&timeout=$clampedTimeout")
            .header("Authorization", "Bearer $idToken")
            .get()
            .build()

        try {
            pollClient.newCall(req).execute().use { resp ->
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext RelayPollResult.Unauthorized("HTTP ${resp.code}")
                }
                if (!resp.isSuccessful) {
                    return@withContext RelayPollResult.Unavailable("HTTP ${resp.code}")
                }
                val rawBody = resp.body?.string().orEmpty()
                val json = JSONObject(rawBody)
                val eventsArray = json.optJSONArray("events") ?: JSONArray()
                val parsed = mutableListOf<RelayEventDto>()
                for (i in 0 until eventsArray.length()) {
                    val ev = eventsArray.optJSONObject(i) ?: continue
                    val p = ev.optJSONObject("payload") ?: JSONObject()
                    parsed.add(
                        RelayEventDto(
                            cursor = ev.optLong("cursor", 0L),
                            eventType = ev.optString("eventType", ""),
                            chatId = ev.optString("chatId", p.optString("chatId", "")),
                            chatType = ev.optString("chatType", p.optString("chatType", "DIRECT")),
                            messageId = ev.optString("messageId", p.optString("messageId", "")),
                            senderId = p.optString("senderId", ""),
                            senderName = p.optString("senderName", ""),
                            senderPhotoUrl = p.optString("senderPhotoUrl", ""),
                            receiverId = p.optString("receiverId", ""),
                            text = p.optString("text", ""),
                            messageType = p.optString("messageType", "TEXT"),
                            serverStatus = p.optString("serverStatus", p.optString("status", "SENT")),
                            createdAtMillis = p.optLong("createdAtMillis", System.currentTimeMillis()),
                            attachmentName = p.optString("attachmentName", ""),
                            attachmentMimeType = p.optString("attachmentMimeType", ""),
                            attachmentSizeBytes = p.optLong("attachmentSizeBytes", 0L),
                            attachmentThumbBase64 = p.optString("attachmentThumbBase64", ""),
                        )
                    )
                }
                RelayPollResult.Ok(
                    events = parsed,
                    nextCursor = json.optLong("nextCursor", cursor),
                    resyncRequired = json.optBoolean("resyncRequired", false),
                )
            }
        } catch (e: Exception) {
            RelayPollResult.Unavailable(e.localizedMessage ?: "Long-poll disconnected")
        }
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        private fun defaultPollClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(28, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
    }
}
