package com.scenecue

import com.scenecue.data.live.LiveAnalysisParseException
import com.scenecue.data.live.LiveAnalysisParser
import com.scenecue.data.live.MockLiveAnalysisProvider
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.DirectorAction
import com.scenecue.domain.live.GoalMatchStatus
import com.scenecue.domain.live.LiveAnalysisRequest
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.ProviderOutcome
import com.scenecue.domain.live.sanitizeSubjectIds
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
class LiveAnalysisTest {

    private val context = LiveShotContext(
        projectId = "project-demo",
        planVersion = 1,
        sceneId = "scene-stage",
        shotId = "shot-medium",
        shotTitle = "主唱中景",
        shotType = "MEDIUM",
        angle = "EYE_LEVEL",
        targetSubjectIds = listOf("subject-singer"),
        requirements = listOf("主体入框"),
        frameId = 7L,
        frameTimestampMs = 3_000L
    )

    private val exampleJson = """
        {
          "schemaVersion": "1.0",
          "analysisStatus": "PARTIAL",
          "sceneDescription": "校园舞台侧拍，主唱在画面左侧，右侧留白较多",
          "subjects": [
            {
              "planSubjectId": "subject-singer",
              "label": "主唱",
              "description": "位于画面左侧，面朝右前方",
              "approximateBox": {"left": 0.08, "top": 0.18, "right": 0.42, "bottom": 0.84},
              "confidence": 0.82
            }
          ],
          "spatialRelations": [
            {
              "subjectRefs": ["subject-singer"],
              "relation": "left_of_center",
              "description": "主体偏向画面左侧，右侧空白较大",
              "confidence": 0.75
            }
          ],
          "currentFrameAnalysis": {
            "summary": "主体可辨认，但头顶空间不足，构图重心偏左",
            "compositionIssues": ["头顶空间不足", "主体偏左"],
            "lightingIssues": [],
            "clarityIssues": [],
            "notes": "舞台灯光较亮，主体面部细节一般"
          },
          "shotGoalMatch": {
            "status": "PARTIAL",
            "score": 0.58,
            "matched": ["主体入框", "中景景别"],
            "missing": ["头顶空间", "主体居中"]
          },
          "directorDecision": {
            "action": "ADJUST_FRAMING",
            "instruction": "略微抬高手机并向右移动半步，让主体更居中",
            "reason": "给头顶留出空间，同时把右侧留白缩回来",
            "priority": 0.78
          },
          "nextShotSuggestion": {
            "suggestedShotId": "shot-close",
            "title": "主唱特写",
            "reason": "当前中景建立后，补一个特写可以增强节奏"
          },
          "confidence": 0.73,
          "anomalies": [
            {"code": "HEADROOM_LOW", "message": "头顶空间不足", "severity": "WARNING"}
          ]
        }
    """.trimIndent()

    @Test
    fun parsesProtocolExampleAndRoundTrips() {
        val analysis = LiveAnalysisParser.parse(exampleJson)

        assertEquals("1.0", analysis.schemaVersion)
        assertEquals(AnalysisStatus.PARTIAL, analysis.analysisStatus)
        assertEquals(GoalMatchStatus.PARTIAL, analysis.shotGoalMatch.status)
        assertEquals(DirectorAction.ADJUST_FRAMING, analysis.directorDecision.action)
        assertEquals("主唱", analysis.subjects.single().label)
        assertEquals("shot-close", analysis.nextShotSuggestion?.suggestedShotId)
        assertEquals(0.73f, analysis.confidence)

        val json = Json { encodeDefaults = true; explicitNulls = false }
        val encoded = json.encodeToString(analysis)
        val decoded = LiveAnalysisParser.parse(encoded)
        assertEquals(analysis, decoded)
    }

    @Test
    fun acceptsMarkdownFencedJson() {
        val fenced = "```json\n$exampleJson\n```"

        val analysis = LiveAnalysisParser.parse(fenced)

        assertEquals("校园舞台侧拍，主唱在画面左侧，右侧留白较多", analysis.sceneDescription)
    }

    @Test
    fun ignoresUnknownFieldsFromModel() {
        val withExtras = exampleJson.replace(
            "\"schemaVersion\": \"1.0\",",
            "\"schemaVersion\": \"1.0\", \"extraField\": {\"anything\": true},"
        )

        val analysis = LiveAnalysisParser.parse(withExtras)

        assertEquals("1.0", analysis.schemaVersion)
    }

    @Test
    fun rejectsOutOfRangeConfidence() {
        val bad = exampleJson.replace("\"confidence\": 0.73", "\"confidence\": 1.7")

        assertParseFails(bad)
    }

    @Test
    fun rejectsInvalidBoxAndBlankSummary() {
        assertParseFails(exampleJson.replace("\"right\": 0.42", "\"right\": 0.01"))
        assertParseFails(exampleJson.replace("\"left\": 0.08", "\"left\": 1.3"))
        assertParseFails(
            exampleJson.replace(
                "\"summary\": \"主体可辨认，但头顶空间不足，构图重心偏左\"",
                "\"summary\": \"  \""
            )
        )
        assertParseFails(exampleJson.replace("\"schemaVersion\": \"1.0\"", "\"schemaVersion\": \"2.0\""))
    }

    @Test
    fun rejectsUnknownEnumValue() {
        assertParseFails(exampleJson.replace("\"ADJUST_FRAMING\"", "\"TELEPORT_CAMERA\""))
        assertParseFails(exampleJson.replace("\"status\": \"PARTIAL\"", "\"status\": \"ALMOST\""))
    }

    @Test
    fun rejectsNonJson() {
        assertParseFails("sorry, I cannot analyze this image")
    }

    @Test
    fun unknownPlanSubjectIdIsDowngradedToPlainSubject() {
        val analysis = LiveAnalysisParser.parse(exampleJson)

        val sanitized = analysis.sanitizeSubjectIds(setOf("other-subject"))

        assertNull(sanitized.subjects.single().planSubjectId)
        assertEquals("主唱", sanitized.subjects.single().label)
        assertEquals(
            "subject-singer",
            analysis.sanitizeSubjectIds(setOf("subject-singer")).subjects.single().planSubjectId
        )
    }

    @Test
    fun mockProviderReturnsMarkedDeterministicResult() = runBlocking {
        val provider = MockLiveAnalysisProvider()
        val request = LiveAnalysisRequest(byteArrayOf(1, 2, 3), context)

        val first = provider.analyze(request) as ProviderOutcome.Success
        val second = provider.analyze(request) as ProviderOutcome.Success

        assertEquals("mock", provider.id)
        assertEquals(first.analysis, second.analysis)
        assertTrue(first.analysis.sceneDescription.contains("离线模拟"))
        assertTrue(first.analysis.anomalies.any { it.code == "MOCK_PROVIDER" })
        assertEquals("subject-singer", first.analysis.subjects.single().planSubjectId)
        LiveAnalysisParser.validate(first.analysis)
    }

    private fun assertParseFails(raw: String) {
        try {
            LiveAnalysisParser.parse(raw)
            fail("Expected LiveAnalysisParseException")
        } catch (expected: LiveAnalysisParseException) {
            assertTrue(expected.message?.isNotBlank() == true)
        }
    }
}
