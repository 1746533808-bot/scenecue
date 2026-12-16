package com.scenecue.domain.engine

import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.LiveStatus
import com.scenecue.domain.model.DirectorPhase
import com.scenecue.domain.model.RuntimeMode
import com.scenecue.domain.model.TrackingStatus

/**
 * DirectorEngine session state. Project plan/takes/coverage remain the source of truth;
 * this state contains only the current decision context.
 */
data class DirectorState(
    val projectId: String? = null,
    val planVersion: Int? = null,
    val phase: DirectorPhase = DirectorPhase.PLANNING,
    val runtimeMode: RuntimeMode = RuntimeMode.CAMERA_2D,
    val sceneId: String? = null,
    val shotId: String? = null,
    val tracking: TrackingStatus = TrackingStatus.UNKNOWN,
    val guidanceEnabled: Boolean = false,
    val activeCandidateId: String? = null,
    val lastTakeId: String? = null,
    val lastDecisionSummary: String? = null,
    val lastDecisionAtMs: Long? = null,
    val lastUserFeedback: String? = null,
    val lastError: String? = null,
    val pausedFromPhase: DirectorPhase? = null,
    val liveStatus: LiveStatus = LiveStatus.IDLE,
    val liveAnalysis: LiveAnalysis? = null,
    val liveAnalysisContext: LiveShotContext? = null,
    val liveErrorCode: String? = null,
    val liveErrorMessage: String? = null,
    val liveRequestProviderId: String? = null,
    val liveAnalysisProviderId: String? = null,
    val liveResultContext: LiveShotContext? = null,
    val directorModeEnabled: Boolean = false,
    val directingMode: DirectingMode = DirectingMode.OBSERVING
)
