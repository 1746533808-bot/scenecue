package com.scenecue

import com.scenecue.domain.export.ProjectExportManifest
import com.scenecue.domain.model.TakeStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectExportManifestTest {

    @Test
    fun acceptedEntriesIncludeOnlyAcceptedTakesAndManifestContainsShots() {
        val project = TestFixtures.project()
        val shot = project.scenes.single().shots.first()
        val accepted = TestFixtures.take("take-accepted", shot.id, TakeStatus.ACCEPTED).copy(
            assetUri = "projects/${project.id}/media/take-accepted.mp4",
            mediaType = com.scenecue.domain.model.ShotMediaType.VIDEO
        )
        val rejected = TestFixtures.take("take-rejected", shot.id, TakeStatus.REJECTED)
        val entries = ProjectExportManifest.acceptedEntries(
            project = project,
            takes = listOf(accepted, rejected),
            exportedPaths = mapOf("take-accepted" to "media/take-accepted.mp4")
        )
        assertEquals(1, entries.size)
        assertEquals("take-accepted", entries.single().takeId)
        assertEquals(shot.title, entries.single().shotTitle)
        assertEquals("media/take-accepted.mp4", entries.single().exportedMediaPath)

        val json = ProjectExportManifest.buildJson(project, entries)
        assertTrue(json.contains("\"takeId\":\"take-accepted\""))
        assertTrue(json.contains("\"shotId\":\"${shot.id}\""))
        assertTrue(json.contains("\"required\":true") || json.contains("\"required\":false"))
        val md = ProjectExportManifest.buildMarkdown(project, entries)
        assertTrue(md.contains(project.title))
        assertTrue(md.contains(shot.title))
        assertTrue(md.contains("take-accepted"))
    }
}
