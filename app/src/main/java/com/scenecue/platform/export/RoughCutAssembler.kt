package com.scenecue.platform.export

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.scenecue.domain.edit.RoughCutClip
import com.scenecue.domain.edit.RoughCutTimeline
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class RoughCutExportResult(
    val success: Boolean,
    val outputPath: String? = null,
    val clipCount: Int = 0,
    val totalDurationMs: Long = 0L,
    val savedToGallery: Boolean = false,
    val warnings: List<String> = emptyList(),
    val error: String? = null
) {
    fun summary(): String {
        if (!success) return "粗剪合成失败：${error ?: "未知错误"}"
        val sec = String.format(Locale.US, "%.1f", totalDurationMs / 1000.0)
        val gallery = if (savedToGallery) "（已同步至系统相册）" else ""
        val warn = if (warnings.isEmpty()) "" else "；注意：${warnings.joinToString("；")}"
        return "粗剪成片已生成：$clipCount 段，共 ${sec}s$gallery；路径：$outputPath$warn"
    }
}

/**
 * Plan-driven rough-cut MP4 assembler built on Android MediaExtractor + MediaMuxer.
 *
 * Concatenates accepted video takes in [RoughCutTimeline.activeVideoClips] order without
 * re-encoding so export is fast, low-power, and works offline on device.
 * If clips have differing audio availability, video concatenation still succeeds cleanly.
 */
class RoughCutAssembler(private val context: Context) {

    fun assemble(timeline: RoughCutTimeline): RoughCutExportResult {
        val clips = timeline.activeVideoClips
        if (clips.isEmpty()) {
            return RoughCutExportResult(
                success = false,
                error = "当前粗剪时间轴没有可合成的视频素材（请先拍摄并接受视频 Take）"
            )
        }

        val files = clips.mapNotNull { clip ->
            val f = File(context.filesDir, clip.assetUri.removePrefix("/"))
            if (f.exists() && f.length() > 0L) clip to f else null
        }
        if (files.isEmpty()) {
            return RoughCutExportResult(
                success = false,
                error = "未找到有效的本地视频素材文件"
            )
        }

        val warnings = mutableListOf<String>()
        val probed = files.map { (clip, file) ->
            ProbedClip(clip, file, runCatching { probeTracks(file) }.getOrNull())
        }
        val reference = probed.firstOrNull { it.probe?.videoFormat != null }
        val referenceProbe = reference?.probe
        val refVideo = referenceProbe?.videoFormat
        if (reference == null || referenceProbe == null || refVideo == null) {
            return RoughCutExportResult(
                success = false,
                error = "素材均缺少可读取的视频轨，无法合成粗剪"
            )
        }
        val refRotation = referenceProbe.rotationDegrees ?: 0
        val compatible = mutableListOf<ProbedClip>()
        for (item in probed) {
            val video = item.probe?.videoFormat
            if (video == null) {
                warnings += "跳过无法读取视频轨的片段：${item.clip.shotTitle}"
                continue
            }
            if (!sameVideoFormat(refVideo, video) ||
                (item.probe.rotationDegrees ?: 0) != refRotation
            ) {
                warnings += "跳过分辨率/编码/方向不兼容的片段：${item.clip.shotTitle}"
                continue
            }
            compatible += item
        }
        if (compatible.isEmpty()) {
            return RoughCutExportResult(
                success = false,
                error = "没有与首段视频格式兼容的片段，无法直接拼接"
            )
        }

        val audioFormats = compatible.map { it.probe?.audioFormat }
        val refAudio = audioFormats.firstOrNull { it != null }
        val includeAudio = if (refAudio == null) {
            false
        } else {
            audioFormats.all { it != null && sameAudioFormat(refAudio, it) }
        }
        if (!includeAudio && audioFormats.any { it != null }) {
            warnings += "部分片段无音轨或音频格式不一致，粗剪已自动降级为纯视频合成"
        }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "rough_cuts").apply { mkdirs() }
        val outFile = File(outDir, "${sanitize(timeline.projectTitle)}_roughcut_$stamp.mp4")

        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var videoPtsOffsetUs = 0L
        var appendedClips = 0

        try {
            val activeMuxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = activeMuxer
            val buffer = ByteBuffer.allocate(BUFFER_SIZE_BYTES)
            val bufferInfo = MediaCodec.BufferInfo()

            val videoTrackIndex = activeMuxer.addTrack(refVideo)
            val audioTrackIndex = if (includeAudio && refAudio != null) {
                activeMuxer.addTrack(refAudio)
            } else {
                -1
            }
            if (refRotation != 0) {
                runCatching { activeMuxer.setOrientationHint(refRotation) }
            }
            activeMuxer.start()
            muxerStarted = true

            for (item in compatible) {
                val clip = item.clip
                val file = item.file
                val clipVideoDurationUs = copyTrack(
                    file = file,
                    mimePrefix = "video/",
                    muxer = activeMuxer,
                    dstTrackIndex = videoTrackIndex,
                    ptsOffsetUs = videoPtsOffsetUs,
                    buffer = buffer,
                    bufferInfo = bufferInfo
                )
                if (clipVideoDurationUs <= 0L) {
                    warnings += "跳过无法读取视频帧的片段：${clip.shotTitle}"
                    continue
                }
                if (audioTrackIndex >= 0) {
                    copyTrack(
                        file = file,
                        mimePrefix = "audio/",
                        muxer = activeMuxer,
                        dstTrackIndex = audioTrackIndex,
                        ptsOffsetUs = videoPtsOffsetUs,
                        buffer = buffer,
                        bufferInfo = bufferInfo
                    )
                }
                videoPtsOffsetUs += clipVideoDurationUs + FRAME_GAP_US
                appendedClips += 1
            }

            activeMuxer.stop()
            muxerStarted = false
            activeMuxer.release()
            muxer = null

            if (appendedClips == 0 || !outFile.exists() || outFile.length() == 0L) {
                runCatching { outFile.delete() }
                return RoughCutExportResult(success = false, error = "未能写入任何视频片段")
            }

            val savedToGallery = runCatching { insertVideoToGallery(outFile, timeline.projectTitle) }
                .getOrDefault(false)

            return RoughCutExportResult(
                success = true,
                outputPath = outFile.absolutePath,
                clipCount = appendedClips,
                totalDurationMs = (videoPtsOffsetUs - FRAME_GAP_US).coerceAtLeast(0L) / 1_000L,
                savedToGallery = savedToGallery,
                warnings = warnings
            )
        } catch (e: Exception) {
            runCatching { if (muxerStarted) muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { outFile.delete() }
            return RoughCutExportResult(
                success = false,
                error = e.message ?: e.javaClass.simpleName
            )
        }
    }

    private data class ProbedClip(
        val clip: RoughCutClip,
        val file: File,
        val probe: TrackProbe?
    )

    private fun sameVideoFormat(a: MediaFormat, b: MediaFormat): Boolean =
        mimeOf(a) == mimeOf(b) &&
            intOf(a, MediaFormat.KEY_WIDTH) == intOf(b, MediaFormat.KEY_WIDTH) &&
            intOf(a, MediaFormat.KEY_HEIGHT) == intOf(b, MediaFormat.KEY_HEIGHT)

    private fun sameAudioFormat(a: MediaFormat, b: MediaFormat): Boolean =
        mimeOf(a) == mimeOf(b) &&
            intOf(a, MediaFormat.KEY_SAMPLE_RATE) == intOf(b, MediaFormat.KEY_SAMPLE_RATE) &&
            intOf(a, MediaFormat.KEY_CHANNEL_COUNT) == intOf(b, MediaFormat.KEY_CHANNEL_COUNT)

    private fun mimeOf(format: MediaFormat): String =
        runCatching { format.getString(MediaFormat.KEY_MIME) }.getOrNull().orEmpty()

    private fun intOf(format: MediaFormat, key: String): Int =
        if (format.containsKey(key)) {
            runCatching { format.getInteger(key) }.getOrDefault(-1)
        } else {
            -1
        }

    private data class TrackProbe(
        val videoFormat: MediaFormat?,
        val audioFormat: MediaFormat?,
        val rotationDegrees: Int?
    )

    private fun probeTracks(file: File): TrackProbe {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var video: MediaFormat? = null
            var audio: MediaFormat? = null
            var rotation: Int? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && video == null) {
                    video = format
                    if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                        rotation = format.getInteger(MediaFormat.KEY_ROTATION)
                    }
                } else if (mime.startsWith("audio/") && audio == null) {
                    audio = format
                }
            }
            TrackProbe(video, audio, rotation)
        } finally {
            extractor.release()
        }
    }

    private fun copyTrack(
        file: File,
        mimePrefix: String,
        muxer: MediaMuxer,
        dstTrackIndex: Int,
        ptsOffsetUs: Long,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo
    ): Long {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith(mimePrefix)) {
                    trackIndex = i
                    break
                }
            }
            if (trackIndex < 0) return 0L
            extractor.selectTrack(trackIndex)

            var firstPtsUs: Long? = null
            var lastPtsUs = 0L
            while (true) {
                buffer.clear()
                val sampleSize = extractor.readSampleData(buffer, 0)
                if (sampleSize < 0) break
                val sampleTimeUs = extractor.sampleTime.coerceAtLeast(0L)
                if (firstPtsUs == null) firstPtsUs = sampleTimeUs
                val relativePts = (sampleTimeUs - (firstPtsUs ?: 0L)).coerceAtLeast(0L)
                lastPtsUs = maxOf(lastPtsUs, relativePts)

                bufferInfo.offset = 0
                bufferInfo.size = sampleSize
                bufferInfo.presentationTimeUs = ptsOffsetUs + relativePts
                bufferInfo.flags = extractor.sampleFlags
                muxer.writeSampleData(dstTrackIndex, buffer, bufferInfo)
                extractor.advance()
            }
            lastPtsUs
        } finally {
            extractor.release()
        }
    }

    private fun insertVideoToGallery(file: File, projectTitle: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SceneCue")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri: Uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return false
        return try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { input -> input.copyTo(out) }
            } ?: return false
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            true
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            false
        }
    }

    private fun sanitize(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\s]+"), "_").take(40).ifBlank { "scenecue" }

    companion object {
        private const val BUFFER_SIZE_BYTES = 1024 * 1024
        private const val FRAME_GAP_US = 33_333L
    }
}
