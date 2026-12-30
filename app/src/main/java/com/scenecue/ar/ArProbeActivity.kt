package com.scenecue.ar

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.Color
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.graphics.Typeface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.scenecue.SceneCueApp
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.CameraRequirements
import com.scenecue.domain.model.FramingSpec
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.NormalizedBox
import com.scenecue.spatial.contract.ShotSpatialGoal
import com.scenecue.spatial.contract.SpatialGuidanceState
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.exceptions.NotYetAvailableException
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import com.scenecue.BuildConfig
import com.scenecue.platform.ar.ArCoreCapabilityProbe
import com.scenecue.platform.ar.ArCoreObservationMapper
import com.scenecue.platform.ar.ArCoreRecordingController
import com.scenecue.platform.ar.ArCoreSessionController
import com.scenecue.platform.ar.ObservationDumpMetadata
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.platform.ar.ObservationDumpRecorder
import com.scenecue.platform.perception.MlKitSubjectDetector
import com.scenecue.platform.sensor.ImuSensorController
import com.scenecue.spatial.contract.CalibrationMetadata
import com.scenecue.spatial.contract.DepthAlignmentMetadata
import com.scenecue.spatial.contract.DepthBuffer
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.RgbFrameMetadata
import com.scenecue.spatial.contract.SpatialCapabilities
import com.scenecue.spatial.contract.SpatialObservationFrame
import com.scenecue.spatial.contract.SpatialSessionState
import com.scenecue.spatial.contract.SpatialTier
import com.scenecue.spatial.contract.VirtualPreviewPacket
import com.scenecue.spatial.core.CameraModel
import com.scenecue.spatial.core.CloudAccumulator
import com.scenecue.spatial.core.CloudPoint
import com.scenecue.spatial.core.ColoredPointCloud
import com.scenecue.spatial.core.DepthLayerSplitter
import com.scenecue.spatial.core.FramingTarget
import com.scenecue.spatial.core.OcclusionDecisionKind
import com.scenecue.spatial.core.OcclusionDecisionRunner
import com.scenecue.spatial.core.PoseWC
import com.scenecue.spatial.core.RenderOptions
import com.scenecue.spatial.core.RgbdFrame
import com.scenecue.spatial.core.Vec3
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * G2-A debug probe: checks ARCore availability/install state, creates a real ARCore Session
 * with plane finding and depth (when supported), renders the ARCore camera background with
 * a minimal OES texture shader, and reports real pose/intrinsics/camera/depth data.
 *
 * It intentionally does not touch CameraX; MainActivity's CameraX lifecycle is stopped while
 * this Activity is in the foreground. If ARCore cannot own the camera at the same time as
 * CameraX, this probe will still show whether ARCore itself works and what data quality the
 * device provides.
 */
class ArProbeActivity : ComponentActivity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var statusView: TextView
    private lateinit var renderer: ArProbeRenderer

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startProbeWhenReady()
        } else {
            resetSpatialEngineUnavailable("AR 空间走位不可用：相机权限被拒绝")
            updateStaticStatus("相机权限被拒绝，无法启动 ARCore 探针")
        }
    }

    private val arController by lazy { ArCoreSessionController(this) }
    private val capabilityProbe by lazy { ArCoreCapabilityProbe(this) }
    private val appContainer by lazy { (application as SceneCueApp).container }
    private val spatialEngine by lazy { appContainer.spatialEngine }
    private val imuSensor by lazy { ImuSensorController(this) }
    private val recordingController by lazy { ArCoreRecordingController(this) }
    private val subjectDetector by lazy { MlKitSubjectDetector() }
    private val detectScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val detectInFlight = AtomicBoolean(false)
    private val spatialObservationInFlight = AtomicBoolean(false)
    @Volatile
    private var pendingSpatialObservation: SpatialObservationFrame? = null
    @Volatile
    private var latestSubjects: List<ObservedSubject2D> = emptyList()
    @Volatile
    private var spatialTargetSubjectIds: List<String> = emptyList()
    @Volatile
    private var spatialTargetNames: List<String> = emptyList()
    @Volatile
    private var spatialTargetShotId: String? = null
    private var dumpRecorder: ObservationDumpRecorder? = null
    private var dumpStatus: String = "not started"
    private var session: Session? = null
    private var installRequested = false
    private var glResumed = false
    private var cameraPermissionRequested = false
    private var retryCount = 0
    private var staticInfo: String = ""
    private var lastRuntime: String = ""
    private var lastFrame: ArProbeFrame? = null
    private var lastSavedAt = 0L
    private var arRecordTestStatus: String = "not run"
    private var concurrentCameraStatus: String = "not run"
    private var occlusionDecisionStatus: String = "not run"
    private val occlusionDecisionLock = Any()
    private val occlusionDecisionInFlight = AtomicBoolean(false)
    private val recentObservationFrames = ArrayDeque<SpatialObservationFrame>()
    private var decisionMode: Boolean = false
    private var decisionHud: TextView? = null
    private var decisionStats: TextView? = null
    private var previewStrip: LinearLayout? = null
    private val previewViews = mutableListOf<ImageView>()
    @Volatile
    private var decisionObservedFrames: Int = 0
    private var lastAutoDecisionAtMs: Long = 0L
    private var arRecordStopRunnable: Runnable? = null
    private val reportFile: File by lazy { File(filesDir, "ar_probe_report.txt") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        decisionMode = intent.getBooleanExtra(EXTRA_DECISION_MODE, false)
        title = if (decisionMode) "AR 实景走位" else "ARCore 空间探针"
        if (decisionMode) {
            setupSpatialDecision()
        }
        renderer = ArProbeRenderer(
            onUpdate = { frame ->
                runOnUiThread {
                    lastFrame = frame
                    lastRuntime = formatRuntime(frame)
                    refreshStatusText()
                    if (decisionMode) updateDecisionStats(frame)
                    maybeSaveReport()
                }
            },
            onObservation = { observation ->
                dumpRecorder?.enqueue(observation)
                if (decisionMode) {
                    decisionObservedFrames++
                    submitSpatialObservation(observation)
                }
                if (observation.tracking == TrackingStatus.TRACKING && observation.depth != null) {
                    synchronized(occlusionDecisionLock) {
                        recentObservationFrames.addLast(observation)
                        while (recentObservationFrames.size > OCCLUSION_MAX_FRAMES) {
                            recentObservationFrames.removeFirst()
                        }
                    }
                }
                val jpeg = observation.keyframeRgbJpeg
                if (observation.tracking == TrackingStatus.TRACKING && jpeg != null) {
                    if (detectInFlight.compareAndSet(false, true)) {
                        detectScope.launch {
                            try {
                                latestSubjects = subjectDetector.detect(jpeg)
                            } catch (_: Throwable) {
                                // Detection failure is non-fatal; observation stream continues.
                            } finally {
                                detectInFlight.set(false)
                            }
                        }
                    }
                } else if (observation.tracking != TrackingStatus.TRACKING) {
                    latestSubjects = emptyList()
                }
            },
            imuProvider = { imuSensor.latest },
            subjectsProvider = { spatialSubjectsForDecision() },
            onError = { message ->
                runOnUiThread { updateStaticStatus("ARCore 运行错误：$message") }
            },
            statsIntervalMs = if (decisionMode) 250L else 500L,
            sessionStateProvider = { arController.sessionState }
        )
        glView = GLSurfaceView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setEGLContextClientVersion(2)
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC111111.toInt())
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setPadding(18, 12, 18, 12)
            setTextIsSelectable(true)
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        column.addView(glView)
        if (!decisionMode) {
            val scroll = ScrollView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(220)
                )
            }
            scroll.addView(statusView)
            column.addView(scroll)
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(8, 6, 8, 8)
                setBackgroundColor(0xFF111111.toInt())
            }
            buttons.addView(probeButton("保存报告") { saveReport(force = true) })
            buttons.addView(probeButton("重新检测") { restartProbe() })
            buttons.addView(probeButton("AR录5s") { startArRecordingTest() })
            buttons.addView(probeButton("遮挡决策") { startOcclusionDecisionTest() })
            buttons.addView(probeButton("应用机位返回") { finish() })
            column.addView(buttons)
        }
        root.addView(
            column,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        if (decisionMode) {
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setBackgroundColor(0xDD111111.toInt())
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }
            val strip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            previewStrip = strip
            panel.addView(
                strip,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            val hud = TextView(this).apply {
                setTextColor(Color.WHITE)
                textSize = 14f
                setPadding(dp(2), dp(6), dp(2), dp(2))
                text = "AR 实景走位：正在建立局部空间模型…\n请缓慢移动手机扫过主体、地面与周边；到位后按返回键进入构图。"
            }
            decisionHud = hud
            panel.addView(
                hud,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            val stats = TextView(this).apply {
                setTextColor(0xFFB8E0FF.toInt())
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setPadding(dp(2), dp(2), dp(2), 0)
                text = "状态：等待 ARCore 观测…"
            }
            decisionStats = stats
            panel.addView(
                stats,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            root.addView(
                panel,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                ).apply {
                    marginStart = dp(10)
                    marginEnd = dp(10)
                    bottomMargin = dp(18)
                }
            )
            val exitButton = Button(this).apply {
                text = "返回 2D 构图"
                textSize = 12f
                isAllCaps = false
                setOnClickListener { finish() }
            }
            root.addView(
                exitButton,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply {
                    marginStart = dp(10)
                    topMargin = dp(10)
                }
            )
        }
        setContentView(root)
        updateStaticStatus("正在检测 ARCore 能力…")
    }

    private fun setupSpatialDecision() {
        decisionObservedFrames = 0
        spatialEngine.resetSession(capabilityProbe.probeAvailability())
        lifecycleScope.launch {
            val requestedProjectId = intent.getStringExtra(EXTRA_PROJECT_ID)
            val requestedSceneId = intent.getStringExtra(EXTRA_SCENE_ID)
            val requestedShotId = intent.getStringExtra(EXTRA_SHOT_ID)
            spatialTargetShotId = requestedShotId
            val project = withContext(Dispatchers.IO) {
                runCatching {
                    requestedProjectId?.let { appContainer.projectStore.load(it) }
                        ?: appContainer.projectStore.loadLatestProject()
                }.getOrNull()
            }
            val scene = project?.scenes?.firstOrNull { it.id == requestedSceneId }
                ?: project?.scenes?.sortedBy { it.order }?.firstOrNull()
            val shot = scene?.shots?.firstOrNull { it.id == requestedShotId }
                ?: project?.scenes?.sortedBy { it.order }
                    ?.flatMap { it.shots.sortedBy { shot -> shot.order } }
                    ?.firstOrNull()
            spatialTargetSubjectIds = shot?.targetSubjectIds.orEmpty()
            val subjectsById = project?.subjects?.associateBy { it.id }.orEmpty()
            spatialTargetNames = spatialTargetSubjectIds.mapNotNull { subjectsById[it]?.name }
            spatialEngine.updateShotGoal(
                ShotSpatialGoal(
                    projectId = project?.id ?: "ar-probe",
                    planVersion = project?.planVersion ?: 1,
                    shotId = shot?.id ?: "spatial-probe",
                    shotType = shot?.shotType ?: ShotType.MEDIUM,
                    angle = shot?.angle ?: ShotAngle.EYE_LEVEL,
                    targetSubjectIds = shot?.targetSubjectIds ?: emptyList(),
                    framing = shot?.framing ?: FramingSpec(),
                    camera = shot?.camera ?: CameraRequirements()
                )
            )
        }
        lifecycleScope.launch {
            spatialEngine.guidanceState.collect { guidance ->
                if (decisionMode) updateDecisionHud(formatSpatialGuidance(guidance))
            }
        }
        lifecycleScope.launch {
            spatialEngine.previewPackets.collect { packet ->
                if (decisionMode) updateCandidatePreviews(packet)
            }
        }
    }

    private fun updateCandidatePreviews(packet: VirtualPreviewPacket) {
        if (decisionObservedFrames == 0) return
        mainHandler.post {
            if (decisionObservedFrames == 0) return@post
            val strip = previewStrip ?: return@post
            val top = packet.candidates.take(3)
            while (previewViews.size < top.size) {
                val view = ImageView(this).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    setBackgroundColor(0xFF222222.toInt())
                    setPadding(1, 1, 1, 1)
                }
                val lp = LinearLayout.LayoutParams(dp(96), dp(72)).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                previewViews += view
                strip.addView(view, lp)
            }
            for (i in previewViews.indices) {
                val view = previewViews[i]
                if (i < top.size) {
                    val candidate = top[i]
                    val bitmap = runCatching {
                        BitmapFactory.decodeByteArray(
                            candidate.previewJpeg,
                            0,
                            candidate.previewJpeg.size
                        )
                    }.getOrNull()
                    if (bitmap != null) {
                        view.visibility = android.view.View.VISIBLE
                        view.setImageBitmap(bitmap)
                        view.setOnClickListener {
                            spatialEngine.selectCandidate(candidate.summary.candidateId)
                        }
                    } else {
                        view.visibility = android.view.View.GONE
                    }
                } else {
                    view.visibility = android.view.View.GONE
                }
            }
        }
    }

    private fun updateDecisionStats(frame: ArProbeFrame) {
        val text = "跟踪 ${frame.trackingState} | 帧 ${frame.frameCount} | " +
            "${frame.qualitySummary} | ${frame.planesInfo}"
        decisionStats?.post { decisionStats?.text = text }
    }

    private fun resetSpatialEngineUnavailable(reason: String) {
        if (!decisionMode) return
        spatialEngine.resetSession(
            SpatialCapabilities(
                tier = SpatialTier.UNSUPPORTED,
                arCoreInstalled = false,
                depthSupported = false,
                concurrentVideoSupported = false,
                reason = reason
            )
        )
    }

    private fun submitSpatialObservation(observation: SpatialObservationFrame) {
        pendingSpatialObservation = observation
        if (!spatialObservationInFlight.compareAndSet(false, true)) return
        detectScope.launch {
            try {
                while (true) {
                    val next = pendingSpatialObservation ?: break
                    pendingSpatialObservation = null
                    spatialEngine.onObservation(next)
                }
            } finally {
                spatialObservationInFlight.set(false)
                pendingSpatialObservation?.let(::submitSpatialObservation)
            }
        }
    }

    private fun defaultCenterSubject(): ObservedSubject2D = ObservedSubject2D(
        subjectId = "spatial-center",
        label = "画面中心主体",
        box = NormalizedBox(0.30f, 0.25f, 0.70f, 0.75f),
        confidence = 0.6f,
        isUserSelected = true
    )

    private fun spatialSubjectsForDecision(): List<ObservedSubject2D> {
        if (!decisionMode) return emptyList()
        val director = appContainer.directorEngine.state.value
        val analysis = director.liveAnalysis
        val contextMatchesShot = spatialTargetShotId == null ||
            director.liveResultContext?.shotId == spatialTargetShotId
        if (analysis != null && contextMatchesShot && analysis.subjects.isNotEmpty()) {
            val requested = spatialTargetSubjectIds
            val matched = analysis.subjects.filter { subject ->
                (subject.planSubjectId != null && subject.planSubjectId in requested) ||
                    spatialTargetNames.any { name ->
                        name.isNotBlank() &&
                            (subject.label.contains(name, ignoreCase = true) ||
                                name.contains(subject.label, ignoreCase = true))
                    }
            }
            val mappedMatches = matched.mapNotNull { subject ->
                val box = subject.approximateBox ?: return@mapNotNull null
                val targetIndex = subject.planSubjectId?.let(requested::indexOf)?.takeIf { it >= 0 }
                    ?: spatialTargetNames.indexOfFirst { name ->
                        name.isNotBlank() &&
                            (subject.label.contains(name, ignoreCase = true) ||
                                name.contains(subject.label, ignoreCase = true))
                    }.takeIf { it >= 0 }
                val linkedTargetId = targetIndex?.let { requested.getOrNull(it) }
                ObservedSubject2D(
                    subjectId = linkedTargetId ?: subject.planSubjectId ?: "vlm-${subject.label}",
                    label = subject.label,
                    box = NormalizedBox(box.left, box.top, box.right, box.bottom),
                    confidence = subject.confidence ?: 0.55f,
                    isUserSelected = true
                )
            }
            if (mappedMatches.isNotEmpty()) return mappedMatches
            if (latestSubjects.isEmpty()) {
                val mappedSemantic = analysis.subjects.mapNotNull { subject ->
                    val box = subject.approximateBox ?: return@mapNotNull null
                    ObservedSubject2D(
                        subjectId = subject.planSubjectId ?: "vlm-${subject.label}",
                        label = subject.label,
                        box = NormalizedBox(box.left, box.top, box.right, box.bottom),
                        confidence = subject.confidence ?: 0.55f,
                        isUserSelected = false
                    )
                }
                if (mappedSemantic.isNotEmpty()) return mappedSemantic
            }
        }
        if (latestSubjects.isNotEmpty()) return latestSubjects
        return listOf(defaultCenterSubject())
    }

    private fun formatSpatialGuidance(guidance: SpatialGuidanceState): String {
        val head = when (guidance.phase) {
            GuidancePhase.NAVIGATING -> guidance.navigation?.primaryActionText
                ?.takeIf { it.isNotBlank() }
                ?.let { "空间建议：$it" }
                ?: "AR 实景走位：正在计算推荐机位…"
            GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE -> "已到达推荐机位，按返回键进入 2D 精细构图"
            GuidancePhase.SEARCHING_CANDIDATE, GuidancePhase.NEEDS_MORE_OBSERVATION ->
                "AR 实景走位：正在建立局部空间模型…\n请缓慢移动手机扫过主体、地面与周边"
            GuidancePhase.NO_VALID_CANDIDATE -> "AR 实景走位：未找到安全候选机位，切回 2D 构图"
            GuidancePhase.DEGRADED_TRACKING_LOST ->
                "空间跟踪丢失：${guidance.degradeReason ?: "请保持手机稳定"}"
            GuidancePhase.INACTIVE -> guidance.degradeReason ?: "空间决策未启用"
        }
        val candidate = guidance.activeCandidate?.let {
            "候选 ${it.candidateId} · 评分 ${"%.2f".format(it.score)} · " +
                "可见 ${(it.visibility * 100).toInt()}% · 构图 ${(it.framingScore * 100).toInt()}%"
        }
        val nav = guidance.navigation?.let {
            val forwardText = if (it.forwardMeters >= 0f) {
                "前进 ${"%.1f".format(it.forwardMeters)}m"
            } else {
                "后退 ${"%.1f".format(-it.forwardMeters)}m"
            }
            val rightText = if (it.rightMeters >= 0f) {
                "右移 ${"%.1f".format(it.rightMeters)}m"
            } else {
                "左移 ${"%.1f".format(-it.rightMeters)}m"
            }
            val upText = if (it.upMeters >= 0f) {
                "抬高 ${"%.1f".format(it.upMeters)}m"
            } else {
                "降低 ${"%.1f".format(-it.upMeters)}m"
            }
            "$forwardText · $rightText · $upText · 转向 ${"%.0f".format(it.yawDeltaDeg)}°"
        }
        return buildString {
            appendLine(head)
            if (!candidate.isNullOrBlank()) appendLine(candidate)
            if (!nav.isNullOrBlank()) appendLine(nav)
            append(
                when (guidance.phase) {
                    GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE -> "按返回键或左上角按钮进入 2D 构图"
                    GuidancePhase.INACTIVE -> "按返回键回到主界面"
                    else -> "到位后按返回键进入 2D 构图；也可随时返回"
                }
            )
        }
    }

    private fun maybeAutoOcclusionDecision() {
        if (!decisionMode) return
        val now = System.currentTimeMillis()
        if (now - lastAutoDecisionAtMs < OCCLUSION_AUTO_INTERVAL_MS) return
        val count = synchronized(occlusionDecisionLock) { recentObservationFrames.size }
        if (count < OCCLUSION_AUTO_MIN_FRAMES) return
        if (occlusionDecisionInFlight.get()) return
        lastAutoDecisionAtMs = now
        startOcclusionDecisionTest()
    }

    private fun updateDecisionHud(text: String) {
        decisionHud?.post { decisionHud?.text = text }
    }

    private fun probeButton(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 12f
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, dp(44), 1f).apply {
                marginStart = dp(4)
                marginEnd = dp(4)
            }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()

    override fun onResume() {
        super.onResume()
        if (!glResumed) {
            glView.onResume()
            glResumed = true
        }
        renderer.setDisplayRotation(displayRotation())
        imuSensor.start()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            if (!cameraPermissionRequested) {
                cameraPermissionRequested = true
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
            return
        }
        startProbeWhenReady()
    }

    override fun onPause() {
        arRecordStopRunnable?.let { mainHandler.removeCallbacks(it) }
        arRecordStopRunnable = null
        if (recordingController.isRecording) {
            val result = recordingController.stop()
            arRecordTestStatus = "stopped-on-pause success=${result.success} muxed=${result.muxedWithAudio} " +
                "hasVideo=${result.hasVideo} hasAudio=${result.hasAudio} durationMs=${result.durationMs} " +
                "bytes=${result.bytes} file=${result.finalFile?.absolutePath}"
        }
        if (glResumed) {
            glView.onPause()
            glResumed = false
        }
        releaseSession()
        if (decisionMode && isFinishing) {
            resetSpatialEngineUnavailable("AR 空间走位已结束，切回 2D 构图")
        }
        finishDumpRecorder()
        imuSensor.stop()
        saveReport(force = true)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val rotation = displayRotation()
        renderer.setDisplayRotation(rotation)
        glView.requestLayout()
        // Some devices update Display rotation one frame after config change; re-apply safely.
        mainHandler.postDelayed({
            renderer.setDisplayRotation(displayRotation())
            glView.requestLayout()
        }, 120L)
    }

    override fun onDestroy() {
        detectScope.cancel()
        runCatching { subjectDetector.close() }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.rotation
            } else {
                windowManager.defaultDisplay.rotation
            }
        }.getOrNull() ?: windowManager.defaultDisplay.rotation
    }

    private fun startArRecordingTest() {
        val s = session
        if (s == null) {
            arRecordTestStatus = "failed: no active session"
            updateStaticStatus("AR 录制测试：没有活动 Session")
            return
        }
        if (arRecordStopRunnable != null) {
            arRecordTestStatus = "already recording"
            maybeSaveReport(force = true)
            return
        }
        val baseDir = getExternalFilesDir(null) ?: filesDir
        val file = File(baseDir, "ar_record_test.mp4")
        val audioFile = File(baseDir, "ar_record_test_audio.m4a")
        val withAudio = recordingController.hasAudioPermission()
        try {
            val started = recordingController.start(
                session = s,
                outputFile = file,
                audioOutputFile = audioFile,
                displayRotation = displayRotation(),
                withAudio = withAudio
            )
            if (!started) {
                arRecordTestStatus = "start failed"
                updateStaticStatus("AR 录制测试启动失败")
                return
            }
            arRecordTestStatus = "recording path=${file.absolutePath} withAudio=$withAudio"
            val stop = Runnable {
                arRecordStopRunnable = null
                val result = recordingController.stop()
                arRecordTestStatus = "success=${result.success} muxed=${result.muxedWithAudio} " +
                    "hasVideo=${result.hasVideo} hasAudio=${result.hasAudio} durationMs=${result.durationMs} " +
                    "bytes=${result.bytes} file=${result.finalFile?.absolutePath} message=${result.message}"
                updateStaticStatus("AR 录制测试完成：$arRecordTestStatus")
            }
            arRecordStopRunnable = stop
            mainHandler.postDelayed(stop, 5000L)
            updateStaticStatus(if (withAudio) "ARCore 录制中（视频+音频，5 秒）…" else "ARCore 录制中（无音频权限，仅视频，5 秒）…")
        } catch (e: Throwable) {
            arRecordTestStatus = "start failed: ${e.javaClass.simpleName}: ${e.message}"
            updateStaticStatus("AR 录制测试失败：$arRecordTestStatus")
        }
    }

    private fun startOcclusionDecisionTest() {
        val snapshot = synchronized(occlusionDecisionLock) { recentObservationFrames.toList() }
        if (snapshot.size < 3) {
            occlusionDecisionStatus = "failed: insufficient frames (${snapshot.size}/3)"
            updateStaticStatus("遮挡决策：有效 AR 深度帧不足（${snapshot.size}/3），请等画面稳定后重试")
            updateDecisionHud("空间决策：正在收集 AR 观测（${snapshot.size}/3）…\n保持手机稳定。")
            return
        }
        if (!occlusionDecisionInFlight.compareAndSet(false, true)) return
        val showProgress = !occlusionDecisionStatus.startsWith("kind=")
        occlusionDecisionStatus = "computing frames=${snapshot.size}"
        updateStaticStatus("遮挡决策计算中（${snapshot.size} 帧）…")
        if (showProgress) updateDecisionHud("空间决策：分析中…（${snapshot.size} 帧）")
        detectScope.launch {
            val result = runCatching { computeOcclusionDecision(snapshot) }
                .getOrElse { e -> "failed: ${e.javaClass.simpleName}: ${e.message}" }
            occlusionDecisionInFlight.set(false)
            mainHandler.post {
                occlusionDecisionStatus = result
                updateStaticStatus("遮挡决策：$result")
                updateDecisionHud(formatDecisionForHud(result))
                maybeSaveReport(force = true)
            }
        }
    }

    private fun formatDecisionForHud(result: String): String {
        val pretty = when {
            result.startsWith("kind=MOVE；") -> "建议换机位：" + result.removePrefix("kind=MOVE；")
            result.startsWith("kind=KEEP_POSITION；") -> "保持原位：" + result.removePrefix("kind=KEEP_POSITION；")
            result.startsWith("kind=NO_SOLUTION；") -> "无法给出可靠机位：" + result.removePrefix("kind=NO_SOLUTION；")
            result.startsWith("failed:") -> "暂无法决策：" + result.removePrefix("failed:").trim()
            else -> result
        }
        return pretty + "\n按返回键退出空间决策"
    }

    /**
     * Temporary scene-specific occlusion test:
     * target = laptop screen (raw image ROI x 165..340, y 195..480, depth 0.52..0.85m);
     * occluder = foreground cup (x 185..640, y 0..230, depth 0.22..0.50m).
     */
    private data class DepthStats(
        val validCount: Int,
        val totalCount: Int,
        val nearCount: Int,
        val medianMeters: Float?,
        val p10Meters: Float?,
        val p90Meters: Float?
    )

    private fun depthStats(depth: DepthBuffer): DepthStats {
        val w = depth.width
        val h = depth.height
        val data = depth.copyDepthMm()
        val values = ArrayList<Float>()
        var valid = 0
        var near = 0
        var total = 0
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                total++
                val mm = data[y * w + x].toInt() and 0xFFFF
                if (mm in 120..6000) {
                    valid++
                    values += mm * 0.001f
                    if (mm < 450) near++
                }
                x += 2
            }
            y += 2
        }
        if (values.isEmpty()) return DepthStats(0, total, 0, null, null, null)
        values.sort()
        return DepthStats(
            validCount = valid,
            totalCount = total,
            nearCount = near,
            medianMeters = values[values.size / 2],
            p10Meters = values[(values.size * 0.10f).toInt().coerceIn(0, values.lastIndex)],
            p90Meters = values[(values.size * 0.90f).toInt().coerceIn(0, values.lastIndex)]
        )
    }

    private fun computeOcclusionDecision(frames: List<SpatialObservationFrame>): String {
        val usableEntries = frames.mapNotNull { frame ->
            val depth = frame.depth ?: return@mapNotNull null
            if (depth.width <= 0 || depth.height <= 0) return@mapNotNull null
            val stats = depthStats(depth)
            if (stats.validCount < 200) return@mapNotNull null
            frame to stats
        }
        val alignedEntries = usableEntries.filter { (frame, _) ->
            val quality = frame.quality ?: return@filter false
            quality.depthAvailable &&
                quality.depthValidRatio >= 0.02f &&
                quality.depthToRgbAligned &&
                quality.timestampsAligned
        }
        val chosenEntries = if (alignedEntries.size >= 2) alignedEntries else usableEntries
        if (chosenEntries.size < 2) {
            val bestStats = usableEntries.maxByOrNull { it.second.validCount }?.second
            val bestValid = bestStats?.validCount ?: 0
            val nearText = bestStats?.let {
                val near = it.nearCount.toFloat() / it.validCount.coerceAtLeast(1).toFloat()
                "nearRatio=${(near * 100f).toInt()}% median=${it.medianMeters}m"
            }.orEmpty()
            return "kind=MOVE；无法获取足够有效 AR 深度（可用帧=${usableEntries.size}，最佳有效点=$bestValid，$nearText）：" +
                "镜头前方可能被手/杯子等近景物体遮挡，或距离过近/画面过暗；请先移开遮挡物或后退 30–50cm 再试"
        }
        val chosen = chosenEntries.map { it.first }
        var usedConfidenceFrames = 0
        val rgbd = chosen.mapNotNull { frame ->
            val depth = frame.depth ?: return@mapNotNull null
            val pose = PoseWC.fromQuaternion(
                tx = frame.cameraPose.tx,
                ty = frame.cameraPose.ty,
                tz = frame.cameraPose.tz,
                qx = frame.cameraPose.qx,
                qy = frame.cameraPose.qy,
                qz = frame.cameraPose.qz,
                qw = frame.cameraPose.qw
            )
            val camera = CameraModel(
                fx = frame.intrinsics.fx,
                fy = frame.intrinsics.fy,
                cx = frame.intrinsics.cx,
                cy = frame.intrinsics.cy,
                width = frame.intrinsics.width,
                height = frame.intrinsics.height
            )
            val sourceW = frame.depthAlignment?.sourceWidth?.takeIf { it > 0 } ?: depth.width
            val sourceH = frame.depthAlignment?.sourceHeight?.takeIf { it > 0 } ?: depth.height
            val conf = depth.copyConfidence()
            val hasUsableConfidence = conf != null &&
                (frame.quality?.depthConfidenceMean ?: 0f) >= OCCLUSION_MIN_DEPTH_CONFIDENCE
            if (hasUsableConfidence) usedConfidenceFrames++
            RgbdFrame(
                frameId = frame.frameId,
                pose = pose,
                intrinsics = camera,
                depthWidth = depth.width,
                depthHeight = depth.height,
                depthMm = depth.copyDepthMm(),
                confidence = if (hasUsableConfidence) conf else null,
                rgbArgb = null,
                rgbWidth = 0,
                rgbHeight = 0,
                sourceDepthWidth = sourceW,
                sourceDepthHeight = sourceH,
                minConfidence = if (hasUsableConfidence) OCCLUSION_MIN_DEPTH_CONFIDENCE else 0f
            )
        }
        if (rgbd.size < 2) return "failed: no usable RGB-D frames"
        val rawCloud = CloudAccumulator(voxelSizeMeters = 0.025f, maxPoints = 90_000)
            .fuse(rgbd, sampleStride = 1)
        val ref = rgbd.last()
        val refInv = ref.pose.inverse()
        val refCamera = ref.intrinsics
        val refSource = chosen.last()
        // Generic center-subject target: keep the desired subject in the middle of the frame.
        val roiX0 = refCamera.width * 0.33f
        val roiX1 = refCamera.width * 0.67f
        val roiY0 = refCamera.height * 0.27f
        val roiY1 = refCamera.height * 0.73f
        val targetDepthRange = refSource.depth?.let {
            targetBackgroundDepthRangeForRoi(it, roiX0, roiY0, roiX1, roiY1)
        }
        var targetCount = 0
        val labeled = rawCloud.points.map { point ->
            val pc = refInv.transformPoint(point.position)
            var objectId = 0
            if (pc.z > 0.10f) {
                val u = refCamera.fx * pc.x / pc.z + refCamera.cx
                val v = refCamera.fy * pc.y / pc.z + refCamera.cy
                val inTarget = u in roiX0..roiX1 && v in roiY0..roiY1 &&
                    targetDepthRange?.contains(pc.z) == true
                if (inTarget) {
                    objectId = OCCLUSION_TARGET_OBJECT_ID
                    targetCount++
                }
            }
            CloudPoint(
                position = point.position,
                rgb = point.rgb,
                confidence = point.confidence,
                sourceFrameId = point.sourceFrameId,
                objectId = objectId,
                splatScale = point.splatScale,
                viewScore = point.viewScore
            )
        }
        if (targetCount < 100) {
            val refStats = chosenEntries.last().second
            val valid = refStats.validCount.coerceAtLeast(1)
            val nearRatio = refStats.nearCount.toFloat() / valid.toFloat()
            val statsText = "rawPoints=${rawCloud.size} targetPoints=$targetCount " +
                "targetRange=$targetDepthRange " +
                "usable=${usableEntries.size} aligned=${alignedEntries.size} usedFrames=${rgbd.size} " +
                "validDepth=${refStats.validCount}/${refStats.totalCount} " +
                "nearRatio=${(nearRatio * 100f).toInt()}% median=${refStats.medianMeters}m " +
                "p10=${refStats.p10Meters}m p90=${refStats.p90Meters}m"
            if (nearRatio >= 0.45f || (refStats.medianMeters ?: 99f) < 0.45f) {
                return "kind=MOVE；镜头被近景遮挡物（手/杯子等）大面积挡住：" +
                    "近景(<0.45m)占有效深度 ${(nearRatio * 100f).toInt()}%，" +
                    "中位深度 ${refStats.medianMeters}m，p10-p90=${refStats.p10Meters}..${refStats.p90Meters}m；" +
                    "请先移开遮挡物或后退 30–50cm 重新取景；$statsText"
            }
            return "failed: $statsText (need target>=100; keep the subject in the center of the frame)"
        }
        val cloud = ColoredPointCloud(
            points = labeled,
            pointSizeMeters = rawCloud.pointSizeMeters,
            sourceFrameIds = rawCloud.sourceFrameIds
        )
        val targetPoints = labeled.filter { it.objectId == OCCLUSION_TARGET_OBJECT_ID }
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        for (point in targetPoints) {
            sx += point.position.x
            sy += point.position.y
            sz += point.position.z
        }
        val n = targetPoints.size.toDouble().coerceAtLeast(1.0)
        val targetWorld = Vec3((sx / n).toFloat(), (sy / n).toFloat(), (sz / n).toFloat())
        val decision = OcclusionDecisionRunner.decide(
            sceneCloud = cloud,
            targetObjectIds = setOf(OCCLUSION_TARGET_OBJECT_ID),
            targetWorld = targetWorld,
            currentPose = ref.pose,
            sourceCamera = refCamera,
            framing = FramingTarget(),
            renderWidth = 160,
            renderHeight = 120,
            minScoreGain = 0.03f,
            renderOptions = RenderOptions(
                lowConfidenceThreshold = OCCLUSION_MIN_DEPTH_CONFIDENCE,
                maxSplatRadiusPx = 3
            )
        )
        return "kind=${decision.kind}；${decision.summary}；" +
            "usable=${usableEntries.size} aligned=${alignedEntries.size} usedFrames=${rgbd.size} " +
            "confFrames=$usedConfidenceFrames rawPoints=${rawCloud.size} targetPoints=$targetCount"
    }

    private fun targetBackgroundDepthRangeForRoi(
        depth: DepthBuffer,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float
    ): ClosedFloatingPointRange<Float>? {
        val w = depth.width
        val h = depth.height
        if (w <= 0 || h <= 0) return null
        val data = depth.copyDepthMm()
        val xs0 = x0.toInt().coerceIn(0, w - 1)
        val xs1 = x1.toInt().coerceIn(0, w - 1)
        val ys0 = y0.toInt().coerceIn(0, h - 1)
        val ys1 = y1.toInt().coerceIn(0, h - 1)
        val values = ArrayList<Float>()
        var y = ys0
        while (y <= ys1) {
            var x = xs0
            while (x <= xs1) {
                val mm = data[y * w + x].toInt() and 0xFFFF
                if (mm in 120..6000) values += mm * 0.001f
                x += 2
            }
            y += 2
        }
        val band = DepthLayerSplitter.backgroundTargetBand(values) ?: return null
        return band.minMeters..band.maxMeters
    }

    private fun depthRangeForRoi(
        depth: DepthBuffer,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float
    ): ClosedFloatingPointRange<Float>? {
        val w = depth.width
        val h = depth.height
        if (w <= 0 || h <= 0) return null
        val data = depth.copyDepthMm()
        val xs0 = x0.toInt().coerceIn(0, w - 1)
        val xs1 = x1.toInt().coerceIn(0, w - 1)
        val ys0 = y0.toInt().coerceIn(0, h - 1)
        val ys1 = y1.toInt().coerceIn(0, h - 1)
        val values = ArrayList<Float>()
        var y = ys0
        while (y <= ys1) {
            var x = xs0
            while (x <= xs1) {
                val mm = data[y * w + x].toInt() and 0xFFFF
                if (mm in 120..6000) values += mm * 0.001f
                x += 2
            }
            y += 2
        }
        if (values.size < 20) return null
        values.sort()
        val p10 = values[(values.size * 0.10f).toInt().coerceIn(0, values.lastIndex)]
        val p90 = values[(values.size * 0.90f).toInt().coerceIn(0, values.lastIndex)]
        return (p10 - 0.15f).coerceAtLeast(0.2f)..(p90 + 0.15f)
    }

    private fun testConcurrentCameraOpen() {
        if (session == null) {
            concurrentCameraStatus = "skipped: no active ARCore session"
            updateStaticStatus("并发相机测试：没有活动 ARCore Session")
            return
        }
        try {
            val manager = getSystemService(CameraManager::class.java)
            val cameraId = manager.cameraIdList.firstOrNull()
            if (cameraId == null) {
                concurrentCameraStatus = "failed: no camera id"
                updateStaticStatus("并发相机测试：没有相机")
                return
            }
            concurrentCameraStatus = "opening cameraId=$cameraId while ARCore active…"
            updateStaticStatus(concurrentCameraStatus)
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        concurrentCameraStatus = "OPENED concurrently while ARCore active (cameraId=$cameraId)"
                        runCatching { camera.close() }
                        mainHandler.post { updateStaticStatus("并发相机测试：打开成功（需进一步验证 AR 是否被暂停）") }
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        concurrentCameraStatus = "ERROR code=$error (cameraId=$cameraId)"
                        runCatching { camera.close() }
                        mainHandler.post { updateStaticStatus("并发相机测试：${concurrentCameraStatus}") }
                    }
                },
                mainHandler
            )
        } catch (e: Throwable) {
            concurrentCameraStatus = "exception ${e.javaClass.simpleName}: ${e.message}"
            updateStaticStatus("并发相机测试异常：$concurrentCameraStatus")
        }
    }

    private fun restartProbe() {
        arRecordStopRunnable?.let { mainHandler.removeCallbacks(it) }
        arRecordStopRunnable = null
        releaseSession()
        installRequested = false
        retryCount = 0
        staticInfo = ""
        lastRuntime = ""
        lastFrame = null
        occlusionDecisionStatus = "not run"
        synchronized(occlusionDecisionLock) { recentObservationFrames.clear() }
        updateStaticStatus("正在重新检测 ARCore 能力…")
        startProbeWhenReady()
    }

    private fun startProbeWhenReady() {
        if (session != null) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val availability = capabilityProbe.availability()
        val unknownError = availability == ArCoreApk.Availability.UNKNOWN_ERROR
        if (availability.isUnknown && !unknownError) {
            if (retryCount < 10) {
                retryCount++
                updateStaticStatus("ARCore 可用性检测中…（${availability.name}，第 $retryCount 次）")
                mainHandler.postDelayed({ startProbeWhenReady() }, 500L)
            } else {
                updateStaticStatus("ARCore 可用性检测超时：$availability")
                resetSpatialEngineUnavailable("AR 空间走位不可用：ARCore 可用性检测超时")
            }
            return
        }
        if (availability.isUnsupported) {
            updateStaticStatus("此设备不支持 ARCore：$availability")
            resetSpatialEngineUnavailable("AR 空间走位不可用：此设备不支持 ARCore（$availability）")
            return
        }
        if (unknownError) {
            updateStaticStatus(
                "checkAvailability=UNKNOWN_ERROR；尝试 requestInstall 触发更新。\n" +
                    "已安装 ARCore：${packageVersionName("com.google.ar.core")} " +
                    "(versionCode=${packageVersionCode("com.google.ar.core")}，要求 >= ${requiredArCoreMinVersionCode()})"
            )
        }
        val installStatus = try {
            ArCoreApk.getInstance().requestInstall(this, !installRequested)
        } catch (e: UnavailableUserDeclinedInstallationException) {
            updateStaticStatus("用户拒绝安装/更新 ARCore")
            resetSpatialEngineUnavailable("AR 空间走位不可用：未安装/更新 ARCore")
            return
        } catch (e: UnavailableDeviceNotCompatibleException) {
            updateStaticStatus(
                "设备不兼容 ARCore：${e.message ?: e.javaClass.simpleName}\n" +
                    "已安装 ARCore versionCode=${packageVersionCode("com.google.ar.core")}，要求 >= ${requiredArCoreMinVersionCode()}"
            )
            resetSpatialEngineUnavailable("AR 空间走位不可用：设备不兼容 ARCore")
            return
        } catch (e: Throwable) {
            updateStaticStatus(
                "requestInstall 失败：${e.javaClass.simpleName}: ${e.message}\n" +
                    "已安装 ARCore versionCode=${packageVersionCode("com.google.ar.core")}，要求 >= ${requiredArCoreMinVersionCode()}"
            )
            resetSpatialEngineUnavailable("AR 空间走位不可用：requestInstall 失败")
            return
        }
        if (installStatus == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
            installRequested = true
            updateStaticStatus(
                "已请求安装/更新 ARCore（Google Play Services for AR）。\n" +
                    "已安装：${packageVersionName("com.google.ar.core")} " +
                    "(versionCode=${packageVersionCode("com.google.ar.core")}，要求 >= ${requiredArCoreMinVersionCode()})\n" +
                    "如果 Play Store 页面打开，请更新/安装后返回本页；若无 Play Store 或无法更新，请告知并在报告中保留此状态。"
            )
            return
        }
        createAndStartSession(availability.name, installStatus.name)
    }

    private fun createAndStartSession(availabilityName: String, installStatusName: String) {
        val setup = try {
            arController.open()
        } catch (e: UnavailableArcoreNotInstalledException) {
            updateStaticStatus("ARCore 未安装：${e.message}")
            resetSpatialEngineUnavailable("AR 空间走位不可用：ARCore 未安装")
            return
        } catch (e: UnavailableApkTooOldException) {
            updateStaticStatus(
                "ARCore APK 版本过旧：${e.message}\n" +
                    "已安装 versionCode=${packageVersionCode("com.google.ar.core")}，要求 >= ${requiredArCoreMinVersionCode()}"
            )
            resetSpatialEngineUnavailable("AR 空间走位不可用：ARCore 版本过旧")
            return
        } catch (e: UnavailableSdkTooOldException) {
            updateStaticStatus("ARCore SDK 需要更新：${e.message}")
            resetSpatialEngineUnavailable("AR 空间走位不可用：ARCore SDK 版本过旧")
            return
        } catch (e: UnavailableDeviceNotCompatibleException) {
            updateStaticStatus("设备不兼容 ARCore Session：${e.message}")
            resetSpatialEngineUnavailable("AR 空间走位不可用：设备不兼容 ARCore Session")
            return
        } catch (e: Throwable) {
            updateStaticStatus("配置/启动 ARCore Session 失败：${e.javaClass.simpleName}: ${e.message}")
            resetSpatialEngineUnavailable("AR 空间走位不可用：启动 ARCore Session 失败")
            return
        }
        try {
            val caps = setup.capabilities
            val supportedCameraConfigs = setup.supportedCameraConfigs
                .take(4)
                .map { arController.formatCameraConfig(it) }
            val baseDumpDir = File(getExternalFilesDir(null) ?: filesDir, "observation_dumps")
            val recorder = ObservationDumpRecorder(
                baseDir = baseDumpDir,
                metadata = ObservationDumpMetadata(
                    capabilities = caps,
                    cameraConfig = setup.cameraConfig?.let { arController.formatCameraConfig(it) } ?: "n/a",
                    intrinsicsSummary = "see runtime frames / frames.jsonl",
                    device = "${Build.MANUFACTURER} ${Build.MODEL}",
                    android = "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
                    notes = "G2-A ARCore spatial observation dump (ArProbeActivity)"
                )
            )
            dumpRecorder = recorder
            dumpStatus = "recording dir=${recorder.directory.absolutePath}"
            staticInfo = buildString {
                appendLine("time=${timestamp()}")
                appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                appendLine("app=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("installedArCore=${packageVersionName("com.google.ar.core")} versionCode=${packageVersionCode("com.google.ar.core")} requiredMinApkVersion=${requiredArCoreMinVersionCode()}")
                appendLine("installedGms=${packageVersionName("com.google.android.gms")} versionCode=${packageVersionCode("com.google.android.gms")}")
                appendLine("installedPlayStore=${packageVersionName("com.android.vending")} versionCode=${packageVersionCode("com.android.vending")}")
                appendLine("arcoreAvailability=$availabilityName")
                appendLine("installRequestStatus=$installStatusName")
                appendLine("spatialTier=${caps.tier} arCoreInstalled=${caps.arCoreInstalled} depthSupported=${caps.depthSupported} concurrentVideoSupported=${caps.concurrentVideoSupported}")
                appendLine("capabilitiesReason=${caps.reason}")
                appendLine("sessionCreated=true")
                appendLine("sessionState=${arController.sessionState}")
                appendLine("configSupported=${setup.configSupported}")
                appendLine("config.planeFindingMode=${setup.appliedConfig.planeFindingMode}")
                appendLine("config.focusMode=${setup.appliedConfig.focusMode}")
                appendLine("config.depthMode=${setup.appliedConfig.depthMode}")
                appendLine("depthModeSupported.AUTOMATIC=${setup.depthAutoSupported}")
                appendLine("depthModeSupported.RAW_DEPTH_ONLY=${setup.depthRawSupported}")
                appendLine("cameraConfig=${setup.cameraConfig?.let { arController.formatCameraConfig(it) } ?: "n/a"}")
                appendLine("supportedCameraConfigs(count=${supportedCameraConfigs.size})=${supportedCameraConfigs.joinToString(" | ")}")
                appendLine("displayRotation=${displayRotation()}")
                appendLine("imuSensorAvailable=${imuSensor.available}")
                appendLine("subjectDetector=mlkit-pose (offline bundled)")
                appendLine("observationDumpDir=${recorder.directory.absolutePath}")
            }
            session = setup.session
            renderer.setSession(setup.session)
            if (decisionMode) {
                spatialEngine.resetSession(setup.capabilities)
            }
            updateStaticStatus("ARCore Session 已启动，等待画面数据…")
        } catch (e: Throwable) {
            runCatching { arController.close() }
            session = null
            updateStaticStatus("启动 ARCore 观测管线失败：${e.javaClass.simpleName}: ${e.message}")
            resetSpatialEngineUnavailable("AR 空间走位不可用：启动 ARCore 观测管线失败")
        }
    }

    private fun releaseSession() {
        session = null
        renderer.setSession(null)
        arController.close()
    }

    private fun finishDumpRecorder() {
        val recorder = dumpRecorder ?: return
        dumpRecorder = null
        val stats = recorder.finish()
        dumpStatus = "dir=${stats.directory} frames=${stats.totalFrames} depth=${stats.depthFrames} keyframes=${stats.keyframeFrames} truncated=${stats.truncated}"
    }

    private fun updateStaticStatus(prefix: String) {
        if (staticInfo.isBlank()) {
            staticInfo = buildString {
                appendLine("time=${timestamp()}")
                appendLine("device=${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                appendLine("app=${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                appendLine("installedArCore=${packageVersionName("com.google.ar.core")} versionCode=${packageVersionCode("com.google.ar.core")} requiredMinApkVersion=${requiredArCoreMinVersionCode()}")
                appendLine("installedGms=${packageVersionName("com.google.android.gms")} versionCode=${packageVersionCode("com.google.android.gms")}")
                appendLine("installedPlayStore=${packageVersionName("com.android.vending")} versionCode=${packageVersionCode("com.android.vending")}")
                appendLine("status=$prefix")
            }
        } else {
            staticInfo = staticInfo.lineSequence()
                .filterNot { it.startsWith("status=") }
                .joinToString("\n") + "\nstatus=$prefix"
        }
        refreshStatusText()
        maybeSaveReport(force = true)
    }

    private fun refreshStatusText() {
        statusView.text = buildString {
            append(staticInfo.trim())
            if (lastRuntime.isNotBlank()) {
                appendLine()
                append(lastRuntime.trim())
            }
        }
    }

    private fun formatRuntime(frame: ArProbeFrame): String = buildString {
        appendLine("frame=${frame.frameCount} timestampNs=${frame.timestampNs}")
        appendLine("tracking=${frame.trackingState}/${frame.failureReason}")
        appendLine("pose=${frame.pose}")
        appendLine("intrinsics=${frame.intrinsics}")
        appendLine("image=${frame.imageSize}")
        appendLine("cameraImage=${frame.cameraImageInfo}")
        appendLine("depthImage=${frame.depthInfo}")
        appendLine("metadata=${frame.metadataInfo}")
        appendLine("planes=${frame.planesInfo}")
        appendLine("cameraConfigNow=${frame.cameraConfigInfo}")
    }

    private fun maybeSaveReport(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastSavedAt < 1000L) return
        lastSavedAt = now
        writeReport()
    }

    private fun saveReport(force: Boolean = true) {
        if (force) writeReport()
    }

    private fun writeReport() {
        val content = buildString {
            appendLine("SceneCue ARCore Probe Report")
            appendLine(staticInfo.trim())
            appendLine("observationDump=$dumpStatus")
            appendLine("arRecordingTest=$arRecordTestStatus")
            appendLine("occlusionDecisionTest=$occlusionDecisionStatus")
            appendLine("concurrentCameraTest=$concurrentCameraStatus")
            lastFrame?.let { frame ->
                appendLine("--- runtime ---")
                append(formatRuntime(frame).trim())
            }
        }
        runCatching {
            reportFile.parentFile?.mkdirs()
            val tmp = File(reportFile.parentFile, reportFile.name + ".tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(reportFile)) {
                reportFile.writeText(content)
                tmp.delete()
            }
        }.onFailure {
            Log.w(TAG, "writeReport failed", it)
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    private fun packageVersionName(pkg: String): String = runCatching {
        packageManager.getPackageInfo(pkg, 0).versionName ?: "?"
    }.getOrDefault("未安装")

    private fun packageVersionCode(pkg: String): Long = runCatching {
        val info = packageManager.getPackageInfo(pkg, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
    }.getOrDefault(-1L)

    private fun requiredArCoreMinVersionCode(): Long = runCatching {
        @Suppress("DEPRECATION")
        val info = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
        info.metaData?.get("com.google.ar.core.min_apk_version")
            ?.toString()
            ?.trim()
            ?.toLongOrNull() ?: -1L
    }.getOrDefault(-1L)

    companion object {
        const val EXTRA_DECISION_MODE = "decision_mode"
        const val EXTRA_PROJECT_ID = "spatial_project_id"
        const val EXTRA_SCENE_ID = "spatial_scene_id"
        const val EXTRA_SHOT_ID = "spatial_shot_id"
        private const val TAG = "SceneCueArProbe"
        private const val OCCLUSION_MAX_FRAMES = 8
        private const val OCCLUSION_AUTO_MIN_FRAMES = 5
        private const val OCCLUSION_AUTO_INTERVAL_MS = 1500L
        private const val OCCLUSION_TARGET_OBJECT_ID = 1
        private const val OCCLUSION_OCCLUDER_OBJECT_ID = 2
        private const val OCCLUSION_MIN_DEPTH_CONFIDENCE = 0.05f
    }
}

private fun formatCameraConfig(config: CameraConfig): String = runCatching {
    val image = config.imageSize
    val texture = config.textureSize
    val fps = config.fpsRange
    "id=${config.cameraId} image=${image.width}x${image.height} texture=${texture.width}x${texture.height} " +
        "fps=${fps.lower}..${fps.upper} facing=${config.facingDirection} " +
        "depthSensor=${config.depthSensorUsage} stereo=${config.stereoCameraUsage}"
}.getOrElse { config.toString() }

private data class ArProbeFrame(
    val frameCount: Long,
    val timestampNs: Long,
    val trackingState: String,
    val failureReason: String,
    val pose: String,
    val intrinsics: String,
    val imageSize: String,
    val cameraImageInfo: String,
    val depthInfo: String,
    val metadataInfo: String,
    val planesInfo: String,
    val cameraConfigInfo: String,
    val qualitySummary: String = "depth=--"
)

private class ArProbeRenderer(
    private val onUpdate: (ArProbeFrame) -> Unit,
    private val onObservation: (SpatialObservationFrame) -> Unit,
    private val imuProvider: () -> ImuAttitude?,
    private val subjectsProvider: () -> List<ObservedSubject2D>,
    private val onError: (String) -> Unit,
    private val statsIntervalMs: Long = 500L,
    private val sessionStateProvider: () -> SpatialSessionState = { SpatialSessionState.RUNNING }
) : GLSurfaceView.Renderer {

    @Volatile
    private var session: Session? = null
    @Volatile
    private var displayRotation: Int = Surface.ROTATION_0
    @Volatile
    private var resumed = false
    @Volatile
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

    private var frameCount = 0L
    private var lastStatsAtMs = 0L
    private var lastCameraImageInfo = "n/a"
    private var lastDepthInfo = "n/a"

    fun setSession(newSession: Session?) {
        if (session !== newSession) {
            resumed = false
            displayGeometryDirty = true
            lastStatsAtMs = 0L
        }
        session = newSession
    }

    fun setDisplayRotation(rotation: Int) {
        if (displayRotation != rotation) {
            displayRotation = rotation
            displayGeometryDirty = true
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
            frameCount++
            drawBackground(frame)
            val now = System.currentTimeMillis()
            if (now - lastStatsAtMs >= statsIntervalMs) {
                lastStatsAtMs = now
                val (info, observation) = collectFrameAndObservation(frame, s)
                onUpdate(info)
                if (observation != null) onObservation(observation)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "AR probe frame failed", e)
            onError("${e.javaClass.simpleName}: ${e.message ?: "frame error"}")
        }
    }

    private fun collectFrameAndObservation(
        frame: Frame,
        session: Session
    ): Pair<ArProbeFrame, SpatialObservationFrame?> {
        val camera = frame.camera
        val trackingState = camera.trackingState.name
        val failureReason = camera.trackingFailureReason.name
        val pose = camera.pose
        val poseText = String.format(
            Locale.US,
            "t=(%.3f, %.3f, %.3f) q=(%.3f, %.3f, %.3f, %.3f)",
            pose.tx(), pose.ty(), pose.tz(), pose.qx(), pose.qy(), pose.qz(), pose.qw()
        )
        val intrinsics = camera.imageIntrinsics
        val focal = intrinsics.focalLength
        val principal = intrinsics.principalPoint
        val dims = intrinsics.imageDimensions
        val intrinsicsText = String.format(
            Locale.US,
            "fx=%.1f fy=%.1f cx=%.1f cy=%.1f image=%dx%d",
            focal[0], focal[1], principal[0], principal[1], dims[0], dims[1]
        )
        var keyframeJpeg: ByteArray? = null
        var rgbMeta: RgbFrameMetadata? = null
        var rgbAvailable = false
        var rgbTimestampNs: Long? = null
        lastCameraImageInfo = try {
            val image = frame.acquireCameraImage()
            try {
                val w = image.width
                val h = image.height
                rgbTimestampNs = image.timestamp
                rgbAvailable = w > 0 && h > 0
                val crop = image.cropRect
                val cropLeft = if (w > 0) crop.left.toFloat() / w else 0f
                val cropTop = if (h > 0) crop.top.toFloat() / h else 0f
                val cropRight = if (w > 0) crop.right.toFloat() / w else 1f
                val cropBottom = if (h > 0) crop.bottom.toFloat() / h else 1f
                val validCrop = cropRight > cropLeft && cropBottom > cropTop
                rgbMeta = RgbFrameMetadata(
                    width = w,
                    height = h,
                    rotationDegrees = 0,
                    cropLeft = if (validCrop) cropLeft.coerceIn(0f, 1f) else 0f,
                    cropTop = if (validCrop) cropTop.coerceIn(0f, 1f) else 0f,
                    cropRight = if (validCrop) cropRight.coerceIn(0f, 1f) else 1f,
                    cropBottom = if (validCrop) cropBottom.coerceIn(0f, 1f) else 1f,
                    lensProfileId = "arcore-cpu-${w}x${h}-raw",
                    timestampNs = image.timestamp
                )
                keyframeJpeg = ArCoreObservationMapper.yuv420ToJpeg(image, 70)
                "cameraImage=${w}x${h} format=${image.format} " +
                    "planes=${image.planes.size} tsNs=${image.timestamp} jpegBytes=${keyframeJpeg?.size ?: 0}"
            } finally {
                image.close()
            }
        } catch (e: NotYetAvailableException) {
            "cameraImage=not-yet-available"
        } catch (e: Throwable) {
            "cameraImage=err:${e.javaClass.simpleName}:${e.message}"
        }
        val depthSample = ArCoreObservationMapper.sampleDepthAndConfidence(
            frame = frame,
            targetWidth = dims[0],
            targetHeight = dims[1]
        )
        lastDepthInfo = "${depthSample.depthInfo}; ${depthSample.confidenceInfo}"
        val allPlanes = runCatching {
            session.getAllTrackables(Plane::class.java).toList()
        }.getOrDefault(emptyList())
        val mappedPlanes = runCatching {
            ArCoreObservationMapper.mapPlanes(allPlanes)
        }.getOrDefault(emptyList())
        val updatedPlanes = runCatching {
            frame.getUpdatedTrackables(Plane::class.java).size
        }.getOrDefault(-1)
        val cameraConfigInfo = runCatching { formatCameraConfig(session.cameraConfig) }
            .getOrDefault("n/a")
        val mappedTracking = ArCoreObservationMapper.mapTracking(camera.trackingState)
        val sessionState = sessionStateProvider()
        val timestampDeltaMs = if (rgbTimestampNs != null && depthSample.depthTimestampNs != null) {
            abs(rgbTimestampNs - depthSample.depthTimestampNs) / 1_000_000f
        } else {
            null
        }
        val depthAlignment = DepthAlignmentMetadata(
            mode = "RESAMPLED_NEAREST_TO_RGB",
            sourceWidth = depthSample.sourceWidth,
            sourceHeight = depthSample.sourceHeight,
            targetWidth = dims[0],
            targetHeight = dims[1],
            timestampNs = depthSample.depthTimestampNs,
            confidenceTimestampNs = depthSample.confidenceTimestampNs,
            alignedToRgb = depthSample.depth != null &&
                depthSample.depth.width == dims[0] &&
                depthSample.depth.height == dims[1] &&
                depthSample.sourceWidth > 0,
            timestampDeltaFromRgbMs = timestampDeltaMs
        )
        val quality = ArCoreObservationMapper.buildQuality(
            tracking = mappedTracking,
            sessionState = sessionState,
            rgbAvailable = rgbAvailable,
            rgbTimestampNs = rgbTimestampNs,
            depthSample = depthSample,
            targetWidth = dims[0],
            targetHeight = dims[1]
        )
        val metadataText = String.format(
            Locale.US,
            "session=%s rgbTs=%s depthTs=%s confTs=%s deltaMs=%s depthToRgbAligned=%s timestampsAligned=%s valid=%.2f confMean=%.2f confHigh=%.2f calib=%s",
            sessionState.name,
            rgbTimestampNs?.toString() ?: "n/a",
            depthSample.depthTimestampNs?.toString() ?: "n/a",
            depthSample.confidenceTimestampNs?.toString() ?: "n/a",
            timestampDeltaMs?.let { String.format(Locale.US, "%.2f", it) } ?: "n/a",
            quality.depthToRgbAligned,
            quality.timestampsAligned,
            quality.depthValidRatio,
            quality.depthConfidenceMean,
            quality.depthConfidenceHighRatio,
            CalibrationMetadata.DEFAULT_VERSION
        )
        val observation = runCatching {
            ArCoreObservationMapper.buildObservation(
                frameId = frameCount,
                timestampNs = frame.timestamp,
                tracking = mappedTracking,
                arPose = camera.pose,
                intrinsics = camera.imageIntrinsics,
                depth = depthSample.depth,
                planes = mappedPlanes,
                imu = imuProvider(),
                subjects2D = subjectsProvider(),
                keyframeJpeg = keyframeJpeg,
                rgb = rgbMeta,
                depthAlignment = depthAlignment,
                calibration = CalibrationMetadata(),
                sessionState = sessionState,
                quality = quality
            )
        }.getOrNull()
        val deltaText = timestampDeltaMs?.let { String.format(Locale.US, "%.0f", it) } ?: "n/a"
        val qualitySummary = "depth=${(quality.depthValidRatio * 100).toInt()}% " +
            "conf=${String.format(Locale.US, "%.2f", quality.depthConfidenceMean)} " +
            "Δ=${deltaText}ms aligned=${quality.depthToRgbAligned} " +
            "track=${mappedTracking.name} session=${sessionState.name}"
        val info = ArProbeFrame(
            frameCount = frameCount,
            timestampNs = frame.timestamp,
            trackingState = trackingState,
            failureReason = failureReason,
            pose = poseText,
            intrinsics = intrinsicsText,
            imageSize = "${dims[0]}x${dims[1]}",
            cameraImageInfo = lastCameraImageInfo,
            depthInfo = lastDepthInfo,
            metadataInfo = metadataText,
            planesInfo = "total=${allPlanes.size} tracking=${mappedPlanes.size} updated=$updatedPlanes",
            cameraConfigInfo = cameraConfigInfo,
            qualitySummary = qualitySummary
        )
        return info to observation
    }

    private fun drawBackground(frame: Frame) {
        val prog = program
        val coords = quadCoords
        val texCoords = quadTexCoords
        val outTexCoords = transformedTexCoords
        if (prog == 0 || textureId == 0 || coords == null || texCoords == null || outTexCoords == null) {
            return
        }
        coords.position(0)
        texCoords.position(0)
        outTexCoords.position(0)
        frame.transformDisplayUvCoords(texCoords, outTexCoords)
        outTexCoords.position(0)
        GLES20.glUseProgram(prog)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(uTexture, 0)
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 0, coords)
        GLES20.glEnableVertexAttribArray(aPosition)
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 0, outTexCoords)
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
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE
        )
        GLES20.glTexParameteri(
            GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE
        )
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
        private const val TAG = "SceneCueArProbe"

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
