package com.scenecue.capture

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.google.ar.core.Camera
import com.google.ar.core.CameraConfig
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.NotYetAvailableException
import com.scenecue.platform.ar.ArCoreObservationMapper
import com.scenecue.spatial.ar.ArCoreCoordinateMath
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

internal data class LiveState(
    val tracking: String,
    val intrinsics: Intrinsics?,
    val pose: PoseWc?,
    val frameTimestampNs: Long,
    val offset: OriginOffset?,
    val pendingBurstRemaining: Int,
    val pendingEvalLabel: String?,
    val isRecording: Boolean = false,
    val recordedFrames: Int = 0,
    val recordedTrackingFrames: Int = 0,
    val recordedDurationSec: Float = 0f,
    val maxStepTranslationM: Float = 0f
)

internal data class VideoStopEvent(
    val frameCount: Int,
    val trackingFrames: Int,
    val droppedFrames: Int,
    val durationSec: Float,
    val maxStepTranslationM: Float,
    val error: String? = null
)

private data class VideoStartRequest(
    val outputFile: File,
    val width: Int,
    val height: Int,
    val bitrateBps: Int,
    val fps: Int
)

internal data class BurstRequest(
    val stopId: String,
    val expected: Int,
    var done: Int = 0,
    var lastCaptureNs: Long = 0L,
    var deadlineNs: Long = 0L
)

internal data class EvalRequest(val label: String, var deadlineNs: Long = 0L)

internal data class BurstDoneEvent(val stopId: String, val saved: Int, val expected: Int, val timedOut: Boolean)

internal data class CapturedFrame(
    val split: String,
    val evalLabel: String?,
    val stopId: String?,
    val burstIndex: Int?,
    val frameTimestampNs: Long,
    val imageTimestampNs: Long,
    val tracking: String,
    val pose: PoseWc,
    val intrinsics: Intrinsics,
    val intrinsicsScaled: Boolean,
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val yRowStride: Int,
    val yPixelStride: Int,
    val u: ByteArray,
    val uRowStride: Int,
    val uPixelStride: Int,
    val v: ByteArray,
    val vRowStride: Int,
    val vPixelStride: Int,
    val depthWidth: Int,
    val depthHeight: Int,
    val depthMm: ShortArray?,
    val depthTimestampNs: Long,
    val confidence: ByteArray?,
    val confidenceTimestampNs: Long,
    val offset: OriginOffset?,
    val evalTargetErrorM: Float?,
    val evalOrientationErrorDeg: Float?
)

internal fun formatCameraConfig(config: CameraConfig): String = runCatching {
    val image = config.imageSize
    val texture = config.textureSize
    val fps = config.fpsRange
    "id=${config.cameraId} image=${image.width}x${image.height} texture=${texture.width}x${texture.height} " +
        "fps=${fps.lower}..${fps.upper} facing=${config.facingDirection} " +
        "depthSensor=${config.depthSensorUsage} stereo=${config.stereoCameraUsage}"
}.getOrElse { config.toString() }

private fun evalDisplayName(label: String): String = when (label) {
    "origin" -> "原位"
    "left" -> "左移"
    "right" -> "右移"
    else -> label
}

private fun mapPose(pose: com.google.ar.core.Pose): PoseWc =
    PoseWc.fromArCore(pose.tx(), pose.ty(), pose.tz(), pose.qx(), pose.qy(), pose.qz(), pose.qw())

private fun mapIntrinsics(intrinsics: com.google.ar.core.CameraIntrinsics): Intrinsics {
    val focal = intrinsics.focalLength
    val principal = intrinsics.principalPoint
    val dims = intrinsics.imageDimensions
    return Intrinsics(
        fx = focal[0],
        fy = focal[1],
        cx = principal[0],
        cy = principal[1],
        width = dims[0],
        height = dims[1]
    )
}

internal class CaptureRenderer(
    private val onLive: (LiveState) -> Unit,
    private val onCaptured: (CapturedFrame) -> Unit,
    private val onBurstDone: (BurstDoneEvent) -> Unit,
    private val onMessage: (String) -> Unit,
    private val onVideoPose: (VideoPoseRecord) -> Unit = {},
    private val onVideoStopped: (VideoStopEvent) -> Unit = {}
) : GLSurfaceView.Renderer {

    @Volatile
    private var session: Session? = null

    @Volatile
    private var originPose: PoseWc? = null

    @Volatile
    private var displayRotation: Int = Surface.ROTATION_0

    private var resumed = false
    private var displayGeometryDirty = true
    private var viewWidth = 1
    private var viewHeight = 1
    private var textureId = 0
    private var program = 0
    private var aPosition = -1
    private var aTexCoord = -1
    private var uTexture = -1
    private var quadCoords: FloatBuffer? = null
    private var quadTexCoords: FloatBuffer? = null
    private var transformedTexCoords: FloatBuffer? = null
    private var imageQuadCoords: FloatBuffer? = null
    private var encoderTexCoords: FloatBuffer? = null
    private var lastLivePostMs = 0L
    private var lastErrorPostMs = 0L

    private val lock = Any()
    private var burst: BurstRequest? = null
    private var eval: EvalRequest? = null
    private var pendingVideoStart: VideoStartRequest? = null
    private var pendingVideoStop: Boolean = false

    // GL-thread-only video encoder state
    private var videoEncoder: GlVideoEncoder? = null
    private var recordWidth: Int = VIDEO_CAPTURE_WIDTH
    private var recordHeight: Int = VIDEO_CAPTURE_HEIGHT
    private var recordFrameIndex: Int = 0
    private var recordTrackingFrames: Int = 0
    private var recordDroppedFrames: Int = 0
    private var recordFirstTsNs: Long = 0L
    private var recordLastTsNs: Long = 0L
    private var recordLastPtsNs: Long = 0L
    private var recordMaxStepM: Float = 0f
    private var lastRecordedPose: PoseWc? = null

    fun setSession(newSession: Session?) {
        if (session !== newSession) {
            resumed = false
            displayGeometryDirty = true
            lastLivePostMs = 0L
        }
        session = newSession
    }

    fun startVideoRecording(
        outputFile: File,
        width: Int = VIDEO_CAPTURE_WIDTH,
        height: Int = VIDEO_CAPTURE_HEIGHT,
        bitrateBps: Int = VIDEO_CAPTURE_BITRATE_BPS,
        fps: Int = VIDEO_CAPTURE_FPS
    ) {
        synchronized(lock) {
            pendingVideoStart = VideoStartRequest(outputFile, width, height, bitrateBps, fps)
            pendingVideoStop = false
        }
    }

    fun stopVideoRecording() {
        synchronized(lock) {
            pendingVideoStop = true
            pendingVideoStart = null
        }
    }

    /** Immediately stop and flush the active video encoder. Must be called on the GL thread. */
    fun stopVideoRecordingNow() {
        synchronized(lock) {
            pendingVideoStart = null
            pendingVideoStop = false
        }
        if (videoEncoder != null) {
            stopVideoEncoderOnGlThread(error = null)
        }
    }

    fun setDisplayRotation(rotation: Int) {
        if (displayRotation != rotation) {
            displayRotation = rotation
            displayGeometryDirty = true
        }
    }

    fun setOrigin(pose: PoseWc?) {
        originPose = pose
    }

    fun requestBurst(stopId: String, expected: Int) {
        synchronized(lock) {
            burst = BurstRequest(stopId = stopId, expected = expected)
            eval = null
        }
    }

    fun requestEval(label: String) {
        synchronized(lock) {
            eval = EvalRequest(label = label)
        }
    }

    fun cancelPending() {
        synchronized(lock) {
            burst = null
            eval = null
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        textureId = createExternalTexture()
        program = createProgram(VERTEX_SHADER, FRAGMENT_SHADER)
        if (program != 0) {
            aPosition = GLES20.glGetAttribLocation(program, "a_Position")
            aTexCoord = GLES20.glGetAttribLocation(program, "a_TexCoord")
            uTexture = GLES20.glGetUniformLocation(program, "sTexture")
        }
        quadCoords = createFloatBuffer(QUAD_COORDS)
        quadTexCoords = createFloatBuffer(QUAD_TEXCOORDS)
        transformedTexCoords = createFloatBuffer(FloatArray(8))
        imageQuadCoords = createFloatBuffer(IMAGE_QUAD_TEXCOORDS)
        encoderTexCoords = createFloatBuffer(FloatArray(8))
        displayGeometryDirty = true
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewWidth = width.coerceAtLeast(1)
        viewHeight = height.coerceAtLeast(1)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
        displayGeometryDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        processPendingVideoRequestsOnGlThread()
        val s = session ?: return
        try {
            if (!resumed) {
                s.setCameraTextureName(textureId)
                s.resume()
                resumed = true
                displayGeometryDirty = true
            }
            if (displayGeometryDirty) {
                s.setDisplayGeometry(displayRotation, viewWidth, viewHeight)
                displayGeometryDirty = false
            }
            val frame = s.update()
            drawBackground(frame)
            handleFrame(frame)
            recordVideoFrameIfActive(frame)
        } catch (e: Throwable) {
            val now = SystemClock.uptimeMillis()
            if (now - lastErrorPostMs > 1500L) {
                lastErrorPostMs = now
                onMessage("ARCore 运行异常：${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    private fun processPendingVideoRequestsOnGlThread() {
        val startReq: VideoStartRequest?
        val shouldStop: Boolean
        synchronized(lock) {
            startReq = pendingVideoStart
            pendingVideoStart = null
            shouldStop = pendingVideoStop
            pendingVideoStop = false
        }
        if (shouldStop && videoEncoder != null) {
            stopVideoEncoderOnGlThread(error = null)
        }
        if (startReq != null) {
            if (videoEncoder != null) {
                stopVideoEncoderOnGlThread(error = null)
            }
            try {
                val enc = GlVideoEncoder(
                    outputFile = startReq.outputFile,
                    width = startReq.width,
                    height = startReq.height,
                    bitrateBps = startReq.bitrateBps,
                    fps = startReq.fps
                )
                enc.startOnGlThread()
                videoEncoder = enc
                recordWidth = startReq.width
                recordHeight = startReq.height
                recordFrameIndex = 0
                recordTrackingFrames = 0
                recordDroppedFrames = 0
                recordFirstTsNs = 0L
                recordLastTsNs = 0L
                recordLastPtsNs = 0L
                recordMaxStepM = 0f
                lastRecordedPose = null
            } catch (t: Throwable) {
                videoEncoder = null
                onVideoStopped(
                    VideoStopEvent(
                        frameCount = 0,
                        trackingFrames = 0,
                        droppedFrames = 0,
                        durationSec = 0f,
                        maxStepTranslationM = 0f,
                        error = "${t.javaClass.simpleName}: ${t.message}"
                    )
                )
            }
        }
    }

    private fun stopVideoEncoderOnGlThread(error: String?) {
        val enc = videoEncoder
        videoEncoder = null
        val frames = recordFrameIndex
        val trackingFrames = recordTrackingFrames
        val droppedFrames = recordDroppedFrames
        val durationSec = if (frames > 0) recordLastPtsNs / 1_000_000_000f else 0f
        val maxStep = recordMaxStepM
        runCatching { enc?.stopOnGlThread() }
            .onFailure { t -> Log.w(TAG, "stopVideoEncoderOnGlThread warning: ${t.message}") }
        onVideoStopped(
            VideoStopEvent(
                frameCount = frames,
                trackingFrames = trackingFrames,
                droppedFrames = droppedFrames,
                durationSec = durationSec,
                maxStepTranslationM = maxStep,
                error = error
            )
        )
    }

    private fun recordVideoFrameIfActive(frame: Frame) {
        val enc = videoEncoder ?: return
        val frameTs = frame.timestamp
        if (frameTs <= 0L || frameTs == recordLastTsNs) {
            return
        }
        val imgQuad = imageQuadCoords ?: return
        val encUvs = encoderTexCoords ?: return

        val ptsNs = if (recordFrameIndex == 0) {
            recordFirstTsNs = frameTs
            0L
        } else {
            val delta = frameTs - recordFirstTsNs
            if (delta > recordLastPtsNs) delta else recordLastPtsNs + 1_000_000L
        }

        val camera = frame.camera
        val isTracking = camera.trackingState == TrackingState.TRACKING
        val trackingName = if (isTracking) "TRACKING" else camera.trackingState.name
        val rawAr = if (isTracking) {
            runCatching {
                val p = camera.pose
                RawArPose(p.tx(), p.ty(), p.tz(), p.qx(), p.qy(), p.qz(), p.qw())
            }.getOrNull()
        } else {
            null
        }
        val cvPose = rawAr?.let {
            PoseWc.fromArCore(it.tx, it.ty, it.tz, it.qx, it.qy, it.qz, it.qw)
        }
        val baseIntr = runCatching { mapIntrinsics(camera.imageIntrinsics) }.getOrNull()
        val scaledIntrPair = baseIntr?.let { scaleIntrinsicsToSize(it, recordWidth, recordHeight) }

        try {
            imgQuad.position(0)
            encUvs.position(0)
            frame.transformCoordinates2d(
                Coordinates2d.IMAGE_NORMALIZED,
                imgQuad,
                Coordinates2d.TEXTURE_NORMALIZED,
                encUvs
            )
            encUvs.position(0)
            enc.encodeFrame(ptsNs) {
                drawWithTexCoords(encUvs)
            }
            GLES20.glViewport(0, 0, viewWidth, viewHeight)
        } catch (t: Throwable) {
            recordDroppedFrames++
            GLES20.glViewport(0, 0, viewWidth, viewHeight)
            val now = SystemClock.uptimeMillis()
            if (now - lastErrorPostMs > 1500L) {
                lastErrorPostMs = now
                onMessage("视频编码帧失败：${t.javaClass.simpleName}: ${t.message}")
            }
            return
        }

        var stepTransM: Float? = null
        var stepRotDeg: Float? = null
        if (cvPose != null) {
            val prev = lastRecordedPose
            if (prev != null) {
                stepTransM = CaptureMath.distanceM(prev, cvPose)
                stepRotDeg = CaptureMath.rotationAngleDeg(prev, cvPose)
                if (stepTransM > recordMaxStepM) {
                    recordMaxStepM = stepTransM
                }
            }
            lastRecordedPose = cvPose
            recordTrackingFrames++
        }

        val rec = VideoPoseRecord(
            frameIndex = recordFrameIndex,
            timestampNs = frameTs,
            videoPtsUs = ptsNs / 1000L,
            tracking = trackingName,
            pose = cvPose,
            arCorePose = rawAr,
            intrinsics = scaledIntrPair?.first,
            intrinsicsScaled = scaledIntrPair?.second ?: false,
            stepTranslationM = stepTransM,
            stepRotationDeg = stepRotDeg
        )
        recordFrameIndex++
        recordLastTsNs = frameTs
        recordLastPtsNs = ptsNs
        onVideoPose(rec)
    }

    private fun handleFrame(frame: Frame) {
        val camera = frame.camera
        val tracking = camera.trackingState == TrackingState.TRACKING
        val pose = if (tracking) runCatching { mapPose(camera.pose) }.getOrNull() else null
        val intrinsics = runCatching { mapIntrinsics(camera.imageIntrinsics) }.getOrNull()
        val frameTs = frame.timestamp
        val nowNs = SystemClock.elapsedRealtimeNanos()
        val nowMs = SystemClock.uptimeMillis()

        if (nowMs - lastLivePostMs >= 100L) {
            lastLivePostMs = nowMs
            val origin = originPose
            val offset = if (tracking && pose != null && origin != null) {
                CaptureMath.offsetFromOrigin(origin, pose)
            } else null
            val pendingRemaining: Int
            val pendingEvalLabel: String?
            synchronized(lock) {
                pendingRemaining = burst?.let { it.expected - it.done } ?: 0
                pendingEvalLabel = eval?.label
            }
            onLive(
                LiveState(
                    tracking = if (tracking) "TRACKING" else camera.trackingState.name,
                    intrinsics = intrinsics,
                    pose = pose,
                    frameTimestampNs = frameTs,
                    offset = offset,
                    pendingBurstRemaining = pendingRemaining,
                    pendingEvalLabel = pendingEvalLabel,
                    isRecording = videoEncoder != null,
                    recordedFrames = recordFrameIndex,
                    recordedTrackingFrames = recordTrackingFrames,
                    recordedDurationSec = if (recordFrameIndex > 0) recordLastPtsNs / 1_000_000_000f else 0f,
                    maxStepTranslationM = recordMaxStepM
                )
            )
        }

        val origin = originPose
        var message: String? = null
        var burstDone: BurstDoneEvent? = null

        if (tracking && pose != null && intrinsics != null) {
            val evalReq = synchronized(lock) { eval }
            if (evalReq != null) {
                if (evalReq.deadlineNs == 0L) evalReq.deadlineNs = nowNs + 3_000_000_000L
                val off = origin?.let { CaptureMath.offsetFromOrigin(it, pose) }
                if (origin == null || off == null) {
                    synchronized(lock) { if (eval === evalReq) eval = null }
                    message = "eval 未保存：缺少起点"
                } else {
                    val check = CaptureMath.evalCheck(evalReq.label, off)
                    if (!check.ok) {
                        synchronized(lock) { if (eval === evalReq) eval = null }
                        message = "eval ${evalDisplayName(evalReq.label)} 未保存：${check.message}"
                    } else {
                        val cap = tryCapture(frame, camera, pose, intrinsics, frameTs, "eval", evalReq.label, null, null)
                        if (cap != null) {
                            synchronized(lock) { if (eval === evalReq) eval = null }
                            onCaptured(cap)
                        }
                    }
                }
            }

            val b = synchronized(lock) { burst }
            if (b != null) {
                if (b.deadlineNs == 0L) b.deadlineNs = nowNs + 8_000_000_000L
                if (nowNs > b.deadlineNs) {
                    synchronized(lock) { if (burst === b) burst = null }
                    burstDone = BurstDoneEvent(b.stopId, b.done, b.expected, true)
                } else if (frameTs > 0L && (b.done == 0 || frameTs - b.lastCaptureNs >= 350_000_000L)) {
                    val cap = tryCapture(frame, camera, pose, intrinsics, frameTs, "input", null, b.stopId, b.done + 1)
                    if (cap != null) {
                        b.done += 1
                        b.lastCaptureNs = frameTs
                        onCaptured(cap)
                        if (b.done >= b.expected) {
                            synchronized(lock) { if (burst === b) burst = null }
                            burstDone = BurstDoneEvent(b.stopId, b.done, b.expected, false)
                        }
                    }
                }
            }
        } else {
            val b = synchronized(lock) { burst }
            if (b != null) {
                if (b.deadlineNs == 0L) b.deadlineNs = nowNs + 8_000_000_000L
                if (nowNs > b.deadlineNs) {
                    synchronized(lock) { if (burst === b) burst = null }
                    burstDone = BurstDoneEvent(b.stopId, b.done, b.expected, true)
                }
            }
            val evalReq = synchronized(lock) { eval }
            if (evalReq != null) {
                if (evalReq.deadlineNs == 0L) evalReq.deadlineNs = nowNs + 3_000_000_000L
                if (nowNs > evalReq.deadlineNs) {
                    synchronized(lock) { if (eval === evalReq) eval = null }
                    message = "跟踪丢失，eval ${evalDisplayName(evalReq.label)} 未保存，请等画面稳定后重试"
                }
            }
        }
        message?.let { onMessage(it) }
        burstDone?.let { onBurstDone(it) }
    }

    private fun tryCapture(
        frame: Frame,
        camera: Camera,
        pose: PoseWc,
        intrinsicsIn: Intrinsics,
        frameTs: Long,
        split: String,
        evalLabel: String?,
        stopId: String?,
        burstIndex: Int?
    ): CapturedFrame? {
        val image = try {
            frame.acquireCameraImage()
        } catch (e: NotYetAvailableException) {
            return null
        } catch (e: Throwable) {
            onMessage("取 RGB 帧失败：${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        try {
            val w = image.width
            val h = image.height
            if (w <= 0 || h <= 0 || image.planes.size < 3) return null
            val yP = image.planes[0]
            val uP = image.planes[1]
            val vP = image.planes[2]
            val y = copyBuffer(yP.buffer)
            val u = copyBuffer(uP.buffer)
            val v = copyBuffer(vP.buffer)
            val yRowStride = yP.rowStride
            val yPixelStride = yP.pixelStride
            val uRowStride = uP.rowStride
            val uPixelStride = uP.pixelStride
            val vRowStride = vP.rowStride
            val vPixelStride = vP.pixelStride
            val imageTs = image.timestamp

            var intrinsics = intrinsicsIn
            var scaled = false
            if (intrinsics.width != w || intrinsics.height != h) {
                if (intrinsics.width > 0 && intrinsics.height > 0) {
                    val sx = w.toFloat() / intrinsics.width.toFloat()
                    val sy = h.toFloat() / intrinsics.height.toFloat()
                    intrinsics = Intrinsics(
                        fx = intrinsics.fx * sx,
                        fy = intrinsics.fy * sy,
                        cx = intrinsics.cx * sx,
                        cy = intrinsics.cy * sy,
                        width = w,
                        height = h
                    )
                    scaled = true
                } else {
                    return null
                }
            }

            var depthWidth = 0
            var depthHeight = 0
            var depthMm: ShortArray? = null
            var depthTs = 0L
            var confidence: ByteArray? = null
            var confTs = 0L
            try {
                val depthImage = frame.acquireDepthImage16Bits()
                try {
                    depthTs = depthImage.timestamp
                    val raw = ArCoreObservationMapper.readDepthRaw(depthImage)
                    if (raw != null) {
                        depthMm = raw
                        depthWidth = depthImage.width
                        depthHeight = depthImage.height
                    }
                } finally {
                    depthImage.close()
                }
                if (depthMm != null) {
                    try {
                        val confImage = frame.acquireRawDepthConfidenceImage()
                        try {
                            confidence = ArCoreObservationMapper.readConfidenceRaw(confImage)
                            confTs = confImage.timestamp
                        } finally {
                            confImage.close()
                        }
                    } catch (_: Throwable) {
                        confidence = null
                    }
                }
            } catch (_: Throwable) {
                depthMm = null
            }

            val origin = originPose
            val offset = origin?.let { CaptureMath.offsetFromOrigin(it, pose) }
            val evalErr = if (split == "eval" && evalLabel != null && offset != null) {
                CaptureMath.evalTargetErrorM(evalLabel, offset)
            } else null

            return CapturedFrame(
                split = split,
                evalLabel = evalLabel,
                stopId = stopId,
                burstIndex = burstIndex,
                frameTimestampNs = frameTs,
                imageTimestampNs = imageTs,
                tracking = "TRACKING",
                pose = pose,
                intrinsics = intrinsics,
                intrinsicsScaled = scaled,
                width = w,
                height = h,
                y = y,
                yRowStride = yRowStride,
                yPixelStride = yPixelStride,
                u = u,
                uRowStride = uRowStride,
                uPixelStride = uPixelStride,
                v = v,
                vRowStride = vRowStride,
                vPixelStride = vPixelStride,
                depthWidth = depthWidth,
                depthHeight = depthHeight,
                depthMm = depthMm,
                depthTimestampNs = depthTs,
                confidence = confidence,
                confidenceTimestampNs = confTs,
                offset = offset,
                evalTargetErrorM = evalErr,
                evalOrientationErrorDeg = if (split == "eval") offset?.rotationDeg else null
            )
        } catch (e: Throwable) {
            onMessage("读取帧数据失败：${e.javaClass.simpleName}: ${e.message}")
            return null
        } finally {
            runCatching { image.close() }
        }
    }

    private fun copyBuffer(buffer: ByteBuffer): ByteArray {
        val dup = buffer.duplicate()
        dup.rewind()
        val out = ByteArray(dup.remaining())
        dup.get(out)
        return out
    }

    private fun drawBackground(frame: Frame) {
        val imgQuad = imageQuadCoords
        val outTexCoords = transformedTexCoords
        if (imgQuad == null || outTexCoords == null || viewWidth <= 0 || viewHeight <= 0) {
            return
        }
        // Use the exact same upright, uncropped IMAGE_NORMALIZED -> TEXTURE_NORMALIZED mapping
        // as the video encoder, fit-centered at 16:9 so the viewfinder is strictly WYSIWYG.
        imgQuad.position(0)
        outTexCoords.position(0)
        frame.transformCoordinates2d(
            Coordinates2d.IMAGE_NORMALIZED,
            imgQuad,
            Coordinates2d.TEXTURE_NORMALIZED,
            outTexCoords
        )
        outTexCoords.position(0)

        val targetAspect = recordWidth.toFloat() / recordHeight.coerceAtLeast(1).toFloat()
        val viewAspect = viewWidth.toFloat() / viewHeight.toFloat()
        val vpW: Int
        val vpH: Int
        if (viewAspect > targetAspect) {
            vpH = viewHeight
            vpW = (viewHeight * targetAspect).toInt().coerceIn(1, viewWidth)
        } else {
            vpW = viewWidth
            vpH = (viewWidth / targetAspect).toInt().coerceIn(1, viewHeight)
        }
        val vpX = (viewWidth - vpW) / 2
        val vpY = (viewHeight - vpH) / 2

        GLES20.glViewport(vpX, vpY, vpW, vpH)
        drawWithTexCoords(outTexCoords)
        GLES20.glViewport(0, 0, viewWidth, viewHeight)
    }

    private fun drawWithTexCoords(texCoords: FloatBuffer) {
        val prog = program
        val coords = quadCoords
        if (prog == 0 || textureId == 0 || coords == null) {
            return
        }
        coords.position(0)
        texCoords.position(0)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, coords)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glEnableVertexAttribArray(aTexCoord)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPosition)
        GLES20.glDisableVertexAttribArray(aTexCoord)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    private fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val id = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, id)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return id
    }

    private fun createFloatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }

    private fun createProgram(vertexSource: String, fragmentSource: String): Int {
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        if (vertex == 0 || fragment == 0) return 0
        val link = GLES20.glCreateProgram()
        GLES20.glAttachShader(link, vertex)
        GLES20.glAttachShader(link, fragment)
        GLES20.glLinkProgram(link)
        val status = IntArray(1)
        GLES20.glGetProgramiv(link, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vertex)
        GLES20.glDeleteShader(fragment)
        if (status[0] == 0) {
            Log.w(TAG, "program link failed: ${GLES20.glGetProgramInfoLog(link)}")
            GLES20.glDeleteProgram(link)
            return 0
        }
        return link
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            Log.w(TAG, "shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    companion object {
        private const val TAG = "SceneCueCapture"

        private val QUAD_COORDS = floatArrayOf(
            -1f, -1f,
            1f, -1f,
            -1f, 1f,
            1f, 1f
        )

        private val QUAD_TEXCOORDS = floatArrayOf(
            0f, 0f,
            1f, 0f,
            0f, 1f,
            1f, 1f
        )

        // Matches QUAD_COORDS [(-1,-1), (1,-1), (-1,1), (1,1)] in ARCore IMAGE_NORMALIZED space
        // where (0,0) is top-left and (1,1) is bottom-right, so the MP4 stays upright and uncropped.
        private val IMAGE_QUAD_TEXCOORDS = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )

        private const val VERTEX_SHADER = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
                gl_Position = a_Position;
                v_TexCoord = a_TexCoord;
            }
        """

        private const val FRAGMENT_SHADER = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, v_TexCoord);
            }
        """
    }
}
