package com.scenecue.capture

import kotlin.math.pow
import kotlin.math.roundToLong
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Pure-Kotlin data models and JSON serializers for continuous video + per-frame raw ARCore pose
 * capture (`scenecue-video-capture-1.0`).
 *
 * Strictly NO on-device keyframe filtering and NO pose correction: every frame encoded into
 * `video.mp4` gets a corresponding raw record in `poses.jsonl` linked by `frameIndex`,
 * `timestampNs` (ARCore frame timestamp), and `videoPtsUs` (MP4 presentation timestamp).
 */

const val VIDEO_CAPTURE_FORMAT_VERSION = "scenecue-video-capture-1.0"
const val VIDEO_CAPTURE_WIDTH = 1280
const val VIDEO_CAPTURE_HEIGHT = 720
const val VIDEO_CAPTURE_BITRATE_BPS = 12_000_000
const val VIDEO_CAPTURE_FPS = 30

/** Raw ARCore camera.pose (camera axes: +X right, +Y up, +Z back; quaternion [x, y, z, w]). */
data class RawArPose(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float
)

/** One raw pose record aligned 1:1 with one encoded video frame in `video.mp4`. */
data class VideoPoseRecord(
    val frameIndex: Int,
    val timestampNs: Long,
    val videoPtsUs: Long,
    val tracking: String,
    val pose: PoseWc?,
    val arCorePose: RawArPose?,
    val intrinsics: Intrinsics?,
    val intrinsicsScaled: Boolean,
    val stepTranslationM: Float? = null,
    val stepRotationDeg: Float? = null
)

data class VideoSessionMeta(
    val sceneId: String,
    val sceneName: String,
    val startedAtMs: Long,
    val finishedAtMs: Long,
    val sessionId: String,
    val cameraConfig: String,
    val depthMode: String,
    val focusMode: String,
    val videoFile: String,
    val videoWidth: Int,
    val videoHeight: Int,
    val videoBitrateBps: Int,
    val targetFps: Int,
    val frameCount: Int,
    val trackingFrameCount: Int,
    val droppedFrameCount: Int,
    val durationSec: Float,
    val maxStepTranslationM: Float,
    val interrupted: Boolean,
    val deviceSummary: String,
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val arCoreVersion: String,
    val appVersion: String
)

/** Scale pinhole intrinsics from native ARCore image grid to encoded video resolution. */
fun scaleIntrinsicsToSize(intr: Intrinsics, dstW: Int, dstH: Int): Pair<Intrinsics, Boolean> {
    if (intr.width <= 0 || intr.height <= 0 || dstW <= 0 || dstH <= 0) {
        return intr to false
    }
    if (intr.width == dstW && intr.height == dstH) {
        return intr to false
    }
    val sx = dstW.toFloat() / intr.width.toFloat()
    val sy = dstH.toFloat() / intr.height.toFloat()
    return Intrinsics(
        fx = intr.fx * sx,
        fy = intr.fy * sy,
        cx = intr.cx * sx,
        cy = intr.cy * sy,
        width = dstW,
        height = dstH
    ) to true
}

private fun vr(value: Float, digits: Int = 6): JsonPrimitive {
    if (value.isNaN() || value.isInfinite()) return JsonPrimitive(0.0)
    val scale = 10.0.pow(digits)
    return JsonPrimitive((value.toDouble() * scale).roundToLong() / scale)
}

private fun vrOpt(value: Float?, digits: Int = 6): JsonPrimitive =
    if (value == null) JsonNull else vr(value, digits)

fun rawArPoseToJson(pose: RawArPose): JsonObject = buildJsonObject {
    put("tx", vr(pose.tx))
    put("ty", vr(pose.ty))
    put("tz", vr(pose.tz))
    put("qx", vr(pose.qx))
    put("qy", vr(pose.qy))
    put("qz", vr(pose.qz))
    put("qw", vr(pose.qw))
}

fun videoPoseRecordToJson(rec: VideoPoseRecord): JsonObject = buildJsonObject {
    put("frameIndex", rec.frameIndex)
    put("timestampNs", rec.timestampNs)
    put("videoPtsUs", rec.videoPtsUs)
    put("tracking", rec.tracking)
    put("T_WC", rec.pose?.let { poseToJson(it) } ?: JsonNull)
    put("arCorePose", rec.arCorePose?.let { rawArPoseToJson(it) } ?: JsonNull)
    put("intrinsics", rec.intrinsics?.let { intrinsicsToJson(it) } ?: JsonNull)
    put("intrinsicsScaled", rec.intrinsicsScaled)
    put("stepTranslationM", vrOpt(rec.stepTranslationM, 4))
    put("stepRotationDeg", vrOpt(rec.stepRotationDeg, 3))
}

fun videoManifestToJson(meta: VideoSessionMeta): JsonObject = buildJsonObject {
    put("format", VIDEO_CAPTURE_FORMAT_VERSION)
    put("coordinateSystem", "WORLD_RIGHT_HANDED_METERS_Y_UP")
    put("cameraAxes", "CV_X_RIGHT_Y_DOWN_Z_FORWARD")
    put("scene", buildJsonObject {
        put("id", meta.sceneId)
        put("name", meta.sceneName)
        put("folder", meta.sceneId)
    })
    put("session", buildJsonObject {
        put("id", meta.sessionId)
        put("startedAtMs", meta.startedAtMs)
        put("finishedAtMs", meta.finishedAtMs)
        put("interrupted", meta.interrupted)
    })
    put("capture", buildJsonObject {
        put("mode", "continuous_video_and_pose")
        put("onDeviceKeyframeSelection", false)
        put("onDevicePoseCorrection", false)
        put("cameraConfig", meta.cameraConfig)
        put("depthMode", meta.depthMode)
        put("focusMode", meta.focusMode)
    })
    put("video", buildJsonObject {
        put("file", meta.videoFile)
        put("codec", "video/avc")
        put("width", meta.videoWidth)
        put("height", meta.videoHeight)
        put("bitrateBps", meta.videoBitrateBps)
        put("targetFps", meta.targetFps)
        put("durationSec", vr(meta.durationSec, 3))
        put("imageCropApplied", false)
        put("imageRotationAppliedDeg", 0)
    })
    put("counts", buildJsonObject {
        put("frames", meta.frameCount)
        put("trackingFrames", meta.trackingFrameCount)
        put("droppedFrames", meta.droppedFrameCount)
        put("maxStepTranslationM", vr(meta.maxStepTranslationM, 4))
    })
    put("files", buildJsonObject {
        put("video", meta.videoFile)
        put("poses", "poses.jsonl")
        put("manifest", "manifest.json")
    })
    put("device", buildJsonObject {
        put("summary", meta.deviceSummary)
        put("manufacturer", meta.manufacturer)
        put("model", meta.model)
        put("androidRelease", meta.androidRelease)
        put("sdkInt", meta.sdkInt)
        put("arCoreVersion", meta.arCoreVersion)
        put("appVersion", meta.appVersion)
    })
    put(
        "notes",
        "Each frame encoded into video.mp4 corresponds 1:1 to a line in poses.jsonl via frameIndex, " +
            "videoPtsUs, and ARCore timestampNs. T_WC is camera-to-world in CV axes (+X right, +Y down, +Z forward); " +
            "arCorePose is the raw ARCore camera.pose (+X right, +Y up, +Z back). " +
            "Intrinsics are scaled from ARCore camera.imageIntrinsics to videoWidth x videoHeight. " +
            "No on-device keyframe selection or pose correction is performed; all filtering and BA run offline on PC."
    )
}
