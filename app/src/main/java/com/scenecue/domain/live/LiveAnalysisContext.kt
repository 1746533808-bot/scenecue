package com.scenecue.domain.live

import com.scenecue.domain.model.DurationRange
import com.scenecue.domain.model.FramingSpec
import kotlinx.serialization.Serializable

/**
 * Control context sent with every Live analysis request. Built from the current
 * Project/Scene/Shot plus the frame being analyzed. Responses are bound to this context by
 * the app; model-returned IDs are never trusted.
 */
@Serializable
data class LiveShotContext(
    val projectId: String,
    val planVersion: Int,
    val sceneId: String,
    val shotId: String,
    val shotTitle: String,
    val shotType: String,
    val angle: String,
    val targetSubjectIds: List<String> = emptyList(),
    val requirements: List<String> = emptyList(),
    val frameId: Long,
    val frameTimestampMs: Long,
    val projectTitle: String = "",
    val projectBrief: String = "",
    val projectGoal: String = "",
    val projectStyle: String? = null,
    val targetDurationSec: Int? = null,
    val sceneTitle: String = "",
    val sceneDescription: String? = null,
    val shotPurpose: String? = null,
    val actionDescription: String? = null,
    val targetSubjectNames: List<String> = emptyList(),
    val framing: FramingSpec = FramingSpec(),
    val durationRange: DurationRange? = null,
    val acceptanceNotes: List<String> = emptyList(),
    val localMetricsSummary: String? = null,
    val lockedStepInstruction: String? = null,
    val spatialGuidanceSummary: String? = null,
    val deviceOrientation: String? = null
)

/** True when both contexts refer to the same project version, scene and shot. */
fun LiveShotContext.sameShot(other: LiveShotContext): Boolean =
    projectId == other.projectId &&
        planVersion == other.planVersion &&
        sceneId == other.sceneId &&
        shotId == other.shotId

enum class LiveStatus { IDLE, ANALYZING, READY, ERROR, STOPPED }
