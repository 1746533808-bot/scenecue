package com.scenecue.capture

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCaptureModelsTest {

    @Test
    fun scaleIntrinsicsSameSizeIsUnchanged() {
        val intr = Intrinsics(fx = 1000f, fy = 1002f, cx = 640f, cy = 360f, width = 1280, height = 720)
        val (scaled, didScale) = scaleIntrinsicsToSize(intr, 1280, 720)
        assertFalse(didScale)
        assertEquals(intr, scaled)
    }

    @Test
    fun scaleIntrinsicsFrom1080pTo720pScalesUniformly() {
        val intr = Intrinsics(fx = 1316.2f, fy = 1317.0f, cx = 960.2f, cy = 541.5f, width = 1920, height = 1080)
        val (scaled, didScale) = scaleIntrinsicsToSize(intr, 1280, 720)
        assertTrue(didScale)
        assertEquals(1280, scaled.width)
        assertEquals(720, scaled.height)
        val s = 1280f / 1920f
        assertEquals(intr.fx * s, scaled.fx, 1e-3f)
        assertEquals(intr.fy * s, scaled.fy, 1e-3f)
        assertEquals(intr.cx * s, scaled.cx, 1e-3f)
        assertEquals(intr.cy * s, scaled.cy, 1e-3f)
    }

    @Test
    fun videoPoseRecordSerializesTrackedAndUntrackedFrames() {
        val intr = Intrinsics(fx = 877.4667f, fy = 878.0f, cx = 640.1333f, cy = 361.0f, width = 1280, height = 720)
        val tracked = VideoPoseRecord(
            frameIndex = 1,
            timestampNs = 1_033_333_333L,
            videoPtsUs = 33_333L,
            tracking = "TRACKING",
            pose = PoseWc(tx = 0.12f, ty = 0.01f, tz = -0.05f, qx = 1f, qy = 0f, qz = 0f, qw = 0f),
            arCorePose = RawArPose(tx = 0.12f, ty = 0.01f, tz = -0.05f, qx = 0f, qy = 0f, qz = 0f, qw = 1f),
            intrinsics = intr,
            intrinsicsScaled = true,
            stepTranslationM = 0.0245f,
            stepRotationDeg = 1.25f
        )
        val json = videoPoseRecordToJson(tracked)
        assertEquals(1, json["frameIndex"]!!.jsonPrimitive.int)
        assertEquals(1_033_333_333L, json["timestampNs"]!!.jsonPrimitive.long)
        assertEquals(33_333L, json["videoPtsUs"]!!.jsonPrimitive.long)
        assertEquals("TRACKING", json["tracking"]!!.jsonPrimitive.content)
        assertTrue(json["intrinsicsScaled"]!!.jsonPrimitive.boolean)
        assertEquals(0.12, json["T_WC"]!!.jsonObject["tx"]!!.jsonPrimitive.double, 1e-5)
        assertEquals(0.12, json["arCorePose"]!!.jsonObject["tx"]!!.jsonPrimitive.double, 1e-5)
        assertEquals(1280, json["intrinsics"]!!.jsonObject["width"]!!.jsonPrimitive.int)
        assertEquals(0.0245, json["stepTranslationM"]!!.jsonPrimitive.double, 1e-4)

        val untracked = VideoPoseRecord(
            frameIndex = 2,
            timestampNs = 1_066_666_666L,
            videoPtsUs = 66_666L,
            tracking = "PAUSED",
            pose = null,
            arCorePose = null,
            intrinsics = intr,
            intrinsicsScaled = true
        )
        val uJson = videoPoseRecordToJson(untracked)
        assertEquals("PAUSED", uJson["tracking"]!!.jsonPrimitive.content)
        assertEquals("null", uJson["T_WC"]!!.toString())
        assertEquals("null", uJson["arCorePose"]!!.toString())
        assertEquals("null", uJson["stepTranslationM"]!!.toString())
    }

    @Test
    fun videoManifestContainsExpectedFormatAndPaths() {
        val meta = VideoSessionMeta(
            sceneId = "20261230-173000_room",
            sceneName = "room",
            startedAtMs = 1_700_000_000_000L,
            finishedAtMs = 1_700_000_025_000L,
            sessionId = "sess-test",
            cameraConfig = "1280x720 30fps",
            depthMode = "DISABLED",
            focusMode = "FIXED",
            videoFile = "video.mp4",
            videoWidth = 1280,
            videoHeight = 720,
            videoBitrateBps = 12_000_000,
            targetFps = 30,
            frameCount = 750,
            trackingFrameCount = 745,
            droppedFrameCount = 0,
            durationSec = 25.0f,
            maxStepTranslationM = 0.08f,
            interrupted = false,
            deviceSummary = "OPPO PLV110",
            manufacturer = "OPPO",
            model = "PLV110",
            androidRelease = "15",
            sdkInt = 35,
            arCoreVersion = "1.45.0",
            appVersion = "0.5-g2-debug (6)"
        )
        val m = videoManifestToJson(meta)
        assertEquals(VIDEO_CAPTURE_FORMAT_VERSION, m["format"]!!.jsonPrimitive.content)
        assertEquals("WORLD_RIGHT_HANDED_METERS_Y_UP", m["coordinateSystem"]!!.jsonPrimitive.content)
        assertEquals("CV_X_RIGHT_Y_DOWN_Z_FORWARD", m["cameraAxes"]!!.jsonPrimitive.content)
        assertFalse(m["capture"]!!.jsonObject["onDeviceKeyframeSelection"]!!.jsonPrimitive.boolean)
        assertFalse(m["capture"]!!.jsonObject["onDevicePoseCorrection"]!!.jsonPrimitive.boolean)
        assertEquals("video.mp4", m["files"]!!.jsonObject["video"]!!.jsonPrimitive.content)
        assertEquals("poses.jsonl", m["files"]!!.jsonObject["poses"]!!.jsonPrimitive.content)
        assertEquals(750, m["counts"]!!.jsonObject["frames"]!!.jsonPrimitive.int)
    }
}
