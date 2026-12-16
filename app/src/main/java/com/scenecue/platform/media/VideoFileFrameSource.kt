package com.scenecue.platform.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.live.LiveFrameSource
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

sealed interface VideoSource {
    data class Asset(val path: String) : VideoSource
    data class LocalUri(val uri: Uri) : VideoSource
}

/**
 * G1 video-simulation frame source. Samples one JPEG frame every [intervalMs] from an
 * asset or local video URI. No camera permission is required. With [realtime] enabled (the
 * default for the demo) frames are paced at the sampling interval.
 */
class VideoFileFrameSource(
    private val context: Context,
    private val source: VideoSource,
    private val intervalMs: Long = 1_000L,
    private val jpegQuality: Int = 80,
    private val maxWidth: Int = 1280,
    private val realtime: Boolean = true
) : LiveFrameSource {

    override fun frames(): Flow<LiveFrame> = flow {
        require(intervalMs > 0L) { "intervalMs must be positive" }
        val retriever = MediaMetadataRetriever()
        try {
            when (source) {
                is VideoSource.Asset -> {
                    val file = cacheAsset(source.path)
                    retriever.setDataSource(file.absolutePath)
                }
                is VideoSource.LocalUri -> retriever.setDataSource(context, source.uri)
            }
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull()
                ?: 0L
            if (durationMs <= 0L) {
                throw IllegalStateException("Video source has no readable duration")
            }
            val metaWidth = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()
            val metaHeight = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()
            val scaledSize = scaledSize(metaWidth, metaHeight)

            var frameId = 0L
            var timestampMs = 0L
            while (timestampMs < durationMs) {
                currentCoroutineContext().ensureActive()
                val bitmap = retrieveFrame(retriever, timestampMs, scaledSize)
                if (bitmap != null) {
                    val outWidth = bitmap.width
                    val outHeight = bitmap.height
                    val jpeg = ByteArrayOutputStream().use { out ->
                        bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
                        out.toByteArray()
                    }
                    bitmap.recycle()
                    emit(
                        LiveFrame(
                            frameId = frameId,
                            timestampMs = timestampMs,
                            jpeg = jpeg,
                            sourceWidth = metaWidth ?: outWidth,
                            sourceHeight = metaHeight ?: outHeight
                        )
                    )
                    frameId += 1
                }
                timestampMs += intervalMs
                if (realtime && timestampMs < durationMs) delay(intervalMs)
            }
        } finally {
            runCatching { retriever.release() }
        }
    }.flowOn(Dispatchers.IO)

    private fun cacheAsset(path: String): File {
        val file = File(context.cacheDir, "live_source_${path.hashCode()}.mp4")
        if (file.isFile && file.length() > 0L) return file
        val temp = File(file.parentFile, "${file.name}.tmp")
        context.assets.open(path).use { input ->
            temp.outputStream().use { output -> input.copyTo(output) }
        }
        if (file.exists() && !file.delete()) {
            temp.delete()
            throw IllegalStateException("Unable to replace cached video asset")
        }
        if (!temp.renameTo(file)) {
            temp.copyTo(file, overwrite = true)
            temp.delete()
        }
        return file
    }

    private fun scaledSize(width: Int?, height: Int?): Pair<Int, Int>? {
        if (width == null || height == null || width <= 0 || height <= 0) return null
        if (width <= maxWidth) return width to height
        val dstWidth = maxWidth
        val dstHeight = (height.toLong() * dstWidth / width).toInt().coerceAtLeast(1)
        return dstWidth to dstHeight
    }

    private fun retrieveFrame(
        retriever: MediaMetadataRetriever,
        timestampMs: Long,
        scaledSize: Pair<Int, Int>?
    ): Bitmap? {
        val timeUs = timestampMs * 1_000L
        val raw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1 && scaledSize != null) {
            runCatching {
                retriever.getScaledFrameAtTime(
                    timeUs,
                    MediaMetadataRetriever.OPTION_CLOSEST,
                    scaledSize.first,
                    scaledSize.second
                )
            }.getOrNull() ?: retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        } else {
            retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
        }
        if (raw == null || raw.width <= maxWidth) return raw
        val dstHeight = (raw.height.toLong() * maxWidth / raw.width).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(raw, maxWidth, dstHeight, true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }
}
