package com.scenecue

import com.scenecue.domain.engine.DirectingMode
import com.scenecue.domain.engine.DirectorContext
import com.scenecue.domain.engine.DirectorEngine
import com.scenecue.domain.engine.DirectorEvent
import com.scenecue.domain.engine.DirectorState
import com.scenecue.domain.engine.PhaseReducer
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.CurrentFrameAnalysis
import com.scenecue.domain.live.DirectorAction
import com.scenecue.domain.live.DirectorDecision
import com.scenecue.domain.live.GoalMatchStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.LiveStatus
import com.scenecue.domain.live.ObservedSubject
import com.scenecue.domain.live.ShotGoalMatch
import com.scenecue.domain.model.DirectorPhase
import com.scenecue.domain.model.RuntimeMode
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveDirectorTest {

    private val plan = TestFixtures.project()
    private val context = DirectorContext(plan = plan)

    private fun state(
        phase: DirectorPhase = DirectorPhase.POSITIONING,
        shotId: String = TestFixtures.MEDIUM_ID,
        liveStatus: LiveStatus = LiveStatus.IDLE,
        liveAnalysis: LiveAnalysis? = null,
        liveAnalysisContext: LiveShotContext? = null
    ): DirectorState = DirectorState(
        projectId = TestFixtures.PROJECT_ID,
        planVersion = 1,
        phase = phase,
        runtimeMode = RuntimeMode.CAMERA_2D,
        sceneId = TestFixtures.SCENE_ID,
        shotId = shotId,
        liveStatus = liveStatus,
        liveAnalysis = liveAnalysis,
        liveAnalysisContext = liveAnalysisContext
    )

    private fun liveContext(
        shotId: String,
        frameId: Long,
        timestampMs: Long = frameId * 1_000L,
        shotTitle: String = "主唱中景"
    ) = LiveShotContext(
        projectId = TestFixtures.PROJECT_ID,
        planVersion = 1,
        sceneId = TestFixtures.SCENE_ID,
        shotId = shotId,
        shotTitle = shotTitle,
        shotType = "MEDIUM",
        angle = "EYE_LEVEL",
        targetSubjectIds = listOf("subject-singer"),
        requirements = listOf("主体入框"),
        frameId = frameId,
        frameTimestampMs = timestampMs
    )

    private fun analysis(
        description: String = "测试描述",
        subjectId: String? = "subject-singer"
    ) = LiveAnalysis(
        schemaVersion = "1.0",
        analysisStatus = AnalysisStatus.OK,
        sceneDescription = description,
        subjects = listOf(
            ObservedSubject(
                planSubjectId = subjectId,
                label = "主唱"
            )
        ),
        currentFrameAnalysis = CurrentFrameAnalysis(summary = "构图尚可"),
        shotGoalMatch = ShotGoalMatch(status = GoalMatchStatus.PARTIAL, score = 0.6f),
        directorDecision = DirectorDecision(
            action = DirectorAction.KEEP_FRAMING,
            instruction = "保持",
            reason = "当前构图可用"
        ),
        confidence = 0.7f
    )

    @Test
    fun liveAnalysisLifecycleUpdatesLiveFieldsOnly() {
        var result = PhaseReducer.reduce(
            state(),
            DirectorEvent.LiveAnalysisStarted(liveContext(TestFixtures.MEDIUM_ID, 1)),
            context
        )
        assertTrue(result.accepted)
        assertEquals(LiveStatus.ANALYZING, result.state.liveStatus)
        assertEquals(1L, result.state.liveAnalysisContext?.frameId)
        assertEquals(DirectorPhase.POSITIONING, result.state.phase)
        assertNull(result.state.liveAnalysis)

        val frame1 = liveContext(TestFixtures.MEDIUM_ID, 1)
        result = PhaseReducer.reduce(
            result.state,
            DirectorEvent.LiveAnalysisSucceeded(frame1, analysis()),
            context
        )
        assertTrue(result.accepted)
        assertEquals(LiveStatus.READY, result.state.liveStatus)
        assertEquals("测试描述", result.state.liveAnalysis?.sceneDescription)
        assertEquals(DirectorPhase.POSITIONING, result.state.phase)
        assertEquals(TestFixtures.MEDIUM_ID, result.state.shotId)
        assertEquals(null, result.state.liveErrorCode)

        val frame2 = liveContext(TestFixtures.MEDIUM_ID, 2)
        result = PhaseReducer.reduce(
            result.state,
            DirectorEvent.LiveAnalysisStarted(frame2),
            context
        )
        result = PhaseReducer.reduce(
            result.state,
            DirectorEvent.LiveAnalysisFailed(frame2, "NETWORK", "offline"),
            context
        )
        assertTrue(result.accepted)
        assertEquals(LiveStatus.ERROR, result.state.liveStatus)
        assertEquals("NETWORK", result.state.liveErrorCode)
        assertEquals("offline", result.state.liveErrorMessage)
        assertEquals("测试描述", result.state.liveAnalysis?.sceneDescription)
        assertEquals(DirectorPhase.POSITIONING, result.state.phase)
    }

    @Test
    fun staleLiveResultIsIgnoredWithoutChangingState() {
        val frame1 = liveContext(TestFixtures.MEDIUM_ID, 1)
        var state = PhaseReducer.reduce(
            state(),
            DirectorEvent.LiveAnalysisStarted(frame1),
            context
        ).state
        val before = state.copy(lastError = "keep")

        val staleFrame = PhaseReducer.reduce(
            before,
            DirectorEvent.LiveAnalysisSucceeded(liveContext(TestFixtures.MEDIUM_ID, 0), analysis()),
            context
        )
        assertFalse(staleFrame.accepted)
        assertEquals(before, staleFrame.state)

        val staleShot = PhaseReducer.reduce(
            before,
            DirectorEvent.LiveAnalysisSucceeded(liveContext(TestFixtures.CLOSE_ID, 1), analysis()),
            context
        )
        assertFalse(staleShot.accepted)
        assertEquals(before, staleShot.state)

        val staleFail = PhaseReducer.reduce(
            before,
            DirectorEvent.LiveAnalysisFailed(liveContext(TestFixtures.MEDIUM_ID, 0), "NETWORK", "x"),
            context
        )
        assertFalse(staleFail.accepted)
        assertEquals(before, staleFail.state)

        val successBeforeStart = PhaseReducer.reduce(
            state(),
            DirectorEvent.LiveAnalysisSucceeded(frame1, analysis()),
            context
        )
        assertFalse(successBeforeStart.accepted)
    }

    @Test
    fun resultSourceAndResultContextTrackActualProviderAndFrame() {
        val frame1 = liveContext(TestFixtures.MEDIUM_ID, 1)
        val mockStarted = PhaseReducer.reduce(
            state(),
            DirectorEvent.LiveAnalysisStarted(frame1, "mock"),
            context
        ).state
        assertEquals("mock", mockStarted.liveRequestProviderId)
        assertNull(mockStarted.liveAnalysisProviderId)
        assertNull(mockStarted.liveResultContext)

        val mockReady = PhaseReducer.reduce(
            mockStarted,
            DirectorEvent.LiveAnalysisSucceeded(frame1, analysis("mock结果"), "mock"),
            context
        ).state
        assertEquals("mock", mockReady.liveAnalysisProviderId)
        assertEquals(frame1, mockReady.liveResultContext)

        val frame2 = liveContext(TestFixtures.MEDIUM_ID, 2)
        val realId = "openai-compatible:deepseek-flash"
        val realStarted = PhaseReducer.reduce(
            mockReady,
            DirectorEvent.LiveAnalysisStarted(frame2, realId),
            context
        ).state
        assertEquals(realId, realStarted.liveRequestProviderId)
        assertEquals(LiveStatus.ANALYZING, realStarted.liveStatus)
        assertEquals("mock", realStarted.liveAnalysisProviderId)
        assertEquals(frame1, realStarted.liveResultContext)

        val failed = PhaseReducer.reduce(
            realStarted,
            DirectorEvent.LiveAnalysisFailed(frame2, "NETWORK", "offline", realId),
            context
        ).state
        assertEquals(LiveStatus.ERROR, failed.liveStatus)
        assertEquals(realId, failed.liveRequestProviderId)
        assertEquals("mock", failed.liveAnalysisProviderId)
        assertEquals(frame1, failed.liveResultContext)
        assertEquals("mock结果", failed.liveAnalysis?.sceneDescription)

        val frame3 = liveContext(TestFixtures.MEDIUM_ID, 3)
        val realReady = PhaseReducer.reduce(
            PhaseReducer.reduce(
                failed,
                DirectorEvent.LiveAnalysisStarted(frame3, realId),
                context
            ).state,
            DirectorEvent.LiveAnalysisSucceeded(frame3, analysis("真实结果"), realId),
            context
        ).state
        assertEquals(realId, realReady.liveAnalysisProviderId)
        assertEquals(frame3, realReady.liveResultContext)
        assertEquals("真实结果", realReady.liveAnalysis?.sceneDescription)

        val stopped = PhaseReducer.reduce(realReady, DirectorEvent.StopLive, context).state
        assertEquals(realId, stopped.liveAnalysisProviderId)
        assertEquals(frame3, stopped.liveResultContext)
        assertNull(stopped.liveAnalysisContext)

        val switched = PhaseReducer.reduce(
            stopped,
            DirectorEvent.SwitchLiveShot(TestFixtures.CLOSE_ID),
            context
        ).state
        assertNull(switched.liveAnalysisProviderId)
        assertNull(switched.liveResultContext)
        assertNull(switched.liveRequestProviderId)
    }

    private fun observingAnalysis(): LiveAnalysis = analysis("良好画面").copy(
        analysisStatus = AnalysisStatus.OK,
        shotGoalMatch = ShotGoalMatch(status = GoalMatchStatus.MATCH, score = 0.9f),
        directorDecision = DirectorDecision(
            action = DirectorAction.KEEP_FRAMING,
            instruction = "保持当前构图",
            reason = "目标已匹配"
        ),
        currentFrameAnalysis = CurrentFrameAnalysis(summary = "构图与曝光良好"),
        confidence = 0.9f
    )

    @Test
    fun directingModeDistinguishesObservingDialogueAndDirecting() {
        assertEquals(DirectingMode.OBSERVING, state().directingMode)

        val frame1 = liveContext(TestFixtures.MEDIUM_ID, 1)
        val started = PhaseReducer.reduce(
            state(),
            DirectorEvent.LiveAnalysisStarted(frame1, "mock"),
            context
        ).state
        assertEquals(DirectingMode.OBSERVING, started.directingMode)

        val advising = PhaseReducer.reduce(
            started,
            DirectorEvent.LiveAnalysisSucceeded(frame1, analysis(), "mock"),
            context
        ).state
        assertEquals(DirectingMode.DIRECTING, advising.directingMode)

        val dialogue = PhaseReducer.reduce(
            advising,
            DirectorEvent.EnterDialogueMode,
            context
        )
        assertTrue(dialogue.accepted)
        assertEquals(DirectingMode.DIALOGUE, dialogue.state.directingMode)

        val frame2 = liveContext(TestFixtures.MEDIUM_ID, 2)
        val duringDialogue = PhaseReducer.reduce(
            PhaseReducer.reduce(
                dialogue.state,
                DirectorEvent.LiveAnalysisStarted(frame2, "mock"),
                context
            ).state,
            DirectorEvent.LiveAnalysisSucceeded(frame2, observingAnalysis(), "mock"),
            context
        ).state
        assertEquals(DirectingMode.DIALOGUE, duringDialogue.directingMode)

        val afterDialogue = PhaseReducer.reduce(
            duringDialogue,
            DirectorEvent.ExitDialogueMode,
            context
        ).state
        assertEquals(DirectingMode.OBSERVING, afterDialogue.directingMode)

        val dialogueAgain = PhaseReducer.reduce(
            afterDialogue,
            DirectorEvent.EnterDialogueMode,
            context
        ).state
        val backToDirecting = PhaseReducer.reduce(
            dialogueAgain,
            DirectorEvent.ExitDialogueMode,
            context
        ).state
        assertEquals(DirectingMode.OBSERVING, backToDirecting.directingMode)

        val lowConfidence = PhaseReducer.reduce(
            started,
            DirectorEvent.LiveAnalysisSucceeded(
                frame1,
                analysis().copy(analysisStatus = AnalysisStatus.LOW_CONFIDENCE, confidence = 0.3f),
                "mock"
            ),
            context
        ).state
        assertEquals(DirectingMode.OBSERVING, lowConfidence.directingMode)

        val unable = PhaseReducer.reduce(
            started,
            DirectorEvent.LiveAnalysisSucceeded(
                frame1,
                analysis().copy(analysisStatus = AnalysisStatus.UNABLE),
                "mock"
            ),
            context
        ).state
        assertEquals(DirectingMode.OBSERVING, unable.directingMode)
    }

    @Test
    fun directingModeResetsOnSwitchAndStopAndIgnoresDialogueOutsideLivePhases() {
        val frame = liveContext(TestFixtures.MEDIUM_ID, 1)
        val directing = PhaseReducer.reduce(
            PhaseReducer.reduce(state(), DirectorEvent.LiveAnalysisStarted(frame), context).state,
            DirectorEvent.LiveAnalysisSucceeded(frame, analysis()),
            context
        ).state
        assertEquals(DirectingMode.DIRECTING, directing.directingMode)

        val dialogue = PhaseReducer.reduce(
            directing,
            DirectorEvent.EnterDialogueMode,
            context
        ).state
        val switched = PhaseReducer.reduce(
            dialogue,
            DirectorEvent.SwitchLiveShot(TestFixtures.CLOSE_ID),
            context
        ).state
        assertEquals(DirectingMode.OBSERVING, switched.directingMode)

        val stopped = PhaseReducer.reduce(directing, DirectorEvent.StopLive, context).state
        assertEquals(DirectingMode.OBSERVING, stopped.directingMode)

        val planning = PhaseReducer.reduce(
            state(phase = DirectorPhase.PLANNING),
            DirectorEvent.EnterDialogueMode,
            context
        )
        assertFalse(planning.accepted)
        assertEquals(DirectingMode.OBSERVING, planning.state.directingMode)
    }

    @Test
    fun switchLiveShotUpdatesShotAndClearsLiveState() {
        val frame = liveContext(TestFixtures.MEDIUM_ID, 1)
        val ready = PhaseReducer.reduce(
            PhaseReducer.reduce(state(), DirectorEvent.LiveAnalysisStarted(frame), context).state,
            DirectorEvent.LiveAnalysisSucceeded(frame, analysis()),
            context
        ).state

        val result = PhaseReducer.reduce(
            ready,
            DirectorEvent.SwitchLiveShot(TestFixtures.CLOSE_ID),
            context
        )

        assertTrue(result.accepted)
        assertEquals(TestFixtures.MEDIUM_ID, ready.shotId)
        assertEquals(TestFixtures.CLOSE_ID, result.state.shotId)
        assertEquals(TestFixtures.SCENE_ID, result.state.sceneId)
        assertEquals(DirectorPhase.POSITIONING, result.state.phase)
        assertEquals(LiveStatus.IDLE, result.state.liveStatus)
        assertNull(result.state.liveAnalysis)
        assertNull(result.state.liveAnalysisContext)
        assertNull(result.state.liveErrorMessage)
    }

    @Test
    fun switchLiveShotValidatesPhaseAndShot() {
        val unknown = PhaseReducer.reduce(
            state(),
            DirectorEvent.SwitchLiveShot("shot-ghost"),
            context
        )
        assertFalse(unknown.accepted)
        assertNotNull(unknown.state.lastError)
        assertEquals(TestFixtures.MEDIUM_ID, unknown.state.shotId)

        val planning = PhaseReducer.reduce(
            state(phase = DirectorPhase.PLANNING),
            DirectorEvent.SwitchLiveShot(TestFixtures.CLOSE_ID),
            context
        )
        assertFalse(planning.accepted)

        val capturing = PhaseReducer.reduce(
            state(phase = DirectorPhase.CAPTURING),
            DirectorEvent.SwitchLiveShot(TestFixtures.CLOSE_ID),
            context
        )
        assertFalse(capturing.accepted)

        val ready = PhaseReducer.reduce(
            state(phase = DirectorPhase.READY_TO_CAPTURE),
            DirectorEvent.SwitchLiveShot(TestFixtures.OPTIONAL_ID),
            context
        )
        assertTrue(ready.accepted)
        assertEquals(DirectorPhase.READY_TO_CAPTURE, ready.state.phase)
        assertEquals(TestFixtures.OPTIONAL_ID, ready.state.shotId)
    }

    @Test
    fun unknownPlanSubjectIdIsSanitizedOnSuccess() {
        val frame = liveContext(TestFixtures.MEDIUM_ID, 1)
        val started = PhaseReducer.reduce(
            state(),
            DirectorEvent.LiveAnalysisStarted(frame),
            context
        ).state

        val result = PhaseReducer.reduce(
            started,
            DirectorEvent.LiveAnalysisSucceeded(frame, analysis(subjectId = "subject-ghost")),
            context
        )

        assertTrue(result.accepted)
        assertNull(result.state.liveAnalysis?.subjects?.single()?.planSubjectId)
        val valid = PhaseReducer.reduce(
            started,
            DirectorEvent.LiveAnalysisSucceeded(frame, analysis(subjectId = "subject-singer")),
            context
        )
        assertEquals("subject-singer", valid.state.liveAnalysis?.subjects?.single()?.planSubjectId)
    }

    @Test
    fun stopLiveRetainsLastAnalysisAndRejectsLateResults() {
        val frame = liveContext(TestFixtures.MEDIUM_ID, 1)
        val ready = PhaseReducer.reduce(
            PhaseReducer.reduce(state(), DirectorEvent.LiveAnalysisStarted(frame), context).state,
            DirectorEvent.LiveAnalysisSucceeded(frame, analysis()),
            context
        ).state

        val stopped = PhaseReducer.reduce(ready, DirectorEvent.StopLive, context)
        assertTrue(stopped.accepted)
        assertEquals(LiveStatus.STOPPED, stopped.state.liveStatus)
        assertEquals("测试描述", stopped.state.liveAnalysis?.sceneDescription)
        assertNull(stopped.state.liveAnalysisContext)

        val late = PhaseReducer.reduce(
            stopped.state,
            DirectorEvent.LiveAnalysisSucceeded(frame, analysis("迟到结果")),
            context
        )
        assertFalse(late.accepted)
        assertEquals(stopped.state, late.state)

        val lateStart = PhaseReducer.reduce(
            stopped.state,
            DirectorEvent.LiveAnalysisStarted(frame),
            context
        )
        assertFalse(lateStart.accepted)
    }

    @Test
    fun engineStartsLiveAtFirstRequiredShotAndSwitchesOnlyByUser() = runTest {
        val engine = DirectorEngine(scope = this)
        engine.bindPlan(plan)

        engine.startLive()
        var state = engine.state.value
        assertEquals(DirectorPhase.POSITIONING, state.phase)
        assertEquals(RuntimeMode.CAMERA_2D, state.runtimeMode)
        assertEquals(TestFixtures.PROJECT_ID, state.projectId)
        assertEquals(1, state.planVersion)
        assertEquals(TestFixtures.WIDE_ID, state.shotId)
        assertEquals(LiveStatus.IDLE, state.liveStatus)

        val wideFrame = liveContext(TestFixtures.WIDE_ID, 1, shotTitle = "舞台全景")
        engine.onLiveAnalysisStarted(wideFrame)
        assertEquals(LiveStatus.ANALYZING, engine.state.value.liveStatus)
        engine.onLiveAnalysisSucceeded(wideFrame, analysis())
        state = engine.state.value
        assertEquals(LiveStatus.READY, state.liveStatus)
        assertEquals(TestFixtures.WIDE_ID, state.shotId)
        assertEquals(DirectorPhase.POSITIONING, state.phase)

        engine.switchLiveShot(TestFixtures.MEDIUM_ID)
        state = engine.state.value
        assertEquals(TestFixtures.MEDIUM_ID, state.shotId)
        assertEquals(LiveStatus.IDLE, state.liveStatus)
        assertNull(state.liveAnalysis)

        engine.onLiveAnalysisSucceeded(wideFrame, analysis("旧镜头结果"))
        state = engine.state.value
        assertEquals(LiveStatus.IDLE, state.liveStatus)
        assertNull(state.liveAnalysis)
        assertEquals(TestFixtures.MEDIUM_ID, state.shotId)

        val mediumFrame = liveContext(TestFixtures.MEDIUM_ID, 5)
        engine.onLiveAnalysisStarted(mediumFrame)
        engine.onLiveAnalysisSucceeded(mediumFrame, analysis("新镜头结果"))
        assertEquals("新镜头结果", engine.state.value.liveAnalysis?.sceneDescription)

        engine.stopLive()
        state = engine.state.value
        assertEquals(LiveStatus.STOPPED, state.liveStatus)
        assertEquals("新镜头结果", state.liveAnalysis?.sceneDescription)

        engine.startLive()
        state = engine.state.value
        assertEquals(DirectorPhase.POSITIONING, state.phase)
        assertEquals(TestFixtures.WIDE_ID, state.shotId)
        assertEquals(LiveStatus.IDLE, state.liveStatus)
        assertNull(state.liveAnalysis)
    }

    @Test
    fun engineTracksProviderSourceThroughSinkOverloads() = runTest {
        val engine = DirectorEngine(scope = this)
        engine.bindPlan(plan)
        engine.startLive()
        val frame = liveContext(TestFixtures.WIDE_ID, 1, shotTitle = "舞台全景")

        engine.onLiveAnalysisStarted(frame, "mock")
        engine.onLiveAnalysisSucceeded(frame, analysis(), "mock")

        assertEquals("mock", engine.state.value.liveRequestProviderId)
        assertEquals("mock", engine.state.value.liveAnalysisProviderId)
        assertEquals(frame, engine.state.value.liveResultContext)
    }

    @Test
    fun engineWithoutPlanReportsErrorAndStaysPlanning() = runTest {
        val engine = DirectorEngine(scope = this)
        engine.startLive()

        assertEquals(DirectorPhase.PLANNING, engine.state.value.phase)
        assertNotNull(engine.state.value.lastError)
    }
}
