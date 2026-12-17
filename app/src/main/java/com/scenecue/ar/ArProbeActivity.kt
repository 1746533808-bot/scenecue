package com.scenecue.ar

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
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
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.RgbFrameMetadata
import com.scenecue.spatial.contract.SpatialObservationFrame
import com.scenecue.spatial.contract.SpatialSessionState
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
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
            updateStaticStatus("相机权限被拒绝，无法启动 ARCore 探针")
        }
    }

    private val arController by lazy { ArCoreSessionController(this) }
    private val capabilityProbe by lazy { ArCoreCapabilityProbe(this) }
    private val imuSensor by lazy { ImuSensorController(this) }
    private val recordingController by lazy { ArCoreRecordingController(this) }
    private val subjectDetector by lazy { MlKitSubjectDetector() }
    private val detectScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val detectInFlight = AtomicBoolean(false)
    @Volatile
    private var latestSubjects: List<ObservedSubject2D> = emptyList()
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
    private var arRecordStopRunnable: Runnable? = null
    private val reportFile: File by lazy { File(filesDir, "ar_probe_report.txt") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "ARCore 空间探针"
        renderer = ArProbeRenderer(
            onUpdate = { frame ->
                runOnUiThread {
                    lastFrame = frame
                    lastRuntime = formatRuntime(frame)
                    refreshStatusText()
                    maybeSaveReport()
                }
            },
            onObservation = { observation ->
                dumpRecorder?.enqueue(observation)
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
            subjectsProvider = { latestSubjects },
            onError = { message ->
                runOnUiThread { updateStaticStatus("ARCore 运行错误：$message") }
            }
        )
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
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
        root.addView(glView)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(220)
            )
        }
        statusView = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0xCC111111.toInt())
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setPadding(18, 12, 18, 12)
            setTextIsSelectable(true)
        }
        scroll.addView(statusView)
        root.addView(scroll)

        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(8, 6, 8, 8)
            setBackgroundColor(0xFF111111.toInt())
        }
        buttons.addView(probeButton("保存报告") { saveReport(force = true) })
        buttons.addView(probeButton("重新检测") { restartProbe() })
        buttons.addView(probeButton("AR录5s") { startArRecordingTest() })
        buttons.addView(probeButton("并发相机") { testConcurrentCameraOpen() })
        buttons.addView(probeButton("关闭") { finish() })
        root.addView(buttons)
        setContentView(root)
        updateStaticStatus("正在检测 ARCore 能力…")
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
        finishDumpRecorder()
        imuSensor.stop()
        saveReport(force = true)
        super.onPause()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        renderer.setDisplayRotation(displayRotation())
    }

    override fun onDestroy() {
        detectScope.cancel()
        runCatching { subjectDetector.close() }
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun displayRotation(): Int = windowManager.defaultDisplay.rotation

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
            }
            return
        }
        if (availability.isUnsupported) {
            updateStaticStatus("此设备不支持 ARCore：$availability")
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
            return
        } catch (e: UnavailableDeviceNotCompatibleException) {
            updateStaticStatus(
                "设备不兼容 ARCore：${e.message ?: e.javaClass.simpleName}\n" +
                    "已安装 ARCore versionCode=${packageVersionCode("com.google.ar.core")}，要求 >= ${requiredArCoreMinVersionCode()}"
            )
            return
        } catch (e: Throwable) {
            updateStaticStatus(
                "requestInstall 失败：${e.javaClass.simpleName}: ${e.message}\n" +
                    "已安装 ARCore versionCode=${packageVersionCode("com.google.ar.core")}，要求 >= ${requiredArCoreMinVersionCode()}"
            )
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
            return
        } catch (e: UnavailableApkTooOldException) {
            updateStaticStatus(
                "ARCore APK 版本过旧：${e.message}\n" +
                    "已安装 versionCode=${packageVersionCode("com.google.ar.core")}，要求 >= ${requiredArCoreMinVersionCode()}"
            )
            return
        } catch (e: UnavailableSdkTooOldException) {
            updateStaticStatus("ARCore SDK 需要更新：${e.message}")
            return
        } catch (e: UnavailableDeviceNotCompatibleException) {
            updateStaticStatus("设备不兼容 ARCore Session：${e.message}")
            return
        } catch (e: Throwable) {
            updateStaticStatus("配置/启动 ARCore Session 失败：${e.javaClass.simpleName}: ${e.message}")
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
            updateStaticStatus("ARCore Session 已启动，等待画面数据…")
        } catch (e: Throwable) {
            runCatching { arController.close() }
            session = null
            updateStaticStatus("启动 ARCore 观测管线失败：${e.javaClass.simpleName}: ${e.message}")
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
        private const val TAG = "SceneCueArProbe"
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
    val cameraConfigInfo: String
)

private class ArProbeRenderer(
    private val onUpdate: (ArProbeFrame) -> Unit,
    private val onObservation: (SpatialObservationFrame) -> Unit,
    private val imuProvider: () -> ImuAttitude?,
    private val subjectsProvider: () -> List<ObservedSubject2D>,
    private val onError: (String) -> Unit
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
            if (now - lastStatsAtMs >= 500L) {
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
        val sessionState = SpatialSessionState.RUNNING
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
            cameraConfigInfo = cameraConfigInfo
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
