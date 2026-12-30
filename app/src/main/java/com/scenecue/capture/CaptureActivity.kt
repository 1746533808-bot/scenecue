package com.scenecue.capture

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Task 1 minimal capture tool (single ARCore session):
 *  - input: 8 stops x 4-frame bursts along a lateral line (-0.75..+0.75 m around origin)
 *  - eval : origin / left 0.5 m / right 0.5 m held-out frames (same session, never used for modeling)
 *  - each frame = RGB JPEG (q95) + T_WC + intrinsics from the same ARCore frame/timestamp
 *  - on finish: validation.json + manifest.json + frames.jsonl + zip in Downloads/SceneCueCapture
 */
class CaptureActivity : ComponentActivity() {

    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: CaptureRenderer
    private lateinit var statusView: TextView
    private lateinit var sceneNameEdit: EditText
    private lateinit var btnOrigin: Button
    private lateinit var btnInput: Button
    private lateinit var btnEvalOrigin: Button
    private lateinit var btnEvalLeft: Button
    private lateinit var btnEvalRight: Button
    private lateinit var btnFinish: Button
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
    private var sessionStartedAtMs: Long = 0L
    private var cameraConfigDesc: String = "n/a"
    private var depthModeDesc: String = "n/a"
    private var arCoreVersion: String = "?"

    @Volatile
    private var originPose: PoseWc? = null
    private var originSetAtNs: Long = 0L
    private var originSetAtMs: Long = 0L

    private var sceneDir: File? = null
    private var sceneName: String = ""
    private var sceneCreatedAtMs: Long = 0L
    private var sceneClosed = false
    private var finalizing = false
    private var pausedDuringScene = false
    private var sceneCounter = 1
    private var nextStopNumber = 1
    private var requestedInputFrames = 0
    private var burstInFlight = false
    private var nextInputSeq = 1

    private val records = mutableListOf<FrameRecord>()
    private val recordsLock = Any()
    private val captureExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var latestLive: LiveState? = null
    private var lastMessage: String = "等待 ARCore 启动…"
    private var lastResultTitle: String = ""
    private var lastResultProblems: List<String> = emptyList()
    private var lastExportUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setupUi()
    }

    private fun setupUi() {
        renderer = CaptureRenderer(
            onLive = { live -> mainHandler.post { latestLive = live; refreshUi() } },
            onCaptured = { cap -> captureExecutor.execute { processCaptured(cap) } },
            onBurstDone = { ev -> mainHandler.post { onBurstFinished(ev) } },
            onMessage = { msg -> mainHandler.post { setMessage(msg) } }
        )
        glView = GLSurfaceView(this).apply {
            setEGLContextClientVersion(2)
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(10), dp(6), dp(10), dp(6))
        }
        sceneNameEdit = EditText(this).apply {
            setText("scene$sceneCounter")
            hint = "场景名"
            textSize = 13f
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF888888.toInt())
            setBackgroundColor(0x33FFFFFF)
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = LinearLayout.LayoutParams(dp(104), dp(46)).apply {
                marginStart = dp(3)
                marginEnd = dp(3)
            }
        }

        btnOrigin = actionButton("设起点") { onOriginClicked() }
        btnInput = actionButton("拍 input（连拍4张）") { onInputClicked() }
        btnFinish = actionButton("结束并导出") { onFinishClicked() }
        btnShare = actionButton("分享压缩包") { onShareClicked() }
        btnShare.isEnabled = false
        (btnInput.layoutParams as LinearLayout.LayoutParams).weight = 1.65f
        (btnFinish.layoutParams as LinearLayout.LayoutParams).weight = 1.15f
        btnEvalOrigin = actionButton("eval 原位") { onEvalClicked("origin") }
        btnEvalLeft = actionButton("eval 左移0.5m") { onEvalClicked("left") }
        btnEvalRight = actionButton("eval 右移0.5m") { onEvalClicked("right") }

        val guideView = TextView(this).apply {
            setTextColor(0xFFCCCCCC.toInt())
            textSize = 10.5f
            text = "流程：横屏拿稳，等显示 TRACKING → 站中间对好主体按[设起点] → 沿直线横移，在 -0.75/-0.55/-0.35/-0.15/+0.15/+0.35/+0.55/+0.75 m 这 8 个点各停稳按一次[拍input]（每点4张，共32张，避开 0 和 ±0.5）→ 回原位拍[eval 原位] → 左移0.5m拍[eval 左移] → 右移0.5m拍[eval 右移] → [结束并导出]。全程不要锁屏/切后台！"
            setPadding(dp(4), dp(1), dp(4), dp(3))
        }
        val evalLabel = TextView(this).apply {
            text = " 验真照:"
            setTextColor(Color.WHITE)
            textSize = 12f
            setPadding(dp(4), 0, dp(4), 0)
        }
        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(sceneNameEdit)
            addView(btnOrigin)
            addView(btnInput)
            addView(btnFinish)
            addView(btnShare)
        }
        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(evalLabel)
            addView(btnEvalOrigin)
            addView(btnEvalLeft)
            addView(btnEvalRight)
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xDD111111.toInt())
            setPadding(dp(4), dp(3), dp(4), dp(5))
            addView(guideView)
            addView(row1)
            addView(row2)
        }
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        root.addView(
            glView,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        root.addView(
            statusView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                marginStart = dp(6)
                marginEnd = dp(6)
                topMargin = dp(6)
            }
        )
        root.addView(
            controls,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        )
        setContentView(root)
        refreshUi()
    }

    private fun actionButton(label: String, onClick: () -> Unit): Button = Button(this).apply {
        text = label
        textSize = 12.5f
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(8), 0, dp(8), 0)
        layoutParams = LinearLayout.LayoutParams(0, dp(46), 1f).apply {
            marginStart = dp(3)
            marginEnd = dp(3)
        }
        setOnClickListener { onClick() }
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
    ).toInt()

    private fun refreshUi() {
        if (!::statusView.isInitialized) return
        val live = latestLive
        val sb = StringBuilder()
        val tracking = live?.tracking ?: "启动中"
        sb.append("状态: ").append(tracking)
        live?.intrinsics?.let { intr ->
            sb.append(" | ").append(intr.width).append("x").append(intr.height).append(" JPEG").append(CAPTURE_JPEG_QUALITY)
        }
        if (tracking != "TRACKING") sb.append("（稳住手机，等 TRACKING）")
        sb.append('\n')
        val off = live?.offset
        if (originPose == null) {
            sb.append("起点: 未设（站中间对好主体后按「设起点」）")
        } else if (off == null) {
            sb.append("起点: 已设 | 偏移: 等待跟踪")
        } else {
            sb.append("偏移: ").append(formatOffset(off))
            sb.append(" | 目标: 原位0 左-0.50 右+0.50m 朝向≤8°")
        }
        val (inCount, stopCount, evalLabels) = synchronized(recordsLock) {
            val ins = records.filter { it.split == "input" }
            Triple(
                ins.size,
                ins.mapNotNull { it.stopId }.distinct().size,
                records.filter { it.split == "eval" }.mapNotNull { it.label }.toSet()
            )
        }
        sb.append('\n')
        sb.append("input ").append(inCount).append("张/").append(stopCount).append("组（目标25–50） | eval 原位")
            .append(if ("origin" in evalLabels) "已拍" else "未拍").append(" 左")
            .append(if ("left" in evalLabels) "已拍" else "未拍").append(" 右")
            .append(if ("right" in evalLabels) "已拍" else "未拍")
        if (burstInFlight) sb.append(" | 连拍中…")
        if (finalizing) sb.append(" | 导出中…")
        sceneDir?.let { sb.append(" | 场景: ").append(sceneName) }
        sb.append('\n').append("消息: ").append(lastMessage)
        if (lastResultTitle.isNotEmpty()) {
            sb.append('\n').append(lastResultTitle)
            lastResultProblems.forEach { sb.append('\n').append("  ").append(it) }
        }
        statusView.text = sb.toString()
    }

    private fun setMessage(msg: String) {
        lastMessage = msg
        refreshUi()
    }

    // ------------------------------------------------------------------ session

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
        if (finalizing) {
            setMessage("正在完成上一场景的导出，请稍等…")
            return
        }
        if (session == null) startSessionWhenReady()
    }

    override fun onPause() {
        activityResumed = false
        if (glResumed) {
            glView.onPause()
            glResumed = false
        }
        if (sceneDir != null && !sceneClosed) {
            pausedDuringScene = true
            finalizeSceneAsync(interrupted = true)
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
            sessionStartedAtMs = System.currentTimeMillis()
            sessionId = "sess-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(sessionStartedAtMs)) +
                "-" + (1000..9999).random()
            renderer.setSession(newSession)
            renderer.setDisplayRotation(displayRotation())
            setMessage("ARCore 已启动。等画面锁定 TRACKING 后，站到中间对好主体按「设起点」")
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
        val depthAuto = s.isDepthModeSupported(Config.DepthMode.AUTOMATIC)
        config.depthMode = if (depthAuto) Config.DepthMode.AUTOMATIC else Config.DepthMode.DISABLED
        config.focusMode = Config.FocusMode.AUTO
        config.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
        config.lightEstimationMode = Config.LightEstimationMode.DISABLED
        config.planeFindingMode = Config.PlaneFindingMode.DISABLED
        s.configure(config)
        if (!s.isSupported(config)) {
            config.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
            s.configure(config)
        }
        if (!s.isSupported(config) && config.depthMode != Config.DepthMode.DISABLED) {
            config.depthMode = Config.DepthMode.DISABLED
            s.configure(config)
        }
        val applied = runCatching { s.config }.getOrNull()
        depthModeDesc = applied?.depthMode?.name ?: "UNKNOWN"

        val supported = runCatching { s.supportedCameraConfigs }.getOrDefault(emptyList())
        val back = supported.filter { it.facingDirection == CameraConfig.FacingDirection.BACK }
        val pool = back.ifEmpty { supported }
        val highRes = pool.filter {
            val w = it.imageSize.width
            val h = it.imageSize.height
            w in 1280..1920 && w > h
        }.sortedByDescending { it.imageSize.width.toLong() * it.imageSize.height }
        val chosen = highRes.firstOrNull() ?: pool.maxByOrNull { it.imageSize.width.toLong() * it.imageSize.height }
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

    // ------------------------------------------------------------------ buttons

    private fun onOriginClicked() {
        if (finalizing) {
            setMessage("正在导出，请稍等…")
            return
        }
        val live = latestLive
        if (live == null || live.tracking != "TRACKING" || live.pose == null) {
            setMessage("画面还没锁定（TRACKING）；稳住手机等一两秒再按「设起点」")
            return
        }
        val alreadyStarted = synchronized(recordsLock) { records.isNotEmpty() }
        if (alreadyStarted || burstInFlight) {
            setMessage("本场景已开始拍摄，起点不能再改；要重来请先按「结束并导出」再开新场景")
            return
        }
        ensureSceneStarted()
        originPose = live.pose
        originSetAtNs = live.frameTimestampNs
        originSetAtMs = System.currentTimeMillis()
        renderer.setOrigin(live.pose)
        setMessage("已设起点。走到最左边 -0.75m 处按「拍 input」；依次在 -0.75,-0.55,-0.35,-0.15,+0.15,+0.35,+0.55,+0.75m 各拍一组")
        refreshUi()
    }

    private fun onInputClicked() {
        if (finalizing) {
            setMessage("正在导出，请稍等…")
            return
        }
        if (originPose == null) {
            setMessage("请先站到中间对好主体，按「设起点」")
            return
        }
        val live = latestLive
        if (live == null || live.tracking != "TRACKING") {
            setMessage("画面还没锁定（TRACKING）；稳住手机等一拍再按")
            return
        }
        if (burstInFlight) {
            setMessage("上一组还在连拍，保持稳定别动…")
            return
        }
        if (requestedInputFrames + 4 > CaptureMath.INPUT_MAX) {
            setMessage("已达 ${CaptureMath.INPUT_MAX} 张上限；请去拍 eval，然后按「结束并导出」")
            return
        }
        val stopId = "s%02d".format(nextStopNumber++)
        burstInFlight = true
        requestedInputFrames += 4
        renderer.requestBurst(stopId, 4)
        setMessage("第 ${stopId.removePrefix("s").toIntOrNull() ?: 0} 组连拍中：保持手机稳定别动（约 1 秒）…")
        refreshUi()
    }

    private fun onBurstFinished(ev: BurstDoneEvent) {
        burstInFlight = false
        if (ev.saved < ev.expected) {
            requestedInputFrames = (requestedInputFrames - (ev.expected - ev.saved)).coerceAtLeast(0)
        }
        val sn = ev.stopId.removePrefix("s").toIntOrNull() ?: 0
        setMessage(
            if (ev.timedOut) {
                "第 $sn 组连拍超时（跟踪不稳），只拍到 ${ev.saved}/${ev.expected} 张；可在这个位置补拍一组"
            } else {
                "第 $sn 组连拍完成：${ev.saved} 张（后台正在写入磁盘）"
            }
        )
        refreshUi()
    }

    private fun onEvalClicked(label: String) {
        if (finalizing) {
            setMessage("正在导出，请稍等…")
            return
        }
        if (originPose == null) {
            setMessage("请先按「设起点」")
            return
        }
        if (burstInFlight) {
            setMessage("先等这组连拍结束（约 1 秒）再拍 eval")
            return
        }
        val live = latestLive
        if (live == null || live.tracking != "TRACKING") {
            setMessage("画面还没锁定（TRACKING）；等稳住了再拍 eval")
            return
        }
        val off = live.offset
        if (off == null) {
            setMessage("等待位姿更新，稍后再按一次")
            return
        }
        val check = CaptureMath.evalCheck(label, off)
        if (!check.ok) {
            setMessage("还不能拍 eval ${evalName(label)}：${check.message}")
            return
        }
        renderer.requestEval(label)
        setMessage("正在拍 eval ${evalName(label)}…（保持不动）")
    }

    private fun onFinishClicked() {
        if (finalizing) {
            setMessage("正在导出，请稍等…")
            return
        }
        if (sceneDir == null || originPose == null) {
            setMessage("还没有开始场景：先按「设起点」并拍摄 input/eval")
            return
        }
        finalizeSceneAsync(interrupted = pausedDuringScene)
        setMessage("正在校验并打包导出（约 1–3 秒）…")
    }

    private fun onShareClicked() {
        val uri = lastExportUri
        if (uri == null) {
            setMessage("还没有可分享的压缩包（仅导出到“下载”目录的包支持直接分享；也可连电脑拷贝）")
            return
        }
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "分享采集压缩包"))
        } catch (e: Throwable) {
            setMessage("分享失败：${e.message}；请到 文件管理→下载→SceneCueCapture 拷贝压缩包")
        }
    }

    // ------------------------------------------------------------------ scene data

    private fun ensureSceneStarted() {
        if (sceneDir != null) return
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
        File(dir, "input").mkdirs()
        File(dir, "eval").mkdirs()
        sceneDir = dir
        sceneCreatedAtMs = System.currentTimeMillis()
        sceneClosed = false
        pausedDuringScene = false
        sceneNameEdit.isEnabled = false
    }

    private fun resetSceneState() {
        renderer.cancelPending()
        originPose = null
        renderer.setOrigin(null)
        originSetAtNs = 0L
        originSetAtMs = 0L
        synchronized(recordsLock) { records.clear() }
        sceneDir = null
        sceneName = ""
        sceneCreatedAtMs = 0L
        sceneClosed = false
        pausedDuringScene = false
        nextStopNumber = 1
        requestedInputFrames = 0
        burstInFlight = false
        nextInputSeq = 1
        latestLive = null
        sceneCounter++
        sceneNameEdit.isEnabled = true
        sceneNameEdit.setText("scene$sceneCounter")
        refreshUi()
    }

    private fun processCaptured(c: CapturedFrame) {
        try {
            val nv21 = CaptureStorage.yuvToNv21(c)
            val sharpness = CaptureMath.lumaSharpness(nv21, c.width, c.height)
            val jpeg = CaptureStorage.encodeJpeg(nv21, c.width, c.height, CAPTURE_JPEG_QUALITY)
                ?: throw IllegalStateException("JPEG 编码失败")
            val dir = sceneDir ?: throw IllegalStateException("场景目录不存在")
            val frameId: String
            val relFile: String
            if (c.split == "eval") {
                val label = c.evalLabel ?: "unknown"
                frameId = "eval-$label"
                relFile = "eval/eval_$label.jpg"
            } else {
                val seq = nextInputSeq++
                frameId = "input-%04d".format(seq)
                relFile = "input/input_%04d.jpg".format(seq)
            }
            val outFile = File(dir, relFile)
            outFile.parentFile?.mkdirs()
            outFile.writeBytes(jpeg)
            val depthRef = CaptureStorage.writeDepthFiles(dir, frameId, c)
            val record = FrameRecord(
                frameId = frameId,
                split = c.split,
                file = relFile,
                label = c.evalLabel,
                stopId = c.stopId,
                burstIndex = c.burstIndex,
                jpegQuality = CAPTURE_JPEG_QUALITY,
                jpegBytes = jpeg.size.toLong(),
                width = c.width,
                height = c.height,
                timestampNs = c.frameTimestampNs,
                rgbTimestampNs = c.imageTimestampNs,
                rgbFrameDeltaMs = abs(c.frameTimestampNs - c.imageTimestampNs) / 1_000_000f,
                tracking = c.tracking,
                pose = c.pose,
                intrinsics = c.intrinsics,
                sharpness = sharpness,
                depth = depthRef,
                offset = c.offset,
                evalTargetErrorM = c.evalTargetErrorM,
                evalOrientationErrorDeg = if (c.split == "eval") c.evalOrientationErrorDeg else null,
                intrinsicsScaled = c.intrinsicsScaled
            )
            synchronized(recordsLock) {
                if (c.split == "eval") records.removeAll { it.split == "eval" && it.label == c.evalLabel }
                records.add(record)
            }
            mainHandler.post {
                if (isDestroyed) return@post
                val msg = if (c.split == "eval") {
                    "已保存 eval ${evalName(c.evalLabel ?: "")}：${formatOffsetShort(c.offset)}，清晰度 ${f1(sharpness)}"
                } else {
                    "已保存 $frameId.jpg（${c.stopId ?: "?"} 第 ${c.burstIndex ?: "?"} 张），清晰度 ${f1(sharpness)}"
                }
                setMessage(msg)
                refreshUi()
            }
        } catch (e: Throwable) {
            mainHandler.post { setMessage("保存帧失败：${e.javaClass.simpleName}: ${e.message}") }
        }
    }

    // ------------------------------------------------------------------ finalize

    private fun finalizeSceneAsync(interrupted: Boolean) {
        if (finalizing) return
        val dir = sceneDir ?: return
        finalizing = true
        sceneClosed = true
        if (interrupted) pausedDuringScene = true
        val meta = SceneFinalizeMeta(
            sceneId = dir.name,
            sceneName = sceneName,
            sceneCreatedAtMs = sceneCreatedAtMs,
            finishedAtMs = System.currentTimeMillis(),
            sessionId = sessionId,
            sessionStartedAtMs = sessionStartedAtMs,
            cameraConfig = cameraConfigDesc,
            depthMode = depthModeDesc,
            originPose = originPose,
            originSetAtMs = originSetAtMs,
            originSetAtNs = originSetAtNs,
            interrupted = pausedDuringScene,
            deviceSummary = "${Build.MANUFACTURER} ${Build.MODEL} / Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})",
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            arCoreVersion = arCoreVersion,
            appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        )
        renderer.cancelPending()
        refreshUi()
        val appContext = applicationContext
        captureExecutor.execute {
            try {
                val recs = synchronized(recordsLock) { records.toList() }
                val report = validateScene(recs, meta.originPose, meta.interrupted)
                CaptureStorage.writeFramesJsonl(dir, recs)
                CaptureStorage.writeValidationJson(dir, report, meta.originPose, recs.size)
                CaptureStorage.writeManifestJson(dir, meta, recs, report)
                val export = CaptureStorage.exportZip(appContext, dir)
                mainHandler.post { onSceneFinalized(meta, report, export, interrupted) }
            } catch (e: Throwable) {
                mainHandler.post {
                    finalizing = false
                    setMessage("导出失败：${e.javaClass.simpleName}: ${e.message}")
                    refreshUi()
                }
            }
        }
    }

    private fun onSceneFinalized(
        meta: SceneFinalizeMeta,
        report: ValidationReport,
        export: ExportResult,
        interrupted: Boolean
    ) {
        finalizing = false
        if (export.uri != null) {
            lastExportUri = export.uri
            btnShare.isEnabled = true
        }
        val exportLabel = if (export.success) "已导出：${export.displayPath}" else "导出失败：${export.error ?: "未知错误"}"
        lastResultTitle = "${meta.sceneId} | ${report.summaryText()} | $exportLabel"
        lastResultProblems = report.problems(3)
        lastMessage = when {
            interrupted -> "场景因切后台/退出中断，已尽力保存；本场景校验不通过，请重拍"
            report.overall == "PASS" -> "本场景通过校验，压缩包已导出；可直接开始下一个场景"
            else -> "本场景有未通过/警告项，详见 validation.json 与上方提示；建议按提示调整后重拍"
        }
        refreshUi()

        resetSceneState()

        if (activityResumed) {
            teardownSession()
            if (!glResumed) {
                renderer.setDisplayRotation(displayRotation())
                glView.onResume()
                glResumed = true
            }
            startSessionWhenReady()
            if (session != null) {
                setMessage("新场景已就绪：站到中间对好主体，按「设起点」")
            }
        } else {
            setMessage("已保存并导出上一场景；回到本页后会自动开始新场景")
        }
    }

    // ------------------------------------------------------------------ formatters

    private fun evalName(label: String): String = when (label) {
        "origin" -> "原位"
        "left" -> "左移"
        "right" -> "右移"
        else -> label
    }

    private fun formatOffset(off: OriginOffset): String {
        val dx = off.dxRight
        val dz = off.dzForward
        val up = -off.dyDown
        val dxText = when {
            abs(dx) < 0.005f -> "0.00m"
            dx > 0f -> "右${f2(dx)}m"
            else -> "左${f2(-dx)}m"
        }
        val dzText = when {
            abs(dz) < 0.005f -> "0.00m"
            dz > 0f -> "前${f2(dz)}m"
            else -> "后${f2(-dz)}m"
        }
        val dyText = when {
            abs(up) < 0.005f -> "0.00m"
            up > 0f -> "上${f2(up)}m"
            else -> "下${f2(-up)}m"
        }
        return "左右 $dxText 前后 $dzText 高低 $dyText 朝向 ${f1(off.rotationDeg)}°"
    }

    private fun formatOffsetShort(off: OriginOffset?): String {
        if (off == null) return "偏移 —"
        return "左右${f2(off.dxRight)}m/前后${f2(off.dzForward)}m/朝向${f1(off.rotationDeg)}°"
    }

    private fun f1(v: Float): String = String.format(Locale.US, "%.1f", v)
    private fun f2(v: Float): String = String.format(Locale.US, "%.2f", v)
}
