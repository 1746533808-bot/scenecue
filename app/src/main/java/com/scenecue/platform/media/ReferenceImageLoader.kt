package com.scenecue.platform.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.ByteArrayOutputStream
import kotlin.math.max

/**
 * Loads a user-picked reference image URI and scales/re-encodes it as JPEG so it can be sent
 * to a multimodal plan model as a bounded data URL. Returns null on any failure.
 */
class ReferenceImageLoader(private val context: Context) {

    fun load(uriString: String): ByteArray? = runCatching {
        val uri = Uri.parse(uriString)
        val original = context.contentResolver.openInputStream(uri)?.use { input ->
            BitmapFactory.decodeStream(input)
        } ?: return null
        return try {
            val maxSide = max(original.width, original.height)
            val bitmap = if (maxSide > MAX_SIDE) {
                val scale = MAX_SIDE.toFloat() / maxSide.toFloat()
                Bitmap.createScaledBitmap(
                    original,
                    (original.width * scale).toInt().coerceAtLeast(1),
                    (original.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else {
                original
            }
            try {
                ByteArrayOutputStream().use { out ->
                    bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
                    out.toByteArray().takeIf { it.isNotEmpty() }
                }
            } finally {
                if (bitmap !== original) bitmap.recycle()
            }
        } finally {
            original.recycle()
        }
    }.getOrNull()

    companion object {
        private const val MAX_SIDE = 768
        private const val JPEG_QUALITY = 75
    }
}
