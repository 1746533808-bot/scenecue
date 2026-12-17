package com.scenecue

import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.LiveSettingsStore
import com.scenecue.data.plan.SceneCuePlanService
import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.SubjectKind
import com.scenecue.domain.plan.PlanSource
import com.scenecue.domain.plan.TemplateProjectPlanService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SceneCuePlanServiceTest {

    private lateinit var server: MockWebServer
    private lateinit var settings: FakeSettingsStore

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        settings = FakeSettingsStore(
            LiveSettings(
                baseUrl = server.url("/").toString().trimEnd('/'),
                model = "deepseek-flash",
                apiKey = "test-key-secret",
                useMock = false
            )
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun service() = SceneCuePlanService(
        settingsStore = settings,
        fallback = TemplateProjectPlanService(now = { 1_000L }),
        now = { 2_000L }
    )

    private fun envelope(content: String): String = buildJsonObject {
        put(
            "choices",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put(
                            "message",
                            buildJsonObject {
                                put("role", "assistant")
                                put("content", content)
                            }
                        )
                        put("finish_reason", "stop")
                    }
                )
            }
        )
    }.toString()

    @Test
    fun aiPlanIsParsedFromModelResponseAndReflectsIntent() = runBlocking {
        val planJson = """
            {
              "title": "窗边拍操场",
              "goal": "隔着窗户记录操场上的学生活动",
              "style": "自然纪实",
              "targetDurationSec": 20,
              "subjects": [
                {"id": "subject-playground", "name": "操场上的学生", "kind": "GROUP", "description": "正在操场上活动"}
              ],
              "scenes": [
                {
                  "title": "窗外操场",
                  "narrativeRole": "建立环境与主体关系",
                  "description": "隔着教室窗户拍摄操场上的学生活动",
                  "locationHint": "窗边",
                  "shots": [
                    {
                      "title": "窗外全景",
                      "purpose": "带窗框交代操场环境",
                      "required": true,
                      "priority": 0.9,
                      "targetSubjectIds": ["subject-playground"],
                      "shotType": "WIDE",
                      "angle": "HIGH_ANGLE",
                      "framing": {"subjectFrameRatioMin": 0.15, "subjectFrameRatioMax": 0.4, "headroomRatioMin": 0.1, "ruleOfThirds": true, "notes": "窗框作为前景构图"},
                      "durationRange": {"minMs": 3000, "maxMs": 6000},
                      "actionDescription": "缓慢横移",
                      "requirements": ["保留窗框作为前景构图", "画面稳定"],
                      "acceptanceNotes": ["能看清操场活动"]
                    },
                    {
                      "title": "学生活动中景",
                      "purpose": "突出主体活动",
                      "required": true,
                      "priority": 0.85,
                      "targetSubjectIds": ["subject-playground"],
                      "shotType": "MEDIUM",
                      "angle": "HIGH_ANGLE",
                      "durationRange": {"minMs": 3000, "maxMs": 5000},
                      "requirements": ["主体清晰"],
                      "acceptanceNotes": ["活动可辨认"]
                    },
                    {
                      "title": "脚步/器材细节",
                      "purpose": "补充细节",
                      "required": false,
                      "priority": 0.4,
                      "targetSubjectIds": ["subject-playground"],
                      "shotType": "DETAIL",
                      "angle": "HIGH_ANGLE",
                      "requirements": ["可选补充镜头"]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val content = "```json\n$planJson\n```"
        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope(content)))

        val outcome = service().createPlanOutcome(
            CreativeIntent(text = "在窗边拍操场上的学生活动，保留窗框当前景", targetDurationSec = 20)
        )

        assertEquals(PlanSource.AI_GENERATED, outcome.source)
        val project = outcome.project
        assertEquals("窗边拍操场", project.title)
        assertEquals("隔着窗户记录操场上的学生活动", project.goal)
        assertEquals("自然纪实", project.style)
        assertEquals(20, project.targetDurationSec)
        assertEquals("在窗边拍操场上的学生活动，保留窗框当前景", project.brief)
        assertEquals(1, project.scenes.size)
        val scene = project.scenes.single()
        assertEquals("窗外操场", scene.title)
        assertEquals("隔着教室窗户拍摄操场上的学生活动", scene.description)
        assertEquals("窗边", scene.locationHint)
        assertEquals(3, scene.shots.size)
        assertEquals("窗外全景", scene.shots[0].title)
        assertEquals(ShotType.WIDE, scene.shots[0].shotType)
        assertEquals(ShotAngle.HIGH_ANGLE, scene.shots[0].angle)
        assertTrue(scene.shots[0].required)
        assertEquals(1, project.subjects.size)
        assertEquals("操场上的学生", project.subjects.single().name)
        assertEquals(SubjectKind.GROUP, project.subjects.single().kind)
        assertEquals(listOf(project.subjects.single().id), scene.shots[0].targetSubjectIds)
        assertTrue(scene.shots[0].requirements.contains("保留窗框作为前景构图"))
        assertTrue(scene.shots[0].acceptanceNotes.contains("能看清操场活动"))
        assertEquals("窗框作为前景构图", scene.shots[0].framing.notes)
        assertEquals(3_000L, scene.shots[0].durationRange?.minMs)
        assertEquals(6_000L, scene.shots[0].durationRange?.maxMs)
        assertFalse(scene.shots[2].required)

        val request = server.takeRequest()
        assertEquals("/chat/completions", request.path)
        assertEquals("Bearer test-key-secret", request.getHeader("Authorization"))
        val requestBody = request.body.readUtf8()
        assertTrue(requestBody.contains("\"model\":\"deepseek-flash\""))
        assertTrue(requestBody.contains("在窗边拍操场上的学生活动"))
        assertTrue(requestBody.contains("不要默认舞台"))
    }

    @Test
    fun referenceImagesAreSentAsMultimodalContent() = runBlocking {
        val planJson = """
            {
              "title": "参考图拍摄",
              "goal": "参考图片构图拍一张",
              "targetDurationSec": 15,
              "subjects": [],
              "scenes": [{
                "title": "场景",
                "description": "参考图场景",
                "shots": [{
                  "title": "主镜头",
                  "purpose": "参考构图",
                  "required": true,
                  "shotType": "MEDIUM",
                  "angle": "EYE_LEVEL",
                  "requirements": ["参考图片构图"]
                }]
              }]
            }
        """.trimIndent()
        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope(planJson)))
        val service = SceneCuePlanService(
            settingsStore = settings,
            fallback = TemplateProjectPlanService(now = { 1_000L }),
            referenceImageLoader = { uri ->
                if (uri == "content://reference/1") byteArrayOf(1, 2, 3) else null
            },
            now = { 2_000L }
        )
        val outcome = service.createPlanOutcome(
            CreativeIntent(
                text = "参考这张图拍",
                targetDurationSec = 15,
                references = listOf("content://reference/1")
            )
        )
        assertEquals(PlanSource.AI_GENERATED, outcome.source)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"type\":\"image_url\""))
        assertTrue(body.contains("data:image/jpeg;base64,AQID"))
        assertTrue(body.contains("已附上 1 张参考图"))
    }

    @Test
    fun invalidModelJsonFallsBackToNeutralTemplate() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(200).setBody(envelope("这不是 JSON")))

        val outcome = service().createPlanOutcome(CreativeIntent(text = "在窗边拍操场"))

        assertEquals(PlanSource.TEMPLATE_FALLBACK, outcome.source)
        assertTrue(outcome.notice.orEmpty().contains("INVALID_RESPONSE"))
        assertEquals("在窗边拍操场", outcome.project.brief)
        assertTrue(outcome.project.subjects.isEmpty())
        val shots = outcome.project.scenes.single().shots
        assertTrue(shots.none { it.title.contains("主唱") })
    }

    @Test
    fun authFailureFallsBackWithoutLeakingKey() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(401)
                .setBody("invalid key test-key-secret")
        )

        val outcome = service().createPlanOutcome(CreativeIntent(text = "拍窗外操场"))

        assertEquals(PlanSource.TEMPLATE_FALLBACK, outcome.source)
        assertTrue(outcome.notice.orEmpty().contains("AUTH"))
        assertFalse(outcome.notice.orEmpty().contains("test-key-secret"))
        assertEquals("拍窗外操场", outcome.project.brief)
    }

    @Test
    fun mockModeUsesTemplateFallbackWithoutNetworkCall() = runBlocking {
        settings.settings = settings.settings.copy(useMock = true)

        val outcome = service().createPlanOutcome(CreativeIntent(text = "在窗边拍操场"))

        assertEquals(PlanSource.TEMPLATE_FALLBACK, outcome.source)
        assertTrue(outcome.notice.orEmpty().contains("离线模拟"))
        assertEquals(0, server.requestCount)
        assertEquals("在窗边拍操场", outcome.project.brief)
    }

    private class FakeSettingsStore(var settings: LiveSettings) : LiveSettingsStore {
        override fun load(): LiveSettings = settings
        override fun save(settings: LiveSettings) {
            this.settings = settings
        }
    }
}
