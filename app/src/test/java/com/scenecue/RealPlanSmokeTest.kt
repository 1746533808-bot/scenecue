package com.scenecue

import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.LiveSettingsStore
import com.scenecue.data.plan.SceneCuePlanService
import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.plan.PlanSource
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in real DeepSeek planning smoke test. Prompt is SKIPPED unless
 * SCENECUE_RUN_REAL_API_SMOKE=1 and SCENECUE_REAL_API_KEY is set. Never logs the key.
 */
class RealPlanSmokeTest {

    @Test
    fun realModelGeneratesIntentDrivenPlan() = runBlocking {
        val enabled = System.getenv("SCENECUE_RUN_REAL_API_SMOKE") == "1"
        val apiKey = System.getenv("SCENECUE_REAL_API_KEY").orEmpty()
        assumeTrue("Real API smoke skipped (set SCENECUE_RUN_REAL_API_SMOKE=1 and SCENECUE_REAL_API_KEY)", enabled && apiKey.isNotBlank())
        val baseUrl = System.getenv("SCENECUE_REAL_API_BASE_URL")?.takeIf { it.isNotBlank() }
            ?: LiveSettings.DEFAULT_BASE_URL
        val model = System.getenv("SCENECUE_REAL_API_MODEL")?.takeIf { it.isNotBlank() }
            ?: LiveSettings.DEFAULT_MODEL
        val store = object : LiveSettingsStore {
            override fun load(): LiveSettings = LiveSettings(
                baseUrl = baseUrl,
                model = model,
                apiKey = apiKey,
                useMock = false
            )
            override fun save(settings: LiveSettings) = Unit
        }
        val intent = CreativeIntent(
            text = "在窗边拍操场上的学生活动，窗框作为前景构图，不要当作遮挡物",
            targetDurationSec = 20
        )
        val outcome = SceneCuePlanService(store).createPlanOutcome(intent)
        val project = outcome.project
        val shots = project.scenes.flatMap { it.shots }
        val summary = buildString {
            appendLine("source=${outcome.source}")
            appendLine("notice=${outcome.notice}")
            appendLine("title=${project.title}")
            appendLine("goal=${project.goal}")
            appendLine("brief=${project.brief}")
            appendLine("duration=${project.targetDurationSec}")
            appendLine("subjects=${project.subjects.joinToString { "${it.name}(${it.kind})" }}")
            project.scenes.forEach { scene ->
                appendLine("scene[${scene.order}] ${scene.title}: ${scene.description}")
                scene.shots.forEach { shot ->
                    appendLine("  shot[${shot.order}] ${shot.title} | ${shot.shotType}/${shot.angle} | required=${shot.required} | subjects=${shot.targetSubjectIds.size} | req=${shot.requirements.joinToString("; ")}")
                }
            }
        }
        val report = File("build/reports/plan_api_smoke.txt")
        report.parentFile?.mkdirs()
        report.writeText(summary)
        println("PLAN_SMOKE\n$summary")

        assertEquals(PlanSource.AI_GENERATED, outcome.source)
        assertEquals(intent.text, project.brief)
        assertEquals(20, project.targetDurationSec)
        assertTrue(project.title.isNotBlank())
        assertTrue(shots.isNotEmpty())
        assertTrue(shots.any { it.title.contains("窗") || it.requirements.any { r -> r.contains("窗") } || (it.purpose?.contains("窗") == true) })
        assertTrue(shots.none { it.title.contains("主唱") || it.title.contains("舞台") })
        assertFalse(shots.any { it.purpose?.contains("主唱") == true || it.purpose?.contains("舞台") == true })
    }
}
