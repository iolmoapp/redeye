package com.iolmoapp.redeye

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class SavedScreenshot(
    val uri: Uri,
    val displayName: String,
    val relativePath: String
)

/**
 * Persists captured PNG screenshot bytes directly into Android's MediaStore so screenshots appear
 * immediately in the native Gallery app (DCIM/Screenshots on Xiaomi/HyperOS, Pictures/Screenshots
 * elsewhere) with zero runtime storage permissions on Android 10+.
 */
internal object ScreenshotSaver {

    private const val MAX_THUMBNAIL_DIM = 720

    fun isValidPng(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        return bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte() &&
            bytes[4] == 0x0D.toByte() &&
            bytes[5] == 0x0A.toByte() &&
            bytes[6] == 0x1A.toByte() &&
            bytes[7] == 0x0A.toByte()
    }

    fun preferredRelativePath(
        manufacturer: String = Build.MANUFACTURER ?: "",
        brand: String = Build.BRAND ?: ""
    ): String {
        val isXiaomi = manufacturer.equals("Xiaomi", ignoreCase = true) ||
            brand.equals("Xiaomi", ignoreCase = true) ||
            brand.equals("Redmi", ignoreCase = true) ||
            brand.equals("POCO", ignoreCase = true)
        return if (isXiaomi) {
            "${Environment.DIRECTORY_DCIM}/Screenshots"
        } else {
            "${Environment.DIRECTORY_PICTURES}/Screenshots"
        }
    }

    fun buildFileName(timestampMs: Long = System.currentTimeMillis()): String {
        val formatter = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS", Locale.US)
        return "Screenshot_${formatter.format(Date(timestampMs))}.png"
    }

    fun saveToGallery(
        context: Context,
        pngBytes: ByteArray,
        timestampMs: Long = System.currentTimeMillis()
    ): SavedScreenshot? {
        if (!isValidPng(pngBytes)) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null

        val primaryPath = preferredRelativePath()
        val fallbackPath = "${Environment.DIRECTORY_PICTURES}/Screenshots"
        val pathsToTry = if (primaryPath == fallbackPath) {
            listOf(primaryPath)
        } else {
            listOf(primaryPath, fallbackPath)
        }

        val displayName = buildFileName(timestampMs)
        val resolver = context.applicationContext.contentResolver
        val collectionUri = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        for (relativePath in pathsToTry) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
                put(MediaStore.Images.Media.DATE_ADDED, timestampMs / 1000L)
                put(MediaStore.Images.Media.DATE_TAKEN, timestampMs)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }

            val uri = runCatching {
                resolver.insert(collectionUri, values)
            }.getOrNull() ?: continue

            val wrote = runCatching {
                resolver.openOutputStream(uri)?.use { out ->
                    out.write(pngBytes)
                    out.flush()
                    true
                } ?: false
            }.getOrDefault(false)

            if (!wrote) {
                runCatching { resolver.delete(uri, null, null) }
                continue
            }

            val publish = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            runCatching { resolver.update(uri, publish, null, null) }
            return SavedScreenshot(uri = uri, displayName = displayName, relativePath = relativePath)
        }
        return null
    }

    /**
     * Decodes a memory-safe downsampled thumbnail for Notification.BigPictureStyle so notifications
     * never exceed Binder's 1 MB transaction budget on high-DPI displays.
     */
    fun decodeNotificationThumbnail(pngBytes: ByteArray): Bitmap? {
        if (!isValidPng(pngBytes)) return null
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, bounds)
            val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
            if (maxSide <= 0) return@runCatching null

            var sample = 1
            while ((maxSide / sample) > MAX_THUMBNAIL_DIM) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, opts)
        }.getOrNull()
    }
}
