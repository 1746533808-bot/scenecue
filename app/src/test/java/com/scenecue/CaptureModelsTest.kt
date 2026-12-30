package com.scenecue

import com.scenecue.capture.CaptureMath
import com.scenecue.capture.DepthRef
import com.scenecue.capture.FrameRecord
import com.scenecue.capture.Intrinsics
import com.scenecue.capture.PoseWc
import com.scenecue.capture.toJson
import com.scenecue.capture.validateScene
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureModelsTest {

    private val intrinsics = Intrinsics(fx = 1400f, fy = 1400f, cx = 960f, cy = 540f, width = 1920, height = 1080)

    private fun quatY(deg: Float): FloatArray {
        val half = Math.toRadians(deg.toDouble()) / 2.0
        return floatArrayOf(0f, sin(half).toFloat(), 0f, cos(half).toFloat())
    }

    private fun poseAt(tx: Float, ty: Float, tz: Float, yawDeg: Float = 0f): PoseWc {
        val q = quatY(yawDeg)
        return PoseWc(tx, ty, tz, q[0], q[1], q[2], q[3])
    }

    private fun record(
        frameId: String,
        split: String,
        label: String? = null,
        stopId: String? = null,
        burstIndex: Int? = null,
        pose: PoseWc,
        origin: PoseWc,
        timestampNs: Long,
        sharpness: Float = 80f,
        depth: DepthRef? = null
    ): FrameRecord {
        val offset = CaptureMath.offsetFromOrigin(origin, pose)
        val isEval = split == "eval"
        return FrameRecord(
            frameId = frameId,
            split = split,
            file = if (isEval) "eval/eval_$label.jpg" else "input/$frameId.jpg",
            label = label,
            stopId = stopId,
            burstIndex = burstIndex,
            jpegQuality = 95,
            jpegBytes = 1_500_000L,
            width = 1920,
            height = 1080,
            timestampNs = timestampNs,
            rgbTimestampNs = timestampNs,
            rgbFrameDeltaMs = 0.1f,
            tracking = "TRACKING",
            pose = pose,
            intrinsics = intrinsics,
            sharpness = sharpness,
            depth = if (isEval) null else depth,
            offset = offset,
            evalTargetErrorM = label?.let { CaptureMath.evalTargetErrorM(it, offset) },
            evalOrientationErrorDeg = if (isEval) offset.rotationDeg else null
        )
    }

    private fun buildGoodScene(): Pair<List<FrameRecord>, PoseWc> {
        val origin = poseAt(0f, 0f, 0f)
        val stops = listOf(-0.75f, -0.55f, -0.35f, -0.15f, 0.15f, 0.35f, 0.55f, 0.75f)
        val records = mutableListOf<FrameRecord>()
        var ts = 1_000_000_000L
        var seq = 1
        val depth = DepthRef(160, 90, "depth/x.bin", "confidence/x.bin", ts, ts, 1.0f)
        stops.forEachIndexed { sIdx, dx ->
            val stopId = "s%02d".format(sIdx + 1)
            var lastTs = 0L
            for (b in 1..4) {
                ts += 450_000_000L
                lastTs = ts
                val jitter = ((b - 2) * 0.0005f)
                val pose = poseAt(dx + jitter, 0.001f * (b - 2), 0.002f, yawDeg = 1.5f)
                records += record(
                    frameId = "input-%04d".format(seq++),
                    split = "input",
                    stopId = stopId,
                    burstIndex = b,
                    pose = pose,
                    origin = origin,
                    timestampNs = ts,
                    sharpness = 70f + b * 5f,
                    depth = depth
                )
            }
            ts = lastTs + 2_000_000_000L
        }
        val evalOrigin = record("eval-origin", "eval", "origin", pose = poseAt(0.01f, 0f, 0.01f, 1f), origin = origin, timestampNs = ts + 1_000_000_000L, sharpness = 88f)
        val evalLeft = record("eval-left", "eval", "left", pose = poseAt(-0.50f, 0.005f, 0.01f, 1f), origin = origin, timestampNs = ts + 2_000_000_000L, sharpness = 86f)
        val evalRight = record("eval-right", "eval", "right", pose = poseAt(0.49f, 0f, 0.01f, 1f), origin = origin, timestampNs = ts + 3_000_000_000L, sharpness = 90f)
        records += listOf(evalOrigin, evalLeft, evalRight)
        return records to origin
    }

    @Test
    fun offsetUsesOriginCameraAxes() {
        val origin = poseAt(0f, 0f, 0f)
        val offset = CaptureMath.offsetFromOrigin(origin, poseAt(0.5f, 0f, 0.1f, 0f))
        assertEquals(0.5f, offset.dxRight, 1e-4f)
        assertEquals(0f, offset.dyDown, 1e-4f)
        assertEquals(0.1f, offset.dzForward, 1e-4f)
        assertEquals(0f, offset.rotationDeg, 1e-2f)
    }

    @Test
    fun offsetHandlesRotatedOrigin() {
        // Origin camera yawed +90deg about world Y: its +X (right) points along world -Z.
        val origin = poseAt(0f, 0f, 0f, yawDeg = 90f)
        val current = poseAt(0f, 0f, -1f, yawDeg = 90f)
        val offset = CaptureMath.offsetFromOrigin(origin, current)
        assertEquals(1f, offset.dxRight, 1e-4f)
        assertEquals(0f, offset.dzForward, 1e-4f)
        assertEquals(0f, offset.rotationDeg, 1e-2f)
    }

    @Test
    fun rotationAngleIsSymmetricAndMatchesYaw() {
        val a = poseAt(0f, 0f, 0f, 0f)
        val b = poseAt(0f, 0f, 0f, 90f)
        assertEquals(90f, CaptureMath.rotationAngleDeg(a, b), 1e-2f)
        assertEquals(90f, CaptureMath.rotationAngleDeg(b, a), 1e-2f)
    }

    @Test
    fun arCoreToCvPoseConversionKeepsTranslation() {
        val pose = PoseWc.fromArCore(0.1f, 0.2f, 0.3f, 0f, 0f, 0f, 1f)
        assertEquals(0.1f, pose.tx, 1e-6f)
        assertEquals(0.2f, pose.ty, 1e-6f)
        assertEquals(0.3f, pose.tz, 1e-6f)
        // ARCore identity camera -> CV quaternion 180deg about X: (1,0,0,0)
        assertEquals(1f, abs(pose.qx), 1e-5f)
        assertEquals(0f, pose.qw, 1e-5f)
    }

    @Test
    fun evalCheckAcceptsInToleranceAndRejectsOffsets() {
        val ok = CaptureMath.evalCheck("left", com.scenecue.capture.OriginOffset(-0.50f, 0f, 0.02f, 2f))
        assertTrue(ok.ok)
        val badPos = CaptureMath.evalCheck("left", com.scenecue.capture.OriginOffset(-0.20f, 0f, 0.02f, 2f))
        assertFalse(badPos.ok)
        val badRot = CaptureMath.evalCheck("origin", com.scenecue.capture.OriginOffset(0f, 0f, 0f, 12f))
        assertFalse(badRot.ok)
        val badFwd = CaptureMath.evalCheck("right", com.scenecue.capture.OriginOffset(0.50f, 0f, 0.30f, 2f))
        assertFalse(badFwd.ok)
    }

    @Test
    fun sharpnessDistinguishesStructuredAndUniformLuma() {
        val w = 640
        val h = 480
        val uniform = ByteArray(w * h + w * h / 2) { 128.toByte() }
        assertEquals(0f, CaptureMath.lumaSharpness(uniform, w, h), 1e-3f)

        val sharp = ByteArray(w * h + w * h / 2)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val v = if (((x / 4) + (y / 4)) % 2 == 0) 40 else 220
                sharp[y * w + x] = v.toByte()
            }
        }
        val soft = sharp.copyOf()
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val i = y * w + x
                val avg = ((sharp[i - 1].toInt() and 0xFF) + (sharp[i + 1].toInt() and 0xFF) +
                    (sharp[i - w].toInt() and 0xFF) + (sharp[i + w].toInt() and 0xFF)) / 4
                soft[i] = avg.toByte()
            }
        }
        val sharpScore = CaptureMath.lumaSharpness(sharp, w, h)
        val softScore = CaptureMath.lumaSharpness(soft, w, h)
        assertTrue("sharp score should be high: $sharpScore", sharpScore > 100f)
        assertTrue("soft score $softScore should be below sharp score $sharpScore", softScore < sharpScore * 0.5f)
    }

    @Test
    fun goodScenePassesValidation() {
        val (records, origin) = buildGoodScene()
        val report = validateScene(records, origin, interrupted = false)
        assertEquals("FAIL checks: " + report.problems(10), "PASS", report.overall)
        assertEquals(32, records.count { it.split == "input" })
        assertEquals(8, report.metrics["inputStops"]?.toInt())
        assertTrue(report.metrics["baselineM"]!!.toFloat() in 1.49f..1.51f)
    }

    @Test
    fun validationFailsOnMissingEvalAndFewFrames() {
        val (records, origin) = buildGoodScene()
        val reduced = records.filter { it.split == "input" }.take(12) + records.filter { it.label == "origin" }
        val report = validateScene(reduced, origin, interrupted = false)
        assertEquals("FAIL", report.overall)
        val failedIds = report.checks.filter { it.status == "FAIL" }.map { it.id }
        assertTrue(failedIds.contains("frames.input.count"))
        assertTrue(failedIds.contains("frames.eval.complete"))
        assertTrue(failedIds.contains("eval.positions"))
    }

    @Test
    fun validationFailsWhenOnlyRotatingInPlace() {
        val origin = poseAt(0f, 0f, 0f)
        val records = mutableListOf<FrameRecord>()
        var ts = 1_000_000_000L
        var seq = 1
        for (i in 0 until 32) {
            ts += 400_000_000L
            val pose = poseAt(0f, 0f, 0f, yawDeg = -10f + i * 0.6f)
            records += record("input-%04d".format(seq++), "input", stopId = "s%02d".format(i / 4 + 1), burstIndex = i % 4 + 1, pose = pose, origin = origin, timestampNs = ts)
        }
        records += record("eval-origin", "eval", "origin", pose = origin, origin = origin, timestampNs = ts + 1_000_000_000L)
        records += record("eval-left", "eval", "left", pose = poseAt(-0.5f, 0f, 0f), origin = origin, timestampNs = ts + 2_000_000_000L)
        records += record("eval-right", "eval", "right", pose = poseAt(0.5f, 0f, 0f), origin = origin, timestampNs = ts + 3_000_000_000L)
        val report = validateScene(records, origin, interrupted = false)
        val baseline = report.checks.first { it.id == "pose.baseline" }
        assertEquals("FAIL", baseline.status)
    }

    @Test
    fun validationFailsOnPoseJump() {
        val (records, origin) = buildGoodScene()
        val mutated = records.mapIndexed { idx, rec ->
            if (idx == 16) rec.copy(pose = rec.pose.copy(tx = rec.pose.tx + 0.9f)) else rec
        }
        val report = validateScene(mutated, origin, interrupted = false)
        val cont = report.checks.first { it.id == "pose.continuity" }
        assertEquals("FAIL", cont.status)
    }

    @Test
    fun validationFailsWhenInterruptedOrBadEvalPosition() {
        val (records, origin) = buildGoodScene()
        val interrupted = validateScene(records, origin, interrupted = true)
        assertEquals("FAIL", interrupted.checks.first { it.id == "session.continuous" }.status)

        val badEval = records.map { rec ->
            if (rec.label == "left") rec.copy(pose = poseAt(-0.2f, 0f, 0f), offset = CaptureMath.offsetFromOrigin(origin, poseAt(-0.2f, 0f, 0f)))
            else rec
        }
        val report = validateScene(badEval, origin, interrupted = false)
        assertEquals("FAIL", report.checks.first { it.id == "eval.positions" }.status)
        assertEquals("FAIL", report.checks.first { it.id == "eval.separation" }.status)
    }

    @Test
    fun validationWarnsOnBlurryFrameInStop() {
        val (records, origin) = buildGoodScene()
        val mutated = records.map { rec ->
            if (rec.frameId == "input-0003") rec.copy(sharpness = 5f) else rec
        }
        val report = validateScene(mutated, origin, interrupted = false)
        val sharp = report.checks.first { it.id == "sharpness.quality" }
        assertEquals("WARN", sharp.status)
    }

    @Test
    fun jsonSerializationIsStable() {
        val (records, origin) = buildGoodScene()
        val report = validateScene(records, origin, interrupted = false)
        val json = record(
            "input-0001", "input", stopId = "s01", burstIndex = 1,
            pose = poseAt(0.1f, 0f, 0f), origin = origin, timestampNs = 123L
        ).toJson()
        val parsed = Json.parseToJsonElement(json.toString()).jsonObject
        assertEquals("input-0001", parsed["frameId"]!!.jsonPrimitive.content)
        assertEquals(1920f, parsed["intrinsics"]!!.jsonObject["width"]!!.jsonPrimitive.content.toFloat(), 0f)
        assertTrue(parsed.containsKey("T_WC"))
        assertTrue(parsed["evalTargetErrorM"] != null)

        val reportJson = Json.parseToJsonElement(report.toJson(origin, records.size).toString()).jsonObject
        assertEquals("PASS", reportJson["overall"]!!.jsonPrimitive.content)
        assertEquals(records.size, reportJson["frames"]!!.jsonPrimitive.content.toInt())
    }
}
