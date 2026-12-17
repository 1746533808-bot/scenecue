package com.scenecue

import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.plan.ProjectPlanService
import com.scenecue.domain.plan.TemplateProjectPlanService
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectPlanServiceTest {

    private val service: ProjectPlanService = TemplateProjectPlanService(now = { 1_000L })

    @Test
    fun createPlanHasG1Shape() = runBlocking {
        val project = service.createPlan(
            CreativeIntent(
                text = "拍一段 30 秒校园演出短片",
                targetDurationSec = 30
            )
        )

        assertEquals(1, project.scenes.size)
        val shots = project.scenes.single().shots
        assertEquals(3, shots.count { it.required })
        assertEquals(1, shots.count { !it.required })
        assertEquals(1, project.planVersion)
        assertEquals(30, project.targetDurationSec)
        assertEquals(1_000L, project.createdAt)
    }

    @Test
    fun planReferencesOnlyExistingSubjectsAndNonBlankIds() = runBlocking {
        val project = service.createPlan(CreativeIntent(text = "舞台短片"))
        val subjectIds = project.subjects.map { it.id }.toSet()

        assertTrue(project.id.isNotBlank())
        assertTrue(project.scenes.all { it.id.isNotBlank() })
        assertTrue(project.scenes.flatMap { it.shots }.all { it.id.isNotBlank() })
        project.scenes.flatMap { it.shots }.forEach { shot ->
            assertTrue(shot.targetSubjectIds.all { it in subjectIds })
        }
        assertNotNull(project.scenes.single().shots.first().durationRange)
    }

    @Test
    fun nonStageTaskGetsGenericPlanWithoutStageSubject() = runBlocking {
        val project = service.createPlan(
            CreativeIntent(text = "在窗边拍操场上的学生活动", targetDurationSec = 20)
        )

        assertEquals("在窗边拍操场上的学生活动", project.brief)
        assertTrue(project.title.contains("操场"))
        assertTrue(project.subjects.isEmpty())
        assertEquals(1, project.scenes.size)
        val scene = project.scenes.single()
        assertEquals("在窗边拍操场上的学生活动", scene.description)
        val shots = scene.shots
        assertEquals(3, shots.count { it.required })
        assertEquals(1, shots.count { !it.required })
        shots.forEach { shot ->
            assertTrue(shot.targetSubjectIds.isEmpty())
            assertTrue(shot.title.contains("主唱").not())
        }
        assertTrue(shots.first().requirements.any { it.contains("操场") })
    }

    @Test
    fun singleShotModeProducesOnlyOneRequiredShot() = runBlocking {
        val project = service.createPlan(
            CreativeIntent(
                text = "拍一张桌上的咖啡",
                projectType = "SINGLE_SHOT",
                targetDurationSec = 10
            )
        )
        val shots = project.scenes.single().shots
        assertEquals(1, shots.size)
        assertTrue(shots.single().required)
        assertEquals(com.scenecue.domain.model.ShotType.MEDIUM, shots.single().shotType)
    }

    @Test
    fun fallbackNeverInfersStageOrSingerFromKeywords() = runBlocking {
        val project = service.createPlan(CreativeIntent(text = "校园演出短片"))

        assertTrue(project.subjects.isEmpty())
        assertTrue(project.scenes.flatMap { it.shots }.none { it.title.contains("主唱") })
        assertEquals("校园演出短片", project.brief)
    }

    @Test
    fun revisePlanIncrementsPlanVersion() = runBlocking {
        val original = service.createPlan(CreativeIntent(text = "初版"))
        val revised = service.revisePlan(original, "把重点放在主唱特写")

        assertEquals(original.planVersion + 1, revised.project.planVersion)
        assertEquals("把重点放在主唱特写", revised.project.brief)
        assertTrue(revised.changeSummary.isNotEmpty())
    }
}
