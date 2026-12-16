package com.scenecue.data.live

import com.scenecue.domain.live.AnalysisError
import com.scenecue.domain.live.AnalysisErrorCode
import com.scenecue.domain.live.LiveAnalysisProvider
import com.scenecue.domain.live.LiveAnalysisRequest
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.OPENAI_COMPATIBLE_PREFIX
import com.scenecue.domain.live.ProviderOutcome
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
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
 * OpenAI-compatible image-understanding provider (default DeepSeek chat completions).
 * Only builds the request and parses the response into the stable LiveAnalysis protocol.
 * Never logs API keys or frame bytes.
 */
class OpenAiCompatibleLiveProvider(
    private val apiKey: String,
    private val baseUrl: String = LiveSettings.DEFAULT_BASE_URL,
    private val model: String = LiveSettings.DEFAULT_MODEL,
    private val client: OkHttpClient = defaultClient()
) : LiveAnalysisProvider {

    override val id: String = "$OPENAI_COMPATIBLE_PREFIX$model"

    override suspend fun analyze(request: LiveAnalysisRequest): ProviderOutcome {
        if (apiKey.isBlank()) {
            return failure(
                AnalysisErrorCode.NOT_CONFIGURED,
                "API Key 未配置",
                retryable = false
            )
        }
        if (baseUrl.isBlank()) {
            return failure(
                AnalysisErrorCode.NOT_CONFIGURED,
                "Base URL 未配置",
                retryable = false
            )
        }
        val httpRequest = try {
            Request.Builder()
                .url(endpoint(baseUrl))
                .header("Authorization", "Bearer $apiKey")
                .post(buildRequestBody(request).toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            return failure(
                AnalysisErrorCode.NOT_CONFIGURED,
                "Base URL 无效: ${e.message}",
                retryable = false
            )
        }

        val response = try {
            executeCancellable(httpRequest)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            return failure(AnalysisErrorCode.TIMEOUT, "请求超时", retryable = true)
        } catch (e: IOException) {
            return failure(
                AnalysisErrorCode.NETWORK,
                e.message ?: "网络错误",
                retryable = true
            )
        } catch (e: Exception) {
            return failure(
                AnalysisErrorCode.UNKNOWN,
                e.message ?: e::class.java.simpleName,
                retryable = false
            )
        }

        return response.use { resp ->
            val bodyText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return@use httpFailure(resp.code, bodyText)
            }
            val content = try {
                extractContent(bodyText)
            } catch (e: Exception) {
                return@use failure(
                    AnalysisErrorCode.INVALID_RESPONSE,
                    "响应格式不符合 OpenAI chat/completions: ${e.message}",
                    retryable = false
                )
            }
            try {
                val analysis = LiveAnalysisParser.parse(content)
                ProviderOutcome.Success(analysis)
            } catch (e: LiveAnalysisParseException) {
                failure(
                    AnalysisErrorCode.INVALID_RESPONSE,
                    e.message ?: "模型输出无法解析",
                    retryable = false
                )
            }
        }
    }

    private fun httpFailure(code: Int, body: String): ProviderOutcome.Failure {
        val redacted = body.replace(apiKey, "***").take(200).trim()
        return when (code) {
            401, 403 -> failure(AnalysisErrorCode.AUTH, "鉴权失败（HTTP $code），请检查 API Key", false)
            429 -> failure(AnalysisErrorCode.RATE_LIMIT, "请求过于频繁（HTTP 429）", true)
            in 500..599 -> failure(AnalysisErrorCode.SERVER, "服务端错误（HTTP $code）", true)
            in 400..499 -> failure(
                AnalysisErrorCode.SERVER,
                "请求被拒绝（HTTP $code）${if (redacted.isNotBlank()) ": $redacted" else ""}",
                false
            )
            else -> failure(AnalysisErrorCode.UNKNOWN, "HTTP $code", false)
        }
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

    private fun buildRequestBody(request: LiveAnalysisRequest): String {
        val dataUrl = "data:image/jpeg;base64,${encodeBase64(request.imageJpeg)}"
        return buildJsonObject {
            put("model", model)
            put("stream", false)
            put("temperature", 0.2)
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
                            put(
                                "content",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", buildUserPrompt(request.context))
                                        }
                                    )
                                    add(
                                        buildJsonObject {
                                            put("type", "image_url")
                                            put(
                                                "image_url",
                                                buildJsonObject { put("url", dataUrl) }
                                            )
                                        }
                                    )
                                }
                            )
                        }
                    )
                }
            )
        }.toString()
    }

    private fun buildUserPrompt(context: LiveShotContext): String = buildString {
        appendLine("Project context:")
        appendLine("- projectId: ${context.projectId} (planVersion ${context.planVersion})")
        if (context.projectTitle.isNotBlank()) appendLine("- title: ${context.projectTitle}")
        if (context.projectBrief.isNotBlank()) appendLine("- task/brief: ${context.projectBrief}")
        if (context.projectGoal.isNotBlank()) appendLine("- goal: ${context.projectGoal}")
        context.projectStyle?.takeIf { it.isNotBlank() }?.let { appendLine("- style: $it") }
        context.targetDurationSec?.let { appendLine("- targetDurationSec: $it") }
        appendLine()
        appendLine("Scene context:")
        appendLine("- sceneId: ${context.sceneId}")
        if (context.sceneTitle.isNotBlank()) appendLine("- title: ${context.sceneTitle}")
        context.sceneDescription?.takeIf { it.isNotBlank() }
            ?.let { appendLine("- description: $it") }
        appendLine()
        appendLine("Current shot context:")
        appendLine("- shotId: ${context.shotId}")
        appendLine("- shotTitle: ${context.shotTitle}")
        appendLine("- shotType: ${context.shotType}")
        appendLine("- angle: ${context.angle}")
        context.shotPurpose?.takeIf { it.isNotBlank() }?.let { appendLine("- purpose: $it") }
        context.actionDescription?.takeIf { it.isNotBlank() }
            ?.let { appendLine("- action: $it") }
        appendLine("- targetSubjectIds: ${context.targetSubjectIds.joinToString(", ")}")
        if (context.targetSubjectNames.isNotEmpty()) {
            appendLine("- targetSubjectNames: ${context.targetSubjectNames.joinToString(", ")}")
        }
        appendLine(
            "- requirements: ${
                context.requirements.joinToString("; ").ifBlank { "(none)" }
            }"
        )
        val framing = buildString {
            append("subjectFrameRatioMin=${context.framing.subjectFrameRatioMin ?: "n/a"}, ")
            append("subjectFrameRatioMax=${context.framing.subjectFrameRatioMax ?: "n/a"}, ")
            append("headroomRatioMin=${context.framing.headroomRatioMin ?: "n/a"}, ")
            append("ruleOfThirds=${context.framing.ruleOfThirds ?: "n/a"}, ")
            append("notes=${context.framing.notes ?: "n/a"}")
        }
        appendLine("- framing: $framing")
        context.durationRange?.let {
            appendLine("- durationRangeMs: ${it.minMs}..${it.maxMs}")
        } ?: appendLine("- durationRangeMs: n/a")
        if (context.acceptanceNotes.isNotEmpty()) {
            appendLine("- acceptanceNotes: ${context.acceptanceNotes.joinToString("; ")}")
        }
        appendLine()
        appendLine("Frame: frameId=${context.frameId}, frameTimestampMs=${context.frameTimestampMs}")
        context.localMetricsSummary?.takeIf { it.isNotBlank() }?.let {
            appendLine("- on-device localMetrics (rough estimate, not a substitute for your visual judgment): $it")
        }
        append(
            "Analyze the attached frame against the project goal and all shot " +
                "requirements/framing/duration constraints, then return the JSON only."
        )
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

    private fun failure(
        code: AnalysisErrorCode,
        message: String,
        retryable: Boolean
    ): ProviderOutcome.Failure = ProviderOutcome.Failure(AnalysisError(code, message, retryable))

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

        fun endpoint(baseUrl: String): String =
            "${baseUrl.trim().trimEnd('/')}/chat/completions"

        @OptIn(ExperimentalEncodingApi::class)
        private fun encodeBase64(bytes: ByteArray): String = Base64.Default.encode(bytes)

        private val SYSTEM_PROMPT = """
            |You are SceneCue's on-set director assistant. Analyze the attached video frame for the current shot.
            |Return ONLY a single JSON object (no markdown fences, no prose) with this exact schema:
            |{
            |  "schemaVersion": "1.0",
            |  "analysisStatus": "OK" | "PARTIAL" | "LOW_CONFIDENCE" | "UNABLE",
            |  "sceneDescription": "string",
            |  "subjects": [{"planSubjectId": "string or null", "label": "string", "description": "string", "approximateBox": {"left": 0..1, "top": 0..1, "right": 0..1, "bottom": 0..1}, "confidence": 0..1}],
            |  "spatialRelations": [{"subjectRefs": ["..."], "relation": "string", "description": "string", "confidence": 0..1}],
            |  "currentFrameAnalysis": {"summary": "string", "compositionIssues": ["..."], "lightingIssues": ["..."], "clarityIssues": ["..."], "notes": "string or null"},
            |  "shotGoalMatch": {"status": "MATCH" | "PARTIAL" | "MISMATCH" | "UNKNOWN", "score": 0..1, "matched": ["..."], "missing": ["..."]},
            |  "directorDecision": {"action": "KEEP_FRAMING" | "ADJUST_FRAMING" | "MOVE_CAMERA" | "WAIT" | "SHOOT_NOW" | "RETRY" | "ASK_USER" | "NONE", "instruction": "string", "reason": "string", "priority": 0..1},
            |  "nextShotSuggestion": {"suggestedShotId": "string or null", "title": "string", "reason": "string"} or null,
            |  "confidence": 0..1,
            |  "anomalies": [{"code": "string", "message": "string", "severity": "INFO" | "WARNING" | "ERROR"}]
            |}
            |Rules:
            |- Write user-facing strings in Simplified Chinese and keep them concise.
            |- Spatial relations are qualitative only. NEVER output metric distances, coordinates, or 3D camera positions.
            |- approximateBox is only an approximate normalized 2D box in frame space.
            |- planSubjectId may only use IDs listed in targetSubjectIds; otherwise use null.
            |- Do not change shot or plan; only provide analysis and suggestions.
            |- If the photographer's task intentionally shoots through a window, glass, door frame or railing, treat that structure as part of the scene rather than automatically calling it an obstruction, unless it clearly blocks the target subject.
            |- Avoid repeating identical advice every frame; if the current framing reasonably matches the task, use KEEP_FRAMING.
            |- Output valid JSON only.
        """.trimMargin()
    }
}
