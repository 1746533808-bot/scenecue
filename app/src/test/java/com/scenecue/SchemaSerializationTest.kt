package com.scenecue

import com.scenecue.data.local.SceneCueJson
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.PoseSample
import com.scenecue.domain.model.PoseTrack
import com.scenecue.domain.model.ShotOverride
import com.scenecue.domain.model.ShotOverrideStatus
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus
import com.scenecue.domain.model.TrackingStatus
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SchemaSerializationTest {

    @Test
    fun projectRoundTripKeepsPlanStructure() {
        val project = TestFixtures.project()
        val json = SceneCueJson.encodeToString(
            com.scenecue.domain.model.Project.serializer(),
            project
        )
        val decoded = SceneCueJson.decodeFromString(
            com.scenecue.domain.model.Project.serializer(),
            json
        )

        assertEquals(project, decoded)
        assertEquals(1, decoded.scenes.size)
        assertEquals(4, decoded.scenes.first().shots.size)
        assertEquals(3, decoded.scenes.first().shots.count { it.required })
        assertEquals(1, decoded.scenes.first().shots.count { !it.required })
    }

    @Test
    fun unknownFieldsAreIgnoredForForwardCompatibility() {
        val project = TestFixtures.project()
        val json = SceneCueJson.encodeToString(
            com.scenecue.domain.model.Project.serializer(),
            project
        )
        val withFutureField = json.dropLast(1) + ",\"futureField\":\"ignored\"}"
        val decoded = SceneCueJson.decodeFromString(
            com.scenecue.domain.model.Project.serializer(),
            withFutureField
        )

        assertEquals(project.id, decoded.id)
    }

    @Test
    fun invalidEnumIsRejected() {
        val project = TestFixtures.project()
        val json = SceneCueJson.encodeToString(
            com.scenecue.domain.model.Project.serializer(),
            project
        )
        val broken = json.replace("\"WIDE\"", "\"NOT_A_SHOT_TYPE\"")

        assertThrows(SerializationException::class.java) {
            SceneCueJson.decodeFromString(
                com.scenecue.domain.model.Project.serializer(),
                broken
            )
        }
    }

    @Test
    fun takeAndPoseTrackRoundTrip() {
        val take = TestFixtures.take(
            id = "take-001",
            shotId = TestFixtures.MEDIUM_ID,
            status = TakeStatus.ACCEPTED
        )
        val takeJson = SceneCueJson.encodeToString(Take.serializer(), take)
        assertEquals(take, SceneCueJson.decodeFromString(Take.serializer(), takeJson))

        val track = PoseTrack(
            takeId = take.id,
            cameraMode = com.scenecue.domain.model.CameraMode.AR_3D,
            startMonotonicNs = 100L,
            endMonotonicNs = 200L,
            samples = listOf(
                PoseSample(
                    monotonicNs = 100L,
                    tracking = TrackingStatus.TRACKING,
                    tx = 0f, ty = 1f, tz = 0f,
                    qx = 0f, qy = 0f, qz = 0f, qw = 1f
                )
            )
        )
        val trackJson = SceneCueJson.encodeToString(PoseTrack.serializer(), track)
        assertEquals(track, SceneCueJson.decodeFromString(PoseTrack.serializer(), trackJson))
    }

    @Test
    fun shotOverrideAndCoverageRoundTrip() {
        val override = ShotOverride(
            projectId = TestFixtures.PROJECT_ID,
            sceneId = TestFixtures.SCENE_ID,
            shotId = TestFixtures.CLOSE_ID,
            planVersion = 1,
            status = ShotOverrideStatus.SKIPPED,
            updatedAt = 10L
        )
        val overrideJson = SceneCueJson.encodeToString(ShotOverride.serializer(), override)
        assertEquals(
            override,
            SceneCueJson.decodeFromString(ShotOverride.serializer(), overrideJson)
        )

        val coverage: CoverageReport = TestFixtures.coverage()
        val coverageJson = SceneCueJson.encodeToString(CoverageReport.serializer(), coverage)
        assertEquals(
            coverage,
            SceneCueJson.decodeFromString(CoverageReport.serializer(), coverageJson)
        )
    }
}
