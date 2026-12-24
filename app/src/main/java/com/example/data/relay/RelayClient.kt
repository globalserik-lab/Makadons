package com.example.data.relay

import android.util.Log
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
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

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

    data class Unauthorized(
        val httpCode: Int,
        val code: String,
        val message: String,
    ) : RelaySendResult

    data class Rejected(
        val httpCode: Int,
        val code: String,
        val message: String,
    ) : RelaySendResult

    data class Unavailable(
        val reason: String,
        val httpCode: Int? = null,
        val code: String = "relay_unavailable",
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
    data class Unavailable(val reason: String, val httpCode: Int? = null) : RelayPollResult
}

/**
 * HTTPS Relay client for the PythonAnywhere Flask backend (v0.2.2).
 *
 * Key guarantees:
 * - Strict TLS (`https://` enforced by RelayConfig) and bounded timeouts.
 * - Never masks non-API HTTP 200 responses (e.g. HTML error/login pages) as SENT.
 * - Separates HTTP 401 (`Unauthorized` -> token refresh + single retry), structured API domain
 *   rejections (`Rejected` -> mark FAILED without bypassing rules), and transient/proxy failures
 *   (timeouts, 429, 5xx, HTML 404/400/403, IO errors -> `Unavailable` -> safe Firestore fallback).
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
                if (!json.has("status")) {
                    return@withContext Result.failure(IOException("Non-API response from relay health check"))
                }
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
            Log.w(TAG, "stage=RELAY_HEALTH code=${e.javaClass.simpleName} url=$baseUrl detail=${e.localizedMessage}")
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
            return@withContext RelaySendResult.Unavailable(
                reason = "Relay URL is not valid HTTPS.",
                code = "invalid_relay_url",
            )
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
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .post(json.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            httpClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.isSuccessful) {
                    val obj = runCatching { JSONObject(rawBody) }.getOrNull()
                    if (obj == null || !obj.has("messageId")) {
                        // Never mask HTML error/login pages returning HTTP 200 as SENT
                        return@withContext RelaySendResult.Unavailable(
                            reason = "Relay returned non-API HTTP ${resp.code} response.",
                            httpCode = resp.code,
                            code = "invalid_relay_response",
                        )
                    }
                    if (obj.has("ok") && !obj.optBoolean("ok", true)) {
                        val errCode = obj.optString("error", "relay_error")
                        val errMsg = obj.optString("message", "Relay returned ok=false")
                        return@withContext RelaySendResult.Unavailable(
                            reason = errMsg,
                            httpCode = resp.code,
                            code = errCode,
                        )
                    }
                    val echoedId = obj.optString("messageId", "")
                    if (echoedId != item.messageId) {
                        return@withContext RelaySendResult.Unavailable(
                            reason = "Relay echoed mismatched messageId.",
                            httpCode = resp.code,
                            code = "message_id_echo_mismatch",
                        )
                    }
                    val serverStatus = obj.optString("serverStatus", "SENT").uppercase()
                    val safeStatus = if (serverStatus in VALID_SERVER_STATUSES) serverStatus else "SENT"
                    RelaySendResult.Accepted(
                        messageId = echoedId,
                        serverStatus = safeStatus,
                        duplicateIgnored = obj.optBoolean("duplicateIgnored", false),
                    )
                } else {
                    classifyErrorResponse(resp.code, rawBody, item)
                }
            }
        } catch (e: SocketTimeoutException) {
            logTransportError(item, "timeout", e)
            RelaySendResult.Unavailable("Relay request timed out.", code = "timeout")
        } catch (e: UnknownHostException) {
            logTransportError(item, "dns_error", e)
            RelaySendResult.Unavailable("Relay host unreachable.", code = "dns_error")
        } catch (e: ConnectException) {
            logTransportError(item, "connect_failed", e)
            RelaySendResult.Unavailable("Unable to connect to relay.", code = "connect_failed")
        } catch (e: SSLException) {
            logTransportError(item, "tls_error", e)
            RelaySendResult.Unavailable("TLS handshake failed with relay.", code = "tls_error")
        } catch (e: Exception) {
            logTransportError(item, e.javaClass.simpleName, e)
            RelaySendResult.Unavailable(e.localizedMessage ?: "Relay unreachable", code = "network_error")
        }
    }

    private fun classifyErrorResponse(
        httpCode: Int,
        rawBody: String,
        item: OutboxMessageEntity,
    ): RelaySendResult {
        val errObj = runCatching { JSONObject(rawBody) }.getOrNull()
        val apiCode = errObj?.optString("error", "")?.trim().orEmpty()
        val message = errObj?.optString("message", "")?.trim().orEmpty()
            .ifBlank { "Relay returned HTTP $httpCode" }

        // Always treat 408 / 425 / 429 / 5xx as transient unavailability -> safe Firestore fallback
        if (httpCode in setOf(408, 425, 429) || httpCode >= 500) {
            val code = apiCode.ifBlank { "http_$httpCode" }
            Log.w(
                TAG,
                "stage=RELAY_SEND chatType=${item.chatType} chatId=${item.chatId} msg=${item.messageId} " +
                    "code=HTTP_$httpCode:$code outcome=UNAVAILABLE detail=$message"
            )
            return RelaySendResult.Unavailable(message, httpCode = httpCode, code = code)
        }

        // HTTP 401 with structured API error -> allow OfflineSyncEngine to force-refresh ID token once
        if (httpCode == 401) {
            val code = apiCode.ifBlank { "http_401" }
            Log.w(
                TAG,
                "stage=RELAY_SEND chatType=${item.chatType} chatId=${item.chatId} msg=${item.messageId} " +
                    "code=HTTP_401:$code outcome=UNAUTHORIZED detail=$message"
            )
            return if (apiCode.isNotEmpty() || errObj != null) {
                RelaySendResult.Unauthorized(httpCode, code, message)
            } else {
                // Non-API proxy 401 -> treat as unavailable relay rather than blaming Firebase auth
                RelaySendResult.Unavailable(message, httpCode = httpCode, code = "proxy_401")
            }
        }

        // Genuine structured API domain rejections MUST mark FAILED (never bypass server access rules)
        val isDomainRejection = when (httpCode) {
            400 -> apiCode in VALIDATION_ERROR_CODES
            403 -> apiCode in AUTHZ_ERROR_CODES
            404 -> apiCode in NOT_FOUND_ERROR_CODES
            409 -> apiCode == "message_id_conflict"
            413 -> true
            else -> false
        }
        if (isDomainRejection) {
            val code = apiCode.ifBlank { "http_$httpCode" }
            Log.w(
                TAG,
                "stage=RELAY_SEND chatType=${item.chatType} chatId=${item.chatId} msg=${item.messageId} " +
                    "code=HTTP_$httpCode:$code outcome=REJECTED detail=$message"
            )
            return RelaySendResult.Rejected(httpCode, code, message)
        }

        // Non-API 404/400/403 (e.g., PythonAnywhere HTML page during restart/misconfiguration) -> fallback safely
        val code = apiCode.ifBlank { "http_$httpCode" }
        Log.w(
            TAG,
            "stage=RELAY_SEND chatType=${item.chatType} chatId=${item.chatId} msg=${item.messageId} " +
                "code=HTTP_$httpCode:$code outcome=UNAVAILABLE_NON_API detail=$message"
        )
        return RelaySendResult.Unavailable(message, httpCode = httpCode, code = code)
    }

    private fun logTransportError(item: OutboxMessageEntity, code: String, error: Exception) {
        Log.w(
            TAG,
            "stage=RELAY_SEND chatType=${item.chatType} chatId=${item.chatId} msg=${item.messageId} " +
                "code=$code outcome=UNAVAILABLE detail=${error.localizedMessage}"
        )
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
            .header("Accept", "application/json")
            .get()
            .build()

        try {
            pollClient.newCall(req).execute().use { resp ->
                val rawBody = resp.body?.string().orEmpty()
                if (resp.code == 401 || resp.code == 403) {
                    return@withContext RelayPollResult.Unauthorized("HTTP ${resp.code}")
                }
                if (!resp.isSuccessful) {
                    return@withContext RelayPollResult.Unavailable("HTTP ${resp.code}", httpCode = resp.code)
                }
                val json = JSONObject(rawBody)
                if (!json.has("events") && !json.has("nextCursor")) {
                    return@withContext RelayPollResult.Unavailable("Non-API poll response", httpCode = resp.code)
                }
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
        private const val TAG = "MakadonSync"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val VALID_SERVER_STATUSES = setOf("SENT", "DELIVERED", "READ")

        private val VALIDATION_ERROR_CODES = setOf(
            "invalid_json",
            "invalid_chat_type",
            "invalid_message_id",
            "invalid_chat_id",
            "text_too_long",
            "empty_message",
            "invalid_message_type",
            "invalid_peer_id",
            "invalid_attachment",
            "invalid_attachment_size",
            "attachment_too_large",
        )

        private val AUTHZ_ERROR_CODES = setOf(
            "sender_mismatch",
            "chat_access_denied",
            "not_group_member",
            "forbidden",
        )

        private val NOT_FOUND_ERROR_CODES = setOf(
            "group_not_found",
            "message_not_found",
        )

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

        private fun defaultPollClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .build()
    }
}
