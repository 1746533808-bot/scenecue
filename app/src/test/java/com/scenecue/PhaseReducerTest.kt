package com.scenecue

import com.scenecue.domain.engine.DirectorContext
import com.scenecue.domain.engine.DirectorEffect
import com.scenecue.domain.engine.DirectorEvent
import com.scenecue.domain.engine.DirectorState
import com.scenecue.domain.engine.DirectorTransition
import com.scenecue.domain.engine.PhaseReducer
import com.scenecue.domain.model.CoverageStatus
import com.scenecue.domain.model.DirectorPhase
import com.scenecue.domain.model.RuntimeMode
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.TakeStatus
import com.scenecue.domain.model.TrackingStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhaseReducerTest {

    private val plan = TestFixtures.project()
    private val emptyContext = DirectorContext(
        plan = plan,
        coverage = TestFixtures.coverage(plan)
    )

    private fun baseState(
        phase: DirectorPhase,
        shotId: String = TestFixtures.MEDIUM_ID,
        runtimeMode: RuntimeMode = RuntimeMode.AR_3D,
        tracking: TrackingStatus = TrackingStatus.TRACKING,
        activeCandidateId: String? = null
    ): DirectorState = DirectorState(
        projectId = TestFixtures.PROJECT_ID,
        planVersion = 1,
        phase = phase,
        runtimeMode = runtimeMode,
        sceneId = TestFixtures.SCENE_ID,
        shotId = shotId,
        tracking = tracking,
        guidanceEnabled = phase == DirectorPhase.POSITIONING,
        activeCandidateId = activeCandidateId
    )

    private fun reduce(
        state: DirectorState,
        event: DirectorEvent,
        context: DirectorContext = emptyContext
    ): DirectorTransition = PhaseReducer.reduce(state, event, context)

    @Test
    fun planConfirmedStartsScoutingWithFirstRequiredShot() {
        val state = DirectorState(
            phase = DirectorPhase.PLANNING,
            runtimeMode = RuntimeMode.AR_3D,
            tracking = TrackingStatus.TRACKING
        )

        val result = reduce(state, DirectorEvent.PlanConfirmed)

        assertTrue(result.accepted)
        assertEquals(DirectorPhase.SCOUTING, result.state.phase)
        assertEquals(TestFixtures.WIDE_ID, result.state.shotId)
        assertEquals(TestFixtures.PROJECT_ID, result.state.projectId)
        assertEquals(1, result.state.planVersion)
    }

    @Test
    fun normalPathGoesFromPlanToReviewAndNextShot() {
        var state = DirectorState(
            phase = DirectorPhase.PLANNING,
            runtimeMode = RuntimeMode.AR_3D,
            tracking = TrackingStatus.TRACKING
        )
        state = reduce(state, DirectorEvent.PlanConfirmed).state
        assertEquals(DirectorPhase.SCOUTING, state.phase)

        state = reduce(state, DirectorEvent.MapReady).state
        assertEquals(DirectorPhase.POSITIONING, state.phase)
        assertTrue(state.guidanceEnabled)
        assertEquals(TestFixtures.WIDE_ID, state.shotId)

        val reached = reduce(state, DirectorEvent.TargetReached("candidate-1"))
        assertTrue(reached.accepted)
        state = reached.state
        assertEquals(DirectorPhase.READY_TO_CAPTURE, state.phase)
        assertEquals("candidate-1", state.activeCandidateId)

        val started = reduce(state, DirectorEvent.StartCapture)
        assertTrue(started.effects.contains(DirectorEffect.StartCapture(TestFixtures.WIDE_ID)))
        state = started.state
        assertEquals(DirectorPhase.CAPTURING, state.phase)

        val completed = reduce(state, DirectorEvent.CaptureCompleted("take-wide"))
        assertTrue(completed.effects.contains(DirectorEffect.RecomputeCoverage(TestFixtures.PROJECT_ID)))
        state = completed.state
        assertEquals(DirectorPhase.REVIEWING, state.phase)
        assertEquals("take-wide", state.lastTakeId)

        val accepted = reduce(state, DirectorEvent.TakeAccepted("take-wide"))
        assertTrue(accepted.effects.contains(DirectorEffect.ResolveNextShot(TestFixtures.PROJECT_ID)))
        state = accepted.state
        assertEquals(DirectorPhase.SHOT_COMPLETED, state.phase)

        val next = reduce(
            state,
            DirectorEvent.NextShotResolved(TestFixtures.SCENE_ID, TestFixtures.MEDIUM_ID)
        )
        assertTrue(next.accepted)
        assertEquals(DirectorPhase.POSITIONING, next.state.phase)
        assertEquals(TestFixtures.MEDIUM_ID, next.state.shotId)
        assertTrue(next.effects.contains(DirectorEffect.RequestCandidates(TestFixtures.MEDIUM_ID)))
    }

    @Test
    fun skipShotRequestsNextShotAndRecompute() {
        val state = baseState(DirectorPhase.POSITIONING, TestFixtures.MEDIUM_ID)

        val skipped = reduce(state, DirectorEvent.UserSkipShot)

        assertTrue(skipped.accepted)
        assertEquals(DirectorPhase.NEXT_SHOT, skipped.state.phase)
        assertTrue(skipped.effects.any { it is DirectorEffect.MarkShotSkipped })
        assertTrue(skipped.effects.any { it is DirectorEffect.RecomputeCoverage })
        assertTrue(skipped.effects.any { it is DirectorEffect.ResolveNextShot })

        val resolved = reduce(
            skipped.state,
            DirectorEvent.NextShotResolved(TestFixtures.SCENE_ID, TestFixtures.CLOSE_ID)
        )
        assertTrue(resolved.accepted)
        assertEquals(DirectorPhase.POSITIONING, resolved.state.phase)
        assertEquals(TestFixtures.CLOSE_ID, resolved.state.shotId)
    }

    @Test
    fun skipIsRejectedWhileCapturing() {
        val state = baseState(DirectorPhase.CAPTURING)

        val result = reduce(state, DirectorEvent.UserSkipShot)

        assertFalse(result.accepted)
        assertEquals(DirectorPhase.CAPTURING, result.state.phase)
        assertNotNull(result.state.lastError)
    }

    @Test
    fun trackingLossDemotesReadyAndClearsGuides() {
        val state = baseState(
            DirectorPhase.READY_TO_CAPTURE,
            activeCandidateId = "candidate-1"
        )

        val result = reduce(state, DirectorEvent.TrackingLost)

        assertTrue(result.accepted)
        assertEquals(DirectorPhase.POSITIONING, result.state.phase)
        assertEquals(TrackingStatus.LOST, result.state.tracking)
        assertFalse(result.state.guidanceEnabled)
        assertEquals(RuntimeMode.CAMERA_2D, result.state.runtimeMode)
        assertEquals(null, result.state.activeCandidateId)
    }

    @Test
    fun enterAr3DThenArrivalSwitchesTo2DFineTune() {
        val ready2d = baseState(
            DirectorPhase.POSITIONING,
            runtimeMode = RuntimeMode.CAMERA_2D,
            tracking = TrackingStatus.UNKNOWN
        )
        val ar = reduce(ready2d, DirectorEvent.EnterAr3D)
        assertTrue(ar.accepted)
        assertEquals(RuntimeMode.AR_3D, ar.state.runtimeMode)
        assertEquals(TrackingStatus.TRACKING, ar.state.tracking)
        assertTrue(ar.state.guidanceEnabled)

        val arrived = reduce(ar.state, DirectorEvent.TargetReached("candidate-ar"))
        assertTrue(arrived.accepted)
        assertEquals(DirectorPhase.READY_TO_CAPTURE, arrived.state.phase)

        val fineTune = reduce(arrived.state, DirectorEvent.Enter2DFineTune("arrived"))
        assertTrue(fineTune.accepted)
        assertEquals(RuntimeMode.CAMERA_2D, fineTune.state.runtimeMode)
        assertEquals(TrackingStatus.UNKNOWN, fineTune.state.tracking)
        assertFalse(fineTune.state.guidanceEnabled)
        assertEquals(DirectorPhase.READY_TO_CAPTURE, fineTune.state.phase)
        assertEquals("arrived", fineTune.state.lastDecisionSummary)
    }

    @Test
    fun trackingLossDoesNotInterruptCapturing() {
        val state = baseState(
            DirectorPhase.CAPTURING,
            activeCandidateId = "candidate-1"
        )

        val result = reduce(state, DirectorEvent.TrackingLost)

        assertEquals(DirectorPhase.CAPTURING, result.state.phase)
        assertEquals(TrackingStatus.LOST, result.state.tracking)
        assertTrue(result.accepted)
    }

    @Test
    fun subjectMovementReplansBeforeCaptureButNotDuringCapture() {
        val ready = baseState(DirectorPhase.READY_TO_CAPTURE, activeCandidateId = "candidate-1")
        val reposition = reduce(ready, DirectorEvent.SubjectMoved)

        assertEquals(DirectorPhase.POSITIONING, reposition.state.phase)
        assertTrue(reposition.effects.contains(DirectorEffect.RequestCandidates(TestFixtures.MEDIUM_ID)))

        val capturing = baseState(DirectorPhase.CAPTURING, activeCandidateId = "candidate-1")
        val stillCapturing = reduce(capturing, DirectorEvent.SubjectMoved)
        assertEquals(DirectorPhase.CAPTURING, stillCapturing.state.phase)
        assertEquals("subject_moved_during_capture", stillCapturing.state.lastDecisionSummary)
        assertTrue(stillCapturing.effects.isEmpty())
    }

    @Test
    fun rejectedCandidateStaysInPositioningAndRequestsAlternative() {
        val state = baseState(DirectorPhase.POSITIONING)

        val result = reduce(state, DirectorEvent.CandidateRejected("candidate-1"))

        assertTrue(result.accepted)
        assertEquals(DirectorPhase.POSITIONING, result.state.phase)
        assertEquals(null, result.state.activeCandidateId)
        assertTrue(result.effects.contains(DirectorEffect.RequestCandidates(TestFixtures.MEDIUM_ID)))
    }

    @Test
    fun pauseAndResumePreservePhase() {
        val state = baseState(DirectorPhase.POSITIONING)

        val paused = reduce(state, DirectorEvent.UserPause)
        assertTrue(paused.accepted)
        assertEquals(DirectorPhase.PAUSED, paused.state.phase)
        assertEquals(DirectorPhase.POSITIONING, paused.state.pausedFromPhase)

        val resumed = reduce(paused.state, DirectorEvent.UserResume)
        assertTrue(resumed.accepted)
        assertEquals(DirectorPhase.POSITIONING, resumed.state.phase)
        assertEquals(null, resumed.state.pausedFromPhase)

        val capturing = reduce(baseState(DirectorPhase.CAPTURING), DirectorEvent.UserPause)
        assertFalse(capturing.accepted)
        assertEquals(DirectorPhase.CAPTURING, capturing.state.phase)
    }

    @Test
    fun captureFailureReturnsToReadyOnlyIfTargetStillValid() {
        val withTarget = baseState(
            DirectorPhase.CAPTURING,
            activeCandidateId = "candidate-1"
        )
        val retry = reduce(withTarget, DirectorEvent.CaptureFailed("encoder error"))
        assertEquals(DirectorPhase.READY_TO_CAPTURE, retry.state.phase)
        assertEquals("encoder error", retry.state.lastError)

        val withoutTarget = baseState(DirectorPhase.CAPTURING, activeCandidateId = null)
        val reposition = reduce(withoutTarget, DirectorEvent.CaptureFailed("camera error"))
        assertEquals(DirectorPhase.POSITIONING, reposition.state.phase)
    }

    @Test
    fun planRevisionStopsCaptureAndReturnsToPlanning() {
        val state = baseState(DirectorPhase.CAPTURING)
        val revised = TestFixtures.project(planVersion = 2)

        val result = reduce(state, DirectorEvent.PlanRevised(revised))

        assertTrue(result.accepted)
        assertEquals(DirectorPhase.PLANNING, result.state.phase)
        assertEquals(2, result.state.planVersion)
        assertTrue(result.effects.contains(DirectorEffect.StopCapture))
        assertTrue(result.effects.any { it is DirectorEffect.SavePlanSnapshot })
        assertTrue(result.effects.contains(DirectorEffect.RecomputeCoverage(TestFixtures.PROJECT_ID)))
    }

    @Test
    fun finishProjectRequiresAllRequiredShotsCovered() {
        val state = baseState(DirectorPhase.PROJECT_REVIEW)
        val empty = reduce(state, DirectorEvent.FinishProject)
        assertFalse(empty.accepted)
        assertEquals(DirectorPhase.PROJECT_REVIEW, empty.state.phase)

        val takes = listOf(
            TestFixtures.take("take-wide", TestFixtures.WIDE_ID, TakeStatus.ACCEPTED),
            TestFixtures.take("take-medium", TestFixtures.MEDIUM_ID, TakeStatus.ACCEPTED),
            TestFixtures.take("take-close", TestFixtures.CLOSE_ID, TakeStatus.ACCEPTED)
        )
        val completeContext = DirectorContext(
            plan = plan,
            coverage = TestFixtures.coverage(plan, takes)
        )
        val complete = reduce(state, DirectorEvent.FinishProject, completeContext)

        assertTrue(complete.accepted)
        assertEquals(DirectorPhase.COMPLETED, complete.state.phase)
    }

    @Test
    fun nextShotWithoutRemainingShotGoesToProjectReview() {
        val state = baseState(DirectorPhase.NEXT_SHOT)

        val result = reduce(
            state,
            DirectorEvent.NextShotResolved(sceneId = null, shotId = null)
        )

        assertTrue(result.accepted)
        assertEquals(DirectorPhase.PROJECT_REVIEW, result.state.phase)
    }

    @Test
    fun targetReachedRejectedWhenTrackingIsLost() {
        val state = baseState(
            DirectorPhase.POSITIONING,
            tracking = TrackingStatus.LOST
        )

        val result = reduce(state, DirectorEvent.TargetReached("candidate-1"))

        assertFalse(result.accepted)
        assertEquals(DirectorPhase.POSITIONING, result.state.phase)
        assertNotNull(result.state.lastError)
    }
}
