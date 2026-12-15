package com.scenecue.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class Shot(
    val id: String,
    val sceneId: String,
    val order: Int,
    val title: String,
    val purpose: String? = null,
    val mediaType: ShotMediaType = ShotMediaType.VIDEO,
    val required: Boolean = true,
    val priority: Float = 0.5f,
    val targetSubjectIds: List<String> = emptyList(),
    val shotType: ShotType,
    val angle: ShotAngle = ShotAngle.EYE_LEVEL,
    val framing: FramingSpec = FramingSpec(),
    val durationRange: DurationRange? = null,
    val actionDescription: String? = null,
    val requirements: List<String> = emptyList(),
    val continuity: ShotContinuity = ShotContinuity(),
    val camera: CameraRequirements = CameraRequirements(),
    val acceptanceNotes: List<String> = emptyList()
)

@Serializable
data class FramingSpec(
    val subjectFrameRatioMin: Float? = null,
    val subjectFrameRatioMax: Float? = null,
    val headroomRatioMin: Float? = null,
    val ruleOfThirds: Boolean? = null,
    val notes: String? = null
)

@Serializable
data class DurationRange(
    val minMs: Long,
    val maxMs: Long
)

@Serializable
data class ShotContinuity(
    val keepDialogueAxis: Boolean? = null,
    val keepScreenDirection: Boolean? = null,
    val relatedShotIds: List<String> = emptyList(),
    val notes: String? = null
)

@Serializable
data class CameraRequirements(
    val fixedFocalLengthMm: Float? = null,
    val allowZoom: Boolean = false,
    val preferredCameraHeightM: Float? = null,
    val minDistanceM: Float? = null,
    val maxDistanceM: Float? = null
)
