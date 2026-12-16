package com.scenecue.platform.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.hardware.camera2.CameraCharacteristics
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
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
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.util.Consumer
import androidx.lifecycle.LifecycleOwner
import com.scenecue.domain.live.LiveFrame
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * CameraX owner for the G1.4 real-camera path: PreviewView + 1 fps JPEG ImageAnalysis
 * frames + either VideoCapture (video mode) or ImageCapture (photo mode), plus zoom,
 * focal-length, tap-to-focus, AE-AF and exposure-compensation controls.
 */
class CameraXController(private val context: Context) {

    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val _frames = MutableSharedFlow<LiveFrame>(extraBufferCapacity = 1)
    val frames: Flow<LiveFrame> = _frames.asSharedFlow()

    private val _controlState = MutableStateFlow(CameraControlState())
    val controlState: StateFlow<CameraControlState> = _controlState.asStateFlow()

    @Volatile
    var isReady: Boolean = false
        private set

    private var provider: ProcessCameraProvider? = null
    private var lifecycleOwnerRef: LifecycleOwner? = null
    private var previewViewRef: PreviewView? = null
    private var camera: Camera? = null
    private var previewUseCase: Preview? = null
    private var analysisUseCase: ImageAnalysis? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var imageCapture: ImageCapture? = null
    private var recording: Recording? = null
    private var currentMode: CameraCaptureMode = CameraCaptureMode.VIDEO
    private var baseFocal35mm: Int? = null
    private var frameCounter = 0L
    private var lastEmitMs = 0L
    private val frameIntervalMs = 1_000L
    private var currentRotation: Int = Surface.ROTATION_0
    private var sessionStartElapsedMs: Long = 0L

    fun attach(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        rotation: Int = Surface.ROTATION_0,
        onReady: (Boolean) -> Unit
    ) {
        currentRotation = rotation
        lifecycleOwnerRef = lifecycleOwner
        previewViewRef = previewView
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val cameraProvider = future.get()
                provider = cameraProvider
                bindSession(currentMode)
                frameCounter = 0L
                lastEmitMs = 0L
                sessionStartElapsedMs = SystemClock.elapsedRealtime()
                isReady = true
                _controlState.update { it.copy(ready = true, captureMode = currentMode) }
                Log.d(TAG, "camera ready rotation=$rotation mode=$currentMode")
                onReady(true)
            } catch (e: Exception) {
                Log.w(TAG, "camera attach failed", e)
                isReady = false
                _controlState.update { it.copy(ready = false) }
                onReady(false)
            }
        }, mainExecutor)
    }

    /** Rebuild the session for photo or video capture mode, keeping analysis frames flowing. */
    fun setCaptureMode(mode: CameraCaptureMode) {
        if (mode == currentMode) return
        if (!isReady) {
            currentMode = mode
            _controlState.update { it.copy(captureMode = mode) }
            return
        }
        if (recording != null || _controlState.value.photoCapturing) {
            Log.d(TAG, "ignore capture mode switch while capturing")
            return
        }
        mainExecutor.execute {
            val previous = currentMode
            try {
                bindSession(mode)
                _controlState.update { it.copy(captureMode = mode, ready = true) }
                Log.d(TAG, "capture mode switched to $mode")
            } catch (e: Exception) {
                Log.w(TAG, "capture mode switch failed, restoring $previous", e)
                runCatching { bindSession(previous) }
                _controlState.update { it.copy(captureMode = previous) }
            }
        }
    }

    private fun bindSession(mode: CameraCaptureMode) {
        val provider = provider ?: error("camera provider missing")
        val lifecycleOwner = lifecycleOwnerRef ?: error("lifecycle owner missing")
        val previewView = previewViewRef ?: error("preview view missing")
        provider.unbindAll()
        recording = null
        val preview = Preview.Builder()
            .setTargetRotation(currentRotation)
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }
        previewUseCase = preview
        val analysis = ImageAnalysis.Builder()
            .setTargetRotation(currentRotation)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { useCase ->
                useCase.setAnalyzer(analysisExecutor) { imageProxy -> analyzeFrame(imageProxy) }
            }
        analysisUseCase = analysis
        videoCapture = null
        imageCapture = null
        camera = if (mode == CameraCaptureMode.PHOTO) {
            val photo = ImageCapture.Builder()
                .setTargetRotation(currentRotation)
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            imageCapture = photo
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                photo,
                analysis
            )
        } else {
            val recorder = Recorder.Builder()
                .setQualitySelector(
                    QualitySelector.from(
                        Quality.HD,
                        FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                    )
                )
                .build()
            val capture = VideoCapture.withOutput(recorder)
            capture.targetRotation = currentRotation
            videoCapture = capture
            provider.bindToLifecycle(
                lifecycleOwner,
                CameraSelector.DEFAULT_BACK_CAMERA,
                preview,
                capture,
                analysis
            )
        }
        currentMode = mode
        updateCapabilities()
    }

    private fun updateCapabilities() {
        val cam = camera ?: return
        val zoom = cam.cameraInfo.zoomState.value
        val minZoom = zoom?.minZoomRatio ?: 1f
        val maxZoom = zoom?.maxZoomRatio ?: 1f
        val currentZoom = (zoom?.zoomRatio ?: 1f).coerceIn(minZoom, maxZoom)
        val exposure = cam.cameraInfo.exposureState
        val supported = exposure.isExposureCompensationSupported
        val range = exposure.exposureCompensationRange
        val step = exposure.exposureCompensationStep
        val stepEv = if (step.denominator != 0) {
            step.numerator.toFloat() / step.denominator.toFloat()
        } else {
            0f
        }
        val index = if (supported) exposure.exposureCompensationIndex else 0
        val base35 = baseFocal35mm ?: computeBaseFocal35mm(cam).also { baseFocal35mm = it }
        _controlState.update {
            it.copy(
                ready = true,
                captureMode = currentMode,
                zoomRatio = currentZoom,
                minZoomRatio = minZoom,
                maxZoomRatio = maxZoom,
                focalLengthMm = base35?.let { base -> (base * currentZoom).roundToInt() },
                minFocalLengthMm = base35?.let { base -> (base * minZoom).roundToInt() },
                maxFocalLengthMm = base35?.let { base -> (base * maxZoom).roundToInt() },
                exposureSupported = supported,
                exposureIndex = index,
                minExposureIndex = if (supported) range.lower else 0,
                maxExposureIndex = if (supported) range.upper else 0,
                exposureEv = index * stepEv
            )
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun computeBaseFocal35mm(cam: Camera): Int? {
        return runCatching {
            val info = Camera2CameraInfo.from(cam.cameraInfo)
            val focalLengths = info.getCameraCharacteristic(
                CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS
            ) ?: return null
            val focal = focalLengths.firstOrNull()?.takeIf { it > 0f } ?: return null
            val sensorSize = info.getCameraCharacteristic(
                CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE
            ) ?: return null
            val width = sensorSize.width.toDouble()
            val height = sensorSize.height.toDouble()
            val diagonal = hypot(width, height)
            if (diagonal <= 0.0) return null
            val equivalent = focal / diagonal * 43.266
            equivalent.roundToInt().takeIf { it in 5..300 }
        }.getOrNull()
    }

    fun setZoomRatio(ratio: Float) {
        val cam = camera ?: return
        val state = _controlState.value
        val clamped = ratio.coerceIn(state.minZoomRatio, state.maxZoomRatio)
        runCatching { cam.cameraControl.setZoomRatio(clamped) }
        _controlState.update {
            it.copy(
                zoomRatio = clamped,
                focalLengthMm = baseFocal35mm?.let { base -> (base * clamped).roundToInt() }
            )
        }
    }

    fun zoomBy(factor: Float) {
        if (factor <= 0f || factor.isNaN() || factor.isInfinite()) return
        setZoomRatio(_controlState.value.zoomRatio * factor)
    }

    fun focusAtNormalized(nx: Float, ny: Float) {
        val cam = camera ?: return
        val previewView = previewViewRef ?: return
        val width = previewView.width
        val height = previewView.height
        if (width <= 0 || height <= 0) return
        val point = previewView.meteringPointFactory.createPoint(
            nx.coerceIn(0f, 1f) * width,
            ny.coerceIn(0f, 1f) * height
        )
        val action = FocusMeteringAction.Builder(
            point,
            FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
        )
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        _controlState.update { it.copy(focusActive = true) }
        val future = runCatching { cam.cameraControl.startFocusAndMetering(action) }.getOrNull()
        if (future == null) {
            _controlState.update { it.copy(focusActive = false) }
            return
        }
        future.addListener({
            runCatching { future.get() }
            _controlState.update { it.copy(focusActive = false) }
        }, mainExecutor)
    }

    fun setExposureIndex(index: Int) {
        val cam = camera ?: return
        val state = _controlState.value
        if (!state.exposureSupported) return
        val clamped = index.coerceIn(state.minExposureIndex, state.maxExposureIndex)
        val exposure = cam.cameraInfo.exposureState
        val step = exposure.exposureCompensationStep
        val stepEv = if (step.denominator != 0) {
            step.numerator.toFloat() / step.denominator.toFloat()
        } else {
            0f
        }
        runCatching { cam.cameraControl.setExposureCompensationIndex(clamped) }
        _controlState.update {
            it.copy(
                exposureIndex = clamped,
                exposureEv = clamped * stepEv
            )
        }
    }

    fun adjustExposure(delta: Int) {
        setExposureIndex(_controlState.value.exposureIndex + delta)
    }

    fun takePhoto(
        outputFile: File,
        onFinished: (Boolean, String?) -> Unit
    ): Boolean {
        val capture = imageCapture ?: return false
        if (_controlState.value.photoCapturing) return false
        _controlState.update { it.copy(photoCapturing = true) }
        return try {
            val options = ImageCapture.OutputFileOptions.Builder(outputFile).build()
            capture.takePicture(
                options,
                mainExecutor,
                object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                        _controlState.update { it.copy(photoCapturing = false) }
                        onFinished(true, null)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        _controlState.update { it.copy(photoCapturing = false) }
                        Log.w(TAG, "takePhoto failed", exception)
                        onFinished(false, exception.message ?: "拍照失败")
                    }
                }
            )
            true
        } catch (e: Exception) {
            Log.w(TAG, "takePhoto failed to start", e)
            _controlState.update { it.copy(photoCapturing = false) }
            false
        }
    }

    /** Update Preview / ImageAnalysis / active capture target rotation when display rotates. */
    fun updateTargetRotation(rotation: Int) {
        if (currentRotation == rotation) return
        currentRotation = rotation
        runCatching { previewUseCase?.targetRotation = rotation }
        runCatching { analysisUseCase?.targetRotation = rotation }
        runCatching { videoCapture?.targetRotation = rotation }
        runCatching { imageCapture?.targetRotation = rotation }
        Log.d(TAG, "target rotation updated to $rotation")
    }

    fun detach() {
        isReady = false
        runCatching { recording?.close() }
        recording = null
        runCatching { provider?.unbindAll() }
        provider = null
        camera = null
        previewUseCase = null
        analysisUseCase = null
        videoCapture = null
        imageCapture = null
        baseFocal35mm = null
        _controlState.update {
            CameraControlState(
                captureMode = it.captureMode,
                zoomRatio = 1f,
                minZoomRatio = 1f,
                maxZoomRatio = 1f
            )
        }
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
            val rotationDegrees = imageProxy.imageInfo.rotationDegrees
            val jpegBytes = if (rotationDegrees == 0) {
                out.toByteArray()
            } else {
                rotateJpeg(out.toByteArray(), rotationDegrees)
            }
            lastEmitMs = now
            val widthOut: Int
            val heightOut: Int
            if (rotationDegrees == 90 || rotationDegrees == 270) {
                widthOut = height
                heightOut = width
            } else {
                widthOut = width
                heightOut = height
            }
            val frame = LiveFrame(
                frameId = frameCounter++,
                timestampMs = (SystemClock.elapsedRealtime() - sessionStartElapsedMs).coerceAtLeast(0L),
                jpeg = jpegBytes,
                sourceWidth = widthOut,
                sourceHeight = heightOut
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

    private fun rotateJpeg(jpeg: ByteArray, degrees: Int): ByteArray {
        val source = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        var rotated: Bitmap? = null
        return try {
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            val result = Bitmap.createBitmap(
                source,
                0,
                0,
                source.width,
                source.height,
                matrix,
                true
            )
            rotated = result
            val out = ByteArrayOutputStream()
            result.compress(Bitmap.CompressFormat.JPEG, 75, out)
            out.toByteArray()
        } catch (e: Exception) {
            Log.w(TAG, "rotateJpeg failed", e)
            jpeg
        } finally {
            if (rotated != null && rotated !== source) rotated.recycle()
            source.recycle()
        }
    }

    companion object {
        private const val TAG = "SceneCueCamera"
    }
}
