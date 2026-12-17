package com.scenecue

import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.plan.PlanEditor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class PlanEditorTest {

    private val base = TestFixtures.project()
    private val scene = base.scenes.single()

    @Test
    fun updateShotDetailsIncrementsPlanVersion() {
        val shot = scene.shots.first()
        val updated = PlanEditor.updateShot(
            project = base,
            shotId = shot.id,
            title = "新标题",
            purpose = "新目的",
            requirements = listOf("要求A", "  ", "要求B"),
            required = false,
            now = 2_000L
        )
        assertEquals(base.planVersion + 1, updated.planVersion)
        assertEquals(2_000L, updated.updatedAt)
        val newShot = updated.scenes.single().shots.first { it.id == shot.id }
        assertEquals("新标题", newShot.title)
        assertEquals("新目的", newShot.purpose)
        assertEquals(listOf("要求A", "要求B"), newShot.requirements)
        assertEquals(false, newShot.required)
    }

    @Test
    fun addShotInsertsAfterTargetAndReindexes() {
        val first = scene.shots.first()
        val updated = PlanEditor.addShot(base, sceneId = scene.id, afterShotId = first.id, title = "补拍", now = 3_000L)
        assertEquals(base.planVersion + 1, updated.planVersion)
        val shots = updated.scenes.single().shots
        assertEquals(scene.shots.size + 1, shots.size)
        assertEquals("补拍", shots[1].title)
        assertEquals(listOf(1, 2, 3, 4, 5), shots.map { it.order })
        assertEquals(ShotType.MEDIUM, shots[1].shotType)
        assertEquals(ShotAngle.EYE_LEVEL, shots[1].angle)
        assertTrue(shots[1].required)
    }

    @Test
    fun deleteAndMoveRespectLastShotGuardAndOrder() {
        val first = scene.shots.first()
        val moved = PlanEditor.moveShot(base, first.id, 1, now = 4_000L)
        assertEquals(base.planVersion + 1, moved.planVersion)
        val movedShots = moved.scenes.single().shots.sortedBy { it.order }
        assertEquals(first.id, movedShots[1].id)
        assertEquals(listOf(1, 2, 3, 4), movedShots.map { it.order })

        val deleted = PlanEditor.deleteShot(moved, first.id, now = 5_000L)
        assertEquals(moved.planVersion + 1, deleted.planVersion)
        assertEquals(3, deleted.scenes.single().shots.size)

        // Deleting down to the last remaining shot must be a no-op.
        var p = base
        repeat(3) { p = PlanEditor.deleteShot(p, p.scenes.single().shots.first().id) }
        assertEquals(1, p.scenes.single().shots.size)
        val last = p.scenes.single().shots.single()
        val guarded = PlanEditor.deleteShot(p, last.id)
        assertSame(p, guarded)
    }

    @Test
    fun renameProjectDoesNotBumpPlanVersionButUpdatesTime() {
        val renamed = PlanEditor.renameProject(base, "  新项目名  ", now = 6_000L)
        assertEquals("新项目名", renamed.title)
        assertEquals(base.planVersion, renamed.planVersion)
        assertEquals(6_000L, renamed.updatedAt)
    }
}
