package com.scenecue.asr

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.scenecue.domain.voice.SpeechInputResult
import com.scenecue.platform.voice.RemoteWhisperSpeechInput
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Standalone ASR validation: record WAV on phone -> local faster-whisper service -> text echo.
 * Uses adb reverse tcp:8010 tcp:8010 in the PC-driven test setup.
 */
class AsrProbeActivity : ComponentActivity() {

    private lateinit var statusView: TextView
    private lateinit var partialView: TextView
    private lateinit var finalView: TextView
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var continuousCheck: CheckBox

    private val speech by lazy { RemoteWhisperSpeechInput(this) }
    private var recordingJob: Job? = null
    private var serverReady = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startListening()
        } else {
            statusView.text = "麦克风权限被拒绝，请授予权限后重试"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "SceneCue ASR 技术验证"
        buildUi()
        checkServer()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            setPadding(dp(18), dp(28), dp(18), dp(18))
        }
        val titleView = TextView(this).apply {
            text = "本地 Whisper 中文语音识别（faster-whisper small）"
            setTextColor(Color.WHITE)
            textSize = 19f
        }
        statusView = TextView(this).apply {
            text = "正在检查本地 ASR 服务…"
            setTextColor(0xFFFFCA28.toInt())
            textSize = 14f
            setPadding(0, dp(10), 0, dp(10))
        }
        val partialLabel = TextView(this).apply {
            text = "录音状态"
            setTextColor(0xFF90CAF9.toInt())
            textSize = 12f
        }
        partialView = TextView(this).apply {
            text = "—"
            setTextColor(Color.WHITE)
            textSize = 18f
            setPadding(0, dp(4), 0, dp(16))
        }
        val finalLabel = TextView(this).apply {
            text = "识别完成（文字回显）"
            setTextColor(0xFF81C784.toInt())
            textSize = 12f
        }
        finalView = TextView(this).apply {
            text = "等待说话…"
            setTextColor(Color.WHITE)
            textSize = 20f
            setPadding(0, dp(4), 0, dp(16))
        }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            addView(
                LinearLayout(this@AsrProbeActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(partialLabel)
                    addView(partialView)
                    addView(finalLabel)
                    addView(finalView)
                }
            )
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        startButton = Button(this).apply {
            text = "开始说话"
            setOnClickListener { requestOrStart() }
        }
        stopButton = Button(this).apply {
            text = "停止"
            isEnabled = false
            setOnClickListener { stopListening() }
        }
        val clearButton = Button(this).apply {
            text = "清空"
            setOnClickListener {
                partialView.text = "—"
                finalView.text = "等待说话…"
            }
        }
        val rowParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        buttons.addView(startButton, rowParams)
        buttons.addView(stopButton, rowParams)
        buttons.addView(clearButton, rowParams)
        continuousCheck = CheckBox(this).apply {
            text = "连续识别（实时交流）"
            setTextColor(Color.WHITE)
            isChecked = true
        }
        root.addView(titleView)
        root.addView(statusView)
        root.addView(scroll)
        root.addView(buttons)
        root.addView(continuousCheck)
        setContentView(root)
    }

    private fun checkServer() {
        startButton.isEnabled = false
        statusView.text = "正在连接本地 faster-whisper 服务…"
        lifecycleScope.launch {
            val (ok, detail) = withContext(Dispatchers.IO) { speech.healthCheck() }
            serverReady = ok
            startButton.isEnabled = true
            statusView.text = if (ok) {
                "服务就绪：$detail（${RemoteWhisperSpeechInput.DEFAULT_ENDPOINT}）"
            } else {
                "本地 ASR 服务不可达：$detail（请确认电脑服务与 adb reverse）"
            }
        }
    }

    private fun requestOrStart() {
        if (!serverReady) {
            checkServer()
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            startListening()
        }
    }

    private fun startListening() {
        if (recordingJob?.isActive == true) return
        recordingJob = lifecycleScope.launch {
            startButton.isEnabled = false
            stopButton.isEnabled = true
            statusView.text = "正在录音（说完停顿约 0.7 秒自动识别）…"
            partialView.text = "正在听你说…"
            var shouldRestart = false
            try {
                when (val result = speech.listen { }) {
                    is SpeechInputResult.Success -> {
                        partialView.text = "—"
                        finalView.text = result.text
                        statusView.text = "识别完成（本地 faster-whisper）"
                        shouldRestart = continuousCheck.isChecked
                    }
                    is SpeechInputResult.Failure -> {
                        partialView.text = "—"
                        statusView.text = "识别失败（${result.code}）：${result.message}"
                    }
                    SpeechInputResult.Unavailable -> {
                        statusView.text = "本地 ASR 服务不可用"
                    }
                }
            } catch (e: CancellationException) {
                statusView.text = "已停止录音"
                throw e
            } catch (e: Throwable) {
                statusView.text = "识别异常：${e.message ?: e.javaClass.simpleName}"
            } finally {
                if (recordingJob === coroutineContext[Job]) {
                    startButton.isEnabled = true
                    stopButton.isEnabled = false
                }
            }
            if (shouldRestart) {
                delay(300)
                startListening()
            }
        }
    }

    private fun stopListening() {
        recordingJob?.cancel()
        recordingJob = null
        startButton.isEnabled = true
        stopButton.isEnabled = false
        partialView.text = "—"
        statusView.text = "已停止"
    }

    override fun onPause() {
        stopListening()
        super.onPause()
    }

    override fun onDestroy() {
        recordingJob?.cancel()
        super.onDestroy()
    }

    private fun dp(value: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value.toFloat(),
        resources.displayMetrics
    ).toInt()
}
