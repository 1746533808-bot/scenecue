package com.scenecue

import com.scenecue.domain.perception.Subject2DTracker
import com.scenecue.spatial.contract.NormalizedBox
import com.scenecue.spatial.contract.ObservedSubject2D
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class Subject2DTrackerTest {

    private fun obs(left: Float, top: Float, right: Float, bottom: Float, label: String = "person") =
        ObservedSubject2D(
            subjectId = null,
            label = label,
            box = NormalizedBox(left, top, right, bottom),
            confidence = 0.9f
        )

    @Test
    fun keepsStableIdAcrossFramesAndExpiresAfterMisses() {
        val tracker = Subject2DTracker(maxMissedFrames = 2)
        val first = tracker.update(listOf(obs(0.2f, 0.2f, 0.5f, 0.8f)))
        assertEquals(1, first.size)
        val id = first.single().subjectId
        assertTrue(id != null)
        // small movement -> same id
        val second = tracker.update(listOf(obs(0.22f, 0.2f, 0.52f, 0.8f)))
        assertEquals(id, second.single().subjectId)
        // missed frames tolerated
        tracker.update(emptyList())
        tracker.update(emptyList())
        val still = tracker.update(listOf(obs(0.23f, 0.2f, 0.53f, 0.8f)))
        assertEquals(id, still.single().subjectId)
        // expire and new target gets a new id
        tracker.update(emptyList())
        tracker.update(emptyList())
        tracker.update(emptyList())
        val fresh = tracker.update(listOf(obs(0.6f, 0.2f, 0.9f, 0.8f)))
        assertNotEquals(id, fresh.single().subjectId)
    }

    @Test
    fun twoDifferentLabelSubjectsGetDifferentIds() {
        val tracker = Subject2DTracker()
        val result = tracker.update(
            listOf(
                obs(0.1f, 0.2f, 0.3f, 0.8f, "person"),
                obs(0.6f, 0.3f, 0.8f, 0.6f, "object")
            )
        )
        assertEquals(2, result.size)
        assertEquals(2, result.mapNotNull { it.subjectId }.toSet().size)
    }
}
