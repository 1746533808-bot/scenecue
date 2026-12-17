package com.scenecue.domain.engine

import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.LiveStatus
import com.scenecue.domain.live.sanitizeSubjectIds
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.CoverageStatus
import com.scenecue.domain.model.DirectorPhase
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.RuntimeMode
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.TrackingStatus

/**
 * Pure phase reducer for G0/G1. All sensor/camera/storage/network work is emitted as
 * DirectorEffect and executed by DirectorEngine.
 *
 * It deliberately does not itself pick the next shot from coverage after a skip or an
 * accepted take: that is a side-effect-driven step (RecomputeCoverage + ResolveNextShot),
 * because coverage is derived from persisted state. The NEXT_SHOT phase waits for
 * NextShotResolved.
 */
object PhaseReducer {

    fun reduce(
        state: DirectorState,
        event: DirectorEvent,
        context: DirectorContext = DirectorContext()
    ): DirectorTransition {
        return when (event) {
            DirectorEvent.PlanConfirmed -> onPlanConfirmed(state, context)
            is DirectorEvent.PlanRevised -> onPlanRevised(state, event)
            DirectorEvent.StartScouting -> onStartScouting(state, context)
            DirectorEvent.MapReady -> onMapReady(state, context)
            DirectorEvent.Use2D -> onUse2D(state, context)
            DirectorEvent.EnterAr3D -> onEnterAr3D(state)
            is DirectorEvent.Enter2DFineTune -> onEnter2DFineTune(state, event)
            is DirectorEvent.TargetReached -> onTargetReached(state, event)
            is DirectorEvent.TargetLost -> onTargetLost(state, event)
            is DirectorEvent.CandidateRejected -> onCandidateRejected(state, event)
            DirectorEvent.SubjectMoved -> onSubjectMoved(state)
            DirectorEvent.TrackingLost -> onTrackingLost(state)
            DirectorEvent.TrackingRecovered -> onTrackingRecovered(state)
            DirectorEvent.StartCapture -> onStartCapture(state)
            is DirectorEvent.CaptureCompleted -> onCaptureCompleted(state, event)
            is DirectorEvent.CaptureFailed -> onCaptureFailed(state, event)
            is DirectorEvent.TakeAccepted -> onTakeAccepted(state, event)
            DirectorEvent.TakeRejected -> onReviewRejected(state, "take_rejected")
            DirectorEvent.RetakeRequested -> onReviewRejected(state, "retake_requested")
            DirectorEvent.UserSkipShot -> onSkipShot(state)
            DirectorEvent.UserPause -> onPause(state)
            DirectorEvent.UserResume -> onResume(state)
            is DirectorEvent.UserReplanProject -> onUserReplan(state, event)
            DirectorEvent.AllRequiredShotsDone -> onAllRequiredShotsDone(state)
            DirectorEvent.FinishProject -> onFinishProject(state, context)
            is DirectorEvent.SelectShot -> onSelectShot(state, event, context)
            is DirectorEvent.NextShotResolved -> onNextShotResolved(state, event)
            is DirectorEvent.SwitchLiveShot -> onSwitchLiveShot(state, event, context)
            is DirectorEvent.LiveAnalysisStarted -> onLiveAnalysisStarted(state, event)
            is DirectorEvent.LiveAnalysisSucceeded -> onLiveAnalysisSucceeded(state, event, context)
            is DirectorEvent.LiveAnalysisFailed -> onLiveAnalysisFailed(state, event)
            DirectorEvent.StopLive -> onStopLive(state)
            DirectorEvent.EnterDialogueMode -> onEnterDialogueMode(state)
            DirectorEvent.ExitDialogueMode -> onExitDialogueMode(state)
            is DirectorEvent.SetDirectorModeEnabled -> onSetDirectorModeEnabled(state, event)
        }
    }

    private val livePhases = setOf(DirectorPhase.POSITIONING, DirectorPhase.READY_TO_CAPTURE)

    private fun onSwitchLiveShot(
        state: DirectorState,
        event: DirectorEvent.SwitchLiveShot,
        context: DirectorContext
    ): DirectorTransition {
        if (state.phase !in livePhases) {
            return reject(state, "SwitchLiveShot is only valid in POSITIONING or READY_TO_CAPTURE")
        }
        val plan = context.plan ?: return reject(state, "No project plan bound")
        if (state.projectId != plan.id || state.planVersion != plan.planVersion) {
            return reject(state, "Plan is stale for live shot switch")
        }
        val found = findShot(plan, event.shotId) ?: return reject(state, "Shot not found")
        return DirectorTransition(
            state = state.copy(
                projectId = plan.id,
                planVersion = plan.planVersion,
                sceneId = found.first.id,
                shotId = found.second.id,
                liveStatus = LiveStatus.IDLE,
                liveAnalysis = null,
                liveAnalysisContext = null,
                liveErrorCode = null,
                liveErrorMessage = null,
                liveRequestProviderId = null,
                liveAnalysisProviderId = null,
                liveResultContext = null,
                directingMode = when {
                    state.directingMode == DirectingMode.DIALOGUE -> DirectingMode.DIALOGUE
                    state.directorModeEnabled -> DirectingMode.DIRECTING
                    else -> DirectingMode.OBSERVING
                },
                lastError = null
            )
        )
    }

    private fun onLiveAnalysisStarted(
        state: DirectorState,
        event: DirectorEvent.LiveAnalysisStarted
    ): DirectorTransition {
        if (state.phase !in livePhases) return ignored(state)
        if (state.liveStatus == LiveStatus.STOPPED) return ignored(state)
        if (!liveContextMatches(state, event.context)) return ignored(state)
        return DirectorTransition(
            state = state.copy(
                liveAnalysisContext = event.context,
                liveStatus = LiveStatus.ANALYZING,
                liveErrorCode = null,
                liveErrorMessage = null,
                liveRequestProviderId = event.providerId ?: state.liveRequestProviderId
            )
        )
    }

    private fun onLiveAnalysisSucceeded(
        state: DirectorState,
        event: DirectorEvent.LiveAnalysisSucceeded,
        context: DirectorContext
    ): DirectorTransition {
        if (state.phase !in livePhases) return ignored(state)
        if (!liveContextMatches(state, event.context)) return ignored(state)
        val expected = state.liveAnalysisContext ?: return ignored(state)
        if (expected != event.context) return ignored(state)
        val knownSubjectIds = context.plan?.subjects?.map { it.id }?.toSet()
        val analysis = if (knownSubjectIds != null) {
            event.analysis.sanitizeSubjectIds(knownSubjectIds)
        } else {
            event.analysis
        }
        val providerId = event.providerId ?: state.liveRequestProviderId
        return DirectorTransition(
            state = state.copy(
                liveAnalysis = analysis,
                liveAnalysisContext = event.context,
                liveStatus = LiveStatus.READY,
                liveErrorCode = null,
                liveErrorMessage = null,
                liveAnalysisProviderId = providerId,
                liveResultContext = event.context
            )
        )
    }

    private fun onLiveAnalysisFailed(
        state: DirectorState,
        event: DirectorEvent.LiveAnalysisFailed
    ): DirectorTransition {
        if (state.phase !in livePhases) return ignored(state)
        if (!liveContextMatches(state, event.context)) return ignored(state)
        val expected = state.liveAnalysisContext ?: return ignored(state)
        if (expected != event.context) return ignored(state)
        return DirectorTransition(
            state = state.copy(
                liveStatus = LiveStatus.ERROR,
                liveErrorCode = event.errorCode,
                liveErrorMessage = event.message,
                liveRequestProviderId = event.providerId ?: state.liveRequestProviderId
            )
        )
    }

    private fun onStopLive(state: DirectorState): DirectorTransition {
        if (state.liveStatus == LiveStatus.STOPPED) {
            return DirectorTransition(state = state)
        }
        return DirectorTransition(
            state = state.copy(
                liveStatus = LiveStatus.STOPPED,
                liveAnalysisContext = null,
                liveRequestProviderId = null,
                directorModeEnabled = false,
                directingMode = DirectingMode.OBSERVING
            )
        )
    }

    private fun onEnterDialogueMode(state: DirectorState): DirectorTransition {
        val allowed = state.phase == DirectorPhase.PLANNING || state.phase in livePhases
        if (!allowed) {
            return reject(state, "Dialogue mode is not valid in ${state.phase}")
        }
        return DirectorTransition(
            state = state.copy(directingMode = DirectingMode.DIALOGUE)
        )
    }

    private fun onExitDialogueMode(state: DirectorState): DirectorTransition {
        if (state.directingMode != DirectingMode.DIALOGUE) return noop(state)
        val nextMode = if (state.phase in livePhases) {
            modeFromUserPreference(state.directorModeEnabled)
        } else {
            DirectingMode.OBSERVING
        }
        return DirectorTransition(
            state = state.copy(directingMode = nextMode)
        )
    }

    private fun onSetDirectorModeEnabled(
        state: DirectorState,
        event: DirectorEvent.SetDirectorModeEnabled
    ): DirectorTransition {
        if (state.phase !in livePhases) {
            return reject(state, "Director mode can only be changed in live phases")
        }
        val nextMode = when {
            event.enabled -> DirectingMode.DIRECTING
            state.directingMode == DirectingMode.DIALOGUE -> DirectingMode.DIALOGUE
            else -> DirectingMode.OBSERVING
        }
        return DirectorTransition(
            state = state.copy(
                directorModeEnabled = event.enabled,
                directingMode = nextMode
            )
        )
    }

    private fun modeFromUserPreference(enabled: Boolean): DirectingMode =
        if (enabled) DirectingMode.DIRECTING else DirectingMode.OBSERVING

    private fun liveContextMatches(state: DirectorState, context: LiveShotContext): Boolean =
        context.projectId == state.projectId &&
            context.planVersion == state.planVersion &&
            context.sceneId == state.sceneId &&
            context.shotId == state.shotId

    private fun ignored(state: DirectorState): DirectorTransition =
        DirectorTransition(state = state, accepted = false)

    private fun onPlanConfirmed(
        state: DirectorState,
        context: DirectorContext
    ): DirectorTransition {
        if (state.phase != DirectorPhase.PLANNING) {
            return reject(state, "PlanConfirmed is only valid in PLANNING")
        }
        val plan = context.plan ?: return reject(state, "No project plan bound")
        val first = firstAvailableShot(plan, context.coverage)
            ?: return reject(state, "Plan has no shots")
        return DirectorTransition(
            state = state.copy(
                projectId = plan.id,
                planVersion = plan.planVersion,
                sceneId = first.first.id,
                shotId = first.second.id,
                phase = DirectorPhase.SCOUTING,
                tracking = state.tracking,
                guidanceEnabled = false,
                activeCandidateId = null,
                lastError = null
            )
        )
    }

    private fun onPlanRevised(
        state: DirectorState,
        event: DirectorEvent.PlanRevised
    ): DirectorTransition {
        val project = event.project
        return DirectorTransition(
            state = state.copy(
                projectId = project.id,
                planVersion = project.planVersion,
                phase = DirectorPhase.PLANNING,
                sceneId = null,
                shotId = null,
                guidanceEnabled = false,
                activeCandidateId = null,
                pausedFromPhase = null,
                lastUserFeedback = "plan_revised",
                lastError = null
            ),
            effects = listOf(
                DirectorEffect.StopCapture,
                DirectorEffect.SavePlanSnapshot(project),
                DirectorEffect.RecomputeCoverage(project.id)
            )
        )
    }

    private fun onStartScouting(
        state: DirectorState,
        context: DirectorContext
    ): DirectorTransition {
        if (state.phase != DirectorPhase.PLANNING) {
            return reject(state, "StartScouting is only valid in PLANNING")
        }
        val plan = context.plan ?: return reject(state, "No project plan bound")
        val first = firstAvailableShot(plan, context.coverage)
            ?: return reject(state, "Plan has no shots")
        return DirectorTransition(
            state.copy(
                projectId = plan.id,
                planVersion = plan.planVersion,
                sceneId = first.first.id,
                shotId = first.second.id,
                phase = DirectorPhase.SCOUTING,
                guidanceEnabled = false,
                lastError = null
            )
        )
    }

    private fun onMapReady(
        state: DirectorState,
        context: DirectorContext
    ): DirectorTransition {
        if (state.phase != DirectorPhase.SCOUTING) {
            return reject(state, "MapReady is only valid in SCOUTING")
        }
        val plan = context.plan
        if (state.shotId == null) {
            val first = plan?.let { firstAvailableShot(it, context.coverage) }
                ?: return reject(state, "No shot selected for scouting")
            return DirectorTransition(
                state.copy(
                    sceneId = first.first.id,
                    shotId = first.second.id,
                    phase = DirectorPhase.POSITIONING,
                    guidanceEnabled = state.runtimeMode == RuntimeMode.AR_3D,
                    activeCandidateId = null,
                    lastError = null
                )
            )
        }
        return DirectorTransition(
            state.copy(
                phase = DirectorPhase.POSITIONING,
                guidanceEnabled = state.runtimeMode == RuntimeMode.AR_3D,
                activeCandidateId = null,
                lastError = null
            )
        )
    }

    private fun onUse2D(
        state: DirectorState,
        context: DirectorContext
    ): DirectorTransition {
        if (state.phase != DirectorPhase.SCOUTING) {
            return reject(state, "Use2D is only valid in SCOUTING")
        }
        var next = state.copy(
            runtimeMode = RuntimeMode.CAMERA_2D,
            phase = DirectorPhase.POSITIONING,
            guidanceEnabled = false,
            tracking = TrackingStatus.UNKNOWN,
            activeCandidateId = null,
            lastError = null
        )
        if (next.shotId == null) {
            val first = context.plan?.let { firstAvailableShot(it, context.coverage) }
                ?: return reject(state, "No shot selected for 2D positioning")
            next = next.copy(sceneId = first.first.id, shotId = first.second.id)
        }
        return DirectorTransition(next)
    }

    private fun onEnterAr3D(state: DirectorState): DirectorTransition {
        if (state.phase != DirectorPhase.POSITIONING &&
            state.phase != DirectorPhase.READY_TO_CAPTURE
        ) {
            return reject(state, "EnterAr3D is only valid in POSITIONING or READY_TO_CAPTURE")
        }
        if (state.shotId == null) return reject(state, "No active shot")
        return DirectorTransition(
            state = state.copy(
                runtimeMode = RuntimeMode.AR_3D,
                tracking = TrackingStatus.TRACKING,
                guidanceEnabled = true,
                lastError = null
            )
        )
    }

    private fun onEnter2DFineTune(
        state: DirectorState,
        event: DirectorEvent.Enter2DFineTune
    ): DirectorTransition {
        if (state.phase != DirectorPhase.POSITIONING &&
            state.phase != DirectorPhase.READY_TO_CAPTURE
        ) {
            return reject(state, "Enter2DFineTune is only valid in POSITIONING or READY_TO_CAPTURE")
        }
        return DirectorTransition(
            state = state.copy(
                runtimeMode = RuntimeMode.CAMERA_2D,
                tracking = TrackingStatus.UNKNOWN,
                guidanceEnabled = false,
                activeCandidateId = null,
                lastDecisionSummary = event.reason ?: state.lastDecisionSummary,
                lastError = null
            )
        )
    }

    private fun onTargetReached(
        state: DirectorState,
        event: DirectorEvent.TargetReached
    ): DirectorTransition {
        if (state.phase != DirectorPhase.POSITIONING) {
            return reject(state, "TargetReached is only valid in POSITIONING")
        }
        if (state.shotId == null) {
            return reject(state, "No active shot")
        }
        if (state.runtimeMode == RuntimeMode.AR_3D &&
            state.tracking != TrackingStatus.TRACKING
        ) {
            return reject(state, "AR tracking is not available for this target")
        }
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.READY_TO_CAPTURE,
                activeCandidateId = event.candidateId,
                guidanceEnabled = true,
                lastError = null
            )
        )
    }

    private fun onTargetLost(
        state: DirectorState,
        event: DirectorEvent.TargetLost
    ): DirectorTransition {
        if (state.phase != DirectorPhase.READY_TO_CAPTURE &&
            state.phase != DirectorPhase.POSITIONING
        ) {
            return noop(state)
        }
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.POSITIONING,
                activeCandidateId = null,
                guidanceEnabled = false,
                lastError = event.reason
            ),
            effects = emptyList()
        )
    }

    private fun onCandidateRejected(
        state: DirectorState,
        event: DirectorEvent.CandidateRejected
    ): DirectorTransition {
        if (state.phase != DirectorPhase.POSITIONING) {
            return reject(state, "CandidateRejected is only valid in POSITIONING")
        }
        val shotId = state.shotId
        return DirectorTransition(
            state = state.copy(
                activeCandidateId = null,
                lastUserFeedback = "candidate_rejected:${event.candidateId}",
                lastError = null
            ),
            effects = if (shotId != null) listOf(DirectorEffect.RequestCandidates(shotId)) else emptyList()
        )
    }

    private fun onSubjectMoved(state: DirectorState): DirectorTransition {
        return when (state.phase) {
            DirectorPhase.POSITIONING,
            DirectorPhase.READY_TO_CAPTURE -> DirectorTransition(
                state = state.copy(
                    phase = DirectorPhase.POSITIONING,
                    activeCandidateId = null,
                    guidanceEnabled = false,
                    lastError = null
                ),
                effects = listOfNotNull(
                    state.shotId?.let { DirectorEffect.RequestCandidates(it) }
                )
            )
            DirectorPhase.CAPTURING -> DirectorTransition(
                state = state.copy(lastDecisionSummary = "subject_moved_during_capture")
            )
            else -> noop(state)
        }
    }

    private fun onTrackingLost(state: DirectorState): DirectorTransition {
        val nextPhase = when (state.phase) {
            DirectorPhase.READY_TO_CAPTURE -> DirectorPhase.POSITIONING
            else -> state.phase
        }
        return DirectorTransition(
            state = state.copy(
                runtimeMode = RuntimeMode.CAMERA_2D,
                tracking = TrackingStatus.LOST,
                guidanceEnabled = false,
                activeCandidateId = null,
                phase = nextPhase
            )
        )
    }

    private fun onTrackingRecovered(state: DirectorState): DirectorTransition {
        return DirectorTransition(
            state = state.copy(
                tracking = TrackingStatus.TRACKING,
                guidanceEnabled = state.runtimeMode == RuntimeMode.AR_3D &&
                    state.phase == DirectorPhase.POSITIONING,
                lastError = null
            ),
            effects = if (state.phase == DirectorPhase.POSITIONING) {
                listOfNotNull(state.shotId?.let { DirectorEffect.RequestCandidates(it) })
            } else {
                emptyList()
            }
        )
    }

    private fun onStartCapture(state: DirectorState): DirectorTransition {
        if (state.phase != DirectorPhase.READY_TO_CAPTURE) {
            return reject(state, "StartCapture is only valid in READY_TO_CAPTURE")
        }
        val shotId = state.shotId ?: return reject(state, "No active shot")
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.CAPTURING,
                lastError = null
            ),
            effects = listOf(DirectorEffect.StartCapture(shotId))
        )
    }

    private fun onCaptureCompleted(
        state: DirectorState,
        event: DirectorEvent.CaptureCompleted
    ): DirectorTransition {
        if (state.phase != DirectorPhase.CAPTURING) {
            return reject(state, "CaptureCompleted is only valid in CAPTURING")
        }
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.REVIEWING,
                lastTakeId = event.takeId ?: state.lastTakeId,
                activeCandidateId = null,
                guidanceEnabled = false,
                lastError = null
            ),
            effects = listOfNotNull(
                state.projectId?.let { DirectorEffect.RecomputeCoverage(it) }
            )
        )
    }

    private fun onCaptureFailed(
        state: DirectorState,
        event: DirectorEvent.CaptureFailed
    ): DirectorTransition {
        if (state.phase != DirectorPhase.CAPTURING) {
            return reject(state, "CaptureFailed is only valid in CAPTURING")
        }
        val nextPhase = if (state.activeCandidateId != null &&
            state.tracking != TrackingStatus.LOST &&
            state.tracking != TrackingStatus.STOPPED
        ) {
            DirectorPhase.READY_TO_CAPTURE
        } else {
            DirectorPhase.POSITIONING
        }
        return DirectorTransition(
            state = state.copy(
                phase = nextPhase,
                lastError = event.reason
            )
        )
    }

    private fun onTakeAccepted(
        state: DirectorState,
        event: DirectorEvent.TakeAccepted
    ): DirectorTransition {
        if (state.phase != DirectorPhase.REVIEWING) {
            return reject(state, "TakeAccepted is only valid in REVIEWING")
        }
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.SHOT_COMPLETED,
                lastTakeId = event.takeId ?: state.lastTakeId,
                activeCandidateId = null,
                guidanceEnabled = false,
                lastError = null
            ),
            effects = listOfNotNull(
                state.projectId?.let { DirectorEffect.RecomputeCoverage(it) },
                state.projectId?.let { DirectorEffect.ResolveNextShot(it) }
            )
        )
    }

    private fun onReviewRejected(
        state: DirectorState,
        feedback: String
    ): DirectorTransition {
        if (state.phase != DirectorPhase.REVIEWING) {
            return reject(state, "Review decision is only valid in REVIEWING")
        }
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.POSITIONING,
                activeCandidateId = null,
                guidanceEnabled = false,
                lastUserFeedback = feedback,
                lastError = null
            ),
            effects = listOfNotNull(
                state.shotId?.let { DirectorEffect.RequestCandidates(it) }
            )
        )
    }

    private fun onSkipShot(state: DirectorState): DirectorTransition {
        val allowed = setOf(
            DirectorPhase.SCOUTING,
            DirectorPhase.POSITIONING,
            DirectorPhase.READY_TO_CAPTURE,
            DirectorPhase.REVIEWING
        )
        if (state.phase !in allowed) {
            return reject(state, "UserSkipShot is not allowed in ${state.phase}")
        }
        val projectId = state.projectId ?: return reject(state, "No project")
        val sceneId = state.sceneId ?: return reject(state, "No active scene")
        val shotId = state.shotId ?: return reject(state, "No active shot")
        val planVersion = state.planVersion ?: return reject(state, "No plan version")
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.NEXT_SHOT,
                activeCandidateId = null,
                guidanceEnabled = false,
                lastUserFeedback = "shot_skipped",
                lastError = null
            ),
            effects = listOf(
                DirectorEffect.MarkShotSkipped(projectId, sceneId, shotId, planVersion),
                DirectorEffect.RecomputeCoverage(projectId),
                DirectorEffect.ResolveNextShot(projectId)
            )
        )
    }

    private fun onPause(state: DirectorState): DirectorTransition {
        if (state.phase == DirectorPhase.CAPTURING) {
            return reject(state, "Pause is not allowed while capturing")
        }
        if (state.phase == DirectorPhase.PAUSED ||
            state.phase == DirectorPhase.COMPLETED
        ) {
            return noop(state)
        }
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.PAUSED,
                pausedFromPhase = state.phase,
                guidanceEnabled = false
            )
        )
    }

    private fun onResume(state: DirectorState): DirectorTransition {
        if (state.phase != DirectorPhase.PAUSED) {
            return reject(state, "UserResume is only valid in PAUSED")
        }
        return DirectorTransition(
            state = state.copy(
                phase = state.pausedFromPhase ?: DirectorPhase.PLANNING,
                pausedFromPhase = null
            )
        )
    }

    private fun onUserReplan(
        state: DirectorState,
        event: DirectorEvent.UserReplanProject
    ): DirectorTransition {
        return DirectorTransition(
            state = state.copy(
                phase = DirectorPhase.PLANNING,
                pausedFromPhase = null,
                guidanceEnabled = false,
                activeCandidateId = null,
                lastUserFeedback = "replan_requested:${event.instruction}",
                lastError = null
            ),
            effects = listOf(DirectorEffect.StopCapture)
        )
    }

    private fun onAllRequiredShotsDone(state: DirectorState): DirectorTransition {
        if (state.phase != DirectorPhase.SHOT_COMPLETED &&
            state.phase != DirectorPhase.NEXT_SHOT
        ) {
            return noop(state)
        }
        return DirectorTransition(
            state.copy(
                phase = DirectorPhase.PROJECT_REVIEW,
                guidanceEnabled = false,
                activeCandidateId = null
            ),
            effects = listOfNotNull(
                state.projectId?.let { DirectorEffect.RecomputeCoverage(it) }
            )
        )
    }

    private fun onFinishProject(
        state: DirectorState,
        context: DirectorContext
    ): DirectorTransition {
        if (state.phase != DirectorPhase.PROJECT_REVIEW) {
            return reject(state, "FinishProject is only valid in PROJECT_REVIEW")
        }
        val coverage = context.coverage
            ?: return reject(state, "No coverage report bound")
        if (coverage.projectId != state.projectId || coverage.planVersion != state.planVersion) {
            return reject(state, "Coverage report is stale")
        }
        if (coverage.missingRequiredShotIds.isNotEmpty()) {
            return reject(state, "Required shots are still missing")
        }
        return DirectorTransition(
            state.copy(
                phase = DirectorPhase.COMPLETED,
                activeCandidateId = null,
                guidanceEnabled = false,
                lastError = null
            ),
            effects = listOf(DirectorEffect.RecomputeCoverage(coverage.projectId))
        )
    }

    private fun onSelectShot(
        state: DirectorState,
        event: DirectorEvent.SelectShot,
        context: DirectorContext
    ): DirectorTransition {
        if (state.phase != DirectorPhase.PROJECT_REVIEW &&
            state.phase != DirectorPhase.PLANNING
        ) {
            return reject(state, "SelectShot is only valid in PLANNING or PROJECT_REVIEW")
        }
        val plan = context.plan ?: return reject(state, "No project plan bound")
        val shot = findShot(plan, event.shotId) ?: return reject(state, "Shot not found")
        return DirectorTransition(
            state = state.copy(
                projectId = plan.id,
                planVersion = plan.planVersion,
                sceneId = shot.first.id,
                shotId = shot.second.id,
                phase = DirectorPhase.POSITIONING,
                guidanceEnabled = false,
                activeCandidateId = null,
                lastError = null
            ),
            effects = listOf(DirectorEffect.RequestCandidates(shot.second.id))
        )
    }

    private fun onNextShotResolved(
        state: DirectorState,
        event: DirectorEvent.NextShotResolved
    ): DirectorTransition {
        if (state.phase != DirectorPhase.NEXT_SHOT &&
            state.phase != DirectorPhase.SHOT_COMPLETED
        ) {
            return reject(state, "NextShotResolved is only valid in SHOT_COMPLETED/NEXT_SHOT")
        }
        if (event.shotId == null) {
            return DirectorTransition(
                state.copy(
                    phase = DirectorPhase.PROJECT_REVIEW,
                    guidanceEnabled = false,
                    activeCandidateId = null,
                    lastError = null
                )
            )
        }
        return DirectorTransition(
            state = state.copy(
                sceneId = event.sceneId,
                shotId = event.shotId,
                phase = DirectorPhase.POSITIONING,
                guidanceEnabled = false,
                activeCandidateId = null,
                lastError = null,
                liveStatus = LiveStatus.IDLE,
                liveAnalysis = null,
                liveAnalysisContext = null,
                liveErrorCode = null,
                liveErrorMessage = null,
                liveRequestProviderId = null,
                liveAnalysisProviderId = null,
                liveResultContext = null,
                directingMode = when {
                    state.directingMode == DirectingMode.DIALOGUE -> DirectingMode.DIALOGUE
                    state.directorModeEnabled -> DirectingMode.DIRECTING
                    else -> DirectingMode.OBSERVING
                }
            ),
            effects = listOf(DirectorEffect.RequestCandidates(event.shotId))
        )
    }

    private fun reject(state: DirectorState, message: String): DirectorTransition =
        DirectorTransition(state = state.copy(lastError = message), accepted = false)

    private fun noop(state: DirectorState): DirectorTransition =
        DirectorTransition(state = state)

    private fun firstAvailableShot(
        plan: Project,
        coverage: CoverageReport?
    ): Pair<com.scenecue.domain.model.Scene, Shot>? {
        for (scene in plan.scenes.sortedBy { it.order }) {
            for (shot in scene.shots.sortedBy { it.order }) {
                if (!shot.required) continue
                val status = coverage?.scenes
                    ?.firstOrNull { it.sceneId == scene.id }
                    ?.shots
                    ?.firstOrNull { it.shotId == shot.id }
                    ?.status
                if (status != CoverageStatus.COVERED && status != CoverageStatus.SKIPPED) {
                    return scene to shot
                }
            }
        }
        val anyScene = plan.scenes.sortedBy { it.order }.firstOrNull() ?: return null
        val anyShot = anyScene.shots.sortedBy { it.order }.firstOrNull() ?: return null
        return anyScene to anyShot
    }

    private fun findShot(plan: Project, shotId: String): Pair<com.scenecue.domain.model.Scene, Shot>? {
        plan.scenes.forEach { scene ->
            scene.shots.firstOrNull { it.id == shotId }?.let { return scene to it }
        }
        return null
    }
}
