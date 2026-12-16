package com.scenecue

import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.OpenAiCompatibleLiveProvider
import com.scenecue.domain.live.LiveAnalysisRequest
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.ProviderOutcome
import com.scenecue.domain.model.DurationRange
import com.scenecue.domain.model.FramingSpec
import java.io.File
import java.net.URI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Optional Phase 5 real API smoke. Skipped in normal unit test runs unless
 * SCENECUE_RUN_REAL_API_SMOKE=1 is set. Reads DEEPSEEK_API_KEY from the environment only;
 * never prints or writes the key or frame bytes. Writes a sanitized summary line to
 * app/build/reports/live_api_smoke.txt.
 */
class RealApiSmokeTest {

    @Test
    fun realDeepSeekSmoke() {
        assumeTrue(
            "Set SCENECUE_RUN_REAL_API_SMOKE=1 to run real API smoke",
            System.getenv("SCENECUE_RUN_REAL_API_SMOKE") == "1"
        )
        val apiKey = System.getenv("DEEPSEEK_API_KEY")
        assumeTrue("DEEPSEEK_API_KEY is not configured", !apiKey.isNullOrBlank())

        val baseUrl = System.getenv("SCENECUE_SMOKE_BASE_URL")
            ?.takeIf { it.isNotBlank() } ?: LiveSettings.DEFAULT_BASE_URL
        val model = System.getenv("SCENECUE_SMOKE_MODEL")
            ?.takeIf { it.isNotBlank() } ?: LiveSettings.DEFAULT_MODEL
        val provider = OpenAiCompatibleLiveProvider(
            apiKey = apiKey.orEmpty(),
            baseUrl = baseUrl,
            model = model
        )
        val context = LiveShotContext(
            projectId = TestFixtures.PROJECT_ID,
            planVersion = 1,
            sceneId = TestFixtures.SCENE_ID,
            shotId = TestFixtures.MEDIUM_ID,
            shotTitle = "主唱中景",
            shotType = "MEDIUM",
            angle = "EYE_LEVEL",
            targetSubjectIds = listOf("subject-singer"),
            requirements = listOf("主体入框", "头顶留空间"),
            frameId = 3L,
            frameTimestampMs = 2_000L,
            projectTitle = "校园舞台短片",
            projectBrief = "拍一段 30 秒校园演出短片，突出主唱和现场氛围",
            projectGoal = "舞台演出短片",
            projectStyle = "自然、纪实",
            targetDurationSec = 30,
            sceneTitle = "舞台演出",
            sceneDescription = "舞台与观众区",
            shotPurpose = "突出主唱",
            actionDescription = "主唱向右移动",
            targetSubjectNames = listOf("主唱"),
            framing = FramingSpec(
                subjectFrameRatioMin = 0.2f,
                subjectFrameRatioMax = 0.5f,
                headroomRatioMin = 0.1f,
                ruleOfThirds = true,
                notes = "主体居中，头顶留空间"
            ),
            durationRange = DurationRange(3_000L, 5_000L),
            acceptanceNotes = listOf("主体清晰", "无遮挡")
        )

        val startedAtNs = System.nanoTime()
        val outcome = runBlocking {
            provider.analyze(LiveAnalysisRequest(syntheticJpeg(), context))
        }
        val latencyMs = (System.nanoTime() - startedAtNs) / 1_000_000L
        val summary = when (outcome) {
            is ProviderOutcome.Success -> {
                val analysis = outcome.analysis
                "status=SUCCESS provider=${provider.id} model=$model latencyMs=$latencyMs " +
                    "schemaVersion=${analysis.schemaVersion} analysisStatus=${analysis.analysisStatus} " +
                    "confidence=${analysis.confidence} subjects=${analysis.subjects.size} " +
                    "decision=${analysis.directorDecision.action} " +
                    "goalMatch=${analysis.shotGoalMatch.status} " +
                    "anomalies=${analysis.anomalies.joinToString(",") { it.code }} " +
                    "sceneDescription=${analysis.sceneDescription}"
            }
            is ProviderOutcome.Failure -> {
                "status=FAILURE provider=${provider.id} model=$model latencyMs=$latencyMs " +
                    "code=${outcome.error.code} retryable=${outcome.error.retryable} " +
                    "message=${outcome.error.message}"
            }
        }
        val report = File("build/reports/live_api_smoke.txt")
        report.parentFile?.mkdirs()
        val host = runCatching { URI(baseUrl).host }.getOrNull() ?: baseUrl
        report.writeText(
            buildString {
                appendLine("timestampMs=${System.currentTimeMillis()}")
                appendLine("baseUrlHost=$host")
                appendLine(summary)
            }
        )
        println(summary)
        assertTrue("Real API smoke failed: $summary", outcome is ProviderOutcome.Success)
    }

    private fun syntheticJpeg(): ByteArray {
        val stream = javaClass.getResourceAsStream("/smoke_frame.jpg")
            ?: error("Missing test resource smoke_frame.jpg")
        return stream.use { it.readBytes() }
    }
}
