package com.scenecue.domain.model

import com.scenecue.domain.continuity.ShotVisualFingerprint
import kotlinx.serialization.Serializable

@Serializable
data class Take(
    val id: String,
    val projectId: String,
    val sceneId: String,
    val shotId: String,
    val planVersion: Int,
    val assetUri: String,
    val mediaType: ShotMediaType,
    val durationMs: Long? = null,
    val recordedAt: Long,
    val capture: CaptureMeta? = null,
    val quality: TakeQuality? = null,
    val semantic: TakeSemantic? = null,
    val visualFingerprint: ShotVisualFingerprint? = null,
    val status: TakeStatus = TakeStatus.PENDING_REVIEW,
    val userNote: String? = null
)

@Serializable
data class CaptureMeta(
    val cameraMode: CameraMode,
    val arMapVersion: Int? = null,
    val poseTrackPath: String? = null,
    val hasAudio: Boolean = false,
    val startMonotonicNs: Long? = null,
    val endMonotonicNs: Long? = null,
    val trackingAtStart: TrackingStatus? = null,
    val trackingAtEnd: TrackingStatus? = null,
    val intrinsics: CameraIntrinsics? = null,
    val error: String? = null
)

@Serializable
data class CameraIntrinsics(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val width: Int,
    val height: Int
)

@Serializable
data class TakeQuality(
    val sharpness: Float? = null,
    val exposureScore: Float? = null,
    val stabilityScore: Float? = null,
    val subjectInFrame: Boolean? = null,
    val analyzedAt: Long? = null
)

@Serializable
data class TakeSemantic(
    val summary: String? = null,
    val intentMatch: Float? = null,
    val issues: List<String> = emptyList(),
    val model: String? = null,
    val promptVersion: String? = null,
    val analyzedAt: Long? = null,
    val confidence: Float? = null
)
