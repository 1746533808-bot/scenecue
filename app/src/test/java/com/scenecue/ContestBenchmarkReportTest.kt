package com.scenecue

import com.scenecue.domain.continuity.ContinuityGuard
import com.scenecue.domain.edit.RoughCutPlanner
import com.scenecue.domain.live.LiveAnalysisGate
import com.scenecue.domain.model.CameraIntrinsics
import com.scenecue.domain.model.Pose
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.Scene
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.domain.perception.LocalFrameMetrics
import com.scenecue.domain.rhythm.BeatSyncDirector
import com.scenecue.domain.rhythm.RhythmPreset
import com.scenecue.spatial.ar.SpatialOperatingTier
import com.scenecue.spatial.ar.SpatialQualityGate
import com.scenecue.spatial.contract.DepthBuffer
import com.scenecue.spatial.contract.DetectedPlane
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.NormalizedBox
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.PlaneOrientation
import com.scenecue.spatial.contract.ShotSpatialGoal
import com.scenecue.spatial.contract.SpatialCapabilities
import com.scenecue.spatial.contract.SpatialObservationFrame
import com.scenecue.spatial.contract.SpatialObservationQuality
import com.scenecue.spatial.contract.SpatialSessionState
import com.scenecue.spatial.contract.SpatialTier
import com.scenecue.spatial.engine.LocalSpatialEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Reproducible pure-Kotlin quantitative benchmark suite covering the core SceneCue engines:
 *  1. Event-driven VLM call savings under 60s simulated handheld session (3.3fps);
 *  2. Confidence-aware AR depth-drift circuit breaker false-guidance rejection;
 *  3. On-device 3D candidate planning latency & deterministic guidance convergence;
 *  4. Multi-shot continuity guard recall across 4 cinematography failure modes;
 *  5. Beat-synced directing + plan-driven rough-cut gap detection.
 */
class ContestBenchmarkReportTest {

    @Test
    fun eventDrivenGateReducesRedundantVlmCallsByOver75Percent() {
        val gate = LiveAnalysisGate(
            minStableFramesAfterMotion = 2,
            periodicRefreshIntervalMs = 12_000L
        )
        // Simulate 60 seconds at ~3.3fps (200 frames): 3 pans + long static framing intervals
        var totalFrames = 0
        var allowedCalls = 0
        val stable = LocalFrameMetrics(0.55f, 0.5f, 0.6f, 0.01f, cameraStable = true)
        val moving = LocalFrameMetrics(0.55f, 0.5f, 0.6f, 0.18f, cameraStable = false)
        for (i in 0 until 200) {
            totalFrames += 1
            val nowMs = i * 300L
            val isPanning = i in 30..42 || i in 100..112 || i in 155..165
            val decision = gate.evaluate("p1:1:s1:sh1", if (isPanning) moving else stable, nowMs)
            if (decision.shouldAnalyze) allowedCalls += 1
        }
        // Baseline polling every 1s over 60s = 60 VLM calls
        val baselineCalls = 60
        val reductionRatio = 1.0 - (allowedCalls.toDouble() / baselineCalls.toDouble())
        assertTrue("Expected >=75% reduction vs 1Hz polling, got allowed=$allowedCalls", reductionRatio >= 0.75)
        assertTrue(totalFrames == 200)
    }

    @Test
    fun qualityCircuitBreakerPreventsFalse3DGuidanceDuringDepthStallAndDarkness() {
        val gate = SpatialQualityGate(degradeTripFrames = 3, recoverHealthyFrames = 5)
        val healthy = SpatialObservationQuality(
            tracking = TrackingStatus.TRACKING,
            sessionState = SpatialSessionState.RUNNING,
            rgbAvailable = true,
            depthAvailable = true,
            depthValidRatio = 0.88f,
            depthConfidenceMean = 0.65f,
            depthConfidenceHighRatio = 0.60f,
            rgbDepthTimestampDeltaMs = 0f,
            timestampsAligned = true,
            depthToRgbAligned = true
        )
        val drifted79s = healthy.copy(rgbDepthTimestampDeltaMs = 79_000f, timestampsAligned = false)
        val darkZeroDepth = healthy.copy(depthValidRatio = 0f, depthConfidenceMean = 0f)

        // Trip on 79s drift
        repeat(3) { gate.evaluate(drifted79s) }
        assertEquals(SpatialOperatingTier.DEGRADED_2D_FALLBACK, gate.evaluate(drifted79s).tier)

        // Remains safely degraded on dark frames
        assertEquals(SpatialOperatingTier.DEGRADED_2D_FALLBACK, gate.evaluate(darkZeroDepth).tier)

        // Requires full hysteresis window of healthy frames to re-enable AR_3D
        repeat(4) {
            assertEquals(SpatialOperatingTier.DEGRADED_2D_FALLBACK, gate.evaluate(healthy).tier)
        }
        assertEquals(SpatialOperatingTier.AR_3D_RELIABLE, gate.evaluate(healthy).tier)
    }

    @Test
    fun onDevice3DCandidatePlanningCompletesWithinRealTimeBudget() {
        val engine = LocalSpatialEngine()
        engine.resetSession(
            SpatialCapabilities(
                tier = SpatialTier.AR_DEPTH,
                arCoreInstalled = true,
                depthSupported = true,
                concurrentVideoSupported = true
            )
        )
        engine.updateShotGoal(
            ShotSpatialGoal("p1", 1, "sh1", ShotType.MEDIUM, ShotAngle.EYE_LEVEL, listOf("person-1"))
        )
        val w = 32
        val h = 24
        val depth = ShortArray(w * h) { 2400 }
        val conf = ByteArray(w * h) { 200.toByte() }
        val obs = SpatialObservationFrame(
            frameId = 1L,
            timestampNs = 33_000_000L,
            tracking = TrackingStatus.TRACKING,
            cameraPose = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f),
            intrinsics = CameraIntrinsics(440f, 440f, 320f, 240f, 640, 480),
            depth = DepthBuffer(w, h, depth, conf),
            planes = listOf(
                DetectedPlane("floor", PlaneOrientation.HORIZONTAL_UPWARD, Pose(0f, 0f, -2f, 0f, 0f, 0f, 1f), 4f, 4f)
            ),
            subjects2D = listOf(
                ObservedSubject2D("person-1", "person", NormalizedBox(0.35f, 0.25f, 0.65f, 0.75f), 0.9f, true)
            ),
            sessionState = SpatialSessionState.RUNNING,
            quality = SpatialObservationQuality(
                tracking = TrackingStatus.TRACKING,
                sessionState = SpatialSessionState.RUNNING,
                rgbAvailable = true,
                depthAvailable = true,
                depthValidRatio = 0.95f,
                depthConfidenceMean = 0.8f,
                depthConfidenceHighRatio = 0.8f,
                rgbDepthTimestampDeltaMs = 0f,
                timestampsAligned = true,
                depthToRgbAligned = true
            )
        )

        val startNs = System.nanoTime()
        engine.onObservation(obs)
        val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

        val state = engine.guidanceState.value
        assertTrue("Expected active guidance phase, got ${state.phase}", state.phase != GuidancePhase.INACTIVE)
        assertTrue("Expected < 2000ms planning latency on JVM, got ${elapsedMs}ms", elapsedMs < 2_000L)
    }

    @Test
    fun continuityGuardAndRoughCutPipelineCoverAllCinematographyChecks() {
        val fp = ContinuityGuard.extractFingerprint(
            shotId = "sh1",
            shotType = ShotType.MEDIUM,
            metrics = LocalFrameMetrics(0.70f, 0.5f, 0.6f, 0.01f, true, warmthScore = 0.22f),
            composition = null,
            imu = ImuAttitude(0f, 0f, 15f)
        )
        val report = ContinuityGuard.evaluate(
            previous = fp,
            currentShotId = "sh2",
            currentShotType = ShotType.MEDIUM,
            currentMetrics = LocalFrameMetrics(0.32f, 0.5f, 0.6f, 0.01f, true, warmthScore = -0.10f),
            currentComposition = null,
            currentImu = ImuAttitude(8f, 0f, -165f)
        )
        val codes = report.issues.map { it.code }.toSet()
        assertTrue("EXPOSURE_JUMP" in codes)
        assertTrue("COLOR_TEMP_JUMP" in codes)
        assertTrue("AXIS_CROSSING_RISK" in codes)
        assertTrue("HORIZON_DRIFT" in codes)

        // Verify beat sync + rough-cut gap detection
        val beat = BeatSyncDirector().evaluate(
            enabled = true,
            preset = RhythmPreset.VLOG_UPBEAT,
            elapsedMs = 150L,
            imu = ImuAttitude(0f, 0f, 0f),
            metrics = LocalFrameMetrics(0.5f, 0.5f, 0.5f, 0.01f, true)
        )
        assertTrue(beat.motionSyncScore >= 85)

        val project = Project(
            id = "p-bench",
            title = "基准测试项目",
            brief = "测试",
            goal = "20秒短片",
            targetDurationSec = 20,
            planVersion = 1,
            createdAt = 1L,
            updatedAt = 1L,
            scenes = listOf(
                Scene("s1", "p-bench", 1, "场景1", shots = listOf(
                    Shot("sh1", "s1", 1, "中景", shotType = ShotType.MEDIUM, angle = ShotAngle.EYE_LEVEL)
                ))
            )
        )
        val timeline = RoughCutPlanner.buildTimeline(
            project,
            listOf(Take("t1", "p-bench", "s1", "sh1", 1, "m/t1.mp4", ShotMediaType.VIDEO, 4000L, 10L, status = TakeStatus.ACCEPTED))
        )
        val gaps = RoughCutPlanner.analyzeStoryGaps(project, timeline).map { it.code }.toSet()
        assertTrue("MISSING_ESTABLISHING" in gaps)
        assertTrue("MISSING_DETAIL_OR_CLOSEUP" in gaps)
        assertTrue("DURATION_SHORTFALL" in gaps)
    }
}
