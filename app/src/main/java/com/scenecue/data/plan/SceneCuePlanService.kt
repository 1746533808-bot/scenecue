package com.scenecue.data.plan

import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.LiveSettingsStore
import com.scenecue.data.live.OpenAiCompatibleLiveProvider
import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.model.DurationRange
import com.scenecue.domain.model.FramingSpec
import com.scenecue.domain.model.PlanRevision
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.ProjectStatus
import com.scenecue.domain.model.Scene
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.Subject
import com.scenecue.domain.model.SubjectKind
import com.scenecue.domain.plan.PlanCreationOutcome
import com.scenecue.domain.plan.PlanSource
import com.scenecue.domain.plan.ProjectPlanService
import com.scenecue.domain.plan.TemplateProjectPlanService
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * LLM-backed shooting plan service. Uses the configured OpenAI-compatible chat model
 * (DeepSeek by default) to analyze the photographer's natural-language intent and generate
 * a schema-conformant Project/Scene/Shot plan. Falls back to the neutral template only when
 * mock mode is active or the model/network response is unavailable; the fallback source is
 * reported explicitly so the UI never pretends it is AI output.
 */
class SceneCuePlanService(
    private val settingsStore: LiveSettingsStore,
    private val fallback: ProjectPlanService = TemplateProjectPlanService(),
    private val client: OkHttpClient = OpenAiCompatibleLiveProvider.defaultClient(),
    private val referenceImageLoader: (String) -> ByteArray? = { null },
    private val now: () -> Long = System::currentTimeMillis
) : ProjectPlanService {

    override suspend fun createPlan(intent: CreativeIntent): Project = createPlanOutcome(intent).project

    override suspend fun createPlanOutcome(intent: CreativeIntent): PlanCreationOutcome {
        val settings = settingsStore.load()
        if (settings.isMockEffective) {
            return PlanCreationOutcome(
                project = fallback.createPlan(intent),
                source = PlanSource.TEMPLATE_FALLBACK,
                notice = "离线模拟/未配置 API Key：使用模板兜底计划"
            )
        }
        return try {
            val project = requestPlan(intent, settings)
            PlanCreationOutcome(
                project = project,
                source = PlanSource.AI_GENERATED,
                notice = "AI 已根据任务生成拍摄计划"
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: PlanFailure) {
            fallbackOutcome(intent, "${e.code}：${e.message}")
        } catch (e: Exception) {
            fallbackOutcome(intent, "UNKNOWN：${e.message ?: e::class.java.simpleName}")
        }
    }

    override suspend fun revisePlan(project: Project, instruction: String): PlanRevision {
        val settings = settingsStore.load()
        if (!settings.isMockEffective) {
            try {
                val generated = requestPlan(
                    intent = CreativeIntent(
                        text = instruction,
                        targetDurationSec = project.targetDurationSec
                    ),
                    settings = settings
                )
                return PlanRevision(
                    project = generated.copy(
                        id = project.id,
                        planVersion = project.planVersion + 1,
                        status = project.status,
                        createdAt = project.createdAt,
                        updatedAt = now()
                    ),
                    changeSummary = listOf("AI 根据指令重新生成计划；planVersion=${project.planVersion + 1}")
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // fall through to template revision
            }
        }
        return fallback.revisePlan(project, instruction)
    }

    private suspend fun fallbackOutcome(
        intent: CreativeIntent,
        reason: String
    ): PlanCreationOutcome {
        val project = fallback.createPlan(intent)
        return PlanCreationOutcome(
            project = project,
            source = PlanSource.TEMPLATE_FALLBACK,
            notice = "AI 计划生成失败（$reason），已使用模板兜底"
        )
    }

    private suspend fun requestPlan(intent: CreativeIntent, settings: LiveSettings): Project {
        if (settings.apiKey.isBlank()) throw PlanFailure("NOT_CONFIGURED", "API Key 未配置")
        val httpRequest = try {
            Request.Builder()
                .url("${settings.baseUrl.trim().trimEnd('/')}/chat/completions")
                .header("Authorization", "Bearer ${settings.apiKey}")
                .post(buildRequestBody(intent, settings).toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            throw PlanFailure("NOT_CONFIGURED", "Base URL 无效: ${e.message}")
        }
        val response = try {
            executeCancellable(httpRequest)
        } catch (e: SocketTimeoutException) {
            throw PlanFailure("TIMEOUT", "计划生成请求超时")
        } catch (e: IOException) {
            throw PlanFailure("NETWORK", e.message ?: "网络错误")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw PlanFailure("UNKNOWN", e.message ?: e::class.java.simpleName)
        }
        response.use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw httpFailure(resp.code, body, settings.apiKey)
            val content = try {
                extractContent(body)
            } catch (e: Exception) {
                throw PlanFailure("INVALID_RESPONSE", "响应格式不符合 chat/completions: ${e.message}")
            }
            return parsePlanJson(content, intent)
        }
    }

    private fun parsePlanJson(raw: String, intent: CreativeIntent): Project {
        val candidate = extractJsonObject(raw)
            ?: throw PlanFailure("INVALID_RESPONSE", "模型输出不包含 JSON 对象")
        val dto = try {
            json.decodeFromString(PlanDto.serializer(), candidate)
        } catch (e: SerializationException) {
            throw PlanFailure("INVALID_RESPONSE", "计划 JSON 解析失败: ${e.message}")
        } catch (e: IllegalArgumentException) {
            throw PlanFailure("INVALID_RESPONSE", "计划 JSON 解析失败: ${e.message}")
        }
        return mapPlan(dto, intent)
    }

    private fun mapPlan(dto: PlanDto, intent: CreativeIntent): Project {
        val projectId = newId("project")
        val timestamp = now()
        val title = dto.title?.trim()?.takeIf { it.isNotEmpty() }
            ?: intent.text.trim().take(24).ifBlank { "拍摄计划" }
        val goal = dto.goal?.trim()?.takeIf { it.isNotEmpty() }
            ?: "按任务描述完成拍摄"
        val duration = (dto.targetDurationSec ?: intent.targetDurationSec ?: 30)
            .coerceIn(3, 600)

        val subjectIdMap = LinkedHashMap<String, String>()
        val subjectNameMap = LinkedHashMap<String, String>()
        val subjects = dto.subjects.mapNotNull { subjectDto ->
            val name = subjectDto.name?.trim().orEmpty()
            if (name.isEmpty()) return@mapNotNull null
            val newId = newId("subject")
            subjectDto.id?.trim()?.takeIf { it.isNotEmpty() }?.let { original ->
                subjectIdMap[original] = newId
            }
            subjectNameMap[name] = newId
            Subject(
                id = newId,
                projectId = projectId,
                name = name,
                kind = parseEnum(subjectDto.kind, SubjectKind.OTHER),
                description = subjectDto.description?.trim()?.takeIf { it.isNotEmpty() }
            )
        }

        val scenes = dto.scenes.mapIndexedNotNull { sceneIndex, sceneDto ->
            val sceneId = newId("scene")
            val shots = sceneDto.shots.mapIndexedNotNull { shotIndex, shotDto ->
                mapShot(shotDto, sceneId, shotIndex + 1, subjectIdMap, subjectNameMap)
            }
            if (shots.isEmpty()) return@mapIndexedNotNull null
            Scene(
                id = sceneId,
                projectId = projectId,
                order = sceneIndex + 1,
                title = sceneDto.title?.trim().orEmpty().ifBlank { "场景 ${sceneIndex + 1}" },
                narrativeRole = sceneDto.narrativeRole?.trim()?.takeIf { it.isNotEmpty() },
                description = sceneDto.description?.trim().orEmpty()
                    .ifBlank { intent.text.trim() },
                locationHint = sceneDto.locationHint?.trim()?.takeIf { it.isNotEmpty() },
                shots = shots
            )
        }
        if (scenes.isEmpty()) {
            throw PlanFailure("INVALID_RESPONSE", "模型计划中没有有效镜头")
        }
        return Project(
            id = projectId,
            title = title,
            brief = intent.text.trim(),
            goal = goal,
            style = dto.style?.trim()?.takeIf { it.isNotEmpty() },
            targetDurationSec = duration,
            subjects = subjects,
            scenes = scenes,
            planVersion = 1,
            status = ProjectStatus.DRAFT,
            createdAt = timestamp,
            updatedAt = timestamp
        )
    }

    private fun mapShot(
        dto: ShotDto,
        sceneId: String,
        order: Int,
        subjectIdMap: Map<String, String>,
        subjectNameMap: Map<String, String>
    ): Shot? {
        val title = dto.title?.trim().orEmpty()
        if (title.isEmpty() && dto.requirements.isEmpty() && dto.purpose.isNullOrBlank()) return null
        val targetIds = dto.targetSubjectIds.mapNotNull { ref ->
            val trimmed = ref.trim()
            subjectIdMap[trimmed] ?: subjectNameMap[trimmed]
        }.distinct()
        val framingDto = dto.framing
        val framing = if (framingDto == null) {
            FramingSpec()
        } else {
            FramingSpec(
                subjectFrameRatioMin = framingDto.subjectFrameRatioMin,
                subjectFrameRatioMax = framingDto.subjectFrameRatioMax,
                headroomRatioMin = framingDto.headroomRatioMin,
                ruleOfThirds = framingDto.ruleOfThirds,
                notes = framingDto.notes?.trim()?.takeIf { it.isNotEmpty() }
            )
        }
        val duration = dto.durationRange?.let { range ->
            val minMs = (range.minMs ?: 0L).coerceAtLeast(0L)
            val maxMs = (range.maxMs ?: 0L).coerceAtLeast(0L)
            if (maxMs > minMs && maxMs > 0L) DurationRange(minMs, maxMs) else null
        }
        return Shot(
            id = newId("shot"),
            sceneId = sceneId,
            order = order,
            title = title.ifBlank { "镜头 $order" },
            purpose = dto.purpose?.trim()?.takeIf { it.isNotEmpty() },
            mediaType = ShotMediaType.VIDEO,
            required = dto.required ?: true,
            priority = (dto.priority ?: 0.5f).coerceIn(0f, 1f),
            targetSubjectIds = targetIds,
            shotType = parseEnum(dto.shotType, ShotType.OTHER),
            angle = parseEnum(dto.angle, ShotAngle.EYE_LEVEL),
            framing = framing,
            durationRange = duration,
            actionDescription = dto.actionDescription?.trim()?.takeIf { it.isNotEmpty() },
            requirements = dto.requirements.map { it.trim() }.filter { it.isNotEmpty() },
            acceptanceNotes = dto.acceptanceNotes.map { it.trim() }.filter { it.isNotEmpty() }
        )
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun buildRequestBody(intent: CreativeIntent, settings: LiveSettings): String {
        val referenceImages = intent.references.mapNotNull { uri ->
            runCatching { referenceImageLoader(uri) }.getOrNull()?.takeIf { it.isNotEmpty() }
        }
        val userContent: JsonElement = if (referenceImages.isEmpty()) {
            JsonPrimitive(buildUserPrompt(intent, 0))
        } else {
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", buildUserPrompt(intent, referenceImages.size))
                    }
                )
                referenceImages.forEach { bytes ->
                    add(
                        buildJsonObject {
                            put("type", "image_url")
                            put(
                                "image_url",
                                buildJsonObject {
                                    put(
                                        "url",
                                        "data:image/jpeg;base64,${Base64.Default.encode(bytes)}"
                                    )
                                }
                            )
                        }
                    )
                }
            }
        }
        return buildJsonObject {
            put("model", settings.effectivePlanningModel)
            put("stream", false)
            put("temperature", 0.5)
            put("max_tokens", 8192)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "system")
                            put("content", SYSTEM_PROMPT)
                        }
                    )
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", userContent)
                        }
                    )
                }
            )
        }.toString()
    }

    private fun buildUserPrompt(intent: CreativeIntent, attachedReferenceCount: Int): String = buildString {
        appendLine("用户拍摄需求（task/brief）：${intent.text.trim()}")
        appendLine("目标时长（秒）：${intent.targetDurationSec ?: 30}")
        intent.projectType?.takeIf { it.isNotBlank() }?.let { appendLine("项目类型：$it") }
        if (intent.projectType == "SINGLE_SHOT") {
            appendLine("用户要求单镜头直拍：只规划 1 个 Shot（required=true），不要生成其他镜头。")
        }
        if (attachedReferenceCount > 0) {
            appendLine("已附上 $attachedReferenceCount 张参考图，请结合图片内容理解主体、构图、风格与镜头需求。")
        } else if (intent.references.isNotEmpty()) {
            appendLine("参考素材 URI（图片内容未能加载）：${intent.references.joinToString("；")}")
        }
        append("请根据上述需求生成拍摄计划 JSON。")
    }

    private fun extractContent(body: String): String {
        val root = Json.parseToJsonElement(body).jsonObject
        val choices = root["choices"]?.jsonArray ?: error("missing choices")
        val first = choices.firstOrNull()?.jsonObject ?: error("empty choices")
        val message = first["message"]?.jsonObject ?: error("missing message")
        val contentElement = message["content"] ?: error("missing message.content")
        val content = when (contentElement) {
            is JsonPrimitive -> contentElement.contentOrNull
            is JsonArray -> contentElement.joinToString("\n") { part ->
                part.jsonObject["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
            }
            else -> null
        }
        if (content.isNullOrBlank()) {
            val finishReason = first["finish_reason"]?.jsonPrimitive?.contentOrNull ?: "unknown"
            error("empty message.content (finish_reason=$finishReason)")
        }
        return content
    }

    private fun extractJsonObject(raw: String): String? {
        var text = raw.trim()
        if (text.startsWith("```")) {
            val firstNewline = text.indexOf('\n')
            text = if (firstNewline >= 0) text.substring(firstNewline + 1) else ""
            val closing = text.lastIndexOf("```")
            if (closing >= 0) text = text.substring(0, closing)
            text = text.trim()
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return text.substring(start, end + 1)
    }

    private fun httpFailure(code: Int, body: String, apiKey: String): PlanFailure {
        val redacted = body.replace(apiKey, "***").take(200).trim()
        return when (code) {
            401, 403 -> PlanFailure("AUTH", "鉴权失败（HTTP $code），请检查 API Key")
            429 -> PlanFailure("RATE_LIMIT", "请求过于频繁（HTTP 429）")
            in 500..599 -> PlanFailure("SERVER", "服务端错误（HTTP $code）")
            in 400..499 -> PlanFailure(
                "SERVER",
                "请求被拒绝（HTTP $code）${if (redacted.isNotBlank()) ": $redacted" else ""}"
            )
            else -> PlanFailure("UNKNOWN", "HTTP $code")
        }
    }

    private suspend fun executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.failure(e))
                    }
                }

                override fun onResponse(call: okhttp3.Call, response: Response) {
                    if (continuation.isActive) {
                        continuation.resumeWith(Result.success(response))
                    } else {
                        response.close()
                    }
                }
            })
        }

    private inline fun <reified T : Enum<T>> parseEnum(value: String?, default: T): T =
        value?.trim()?.takeIf { it.isNotEmpty() }?.let { v ->
            enumValues<T>().firstOrNull { it.name.equals(v, ignoreCase = true) }
        } ?: default

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"

    private class PlanFailure(val code: String, override val message: String) : Exception(message)

    @Serializable
    private data class PlanDto(
        val title: String? = null,
        val goal: String? = null,
        val style: String? = null,
        val targetDurationSec: Int? = null,
        val subjects: List<SubjectDto> = emptyList(),
        val scenes: List<SceneDto> = emptyList()
    )

    @Serializable
    private data class SubjectDto(
        val id: String? = null,
        val name: String? = null,
        val kind: String? = null,
        val description: String? = null
    )

    @Serializable
    private data class SceneDto(
        val title: String? = null,
        val narrativeRole: String? = null,
        val description: String? = null,
        val locationHint: String? = null,
        val shots: List<ShotDto> = emptyList()
    )

    @Serializable
    private data class ShotDto(
        val title: String? = null,
        val purpose: String? = null,
        val required: Boolean? = null,
        val priority: Float? = null,
        val targetSubjectIds: List<String> = emptyList(),
        val shotType: String? = null,
        val angle: String? = null,
        val framing: FramingDto? = null,
        val durationRange: DurationDto? = null,
        val actionDescription: String? = null,
        val requirements: List<String> = emptyList(),
        val acceptanceNotes: List<String> = emptyList()
    )

    @Serializable
    private data class FramingDto(
        val subjectFrameRatioMin: Float? = null,
        val subjectFrameRatioMax: Float? = null,
        val headroomRatioMin: Float? = null,
        val ruleOfThirds: Boolean? = null,
        val notes: String? = null
    )

    @Serializable
    private data class DurationDto(
        val minMs: Long? = null,
        val maxMs: Long? = null
    )

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            explicitNulls = false
            coerceInputValues = true
        }

        private val SYSTEM_PROMPT = """
            |你是 SceneCue 的 AI 摄影导演与拍摄规划师。像专业摄影指导一样，根据用户的自然语言拍摄需求，规划一份简洁、具体、可直接照着拍的镜头清单。
            |必须严格理解用户需求：场景、主体、镜头内容、构图/时长/拍摄要求都要贴合用户的任务文本。不要默认舞台/演出/主唱，除非需求确实如此；不要虚构用户没有提到的主体。
            |镜头设计原则：
            |- 除非用户明确指定数量，规划 3–5 个镜头（2–4 个必需 + 1 个可选即可），根据任务复杂度自由决定，不要机械套用 3+1。
            |- 镜头顺序要合理：建立环境 → 主体/动作 → 细节或氛围收尾；景别、机位、角度尽量有变化，避免连续重复同一种镜头。
            |- 每个镜头要有明确的拍摄目的，并写出针对当前任务的具体要求/动作（如“用 2x 压缩背景”“窗框作为前景”“跟随人物移动”），不要只写“画面稳定”“构图平衡”这类空泛模板话。
            |- requirements 每个镜头最多 3 条，每条尽量不超过 20 个汉字；acceptanceNotes 最多 2 条；描述简洁，能直接执行。若任务适合使用变焦/焦段，可在 requirements 中给出建议（如“建议 2x 长焦”）。
            |- 如果用户提到窗框、玻璃、栏杆等作为构图前景或隔窗拍摄，应理解为场景的一部分，不要自动要求避开。
            |文案要求：标题不超过 12 个字；goal 不超过 40 个字；场景描述不超过 80 个字；每个镜头标题不超过 10 个字。所有面向用户的文案使用简体中文。
            |只输出一个合法 JSON 对象，不要 markdown、不要解释文字。
            |JSON 结构如下：
            |{
            |  "title": "项目标题",
            |  "goal": "拍摄目标",
            |  "style": "风格（可空）",
            |  "targetDurationSec": 30,
            |  "subjects": [
            |    {"id": "subject-1", "name": "主体名称", "kind": "PERSON|OBJECT|GROUP|PLACE|OTHER", "description": "主体描述"}
            |  ],
            |  "scenes": [
            |    {
            |      "title": "场景标题",
            |      "narrativeRole": "场景作用",
            |      "description": "场景与任务描述",
            |      "locationHint": "地点提示（可空）",
            |      "shots": [
            |        {
            |          "title": "镜头标题",
            |          "purpose": "镜头目的",
            |          "required": true,
            |          "priority": 0.8,
            |          "targetSubjectIds": ["subject-1"],
            |          "shotType": "WIDE|MEDIUM|CLOSE_UP|EXTREME_CLOSE_UP|DETAIL|TWO_SHOT|OVER_THE_SHOULDER|POV|OTHER",
            |          "angle": "EYE_LEVEL|HIGH_ANGLE|LOW_ANGLE|OVERHEAD|OTHER",
            |          "framing": {"subjectFrameRatioMin": 0.2, "subjectFrameRatioMax": 0.5, "headroomRatioMin": 0.1, "ruleOfThirds": true, "notes": "构图说明"},
            |          "durationRange": {"minMs": 3000, "maxMs": 6000},
            |          "actionDescription": "动作或拍摄说明（可空）",
            |          "requirements": ["拍摄要求"],
            |          "acceptanceNotes": ["验收要点"]
            |        }
            |      ]
            |    }
            |  ]
            |}
            |输出前自检：
            |- 镜头标题、目的、要求是否体现了用户的真实拍摄需求（例如隔窗拍操场、人物特写、静物、风景等）？
            |- 是否避免重复、空泛和与任务无关的模板文字？
            |- 若用户未指定主体，subjects 可为空数组，targetSubjectIds 使用空数组。
            |- 只输出合法 JSON。
        """.trimMargin()
    }
}
