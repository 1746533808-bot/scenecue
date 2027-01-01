package com.scenecue.capture

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.UnavailableApkTooOldException
import com.google.ar.core.exceptions.UnavailableArcoreNotInstalledException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableSdkTooOldException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException
import com.scenecue.BuildConfig
import com.scenecue.platform.ar.ArCoreCapabilityProbe
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.egl.EGLDisplay
import kotlin.math.abs

/**
 * Continuous video + raw per-frame ARCore pose capture tool (`scenecue-video-capture-1.0`).
 *
 * Intentionally performs NO on-device keyframe selection and NO pose correction:
 *  - Encodes every ARCore camera frame directly from the GL texture into `video.mp4` (H.264 720p).
 *  - Streams the exact same-frame raw ARCore pose (`T_WC` + raw `arCorePose`) and scaled pinhole
 *    intrinsics into `poses.jsonl`, synced 1:1 via `frameIndex`, `videoPtsUs`, and `timestampNs`.
 *  - Prefers `Config.FocusMode.FIXED` (preventing lens breathing mid-capture) and disables ARCore
 *    depth computation so frame rate & VIO remain smooth.
 *  - Exports `<timestamp>_<scene>.zip` containing `video.mp4`, `poses.jsonl`, and `manifest.json`
 *    to `Downloads/SceneCueCapture` for offline keyframe selection & Bundle Adjustment on PC.
 */
class CaptureActivity : ComponentActivity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: CaptureRenderer
    private lateinit var statusView: TextView
    private lateinit var messageView: TextView
    private lateinit var sceneNameEdit: EditText
    private lateinit var btnRecordToggle: Button
    private lateinit var btnShare: Button

    private val mainHandler = Handler(Looper.getMainLooper())
    private val capabilityProbe by lazy { ArCoreCapabilityProbe(this) }
    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) ensureGlAndSession() else setMessage("相机权限被拒绝，无法采集；请到系统设置里允许相机权限")
    }

    private var cameraPermissionRequested = false
    private var glResumed = false
    private var activityResumed = false
    private var installRequested = false
    private var retryCount = 0
    private var session: Session? = null
    private var sessionId: String = ""
    private var cameraConfigDesc: String = "n/a"
    private var depthModeDesc: String = "DISABLED"
    private var focusModeDesc: String = "UNKNOWN"
    private var arCoreVersion: String = "?"

    // Recording session state (UI thread)
    private var sceneDir: File? = null
    private var sceneName: String = ""
    private var recordingStartedAtMs: Long = 0L
    private var isRecording: Boolean = false
    private var isStopping: Boolean = false
    private var isExporting: Boolean = false
    private var stopHandled: Boolean = false
    private var interruptedCurrent: Boolean = false
    private var sceneCounter: Int = 1

    // Streaming poses.jsonl writer (touched strictly on captureExecutor)
    private val captureExecutor = Executors.newSingleThreadExecutor()
    private var posesWriter: BufferedWriter? = null
    private var writtenFrames: Int = 0
    private var writtenTrackingFrames: Int = 0
    private var writtenMaxStepM: Float = 0f

    @Volatile
    private var latestLive: LiveState? = null
    private var lastMessage: String = "等待 ARCore 启动…"
    private var lastResultTitle: String = ""
    private var lastExportUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        setupUi()
        hideSystemBars()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
    }

    private fun setupUi() {
        renderer = CaptureRenderer(
            onLive = { live -> mainHandler.post { latestLive = live; refreshUi() } },
            onCaptured = { /* legacy burst path unused in continuous video mode */ },
            onBurstDone = { /* legacy burst path unused in continuous video mode */ },
            onMessage = { msg -> mainHandler.post { setMessage(msg) } },
            onVideoPose = { rec -> captureExecutor.execute { writePoseLine(rec) } },
            onVideoStopped = { ev -> mainHandler.post { handleVideoStopped(ev) } }
        )

        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setEGLConfigChooser(RecordableEglConfigChooser())
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }

        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x88000000.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            maxLines = 1
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }

        messageView = TextView(this).apply {
            setTextColor(0xFFEEEEEE.toInt())
            setBackgroundColor(0x88000000.toInt())
            textSize = 10.5f
            maxLines = 2
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }

        sceneNameEdit = EditText(this).apply {
            setText("scene$sceneCounter")
            hint = "场景名"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF888888.toInt())
            setBackgroundColor(0x33FFFFFF)
            setPadding(dp(6), 0, dp(6), 0)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(40)).apply {
                bottomMargin = dp(12)
            }
        }

        btnRecordToggle = sidebarButton("开始录制", heightDp = 72) { onRecordToggleClicked() }
        btnShare = sidebarButton("分享", heightDp = 44) { onShareClicked() }.apply {
            isEnabled = false
            setBackgroundColor(0xFF333333.toInt())
            setTextColor(Color.WHITE)
            (layoutParams as LinearLayout.LayoutParams).topMargin = dp(12)
        }

        val viewfinderPane = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(
                glView,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            )
            addView(
                statusView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.START
                ).apply {
                    marginStart = dp(10)
                    topMargin = dp(8)
                    marginEnd = dp(10)
                }
            )
            addView(
                messageView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.START
                ).apply {
                    marginStart = dp(10)
                    bottomMargin = dp(8)
                    marginEnd = dp(10)
                }
            )
        }

        val sidebar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(0xEE111111.toInt())
            setPadding(dp(10), dp(16), dp(10), dp(16))
            addView(sceneNameEdit)
            addView(btnRecordToggle)
            addView(btnShare)
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
            addView(
                viewfinderPane,
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            )
            addView(
                sidebar,
                LinearLayout.LayoutParams(dp(124), ViewGroup.LayoutParams.MATCH_PARENT)
            )
        }
        setContentView(root)
        refreshUi()
    }

    private fun sidebarButton(label: String, heightDp: Int, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 13f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(6), 0, dp(6), 0)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(heightDp))
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

    private fun refreshUi() {
        if (!::statusView.isInitialized) return
        val live = latestLive
        val tracking = live?.tracking ?: "启动中"
        val sb = StringBuilder()

        sb.append(tracking)
            .append(" | ")
            .append(VIDEO_CAPTURE_WIDTH).append("x").append(VIDEO_CAPTURE_HEIGHT)
            .append(" ").append(VIDEO_CAPTURE_FPS).append("fps")

        if (isRecording || isStopping) {
            val frames = live?.recordedFrames ?: 0
            val trk = live?.recordedTrackingFrames ?: 0
            val pct = if (frames > 0) (100f * trk / frames) else 0f
            val dur = live?.recordedDurationSec ?: 0f
            val maxStep = live?.maxStepTranslationM ?: 0f
            sb.append(if (isStopping) " | ● 收尾中…" else " | ● ")
                .append(f1(dur)).append("s · ").append(frames).append("帧")
                .append(" (").append(f1(pct)).append("% · max ").append(f2(maxStep)).append("m)")
        } else if (isExporting) {
            sb.append(" | 导出中…")
        } else {
            val p = live?.pose
            if (p != null) {
                sb.append(" | ").append(focusModeDesc)
                    .append(" | xyz(").append(f2(p.tx)).append(",").append(f2(p.ty)).append(",").append(f2(p.tz)).append(")")
            } else {
                sb.append(" | ").append(focusModeDesc)
            }
        }
        statusView.text = sb.toString()

        val msgText = buildString {
            if (lastResultTitle.isNotEmpty()) append(lastResultTitle)
            if (lastMessage.isNotEmpty()) {
                if (isNotEmpty()) append('\n')
                append(lastMessage)
            }
        }
        if (msgText.isEmpty()) {
            messageView.visibility = View.GONE
        } else {
            messageView.visibility = View.VISIBLE
            messageView.text = msgText
        }

        when {
            isStopping || isExporting -> {
                btnRecordToggle.text = if (isStopping) "停止中…" else "导出中…"
                btnRecordToggle.isEnabled = false
                btnRecordToggle.setBackgroundColor(0xFF555555.toInt())
                btnRecordToggle.setTextColor(Color.WHITE)
                sceneNameEdit.isEnabled = false
            }
            isRecording -> {
                btnRecordToggle.text = "停止并导出"
                btnRecordToggle.isEnabled = true
                btnRecordToggle.setBackgroundColor(0xFFD32F2F.toInt())
                btnRecordToggle.setTextColor(Color.WHITE)
                sceneNameEdit.isEnabled = false
            }
            else -> {
                btnRecordToggle.text = "开始录制"
                btnRecordToggle.isEnabled = true
                btnRecordToggle.setBackgroundColor(0xFF1565C0.toInt())
                btnRecordToggle.setTextColor(Color.WHITE)
                sceneNameEdit.isEnabled = true
            }
        }
    }

    private fun setMessage(msg: String) {
        lastMessage = msg
        refreshUi()
    }

    // ------------------------------------------------------------------ lifecycle / session

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            if (!cameraPermissionRequested) {
                cameraPermissionRequested = true
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
            return
        }
        ensureGlAndSession()
    }

    private fun ensureGlAndSession() {
        if (!activityResumed) return
        if (!glResumed) {
            renderer.setDisplayRotation(displayRotation())
            glView.onResume()
            glResumed = true
        }
        if (isExporting) {
            setMessage("正在完成上一场景导出，请稍等…")
            return
        }
        if (session == null) startSessionWhenReady()
    }

    override fun onPause() {
        activityResumed = false
        if (isRecording && !isStopping) {
            interruptedCurrent = true
            isStopping = true
            stopHandled = false
            // Stop and flush MediaCodec synchronously on the GL thread before pausing GL context.
            val latch = CountDownLatch(1)
            glView.queueEvent {
                try {
                    renderer.stopVideoRecordingNow()
                } finally {
                    latch.countDown()
                }
            }
            runCatching { latch.await(2000L, TimeUnit.MILLISECONDS) }
        }
        if (glResumed) {
            glView.onPause()
            glResumed = false
        }
        teardownSession()
        super.onPause()
    }

    override fun onDestroy() {
        captureExecutor.shutdown()
        super.onDestroy()
    }

    private fun teardownSession() {
        val s = session
        session = null
        renderer.setSession(null)
        if (s != null) {
            runCatching { s.pause() }
            runCatching { s.close() }
        }
    }

    private fun startSessionWhenReady() {
        if (session != null || !activityResumed) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val availability = capabilityProbe.availability()
        val unknownError = availability == ArCoreApk.Availability.UNKNOWN_ERROR
        if (availability.isUnknown && !unknownError) {
            if (retryCount < 10) {
                retryCount++
                setMessage("ARCore 可用性检测中…（${availability.name}）")
                mainHandler.postDelayed({ startSessionWhenReady() }, 500L)
            } else {
                setMessage("ARCore 可用性检测超时：$availability")
            }
            return
        }
        if (availability.isUnsupported) {
            setMessage("此设备不支持 ARCore：$availability")
            return
        }
        val installStatus = try {
            ArCoreApk.getInstance().requestInstall(this, !installRequested)
        } catch (e: UnavailableUserDeclinedInstallationException) {
            setMessage("你拒绝了安装/更新 ARCore，采集无法进行")
            return
        } catch (e: UnavailableDeviceNotCompatibleException) {
            setMessage("设备不兼容 ARCore：${e.message}")
            return
        } catch (e: Throwable) {
            setMessage("requestInstall 失败：${e.javaClass.simpleName}: ${e.message}")
            return
        }
        if (installStatus == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
            installRequested = true
            setMessage("需要安装/更新 ARCore（Google Play Services for AR）；安装完成后返回本页")
            return
        }
        try {
            val newSession = createConfiguredSession()
            session = newSession
            retryCount = 0
            sessionId = "sess-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) +
                "-" + (1000..9999).random()
            renderer.setSession(newSession)
            renderer.setDisplayRotation(displayRotation())
            setMessage("ARCore 已就绪。等 TRACKING 后按「开始录制」，站定对准主体左右各挪半步（约 35 cm，录 2–3 秒）")
        } catch (e: UnavailableArcoreNotInstalledException) {
            setMessage("ARCore 未安装：${e.message}")
        } catch (e: UnavailableApkTooOldException) {
            setMessage("ARCore 版本过旧：${e.message}")
        } catch (e: UnavailableSdkTooOldException) {
            setMessage("ARCore SDK 版本不满足：${e.message}")
        } catch (e: UnavailableDeviceNotCompatibleException) {
            setMessage("设备不兼容 ARCore Session：${e.message}")
        } catch (e: Throwable) {
            setMessage("创建 ARCore Session 失败：${e.javaClass.simpleName}: ${e.message}")
        }
        refreshUi()
    }

    private fun createConfiguredSession(): Session {
        val s = Session(this)
        val config = Config(s)
        // Disable ARCore depth so CPU/GPU stay focused on smooth 30fps video + VIO tracking.
        config.depthMode = Config.DepthMode.DISABLED
        // Prefer FIXED focus to eliminate lens breathing shifting fx/fy mid-video.
        config.focusMode = Config.FocusMode.FIXED
        config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        config.lightEstimationMode = Config.LightEstimationMode.DISABLED
        config.planeFindingMode = Config.PlaneFindingMode.DISABLED

        if (!s.isSupported(config)) {
            config.focusMode = Config.FocusMode.AUTO
        }
        if (!s.isSupported(config)) {
            config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
        }
        s.configure(config)

        val applied = runCatching { s.config }.getOrNull()
        depthModeDesc = applied?.depthMode?.name ?: "DISABLED"
        focusModeDesc = applied?.focusMode?.name ?: "UNKNOWN"

        val supported = runCatching { s.supportedCameraConfigs }.getOrDefault(emptyList())
        val back = supported.filter { it.facingDirection == CameraConfig.FacingDirection.BACK }
        val pool = back.ifEmpty { supported }
        // Prefer 16:9 landscape configs (1280x720 or 1920x1080) matching video aspect ratio.
        val targetAspect = VIDEO_CAPTURE_WIDTH.toFloat() / VIDEO_CAPTURE_HEIGHT.toFloat()
        val chosen = pool.filter {
            val w = it.imageSize.width
            val h = it.imageSize.height
            w >= VIDEO_CAPTURE_WIDTH && w > h && h > 0 && abs(w.toFloat() / h.toFloat() - targetAspect) < 0.05f
        }.sortedWith(
            compareBy<CameraConfig> {
                if (it.imageSize.width == VIDEO_CAPTURE_WIDTH && it.imageSize.height == VIDEO_CAPTURE_HEIGHT) 0 else 1
            }.thenByDescending { it.fpsRange.upper }
                .thenBy { it.imageSize.width.toLong() * it.imageSize.height }
        ).firstOrNull()
            ?: pool.maxByOrNull { it.imageSize.width.toLong() * it.imageSize.height }

        if (chosen != null) {
            runCatching { s.cameraConfig = chosen }
        }
        val appliedCfg = runCatching { s.cameraConfig }.getOrNull()
        cameraConfigDesc = appliedCfg?.let { formatCameraConfig(it) } ?: "n/a"
        arCoreVersion = packageVersionName("com.google.ar.core")
        return s
    }

    private fun displayRotation(): Int {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                display?.rotation
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay.rotation
            }
        }.getOrNull() ?: Surface.ROTATION_0
    }

    private fun packageVersionName(pkg: String): String = runCatching {
        packageManager.getPackageInfo(pkg, 0).versionName ?: "?"
    }.getOrDefault("未安装")

    // ------------------------------------------------------------------ continuous video capture

    private fun onRecordToggleClicked() {
        if (isStopping || isExporting) return
        if (!isRecording) {
            startVideoCapture()
        } else {
            stopVideoCapture(interrupted = false)
        }
    }

    private fun startVideoCapture() {
        if (session == null) {
            setMessage("ARCore 尚未启动，请稍候…")
            return
        }
        val live = latestLive
        if (live == null || live.tracking != "TRACKING") {
            setMessage("提示：尚未 TRACKING，仍将开始录制（未跟踪帧 pose 为 null，建议等稳定后再拍）")
        } else {
            setMessage("正在录制视频与逐帧位姿… 请缓慢横向轻移半步（约 35 cm，保持对准主体）")
        }

        val safe = CaptureStorage.sanitizeSceneName(sceneNameEdit.text?.toString().orEmpty())
        sceneName = safe
        val root = File(getExternalFilesDir(null) ?: filesDir, "capture")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        var dir = File(root, "${stamp}_${safe}")
        var suffix = 1
        while (dir.exists()) {
            dir = File(root, "${stamp}_${safe}_${suffix++}")
        }
        dir.mkdirs()

        sceneDir = dir
        recordingStartedAtMs = System.currentTimeMillis()
        isRecording = true
        isStopping = false
        stopHandled = false
        interruptedCurrent = false

        val posesFile = File(dir, "poses.jsonl")
        captureExecutor.execute {
            runCatching { posesWriter?.close() }
            posesWriter = BufferedWriter(OutputStreamWriter(FileOutputStream(posesFile), Charsets.UTF_8))
            writtenFrames = 0
            writtenTrackingFrames = 0
            writtenMaxStepM = 0f
        }

        renderer.startVideoRecording(
            outputFile = File(dir, "video.mp4"),
            width = VIDEO_CAPTURE_WIDTH,
            height = VIDEO_CAPTURE_HEIGHT,
            bitrateBps = VIDEO_CAPTURE_BITRATE_BPS,
            fps = VIDEO_CAPTURE_FPS
        )
        refreshUi()
    }

    private fun stopVideoCapture(interrupted: Boolean) {
        if (!isRecording || isStopping) return
        interruptedCurrent = interruptedCurrent || interrupted
        isStopping = true
        stopHandled = false
        renderer.stopVideoRecording()
        setMessage("正在结束编码并打包导出（约 1–3 秒）…")
        refreshUi()
    }

    private fun writePoseLine(rec: VideoPoseRecord) {
        val writer = posesWriter ?: return
        try {
            writer.write(videoPoseRecordToJson(rec).toString())
            writer.newLine()
            writtenFrames++
            if (rec.pose != null) {
                writtenTrackingFrames++
                val s = rec.stepTranslationM
                if (s != null && s > writtenMaxStepM) {
                    writtenMaxStepM = s
                }
            }
        } catch (t: Throwable) {
            mainHandler.post { setMessage("写入 poses.jsonl 失败：${t.javaClass.simpleName}: ${t.message}") }
        }
    }

    private fun handleVideoStopped(ev: VideoStopEvent) {
        if (stopHandled) return
        stopHandled = true
        isRecording = false
        isStopping = false

        val dir = sceneDir
        if (ev.error != null && ev.frameCount == 0) {
            captureExecutor.execute {
                runCatching { posesWriter?.close() }
                posesWriter = null
            }
            sceneDir = null
            setMessage("启动视频编码失败：${ev.error}")
            refreshUi()
            return
        }
        if (dir == null) {
            refreshUi()
            return
        }

        isExporting = true
        val meta = VideoSessionMeta(
            sceneId = dir.name,
            sceneName = sceneName,
            startedAtMs = recordingStartedAtMs,
            finishedAtMs = System.currentTimeMillis(),
            sessionId = sessionId,
            cameraConfig = cameraConfigDesc,
            depthMode = depthModeDesc,
            focusMode = focusModeDesc,
            videoFile = "video.mp4",
            videoWidth = VIDEO_CAPTURE_WIDTH,
            videoHeight = VIDEO_CAPTURE_HEIGHT,
            videoBitrateBps = VIDEO_CAPTURE_BITRATE_BPS,
            targetFps = VIDEO_CAPTURE_FPS,
            frameCount = ev.frameCount,
            trackingFrameCount = ev.trackingFrames,
            droppedFrameCount = ev.droppedFrames,
            durationSec = ev.durationSec,
            maxStepTranslationM = ev.maxStepTranslationM,
            interrupted = interruptedCurrent,
            deviceSummary = "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            arCoreVersion = arCoreVersion,
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        )
        val appContext = applicationContext
        refreshUi()

        captureExecutor.execute {
            try {
                // All prior writePoseLine tasks have already completed on this single-thread executor.
                posesWriter?.flush()
                posesWriter?.close()
                posesWriter = null

                val finalMeta = meta.copy(
                    frameCount = if (ev.frameCount > 0) ev.frameCount else writtenFrames,
                    trackingFrameCount = if (ev.trackingFrames > 0) ev.trackingFrames else writtenTrackingFrames,
                    maxStepTranslationM = maxOf(ev.maxStepTranslationM, writtenMaxStepM)
                )
                CaptureStorage.writeVideoManifestJson(dir, finalMeta)
                val frameCheck = verifyDecodedFirstFrame(File(dir, finalMeta.videoFile))
                val export = CaptureStorage.exportZip(appContext, dir)
                mainHandler.post { onVideoFinalized(finalMeta, export, ev.error, frameCheck) }
            } catch (t: Throwable) {
                mainHandler.post {
                    isExporting = false
                    setMessage("导出失败：${t.javaClass.simpleName}: ${t.message}")
                    refreshUi()
                }
            }
        }
    }

    private fun verifyDecodedFirstFrame(videoFile: File): String {
        if (!videoFile.exists() || videoFile.length() == 0L) {
            return "首帧校验失败（文件为空）"
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            val bmp = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (bmp != null) {
                val info = "首帧校验通过 (${bmp.width}x${bmp.height})"
                bmp.recycle()
                info
            } else {
                "首帧校验失败（无法解码）"
            }
        } catch (t: Throwable) {
            "首帧校验异常（${t.javaClass.simpleName}）"
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun onVideoFinalized(
        meta: VideoSessionMeta,
        export: ExportResult,
        encoderErr: String?,
        frameCheck: String
    ) {
        isExporting = false
        sceneDir = null
        sceneCounter++
        sceneNameEdit.setText("scene$sceneCounter")

        if (export.uri != null) {
            lastExportUri = export.uri
            btnShare.isEnabled = true
        }
        val pct = if (meta.frameCount > 0) (100f * meta.trackingFrameCount / meta.frameCount) else 0f
        val exportLabel = if (export.success) "已导出：${export.displayPath}" else "导出失败：${export.error ?: "未知错误"}"
        lastResultTitle = "${meta.sceneId} | ${f1(meta.durationSec)}s · ${meta.frameCount}帧 (TRACKING ${f1(pct)}%) | $frameCheck | $exportLabel"
        lastMessage = when {
            encoderErr != null -> "录制中断（${encoderErr}），已尽力导出"
            meta.interrupted -> "切后台/退出导致录制提前停止，已尽力导出"
            export.success -> "录制与导出完成！可拷贝或分享压缩包到电脑做选帧与位姿精修"
            else -> "导出异常，请检查存储权限"
        }
        refreshUi()
    }

    private fun onShareClicked() {
        val uri = lastExportUri
        if (uri == null) {
            setMessage("还没有可分享的压缩包（也可到 文件管理→下载→SceneCueCapture 拷贝）")
            return
        }
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "分享连续视频采集包"))
        } catch (e: Throwable) {
            setMessage("分享失败：${e.message}；请到 文件管理→下载→SceneCueCapture 拷贝压缩包")
        }
    }

    private fun f1(v: Float): String = String.format(Locale.US, "%.1f", v)
    private fun f2(v: Float): String = String.format(Locale.US, "%.2f", v)
}

/**
 * Chooses an RGBA8888 window EGLConfig with EGL_RECORDABLE_ANDROID=1 (falling back to RGBA8888)
 * so GLSurfaceView preview and MediaCodec Surface share the exact same recordable format.
 */
private class RecordableEglConfigChooser : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: EGLDisplay): EGLConfig {
        val recordableAttribs = intArrayOf(
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_DEPTH_SIZE, 0,
            EGL10.EGL_STENCIL_SIZE, 0,
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
            EGL_RECORDABLE_ANDROID, 1,
            EGL10.EGL_NONE
        )
        chooseFirst(egl, display, recordableAttribs)?.let { return it }

        val rgbaAttribs = intArrayOf(
            EGL10.EGL_RED_SIZE, 8,
            EGL10.EGL_GREEN_SIZE, 8,
            EGL10.EGL_BLUE_SIZE, 8,
            EGL10.EGL_ALPHA_SIZE, 8,
            EGL10.EGL_DEPTH_SIZE, 0,
            EGL10.EGL_STENCIL_SIZE, 0,
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
            EGL10.EGL_NONE
        )
        chooseFirst(egl, display, rgbaAttribs)?.let { return it }

        val minimalAttribs = intArrayOf(
            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL10.EGL_SURFACE_TYPE, EGL10.EGL_WINDOW_BIT,
            EGL10.EGL_NONE
        )
        return chooseFirst(egl, display, minimalAttribs)
            ?: throw IllegalStateException("No compatible EGLConfig found for GLSurfaceView")
    }

    private fun chooseFirst(egl: EGL10, display: EGLDisplay, attribs: IntArray): EGLConfig? {
        val numConfigs = IntArray(1)
        if (!egl.eglChooseConfig(display, attribs, null, 0, numConfigs) || numConfigs[0] <= 0) {
            return null
        }
        val configs = arrayOfNulls<EGLConfig>(1)
        return if (egl.eglChooseConfig(display, attribs, configs, 1, numConfigs) && numConfigs[0] > 0) {
            configs[0]
        } else {
            null
        }
    }

    companion object {
        private const val EGL_OPENGL_ES2_BIT = 4
        private const val EGL_RECORDABLE_ANDROID = 0x3142
    }
}
