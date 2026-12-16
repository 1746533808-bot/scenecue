package com.scenecue.platform.camera

enum class CameraCaptureMode { PHOTO, VIDEO }

data class CameraControlState(
    val ready: Boolean = false,
    val captureMode: CameraCaptureMode = CameraCaptureMode.VIDEO,
    val zoomRatio: Float = 1f,
    val minZoomRatio: Float = 1f,
    val maxZoomRatio: Float = 1f,
    val focalLengthMm: Int? = null,
    val minFocalLengthMm: Int? = null,
    val maxFocalLengthMm: Int? = null,
    val exposureIndex: Int = 0,
    val minExposureIndex: Int = 0,
    val maxExposureIndex: Int = 0,
    val exposureEv: Float = 0f,
    val exposureSupported: Boolean = false,
    val focusActive: Boolean = false,
    val photoCapturing: Boolean = false
)
