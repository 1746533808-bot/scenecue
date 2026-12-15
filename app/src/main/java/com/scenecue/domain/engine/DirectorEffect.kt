package com.scenecue.domain.engine

import com.scenecue.domain.model.Project

/** Side effects requested by the pure reducer; DirectorEngine executes them. */
sealed interface DirectorEffect {
    data object StopCapture : DirectorEffect
    data class SavePlanSnapshot(val project: Project) : DirectorEffect
    data class MarkShotSkipped(
        val projectId: String,
        val sceneId: String,
        val shotId: String,
        val planVersion: Int
    ) : DirectorEffect
    data class RecomputeCoverage(val projectId: String) : DirectorEffect
    data class RequestCandidates(val shotId: String) : DirectorEffect
    data class StartCapture(val shotId: String) : DirectorEffect
    data class ResolveNextShot(val projectId: String) : DirectorEffect
}

data class DirectorTransition(
    val state: DirectorState,
    val effects: List<DirectorEffect> = emptyList(),
    val accepted: Boolean = true
)
