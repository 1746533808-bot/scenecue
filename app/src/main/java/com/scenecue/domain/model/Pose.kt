package com.scenecue.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class Pose(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float
)

@Serializable
data class PoseTrack(
    val takeId: String,
    val cameraMode: CameraMode,
    val startMonotonicNs: Long,
    val endMonotonicNs: Long? = null,
    val samples: List<PoseSample> = emptyList()
)

@Serializable
data class PoseSample(
    val monotonicNs: Long,
    val arFrameTimestampNs: Long? = null,
    val tracking: TrackingStatus,
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    val intrinsics: CameraIntrinsics? = null
)
