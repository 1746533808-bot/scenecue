package com.scenecue

import com.scenecue.domain.composition.CompositionEvaluator
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.NormalizedBox
import com.scenecue.spatial.contract.ObservedSubject2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompositionEvaluatorTest {

    private fun subject(
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        selected: Boolean = false,
        confidence: Float = 0.9f
    ) = ObservedSubject2D(
        subjectId = "s1",
        label = "person",
        box = NormalizedBox(left, top, right, bottom),
        confidence = confidence,
        isUserSelected = selected
    )

    @Test
    fun centeredMediumShotWithHeadroomPasses() {
        val result = CompositionEvaluator.evaluate(
            listOf(subject(0.3f, 0.15f, 0.7f, 0.75f)),
            ImuAttitude(rollDeg = 1f, pitchDeg = 0f, yawDeg = 0f)
        )
        assertTrue(result.passed)
        assertEquals(0.6f, result.subjectHeightRatio ?: 0f, 1e-4f)
        assertEquals(0.15f, result.headroomRatio ?: 0f, 1e-4f)
        assertTrue(result.issues.isEmpty())
    }

    @Test
    fun tooSmallAndLowHeadroomAndTiltReportIssues() {
        val result = CompositionEvaluator.evaluate(
            listOf(subject(0.7f, 0.01f, 0.9f, 0.11f)),
            ImuAttitude(rollDeg = 9f, pitchDeg = 0f, yawDeg = 0f)
        )
        assertFalse(result.passed)
        val codes = result.issues.map { it.code }.toSet()
        assertTrue("SUBJECT_TOO_SMALL" in codes)
        assertTrue("HEADROOM_TOO_SMALL" in codes)
        assertTrue("SUBJECT_RIGHT" in codes)
        assertTrue("HORIZON_TILT" in codes)
    }

    @Test
    fun userSelectedSubjectTakesPriority() {
        val small = subject(0.1f, 0.2f, 0.3f, 0.5f, selected = false)
        val selected = subject(0.35f, 0.15f, 0.65f, 0.65f, selected = true)
        val result = CompositionEvaluator.evaluate(listOf(small, selected))
        assertEquals(selected, result.primarySubject)
        assertEquals(0.5f, result.subjectHeightRatio ?: 0f, 1e-4f)
    }

    @Test
    fun emptySubjectsReturnsNoSubjectIssue() {
        val result = CompositionEvaluator.evaluate(emptyList(), null)
        assertFalse(result.passed)
        assertEquals("NO_SUBJECT", result.issues.single().code)
    }
}
