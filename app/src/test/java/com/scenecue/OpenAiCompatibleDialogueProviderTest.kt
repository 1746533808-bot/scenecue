package com.scenecue

import com.scenecue.data.dialogue.OpenAiCompatibleDialogueProvider
import com.scenecue.domain.dialogue.DialogueErrorCode
import com.scenecue.domain.dialogue.DialogueOutcome
import com.scenecue.domain.dialogue.DialogueRequest
import com.scenecue.domain.dialogue.DialogueRole
import com.scenecue.domain.dialogue.DialogueTurn
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.CurrentFrameAnalysis
import com.scenecue.domain.live.DirectorAction
import com.scenecue.domain.live.DirectorDecision
import com.scenecue.domain.live.GoalMatchStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.ShotGoalMatch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OpenAiCompatibleDialogueProviderTest {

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

    private val project = TestFixtures.project()
    private val shot = project.scenes.single().shots[1]
    private val latestAnalysis = LiveAnalysis(
        schemaVersion = "1.0",
        analysisStatus = AnalysisStatus.OK,
        sceneDescription = "主唱位于画面左侧",
        currentFrameAnalysis = CurrentFrameAnalysis(summary = "构图略偏左"),
        shotGoalMatch = ShotGoalMatch(status = GoalMatchStatus.PARTIAL, score = 0.6f, missing = listOf("主体居中")),
        directorDecision = DirectorDecision(
            action = DirectorAction.ADJUST_FRAMING,
            instruction = "向右移动半步",
            reason = "让主体居中"
        ),
        confidence = 0.75f
    )

    private fun request(text: String) = DialogueRequest(
        project = project,
        sceneTitle = "舞台演出",
        shot = shot,
        latestAnalysis = latestAnalysis,
        localMetricsSummary = "亮度正常(0.5)",
        history = listOf(
            DialogueTurn(DialogueRole.USER, "我想拍主唱中景", 1L),
            DialogueTurn(DialogueRole.DIRECTOR, "好的，先保持主体在画面中心", 2L)
        ),
        userText = text
    )

    private fun envelope(content: String): String = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject {
                put("message", buildJsonObject {
                    put("role", "assistant")
                    put("content", content)
                })
                put("finish_reason", "stop")
            })
        })
    }.toString()

    private fun provider(apiKey: String = "sk-dialogue-test") =
        OpenAiCompatibleDialogueProvider(
            apiKey = apiKey,
            baseUrl = server.url("/").toString().trimEnd('/'),
            model = "deepseek-flash"
        )

    @Test
    fun sendsContextAndHistoryAndParsesReply() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope("好的，比刚才更居中了，再向右一点。")))

        val outcome = provider().reply(request("这样呢，再往左一点"))

        val success = outcome as DialogueOutcome.Success
        assertEquals("好的，比刚才更居中了，再向右一点。", success.reply)
        val recorded = server.takeRequest()
        assertEquals("/chat/completions", recorded.path)
        assertEquals("Bearer sk-dialogue-test", recorded.getHeader("Authorization"))
        val body = Json.parseToJsonElement(recorded.body.readUtf8()).jsonObject
        val messages = body["messages"]!!.jsonArray
        assertEquals("system", messages[0].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("user", messages[1].jsonObject["role"]!!.jsonPrimitive.content)
        assertEquals("assistant", messages[2].jsonObject["role"]!!.jsonPrimitive.content)
        val userMessage = messages.last().jsonObject["content"]!!.jsonPrimitive.content
        listOf(
            "主唱中景",
            "requirements",
            "durationRangeMs",
            "directorAdvice: 向右移动半步",
            "localMetrics",
            "再往左一点"
        ).forEach { expected ->
            assertTrue("prompt missing $expected", userMessage.contains(expected))
        }
    }

    @Test
    fun mapsErrorsToExplicitCodes() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
        val auth = provider().reply(request("你好")) as DialogueOutcome.Failure
        assertEquals(DialogueErrorCode.AUTH, auth.code)

        server.enqueue(MockResponse().setResponseCode(429).setBody("slow"))
        val rate = provider().reply(request("你好")) as DialogueOutcome.Failure
        assertEquals(DialogueErrorCode.RATE_LIMIT, rate.code)

        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope(" ")))
        val invalid = provider().reply(request("你好")) as DialogueOutcome.Failure
        assertEquals(DialogueErrorCode.INVALID_RESPONSE, invalid.code)
    }

    @Test
    fun missingKeyFailsWithoutNetwork() = runBlocking {
        val outcome = provider(apiKey = "").reply(request("你好")) as DialogueOutcome.Failure
        assertEquals(DialogueErrorCode.NOT_CONFIGURED, outcome.code)
        assertFalse(outcome.message.isBlank())
    }
}
