package com.scenecue

import com.scenecue.data.local.JsonProjectStore
import com.scenecue.domain.model.ShotOverride
import com.scenecue.domain.model.ShotOverrideStatus
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class JsonProjectStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newStore(): JsonProjectStore = JsonProjectStore(tempFolder.newFolder())

    @Test
    fun loadMissingProjectReturnsNull() = runBlocking {
        val store = newStore()
        assertNull(store.load("no-such-project"))
    }

    @Test
    fun saveAndLoadLatestSnapshot() = runBlocking {
        val store = newStore()
        val v1 = TestFixtures.project(planVersion = 1)
        val v2 = TestFixtures.project(planVersion = 2).copy(title = "第二版计划")

        store.saveSnapshot(v1)
        assertEquals(v1, store.load(TestFixtures.PROJECT_ID))

        store.save(v2)
        assertEquals(v2, store.load(TestFixtures.PROJECT_ID))
        assertEquals(v1, store.loadSnapshot(TestFixtures.PROJECT_ID, 1))
        assertEquals(v2, store.loadSnapshot(TestFixtures.PROJECT_ID, 2))
        assertNull(store.loadSnapshot(TestFixtures.PROJECT_ID, 99))
    }

    @Test
    fun loadLatestProjectReturnsMostRecentlyUpdatedProject() = runBlocking {
        val store = newStore()
        val older = TestFixtures.project().copy(
            id = "project-older",
            planVersion = 1,
            updatedAt = 1_000L
        )
        val newer = TestFixtures.project().copy(
            id = "project-newer",
            planVersion = 2,
            updatedAt = 9_999_999_999_999L
        )

        store.saveSnapshot(older)
        store.saveSnapshot(newer)

        assertEquals(newer, store.loadLatestProject())
    }

    @Test
    fun deleteProjectRemovesSnapshotsAndTakes() = runBlocking {
        val store = newStore()
        val project = TestFixtures.project()
        val take = TestFixtures.take("take-1", TestFixtures.WIDE_ID, TakeStatus.ACCEPTED)
        store.saveSnapshot(project)
        store.saveTake(take)

        store.deleteProject(TestFixtures.PROJECT_ID)

        assertNull(store.load(TestFixtures.PROJECT_ID))
        assertEquals(emptyList<Take>(), store.loadTakes(TestFixtures.PROJECT_ID))
        assertNull(store.loadLatestProject())
    }

    @Test
    fun loadLatestProjectReturnsNullWhenNoProjects() = runBlocking {
        assertNull(newStore().loadLatestProject())
    }

    @Test
    fun saveLoadAndDeleteTake() = runBlocking {
        val store = newStore()
        val take = TestFixtures.take("take-1", TestFixtures.WIDE_ID, TakeStatus.ACCEPTED)

        store.saveTake(take)
        assertEquals(listOf(take), store.loadTakes(TestFixtures.PROJECT_ID))

        store.saveTake(take.copy(status = TakeStatus.REJECTED))
        assertEquals(TakeStatus.REJECTED, store.loadTakes(TestFixtures.PROJECT_ID).single().status)

        store.deleteTake(TestFixtures.PROJECT_ID, take.id)
        assertEquals(emptyList<Any>(), store.loadTakes(TestFixtures.PROJECT_ID))
    }

    @Test
    fun shotOverrideIsUpsertedPerShotAndPlanVersion() = runBlocking {
        val store = newStore()
        val first = ShotOverride(
            projectId = TestFixtures.PROJECT_ID,
            sceneId = TestFixtures.SCENE_ID,
            shotId = TestFixtures.CLOSE_ID,
            planVersion = 1,
            status = ShotOverrideStatus.SKIPPED,
            reason = "first",
            updatedAt = 10L
        )
        val second = first.copy(reason = "second", updatedAt = 20L)

        store.saveShotOverride(first)
        store.saveShotOverride(second)

        val loaded = store.loadShotOverrides(TestFixtures.PROJECT_ID)
        assertEquals(1, loaded.size)
        assertEquals("second", loaded.single().reason)
        assertEquals(20L, loaded.single().updatedAt)
    }

    @Test
    fun listProjectsReturnsEachProjectSortedByUpdatedAt() = runBlocking {
        val store = newStore()
        val first = TestFixtures.project().copy(
            id = "project-older",
            title = "旧项目",
            updatedAt = 100L
        )
        val second = TestFixtures.project().copy(
            id = "project-newer",
            title = "新项目",
            updatedAt = 200L
        )
        store.saveSnapshot(first)
        store.saveSnapshot(second)

        val all = store.listProjects()
        assertEquals(listOf("project-newer", "project-older"), all.map { it.id })
        assertEquals("新项目", all.first().title)
    }

    @Test
    fun corruptedSnapshotFailsLoudly() {
        val root = tempFolder.newFolder()
        val store = JsonProjectStore(root)
        val dir = File(root, "projects/${TestFixtures.PROJECT_ID}")
        dir.mkdirs()
        File(dir, "plan.v1.json").writeText("{not valid json", Charsets.UTF_8)

        assertThrows(SerializationException::class.java) {
            runBlocking { store.load(TestFixtures.PROJECT_ID) }
        }
    }
}
