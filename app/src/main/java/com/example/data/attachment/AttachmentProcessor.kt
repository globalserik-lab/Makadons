package com.example.data.attachment

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max

data class PreparedAttachment(
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val thumbnailBase64: String = "",
    val isImage: Boolean = false,
)

class AttachmentProcessor(private val context: Context) {

    suspend fun prepareImage(uri: Uri): Result<PreparedAttachment> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = context.contentResolver
            val meta = readMetadata(uri, fallbackName = "photo.jpg", fallbackMime = "image/jpeg")

            val originalBytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Unable to read selected image")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size, bounds)

            val maxDim = 640
            var sampleSize = 1
            val largest = max(bounds.outWidth, bounds.outHeight)
            while (largest / sampleSize > maxDim * 2) {
                sampleSize *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(originalBytes, 0, originalBytes.size, decodeOpts)
                ?: error("Unsupported image format")

            val scaled = scaleDown(decoded, maxDim)
            val base64 = compressToBoundedBase64(scaled, maxRawBytes = 55_000)

            if (scaled !== decoded) decoded.recycle()
            scaled.recycle()

            PreparedAttachment(
                name = meta.first.take(200),
                mimeType = meta.second.take(120),
                sizeBytes = meta.third.takeIf { it > 0L } ?: originalBytes.size.toLong(),
                thumbnailBase64 = base64,
                isImage = true,
            )
        }
    }

    suspend fun prepareFile(uri: Uri): Result<PreparedAttachment> = withContext(Dispatchers.IO) {
        runCatching {
            val meta = readMetadata(uri, fallbackName = "attachment", fallbackMime = "application/octet-stream")
            PreparedAttachment(
                name = meta.first.take(200),
                mimeType = meta.second.take(120),
                sizeBytes = meta.third.coerceIn(0L, 52_428_800L),
                thumbnailBase64 = "",
                isImage = false,
            )
        }
    }

    fun decodeThumbnail(base64: String): Bitmap? {
        if (base64.isBlank()) return null
        return runCatching {
            val bytes = Base64.decode(base64, Base64.NO_WRAP)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    private fun readMetadata(
        uri: Uri,
        fallbackName: String,
        fallbackMime: String,
    ): Triple<String, String, Long> {
        val resolver = context.contentResolver
        var name = fallbackName
        var size = 0L
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx) ?: fallbackName
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        val mime = resolver.getType(uri) ?: fallbackMime
        return Triple(name, mime, size)
    }

    private fun scaleDown(bitmap: Bitmap, maxDim: Int): Bitmap {
        val width = bitmap.width
        val height = bitmap.height
        val largest = max(width, height)
        if (largest <= maxDim) return bitmap
        val ratio = maxDim.toFloat() / largest.toFloat()
        val newW = (width * ratio).toInt().coerceAtLeast(1)
        val newH = (height * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bitmap, newW, newH, true)
    }

    private fun compressToBoundedBase64(bitmap: Bitmap, maxRawBytes: Int): String {
        var quality = 74
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
        while (stream.size() > maxRawBytes && quality > 28) {
            quality -= 10
            stream.reset()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream)
        }
        return Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
    }
}
