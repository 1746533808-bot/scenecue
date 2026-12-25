package com.scenecue.domain.live

import kotlinx.serialization.Serializable

/**
 * Stable G1 Live analysis protocol (schemaVersion 1.0).
 *
 * This is a runtime DTO, not part of Data Schema v1 persistence. Spatial information is
 * qualitative only; approximateBox is a normalized frame-space hint, never a 3D measurement.
 */
@Serializable
data class LiveAnalysis(
    val schemaVersion: String = "1.0",
    val analysisStatus: AnalysisStatus = AnalysisStatus.OK,
    val sceneDescription: String,
    val subjects: List<ObservedSubject> = emptyList(),
    val spatialRelations: List<SpatialRelation> = emptyList(),
    val currentFrameAnalysis: CurrentFrameAnalysis,
    val shotGoalMatch: ShotGoalMatch,
    val directorDecision: DirectorDecision,
    val nextShotSuggestion: NextShotSuggestion? = null,
    val confidence: Float,
    val anomalies: List<AnalysisAnomaly> = emptyList()
)

@Serializable
data class ObservedSubject(
    val planSubjectId: String? = null,
    val label: String,
    val description: String? = null,
    val approximateBox: NormalizedBox? = null,
    val confidence: Float? = null
)

@Serializable
data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

@Serializable
data class SpatialRelation(
    val subjectRefs: List<String> = emptyList(),
    val relation: String,
    val description: String,
    val confidence: Float? = null
)

@Serializable
data class CurrentFrameAnalysis(
    val summary: String,
    val compositionIssues: List<String> = emptyList(),
    val lightingIssues: List<String> = emptyList(),
    val clarityIssues: List<String> = emptyList(),
    val notes: String? = null
)

@Serializable
data class ShotGoalMatch(
    val status: GoalMatchStatus,
    val score: Float? = null,
    val matched: List<String> = emptyList(),
    val missing: List<String> = emptyList()
)

@Serializable
data class DirectorDecision(
    val action: DirectorAction,
    val instruction: String,
    val reason: String,
    val priority: Float = 0.5f,
    val stepCompleted: Boolean? = null
)

@Serializable
data class NextShotSuggestion(
    val suggestedShotId: String? = null,
    val title: String,
    val reason: String? = null
)

@Serializable
data class AnalysisAnomaly(
    val code: String,
    val message: String,
    val severity: AnomalySeverity = AnomalySeverity.WARNING
)

enum class AnalysisStatus { OK, PARTIAL, LOW_CONFIDENCE, UNABLE }

enum class GoalMatchStatus { MATCH, PARTIAL, MISMATCH, UNKNOWN }

enum class DirectorAction {
    KEEP_FRAMING, ADJUST_FRAMING, MOVE_CAMERA, WAIT, SHOOT_NOW, RETRY, ASK_USER, NONE
}

enum class AnomalySeverity { INFO, WARNING, ERROR }

/**
 * Unknown model-supplied planSubjectId must not be attached to a project subject.
 * Downgrade it to a plain text subject instead of faking a link.
 */
fun LiveAnalysis.sanitizeSubjectIds(knownSubjectIds: Set<String>): LiveAnalysis =
    copy(
        subjects = subjects.map { subject ->
            val id = subject.planSubjectId
            if (id != null && id !in knownSubjectIds) {
                subject.copy(planSubjectId = null)
            } else {
                subject
            }
        }
    )
