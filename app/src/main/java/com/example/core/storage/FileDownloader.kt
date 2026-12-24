package com.example.core.storage

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

sealed interface DownloadResult {
    data class Saved(val displayName: String, val locationLabel: String) : DownloadResult
    data class NeedsSafPicker(
        val suggestedName: String,
        val mimeType: String,
        val source: DownloadSource,
    ) : DownloadResult
    data class Error(val message: String) : DownloadResult
}

sealed interface DownloadSource {
    data class Bytes(val data: ByteArray) : DownloadSource
    data class LocalFile(val file: File) : DownloadSource
    data class RemoteHttps(val url: String) : DownloadSource
}

/**
 * Zero-permission downloader into the device's public Downloads folder.
 *
 * - Android 10+ (API 29+): writes directly via `MediaStore.Downloads`.
 * - Android 8.0–9.0 (API 24–28): requests user confirmation via SAF `CreateDocument`
 *   so no broad `WRITE_EXTERNAL_STORAGE` permission is needed.
 */
class FileDownloader(private val context: Context) {

    suspend fun downloadAttachment(
        displayName: String,
        mimeType: String,
        isImage: Boolean,
        localFile: File?,
        remoteUrl: String,
        thumbnailBase64: String,
    ): DownloadResult = withContext(Dispatchers.IO) {
        val fallbackExt = if (isImage) "jpg" else "bin"
        val fallbackName = if (isImage) "makadon_photo.jpg" else "makadon_file.$fallbackExt"
        val safeName = ensureSafeName(displayName, fallbackName)
        val safeMime = mimeType.ifBlank {
            if (isImage) "image/jpeg" else "application/octet-stream"
        }

        val source: DownloadSource = when {
            localFile != null && localFile.exists() && localFile.length() > 0L ->
                DownloadSource.LocalFile(localFile)

            remoteUrl.startsWith("https://", ignoreCase = true) ->
                DownloadSource.RemoteHttps(remoteUrl)

            thumbnailBase64.isNotBlank() -> {
                val bytes = runCatching { Base64.decode(thumbnailBase64, Base64.DEFAULT) }.getOrNull()
                if (bytes != null && bytes.isNotEmpty()) {
                    DownloadSource.Bytes(bytes)
                } else {
                    return@withContext DownloadResult.Error("Unable to decode image data.")
                }
            }

            else -> return@withContext DownloadResult.Error(
                "File content isn't stored locally or on the cloud yet — only metadata was saved."
            )
        }

        saveSource(safeName, safeMime, source)
    }

    suspend fun saveSource(
        safeName: String,
        safeMime: String,
        source: DownloadSource,
    ): DownloadResult = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return@withContext DownloadResult.NeedsSafPicker(safeName, safeMime, source)
        }

        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
            put(MediaStore.Downloads.MIME_TYPE, safeMime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Makadon")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        var insertedUri: Uri? = null
        try {
            insertedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return@withContext DownloadResult.Error("Unable to create file in Downloads.")

            resolver.openOutputStream(insertedUri)?.use { out ->
                streamSource(source) { input ->
                    input.copyTo(out, bufferSize = DEFAULT_BUFFER_SIZE)
                }
                out.flush()
            } ?: error("Unable to open Downloads output stream.")

            val doneValues = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(insertedUri, doneValues, null, null)
            DownloadResult.Saved(safeName, "Downloads/Makadon/$safeName")
        } catch (e: Exception) {
            insertedUri?.let { runCatching { resolver.delete(it, null, null) } }
            DownloadResult.Error(e.localizedMessage ?: "Download failed.")
        }
    }

    suspend fun writeSourceToSafUri(
        uri: Uri,
        safeName: String,
        source: DownloadSource,
    ): DownloadResult = withContext(Dispatchers.IO) {
        try {
            context.contentResolver.openOutputStream(uri)?.use { out ->
                streamSource(source) { input ->
                    input.copyTo(out, bufferSize = DEFAULT_BUFFER_SIZE)
                }
                out.flush()
            } ?: return@withContext DownloadResult.Error("Unable to write to selected destination.")
            DownloadResult.Saved(safeName, safeName)
        } catch (e: Exception) {
            DownloadResult.Error(e.localizedMessage ?: "Download failed.")
        }
    }

    private fun streamSource(source: DownloadSource, consumer: (InputStream) -> Unit) {
        when (source) {
            is DownloadSource.Bytes -> source.data.inputStream().use(consumer)
            is DownloadSource.LocalFile -> FileInputStream(source.file).use(consumer)
            is DownloadSource.RemoteHttps -> {
                val url = URL(source.url)
                require(url.protocol.equals("https", ignoreCase = true)) {
                    "Only HTTPS downloads are allowed."
                }
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10_000
                    readTimeout = 20_000
                    requestMethod = "GET"
                    instanceFollowRedirects = true
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        error("Server returned HTTP $code")
                    }
                    conn.inputStream.use { input ->
                        input.use(consumer)
                    }
                } finally {
                    conn.disconnect()
                }
            }
        }
    }

    private fun ensureSafeName(raw: String, fallback: String): String {
        val cleaned = ChatMediaArchive.sanitizeFileName(raw, fallback)
        return cleaned.ifBlank { fallback }
    }
}
