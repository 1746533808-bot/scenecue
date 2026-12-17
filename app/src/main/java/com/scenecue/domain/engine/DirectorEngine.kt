package com.scenecue.domain.engine

import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveAnalysisSink
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.Project
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Single coordinator for the G1 Live flow. All state transitions go through the pure
 * [PhaseReducer]; the engine only holds the current plan, serializes event application and
 * dispatches reducer-requested side effects.
 */
class DirectorEngine(
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val reducer: PhaseReducer = PhaseReducer,
    private val effectHandler: suspend (DirectorEffect) -> Unit = {}
) : LiveAnalysisSink {

    private val lock = Any()
    private val _state = MutableStateFlow(DirectorState())
    val state: StateFlow<DirectorState> = _state.asStateFlow()
    private var plan: Project? = null
    private var coverage: CoverageReport? = null

    fun bindPlan(project: Project) {
        synchronized(lock) {
            plan = project
        }
    }

    fun bindCoverage(report: CoverageReport?) {
        synchronized(lock) {
            coverage = report
        }
    }

    fun reset() {
        synchronized(lock) {
            plan = null
            coverage = null
            _state.value = DirectorState()
        }
    }

    fun onEvent(event: DirectorEvent) {
        val effects: List<DirectorEffect>
        synchronized(lock) {
            val transition = reducer.reduce(
                state = _state.value,
                event = event,
                context = DirectorContext(plan = plan, coverage = coverage)
            )
            _state.value = transition.state
            effects = transition.effects
        }
        dispatchEffects(effects)
    }

    /**
     * G1 Live entry: start from a clean state and run PLANNING -> SCOUTING -> POSITIONING
     * with RuntimeMode.CAMERA_2D via the existing reducer path.
     */
    fun startLive() {
        var effects: List<DirectorEffect> = emptyList()
        synchronized(lock) {
            val project = plan
            if (project == null) {
                _state.value = _state.value.copy(lastError = "No project plan bound")
            } else {
                val context = DirectorContext(plan = project)
                val confirmed = reducer.reduce(
                    state = DirectorState(),
                    event = DirectorEvent.PlanConfirmed,
                    context = context
                )
                if (confirmed.accepted) {
                    val live = reducer.reduce(
                        state = confirmed.state,
                        event = DirectorEvent.Use2D,
                        context = context
                    )
                    _state.value = if (live.accepted) live.state else confirmed.state
                    effects = confirmed.effects + live.effects
                } else {
                    _state.value = confirmed.state
                    effects = confirmed.effects
                }
            }
        }
        dispatchEffects(effects)
    }

    fun switchLiveShot(shotId: String) {
        onEvent(DirectorEvent.SwitchLiveShot(shotId))
    }

    fun stopLive() {
        onEvent(DirectorEvent.StopLive)
    }

    fun enterAr3D() {
        onEvent(DirectorEvent.EnterAr3D)
    }

    fun enter2DFineTune(reason: String? = null) {
        onEvent(DirectorEvent.Enter2DFineTune(reason))
    }

    fun enterDialogueMode() {
        onEvent(DirectorEvent.EnterDialogueMode)
    }

    fun exitDialogueMode() {
        onEvent(DirectorEvent.ExitDialogueMode)
    }

    fun setDirectorModeEnabled(enabled: Boolean) {
        onEvent(DirectorEvent.SetDirectorModeEnabled(enabled))
    }

    override fun onLiveAnalysisStarted(context: LiveShotContext, providerId: String) {
        onEvent(DirectorEvent.LiveAnalysisStarted(context, providerId))
    }

    fun onLiveAnalysisStarted(context: LiveShotContext) {
        onEvent(DirectorEvent.LiveAnalysisStarted(context))
    }

    override fun onLiveAnalysisSucceeded(
        context: LiveShotContext,
        analysis: LiveAnalysis,
        providerId: String
    ) {
        onEvent(DirectorEvent.LiveAnalysisSucceeded(context, analysis, providerId))
    }

    fun onLiveAnalysisSucceeded(context: LiveShotContext, analysis: LiveAnalysis) {
        onEvent(DirectorEvent.LiveAnalysisSucceeded(context, analysis))
    }

    override fun onLiveAnalysisFailed(
        context: LiveShotContext,
        code: String,
        message: String,
        providerId: String
    ) {
        onEvent(DirectorEvent.LiveAnalysisFailed(context, code, message, providerId))
    }

    fun onLiveAnalysisFailed(context: LiveShotContext, code: String, message: String) {
        onEvent(DirectorEvent.LiveAnalysisFailed(context, code, message))
    }

    private fun dispatchEffects(effects: List<DirectorEffect>) {
        if (effects.isEmpty()) return
        scope.launch {
            effects.forEach { effect ->
                runCatching { effectHandler(effect) }
            }
        }
    }
}
