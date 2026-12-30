package com.scenecue

import com.scenecue.domain.model.CameraIntrinsics
import com.scenecue.domain.model.Pose
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.domain.perception.LocalFrameMetrics
import com.scenecue.domain.rhythm.BeatCameraMove
import com.scenecue.domain.rhythm.BeatSyncDirector
import com.scenecue.domain.rhythm.RhythmPreset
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
import com.scenecue.spatial.engine.DecodedRgbImage
import com.scenecue.spatial.engine.LocalSpatialEngine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpatialAndBeatEngineTest {

    private fun healthyObservation(
        frameId: Long,
        camPose: Pose,
        depthMmValue: Short = 2500
    ): SpatialObservationFrame {
        val w = 16
        val h = 12
        val depth = ShortArray(w * h) { depthMmValue }
        val conf = ByteArray(w * h) { 200.toByte() }
        return SpatialObservationFrame(
            frameId = frameId,
            timestampNs = frameId * 33_000_000L,
            tracking = TrackingStatus.TRACKING,
            cameraPose = camPose,
            intrinsics = CameraIntrinsics(fx = 440f, fy = 440f, cx = 320f, cy = 240f, width = 640, height = 480),
            depth = DepthBuffer(w, h, depth, conf),
            planes = listOf(
                DetectedPlane(
                    planeId = "floor-1",
                    orientation = PlaneOrientation.HORIZONTAL_UPWARD,
                    centerPose = Pose(0f, 0f, 0f, 0f, 0f, 0f, 1f),
                    extentX = 4f,
                    extentZ = 4f
                )
            ),
            subjects2D = listOf(
                ObservedSubject2D(
                    subjectId = "person-1",
                    label = "person",
                    box = NormalizedBox(0.35f, 0.25f, 0.65f, 0.75f),
                    confidence = 0.92f,
                    isUserSelected = true
                )
            ),
            sessionState = SpatialSessionState.RUNNING,
            quality = SpatialObservationQuality(
                tracking = TrackingStatus.TRACKING,
                sessionState = SpatialSessionState.RUNNING,
                rgbAvailable = true,
                depthAvailable = true,
                depthValidRatio = 0.95f,
                depthConfidenceMean = 0.78f,
                depthConfidenceHighRatio = 0.80f,
                rgbDepthTimestampDeltaMs = 0f,
                timestampsAligned = true,
                depthToRgbAligned = true
            )
        )
    }

    @Test
    fun localSpatialEngineBackProjectsSubjectGeneratesCandidatesAndAcceptsRealViewEarly() {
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
            ShotSpatialGoal(
                projectId = "p1",
                planVersion = 1,
                shotId = "sh1",
                shotType = ShotType.CLOSE_UP,
                angle = ShotAngle.EYE_LEVEL,
                targetSubjectIds = listOf("person-1")
            )
        )

        // Camera at (0, 1.45, 0) looking along +Z (CV identity quaternion)
        val camPose = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        engine.onObservation(healthyObservation(1L, camPose, depthMmValue = 3000))

        val state = engine.guidanceState.value
        assertTrue(
            state.phase == GuidancePhase.NAVIGATING ||
                state.phase == GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE
        )
        assertNotNull(state.activeCandidate)
        assertTrue(state.activeCandidate!!.candidateId.startsWith("m"))
        assertNotNull(state.navigation)
        assertTrue(state.alternatives.isNotEmpty())
        assertTrue(state.navigation!!.primaryActionText.isNotBlank())

        // Semantic reranking promotes an alternative candidate
        val altId = state.alternatives.first().candidateId
        engine.applySemanticRanking(state.mapVersion, "sh1", listOf(altId))
        assertEquals(altId, engine.guidanceState.value.activeCandidate?.candidateId)

        // Stale mapVersion ranking must be ignored
        val otherId = engine.guidanceState.value.alternatives.first().candidateId
        engine.applySemanticRanking(state.mapVersion - 1, "sh1", listOf(otherId))
        assertEquals(altId, engine.guidanceState.value.activeCandidate?.candidateId)

        // Rejecting active candidate advances to another candidate
        engine.rejectActiveCandidate()
        assertTrue(engine.guidanceState.value.activeCandidate?.candidateId != altId)
    }

    @Test
    fun cameraAngleControlsPreferredCandidateHeight() {
        fun goal(angle: ShotAngle) = ShotSpatialGoal(
            projectId = "p1",
            planVersion = 1,
            shotId = "sh-angle",
            shotType = ShotType.CLOSE_UP,
            angle = angle,
            targetSubjectIds = listOf("person-1")
        )
        val floorY = 0f
        val currentY = 1.45f
        assertEquals(
            0.95f,
            LocalSpatialEngine.desiredCameraHeightFor(goal(ShotAngle.LOW_ANGLE), floorY, currentY)!!
        )
        assertEquals(
            1.85f,
            LocalSpatialEngine.desiredCameraHeightFor(goal(ShotAngle.HIGH_ANGLE), floorY, currentY)!!
        )
        assertEquals(
            2.10f,
            LocalSpatialEngine.desiredCameraHeightFor(goal(ShotAngle.OVERHEAD), floorY, currentY)!!
        )
        assertEquals(
            currentY,
            LocalSpatialEngine.desiredCameraHeightFor(goal(ShotAngle.EYE_LEVEL), floorY, currentY)!!
        )
        val preferred = goal(ShotAngle.LOW_ANGLE).copy(
            camera = com.scenecue.domain.model.CameraRequirements(preferredCameraHeightM = 1.20f)
        )
        assertEquals(
            1.20f,
            LocalSpatialEngine.desiredCameraHeightFor(preferred, floorY, currentY)!!
        )
    }

    @Test
    fun twoSubjectShotUsesToricCandidatesOrKeepsSafeCurrentBaseline() {
        val engine = readyEngine()
        engine.updateShotGoal(
            ShotSpatialGoal(
                projectId = "p1",
                planVersion = 2,
                shotId = "two-shot",
                shotType = ShotType.TWO_SHOT,
                angle = ShotAngle.EYE_LEVEL,
                targetSubjectIds = listOf("left-person", "right-person")
            )
        )
        val cam = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        val base = healthyObservation(1L, cam, depthMmValue = 3000)
        val subjects = listOf(
            ObservedSubject2D(
                subjectId = "left-person",
                label = "left",
                box = NormalizedBox(0.10f, 0.25f, 0.35f, 0.75f),
                confidence = 0.9f,
                isUserSelected = true
            ),
            ObservedSubject2D(
                subjectId = "right-person",
                label = "right",
                box = NormalizedBox(0.65f, 0.25f, 0.90f, 0.75f),
                confidence = 0.9f,
                isUserSelected = true
            )
        )

        engine.onObservation(recreate(base, subjects = subjects))

        val state = engine.guidanceState.value
        assertNotNull(state.activeCandidate)
        assertTrue(state.navigation != null)
        assertTrue(
            state.activeCandidate!!.candidateId.contains("toric") ||
                state.activeCandidate!!.candidateId.contains("current")
        )
    }

    private fun recreate(
        base: SpatialObservationFrame,
        subjects: List<ObservedSubject2D> = base.subjects2D,
        quality: SpatialObservationQuality? = base.quality,
        planes: List<DetectedPlane> = base.planes,
        depth: DepthBuffer? = base.depth
    ): SpatialObservationFrame = SpatialObservationFrame(
        frameId = base.frameId,
        timestampNs = base.timestampNs,
        tracking = base.tracking,
        cameraPose = base.cameraPose,
        intrinsics = base.intrinsics,
        depth = depth,
        planes = planes,
        imu = base.imu,
        subjects2D = subjects,
        keyframeRgbJpeg = base.keyframeRgbJpeg,
        rgb = base.rgb,
        depthAlignment = base.depthAlignment,
        calibration = base.calibration,
        sessionState = base.sessionState,
        quality = quality
    )

    private fun readyEngine(): LocalSpatialEngine {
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
        return engine
    }

    @Test
    fun localSpatialEngineRequiresSubjectAndReliableAlignedDepth() {
        val cam = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        val healthy = healthyObservation(1L, cam)

        // No 2D subject must not invent a center-screen subject or metric navigation.
        val noSubjectEngine = readyEngine()
        noSubjectEngine.onObservation(recreate(healthy, subjects = emptyList()))
        assertEquals(GuidancePhase.NEEDS_MORE_OBSERVATION, noSubjectEngine.guidanceState.value.phase)
        assertNull(noSubjectEngine.guidanceState.value.activeCandidate)
        assertNull(noSubjectEngine.guidanceState.value.navigation)

        // Depth unavailable or not aligned with RGB must trigger 2D fallback instead of guessed meters.
        val noDepthEngine = readyEngine()
        noDepthEngine.onObservation(
            recreate(healthy, quality = healthy.quality!!.copy(depthAvailable = false))
        )
        assertEquals(GuidancePhase.DEGRADED_TRACKING_LOST, noDepthEngine.guidanceState.value.phase)
        assertNull(noDepthEngine.guidanceState.value.navigation)
        assertNotNull(noDepthEngine.guidanceState.value.degradeReason)

        val unalignedEngine = readyEngine()
        unalignedEngine.onObservation(
            recreate(healthy, quality = healthy.quality!!.copy(depthToRgbAligned = false))
        )
        assertEquals(GuidancePhase.DEGRADED_TRACKING_LOST, unalignedEngine.guidanceState.value.phase)
        assertNull(unalignedEngine.guidanceState.value.navigation)
    }

    @Test
    fun localSpatialEngineIgnoresUnreliableConfidenceChannelButKeepsValidDepth() {
        val engine = readyEngine()
        val camPose = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        val base = healthyObservation(1L, camPose, depthMmValue = 3000)
        val baseDepth = base.depth!!
        val lowConfidence = DepthBuffer(
            baseDepth.width,
            baseDepth.height,
            baseDepth.copyDepthMm(),
            ByteArray(baseDepth.depthCount) { 5 })
        val frame = SpatialObservationFrame(
            frameId = base.frameId,
            timestampNs = base.timestampNs,
            tracking = base.tracking,
            cameraPose = base.cameraPose,
            intrinsics = base.intrinsics,
            depth = lowConfidence,
            planes = base.planes,
            subjects2D = base.subjects2D,
            sessionState = base.sessionState,
            quality = base.quality!!.copy(
                depthValidRatio = 0.99f,
                depthConfidenceMean = 0.025f,
                depthConfidenceHighRatio = 0f
            )
        )

        engine.onObservation(frame)

        val state = engine.guidanceState.value
        assertTrue(
            state.phase == GuidancePhase.NAVIGATING ||
                state.phase == GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE
        )
        assertNotNull(state.activeCandidate)
    }

    @Test
    fun localSpatialEngineTransitionsTo2DFineTuneUponArrival() {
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

        val initialCam = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        engine.onObservation(healthyObservation(1L, initialCam, depthMmValue = 2500))
        val targetPose = engine.guidanceState.value.activeCandidate!!.pose

        // Move camera directly to the active candidate pose
        engine.onObservation(healthyObservation(2L, targetPose, depthMmValue = 2000))
        assertEquals(GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE, engine.guidanceState.value.phase)
    }

    @Test
    fun localSpatialEngineToleratesModerateDepthLagWithReducedConfidence() {
        val engine = readyEngine()
        val cam = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        val base = healthyObservation(1L, cam, depthMmValue = 2600)
        val lagging = recreate(
            base,
            quality = base.quality!!.copy(
                rgbDepthTimestampDeltaMs = 180f,
                timestampsAligned = false
            )
        )
        engine.onObservation(lagging)
        val state = engine.guidanceState.value
        assertTrue(
            state.phase == GuidancePhase.NAVIGATING ||
                state.phase == GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE
        )
        assertNotNull(state.activeCandidate)
    }

    @Test
    fun localSpatialEngineFallsBackToPointCloudFloorWhenArcoreHasNoPlanes() {
        val engine = readyEngine()
        val cam = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        val w = 16
        val h = 12
        val depthMm = ShortArray(w * h)
        for (v in 0 until h) {
            val depth = if (v >= 8) {
                // Rows 8..11 form a horizontal floor at world y ~= 0 (camera y = 1.45 m).
                (1450f * 11f / (v + 0.5f - 6f)).toInt()
            } else {
                2500
            }
            for (u in 0 until w) depthMm[v * w + u] = depth.toShort()
        }
        val base = healthyObservation(1L, cam, depthMmValue = 2500)
        val floorObservation = recreate(
            base,
            planes = emptyList(),
            depth = DepthBuffer(w, h, depthMm, ByteArray(w * h) { 200.toByte() })
        )
        engine.onObservation(floorObservation)
        val state = engine.guidanceState.value
        assertTrue(
            state.phase == GuidancePhase.NAVIGATING ||
                state.phase == GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE
        )
        assertNotNull(state.activeCandidate)
        assertTrue(state.degradeReason?.contains("未建立可靠地面通行图") != true)
    }

    @Test
    fun localSpatialEngineDegradesWhenDepthTimestampsDrift() {
        val engine = LocalSpatialEngine()
        engine.resetSession(
            SpatialCapabilities(
                tier = SpatialTier.AR_DEPTH,
                arCoreInstalled = true,
                depthSupported = true,
                concurrentVideoSupported = true
            )
        )
        val cam = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        val drifted = healthyObservation(1L, cam).let { obs ->
            SpatialObservationFrame(
                frameId = obs.frameId,
                timestampNs = obs.timestampNs,
                tracking = obs.tracking,
                cameraPose = obs.cameraPose,
                intrinsics = obs.intrinsics,
                depth = obs.depth,
                planes = obs.planes,
                subjects2D = obs.subjects2D,
                sessionState = SpatialSessionState.RUNNING,
                quality = obs.quality!!.copy(
                    rgbDepthTimestampDeltaMs = 79_000f,
                    timestampsAligned = false
                )
            )
        }
        repeat(3) { engine.onObservation(drifted) }
        assertEquals(GuidancePhase.DEGRADED_TRACKING_LOST, engine.guidanceState.value.phase)
        assertNotNull(engine.guidanceState.value.degradeReason)
    }

    @Test
    fun beatSyncDirectorComputesBarsChoreographyAndMotionSyncScore() {
        val director = BeatSyncDirector()
        // 120 BPM -> 500ms per beat, 2000ms per 4-beat bar
        val preset = RhythmPreset.CAMPUS_DYNAMIC // 124 BPM (~483ms/beat)
        val stillMetrics = LocalFrameMetrics(0.5f, 0.5f, 0.5f, changeScore = 0.01f, cameraStable = true)
        val movingMetrics = LocalFrameMetrics(0.5f, 0.5f, 0.5f, changeScore = 0.06f, cameraStable = false)

        // Bar 1: HOLD_ESTABLISH
        val s1 = director.evaluate(
            enabled = true,
            preset = preset,
            elapsedMs = 200L,
            imu = ImuAttitude(0f, 0f, 0f),
            metrics = stillMetrics
        )
        assertEquals(1, s1.barIndex)
        assertEquals(BeatCameraMove.HOLD_ESTABLISH, s1.targetMove)
        assertTrue(s1.motionSyncScore >= 85)

        // Bar 2 (~2100ms at 124 BPM): SMOOTH_PUSH
        val s2 = director.evaluate(
            enabled = true,
            preset = preset,
            elapsedMs = 2_100L,
            imu = ImuAttitude(0f, 2f, 15f),
            metrics = movingMetrics
        )
        assertEquals(2, s2.barIndex)
        assertEquals(BeatCameraMove.SMOOTH_PUSH, s2.targetMove)
        assertTrue(s2.coachingHint.contains("节奏贴合"))

        // Exactly on a bar boundary means the strong beat is now, not a whole bar away.
        val boundary = director.evaluate(
            enabled = true,
            preset = preset,
            elapsedMs = 0L,
            imu = null,
            metrics = stillMetrics
        )
        assertEquals(0L, boundary.msToNextStrongBeat)
        val afterBoundary = director.evaluate(
            enabled = true,
            preset = preset,
            elapsedMs = 100L,
            imu = null,
            metrics = stillMetrics
        )
        assertTrue(afterBoundary.msToNextStrongBeat > 0L)
    }

    @Test
    fun localSpatialEngineEmitsVirtualPreviewPacketBackedBySpatialCore() = runBlocking {
        val engine = LocalSpatialEngine(
            rgbDecoder = { _ -> DecodedRgbImage(16, 12, IntArray(16 * 12) { 0xFF336699.toInt() }) },
            previewJpegEncoder = { argb, w, h -> byteArrayOf(w.toByte(), h.toByte(), argb.size.toByte()) }
        )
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

        val camPose = Pose(0f, 1.45f, 0f, 0f, 0f, 0f, 1f)
        engine.onObservation(healthyObservation(1L, camPose, depthMmValue = 2400))

        val packet = engine.previewPackets.first()
        assertEquals("sh1", packet.shotId)
        assertTrue(packet.isSimulatedPreview)
        assertTrue(packet.candidates.isNotEmpty())
        assertTrue(packet.candidates.first().previewJpeg.isNotEmpty())
        assertEquals(160, packet.candidates.first().width)
        assertEquals(120, packet.candidates.first().height)
    }
}
