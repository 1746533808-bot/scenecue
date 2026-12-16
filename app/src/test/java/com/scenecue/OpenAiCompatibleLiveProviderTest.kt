package com.scenecue

import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.OpenAiCompatibleLiveProvider
import com.scenecue.domain.live.AnalysisErrorCode
import com.scenecue.domain.live.LiveAnalysisRequest
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.ProviderOutcome
import com.scenecue.domain.model.DurationRange
import com.scenecue.domain.model.FramingSpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenAiCompatibleLiveProviderTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private val context = LiveShotContext(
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
        frameTimestampMs = 2_000L
    )

    private val request = LiveAnalysisRequest(
        imageJpeg = "fake-jpeg-bytes".toByteArray(),
        context = context
    )

    private val analysisJson = """
        {
          "schemaVersion": "1.0",
          "analysisStatus": "OK",
          "sceneDescription": "舞台侧拍，主唱位于画面左侧",
          "subjects": [
            {
              "planSubjectId": "subject-singer",
              "label": "主唱",
              "description": "面朝右前方",
              "approximateBox": {"left": 0.1, "top": 0.1, "right": 0.5, "bottom": 0.8},
              "confidence": 0.8
            }
          ],
          "spatialRelations": [
            {
              "subjectRefs": ["subject-singer"],
              "relation": "left_of_center",
              "description": "主体偏向画面左侧",
              "confidence": 0.7
            }
          ],
          "currentFrameAnalysis": {
            "summary": "主体清晰，构图略偏左",
            "compositionIssues": ["主体偏左"],
            "lightingIssues": [],
            "clarityIssues": []
          },
          "shotGoalMatch": {
            "status": "PARTIAL",
            "score": 0.65,
            "matched": ["主体入框"],
            "missing": ["主体居中"]
          },
          "directorDecision": {
            "action": "ADJUST_FRAMING",
            "instruction": "向右移动半步",
            "reason": "让主体更居中",
            "priority": 0.7
          },
          "confidence": 0.78,
          "anomalies": []
        }
    """.trimIndent()

    private fun envelope(content: String): String = buildJsonObject {
        put("id", "chatcmpl-test")
        put("object", "chat.completion")
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("index", 0)
                put("message", buildJsonObject {
                    put("role", "assistant")
                    put("content", content)
                })
                put("finish_reason", "stop")
            })
        })
    }.toString()

    private fun provider(
        apiKey: String = "sk-test-secret",
        client: OkHttpClient = OpenAiCompatibleLiveProvider.defaultClient()
    ) = OpenAiCompatibleLiveProvider(
        apiKey = apiKey,
        baseUrl = server.url("/").toString().trimEnd('/'),
        model = "deepseek-flash",
        client = client
    )

    @Test
    fun sendsOpenAiCompatibleMultimodalRequestAndParsesResponse() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope(analysisJson)))

        val outcome = provider().analyze(request)

        val success = outcome as ProviderOutcome.Success
        assertEquals("舞台侧拍，主唱位于画面左侧", success.analysis.sceneDescription)
        assertEquals("subject-singer", success.analysis.subjects.single().planSubjectId)
        assertEquals(0.78f, success.analysis.confidence)

        val recorded = server.takeRequest()
        assertEquals("POST", recorded.method)
        assertEquals("/chat/completions", recorded.path)
        assertEquals("Bearer sk-test-secret", recorded.getHeader("Authorization"))
        val rawBody = recorded.body.readUtf8()
        val body = Json.parseToJsonElement(rawBody).jsonObject
        assertEquals("deepseek-flash", body["model"]!!.jsonPrimitive.content)
        assertFalse(body["stream"]!!.jsonPrimitive.content.toBoolean())
        val messages = body["messages"]!!.jsonArray
        assertEquals(2, messages.size)
        assertEquals("system", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        val userContent = messages[1].jsonObject["content"]!!.jsonArray
        val prompt = userContent[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(prompt.contains(TestFixtures.MEDIUM_ID))
        assertTrue(prompt.contains("主唱中景"))
        val imageUrl = userContent[1].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content
        val prefix = "data:image/jpeg;base64,"
        assertTrue(imageUrl.startsWith(prefix))
        val decoded = Base64.getDecoder().decode(imageUrl.removePrefix(prefix))
        assertTrue(decoded.contentEquals("fake-jpeg-bytes".toByteArray()))
        assertFalse(rawBody.contains("sk-test-secret"))
    }

    @Test
    fun promptContainsTaskGoalAndFullShotConstraints() = runBlocking {
        val richContext = context.copy(
            projectTitle = "校园舞台短片",
            projectBrief = "拍一段 30 秒校园演出短片，突出主唱和现场氛围",
            projectGoal = "舞台演出短片",
            projectStyle = "自然、纪实",
            targetDurationSec = 30,
            sceneTitle = "舞台演出",
            sceneDescription = "主舞台与观众区",
            shotPurpose = "建立舞台全景",
            actionDescription = "主唱向右移动",
            targetSubjectNames = listOf("主唱"),
            framing = FramingSpec(
                subjectFrameRatioMin = 0.2f,
                subjectFrameRatioMax = 0.5f,
                headroomRatioMin = 0.1f,
                ruleOfThirds = true,
                notes = "主体居中偏右"
            ),
            durationRange = DurationRange(3_000L, 6_000L),
            requirements = listOf("主体入框", "头顶留空间"),
            acceptanceNotes = listOf("主体清晰", "无遮挡"),
            localMetricsSummary = "亮度正常(0.52), 清晰度可能模糊(0.08), 画面有变化(0.12)"
        )
        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope(analysisJson)))

        val outcome = provider().analyze(LiveAnalysisRequest("rich-jpeg".toByteArray(), richContext))
        assertTrue(outcome is ProviderOutcome.Success)

        val rawBody = server.takeRequest().body.readUtf8()
        val messages = Json.parseToJsonElement(rawBody).jsonObject["messages"]!!.jsonArray
        val prompt = messages[1].jsonObject["content"]!!.jsonArray[0]
            .jsonObject["text"]!!.jsonPrimitive.content
        listOf(
            "拍一段 30 秒校园演出短片，突出主唱和现场氛围",
            "goal: 舞台演出短片",
            "style: 自然、纪实",
            "targetDurationSec: 30",
            "title: 舞台演出",
            "description: 主舞台与观众区",
            "purpose: 建立舞台全景",
            "action: 主唱向右移动",
            "targetSubjectNames: 主唱",
            "requirements: 主体入框; 头顶留空间",
            "subjectFrameRatioMin=0.2",
            "subjectFrameRatioMax=0.5",
            "headroomRatioMin=0.1",
            "ruleOfThirds=true",
            "notes=主体居中偏右",
            "durationRangeMs: 3000..6000",
            "acceptanceNotes: 主体清晰; 无遮挡",
            "localMetrics (rough estimate",
            "亮度正常(0.52), 清晰度可能模糊(0.08), 画面有变化(0.12)"
        ).forEach { expected ->
            assertTrue("prompt missing '$expected':\n$prompt", prompt.contains(expected))
        }
    }

    @Test
    fun parsesMarkdownFencedModelContent() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope("```json\n$analysisJson\n```")))

        val outcome = provider().analyze(request)

        assertTrue(outcome is ProviderOutcome.Success)
    }

    @Test
    fun mapsHttpErrorsToExplicitCodes() = runBlocking {
        val p = provider()

        server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
        val auth = p.analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.AUTH, auth.error.code)
        assertFalse(auth.error.retryable)

        server.enqueue(MockResponse().setResponseCode(429).setBody("slow down"))
        val rate = p.analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.RATE_LIMIT, rate.error.code)
        assertTrue(rate.error.retryable)

        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))
        val serverError = p.analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.SERVER, serverError.error.code)
        assertTrue(serverError.error.retryable)

        server.enqueue(MockResponse().setResponseCode(400).setBody("bad model sk-test-secret"))
        val badRequest = p.analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.SERVER, badRequest.error.code)
        assertFalse(badRequest.error.message.contains("sk-test-secret"))
    }

    @Test
    fun mapsInvalidEnvelopeAndInvalidAnalysisToInvalidResponse() = runBlocking {
        val p = provider()

        server.enqueue(MockResponse().setResponseCode(200).setBody("not json"))
        val badEnvelope = p.analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.INVALID_RESPONSE, badEnvelope.error.code)

        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope("not json analysis")))
        val badContent = p.analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.INVALID_RESPONSE, badContent.error.code)

        server.enqueue(
            MockResponse().setResponseCode(200).setBody(
                envelope(analysisJson.replace("\"confidence\": 0.78", "\"confidence\": 1.8"))
            )
        )
        val badConfidence = p.analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.INVALID_RESPONSE, badConfidence.error.code)
    }

    @Test
    fun mapsReadTimeoutToTimeoutFailure() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val client = OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.MILLISECONDS)
            .callTimeout(1, TimeUnit.SECONDS)
            .build()

        val outcome = provider(client = client).analyze(request)

        val failure = outcome as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.TIMEOUT, failure.error.code)
        assertTrue(failure.error.retryable)
    }

    @Test
    fun missingKeyOrInvalidBaseUrlFailsWithoutNetwork() = runBlocking {
        val missing = OpenAiCompatibleLiveProvider(
            apiKey = "",
            baseUrl = LiveSettings.DEFAULT_BASE_URL
        ).analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.NOT_CONFIGURED, missing.error.code)

        val invalid = OpenAiCompatibleLiveProvider(
            apiKey = "sk-test",
            baseUrl = "not a url"
        ).analyze(request) as ProviderOutcome.Failure
        assertEquals(AnalysisErrorCode.NOT_CONFIGURED, invalid.error.code)
    }

    @Test
    fun settingsMarkMissingKeyAsMockEffective() {
        val real = LiveSettings(useMock = false, apiKey = "sk-test")
        assertFalse(real.isMockEffective)
        assertTrue(real.hasApiKey)
        assertEquals("已配置（••••••）", real.maskedKey)

        val noKey = LiveSettings(useMock = false, apiKey = "")
        assertTrue(noKey.isMockEffective)
        assertEquals("未配置", noKey.maskedKey)

        assertTrue(LiveSettings(useMock = true, apiKey = "sk-test").isMockEffective)
    }
}
