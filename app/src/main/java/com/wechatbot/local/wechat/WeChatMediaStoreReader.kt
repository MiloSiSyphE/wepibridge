package com.wechatbot.local.wechat

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import androidx.core.content.ContextCompat
import com.wechatbot.local.llm.ImageAttachment
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.Locale

data class SavedWeChatImage(
    val mediaId: Long,
    val displayName: String,
    val relativePath: String,
    val fileSizeBytes: Int,
    val attachment: ImageAttachment
)

/**
 * Transactional Scoped-Storage reader for original images saved by WeChat into
 * `Pictures/WeiXin/mmexport*.jpg` using official Android MediaStore APIs.
 */
object WeChatMediaStoreReader {

    private const val MAX_PASSTHROUGH_BYTES = 1_800_000
    private const val MAX_PASSTHROUGH_DIM = 4096
    private const val MAX_SCALED_DIM = 3072
    private const val LOCATOR_MAX_WIDTH = 720

    fun requiredPermission(): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_IMAGES
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
    }

    fun hasReadMediaPermission(context: Context): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            requiredPermission()
        ) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun queryLatestImageId(context: Context): Long = withContext(Dispatchers.IO) {
        if (!hasReadMediaPermission(context)) return@withContext 0L
        val projection = arrayOf(MediaStore.Images.Media._ID)
        try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                "${MediaStore.Images.Media._ID} DESC"
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getLong(0)
                } else {
                    0L
                }
            } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    suspend fun awaitAndReadNewWeiXinImage(
        context: Context,
        beforeMaxId: Long,
        timeoutMs: Long = 4_500L,
        pollIntervalMs: Long = 250L
    ): SavedWeChatImage? = withContext(Dispatchers.IO) {
        if (!hasReadMediaPermission(context)) return@withContext null
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val candidate = findLatestNewWeiXinImage(context, beforeMaxId)
            if (candidate != null) {
                return@withContext candidate
            }
            delay(pollIntervalMs)
        }
        findLatestNewWeiXinImage(context, beforeMaxId)
    }

    fun encodeBitmapForLocator(
        bitmap: Bitmap,
        maxWidth: Int = LOCATOR_MAX_WIDTH,
        jpegQuality: Int = 80
    ): ImageAttachment {
        val srcW = bitmap.width.coerceAtLeast(1)
        val srcH = bitmap.height.coerceAtLeast(1)
        val targetBitmap = if (srcW > maxWidth) {
            val scale = maxWidth.toFloat() / srcW.toFloat()
            val targetH = (srcH * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(bitmap, maxWidth, targetH, true)
        } else {
            bitmap
        }
        val out = ByteArrayOutputStream()
        try {
            targetBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            val bytes = out.toByteArray()
            return ImageAttachment(
                mimeType = "image/jpeg",
                base64Data = Base64.encodeToString(bytes, Base64.NO_WRAP),
                width = targetBitmap.width,
                height = targetBitmap.height,
                detail = "high"
            )
        } finally {
            if (targetBitmap !== bitmap) {
                targetBitmap.recycle()
            }
        }
    }

    private fun findLatestNewWeiXinImage(
        context: Context,
        beforeMaxId: Long
    ): SavedWeChatImage? {
        val hasRelativePath = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
        val projection = if (hasRelativePath) {
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.RELATIVE_PATH,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.SIZE,
                MediaStore.Images.Media.IS_PENDING
            )
        } else {
            @Suppress("DEPRECATION")
            arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DISPLAY_NAME,
                MediaStore.Images.Media.DATA,
                MediaStore.Images.Media.MIME_TYPE,
                MediaStore.Images.Media.SIZE
            )
        }

        val selection = "${MediaStore.Images.Media._ID} > ?"
        val selectionArgs = arrayOf(beforeMaxId.toString())

        return try {
            context.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Images.Media._ID} DESC"
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(MediaStore.Images.Media._ID)
                val nameIdx = cursor.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME)
                val pathIdx = if (hasRelativePath) {
                    cursor.getColumnIndex(MediaStore.Images.Media.RELATIVE_PATH)
                } else {
                    @Suppress("DEPRECATION")
                    cursor.getColumnIndex(MediaStore.Images.Media.DATA)
                }
                val mimeIdx = cursor.getColumnIndex(MediaStore.Images.Media.MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(MediaStore.Images.Media.SIZE)
                val pendingIdx = if (hasRelativePath) {
                    cursor.getColumnIndex(MediaStore.Images.Media.IS_PENDING)
                } else {
                    -1
                }

                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val displayName = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else ""
                    val relativePath = if (pathIdx >= 0) cursor.getString(pathIdx).orEmpty() else ""
                    if (!QuotedImageHelper.isWeChatSavedImageMatch(relativePath, displayName)) {
                        continue
                    }
                    if (pendingIdx >= 0 && cursor.getInt(pendingIdx) != 0) {
                        continue
                    }
                    val reportedSize = if (sizeIdx >= 0) cursor.getLong(sizeIdx) else 0L
                    if (reportedSize in 1L..512L) {
                        continue
                    }
                    val mimeType = if (mimeIdx >= 0) {
                        cursor.getString(mimeIdx)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                    } else {
                        ""
                    }

                    val uri = ContentUris.withAppendedId(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id
                    )
                    val rawBytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: continue
                    if (rawBytes.size < 512) continue

                    val attachment = prepareImageAttachment(rawBytes, mimeType) ?: continue
                    return@use SavedWeChatImage(
                        mediaId = id,
                        displayName = displayName.ifEmpty { "mmexport_$id.jpg" },
                        relativePath = relativePath,
                        fileSizeBytes = rawBytes.size,
                        attachment = attachment
                    )
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun prepareImageAttachment(rawBytes: ByteArray, rawMime: String): ImageAttachment? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
        val origW = boundsOpts.outWidth
        val origH = boundsOpts.outHeight
        if (origW <= 0 || origH <= 0) return null

        val normalizedMime = when {
            rawMime.contains("png") -> "image/png"
            rawMime.contains("webp") -> "image/webp"
            rawMime.contains("jpeg") || rawMime.contains("jpg") -> "image/jpeg"
            boundsOpts.outMimeType?.contains("png") == true -> "image/png"
            boundsOpts.outMimeType?.contains("webp") == true -> "image/webp"
            else -> "image/jpeg"
        }

        // Lossless fast-path: preserve original crisp WeChat file bytes when already within safe size.
        if (rawBytes.size <= MAX_PASSTHROUGH_BYTES &&
            maxOf(origW, origH) <= MAX_PASSTHROUGH_DIM &&
            normalizedMime in setOf("image/jpeg", "image/png", "image/webp")
        ) {
            return ImageAttachment(
                mimeType = normalizedMime,
                base64Data = Base64.encodeToString(rawBytes, Base64.NO_WRAP),
                width = origW,
                height = origH,
                detail = "high"
            )
        }

        // Downscale huge images cleanly while keeping long screenshots & small text legible.
        var sampleSize = 1
        while (maxOf(origW / sampleSize, origH / sampleSize) > MAX_SCALED_DIM) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val decoded = BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
            ?: return null
        return try {
            val out = ByteArrayOutputStream()
            decoded.compress(Bitmap.CompressFormat.JPEG, 86, out)
            val compressed = out.toByteArray()
            ImageAttachment(
                mimeType = "image/jpeg",
                base64Data = Base64.encodeToString(compressed, Base64.NO_WRAP),
                width = decoded.width,
                height = decoded.height,
                detail = "high"
            )
        } finally {
            decoded.recycle()
        }
    }
}
