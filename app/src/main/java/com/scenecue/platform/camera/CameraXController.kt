package com.scenecue.platform.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.util.Log
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.core.util.Consumer
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.scenecue.domain.live.LiveFrame
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * CameraX owner for the G1.4 real-camera path: PreviewView preview + ImageAnalysis frames
 * (1 fps JPEG for the existing Live analysis pipeline) + VideoCapture with optional audio.
 */
class CameraXController(private val context: Context) {

    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val _frames = MutableSharedFlow<LiveFrame>(extraBufferCapacity = 1)
    val frames: Flow<LiveFrame> = _frames.asSharedFlow()

    @Volatile
    var isReady: Boolean = false
        private set

    private var provider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var recording: Recording? = null
    private var frameCounter = 0L
    private var lastEmitMs = 0L
    private var frameIntervalMs = 1_000L

    fun attach(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        onReady: (Boolean) -> Unit
    ) {
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                cameraProvider.unbindAll()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }
                val recorder = Recorder.Builder()
                    .setQualitySelector(
                        QualitySelector.from(
                            Quality.HD,
                            FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                        )
                    )
                    .build()
                val capture = VideoCapture.withOutput(recorder)
                videoCapture = capture
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(analysisExecutor) { imageProxy -> analyzeFrame(imageProxy) }
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    capture,
                    analysis
                )
                isReady = true
                Log.d(TAG, "camera ready")
                onReady(true)
            } catch (e: Exception) {
                Log.w(TAG, "camera attach failed", e)
                isReady = false
                onReady(false)
            }
        }, mainExecutor)
    }

    fun detach() {
        isReady = false
        runCatching { recording?.close() }
        recording = null
        runCatching { provider?.unbindAll() }
        provider = null
        videoCapture = null
    }

    fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun startRecording(
        outputFile: File,
        withAudio: Boolean,
        onFinished: (Boolean, String?) -> Unit
    ): Boolean {
        val capture = videoCapture ?: return false
        return try {
            val options = FileOutputOptions.Builder(outputFile).build()
            var pending = capture.output.prepareRecording(context, options)
            if (withAudio && hasAudioPermission()) {
                pending = pending.withAudioEnabled()
            }
            recording = pending.start(mainExecutor, Consumer<VideoRecordEvent> { event ->
                if (event is VideoRecordEvent.Finalize) {
                    recording = null
                    if (!event.hasError()) {
                        onFinished(true, null)
                    } else {
                        val message = event.cause?.message ?: "录制错误 ${event.error}"
                        Log.w(TAG, "recording finalize error ${event.error}: $message", event.cause)
                        onFinished(false, message)
                    }
                }
            })
            true
        } catch (e: Exception) {
            Log.w(TAG, "startRecording failed", e)
            false
        }
    }

    fun stopRecording() {
        runCatching { recording?.stop() }.onFailure {
            Log.w(TAG, "stopRecording failed", it)
        }
    }

    @OptIn(ExperimentalGetImage::class)
    private fun analyzeFrame(imageProxy: ImageProxy) {
        try {
            if (!isReady) return
            val now = System.currentTimeMillis()
            if (now - lastEmitMs < frameIntervalMs) return
            val nv21 = toNv21(imageProxy) ?: return
            val width = imageProxy.width
            val height = imageProxy.height
            if (width <= 0 || height <= 0) return
            val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            val out = ByteArrayOutputStream()
            val compressed = yuv.compressToJpeg(Rect(0, 0, width, height), 75, out)
            if (!compressed) return
            lastEmitMs = now
            val frame = LiveFrame(
                frameId = frameCounter++,
                timestampMs = now,
                jpeg = out.toByteArray(),
                sourceWidth = width,
                sourceHeight = height
            )
            _frames.tryEmit(frame)
        } catch (e: Exception) {
            Log.w(TAG, "analyzeFrame failed", e)
        } finally {
            imageProxy.close()
        }
    }

    @OptIn(ExperimentalGetImage::class)
    private fun toNv21(imageProxy: ImageProxy): ByteArray? {
        val mediaImage = imageProxy.image ?: return null
        val width = imageProxy.width
        val height = imageProxy.height
        val ySize = width * height
        val out = ByteArray(ySize + width * height / 2)
        val yPlane = mediaImage.planes[0]
        val uPlane = mediaImage.planes[1]
        val vPlane = mediaImage.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        var pos = 0
        for (row in 0 until height) {
            val rowStart = row * yPlane.rowStride
            for (col in 0 until width) {
                out[pos++] = yBuffer.get(rowStart + col * yPlane.pixelStride)
            }
        }
        val chromaHeight = height / 2
        val chromaWidth = width / 2
        for (row in 0 until chromaHeight) {
            for (col in 0 until chromaWidth) {
                val uIndex = row * uPlane.rowStride + col * uPlane.pixelStride
                val vIndex = row * vPlane.rowStride + col * vPlane.pixelStride
                out[pos++] = vBuffer.get(vIndex)
                out[pos++] = uBuffer.get(uIndex)
            }
        }
        return out
    }

    companion object {
        private const val TAG = "SceneCueCamera"
    }
}
