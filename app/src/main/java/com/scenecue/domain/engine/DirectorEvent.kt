package com.scenecue.domain.engine

import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.model.Project

sealed interface DirectorEvent {
    data object PlanConfirmed : DirectorEvent
    data class PlanRevised(val project: Project) : DirectorEvent
    data object StartScouting : DirectorEvent
    data object MapReady : DirectorEvent
    data object Use2D : DirectorEvent
    data object EnterAr3D : DirectorEvent
    data class Enter2DFineTune(val reason: String? = null) : DirectorEvent
    data class TargetReached(val candidateId: String) : DirectorEvent
    data class TargetLost(val reason: String) : DirectorEvent
    data class CandidateRejected(val candidateId: String) : DirectorEvent
    data object SubjectMoved : DirectorEvent
    data object TrackingLost : DirectorEvent
    data object TrackingRecovered : DirectorEvent
    data object StartCapture : DirectorEvent
    data class CaptureCompleted(val takeId: String? = null) : DirectorEvent
    data class CaptureFailed(val reason: String) : DirectorEvent
    data class TakeAccepted(val takeId: String? = null) : DirectorEvent
    data object TakeRejected : DirectorEvent
    data object RetakeRequested : DirectorEvent
    data object UserSkipShot : DirectorEvent
    data object UserPause : DirectorEvent
    data object UserResume : DirectorEvent
    data class UserReplanProject(val instruction: String) : DirectorEvent
    data object AllRequiredShotsDone : DirectorEvent
    data object FinishProject : DirectorEvent
    data class SelectShot(val shotId: String) : DirectorEvent
    data class NextShotResolved(val sceneId: String?, val shotId: String?) : DirectorEvent

    data class SwitchLiveShot(val shotId: String) : DirectorEvent
    data class LiveAnalysisStarted(
        val context: LiveShotContext,
        val providerId: String? = null
    ) : DirectorEvent
    data class LiveAnalysisSucceeded(
        val context: LiveShotContext,
        val analysis: LiveAnalysis,
        val providerId: String? = null
    ) : DirectorEvent
    data class LiveAnalysisFailed(
        val context: LiveShotContext,
        val errorCode: String,
        val message: String,
        val providerId: String? = null
    ) : DirectorEvent
    data object StopLive : DirectorEvent
    data object EnterDialogueMode : DirectorEvent
    data object ExitDialogueMode : DirectorEvent
    data class SetDirectorModeEnabled(val enabled: Boolean) : DirectorEvent
}
