package com.scenecue.ui.live

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.scenecue.AppContainer
import com.scenecue.data.live.LiveSettings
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
import kotlinx.coroutines.delay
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
    private var voiceTimerJob: Job? = null
    private var voiceTimeoutJob: Job? = null
    private var playbackToken = 0L
    private var voiceAutoStartedByDirector = false
    private var lastSpokenAdvice: String? = null
    private var lastSpokenAtMs = 0L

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
    }

    fun onTaskTextChange(text: String) {
        _ui.update { it.copy(taskText = text) }
    }

    fun generatePlan() {
        if (_ui.value.generatingPlan) return
        val text = _ui.value.taskText.trim().ifBlank { "拍一段 30 秒校园演出短片" }
        if (_ui.value.interaction.state != InputInteractionState.COLLAPSED) {
            collapseInput()
        }
        closeSession()
        frameCache.clear()
        metricsExtractor.reset()
        dialogueHistory.clear()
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

    fun openTextInput() {
        val current = _ui.value.interaction
        val switchingFromOtherChannel = current.channel == InputChannel.VOICE
        playbackToken += 1
        cancelVoiceSimulation()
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
        val current = _ui.value.interaction
        val switchingFromOtherChannel = current.channel == InputChannel.TEXT
        playbackToken += 1
        cancelVoiceSimulation()
        cancelDialogueWork()
        container.voiceOutput.stop()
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
    }

    fun collapseInput() {
        if (_ui.value.interaction.state == InputInteractionState.COLLAPSED) return
        playbackToken += 1
        cancelVoiceSimulation()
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
            if (_ui.value.interaction.state == InputInteractionState.COLLAPSED &&
                (director.phase == DirectorPhase.POSITIONING ||
                    director.phase == DirectorPhase.READY_TO_CAPTURE)
            ) {
                openVoiceInput()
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
                appendDialogueTurn(DialogueRole.DIRECTOR, result.reply)
                _ui.update { it.copy(dialogueSending = false, dialogueError = result.error) }
                speakReply(result.reply)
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

    /** Prototype-only simulated voice turn (used until a real ASR backend is wired). */
    fun startSimulatedVoiceTurn() {
        val interaction = _ui.value.interaction
        if (interaction.channel != InputChannel.VOICE) return
        val allowed = interaction.state == InputInteractionState.VOICE_EXPANDED ||
            interaction.state == InputInteractionState.VOICE_LISTENING ||
            interaction.state == InputInteractionState.AI_RESPONDING
        if (!allowed) return
        playbackToken += 1
        cancelVoiceSimulation()
        cancelDialogueWork()
        container.voiceOutput.stop()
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
        voiceTimerJob = viewModelScope.launch {
            delay(VOICE_PROTOTYPE_LISTEN_MS)
            beginVoiceProcessing()
        }
    }

    fun finishVoiceListening() {
        val interaction = _ui.value.interaction
        if (interaction.channel != InputChannel.VOICE ||
            interaction.state != InputInteractionState.VOICE_LISTENING
        ) {
            return
        }
        voiceTimerJob?.cancel()
        voiceTimerJob = null
        beginVoiceProcessing()
    }

    private fun beginVoiceProcessing() {
        val interaction = _ui.value.interaction
        if (interaction.channel != InputChannel.VOICE ||
            interaction.state != InputInteractionState.VOICE_LISTENING
        ) {
            return
        }
        _ui.update {
            it.copy(
                interaction = InputInteractionReducer.reduce(
                    it.interaction,
                    InputInteractionEvent.VOICE_SPEECH_END
                ),
                dialogueSending = true,
                dialogueError = null
            )
        }
        dialogueJob?.cancel()
        dialogueJob = viewModelScope.launch {
            try {
                delay(VOICE_PROTOTYPE_PROCESS_MS)
                val now = _ui.value.interaction
                if (now.channel != InputChannel.VOICE ||
                    now.state != InputInteractionState.VOICE_PROCESSING
                ) {
                    return@launch
                }
                val utterance = if (_ui.value.project == null) {
                    "拍一段 30 秒校园演出短片"
                } else {
                    "现在画面怎么样"
                }
                _ui.update {
                    it.copy(
                        voiceRecognitionText = utterance,
                        interaction = InputInteractionReducer.reduce(
                            it.interaction,
                            InputInteractionEvent.VOICE_RECOGNIZED
                        )
                    )
                }
                val historySnapshot = dialogueHistory.toList()
                appendDialogueTurn(DialogueRole.USER, "（语音）$utterance")
                val result = processDialogue(utterance, historySnapshot)
                val after = _ui.value.interaction
                if (after.channel != InputChannel.VOICE ||
                    after.state != InputInteractionState.AI_RESPONDING
                ) {
                    return@launch
                }
                appendDialogueTurn(DialogueRole.DIRECTOR, result.reply)
                _ui.update { it.copy(dialogueSending = false, dialogueError = result.error) }
                speakReply(result.reply)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val now = _ui.value.interaction
                if (now.channel != InputChannel.VOICE) return@launch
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
    }

    private fun cancelVoiceSimulation() {
        voiceTimerJob?.cancel()
        voiceTimerJob = null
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
        container.voiceOutput.speak(text) { onPlaybackFinished(token) }
        val estimatedMs = (2_000L + text.length * 150L).coerceAtMost(20_000L)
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

    private fun maybeProactiveAdvice(director: DirectorState) {
        if (!director.directorModeEnabled) return
        if (director.liveStatus != LiveStatus.READY) return
        val interaction = _ui.value.interaction
        if (interaction.channel != InputChannel.VOICE) return
        if (interaction.state != InputInteractionState.VOICE_EXPANDED &&
            interaction.state != InputInteractionState.VOICE_LISTENING
        ) {
            return
        }
        if (_ui.value.dialogueSending) return
        val analysis = director.liveAnalysis ?: return
        if (analysis.analysisStatus == AnalysisStatus.UNABLE ||
            analysis.analysisStatus == AnalysisStatus.LOW_CONFIDENCE ||
            analysis.confidence < 0.4f
        ) {
            return
        }
        val advice = analysis.directorDecision.instruction.trim()
        if (advice.isEmpty()) return
        if (advice == lastSpokenAdvice) return
        val now = System.currentTimeMillis()
        if (now - lastSpokenAtMs < PROACTIVE_ADVICE_MIN_INTERVAL_MS) return
        lastSpokenAdvice = advice
        lastSpokenAtMs = now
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
        val project = current.project ?: return createPlanFromDialogue(text)
        val settings = settingsStore.load()
        _ui.update { it.copy(dialogueProviderIsMock = settings.isMockEffective) }
        return when (DialogueIntentRouter.route(text)) {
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
                    userText = text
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

    private suspend fun createPlanFromDialogue(text: String): DialogueReply {
        closeSession()
        frameCache.clear()
        metricsExtractor.reset()
        val project = planService.createPlan(
            CreativeIntent(text = text, targetDurationSec = 30)
        )
        withContext(Dispatchers.IO) { store.saveSnapshot(project) }
        engine.bindPlan(project)
        engine.startLive()
        val items = project.toShotItems()
        val settings = settingsStore.load()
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
                statusMessage = "已生成模板计划（1 Scene · 3 必需 + 1 可选 Shot），并进入 2D Live 指导",
                errorMessage = null
            )
        }
        startAnalysis()
        if (_ui.value.interaction.state != InputInteractionState.COLLAPSED &&
            !engine.state.value.directorModeEnabled
        ) {
            engine.enterDialogueMode()
        }
        val firstShot = items.firstOrNull()?.shot?.title ?: "第一个镜头"
        return DialogueReply("计划已生成，当前「$firstShot」。")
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
        _ui.update { it.copy(dialogueProviderIsMock = merged.isMockEffective) }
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
        if (_ui.value.interaction.state != InputInteractionState.COLLAPSED) {
            collapseInput()
        }
        closeSession()
        engine.stopLive()
        playbackToken += 1
        cancelVoiceSimulation()
        cancelDialogueWork()
        container.voiceOutput.stop()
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
        private const val PROACTIVE_ADVICE_MIN_INTERVAL_MS = 15_000L
        private const val VOICE_PROTOTYPE_LISTEN_MS = 1_200L
        private const val VOICE_PROTOTYPE_PROCESS_MS = 600L
    }
}
