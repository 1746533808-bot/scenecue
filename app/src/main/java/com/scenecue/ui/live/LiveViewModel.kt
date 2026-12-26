package com.scenecue.ui.live

import android.content.Context
import android.view.Surface
import androidx.camera.view.PreviewView
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.scenecue.AppContainer
import com.scenecue.data.live.LiveSettings
import com.scenecue.domain.asset.CoverageCalculator
import com.scenecue.domain.engine.DirectorEvent
import com.scenecue.domain.dialogue.DialogueErrorCode
import com.scenecue.domain.dialogue.DialogueIntent
import com.scenecue.domain.dialogue.DialogueIntentRouter
import com.scenecue.domain.dialogue.DialogueOutcome
import com.scenecue.domain.dialogue.DialogueRequest
import com.scenecue.domain.dialogue.DialogueRole
import com.scenecue.domain.dialogue.DialogueTurn
import com.scenecue.domain.engine.DirectingMode
import com.scenecue.domain.engine.DirectorState
import com.scenecue.domain.interaction.InputChannel
import com.scenecue.domain.interaction.InputInteractionEvent
import com.scenecue.domain.interaction.InputInteractionReducer
import com.scenecue.domain.interaction.InputInteractionState
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.DirectorAction
import com.scenecue.domain.live.DirectorAdvicePolicy
import com.scenecue.domain.live.DirectorStepPolicy
import com.scenecue.domain.live.GoalMatchStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveAnalysisCoordinator
import com.scenecue.domain.live.LiveAnalysisGate
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.LiveStatus
import com.scenecue.domain.continuity.ContinuityGuard
import com.scenecue.domain.continuity.ShotVisualFingerprint
import com.scenecue.domain.director.MicroCueArbitrator
import com.scenecue.domain.edit.RoughCutPlanner
import com.scenecue.domain.edit.StoryGapSuggestion
import com.scenecue.domain.model.Scene
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.rhythm.BeatSyncDirector
import com.scenecue.domain.rhythm.BeatSyncState
import com.scenecue.domain.rhythm.RhythmPreset
import com.scenecue.domain.model.CameraMode
import com.scenecue.domain.model.CaptureMeta
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.model.DirectorPhase
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.RuntimeMode
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.domain.model.toSummary
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.ShotOverride
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus
import com.scenecue.domain.composition.CompositionEvaluator
import com.scenecue.domain.perception.LocalFrameMetrics
import com.scenecue.domain.plan.PlanEditor
import com.scenecue.domain.plan.PlanSource
import com.scenecue.platform.perception.MlKitSubjectDetector
import com.scenecue.platform.sensor.ImuSensorController
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.SpatialGuidanceState
import com.scenecue.spatial.contract.SpatialTier
import com.scenecue.domain.voice.SpeechInputResult
import com.scenecue.platform.ar.ArCoreCapabilityProbe
import com.scenecue.platform.camera.CameraCaptureMode
import com.scenecue.platform.media.JpegFrameMetricsExtractor
import com.scenecue.platform.media.VideoFileFrameSource
import com.scenecue.platform.media.VideoSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

class LiveViewModel(
    appContext: Context,
    private val container: AppContainer
) : ViewModel() {

    private val context = appContext.applicationContext
    private val engine = container.directorEngine
    private val settingsStore = container.liveSettingsStore
    private val store = container.projectStore
    private val planService = container.projectPlanService
    private val subjectDetector = MlKitSubjectDetector()
    private val imuSensor = ImuSensorController(context)
    private val detectionInFlight = AtomicBoolean(false)
    private var selectedSubjectId: String? = null
    private val analysisGate = LiveAnalysisGate()
    @Volatile
    private var lastAcceptedFingerprint: ShotVisualFingerprint? = null
    private val beatSyncDirector = BeatSyncDirector()
    private var beatJob: Job? = null
    private var beatStartedAtMs: Long = 0L
    private val directorStepPolicy = DirectorStepPolicy()
    private var trackedDirectorShotId: String? = null
    private var lastLoggedAdviceSignature: String? = null
    private var lastLoggedSpatialSignature: String? = null
    private var suppressedAnalysis: LiveAnalysis? = null
    private var spatialPositionConfirmed: Boolean = false
    private var userPreferredOrientation: String? = null
    private var currentDisplayRotation: Int = Surface.ROTATION_0
    private val horizonReminderTracker = DirectorAdvicePolicy.HorizonReminderTracker()
    private var voiceListenStartedAtMs: Long = 0L
    private var dialogueStartedAtMs: Long = 0L

    private val initialSettings = settingsStore.load()
    private val _ui = MutableStateFlow(
        LiveUiState(
            settings = initialSettings,
            activeProviderIsMock = initialSettings.isMockEffective,
            activeProviderLabel = providerLabel(initialSettings),
            dialogueProviderIsMock = initialSettings.isMockEffective,
            speechInputAvailable = container.speechInput.isAvailable
        )
    )
    val uiState: StateFlow<LiveUiState> = _ui.asStateFlow()

    private var coordinator: LiveAnalysisCoordinator? = null
    private var coordinatorScope: CoroutineScope? = null
    private var frameJob: Job? = null
    private val frameCache = LinkedHashMap<Long, LiveFrame>()
    private val metricsExtractor = JpegFrameMetricsExtractor()
    private val dialogueHistory = mutableListOf<DialogueTurn>()
    private var dialogueJob: Job? = null
    private var voiceJob: Job? = null
    private var voiceTimeoutJob: Job? = null
    private var playbackToken = 0L
    private var voiceAutoStartedByDirector = false
    private var lastSpokenAdvice: String? = null
    private var lastSpokenAtMs = 0L
    private var usingCameraFrames = false
    private var overrides: List<ShotOverride> = emptyList()
    private var captureStartMonoNs = 0L
    private var captureStartWallMs = 0L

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
                maybeProactiveAdvice(director)
            }
        }
        container.sessionLogger.log(
            "session_start",
            mapOf(
                "device" to android.os.Build.MODEL,
                "manufacturer" to android.os.Build.MANUFACTURER,
                "sdk" to android.os.Build.VERSION.SDK_INT
            )
        )
        runCatching { container.warmUpSpeechInput() }
        runCatching { imuSensor.start() }
        resetSpatialSession()
        viewModelScope.launch {
            container.spatialEngine.guidanceState.collect { guidance ->
                _ui.update { it.copy(spatialGuidance = guidance) }
                val active = guidance.activeCandidate
                val navigation = guidance.navigation
                val signature = listOf(
                    guidance.mapVersion,
                    guidance.phase.name,
                    active?.candidateId,
                    navigation?.primaryActionText,
                    guidance.degradeReason
                ).joinToString("|")
                if (signature != lastLoggedSpatialSignature) {
                    lastLoggedSpatialSignature = signature
                    container.sessionLogger.log(
                        "spatial_guidance",
                        mapOf(
                            "mapVersion" to guidance.mapVersion,
                            "phase" to guidance.phase.name,
                            "tracking" to guidance.tracking.name,
                            "candidateId" to active?.candidateId,
                            "candidateScore" to active?.score,
                            "visibility" to active?.visibility,
                            "framingScore" to active?.framingScore,
                            "movementCost" to active?.movementCost,
                            "unknownRatio" to active?.unknownRatio,
                            "action" to navigation?.primaryActionText,
                            "forwardMeters" to navigation?.forwardMeters,
                            "rightMeters" to navigation?.rightMeters,
                            "upMeters" to navigation?.upMeters,
                            "yawDeltaDeg" to navigation?.yawDeltaDeg,
                            "waypointCount" to navigation?.waypointsWorld?.size,
                            "waypoints" to navigation?.waypointsWorld?.map {
                                listOf(it.tx, it.ty, it.tz)
                            },
                            "degradeReason" to guidance.degradeReason
                        )
                    )
                }
                if (!spatialPositionConfirmed &&
                    (guidance.phase == GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE ||
                        guidance.phase == GuidancePhase.NO_VALID_CANDIDATE)
                ) {
                    spatialPositionConfirmed = true
                    _ui.update { it.copy(spatialPositionPending = false) }
                    container.sessionLogger.log(
                        if (guidance.phase == GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE) {
                            "spatial_position_arrived"
                        } else {
                            "spatial_fallback_2d"
                        },
                        mapOf(
                            "mapVersion" to guidance.mapVersion,
                            "phase" to guidance.phase.name,
                            "reason" to guidance.degradeReason
                        )
                    )
                    maybeProactiveAdvice(engine.state.value)
                }
                applySpatialGuidanceToDirector(guidance)
            }
        }
        viewModelScope.launch {
            container.spatialEngine.previewPackets.collect { packet ->
                _ui.update { it.copy(virtualPreviewPacket = packet) }
            }
        }
        viewModelScope.launch {
            container.cameraController.controlState.collect { controls ->
                _ui.update { it.copy(cameraControls = controls) }
            }
        }
        viewModelScope.launch {
            restoreLatestProjectIfAny()
            refreshProjectsInternal()
        }
    }

    private fun resetSpatialSession() {
        runCatching {
            val availability = ArCoreCapabilityProbe(context).probeAvailability()
            val capabilities = availability.copy(
                tier = SpatialTier.UNSUPPORTED,
                depthSupported = false,
                concurrentVideoSupported = false,
                reason = "主拍摄为 CameraX 2D 模式，AR 空间观测尚未接入；保持 2D 导演闭环"
            )
            container.spatialEngine.resetSession(capabilities)
        }.onFailure { error ->
            _ui.update {
                it.copy(
                    spatialGuidance = it.spatialGuidance.copy(
                        degradeReason = "spatial reset failed: ${error.message ?: error::class.java.simpleName}"
                    )
                )
            }
        }
    }

    private fun applySpatialGuidanceToDirector(guidance: SpatialGuidanceState) {
        val director = engine.state.value
        if (director.phase != DirectorPhase.POSITIONING &&
            director.phase != DirectorPhase.READY_TO_CAPTURE
        ) {
            return
        }
        when (guidance.phase) {
            GuidancePhase.NAVIGATING, GuidancePhase.SEARCHING_CANDIDATE -> {
                if (guidance.tracking == TrackingStatus.TRACKING &&
                    director.runtimeMode != RuntimeMode.AR_3D
                ) {
                    engine.enterAr3D()
                }
            }
            GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE -> {
                if (director.runtimeMode == RuntimeMode.AR_3D) {
                    if (director.phase == DirectorPhase.POSITIONING) {
                        engine.onEvent(
                            DirectorEvent.TargetReached(
                                guidance.activeCandidate?.candidateId ?: "spatial-candidate"
                            )
                        )
                    }
                    if (engine.state.value.phase == DirectorPhase.READY_TO_CAPTURE) {
                        engine.enter2DFineTune("arrived_for_2d_fine_tune")
                    }
                }
            }
            GuidancePhase.DEGRADED_TRACKING_LOST -> {
                if (director.runtimeMode == RuntimeMode.AR_3D) {
                    engine.onEvent(DirectorEvent.TrackingLost)
                }
            }
            GuidancePhase.NO_VALID_CANDIDATE -> {
                if (director.runtimeMode == RuntimeMode.AR_3D) {
                    engine.enter2DFineTune("no_valid_candidate")
                }
            }
            else -> Unit
        }
    }

    fun refreshProjects() {
        viewModelScope.launch { refreshProjectsInternal() }
    }

    private suspend fun refreshProjectsInternal() {
        val list = runCatching {
            withContext(Dispatchers.IO) { store.listProjects() }
        }.getOrDefault(emptyList()).map { it.toSummary() }
        _ui.update { it.copy(projects = list) }
    }

    fun onSingleShotModeChange(enabled: Boolean) {
        _ui.update { it.copy(singleShotMode = enabled) }
    }

    fun addReferenceImage(uri: String) {
        if (uri.isBlank()) return
        _ui.update {
            if (uri in it.referenceImages) it
            else it.copy(referenceImages = it.referenceImages + uri)
        }
    }

    fun removeReferenceImage(uri: String) {
        _ui.update { it.copy(referenceImages = it.referenceImages - uri) }
    }

    fun updateShotInPlan(
        shotId: String,
        title: String,
        purpose: String?,
        requirements: List<String>,
        required: Boolean
    ) {
        applyProjectEdit { project ->
            PlanEditor.updateShot(project, shotId, title, purpose, requirements, required)
        }
    }

    fun addShotToPlan() {
        val current = _ui.value
        val project = current.project ?: return
        val sceneId = engine.state.value.sceneId ?: project.scenes.firstOrNull()?.id
        val afterShotId = engine.state.value.shotId
        applyProjectEdit { PlanEditor.addShot(it, sceneId, afterShotId) }
    }

    fun deleteShotFromPlan(shotId: String) {
        applyProjectEdit { PlanEditor.deleteShot(it, shotId) }
    }

    fun moveShotInPlan(shotId: String, delta: Int) {
        applyProjectEdit { PlanEditor.moveShot(it, shotId, delta) }
    }

    private fun applyProjectEdit(transform: (Project) -> Project) {
        val current = _ui.value.project ?: return
        val updated = transform(current)
        if (updated == current) return
        viewModelScope.launch {
            applyEditedProject(updated, "已更新计划（planVersion=${updated.planVersion}）")
        }
    }

    private suspend fun applyEditedProject(updated: Project, message: String) {
        try {
            if (_ui.value.captureRecording) {
                container.cameraController.stopRecording()
            }
            closeSession()
            withContext(Dispatchers.IO) { store.saveSnapshot(updated) }
            val takes = _ui.value.takes
            val coverage = computeCoverage(updated, takes)
            engine.bindPlan(updated)
            engine.bindCoverage(coverage)
            engine.startLive()
            val items = updated.toShotItems()
            val missing = coverage.missingRequiredShotIds.firstOrNull()
            if (missing != null && engine.state.value.shotId != missing) {
                engine.switchLiveShot(missing)
            }
            val currentShot = items.firstOrNull { it.shot.id == engine.state.value.shotId }
                ?: items.firstOrNull()
            val timeline = RoughCutPlanner.buildTimeline(updated, takes)
            val gaps = RoughCutPlanner.analyzeStoryGaps(updated, timeline)
            analysisGate.reset()
            lastAcceptedFingerprint = null
            _ui.update {
                it.copy(
                    project = updated,
                    shots = items,
                    currentShot = currentShot,
                    takes = takes,
                    coverage = coverage,
                    roughCutTimeline = timeline,
                    storyGaps = gaps,
                    roughCutMessage = null,
                    continuityReport = null,
                    microCue = null,
                    taskText = updated.brief,
                    planSourceLabel = "已编辑计划",
                    reviewTake = null,
                    reviewVideoPath = null,
                    captureRecording = false,
                    recordingStartedAtMs = null,
                    captureError = null,
                    previewFrame = null,
                    localMetrics = null,
                    liveRunning = false,
                    errorMessage = null,
                    statusMessage = message
                )
            }
            startAnalysis()
            refreshProjectsInternal()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _ui.update {
                it.copy(errorMessage = "更新计划失败：${e.message ?: e::class.java.simpleName}")
            }
        }
    }

    fun openProject(projectId: String) {
        if (_ui.value.project?.id == projectId) return
        viewModelScope.launch {
            try {
                if (_ui.value.captureRecording) {
                    container.cameraController.stopRecording()
                }
                if (_ui.value.interaction.state != InputInteractionState.COLLAPSED) {
                    collapseInput()
                }
                playbackToken += 1
                stopVoiceJob()
                cancelDialogueWork()
                container.voiceOutput.stop()
                closeSession()
                frameCache.clear()
                dialogueHistory.clear()
                metricsExtractor.reset()
                selectedSubjectId = null
                val project = withContext(Dispatchers.IO) { store.load(projectId) }
                    ?: run {
                        _ui.update { it.copy(errorMessage = "项目不存在：$projectId") }
                        return@launch
                    }
                val takes = withContext(Dispatchers.IO) { store.loadTakes(projectId) }
                overrides = withContext(Dispatchers.IO) { store.loadShotOverrides(projectId) }
                val touched = PlanEditor.touch(project)
                withContext(Dispatchers.IO) { store.saveSnapshot(touched) }
                val coverage = computeCoverage(touched, takes)
                engine.reset()
                engine.bindPlan(touched)
                engine.bindCoverage(coverage)
                engine.startLive()
                val items = touched.toShotItems()
                val missing = coverage.missingRequiredShotIds.firstOrNull()
                if (missing != null && engine.state.value.shotId != missing) {
                    engine.switchLiveShot(missing)
                }
                val currentShot = items.firstOrNull { it.shot.id == engine.state.value.shotId }
                    ?: items.firstOrNull()
                val timeline = RoughCutPlanner.buildTimeline(touched, takes)
                val gaps = RoughCutPlanner.analyzeStoryGaps(touched, timeline)
                beatJob?.cancel()
                beatJob = null
                beatSyncDirector.reset()
                spatialPositionConfirmed = false
                suppressedAnalysis = null
                directorStepPolicy.reset()
                analysisGate.reset()
                lastAcceptedFingerprint = null
                _ui.update {
                    it.copy(
                        project = touched,
                        shots = items,
                        currentShot = currentShot,
                        taskText = touched.brief,
                        takes = takes,
                        coverage = coverage,
                        roughCutTimeline = timeline,
                        storyGaps = gaps,
                        roughCutMessage = null,
                        roughCutBusy = false,
                        continuityReport = null,
                        microCue = null,
                        beatSync = BeatSyncState(),
                        planSourceLabel = "已切换项目",
                        liveRunning = false,
                        previewFrame = null,
                        localMetrics = null,
                        reviewTake = null,
                        reviewVideoPath = null,
                        captureRecording = false,
                        recordingStartedAtMs = null,
                        captureError = null,
                        exportMessage = null,
                        subjects2D = emptyList(),
                        composition = null,
                        selectedSubjectId = null,
                        errorMessage = null,
                        statusMessage = "已切换到「${touched.title}」"
                    )
                }
                startAnalysis()
                refreshProjectsInternal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(errorMessage = "切换项目失败：${e.message ?: e::class.java.simpleName}")
                }
            }
        }
    }

    fun renameProject(projectId: String, newTitle: String) {
        val title = newTitle.trim()
        if (title.isEmpty()) return
        viewModelScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { store.load(projectId) } ?: return@launch
                val renamed = PlanEditor.renameProject(loaded, title)
                if (renamed == loaded) return@launch
                withContext(Dispatchers.IO) { store.saveSnapshot(renamed) }
                if (_ui.value.project?.id == projectId) {
                    _ui.update {
                        it.copy(
                            project = renamed,
                            statusMessage = "已重命名为「${renamed.title}」"
                        )
                    }
                }
                refreshProjectsInternal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(errorMessage = "重命名失败：${e.message ?: e::class.java.simpleName}")
                }
            }
        }
    }

    fun deleteProject(projectId: String) {
        viewModelScope.launch {
            if (_ui.value.project?.id == projectId) {
                clearProject()
                delay(200L)
                refreshProjectsInternal()
                return@launch
            }
            runCatching {
                withContext(Dispatchers.IO) { store.deleteProject(projectId) }
            }.onFailure { error ->
                _ui.update {
                    it.copy(errorMessage = "删除项目失败：${error.message ?: error::class.java.simpleName}")
                }
            }
            refreshProjectsInternal()
        }
    }

    fun selectSubjectAt(normalizedX: Float, normalizedY: Float): Boolean {
        val current = _ui.value
        val hit = current.subjects2D.firstOrNull { subject ->
            normalizedX in subject.box.left..subject.box.right &&
                normalizedY in subject.box.top..subject.box.bottom
        } ?: return false
        selectedSubjectId = hit.subjectId
        val updated = applySelection(current.subjects2D, selectedSubjectId)
        val composition = CompositionEvaluator.evaluate(updated, imuSensor.latest ?: current.imuAttitude)
        _ui.update {
            it.copy(
                subjects2D = updated,
                selectedSubjectId = selectedSubjectId,
                composition = composition,
                imuAttitude = imuSensor.latest ?: it.imuAttitude
            )
        }
        return true
    }

    private fun applySelection(
        subjects: List<ObservedSubject2D>,
        selectedId: String?
    ): List<ObservedSubject2D> = subjects.map { subject ->
        subject.copy(isUserSelected = selectedId != null && subject.subjectId == selectedId)
    }

    private fun launchPerception(frame: LiveFrame) {
        if (!detectionInFlight.compareAndSet(false, true)) return
        viewModelScope.launch(Dispatchers.Default) {
            try {
                val detected = subjectDetector.detect(frame.jpeg)
                val imu = imuSensor.latest
                val merged = applySelection(detected, selectedSubjectId)
                val composition = CompositionEvaluator.evaluate(merged, imu)
                val snapshot = _ui.value
                val currentShot = snapshot.currentShot?.shot
                val continuity = if (currentShot != null) {
                    ContinuityGuard.evaluate(
                        previous = lastAcceptedFingerprint,
                        currentShotId = currentShot.id,
                        currentShotType = currentShot.shotType,
                        currentMetrics = snapshot.localMetrics,
                        currentComposition = composition,
                        currentImu = imu
                    )
                } else {
                    null
                }
                val microCue = MicroCueArbitrator.selectBestCue(
                    spatial = snapshot.spatialGuidance,
                    continuity = continuity,
                    composition = composition,
                    vlmAdvice = snapshot.director.liveAnalysis?.directorDecision?.instruction
                )
                withContext(Dispatchers.Main) {
                    _ui.update {
                        it.copy(
                            subjects2D = merged,
                            composition = composition,
                            imuAttitude = imu,
                            selectedSubjectId = selectedSubjectId,
                            continuityReport = continuity,
                            microCue = microCue
                        )
                    }
                    maybeProactiveAdvice(engine.state.value)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            } finally {
                detectionInFlight.set(false)
            }
        }
    }

    fun exportAcceptedTakes() {
        val project = _ui.value.project ?: return
        val takes = _ui.value.takes
        viewModelScope.launch {
            _ui.update { it.copy(exportMessage = "正在导出已接受素材…") }
            try {
                val result = withContext(Dispatchers.IO) {
                    container.projectExporter.export(project, takes)
                }
                _ui.update { it.copy(exportMessage = result.summary()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(exportMessage = "导出失败：${e.message ?: e::class.java.simpleName}")
                }
            }
        }
    }

    fun toggleBeatSync() {
        val current = _ui.value.beatSync
        if (current.enabled) {
            beatJob?.cancel()
            beatJob = null
            beatSyncDirector.reset()
            _ui.update { it.copy(beatSync = BeatSyncState(enabled = false, preset = current.preset)) }
        } else {
            beatSyncDirector.reset()
            beatStartedAtMs = System.currentTimeMillis()
            val preset = current.preset
            beatJob?.cancel()
            beatJob = viewModelScope.launch {
                while (true) {
                    val elapsed = System.currentTimeMillis() - beatStartedAtMs
                    val next = beatSyncDirector.evaluate(
                        enabled = true,
                        preset = _ui.value.beatSync.preset.takeIf { _ui.value.beatSync.enabled } ?: preset,
                        elapsedMs = elapsed,
                        imu = imuSensor.latest,
                        metrics = _ui.value.localMetrics
                    )
                    _ui.update { it.copy(beatSync = next) }
                    delay(100L)
                }
            }
        }
    }

    fun cycleBeatPreset() {
        val presets = RhythmPreset.entries
        val current = _ui.value.beatSync
        val nextPreset = presets[(presets.indexOf(current.preset) + 1) % presets.size]
        beatStartedAtMs = System.currentTimeMillis()
        beatSyncDirector.reset()
        _ui.update {
            it.copy(
                beatSync = current.copy(preset = nextPreset),
                statusMessage = "节拍预设：${nextPreset.displayName}"
            )
        }
    }

    fun setCaptureMode(mode: CameraCaptureMode) {
        val current = _ui.value
        if (current.captureRecording || current.cameraControls.photoCapturing) return
        container.cameraController.setCaptureMode(mode)
    }

    fun setZoomRatio(ratio: Float) {
        container.cameraController.setZoomRatio(ratio)
    }

    fun zoomBy(factor: Float) {
        container.cameraController.zoomBy(factor)
    }

    fun focusAt(nx: Float, ny: Float) {
        container.cameraController.focusAtNormalized(nx, ny)
    }

    fun focusCenter() {
        container.cameraController.focusAtNormalized(0.5f, 0.5f)
    }

    fun setExposureIndex(index: Int) {
        container.cameraController.setExposureIndex(index)
    }

    fun adjustExposure(delta: Int) {
        container.cameraController.adjustExposure(delta)
    }

    fun attachCamera(
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView,
        rotation: Int = Surface.ROTATION_0
    ) {
        container.cameraController.attach(lifecycleOwner, previewView, rotation) { ready ->
            _ui.update { it.copy(cameraReady = ready) }
            if (ready && _ui.value.liveRunning && !usingCameraFrames) {
                restartFrameCollection()
            }
        }
    }

    fun updateCameraRotation(rotation: Int) {
        currentDisplayRotation = rotation
        runCatching { imuSensor.setDisplayRotation(rotation) }
        container.cameraController.updateTargetRotation(rotation)
    }

    private fun currentOrientation(): String {
        userPreferredOrientation?.let { return it }
        if (currentDisplayRotation == Surface.ROTATION_90 ||
            currentDisplayRotation == Surface.ROTATION_270
        ) {
            return "landscape"
        }
        val physical = imuSensor.latest?.physicalOrientation
            ?: _ui.value.imuAttitude?.physicalOrientation
        return physical ?: "portrait"
    }

    private fun updateOrientationPreference(text: String) {
        val normalized = text.trim().lowercase(Locale.ROOT)
        val wantsLandscape = listOf("横屏", "横着拍", "横着拿", "横向拍").any { normalized.contains(it) } &&
            !listOf("不要横", "别横", "不想横").any { normalized.contains(it) }
        val wantsPortrait = listOf("竖屏", "竖着拍", "竖着拿").any { normalized.contains(it) } &&
            !listOf("不要竖", "别竖", "不想竖").any { normalized.contains(it) }
        when {
            wantsLandscape -> userPreferredOrientation = "landscape"
            wantsPortrait -> userPreferredOrientation = "portrait"
        }
    }

    fun detachCamera() {
        container.cameraController.detach()
        _ui.update { it.copy(cameraReady = false) }
        usingCameraFrames = false
    }

    fun setAudioPermission(granted: Boolean) {
        if (_ui.value.audioPermissionGranted != granted) {
            _ui.update { it.copy(audioPermissionGranted = granted) }
        }
    }

    private suspend fun restoreLatestProjectIfAny() {
        try {
            val project = withContext(Dispatchers.IO) { store.loadLatestProject() } ?: return
            val takes = withContext(Dispatchers.IO) { store.loadTakes(project.id) }
            val loadedOverrides = withContext(Dispatchers.IO) { store.loadShotOverrides(project.id) }
            overrides = loadedOverrides
            val coverage = computeCoverage(project, takes)
            engine.bindPlan(project)
            engine.bindCoverage(coverage)
            engine.startLive()
            val items = project.toShotItems()
            val missing = coverage.missingRequiredShotIds.firstOrNull()
            if (missing != null && engine.state.value.shotId != missing) {
                engine.switchLiveShot(missing)
            }
            val currentShot = items.firstOrNull { it.shot.id == engine.state.value.shotId }
            val timeline = RoughCutPlanner.buildTimeline(project, takes)
            val gaps = RoughCutPlanner.analyzeStoryGaps(project, timeline)
            analysisGate.reset()
            lastAcceptedFingerprint = null
            _ui.update {
                it.copy(
                    project = project,
                    shots = items,
                    currentShot = currentShot ?: it.currentShot,
                    taskText = project.brief,
                    takes = takes,
                    coverage = coverage,
                    roughCutTimeline = timeline,
                    storyGaps = gaps,
                    planSourceLabel = "已恢复计划",
                    statusMessage = "已恢复上次项目（必需覆盖 ${coverage.requiredCovered}/${coverage.requiredTotal}）"
                )
            }
            startAnalysis()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _ui.update { it.copy(errorMessage = "恢复项目失败：${e.message ?: e::class.java.simpleName}") }
        }
    }

    private fun computeCoverage(project: Project, takes: List<Take>): CoverageReport =
        CoverageCalculator.compute(
            project = project,
            takes = takes,
            overrides = overrides,
            generatedAt = System.currentTimeMillis()
        )

    private fun restartFrameCollection() {
        val project = _ui.value.project ?: return
        val coord = coordinator ?: return
        frameJob?.cancel()
        usingCameraFrames = false
        frameJob = viewModelScope.launch {
            collectFrames(project, coord)
        }
    }

    fun onTaskTextChange(text: String) {
        _ui.update { it.copy(taskText = text) }
    }

    fun generatePlan() {
        if (_ui.value.generatingPlan) return
        val text = _ui.value.taskText.trim().ifBlank { "拍一段 30 秒记录当前场景的短片" }
        if (_ui.value.interaction.state != InputInteractionState.COLLAPSED) {
            collapseInput()
        }
        closeSession()
        frameCache.clear()
        metricsExtractor.reset()
        dialogueHistory.clear()
        overrides = emptyList()
        viewModelScope.launch {
            _ui.update {
                it.copy(
                    generatingPlan = true,
                    liveRunning = false,
                    previewFrame = null,
                    localMetrics = null,
                    dialogueTurns = emptyList(),
                    dialogueInput = "",
                    dialogueError = null,
                    errorMessage = null,
                    takes = emptyList(),
                    coverage = null,
                    reviewTake = null,
                    reviewVideoPath = null,
                    captureRecording = false,
                    recordingStartedAtMs = null,
                    captureError = null,
                    planSourceLabel = null,
                    statusMessage = "正在按你的需求分析并生成拍摄计划…"
                )
            }
            try {
                val outcome = withContext(Dispatchers.IO) {
                    planService.createPlanOutcome(
                        CreativeIntent(
                            text = text,
                            projectType = if (_ui.value.singleShotMode) "SINGLE_SHOT" else null,
                            targetDurationSec = 30,
                            references = _ui.value.referenceImages
                        )
                    )
                }
                val project = outcome.project
                val isAiPlan = outcome.source == PlanSource.AI_GENERATED
                withContext(Dispatchers.IO) { store.saveSnapshot(project) }
                engine.bindPlan(project)
                engine.bindCoverage(null)
                engine.startLive()
                val items = project.toShotItems()
                val timeline = RoughCutPlanner.buildTimeline(project, emptyList())
                val gaps = RoughCutPlanner.analyzeStoryGaps(project, timeline)
                analysisGate.reset()
                lastAcceptedFingerprint = null
                _ui.update { current ->
                    current.copy(
                        generatingPlan = false,
                        project = project,
                        shots = items,
                        previewFrame = null,
                        analysisFrame = null,
                        localMetrics = null,
                        liveRunning = false,
                        takes = emptyList(),
                        coverage = null,
                        roughCutTimeline = timeline,
                        storyGaps = gaps,
                        roughCutMessage = null,
                        roughCutBusy = false,
                        continuityReport = null,
                        microCue = null,
                        planSourceLabel = if (isAiPlan) "AI 生成计划（按你的需求分析）" else "模板兜底计划（非 AI）",
                        statusMessage = if (isAiPlan) {
                            "AI 已按你的需求生成计划（${items.size} 个镜头），并开始分析当前画面"
                        } else {
                            "${outcome.notice ?: "已生成模板兜底计划"}（${items.size} 个镜头），并开始分析"
                        },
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

    fun openTextInput() {
        val current = _ui.value.interaction
        val switchingFromOtherChannel = current.channel == InputChannel.VOICE
        playbackToken += 1
        stopVoiceJob()
        cancelDialogueWork()
        container.voiceOutput.stop()
        val settings = settingsStore.load()
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.OPEN_TEXT
                ),
                dialogueError = null,
                dialogueSending = false,
                dialogueProviderIsMock = settings.isMockEffective,
                speechInputAvailable = container.speechInput.isAvailable,
                voiceRecognitionText = null
            )
        }
        if (switchingFromOtherChannel) {
            voiceAutoStartedByDirector = false
        }
        if (!engine.state.value.directorModeEnabled) {
            engine.enterDialogueMode()
        }
    }

    fun openVoiceInput() {
        openVoiceChannel(autoStartListening = true)
    }

    private fun openVoiceChannel(autoStartListening: Boolean) {
        if (!container.speechInput.isAvailable) {
            _ui.update {
                it.copy(
                    speechInputAvailable = false,
                    dialogueError = "语音识别不可用，请使用键盘输入",
                    statusMessage = "语音识别不可用：请使用键盘输入拍摄目标"
                )
            }
            return
        }
        val current = _ui.value.interaction
        val switchingFromOtherChannel = current.channel == InputChannel.TEXT
        playbackToken += 1
        stopVoiceJob()
        cancelDialogueWork()
        container.voiceOutput.stop()
        runCatching { container.warmUpSpeechInput() }
        val settings = settingsStore.load()
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.OPEN_VOICE
                ),
                dialogueError = null,
                dialogueSending = false,
                dialogueProviderIsMock = settings.isMockEffective,
                speechInputAvailable = container.speechInput.isAvailable,
                voiceRecognitionText = null
            )
        }
        if (switchingFromOtherChannel) {
            voiceAutoStartedByDirector = false
        }
        if (!engine.state.value.directorModeEnabled) {
            engine.enterDialogueMode()
        }
        if (autoStartListening) {
            if (_ui.value.audioPermissionGranted) {
                startVoiceListening()
            } else {
                _ui.update {
                    it.copy(dialogueError = "需要麦克风权限，请先允许录音权限")
                }
            }
        } else {
            maybeProactiveAdvice(engine.state.value)
        }
    }

    fun collapseInput() {
        if (_ui.value.interaction.state == InputInteractionState.COLLAPSED) return
        playbackToken += 1
        stopVoiceJob()
        cancelDialogueWork()
        container.voiceOutput.stop()
        voiceAutoStartedByDirector = false
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.COLLAPSE
                ),
                dialogueSending = false,
                dialogueError = null,
                voiceRecognitionText = null
            )
        }
        val director = engine.state.value
        if (!director.directorModeEnabled && director.directingMode == DirectingMode.DIALOGUE) {
            engine.exitDialogueMode()
        }
    }

    fun setDirectorModeEnabled(enabled: Boolean) {
        engine.setDirectorModeEnabled(enabled)
        val director = engine.state.value
        if (enabled) {
            if (!director.directorModeEnabled) return
            lastSpokenAdvice = null
            lastSpokenAtMs = 0L
            if (_ui.value.speechInputAvailable &&
                _ui.value.interaction.state == InputInteractionState.COLLAPSED &&
                (director.phase == DirectorPhase.POSITIONING ||
                    director.phase == DirectorPhase.READY_TO_CAPTURE)
            ) {
                openVoiceChannel(autoStartListening = false)
                if (_ui.value.interaction.channel == InputChannel.VOICE) {
                    voiceAutoStartedByDirector = true
                }
            }
        } else {
            if (director.directorModeEnabled) return
            lastSpokenAdvice = null
            if (voiceAutoStartedByDirector) {
                voiceAutoStartedByDirector = false
                if (_ui.value.interaction.channel == InputChannel.VOICE) {
                    collapseInput()
                }
            } else if (_ui.value.interaction.state != InputInteractionState.COLLAPSED &&
                director.directingMode != DirectingMode.DIALOGUE
            ) {
                engine.enterDialogueMode()
            }
        }
    }

    fun onDialogueInputChange(text: String) {
        _ui.update { it.copy(dialogueInput = text) }
    }

    fun submitDialogue() {
        val text = _ui.value.dialogueInput.trim()
        if (text.isEmpty()) return
        val interaction = _ui.value.interaction
        if (interaction.channel != InputChannel.TEXT) return
        if (interaction.state != InputInteractionState.TEXT_EXPANDED &&
            interaction.state != InputInteractionState.AI_RESPONDING
        ) {
            return
        }
        val historySnapshot = dialogueHistory.toList()
        if (interaction.state == InputInteractionState.AI_RESPONDING) {
            playbackToken += 1
            cancelDialogueWork()
            container.voiceOutput.stop()
        }
        analysisGate.reset()
        coordinator?.onContextChanged()
        dialogueStartedAtMs = System.currentTimeMillis()
        container.sessionLogger.log("dialogue_request", mapOf("channel" to "TEXT", "text" to text))
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.TEXT_SUBMITTED
                ),
                dialogueInput = "",
                dialogueSending = true,
                dialogueError = null
            )
        }
        appendDialogueTurn(DialogueRole.USER, text)
        dialogueJob = viewModelScope.launch {
            try {
                val result = processDialogue(text, historySnapshot)
                val now = _ui.value.interaction
                if (now.channel != InputChannel.TEXT ||
                    now.state != InputInteractionState.AI_RESPONDING
                ) {
                    return@launch
                }
                container.sessionLogger.log(
                    "dialogue_latency",
                    mapOf(
                        "channel" to "TEXT",
                        "elapsedMs" to (System.currentTimeMillis() - dialogueStartedAtMs),
                        "error" to result.error
                    )
                )
                val safeReply = DirectorAdvicePolicy.sanitizeDialogueReply(
                    result.reply,
                    currentOrientation()
                )
                appendDialogueTurn(DialogueRole.DIRECTOR, safeReply)
                _ui.update { it.copy(dialogueSending = false, dialogueError = result.error) }
                finishResponse()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val now = _ui.value.interaction
                if (now.channel != InputChannel.TEXT ||
                    now.state != InputInteractionState.AI_RESPONDING
                ) {
                    return@launch
                }
                val message = "对话失败：${e.message ?: e::class.java.simpleName}"
                appendDialogueTurn(DialogueRole.DIRECTOR, message)
                _ui.update { it.copy(dialogueSending = false, dialogueError = message) }
                finishResponse()
            }
        }
    }

    fun startVoiceListening() {
        val interaction = _ui.value.interaction
        if (interaction.channel != InputChannel.VOICE) return
        val allowed = interaction.state == InputInteractionState.VOICE_EXPANDED ||
            interaction.state == InputInteractionState.VOICE_LISTENING ||
            interaction.state == InputInteractionState.AI_RESPONDING
        if (!allowed) return
        if (!container.speechInput.isAvailable) {
            _ui.update {
                it.copy(
                    speechInputAvailable = false,
                    dialogueError = "语音识别不可用，请使用键盘输入"
                )
            }
            return
        }
        if (!_ui.value.audioPermissionGranted) {
            _ui.update {
                it.copy(
                    dialogueError = "需要麦克风权限，请先允许录音权限",
                    speechInputAvailable = true
                )
            }
            return
        }
        playbackToken += 1
        stopVoiceJob()
        cancelDialogueWork()
        container.voiceOutput.stop()
        voiceListenStartedAtMs = System.currentTimeMillis()
        container.sessionLogger.log("asr_listen_start", mapOf("elapsedMs" to 0L))
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.VOICE_SPEECH_START
                ),
                dialogueError = null,
                dialogueSending = false,
                voiceRecognitionText = null
            )
        }
        voiceJob = viewModelScope.launch {
            val result = try {
                container.speechInput.listen(
                    onPartial = { partial ->
                        if (partial.isNotBlank()) {
                            _ui.update { current ->
                                if (current.interaction.channel == InputChannel.VOICE &&
                                    current.interaction.state == InputInteractionState.VOICE_LISTENING
                                ) {
                                    current.copy(voiceRecognitionText = partial)
                                } else {
                                    current
                                }
                            }
                        }
                    },
                    onRecordingEnd = {
                        container.sessionLogger.log(
                            "asr_recording_end",
                            mapOf("elapsedMs" to (System.currentTimeMillis() - voiceListenStartedAtMs))
                        )
                        _ui.update { current ->
                            if (current.interaction.channel == InputChannel.VOICE &&
                                current.interaction.state == InputInteractionState.VOICE_LISTENING
                            ) {
                                current.copy(
                                    interaction = InputInteractionReducer.reduce(
                                        current.interaction,
                                        InputInteractionEvent.VOICE_SPEECH_END
                                    ),
                                    voiceRecognitionText = null
                                )
                            } else {
                                current
                            }
                        }
                    }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                SpeechInputResult.Failure("EXCEPTION", e.message ?: e.javaClass.simpleName)
            }
            val now = _ui.value.interaction
            if (now.channel != InputChannel.VOICE ||
                (now.state != InputInteractionState.VOICE_LISTENING &&
                    now.state != InputInteractionState.VOICE_PROCESSING)
            ) {
                return@launch
            }
            when (result) {
                is SpeechInputResult.Success -> handleVoiceRecognized(result.text)
                is SpeechInputResult.Failure -> handleVoiceFailure(result.code, result.message)
                SpeechInputResult.Unavailable -> handleVoiceFailure("UNAVAILABLE", "语音识别不可用")
            }
        }
    }

    fun cancelVoiceListening() {
        val interaction = _ui.value.interaction
        if (interaction.channel != InputChannel.VOICE) return
        stopVoiceJob()
        if (interaction.state == InputInteractionState.VOICE_LISTENING) {
            _ui.update {
                it.copy(
                    interaction = InputInteractionReducer.reduce(
                        it.interaction,
                        InputInteractionEvent.VOICE_CANCELLED
                    ),
                    dialogueSending = false,
                    voiceRecognitionText = null
                )
            }
        }
    }

    private suspend fun handleVoiceRecognized(rawText: String) {
        val utterance = rawText.trim()
        container.sessionLogger.log(
            "asr_success",
            mapOf(
                "text" to utterance,
                "elapsedMs" to (System.currentTimeMillis() - voiceListenStartedAtMs)
            )
        )
        if (utterance.isEmpty()) {
            handleVoiceFailure("EMPTY_RESULT", "识别结果为空")
            return
        }
        analysisGate.reset()
        coordinator?.onContextChanged()
        dialogueStartedAtMs = System.currentTimeMillis()
        container.sessionLogger.log("dialogue_request", mapOf("channel" to "VOICE", "text" to utterance))
        _ui.update {
            var interaction = it.interaction
            interaction = InputInteractionReducer.reduce(
                interaction,
                InputInteractionEvent.VOICE_SPEECH_END
            )
            interaction = InputInteractionReducer.reduce(
                interaction,
                InputInteractionEvent.VOICE_RECOGNIZED
            )
            it.copy(
                interaction = interaction,
                voiceRecognitionText = utterance,
                dialogueSending = true,
                dialogueError = null
            )
        }
        val historySnapshot = dialogueHistory.toList()
        appendDialogueTurn(DialogueRole.USER, "（语音）$utterance")
        try {
            val result = processDialogue(utterance, historySnapshot)
            val after = _ui.value.interaction
            if (after.channel != InputChannel.VOICE ||
                after.state != InputInteractionState.AI_RESPONDING
            ) {
                return
            }
            container.sessionLogger.log(
                "dialogue_latency",
                mapOf(
                    "channel" to "VOICE",
                    "elapsedMs" to (System.currentTimeMillis() - dialogueStartedAtMs),
                    "error" to result.error
                )
            )
            val safeReply = DirectorAdvicePolicy.sanitizeDialogueReply(
                result.reply,
                currentOrientation()
            )
            appendDialogueTurn(DialogueRole.DIRECTOR, safeReply)
            _ui.update { it.copy(dialogueSending = false, dialogueError = result.error) }
            speakReply(safeReply)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val after = _ui.value.interaction
            if (after.channel != InputChannel.VOICE) return
            val message = "对话失败：${e.message ?: e::class.java.simpleName}"
            _ui.update {
                it.copy(
                    dialogueSending = false,
                    dialogueError = message,
                    interaction = InputInteractionReducer.reduce(
                        it.interaction,
                        InputInteractionEvent.RESPONSE_FINISHED
                    )
                )
            }
        }
    }

    private fun handleVoiceFailure(code: String, message: String) {
        container.sessionLogger.log(
            "asr_failure",
            mapOf(
                "code" to code,
                "message" to message,
                "elapsedMs" to (System.currentTimeMillis() - voiceListenStartedAtMs)
            )
        )
        _ui.update {
            var interaction = it.interaction
            if (interaction.channel == InputChannel.VOICE) {
                interaction = InputInteractionReducer.reduce(
                    interaction,
                    InputInteractionEvent.VOICE_CANCELLED
                )
            }
            it.copy(
                interaction = interaction,
                dialogueSending = false,
                voiceRecognitionText = null,
                dialogueError = voiceErrorMessage(code, message)
            )
        }
    }

    private fun voiceErrorMessage(code: String, message: String): String = when {
        code == "NO_SPEECH" || code == "EMPTY_RESULT" ->
            "没有检测到说话声，请点击“开始说话”重试"
        code == "PERMISSION" -> "没有麦克风权限，请在系统设置中允许录音"
        code == "NETWORK" || code == "EXCEPTION" ->
            "语音识别异常：$message"
        code == "MODEL_INIT" -> "本地语音模型加载失败：$message"
        code == "DECODE" || code == "STREAM_INIT" -> "本地语音识别失败：$message"
        code == "UNAVAILABLE" -> "语音识别不可用，请使用键盘输入"
        else -> "语音识别失败（$code）：$message"
    }

    private fun stopVoiceJob() {
        voiceJob?.cancel()
        voiceJob = null
    }

    private fun cancelDialogueWork() {
        dialogueJob?.cancel()
        dialogueJob = null
        voiceTimeoutJob?.cancel()
        voiceTimeoutJob = null
    }

    private fun speakReply(text: String) {
        playbackToken += 1
        val token = playbackToken
        voiceTimeoutJob?.cancel()
        val speakable = text.trim()
            .lineSequence()
            .firstOrNull()
            ?.trim()
            .orEmpty()
            .take(60)
        container.sessionLogger.log("tts", mapOf("text" to speakable))
        container.voiceOutput.speak(speakable) { onPlaybackFinished(token) }
        val estimatedMs = (2_000L + speakable.length * 150L).coerceAtMost(12_000L)
        voiceTimeoutJob = viewModelScope.launch {
            delay(estimatedMs)
            onPlaybackFinished(token)
        }
    }

    private fun onPlaybackFinished(token: Long) {
        if (token != playbackToken) return
        if (_ui.value.interaction.state != InputInteractionState.AI_RESPONDING) return
        voiceTimeoutJob?.cancel()
        voiceTimeoutJob = null
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.RESPONSE_FINISHED
                )
            )
        }
    }

    private fun finishResponse() {
        if (_ui.value.interaction.state != InputInteractionState.AI_RESPONDING) return
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.RESPONSE_FINISHED
                )
            )
        }
    }

    fun confirmCurrentStep() {
        confirmCurrentStepInternal(announce = true)
    }

    private fun confirmCurrentStepInternal(announce: Boolean) {
        val spatialStage = !spatialPositionConfirmed
        container.sessionLogger.log(
            if (spatialStage) "confirm_step_rejected_spatial" else "confirm_step",
            mapOf(
                "spatialStage" to spatialStage,
                "currentAdvice" to _ui.value.directorAdvice
            )
        )
        if (spatialStage) {
            if (announce) {
                _ui.update {
                    it.copy(
                        statusMessage = "还在 AR 实景走位阶段，请按建议走位；算法确认到位后自动进入构图",
                        directorAdvice = "先完成 AR 实景走位，再回来构图",
                        spatialPositionPending = true
                    )
                }
            } else {
                _ui.update {
                    it.copy(
                        directorAdvice = "先完成 AR 实景走位，再回来构图",
                        spatialPositionPending = true
                    )
                }
            }
            return
        }
        suppressedAnalysis = engine.state.value.liveAnalysis
        directorStepPolicy.completeCurrent()
        lastSpokenAtMs = 0L
        _ui.update {
            it.copy(
                statusMessage = when {
                    announce && spatialStage -> "已确认走位，开始构图"
                    announce -> "已确认，正在重新分析下一步…"
                    else -> it.statusMessage
                }
            )
        }
        maybeProactiveAdvice(engine.state.value)
        requestImmediateAnalysis()
    }

    private fun requestImmediateAnalysis() {
        val project = _ui.value.project ?: return
        val frame = _ui.value.previewFrame ?: frameCache.values.lastOrNull() ?: return
        val metrics = _ui.value.localMetrics
        analysisGate.reset()
        coordinator?.onContextChanged()
        val context = buildLiveContext(project, engine.state.value, frame, metrics) ?: return
        coordinator?.submit(frame, context)
    }

    private fun maybeProactiveAdvice(director: DirectorState) {
        if (director.shotId != trackedDirectorShotId) {
            trackedDirectorShotId = director.shotId
            directorStepPolicy.reset()
            suppressedAnalysis = null
            spatialPositionConfirmed = false
            horizonReminderTracker.reset()
            lastSpokenAdvice = null
            lastSpokenAtMs = 0L
        }
        val analysis = director.liveAnalysis
        val analysisFrameId = director.liveResultContext?.frameId
        if (suppressedAnalysis != null && analysis != null && analysis !== suppressedAnalysis) {
            suppressedAnalysis = null
        }
        val suppressConfirmed = analysis != null && analysis === suppressedAnalysis
        val imuForAdvice = imuSensor.latest ?: _ui.value.imuAttitude
        if (_ui.value.project != null && director.shotId != null &&
            !spatialPositionConfirmed && !suppressConfirmed
        ) {
            val spatialAdvice = "先完成 AR 实景走位，再回来构图"
            _ui.update {
                it.copy(
                    directorAdvice = spatialAdvice,
                    horizonAdvice = null,
                    spatialPositionPending = true
                )
            }
            horizonReminderTracker.reset()
            val signature = "spatial-gate|${director.shotId}|${currentOrientation()}"
            if (signature != lastLoggedAdviceSignature) {
                lastLoggedAdviceSignature = signature
                container.sessionLogger.log(
                    "advice",
                    mapOf(
                        "shotId" to director.shotId,
                        "liveStatus" to director.liveStatus.name,
                        "rawInstruction" to analysis?.directorDecision?.instruction,
                        "directorAdvice" to spatialAdvice,
                        "deviceOrientation" to currentOrientation(),
                        "physicalOrientation" to imuForAdvice?.physicalOrientation,
                        "displayRotation" to currentDisplayRotation
                    )
                )
            }
            return
        }
        val stepAdvice = if (suppressConfirmed) {
            "已确认，正在重新分析下一步…"
        } else {
            directorStepPolicy.onAnalysis(analysis)
        }
        val readyForShooting = !suppressConfirmed && analysis != null && (
            analysis.directorDecision.action == DirectorAction.KEEP_FRAMING ||
                analysis.directorDecision.action == DirectorAction.SHOOT_NOW ||
                analysis.shotGoalMatch.status == GoalMatchStatus.MATCH
            )
        val horizon = if (readyForShooting) {
            horizonReminderTracker.update(imuForAdvice)
        } else {
            horizonReminderTracker.reset()
            null
        }
        _ui.update {
            it.copy(
                directorAdvice = stepAdvice,
                horizonAdvice = horizon,
                spatialPositionPending = false
            )
        }
        val signature = listOf(
            director.shotId,
            director.liveStatus.name,
            director.liveErrorCode,
            analysis?.directorDecision?.instruction,
            analysis?.directorDecision?.stepCompleted,
            stepAdvice,
            horizon,
            suppressConfirmed
        ).joinToString("|")
        if (signature != lastLoggedAdviceSignature) {
            lastLoggedAdviceSignature = signature
            container.sessionLogger.log(
                "advice",
                mapOf(
                    "shotId" to director.shotId,
                    "liveStatus" to director.liveStatus.name,
                    "liveError" to director.liveErrorCode,
                    "providerId" to director.liveAnalysisProviderId,
                    "frameId" to analysisFrameId,
                    "rawInstruction" to analysis?.directorDecision?.instruction,
                    "action" to analysis?.directorDecision?.action?.name,
                    "stepCompleted" to analysis?.directorDecision?.stepCompleted,
                    "directorAdvice" to stepAdvice,
                    "horizonAdvice" to horizon,
                    "suppressConfirmed" to suppressConfirmed,
                    "deviceOrientation" to currentOrientation(),
                    "physicalOrientation" to imuForAdvice?.physicalOrientation,
                    "displayRotation" to currentDisplayRotation,
                    "imuRollDeg" to imuForAdvice?.rollDeg,
                    "imuPitchDeg" to imuForAdvice?.pitchDeg,
                    "imuScreenRollDeg" to imuForAdvice?.screenRollDeg
                )
            )
        }
        if (suppressConfirmed) return

        if (!director.directorModeEnabled) return
        if (director.liveStatus != LiveStatus.READY) return
        val activeAnalysis = analysis ?: return
        if (activeAnalysis.analysisStatus == AnalysisStatus.UNABLE ||
            activeAnalysis.analysisStatus == AnalysisStatus.LOW_CONFIDENCE ||
            activeAnalysis.confidence < 0.4f
        ) {
            return
        }
        val interaction = _ui.value.interaction
        if (interaction.channel != InputChannel.VOICE) return
        if (interaction.state != InputInteractionState.VOICE_EXPANDED) return
        if (_ui.value.dialogueSending) return
        val advice = stepAdvice?.takeIf { it.isNotBlank() } ?: return
        if (advice == lastSpokenAdvice) return
        val now = System.currentTimeMillis()
        if (now - lastSpokenAtMs < PROACTIVE_ADVICE_MIN_INTERVAL_MS) return
        lastSpokenAdvice = advice
        lastSpokenAtMs = now
        stopVoiceJob()
        val spokenText = if (com.scenecue.domain.live.isMockProviderId(director.liveAnalysisProviderId)) {
            "模拟建议：$advice"
        } else {
            advice
        }
        appendDialogueTurn(DialogueRole.DIRECTOR, spokenText)
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.AI_RESPONSE_STARTED
                )
            )
        }
        speakReply(spokenText)
    }

    private data class DialogueReply(val reply: String, val error: String? = null)

    private suspend fun processDialogue(
        text: String,
        historySnapshot: List<DialogueTurn>
    ): DialogueReply {
        val current = _ui.value
        val intent = DialogueIntentRouter.route(text)
        updateOrientationPreference(text)
        if (intent == DialogueIntent.CONFIRM_READY) {
            val wasSpatialStage = !spatialPositionConfirmed
            confirmCurrentStepInternal(announce = false)
            return DialogueReply(
                if (wasSpatialStage) {
                    "还没有到位，先按空间建议继续走位，算法确认到位后再构图。"
                } else {
                    "收到，已确认，准备下一步。"
                }
            )
        }
        val project = current.project ?: return createPlanFromDialogue(text)
        if (intent == DialogueIntent.UNKNOWN && isNextStepQuery(text)) {
            if (!spatialPositionConfirmed) {
                return DialogueReply("先完成 AR 实景走位，再回来构图。")
            }
            if (suppressedAnalysis != null) {
                return DialogueReply("正在根据最新画面判断下一步，请稍等。")
            }
            val step = _ui.value.directorAdvice?.takeIf { it.isNotBlank() }
            if (step != null) {
                return DialogueReply("当前先${step}，完成后告诉我继续。")
            }
            val latestStep = engine.state.value.liveAnalysis?.let {
                DirectorAdvicePolicy.speechText(it.directorDecision.instruction)
            }?.takeIf { it.isNotBlank() }
            if (latestStep != null) {
                return DialogueReply("当前先${latestStep}，完成后告诉我继续。")
            }
        }
        val settings = settingsStore.load()
        _ui.update { it.copy(dialogueProviderIsMock = settings.isMockEffective) }
        return when (intent) {
            DialogueIntent.ENABLE_DIRECTOR_MODE -> {
                engine.setDirectorModeEnabled(true)
                DialogueReply("导演模式已开启。")
            }
            DialogueIntent.DISABLE_DIRECTOR_MODE -> {
                engine.setDirectorModeEnabled(false)
                DialogueReply("导演模式已关闭。")
            }
            DialogueIntent.NEXT_SHOT -> switchShotByDialogue(offset = 1)
            DialogueIntent.PREVIOUS_SHOT -> switchShotByDialogue(offset = -1)
            DialogueIntent.SHOT_DONE -> DialogueReply("完成拍摄将在 G1.4 接入。")
            DialogueIntent.CONFIRM_READY -> DialogueReply("收到，已确认，准备下一步。")
            DialogueIntent.UNKNOWN -> {
                val state = engine.state.value
                val shotItem = _ui.value.currentShot
                    ?: project.toShotItems().firstOrNull { it.shot.id == state.shotId }
                val request = DialogueRequest(
                    project = project,
                    sceneTitle = shotItem?.sceneTitle,
                    shot = shotItem?.shot,
                    latestAnalysis = state.liveAnalysis,
                    localMetricsSummary = _ui.value.localMetrics?.toSummary(),
                    history = historySnapshot,
                    userText = text,
                    currentDirectorStep = if (spatialPositionConfirmed) _ui.value.directorAdvice else null,
                    deviceOrientation = currentOrientation()
                )
                val provider = container.createDialogueProvider(settings)
                when (val outcome = provider.reply(request)) {
                    is DialogueOutcome.Success -> DialogueReply(outcome.reply)
                    is DialogueOutcome.Failure -> DialogueReply(
                        reply = "暂时无法回答（${outcome.code}）。",
                        error = "${outcome.code}: ${outcome.message}"
                    )
                }
            }
        }
    }

    private fun isNextStepQuery(text: String): Boolean {
        val normalized = text.trim().lowercase(Locale.ROOT)
            .replace(" ", "")
            .replace("?", "")
            .replace(",", "")
            .replace("?", "")
            .replace("?", "")
            .replace("?", "")
        if (normalized.isEmpty()) return false
        return listOf(
            "下一步", "接下来", "然后呢", "然后怎么", "怎么做", "怎么拍",
            "怎么办", "如何拍", "该怎么拍", "该怎么调"
        ).any { normalized.contains(it) } && !normalized.contains("为什么")
    }

    private suspend fun createPlanFromDialogue(text: String): DialogueReply {
        closeSession()
        frameCache.clear()
        metricsExtractor.reset()
        overrides = emptyList()
        val outcome = withContext(Dispatchers.IO) {
            planService.createPlanOutcome(
                CreativeIntent(text = text, targetDurationSec = 30)
            )
        }
        val project = outcome.project
        val isAiPlan = outcome.source == PlanSource.AI_GENERATED
        withContext(Dispatchers.IO) { store.saveSnapshot(project) }
        engine.bindPlan(project)
        engine.bindCoverage(null)
        engine.startLive()
        val items = project.toShotItems()
        val settings = settingsStore.load()
        val timeline = RoughCutPlanner.buildTimeline(project, emptyList())
        val gaps = RoughCutPlanner.analyzeStoryGaps(project, timeline)
        spatialPositionConfirmed = false
        suppressedAnalysis = null
        directorStepPolicy.reset()
        analysisGate.reset()
        lastAcceptedFingerprint = null
        _ui.update { current ->
            current.copy(
                generatingPlan = false,
                project = project,
                shots = items,
                previewFrame = null,
                analysisFrame = null,
                localMetrics = null,
                liveRunning = false,
                taskText = text,
                dialogueProviderIsMock = settings.isMockEffective,
                takes = emptyList(),
                coverage = null,
                roughCutTimeline = timeline,
                storyGaps = gaps,
                roughCutMessage = null,
                roughCutBusy = false,
                continuityReport = null,
                microCue = null,
                reviewTake = null,
                reviewVideoPath = null,
                captureRecording = false,
                recordingStartedAtMs = null,
                captureError = null,
                planSourceLabel = if (isAiPlan) "AI 生成计划（按你的需求分析）" else "模板兜底计划（非 AI）",
                statusMessage = if (isAiPlan) {
                    "AI 已按你的需求生成计划（${items.size} 个镜头），并开始分析当前画面"
                } else {
                    "${outcome.notice ?: "已生成模板兜底计划"}（${items.size} 个镜头），并开始分析"
                },
                errorMessage = null
            )
        }
        startAnalysis()
        if (_ui.value.interaction.state != InputInteractionState.COLLAPSED) {
            _ui.update { current ->
                current.copy(
                    interaction = InputInteractionReducer.reduce(
                        current.interaction,
                        InputInteractionEvent.COLLAPSE
                    ),
                    dialogueSending = false,
                    dialogueError = null,
                    voiceRecognitionText = null
                )
            }
        }
        if (!engine.state.value.directorModeEnabled &&
            engine.state.value.directingMode == DirectingMode.DIALOGUE
        ) {
            engine.exitDialogueMode()
        }
        val firstShot = items.firstOrNull()?.shot?.title ?: "第一个镜头"
        val sourceHint = if (isAiPlan) "" else "（模板兜底）"
        return DialogueReply("计划已生成$sourceHint，当前「$firstShot」。")
    }

    private fun switchShotByDialogue(offset: Int): DialogueReply {
        val items = _ui.value.shots
        if (items.isEmpty()) return DialogueReply("没有可切换的镜头。")
        if (items.size == 1) return DialogueReply("只有一个镜头。")
        val phase = engine.state.value.phase
        if (phase != DirectorPhase.POSITIONING && phase != DirectorPhase.READY_TO_CAPTURE) {
            return DialogueReply("当前不能切换镜头。")
        }
        val currentId = engine.state.value.shotId ?: _ui.value.currentShot?.shot?.id
        val currentIndex = items.indexOfFirst { it.shot.id == currentId }.takeIf { it >= 0 } ?: 0
        val targetIndex = (currentIndex + offset + items.size) % items.size
        val target = items[targetIndex]
        switchShot(target.shot.id)
        lastSpokenAdvice = null
        lastSpokenAtMs = 0L
        return if (engine.state.value.shotId == target.shot.id) {
            DialogueReply("已切到「${target.shot.title}」。")
        } else {
            DialogueReply("切换失败。")
        }
    }

    private fun appendDialogueTurn(role: DialogueRole, text: String) {
        container.sessionLogger.log("dialogue", mapOf("role" to role.name, "text" to text))
        val turn = DialogueTurn(role, text, System.currentTimeMillis())
        dialogueHistory += turn
        while (dialogueHistory.size > MAX_DIALOGUE_TURNS) {
            dialogueHistory.removeAt(0)
        }
        _ui.update { it.copy(dialogueTurns = dialogueHistory.toList()) }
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
                statusMessage = when {
                    container.cameraController.isReady && isMock ->
                        "真实相机已就绪（1 秒采样）：离线模拟 Provider"
                    container.cameraController.isReady ->
                        "真实相机已就绪（1 秒采样）：真实 API（${settings.model}）"
                    isMock -> "视频模拟已开始：离线模拟 Provider（非真实模型）"
                    else -> "视频模拟已开始：真实 API（${settings.model}）"
                }
            )
        }

        frameJob = viewModelScope.launch {
            collectFrames(project, newCoordinator)
        }
    }

    private suspend fun collectFrames(project: Project, coord: LiveAnalysisCoordinator) {
        val useCamera = container.cameraController.isReady
        usingCameraFrames = useCamera
        try {
            val flow = if (useCamera) {
                container.cameraController.frames
            } else {
                VideoFileFrameSource(
                    context = context,
                    source = VideoSource.Asset(DEMO_ASSET_PATH),
                    intervalMs = FRAME_INTERVAL_MS
                ).frames()
            }
            flow.collect { frame ->
                if (_ui.value.dialogueSending) {
                    rememberFrame(frame)
                    return@collect
                }
                val metrics = withContext(Dispatchers.Default) {
                    metricsExtractor.extract(frame.jpeg)
                }
                rememberFrame(frame)
                _ui.update { it.copy(previewFrame = frame, localMetrics = metrics) }
                launchPerception(frame)
                val liveContext = buildLiveContext(project, engine.state.value, frame, metrics)
                if (liveContext != null) {
                    val shotKey = "${liveContext.projectId}:${liveContext.planVersion}:${liveContext.sceneId}:${liveContext.shotId}"
                    val gate = analysisGate.evaluate(shotKey, metrics, frame.timestampMs)
                    if (gate.shouldAnalyze) {
                        coord.submit(frame, liveContext)
                    }
                }
            }
            if (!useCamera) {
                _ui.update {
                    it.copy(
                        liveRunning = false,
                        statusMessage = "视频模拟播放结束（可点击开始重新播放）"
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _ui.update {
                it.copy(
                    liveRunning = false,
                    errorMessage = (if (useCamera) "相机分析帧失败：" else "视频模拟失败：") +
                        (e.message ?: e::class.java.simpleName)
                )
            }
        }
    }

    fun startCapture() {
        val current = _ui.value
        val project = current.project
        if (project == null) {
            _ui.update { it.copy(captureError = "请先确定拍摄目标") }
            return
        }
        if (!current.cameraReady) {
            _ui.update { it.copy(captureError = "相机未授权或未就绪，当前为模拟画面，无法拍摄") }
            return
        }
        if (current.captureRecording) return
        val state = engine.state.value
        val shotId = state.shotId
        val sceneId = state.sceneId
        if (shotId == null || sceneId == null) {
            _ui.update { it.copy(captureError = "没有当前镜头") }
            return
        }
        if (state.phase != DirectorPhase.POSITIONING &&
            state.phase != DirectorPhase.READY_TO_CAPTURE
        ) {
            _ui.update { it.copy(captureError = "当前阶段不能拍摄") }
            return
        }
        if (current.interaction.state != InputInteractionState.COLLAPSED) {
            collapseInput()
        }
        if (engine.state.value.phase == DirectorPhase.POSITIONING) {
            engine.onEvent(DirectorEvent.TargetReached("camera-2d"))
        }
        engine.onEvent(DirectorEvent.StartCapture)
        if (engine.state.value.phase != DirectorPhase.CAPTURING) {
            _ui.update {
                it.copy(captureError = engine.state.value.lastError ?: "无法开始拍摄")
            }
            return
        }
        if (current.cameraControls.captureMode == CameraCaptureMode.PHOTO) {
            startPhotoCapture(project, sceneId, shotId)
            return
        }
        val takeId = "take-${UUID.randomUUID()}"
        val mediaDir = File(context.filesDir, "projects/${project.id}/media").apply { mkdirs() }
        val outputFile = File(mediaDir, "$takeId.mp4")
        val withAudio = current.audioPermissionGranted && container.cameraController.hasAudioPermission()
        val started = container.cameraController.startRecording(
            outputFile = outputFile,
            withAudio = withAudio
        ) { success, message ->
            viewModelScope.launch(Dispatchers.Main) {
                onRecordingFinalized(
                    takeId = takeId,
                    file = outputFile,
                    projectId = project.id,
                    sceneId = sceneId,
                    shotId = shotId,
                    planVersion = project.planVersion,
                    withAudio = withAudio,
                    success = success,
                    message = message
                )
            }
        }
        if (!started) {
            engine.onEvent(DirectorEvent.CaptureFailed("无法启动录像"))
            _ui.update { it.copy(captureError = "无法启动录像") }
            runCatching { outputFile.delete() }
            return
        }
        captureStartMonoNs = System.nanoTime()
        captureStartWallMs = System.currentTimeMillis()
        _ui.update {
            it.copy(
                captureRecording = true,
                recordingStartedAtMs = captureStartWallMs,
                captureError = null,
                statusMessage = "正在录制…"
            )
        }
    }

    fun stopCapture() {
        if (!_ui.value.captureRecording) return
        container.cameraController.stopRecording()
    }

    private fun startPhotoCapture(project: Project, sceneId: String, shotId: String) {
        val takeId = "take-${UUID.randomUUID()}"
        val mediaDir = File(context.filesDir, "projects/${project.id}/media").apply { mkdirs() }
        val outputFile = File(mediaDir, "$takeId.jpg")
        _ui.update { it.copy(captureError = null, statusMessage = "正在拍照…") }
        val started = container.cameraController.takePhoto(outputFile) { success, message ->
            viewModelScope.launch(Dispatchers.Main) {
                onPhotoFinalized(
                    takeId = takeId,
                    file = outputFile,
                    projectId = project.id,
                    sceneId = sceneId,
                    shotId = shotId,
                    planVersion = project.planVersion,
                    success = success,
                    message = message
                )
            }
        }
        if (!started) {
            engine.onEvent(DirectorEvent.CaptureFailed("无法拍照"))
            _ui.update { it.copy(captureError = "无法拍照：相机未就绪或正在拍摄") }
            runCatching { outputFile.delete() }
        }
    }

    private suspend fun onPhotoFinalized(
        takeId: String,
        file: File,
        projectId: String,
        sceneId: String,
        shotId: String,
        planVersion: Int,
        success: Boolean,
        message: String?
    ) {
        if (!success) {
            engine.onEvent(DirectorEvent.CaptureFailed(message ?: "拍照失败"))
            _ui.update { it.copy(captureError = "拍照失败：${message ?: "未知错误"}") }
            runCatching { file.delete() }
            return
        }
        val now = System.currentTimeMillis()
        val take = Take(
            id = takeId,
            projectId = projectId,
            sceneId = sceneId,
            shotId = shotId,
            planVersion = planVersion,
            assetUri = "projects/$projectId/media/$takeId.jpg",
            mediaType = ShotMediaType.PHOTO,
            durationMs = null,
            recordedAt = now,
            capture = CaptureMeta(
                cameraMode = CameraMode.CAMERA_2D,
                hasAudio = false
            ),
            status = TakeStatus.PENDING_REVIEW
        )
        try {
            withContext(Dispatchers.IO) { store.saveTake(take) }
            val project = _ui.value.project ?: return
            val takes = _ui.value.takes + take
            val coverage = computeCoverage(project, takes)
            engine.bindCoverage(coverage)
            engine.onEvent(DirectorEvent.CaptureCompleted(take.id))
            _ui.update {
                it.copy(
                    takes = takes,
                    coverage = coverage,
                    reviewTake = take,
                    reviewVideoPath = file.absolutePath,
                    captureError = null,
                    statusMessage = "照片已拍摄，等待审核"
                )
            }
        } catch (e: Exception) {
            engine.onEvent(DirectorEvent.CaptureFailed("保存失败：${e.message}"))
            _ui.update {
                it.copy(captureError = "保存失败：${e.message ?: e::class.java.simpleName}")
            }
        }
    }

    private suspend fun onRecordingFinalized(
        takeId: String,
        file: File,
        projectId: String,
        sceneId: String,
        shotId: String,
        planVersion: Int,
        withAudio: Boolean,
        success: Boolean,
        message: String?
    ) {
        _ui.update { it.copy(captureRecording = false, recordingStartedAtMs = null) }
        if (!success) {
            engine.onEvent(DirectorEvent.CaptureFailed(message ?: "录制失败"))
            _ui.update { it.copy(captureError = "录制失败：${message ?: "未知错误"}") }
            runCatching { file.delete() }
            return
        }
        val endMonoNs = System.nanoTime()
        val durationMs = ((endMonoNs - captureStartMonoNs) / 1_000_000L).coerceAtLeast(0L)
        val take = Take(
            id = takeId,
            projectId = projectId,
            sceneId = sceneId,
            shotId = shotId,
            planVersion = planVersion,
            assetUri = "projects/$projectId/media/$takeId.mp4",
            mediaType = ShotMediaType.VIDEO,
            durationMs = durationMs,
            recordedAt = System.currentTimeMillis(),
            capture = CaptureMeta(
                cameraMode = CameraMode.CAMERA_2D,
                hasAudio = withAudio,
                startMonotonicNs = captureStartMonoNs,
                endMonotonicNs = endMonoNs
            ),
            status = TakeStatus.PENDING_REVIEW
        )
        try {
            withContext(Dispatchers.IO) { store.saveTake(take) }
            val project = _ui.value.project ?: return
            val takes = _ui.value.takes + take
            val coverage = computeCoverage(project, takes)
            engine.bindCoverage(coverage)
            engine.onEvent(DirectorEvent.CaptureCompleted(take.id))
            _ui.update {
                it.copy(
                    takes = takes,
                    coverage = coverage,
                    reviewTake = take,
                    reviewVideoPath = file.absolutePath,
                    captureError = null,
                    statusMessage = "录制完成，等待审核"
                )
            }
        } catch (e: Exception) {
            engine.onEvent(DirectorEvent.CaptureFailed("保存失败：${e.message}"))
            _ui.update {
                it.copy(captureError = "保存失败：${e.message ?: e::class.java.simpleName}")
            }
        }
    }

    fun acceptTake() {
        val take = _ui.value.reviewTake ?: return
        val project = _ui.value.project ?: return
        viewModelScope.launch {
            try {
                val updated = take.copy(status = TakeStatus.ACCEPTED)
                withContext(Dispatchers.IO) { store.saveTake(updated) }
                val takes = _ui.value.takes.map { if (it.id == updated.id) updated else it }
                val coverage = computeCoverage(project, takes)
                val timeline = RoughCutPlanner.buildTimeline(project, takes)
                val gaps = RoughCutPlanner.analyzeStoryGaps(project, timeline)
                val snapshot = _ui.value
                snapshot.currentShot?.shot?.let { acceptedShot ->
                    lastAcceptedFingerprint = ContinuityGuard.extractFingerprint(
                        shotId = acceptedShot.id,
                        shotType = acceptedShot.shotType,
                        metrics = snapshot.localMetrics,
                        composition = snapshot.composition,
                        imu = snapshot.imuAttitude
                    )
                }
                engine.bindCoverage(coverage)
                engine.onEvent(DirectorEvent.TakeAccepted(updated.id))
                _ui.update {
                    it.copy(
                        takes = takes,
                        coverage = coverage,
                        roughCutTimeline = timeline,
                        storyGaps = gaps,
                        reviewTake = null,
                        reviewVideoPath = null,
                        statusMessage = "Take 已接受"
                    )
                }
                advanceAfterShotAccepted(project, coverage)
            } catch (e: Exception) {
                _ui.update {
                    it.copy(captureError = "接受失败：${e.message ?: e::class.java.simpleName}")
                }
            }
        }
    }

    fun moveRoughCutClip(clipId: String, delta: Int) {
        val project = _ui.value.project ?: return
        val current = _ui.value.roughCutTimeline ?: return
        val updated = RoughCutPlanner.moveClip(current, clipId, delta)
        _ui.update {
            it.copy(
                roughCutTimeline = updated,
                storyGaps = RoughCutPlanner.analyzeStoryGaps(project, updated)
            )
        }
    }

    fun toggleRoughCutClip(clipId: String, included: Boolean) {
        val project = _ui.value.project ?: return
        val current = _ui.value.roughCutTimeline ?: return
        val updated = RoughCutPlanner.setClipIncluded(current, clipId, included)
        _ui.update {
            it.copy(
                roughCutTimeline = updated,
                storyGaps = RoughCutPlanner.analyzeStoryGaps(project, updated)
            )
        }
    }

    fun setRoughCutBgm(uriString: String?) {
        val label = uriString?.let { str ->
            val uri = runCatching { android.net.Uri.parse(str) }.getOrNull()
            uri?.lastPathSegment?.substringAfterLast('/')?.take(28) ?: "已选配乐"
        }
        _ui.update {
            it.copy(
                roughCutBgmUri = uriString,
                roughCutBgmLabel = label,
                roughCutMessage = if (label != null) "已选配乐：$label（合成粗剪时自动混入）" else "已清除配乐"
            )
        }
    }

    fun assembleRoughCut() {
        val project = _ui.value.project ?: return
        val timeline = _ui.value.roughCutTimeline
            ?: RoughCutPlanner.buildTimeline(project, _ui.value.takes)
        val bgmUri = _ui.value.roughCutBgmUri
        if (_ui.value.roughCutBusy) return
        viewModelScope.launch {
            _ui.update { it.copy(roughCutBusy = true, roughCutMessage = "正在按镜头计划合成粗剪成片…") }
            try {
                val result = withContext(Dispatchers.IO) {
                    container.roughCutAssembler.assemble(timeline, bgmContentUri = bgmUri)
                }
                _ui.update {
                    it.copy(
                        roughCutBusy = false,
                        roughCutMessage = result.summary(),
                        lastRoughCutPath = if (result.success) result.outputPath else it.lastRoughCutPath
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(
                        roughCutBusy = false,
                        roughCutMessage = "粗剪合成失败：${e.message ?: e::class.java.simpleName}"
                    )
                }
            }
        }
    }

    fun importGalleryVideos(uris: List<String>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _ui.update { it.copy(roughCutMessage = "正在从相册导入 ${uris.size} 段素材并分析叙事缺口…") }
            try {
                val existingProject = _ui.value.project
                val now = System.currentTimeMillis()
                val baseProject = existingProject ?: Project(
                    id = "project-${UUID.randomUUID()}",
                    title = "相册素材补拍项目",
                    brief = "基于已有相册素材反推叙事缺口并补拍成片",
                    goal = "将导入素材与现场补拍镜头合成完整短片",
                    targetDurationSec = 25,
                    planVersion = 1,
                    createdAt = now,
                    updatedAt = now,
                    scenes = listOf(
                        Scene(
                            id = "scene-imported-1",
                            projectId = "",
                            order = 1,
                            title = "主场景",
                            shots = emptyList()
                        )
                    )
                ).let { p ->
                    p.copy(scenes = p.scenes.map { s -> s.copy(projectId = p.id) })
                }

                val targetScene = baseProject.scenes.first()
                val newShots = targetScene.shots.toMutableList()
                val importedTakes = mutableListOf<Take>()
                var importedCount = 0

                withContext(Dispatchers.IO) {
                    for (uriStr in uris) {
                        val imported = container.galleryImporter.importVideo(baseProject.id, uriStr) ?: continue
                        val shotId = "shot-imp-${UUID.randomUUID().toString().take(8)}"
                        newShots += Shot(
                            id = shotId,
                            sceneId = targetScene.id,
                            order = newShots.size + 1,
                            title = "导入：${imported.displayName.take(18)}",
                            mediaType = ShotMediaType.VIDEO,
                            required = true,
                            shotType = ShotType.MEDIUM,
                            angle = ShotAngle.EYE_LEVEL
                        )
                        importedTakes += container.galleryImporter.toAcceptedTake(
                            projectId = baseProject.id,
                            planVersion = baseProject.planVersion + if (existingProject != null) 1 else 0,
                            sceneId = targetScene.id,
                            shotId = shotId,
                            imported = imported,
                            nowMs = now + importedCount
                        )
                        importedCount += 1
                    }
                }

                if (importedCount == 0) {
                    _ui.update { it.copy(roughCutMessage = "未能读取所选相册视频，请重试") }
                    return@launch
                }

                val updatedProject = baseProject.copy(
                    planVersion = baseProject.planVersion + if (existingProject != null) 1 else 0,
                    updatedAt = System.currentTimeMillis(),
                    scenes = baseProject.scenes.mapIndexed { idx, s ->
                        if (idx == 0) s.copy(shots = newShots) else s
                    }
                )
                val allTakes = _ui.value.takes + importedTakes
                withContext(Dispatchers.IO) {
                    store.save(updatedProject)
                    store.saveSnapshot(updatedProject)
                    importedTakes.forEach { store.saveTake(it) }
                }

                val coverage = computeCoverage(updatedProject, allTakes)
                val timeline = RoughCutPlanner.buildTimeline(updatedProject, allTakes)
                val gaps = RoughCutPlanner.analyzeStoryGaps(updatedProject, timeline)
                val items = updatedProject.toShotItems()

                engine.bindPlan(updatedProject)
                engine.bindCoverage(coverage)
                if (existingProject == null) {
                    engine.startLive()
                }
                _ui.update {
                    it.copy(
                        project = updatedProject,
                        shots = items,
                        currentShot = items.firstOrNull { s -> s.shot.id == engine.state.value.shotId } ?: items.lastOrNull(),
                        takes = allTakes,
                        coverage = coverage,
                        roughCutTimeline = timeline,
                        storyGaps = gaps,
                        planSourceLabel = if (existingProject == null) "相册素材导入计划" else it.planSourceLabel,
                        roughCutMessage = "已导入 $importedCount 段相册视频，检测到 ${gaps.size} 项叙事缺口"
                    )
                }
                refreshProjectsInternal()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.update {
                    it.copy(roughCutMessage = "导入失败：${e.message ?: e::class.java.simpleName}")
                }
            }
        }
    }

    fun addShotFromStoryGap(gap: StoryGapSuggestion) {
        val project = _ui.value.project ?: return
        val currentShotId = _ui.value.currentShot?.shot?.id
        val updatedBase = PlanEditor.addShot(
            project = project,
            afterShotId = currentShotId,
            title = gap.title
        )
        val addedShot = updatedBase.scenes.flatMap { it.shots }
            .firstOrNull { s -> project.scenes.flatMap { it.shots }.none { it.id == s.id } }
        val updated = if (addedShot != null) {
            updatedBase.copy(
                scenes = updatedBase.scenes.map { scene ->
                    scene.copy(
                        shots = scene.shots.map { shot ->
                            if (shot.id == addedShot.id) {
                                shot.copy(
                                    shotType = gap.recommendedShotType,
                                    purpose = gap.reason
                                )
                            } else {
                                shot
                            }
                        }
                    )
                }
            )
        } else {
            updatedBase
        }
        viewModelScope.launch {
            applyEditedProject(updated, "已追加补拍镜头：${gap.title}")
            addedShot?.let { retakeShotFromRoughCut(it.id) }
        }
    }

    fun selectSpatialCandidate(candidateId: String) {
        container.spatialEngine.selectCandidate(candidateId)
        _ui.update { it.copy(statusMessage = "已切换推荐机位：$candidateId") }
    }

    fun rejectSpatialCandidate() {
        container.spatialEngine.rejectActiveCandidate()
        _ui.update { it.copy(statusMessage = "已跳过当前推荐机位") }
    }

    fun retakeShotFromRoughCut(shotId: String) {
        if (_ui.value.project == null) return
        val target = _ui.value.shots.firstOrNull { it.shot.id == shotId } ?: return
        analysisGate.reset()
        coordinator?.onContextChanged()
        engine.switchLiveShot(shotId)
        _ui.update {
            it.copy(
                currentShot = target,
                statusMessage = "已定向返回补拍：${target.shot.title}"
            )
        }
        if (!_ui.value.liveRunning) {
            startAnalysis()
        }
    }

    private fun advanceAfterShotAccepted(project: Project, coverage: CoverageReport) {
        if (engine.state.value.phase != DirectorPhase.SHOT_COMPLETED) return
        if (coverage.missingRequiredShotIds.isEmpty()) {
            engine.onEvent(DirectorEvent.AllRequiredShotsDone)
            _ui.update { it.copy(statusMessage = "全部必需镜头已覆盖，进入项目审查") }
            return
        }
        val nextId = coverage.missingRequiredShotIds.first()
        val nextScene = project.scenes.firstNotNullOfOrNull { scene ->
            scene.shots.firstOrNull { it.id == nextId }?.let { scene to it }
        } ?: return
        coordinator?.onContextChanged()
        engine.onEvent(DirectorEvent.NextShotResolved(nextScene.first.id, nextScene.second.id))
        lastSpokenAdvice = null
        lastSpokenAtMs = 0L
        _ui.update { it.copy(statusMessage = "进入下一镜头：${nextScene.second.title}") }
    }

    fun retakeTake() {
        reviewReject(TakeStatus.NEEDS_RETAKE, DirectorEvent.RetakeRequested, "已要求重拍")
    }

    fun rejectTake() {
        reviewReject(TakeStatus.REJECTED, DirectorEvent.TakeRejected, "已拒绝该 Take")
    }

    private fun reviewReject(status: TakeStatus, event: DirectorEvent, message: String) {
        val take = _ui.value.reviewTake ?: return
        val project = _ui.value.project ?: return
        viewModelScope.launch {
            try {
                val updated = take.copy(status = status)
                withContext(Dispatchers.IO) { store.saveTake(updated) }
                val takes = _ui.value.takes.map { if (it.id == updated.id) updated else it }
                val coverage = computeCoverage(project, takes)
                engine.bindCoverage(coverage)
                engine.onEvent(event)
                _ui.update {
                    it.copy(
                        takes = takes,
                        coverage = coverage,
                        reviewTake = null,
                        reviewVideoPath = null,
                        statusMessage = message
                    )
                }
            } catch (e: Exception) {
                _ui.update {
                    it.copy(captureError = "更新失败：${e.message ?: e::class.java.simpleName}")
                }
            }
        }
    }

    fun finishProject() {
        val project = _ui.value.project ?: return
        engine.onEvent(DirectorEvent.FinishProject)
        if (engine.state.value.phase == DirectorPhase.COMPLETED) {
            val updated = project.copy(
                status = com.scenecue.domain.model.ProjectStatus.COMPLETED,
                updatedAt = System.currentTimeMillis()
            )
            viewModelScope.launch {
                runCatching {
                    withContext(Dispatchers.IO) { store.saveSnapshot(updated) }
                }
                _ui.update {
                    it.copy(
                        project = updated,
                        statusMessage = "项目已完成"
                    )
                }
            }
        } else {
            _ui.update {
                it.copy(statusMessage = engine.state.value.lastError ?: "尚不能完成项目")
            }
        }
    }

    fun stopAnalysis() {
        if (_ui.value.interaction.state != InputInteractionState.COLLAPSED) {
            collapseInput()
        }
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
        if (_ui.value.interaction.state != InputInteractionState.COLLAPSED) {
            collapseInput()
        }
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
            lastSpokenAdvice = null
            lastSpokenAtMs = 0L
        }
    }

    /** Clear the current local project (including its takes) and return to the fresh camera screen. */
    fun clearProject() {
        val current = _ui.value
        if (current.captureRecording) {
            container.cameraController.stopRecording()
        }
        if (current.interaction.state != InputInteractionState.COLLAPSED) {
            collapseInput()
        }
        closeSession()
        playbackToken += 1
        stopVoiceJob()
        cancelDialogueWork()
        beatJob?.cancel()
        beatJob = null
        beatSyncDirector.reset()
        analysisGate.reset()
        lastAcceptedFingerprint = null
        container.voiceOutput.stop()
        val projectId = current.project?.id
        engine.reset()
        frameCache.clear()
        dialogueHistory.clear()
        overrides = emptyList()
        _ui.update {
            it.copy(
                project = null,
                shots = emptyList(),
                currentShot = null,
                takes = emptyList(),
                coverage = null,
                reviewTake = null,
                reviewVideoPath = null,
                previewFrame = null,
                analysisFrame = null,
                localMetrics = null,
                liveRunning = false,
                captureRecording = false,
                recordingStartedAtMs = null,
                captureError = null,
                dialogueTurns = emptyList(),
                dialogueInput = "",
                dialogueSending = false,
                dialogueError = null,
                voiceRecognitionText = null,
                planSourceLabel = null,
                subjects2D = emptyList(),
                composition = null,
                selectedSubjectId = null,
                roughCutTimeline = null,
                storyGaps = emptyList(),
                roughCutBusy = false,
                roughCutMessage = null,
                continuityReport = null,
                microCue = null,
                beatSync = BeatSyncState(enabled = false, preset = it.beatSync.preset),
                exportMessage = null,
                statusMessage = "已清除当前项目，请输入新的拍摄目标",
                errorMessage = null
            )
        }
        if (projectId != null) {
            viewModelScope.launch {
                runCatching {
                    withContext(Dispatchers.IO) { store.deleteProject(projectId) }
                }
            }
        }
    }

    fun openSettings() {
        _ui.update {
            it.copy(
                showSettings = true,
                settings = settingsStore.load(),
                apiTesting = false,
                apiTestMessage = null
            )
        }
    }

    fun closeSettings() {
        _ui.update { it.copy(showSettings = false, apiTesting = false) }
    }

    fun saveSettings(
        baseUrl: String,
        model: String,
        planningModel: String = "",
        apiKeyInput: String,
        useMock: Boolean
    ) {
        val existing = settingsStore.load()
        val merged = LiveSettings(
            baseUrl = baseUrl.trim().ifBlank { LiveSettings.DEFAULT_BASE_URL },
            model = model.trim().ifBlank { LiveSettings.DEFAULT_MODEL },
            planningModel = planningModel.trim(),
            apiKey = apiKeyInput.trim().ifBlank { existing.apiKey },
            useMock = useMock
        )
        settingsStore.save(merged)
        _ui.update {
            it.copy(
                settings = merged,
                showSettings = false,
                apiTesting = false,
                apiTestMessage = null,
                dialogueProviderIsMock = merged.isMockEffective
            )
        }
        applyProviderSettings(merged)
    }

    fun clearApiKey() {
        val existing = settingsStore.load()
        val cleared = existing.copy(apiKey = "", useMock = true)
        settingsStore.save(cleared)
        _ui.update {
            it.copy(
                settings = cleared,
                apiTestMessage = null,
                apiTesting = false,
                dialogueProviderIsMock = true
            )
        }
        applyProviderSettings(cleared)
    }

    /** Test direct API connectivity using the current dialog values (existing key if input is blank). */
    fun testApiConnection(baseUrl: String, model: String, apiKeyInput: String, useMock: Boolean) {
        if (_ui.value.apiTesting) return
        val existing = settingsStore.load()
        val merged = LiveSettings(
            baseUrl = baseUrl.trim().ifBlank { LiveSettings.DEFAULT_BASE_URL },
            model = model.trim().ifBlank { LiveSettings.DEFAULT_MODEL },
            apiKey = apiKeyInput.trim().ifBlank { existing.apiKey },
            useMock = useMock
        )
        if (merged.isMockEffective) {
            _ui.update {
                it.copy(apiTestMessage = "当前为离线模拟或未配置 API Key，不会调用真实 API。")
            }
            return
        }
        _ui.update { it.copy(apiTesting = true, apiTestMessage = "正在测试连接…") }
        viewModelScope.launch {
            val startedAt = System.currentTimeMillis()
            val provider = container.createDialogueProvider(merged)
            val outcome = try {
                provider.reply(
                    DialogueRequest(
                        project = null,
                        sceneTitle = null,
                        shot = null,
                        latestAnalysis = null,
                        localMetricsSummary = null,
                        history = emptyList(),
                        userText = "连接测试：请只回复 OK"
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DialogueOutcome.Failure(
                    DialogueErrorCode.UNKNOWN,
                    e.message ?: e::class.java.simpleName
                )
            }
            val elapsedMs = System.currentTimeMillis() - startedAt
            val message = when (outcome) {
                is DialogueOutcome.Success ->
                    "连接成功（${elapsedMs}ms）：${outcome.reply.take(40)}"
                is DialogueOutcome.Failure ->
                    "连接失败（${outcome.code}，${elapsedMs}ms）：${outcome.message.take(80)}"
            }
            _ui.update { it.copy(apiTesting = false, apiTestMessage = message) }
        }
    }

    private fun applyProviderSettings(updated: LiveSettings) {
        if (_ui.value.liveRunning && _ui.value.project != null) {
            restartLiveSessionWithNewSettings(updated)
        } else {
            _ui.update { current ->
                current.copy(
                    settings = updated,
                    activeProviderIsMock = updated.isMockEffective,
                    activeProviderLabel = providerLabel(updated)
                )
            }
        }
    }

    private fun restartLiveSessionWithNewSettings(settings: LiveSettings) {
        val project = _ui.value.project ?: return
        closeSession()
        metricsExtractor.reset()
        val provider = container.createLiveProvider(settings)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val newCoordinator = container.createLiveCoordinator(provider, engine, scope)
        coordinator = newCoordinator
        coordinatorScope = scope
        _ui.update {
            it.copy(
                settings = settings,
                activeProviderIsMock = settings.isMockEffective,
                activeProviderLabel = providerLabel(settings),
                previewFrame = null,
                localMetrics = null,
                errorMessage = null,
                statusMessage = if (settings.isMockEffective) {
                    "已切换为离线模拟 Provider（Mock）"
                } else {
                    "已切换为真实 API（${settings.model}）"
                }
            )
        }
        frameJob = viewModelScope.launch {
            collectFrames(project, newCoordinator)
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
        val guidance = _ui.value.spatialGuidance
        val spatialSummary = guidance.navigation?.primaryActionText
            ?.takeIf { it.isNotBlank() }
            ?.let { action ->
                val candidate = guidance.activeCandidate
                buildString {
                    append("phase=${guidance.phase.name}; action=$action")
                    if (candidate != null) {
                        append("; candidate=${candidate.candidateId}")
                        append("; score=${"%.2f".format(candidate.score)}")
                        append("; visibility=${(candidate.visibility * 100).toInt()}%")
                    }
                }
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
            localMetricsSummary = metrics?.toSummary(),
            lockedStepInstruction = _ui.value.directorAdvice,
            spatialGuidanceSummary = spatialSummary,
            deviceOrientation = currentOrientation()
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
        if (_ui.value.captureRecording) {
            container.cameraController.stopRecording()
        }
        if (_ui.value.interaction.state != InputInteractionState.COLLAPSED) {
            collapseInput()
        }
        closeSession()
        engine.stopLive()
        playbackToken += 1
        stopVoiceJob()
        cancelDialogueWork()
        beatJob?.cancel()
        beatJob = null
        container.voiceOutput.stop()
        container.cameraController.detach()
        runCatching { imuSensor.stop() }
        runCatching { subjectDetector.close() }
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
        private const val MAX_DIALOGUE_TURNS = 60
        private const val PROACTIVE_ADVICE_MIN_INTERVAL_MS = 3_000L
    }
}
