package com.scenecue.data.dialogue

import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.OpenAiCompatibleLiveProvider
import com.scenecue.domain.dialogue.DialogueErrorCode
import com.scenecue.domain.dialogue.DialogueOutcome
import com.scenecue.domain.dialogue.DialogueProvider
import com.scenecue.domain.dialogue.DialogueRequest
import com.scenecue.domain.dialogue.DialogueRole
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.coroutines.cancellation.CancellationException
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
 * OpenAI-compatible text chat provider for dialogue turns. Keeps visual analysis and
 * conversational language in separate providers while sharing the same API settings.
 */
class OpenAiCompatibleDialogueProvider(
    private val apiKey: String,
    private val baseUrl: String = LiveSettings.DEFAULT_BASE_URL,
    private val model: String = LiveSettings.DEFAULT_MODEL,
    private val client: OkHttpClient = OpenAiCompatibleLiveProvider.defaultClient()
) : DialogueProvider {

    override val id: String = "openai-compatible-dialogue:$model"

    override suspend fun reply(request: DialogueRequest): DialogueOutcome {
        if (apiKey.isBlank()) {
            return failure(DialogueErrorCode.NOT_CONFIGURED, "API Key 未配置")
        }
        val httpRequest = try {
            Request.Builder()
                .url("${baseUrl.trim().trimEnd('/')}/chat/completions")
                .header("Authorization", "Bearer $apiKey")
                .post(buildRequestBody(request).toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            return failure(DialogueErrorCode.NOT_CONFIGURED, "Base URL 无效: ${e.message}")
        }

        val response = try {
            executeCancellable(httpRequest)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            return failure(DialogueErrorCode.TIMEOUT, "对话请求超时")
        } catch (e: IOException) {
            return failure(DialogueErrorCode.NETWORK, e.message ?: "网络错误")
        } catch (e: Exception) {
            return failure(DialogueErrorCode.UNKNOWN, e.message ?: e::class.java.simpleName)
        }

        return response.use { resp ->
            val bodyText = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return@use httpFailure(resp.code, bodyText)
            }
            try {
                DialogueOutcome.Success(shortenReply(extractContent(bodyText)))
            } catch (e: Exception) {
                failure(
                    DialogueErrorCode.INVALID_RESPONSE,
                    "响应格式不符合 OpenAI chat/completions: ${e.message}"
                )
            }
        }
    }

    private fun buildRequestBody(request: DialogueRequest): String = buildJsonObject {
        put("model", model)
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
                request.history.takeLast(MAX_HISTORY_MESSAGES).forEach { turn ->
                    add(
                        buildJsonObject {
                            put(
                                "role",
                                if (turn.role == DialogueRole.USER) "user" else "assistant"
                            )
                            put("content", turn.text)
                        }
                    )
                }
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", buildUserMessage(request))
                    }
                )
            }
        )
    }.toString()

    private fun buildUserMessage(request: DialogueRequest): String = buildString {
        appendLine("Current shooting context:")
        request.project?.let { project ->
            appendLine("- projectTitle: ${project.title}")
            appendLine("- task/brief: ${project.brief}")
            appendLine("- goal: ${project.goal}")
            project.style?.takeIf { it.isNotBlank() }?.let { appendLine("- style: $it") }
            project.targetDurationSec?.let { appendLine("- targetDurationSec: $it") }
        }
        request.sceneTitle?.takeIf { it.isNotBlank() }?.let { appendLine("- scene: $it") }
        request.shot?.let { shot ->
            appendLine("- currentShot: ${shot.title} (${shot.shotType.name}, ${shot.angle.name})")
            appendLine("- requirements: ${shot.requirements.joinToString("; ").ifBlank { "(none)" }}")
            shot.durationRange?.let { appendLine("- durationRangeMs: ${it.minMs}..${it.maxMs}") }
            val framing = shot.framing
            appendLine(
                "- framing: subjectRatio=${framing.subjectFrameRatioMin ?: "n/a"}..${framing.subjectFrameRatioMax ?: "n/a"}, " +
                    "headroomMin=${framing.headroomRatioMin ?: "n/a"}, ruleOfThirds=${framing.ruleOfThirds ?: "n/a"}, " +
                    "notes=${framing.notes ?: "n/a"}"
            )
        }
        request.latestAnalysis?.let { analysis ->
            appendLine("- latestAnalysisStatus: ${analysis.analysisStatus}")
            appendLine("- sceneDescription: ${analysis.sceneDescription}")
            appendLine("- currentFrameSummary: ${analysis.currentFrameAnalysis.summary}")
            appendLine("- directorAdvice: ${analysis.directorDecision.instruction}")
            if (analysis.shotGoalMatch.missing.isNotEmpty()) {
                appendLine("- missing: ${analysis.shotGoalMatch.missing.joinToString("; ")}")
            }
        }
        request.currentDirectorStep?.takeIf { it.isNotBlank() }?.let {
            appendLine("- currentDirectorStep: $it")
        }
        request.deviceOrientation?.takeIf { it.isNotBlank() }?.let {
            appendLine("- deviceOrientation: $it")
        }
        request.localMetricsSummary?.takeIf { it.isNotBlank() }
            ?.let { appendLine("- on-device localMetrics (rough estimate): $it") }
        appendLine()
        appendLine("Photographer says: ${request.userText}")
        append(
            "Reply in Simplified Chinese with ONE short sentence (<=25 characters) giving at most " +
                "one concrete action. No greetings, no context restatement, no explanation unless asked. " +
                "Treat short follow-ups as adjustments to the current shot. Never claim you moved the " +
                "camera or took a photo; do not output metric distances. Prefer framing, zoom/focal-length " +
                "and small pan/tilt/left-right/up-down adjustments. Never suggest a tripod, going downstairs, " +
                "changing floors, leaving a high vantage point, or walking a long distance unless the user explicitly asks. " +
                "Respect deviceOrientation as the current capture orientation; never ask to rotate to portrait/" +
                "竖着拿/竖握/转正手机 when deviceOrientation is landscape, and do not force portrait for horizontal " +
                "subjects such as bicycles."
        )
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

    private fun shortenReply(reply: String): String {
        val firstLine = reply.trim().lineSequence().firstOrNull()?.trim().orEmpty()
        val firstSentence = firstLine.split('。').firstOrNull()?.trim().orEmpty()
        val chosen = firstSentence.ifEmpty { firstLine }
        return if (chosen.length > 60) chosen.take(60) + "…" else chosen
    }

    private fun httpFailure(code: Int, body: String): DialogueOutcome.Failure {
        val redacted = body.replace(apiKey, "***").take(200).trim()
        return when (code) {
            401, 403 -> failure(DialogueErrorCode.AUTH, "鉴权失败（HTTP $code），请检查 API Key")
            429 -> failure(DialogueErrorCode.RATE_LIMIT, "请求过于频繁（HTTP 429）")
            in 500..599 -> failure(DialogueErrorCode.SERVER, "服务端错误（HTTP $code）")
            in 400..499 -> failure(
                DialogueErrorCode.SERVER,
                "请求被拒绝（HTTP $code）${if (redacted.isNotBlank()) ": $redacted" else ""}"
            )
            else -> failure(DialogueErrorCode.UNKNOWN, "HTTP $code")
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

    private fun failure(code: DialogueErrorCode, message: String): DialogueOutcome.Failure =
        DialogueOutcome.Failure(code, message)

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MAX_HISTORY_MESSAGES = 10
        private const val SYSTEM_PROMPT =
            "You are SceneCue's on-set AI director talking to the photographer. " +
                "Help them make better image decisions while they stay in control. " +
                "Be terse: one clear action per reply, never chatty. Remember the current shot and " +
                "recent adjustments; short follow-ups refer to the current shot. " +
                "For high-place/window/large-distant landscapes, prefer staying in place and adjusting " +
                "zoom/focal length or small framing/pan/tilt changes; do not tell the photographer to use " +
                "a tripod, go downstairs, change floors or walk far unless explicitly requested. " +
                "When currentDirectorStep is provided, treat it as the active plan: when asked what to do " +
                "next or about the current frame, answer with that step (minimal paraphrase); never invent a " +
                "different movement or reverse direction while the step is active. Only propose another action " +
                "when the user explicitly rejects the current step or reports it done, and then explain why. " +
                "Never contradict currentDirectorStep silently. " +
                "Always phrase advice as a concrete camera action (e.g. 后退两步并蹲下, 向左横移一步, 抬高手机, " +
                "焦距拉近一点), never just a framing goal like '把主体拍全' without telling how to move. " +
                "Respect deviceOrientation; do not ask to rotate the phone between portrait and landscape unless " +
                "the user explicitly asks. Reply in Simplified Chinese."
    }
}
