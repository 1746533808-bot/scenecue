package com.scenecue

import com.scenecue.domain.model.CoverageStatus
import com.scenecue.domain.model.TakeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverageCalculatorTest {

    @Test
    fun emptyProjectHasThreeRequiredAndOneOptionalShot() {
        val report = TestFixtures.coverage()

        assertEquals(3, report.requiredTotal)
        assertEquals(0, report.requiredCovered)
        assertEquals(1, report.optionalTotal)
        assertEquals(0, report.optionalCovered)
        assertEquals(
            listOf(TestFixtures.WIDE_ID, TestFixtures.MEDIUM_ID, TestFixtures.CLOSE_ID),
            report.missingRequiredShotIds
        )
        assertEquals(listOf(TestFixtures.OPTIONAL_ID), report.missingOptionalShotIds)
        assertEquals(CoverageStatus.NOT_STARTED, status(report, TestFixtures.WIDE_ID))
        assertEquals(CoverageStatus.OPTIONAL_UNCOVERED, status(report, TestFixtures.OPTIONAL_ID))
    }

    @Test
    fun acceptedTakeCoversOneShot() {
        val takes = listOf(
            TestFixtures.take("take-medium", TestFixtures.MEDIUM_ID, TakeStatus.ACCEPTED)
        )
        val report = TestFixtures.coverage(takes = takes)

        assertEquals(1, report.requiredCovered)
        assertEquals(CoverageStatus.COVERED, status(report, TestFixtures.MEDIUM_ID))
        assertEquals(
            listOf("take-medium"),
            report.scenes.first().shots.first { it.shotId == TestFixtures.MEDIUM_ID }.acceptedTakeIds
        )
        assertFalse(report.missingRequiredShotIds.contains(TestFixtures.MEDIUM_ID))
        assertTrue(report.missingRequiredShotIds.contains(TestFixtures.WIDE_ID))
    }

    @Test
    fun pendingTakeNeedsReviewAndDoesNotCover() {
        val takes = listOf(
            TestFixtures.take("take-wide", TestFixtures.WIDE_ID, TakeStatus.PENDING_REVIEW)
        )
        val report = TestFixtures.coverage(takes = takes)

        assertEquals(0, report.requiredCovered)
        assertEquals(CoverageStatus.PENDING_REVIEW, status(report, TestFixtures.WIDE_ID))
        assertTrue(report.missingRequiredShotIds.contains(TestFixtures.WIDE_ID))
    }

    @Test
    fun skippedRequiredShotDoesNotCountAsCovered() {
        val report = TestFixtures.coverage(
            overrides = listOf(TestFixtures.skipOverride(TestFixtures.CLOSE_ID))
        )

        assertEquals(CoverageStatus.SKIPPED, status(report, TestFixtures.CLOSE_ID))
        assertEquals(0, report.requiredCovered)
        assertTrue(report.missingRequiredShotIds.contains(TestFixtures.CLOSE_ID))
    }

    @Test
    fun acceptedTakeWinsOverSkipOverride() {
        val takes = listOf(
            TestFixtures.take("take-close", TestFixtures.CLOSE_ID, TakeStatus.ACCEPTED)
        )
        val report = TestFixtures.coverage(
            takes = takes,
            overrides = listOf(TestFixtures.skipOverride(TestFixtures.CLOSE_ID))
        )

        assertEquals(CoverageStatus.COVERED, status(report, TestFixtures.CLOSE_ID))
        assertEquals(1, report.requiredCovered)
    }

    @Test
    fun stalePlanVersionTakeIsFlaggedAndNotCovered() {
        val takes = listOf(
            TestFixtures.take(
                "take-old-medium",
                TestFixtures.MEDIUM_ID,
                TakeStatus.ACCEPTED,
                planVersion = 0
            )
        )
        val report = TestFixtures.coverage(takes = takes)

        assertEquals(CoverageStatus.PENDING_REVIEW, status(report, TestFixtures.MEDIUM_ID))
        assertEquals(0, report.requiredCovered)
        assertEquals(listOf("take-old-medium"), report.staleTakeIds)
        assertEquals(0, report.scenes.first().shots.first { it.shotId == TestFixtures.MEDIUM_ID }.acceptedTakeIds.size)
        assertEquals(
            listOf("take-old-medium"),
            report.scenes.first().shots.first { it.shotId == TestFixtures.MEDIUM_ID }.staleTakeIds
        )
    }

    @Test
    fun rejectedOrNeedsRetakeShowsRetake() {
        val takes = listOf(
            TestFixtures.take("take-close", TestFixtures.CLOSE_ID, TakeStatus.NEEDS_RETAKE)
        )
        val report = TestFixtures.coverage(takes = takes)

        assertEquals(CoverageStatus.NEEDS_RETAKE, status(report, TestFixtures.CLOSE_ID))
        assertEquals(0, report.requiredCovered)
    }

    @Test
    fun optionalShotCanBeCoveredSeparately() {
        val takes = listOf(
            TestFixtures.take("take-broll", TestFixtures.OPTIONAL_ID, TakeStatus.ACCEPTED)
        )
        val report = TestFixtures.coverage(takes = takes)

        assertEquals(1, report.optionalCovered)
        assertEquals(CoverageStatus.COVERED, status(report, TestFixtures.OPTIONAL_ID))
        assertFalse(report.missingOptionalShotIds.contains(TestFixtures.OPTIONAL_ID))
        assertEquals(0, report.requiredCovered)
    }

    @Test
    fun inProgressShotIsMarkedInProgress() {
        val report = TestFixtures.coverage(inProgressShotId = TestFixtures.MEDIUM_ID)

        assertEquals(CoverageStatus.IN_PROGRESS, status(report, TestFixtures.MEDIUM_ID))
        assertEquals(0, report.requiredCovered)
    }

    @Test
    fun sceneAndProjectCountsStayConsistent() {
        val takes = listOf(
            TestFixtures.take("take-wide", TestFixtures.WIDE_ID, TakeStatus.ACCEPTED),
            TestFixtures.take("take-medium", TestFixtures.MEDIUM_ID, TakeStatus.ACCEPTED),
            TestFixtures.take("take-broll", TestFixtures.OPTIONAL_ID, TakeStatus.ACCEPTED)
        )
        val report = TestFixtures.coverage(takes = takes)
        val scene = report.scenes.single()

        assertEquals(2, report.requiredCovered)
        assertEquals(1, report.optionalCovered)
        assertEquals(2, scene.requiredCovered)
        assertEquals(1, scene.optionalCovered)
        assertEquals(listOf(TestFixtures.CLOSE_ID), report.missingRequiredShotIds)
    }

    private fun status(report: com.scenecue.domain.model.CoverageReport, shotId: String): CoverageStatus =
        report.scenes.flatMap { it.shots }.first { it.shotId == shotId }.status
}
