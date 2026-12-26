package com.scenecue.spatial.core

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PoseGuidancePlannerTest {

    private val goodFraming = FramingTarget(
        minHeightRatio = 0.2f,
        maxHeightRatio = 0.8f,
        minHeadroomRatio = 0.02f,
        maxCenterOffset = 0.3f,
        minConservativeVisibility = 0.65f,
        maxTargetUnknownRatio = 0.25f,
        minTargetPixels = 25,
        allowClipping = false
    )

    private fun realCheck(
        visibility: Float = 0.9f,
        clipped: Boolean = false,
        fg: Float = 0f
    ): RealViewCheck = RealViewCheck(
        visibility = TargetVisibility(
            targetObjectIds = setOf(1),
            targetPixels = 100,
            visiblePixels = (100 * visibility).toInt(),
            occludedPixels = 0,
            unknownPixels = 0,
            conservativeVisibility = visibility,
            possibleVisibility = visibility,
            unknownRatio = 0.05f,
            reliable = true
        ),
        framing = CandidateFraming(
            minX = 40,
            minY = 20,
            maxX = 120,
            maxY = 100,
            heightRatio = 0.5f,
            headroomRatio = 0.1f,
            centerOffset = 0.05f,
            clipped = clipped,
            framingScore = 0.8f
        ),
        foregroundObstructionRatio = fg
    )

    @Test
    fun projectsTranslationIntoGravityAlignedForwardRightUp() {
        // Camera looks along +Z, so CV/world-convention right = forward x up = -X.
        val current = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 0f, 4f))
        val target = current.copy(translation = Vec3(-1.0f, 0.5f, 2.0f))
        val result = PoseGuidancePlanner.plan(current, target)
        assertEquals(2.0f, result.forwardMeters, 1e-3f)
        assertEquals(1.0f, result.rightMeters, 1e-3f)
        assertEquals(0.5f, result.upMeters, 1e-3f)
        assertEquals(kotlin.math.hypot(1f, 2f), result.horizontalDistanceMeters, 1e-3f)
        assertEquals(PoseGuidancePhase.NAVIGATING, result.phase)
        assertFalse(result.arrivedByPose)
        assertNull(result.realViewPassed)
        assertTrue(result.primaryActionText.startsWith("向前") || result.primaryActionText.startsWith("向右"))
    }

    @Test
    fun movementGuidanceCombinesHorizontalMoveWithHeightCorrection() {
        val current = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 0f, 4f))
        val target = current.copy(translation = Vec3(0f, -0.55f, -1.0f))
        val result = PoseGuidancePlanner.plan(current, target)
        assertTrue(result.primaryActionText.contains("向后退"))
        assertTrue(result.primaryActionText.contains("蹲下"))

        val slightCrouch = PoseGuidancePlanner.plan(
            current,
            current.copy(translation = Vec3(0f, -0.25f, -0.8f))
        )
        assertTrue(slightCrouch.primaryActionText.contains("向后退"))
        assertTrue(slightCrouch.primaryActionText.contains("蹲下"))
    }

    @Test
    fun yawAndPitchSignsMatchActionTextConvention() {
        val current = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 0f, 4f))
        // Target faces camera-right (-X): positive yaw delta must mean "turn right".
        val targetRight = PoseWC.lookAt(Vec3.ZERO, Vec3(-4f, 0f, 0f))
        val yawResult = PoseGuidancePlanner.plan(current, targetRight)
        assertEquals(90f, yawResult.yawDeltaDeg, 0.5f)
        assertTrue(yawResult.primaryActionText.contains("向右转"))

        // Target looks upward: CV y is down, so target forward y is negative; delta should be positive (tilt up).
        val targetUp = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 4f, 0f))
        val pitchResult = PoseGuidancePlanner.plan(current, targetUp)
        assertTrue(pitchResult.pitchDeltaDeg > 45f)
    }

    @Test
    fun arrivesWithinToleranceAndEnters2DFineTune() {
        val current = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 0f, 4f))
        val target = PoseWC.lookAt(Vec3(-0.10f, 0.05f, 0.05f), Vec3(-0.10f, 0.05f, 4.05f))
        val result = PoseGuidancePlanner.plan(current, target)
        assertTrue(result.arrivedByPose)
        assertEquals(PoseGuidancePhase.ARRIVED_FOR_2D_FINE_TUNE, result.phase)
        assertEquals(PoseGuidanceDiagnosis.NONE, result.diagnosis)
        assertTrue(result.primaryActionText.contains("到达推荐机位"))
    }

    @Test
    fun earlyStopsWhenRealViewAlreadyPassesEvenWhileFar() {
        val current = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 0f, 4f))
        val target = current.copy(translation = Vec3(-1.5f, 0.2f, 2f))
        val result = PoseGuidancePlanner.plan(
            currentPose = current,
            targetPose = target,
            framing = goodFraming,
            realViewCheck = realCheck(visibility = 0.9f)
        )
        assertEquals(PoseGuidancePhase.EARLY_ACHIEVED, result.phase)
        assertEquals(PoseGuidanceDiagnosis.NONE, result.diagnosis)
        assertEquals(true, result.realViewPassed)
        assertTrue(result.primaryActionText.contains("提前拍摄"))
    }

    @Test
    fun nearTargetButOccludedReportsPredictionOrSceneChangeError() {
        val current = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 0f, 4f))
        val target = current.copy(translation = Vec3(-0.05f, 0f, 0f))
        val result = PoseGuidancePlanner.plan(
            currentPose = current,
            targetPose = target,
            framing = goodFraming,
            realViewCheck = realCheck(visibility = 0.2f)
        )
        assertTrue(result.arrivedByPose)
        assertEquals(PoseGuidancePhase.PREDICTION_ERROR, result.phase)
        assertEquals(PoseGuidanceDiagnosis.PREDICTION_OR_SCENE_CHANGED, result.diagnosis)
        assertEquals(false, result.realViewPassed)
        assertTrue(result.primaryActionText.contains("实景未达标"))
    }

    @Test
    fun farAndOccludedIsGuidanceNotArrived() {
        val current = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 0f, 4f))
        val target = current.copy(translation = Vec3(-2f, 0f, 1f))
        val result = PoseGuidancePlanner.plan(
            currentPose = current,
            targetPose = target,
            framing = goodFraming,
            realViewCheck = realCheck(visibility = 0.2f)
        )
        assertEquals(PoseGuidancePhase.NAVIGATING, result.phase)
        assertEquals(PoseGuidanceDiagnosis.GUIDANCE_NOT_ARRIVED, result.diagnosis)
        assertEquals(false, result.realViewPassed)
    }

    @Test
    fun foregroundBlockingOrClippedRealViewFailsGeometricGate() {
        val clipped = realCheck(visibility = 0.9f, clipped = true)
        assertFalse(PoseGuidancePlanner.geometryPassesRealView(clipped, goodFraming))
        assertTrue(PoseGuidancePlanner.geometryPassesRealView(clipped, goodFraming.copy(allowClipping = true)))

        val current = PoseWC.lookAt(Vec3.ZERO, Vec3(0f, 0f, 4f))
        val target = current.copy(translation = Vec3(-1f, 0f, 0f))
        val result = PoseGuidancePlanner.plan(
            currentPose = current,
            targetPose = target,
            framing = goodFraming,
            foregroundPolicy = ForegroundObstructionPolicy(enabled = true, maxFrameRatio = 0.12f),
            realViewCheck = realCheck(visibility = 0.9f, fg = 0.3f)
        )
        assertEquals(false, result.realViewPassed)
        assertEquals(PoseGuidancePhase.NAVIGATING, result.phase)
        assertNotNull(result.primaryActionText)
    }
}
