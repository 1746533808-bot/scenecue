package com.scenecue

import com.scenecue.data.live.LiveSettings
import com.scenecue.data.local.SceneCueJson
import com.scenecue.domain.composition.CompositionIssue
import com.scenecue.domain.composition.CompositionResult
import com.scenecue.domain.continuity.ContinuityGuard
import com.scenecue.domain.continuity.ContinuitySeverity
import com.scenecue.domain.director.MicroCueArbitrator
import com.scenecue.domain.director.MicroCueSource
import com.scenecue.domain.edit.RoughCutPlanner
import com.scenecue.domain.live.GateDecisionReason
import com.scenecue.domain.live.LiveAnalysisGate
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
import com.scenecue.spatial.ar.SpatialOperatingTier
import com.scenecue.spatial.ar.SpatialQualityGate
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.NavigationCommand
import com.scenecue.spatial.contract.NormalizedBox
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.SpatialGuidanceState
import com.scenecue.spatial.contract.SpatialObservationQuality
import com.scenecue.spatial.contract.SpatialSessionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StrategyEnginesTest {

    @Test
    fun analysisGateTriggersOnShotChangeStabilizedMotionAndPeriodicRefresh() {
        val gate = LiveAnalysisGate(
            minStableFramesAfterMotion = 2,
            periodicRefreshIntervalMs = 10_000L
        )
        val stable = LocalFrameMetrics(brightness = 0.5f, contrast = 0.5f, sharpness = 0.5f, changeScore = 0.01f, cameraStable = true)
        val moving = LocalFrameMetrics(brightness = 0.5f, contrast = 0.5f, sharpness = 0.5f, changeScore = 0.25f, cameraStable = false)

        val d1 = gate.evaluate("p1:1:s1:sh1", stable, 1_000L)
        assertTrue(d1.shouldAnalyze)
        assertEquals(GateDecisionReason.SHOT_CHANGED, d1.reason)

        // Unchanged stable scene is skipped
        val d2 = gate.evaluate("p1:1:s1:sh1", stable, 2_000L)
        assertFalse(d2.shouldAnalyze)
        assertEquals(GateDecisionReason.SKIPPED_UNCHANGED_SCENE, d2.reason)

        // Motion is skipped
        val d3 = gate.evaluate("p1:1:s1:sh1", moving, 3_000L)
        assertFalse(d3.shouldAnalyze)
        assertEquals(GateDecisionReason.SKIPPED_UNSTABLE_MOTION, d3.reason)

        // First stable frame after motion waits for minStableFramesAfterMotion=2
        val d4 = gate.evaluate("p1:1:s1:sh1", stable, 4_000L)
        assertFalse(d4.shouldAnalyze)

        // Second stable frame triggers
        val d5 = gate.evaluate("p1:1:s1:sh1", stable, 5_000L)
        assertTrue(d5.shouldAnalyze)
        assertEquals(GateDecisionReason.SCENE_STABILIZED_AFTER_MOTION, d5.reason)

        // After periodicRefreshIntervalMs elapses, triggers refresh
        val d6 = gate.evaluate("p1:1:s1:sh1", stable, 16_000L)
        assertTrue(d6.shouldAnalyze)
        assertEquals(GateDecisionReason.PERIODIC_REFRESH, d6.reason)
    }

    @Test
    fun continuityGuardDetectsExposureJumpAxisFlipAndJumpCut() {
        val prevSubject = ObservedSubject2D(
            subjectId = "sub1",
            label = "person",
            box = NormalizedBox(0.15f, 0.2f, 0.45f, 0.7f),
            confidence = 0.9f,
            isUserSelected = true
        )
        val prevComp = CompositionResult(
            passed = true,
            primarySubject = prevSubject,
            subjectHeightRatio = 0.5f,
            headroomRatio = 0.2f,
            centerOffset = 0.2f,
            thirdsOffset = 0.03f,
            horizonRollDeg = 0f,
            issues = emptyList()
        )
        val prevMetrics = LocalFrameMetrics(0.65f, 0.5f, 0.5f, 0.01f, true, warmthScore = 0.20f)
        val prevImu = ImuAttitude(rollDeg = 0f, pitchDeg = 0f, yawDeg = 10f)
        val fp = ContinuityGuard.extractFingerprint("sh1", ShotType.MEDIUM, prevMetrics, prevComp, prevImu)

        // Next shot: much darker, flipped yaw ~170 deg, subject swapped to right side
        val currSubject = ObservedSubject2D(
            subjectId = "sub1",
            label = "person",
            box = NormalizedBox(0.60f, 0.21f, 0.90f, 0.71f),
            confidence = 0.9f,
            isUserSelected = true
        )
        val currComp = prevComp.copy(primarySubject = currSubject, subjectHeightRatio = 0.50f)
        val currMetrics = LocalFrameMetrics(0.30f, 0.5f, 0.5f, 0.01f, true, warmthScore = -0.10f)
        val currImu = ImuAttitude(rollDeg = 7f, pitchDeg = 0f, yawDeg = -170f)

        val report = ContinuityGuard.evaluate(fp, "sh2", ShotType.MEDIUM, currMetrics, currComp, currImu)
        assertFalse(report.consistent)
        val codes = report.issues.map { it.code }.toSet()
        assertTrue("EXPOSURE_JUMP" in codes)
        assertTrue("AXIS_CROSSING_RISK" in codes)
        assertTrue("HORIZON_DRIFT" in codes)
        assertTrue("COLOR_TEMP_JUMP" in codes)
        assertTrue(report.issues.any { it.severity == ContinuitySeverity.WARNING })
    }

    @Test
    fun microCueArbitratorEnforcesOneBestActionPriority() {
        val nav = NavigationCommand(0.5f, 0f, 0f, 0f, 0f, 0.5f, "向前移动半步")
        val spatialNav = SpatialGuidanceState(
            phase = GuidancePhase.NAVIGATING,
            navigation = nav
        )
        val compIssue = CompositionResult(
            passed = false,
            primarySubject = null,
            subjectHeightRatio = 0.2f,
            headroomRatio = 0.1f,
            centerOffset = 0.1f,
            thirdsOffset = 0.1f,
            horizonRollDeg = 0f,
            issues = listOf(CompositionIssue("SUBJECT_TOO_SMALL", "主体偏小"))
        )

        // Spatial navigation beats 2D composition and VLM advice
        val cue1 = MicroCueArbitrator.selectBestCue(spatialNav, null, compIssue, "建议放慢运镜")
        assertNotNull(cue1)
        assertEquals(MicroCueSource.SPATIAL_NAVIGATION, cue1!!.source)
        assertEquals("向前移动半步", cue1.message)

        // Without spatial nav, 2D composition beats VLM advice
        val cue2 = MicroCueArbitrator.selectBestCue(SpatialGuidanceState(), null, compIssue, "建议放慢运镜")
        assertNotNull(cue2)
        assertEquals(MicroCueSource.COMPOSITION_2D, cue2!!.source)
    }

    @Test
    fun spatialQualityGateTripsOnTimestampDriftAndRecoversWithHysteresis() {
        val gate = SpatialQualityGate(degradeTripFrames = 3, recoverHealthyFrames = 5)
        val driftQuality = SpatialObservationQuality(
            tracking = TrackingStatus.TRACKING,
            sessionState = SpatialSessionState.RUNNING,
            rgbAvailable = true,
            depthAvailable = true,
            depthValidRatio = 0.9f,
            depthConfidenceMean = 0.5f,
            depthConfidenceHighRatio = 0.4f,
            rgbDepthTimestampDeltaMs = 79_000f,
            timestampsAligned = false,
            depthToRgbAligned = true
        )
        val healthyQuality = driftQuality.copy(
            rgbDepthTimestampDeltaMs = 0f,
            timestampsAligned = true
        )

        // 2 bad frames do not trip yet
        assertEquals(SpatialOperatingTier.AR_3D_RELIABLE, gate.evaluate(driftQuality).tier)
        assertEquals(SpatialOperatingTier.AR_3D_RELIABLE, gate.evaluate(driftQuality).tier)
        // 3rd bad frame trips into 2D fallback
        val tripped = gate.evaluate(driftQuality)
        assertEquals(SpatialOperatingTier.DEGRADED_2D_FALLBACK, tripped.tier)
        assertNotNull(tripped.reason)

        // 4 healthy frames stay degraded (hysteresis)
        repeat(4) {
            assertEquals(SpatialOperatingTier.DEGRADED_2D_FALLBACK, gate.evaluate(healthyQuality).tier)
        }
        // 5th healthy frame recovers AR_3D
        val recovered = gate.evaluate(healthyQuality)
        assertEquals(SpatialOperatingTier.AR_3D_RELIABLE, recovered.tier)
        assertTrue(recovered.confidence > 0.7f)
    }

    @Test
    fun spatialQualityGateRejectsPausedSessionUnalignedOrMissingDepth() {
        val healthy = SpatialObservationQuality(
            tracking = TrackingStatus.TRACKING,
            sessionState = SpatialSessionState.RUNNING,
            rgbAvailable = true,
            depthAvailable = true,
            depthValidRatio = 0.9f,
            depthConfidenceMean = 0.6f,
            depthConfidenceHighRatio = 0.5f,
            rgbDepthTimestampDeltaMs = 0f,
            timestampsAligned = true,
            depthToRgbAligned = true
        )
        assertNotNull(SpatialQualityGate().evaluate(healthy.copy(sessionState = SpatialSessionState.PAUSED)).reason)
        assertNotNull(SpatialQualityGate().evaluate(healthy.copy(depthAvailable = false)).reason)
        assertNotNull(SpatialQualityGate().evaluate(healthy.copy(depthToRgbAligned = false)).reason)
        assertNotNull(SpatialQualityGate().evaluate(healthy.copy(timestampsAligned = false)).reason)
        assertTrue(SpatialQualityGate().evaluate(healthy).confidence > 0.7f)
        // ARCore depth may lag RGB by a frame or two: 200 ms lag is degraded confidence, not a trip.
        val lagging = healthy.copy(
            rgbDepthTimestampDeltaMs = 200f,
            timestampsAligned = false
        )
        assertNull(SpatialQualityGate().evaluate(lagging).reason)
        assertTrue(SpatialQualityGate().evaluate(lagging).confidence < SpatialQualityGate().evaluate(healthy).confidence)
        // Real drift beyond the tolerance still trips.
        assertNotNull(
            SpatialQualityGate().evaluate(
                healthy.copy(rgbDepthTimestampDeltaMs = 500f, timestampsAligned = false)
            ).reason
        )
        // Sparse outdoor ARCore depth can still be useful; 10% valid pixels must not trip the gate.
        assertNull(SpatialQualityGate().evaluate(healthy.copy(depthValidRatio = 0.10f)).reason)
    }

    @Test
    fun roughCutPlannerBuildsTimelineReordersAndDetectsStoryGaps() {
        val project = Project(
            id = "p1",
            title = "校园短片",
            brief = "记录校园活动",
            goal = "拍一条 30 秒短片",
            targetDurationSec = 30,
            planVersion = 1,
            createdAt = 1L,
            updatedAt = 1L,
            scenes = listOf(
                Scene(
                    id = "s1",
                    projectId = "p1",
                    order = 1,
                    title = "操场",
                    shots = listOf(
                        Shot(id = "sh1", sceneId = "s1", order = 1, title = "中景开场", shotType = ShotType.MEDIUM, angle = ShotAngle.EYE_LEVEL),
                        Shot(id = "sh2", sceneId = "s1", order = 2, title = "人物互动", shotType = ShotType.TWO_SHOT, angle = ShotAngle.EYE_LEVEL)
                    )
                )
            )
        )
        val takes = listOf(
            Take("t1", "p1", "s1", "sh1", 1, "projects/p1/media/t1.mp4", ShotMediaType.VIDEO, 4_000L, 100L, status = TakeStatus.ACCEPTED),
            Take("t2", "p1", "s1", "sh1", 1, "projects/p1/media/t2.mp4", ShotMediaType.VIDEO, 5_000L, 200L, status = TakeStatus.ACCEPTED),
            Take("t3", "p1", "s1", "sh2", 1, "projects/p1/media/t3.mp4", ShotMediaType.VIDEO, 6_000L, 300L, status = TakeStatus.ACCEPTED)
        )

        val timeline = RoughCutPlanner.buildTimeline(project, takes)
        assertEquals(2, timeline.clips.size)
        // Picks latest accepted take (t2) for sh1
        assertEquals("t2", timeline.clips[0].takeId)
        assertEquals(11_000L, timeline.totalDurationMs)

        // Move clip 2 up
        val reordered = RoughCutPlanner.moveClip(timeline, timeline.clips[1].clipId, -1)
        assertEquals("sh2", reordered.clips[0].shotId)

        // Exclude first clip reduces totalDurationMs
        val toggled = RoughCutPlanner.setClipIncluded(reordered, reordered.clips[0].clipId, false)
        assertEquals(5_000L, toggled.totalDurationMs)

        // Story gaps detect missing establishing wide shot, missing close-up, and duration shortfall
        val gaps = RoughCutPlanner.analyzeStoryGaps(project, timeline).map { it.code }.toSet()
        assertTrue("MISSING_ESTABLISHING" in gaps)
        assertTrue("MISSING_DETAIL_OR_CLOSEUP" in gaps)
        assertTrue("DURATION_SHORTFALL" in gaps)
    }

    @Test
    fun liveSettingsDualModelFallsBackToVisionModelWhenPlanningUnset() {
        val single = LiveSettings(model = "vision-fast", planningModel = "")
        assertEquals("vision-fast", single.effectivePlanningModel)

        val dual = LiveSettings(model = "vision-fast", planningModel = "deepseek-reasoner")
        assertEquals("deepseek-reasoner", dual.effectivePlanningModel)
    }

    @Test
    fun persistedVisualFingerprintSurvivesJsonRoundTripAndSelectsLatestAccepted() {
        val fp1 = ContinuityGuard.extractFingerprint(
            shotId = "sh1",
            shotType = ShotType.WIDE,
            metrics = LocalFrameMetrics(0.55f, 0.5f, 0.6f, 0.01f, true, warmthScore = 0.12f),
            composition = null,
            imu = ImuAttitude(1f, 0f, 30f)
        )
        val fp2 = ContinuityGuard.extractFingerprint(
            shotId = "sh2",
            shotType = ShotType.CLOSE_UP,
            metrics = LocalFrameMetrics(0.62f, 0.5f, 0.7f, 0.01f, true, warmthScore = -0.05f),
            composition = null,
            imu = ImuAttitude(0f, 2f, 45f)
        )
        val t1 = Take("t1", "p1", "s1", "sh1", 1, "m/t1.mp4", ShotMediaType.VIDEO, 3000L, 100L, visualFingerprint = fp1, status = TakeStatus.ACCEPTED)
        val t2 = Take("t2", "p1", "s1", "sh2", 1, "m/t2.mp4", ShotMediaType.VIDEO, 3000L, 200L, visualFingerprint = fp2, status = TakeStatus.ACCEPTED)
        val t3Rejected = Take("t3", "p1", "s1", "sh3", 1, "m/t3.mp4", ShotMediaType.VIDEO, 3000L, 300L, visualFingerprint = fp1, status = TakeStatus.REJECTED)

        val encoded = SceneCueJson.encodeToString(Take.serializer(), t2)
        val decoded = SceneCueJson.decodeFromString(Take.serializer(), encoded)
        assertEquals(fp2, decoded.visualFingerprint)

        val latest = ContinuityGuard.latestAcceptedFingerprint(listOf(t1, decoded, t3Rejected))
        assertEquals(fp2, latest)
    }
}
