package com.scenecue.platform.ar

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.google.ar.core.RecordingConfig
import com.google.ar.core.Session
import java.io.File
import java.nio.ByteBuffer

data class ArRecordingResult(
    val success: Boolean,
    val finalFile: File?,
    val videoOnlyFile: File?,
    val audioOnlyFile: File?,
    val muxedWithAudio: Boolean,
    val hasVideo: Boolean,
    val hasAudio: Boolean,
    val durationMs: Long,
    val bytes: Long,
    val message: String?
)

/**
 * P0 recording route chosen for PLV110:
 *   - ARCore built-in Recording API records the AR camera video MP4 concurrently with tracking;
 *   - when RECORD_AUDIO is granted, an audio-only MediaRecorder captures AAC audio;
 *   - on stop the video track + audio track are muxed into the final MP4 (MediaExtractor/MediaMuxer).
 * If audio/mux fails, the video-only ARCore MP4 is kept as a valid fallback.
 * CameraX is never opened concurrently with the ARCore session.
 */
class ArCoreRecordingController(private val context: Context) {

    private var activeSession: Session? = null
    private var videoFile: File? = null
    private var audioFile: File? = null
    private var finalFile: File? = null
    private var audioRecorder: MediaRecorder? = null
    private var startedAtElapsedMs = 0L
    private var recording = false

    val isRecording: Boolean get() = recording

    fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun start(
        session: Session,
        outputFile: File,
        audioOutputFile: File?,
        displayRotation: Int,
        withAudio: Boolean = hasAudioPermission()
    ): Boolean {
        if (recording) return false
        runCatching { outputFile.delete() }
        runCatching { audioOutputFile?.delete() }
        try {
            val config = RecordingConfig(session)
                .setMp4DatasetFilePath(outputFile.absolutePath)
                .setAutoStopOnPause(false)
                .setRecordingRotation(displayRotation)
            session.startRecording(config)
        } catch (e: Throwable) {
            return false
        }
        activeSession = session
        videoFile = outputFile
        finalFile = outputFile
        audioFile = audioOutputFile
        startedAtElapsedMs = SystemClock.elapsedRealtime()
        if (withAudio && audioOutputFile != null) {
            if (!startAudioRecorder(audioOutputFile)) {
                audioFile = null
            }
        } else {
            audioFile = null
        }
        recording = true
        return true
    }

    private fun startAudioRecorder(file: File): Boolean {
        if (!hasAudioPermission()) return false
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        return try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setAudioEncodingBitRate(128_000)
            recorder.setAudioSamplingRate(44_100)
            recorder.setOutputFile(file.absolutePath)
            recorder.prepare()
            recorder.start()
            audioRecorder = recorder
            true
        } catch (e: Throwable) {
            runCatching { recorder.release() }
            runCatching { file.delete() }
            false
        }
    }

    fun stop(): ArRecordingResult {
        if (!recording) {
            return ArRecordingResult(
                success = false,
                finalFile = null,
                videoOnlyFile = null,
                audioOnlyFile = null,
                muxedWithAudio = false,
                hasVideo = false,
                hasAudio = false,
                durationMs = 0L,
                bytes = 0L,
                message = "not recording"
            )
        }
        recording = false
        val elapsedMs = (SystemClock.elapsedRealtime() - startedAtElapsedMs).coerceAtLeast(0L)
        val session = activeSession
        activeSession = null
        runCatching { session?.stopRecording() }
        val audioStopError = stopAudioRecorder()
        val video = videoFile
        val audio = audioFile
        val output = finalFile ?: video
        var muxed = false
        var message: String? = audioStopError
        if (video != null && audio != null && audio.exists() && audio.length() > 0 && output != null) {
            val muxTarget = if (output == video) File(output.parentFile, output.nameWithoutExtension + "_mux.mp4") else output
            muxed = mux(video, audio, muxTarget)
            if (muxed) {
                if (output != muxTarget) {
                    runCatching {
                        video.delete()
                        muxTarget.renameTo(output)
                    }.onFailure { message = "mux rename failed: ${it.message}" }
                }
            } else {
                message = "mux failed; kept video-only MP4"
            }
        }
        val resultFile = when {
            muxed && output != null && output.exists() -> output
            muxed && output == null -> null
            else -> video?.takeIf { it.exists() }
        }
        val probe = resultFile?.let { probeMedia(it) } ?: MediaProbe(false, false, 0L, null, null)
        return ArRecordingResult(
            success = resultFile != null && resultFile.length() > 0,
            finalFile = resultFile,
            videoOnlyFile = video?.takeIf { it.exists() },
            audioOnlyFile = audio?.takeIf { it.exists() },
            muxedWithAudio = muxed,
            hasVideo = probe.hasVideo,
            hasAudio = probe.hasAudio,
            durationMs = if (probe.durationMs > 0L) probe.durationMs else elapsedMs,
            bytes = resultFile?.length() ?: 0L,
            message = message
        )
    }

    private fun stopAudioRecorder(): String? {
        val recorder = audioRecorder ?: return null
        audioRecorder = null
        return try {
            recorder.stop()
            null
        } catch (e: Throwable) {
            "audio stop failed: ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            runCatching { recorder.release() }
        }
    }

    fun releaseIfRecording(): ArRecordingResult? = if (recording) stop() else null

    private fun mux(video: File, audio: File, output: File): Boolean {
        var videoExtractor: MediaExtractor? = null
        var audioExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        return try {
            runCatching { output.delete() }
            videoExtractor = MediaExtractor().apply { setDataSource(video.absolutePath) }
            val videoTrack = findTrack(videoExtractor, "video/") ?: return false
            audioExtractor = MediaExtractor().apply { setDataSource(audio.absolutePath) }
            val audioTrack = findTrack(audioExtractor, "audio/") ?: return false
            val videoFormat = videoExtractor.getTrackFormat(videoTrack)
            val audioFormat = audioExtractor.getTrackFormat(audioTrack)
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideo = muxer.addTrack(videoFormat)
            val outAudio = muxer.addTrack(audioFormat)
            muxer.start()
            copyTrack(videoExtractor, videoTrack, muxer, outVideo)
            copyTrack(audioExtractor, audioTrack, muxer, outAudio)
            muxer.stop()
            output.exists() && output.length() > 0
        } catch (e: Throwable) {
            runCatching { output.delete() }
            false
        } finally {
            runCatching { muxer?.release() }
            runCatching { videoExtractor?.release() }
            runCatching { audioExtractor?.release() }
        }
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int? {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME).orEmpty()
            if (mime.startsWith(prefix)) return i
        }
        return null
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        trackIndex: Int,
        muxer: MediaMuxer,
        outputTrackIndex: Int
    ) {
        extractor.selectTrack(trackIndex)
        val buffer = ByteBuffer.allocate(1 shl 20)
        val info = MediaCodec.BufferInfo()
        var lastPtsUs = -1L
        while (true) {
            buffer.clear()
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            var ptsUs = extractor.sampleTime
            if (ptsUs < lastPtsUs) ptsUs = lastPtsUs
            lastPtsUs = ptsUs
            val flags = if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                MediaCodec.BUFFER_FLAG_KEY_FRAME
            } else {
                0
            }
            info.set(0, size, ptsUs, flags)
            muxer.writeSampleData(outputTrackIndex, buffer, info)
            extractor.advance()
        }
    }

    data class MediaProbe(
        val hasVideo: Boolean,
        val hasAudio: Boolean,
        val durationMs: Long,
        val width: Int?,
        val height: Int?
    )

    fun probeMedia(file: File): MediaProbe {
        return runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes"
                val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"
                val duration = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                    ?.toIntOrNull()
                val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                    ?.toIntOrNull()
                MediaProbe(hasVideo, hasAudio, duration, width, height)
            } finally {
                runCatching { retriever.release() }
            }
        }.getOrDefault(MediaProbe(false, false, 0L, null, null))
    }
}
