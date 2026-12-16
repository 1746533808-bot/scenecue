package com.scenecue.ui.live

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.scenecue.AppContainer
import com.scenecue.data.live.LiveSettings
import com.scenecue.domain.engine.DirectorState
import com.scenecue.domain.live.LiveAnalysisCoordinator
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.LiveStatus
import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.model.DirectorPhase
import com.scenecue.domain.model.Project
import com.scenecue.domain.perception.LocalFrameMetrics
import com.scenecue.platform.media.JpegFrameMetricsExtractor
import com.scenecue.platform.media.VideoFileFrameSource
import com.scenecue.platform.media.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LiveViewModel(
    appContext: Context,
    private val container: AppContainer
) : ViewModel() {

    private val context = appContext.applicationContext
    private val engine = container.directorEngine
    private val settingsStore = container.liveSettingsStore
    private val store = container.projectStore
    private val planService = container.projectPlanService

    private val initialSettings = settingsStore.load()
    private val _ui = MutableStateFlow(
        LiveUiState(
            settings = initialSettings,
            activeProviderIsMock = initialSettings.isMockEffective,
            activeProviderLabel = providerLabel(initialSettings)
        )
    )
    val uiState: StateFlow<LiveUiState> = _ui.asStateFlow()

    private var coordinator: LiveAnalysisCoordinator? = null
    private var coordinatorScope: CoroutineScope? = null
    private var frameJob: Job? = null
    private val frameCache = LinkedHashMap<Long, LiveFrame>()
    private val metricsExtractor = JpegFrameMetricsExtractor()

    init {
        viewModelScope.launch {
            engine.state.collect { director ->
                _ui.update { current ->
                    current.copy(
                        director = director,
                        currentShot = current.shots.firstOrNull { it.shot.id == director.shotId },
                        analysisFrame = resolveAnalysisFrame(director, current.analysisFrame)
                    )
                }
            }
        }
    }

    fun onTaskTextChange(text: String) {
        _ui.update { it.copy(taskText = text) }
    }

    fun generatePlan() {
        if (_ui.value.generatingPlan) return
        val text = _ui.value.taskText.trim().ifBlank { "拍一段 30 秒校园演出短片" }
        closeSession()
        frameCache.clear()
        metricsExtractor.reset()
        viewModelScope.launch {
            _ui.update {
                it.copy(
                    generatingPlan = true,
                    liveRunning = false,
                    previewFrame = null,
                    localMetrics = null,
                    errorMessage = null,
                    statusMessage = "正在生成模板计划…"
                )
            }
            try {
                val project = planService.createPlan(
                    CreativeIntent(text = text, targetDurationSec = 30)
                )
                withContext(Dispatchers.IO) { store.saveSnapshot(project) }
                engine.bindPlan(project)
                engine.startLive()
                val items = project.toShotItems()
                _ui.update { current ->
                    current.copy(
                        generatingPlan = false,
                        project = project,
                        shots = items,
                        previewFrame = null,
                        analysisFrame = null,
                        localMetrics = null,
                        liveRunning = false,
                        statusMessage = "已生成模板计划（1 Scene · 3 必需 + 1 可选 Shot），并进入 2D Live 指导",
                        errorMessage = null
                    )
                }
                startAnalysis()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(
                        generatingPlan = false,
                        statusMessage = null,
                        errorMessage = "生成计划失败：${e.message ?: e::class.java.simpleName}"
                    )
                }
            }
        }
    }

    fun beginVoiceDialogue() {
        engine.enterDialogueMode()
    }

    fun endVoiceDialogue() {
        engine.exitDialogueMode()
    }

    fun setDirectorModeEnabled(enabled: Boolean) {
        engine.setDirectorModeEnabled(enabled)
    }

    fun startAnalysis() {
        val current = _ui.value
        val project = current.project
        if (project == null) {
            _ui.update { it.copy(errorMessage = "请先生成计划") }
            return
        }
        if (current.liveRunning) return
        closeSession()
        metricsExtractor.reset()

        val settings = settingsStore.load()
        val isMock = settings.isMockEffective
        val engineState = engine.state.value
        if (engineState.liveStatus == LiveStatus.STOPPED ||
            (engineState.phase != DirectorPhase.POSITIONING &&
                engineState.phase != DirectorPhase.READY_TO_CAPTURE)
        ) {
            engine.bindPlan(project)
            engine.startLive()
        }

        val provider = container.createLiveProvider(settings)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val newCoordinator = container.createLiveCoordinator(provider, engine, scope)
        coordinator = newCoordinator
        coordinatorScope = scope

        _ui.update {
            it.copy(
                settings = settings,
                liveRunning = true,
                previewFrame = null,
                localMetrics = null,
                activeProviderIsMock = isMock,
                activeProviderLabel = providerLabel(settings),
                errorMessage = null,
                statusMessage = if (isMock) {
                    "视频模拟已开始：离线模拟 Provider（非真实模型）"
                } else {
                    "视频模拟已开始：真实 API（${settings.model}）"
                }
            )
        }

        val source = VideoFileFrameSource(
            context = context,
            source = VideoSource.Asset(DEMO_ASSET_PATH),
            intervalMs = FRAME_INTERVAL_MS
        )
        frameJob = viewModelScope.launch {
            try {
                source.frames().collect { frame ->
                    val metrics = withContext(Dispatchers.Default) {
                        metricsExtractor.extract(frame.jpeg)
                    }
                    rememberFrame(frame)
                    _ui.update { it.copy(previewFrame = frame, localMetrics = metrics) }
                    val liveContext = buildLiveContext(project, engine.state.value, frame, metrics)
                    if (liveContext != null) {
                        newCoordinator.submit(frame, liveContext)
                    }
                }
                _ui.update {
                    it.copy(
                        liveRunning = false,
                        statusMessage = "视频模拟播放结束（可点击开始重新播放）"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(
                        liveRunning = false,
                        errorMessage = "视频模拟失败：${e.message ?: e::class.java.simpleName}"
                    )
                }
            }
        }
    }

    fun stopAnalysis() {
        closeSession()
        engine.stopLive()
        _ui.update {
            it.copy(
                liveRunning = false,
                statusMessage = "已停止（保留最后一次有效分析）"
            )
        }
    }

    /** Called when leaving the Live screen so video simulation and in-flight requests stop. */
    fun leaveLive() {
        val hadActiveSession = _ui.value.liveRunning || coordinator != null || frameJob != null
        closeSession()
        engine.stopLive()
        _ui.update {
            it.copy(
                liveRunning = false,
                showSettings = false,
                statusMessage = if (hadActiveSession) {
                    "已停止模拟（离开 Live 页面）"
                } else {
                    it.statusMessage
                }
            )
        }
    }

    fun switchShot(shotId: String) {
        val before = engine.state.value
        if (before.shotId == shotId) return
        engine.switchLiveShot(shotId)
        if (engine.state.value.shotId == shotId) {
            coordinator?.onContextChanged()
        }
    }

    fun openSettings() {
        _ui.update { it.copy(showSettings = true, settings = settingsStore.load()) }
    }

    fun closeSettings() {
        _ui.update { it.copy(showSettings = false) }
    }

    fun saveSettings(baseUrl: String, model: String, apiKeyInput: String, useMock: Boolean) {
        val existing = settingsStore.load()
        val merged = LiveSettings(
            baseUrl = baseUrl.trim().ifBlank { LiveSettings.DEFAULT_BASE_URL },
            model = model.trim().ifBlank { LiveSettings.DEFAULT_MODEL },
            apiKey = apiKeyInput.trim().ifBlank { existing.apiKey },
            useMock = useMock
        )
        settingsStore.save(merged)
        applySettingsToUi(merged)
    }

    fun clearApiKey() {
        val existing = settingsStore.load()
        val cleared = existing.copy(apiKey = "", useMock = true)
        settingsStore.save(cleared)
        applySettingsToUi(cleared)
    }

    private fun applySettingsToUi(updated: LiveSettings) {
        _ui.update { current ->
            if (current.liveRunning) {
                current.copy(
                    settings = updated,
                    showSettings = false,
                    statusMessage = "设置已保存，将在下一次开始时生效"
                )
            } else {
                current.copy(
                    settings = updated,
                    showSettings = false,
                    activeProviderIsMock = updated.isMockEffective,
                    activeProviderLabel = providerLabel(updated)
                )
            }
        }
    }

    private fun closeSession() {
        frameJob?.cancel()
        frameJob = null
        coordinator?.close()
        coordinator = null
        coordinatorScope?.cancel()
        coordinatorScope = null
    }

    private fun buildLiveContext(
        project: Project,
        state: DirectorState,
        frame: LiveFrame,
        metrics: LocalFrameMetrics?
    ): LiveShotContext? {
        val sceneId = state.sceneId ?: return null
        val shotId = state.shotId ?: return null
        val scene = project.scenes.firstOrNull { it.id == sceneId } ?: return null
        val shot = scene.shots.firstOrNull { it.id == shotId } ?: return null
        val subjectNames = shot.targetSubjectIds.mapNotNull { id ->
            project.subjects.firstOrNull { it.id == id }?.name
        }
        return LiveShotContext(
            projectId = state.projectId ?: project.id,
            planVersion = state.planVersion ?: project.planVersion,
            sceneId = scene.id,
            shotId = shot.id,
            shotTitle = shot.title,
            shotType = shot.shotType.name,
            angle = shot.angle.name,
            targetSubjectIds = shot.targetSubjectIds,
            requirements = shot.requirements,
            frameId = frame.frameId,
            frameTimestampMs = frame.timestampMs,
            projectTitle = project.title,
            projectBrief = project.brief,
            projectGoal = project.goal,
            projectStyle = project.style,
            targetDurationSec = project.targetDurationSec,
            sceneTitle = scene.title,
            sceneDescription = scene.description,
            shotPurpose = shot.purpose,
            actionDescription = shot.actionDescription,
            targetSubjectNames = subjectNames,
            framing = shot.framing,
            durationRange = shot.durationRange,
            acceptanceNotes = shot.acceptanceNotes,
            localMetricsSummary = metrics?.toSummary()
        )
    }

    private fun rememberFrame(frame: LiveFrame) {
        frameCache[frame.frameId] = frame
        while (frameCache.size > FRAME_CACHE_LIMIT) {
            val oldest = frameCache.keys.firstOrNull() ?: break
            frameCache.remove(oldest)
        }
    }

    private fun resolveAnalysisFrame(
        director: DirectorState,
        fallback: LiveFrame?
    ): LiveFrame? {
        if (director.liveAnalysis == null) return null
        val frameId = director.liveResultContext?.frameId ?: return fallback
        frameCache[frameId]?.let { return it }
        return fallback?.takeIf { it.frameId == frameId }
    }

    override fun onCleared() {
        closeSession()
        engine.stopLive()
        super.onCleared()
    }

    private fun providerLabel(settings: LiveSettings): String =
        if (settings.isMockEffective) "离线模拟（Mock）" else "真实 API · ${settings.model}"

    class Factory(
        private val appContext: Context,
        private val container: AppContainer
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(LiveViewModel::class.java)) {
                return LiveViewModel(appContext, container) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }

    companion object {
        const val DEMO_ASSET_PATH = "live_demo/demo_stage.mp4"
        const val FRAME_INTERVAL_MS = 1_000L
        private const val FRAME_CACHE_LIMIT = 30
    }
}
