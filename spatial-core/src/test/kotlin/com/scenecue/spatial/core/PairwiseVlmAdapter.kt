package com.scenecue.spatial.core

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

object PairwisePromptBuilder {

    const val SYSTEM_PROMPT: String =
        "你是摄影导演的成对视觉比较器。只依据提供的两张候选预演图、支持掩膜、可选的现场参考帧和结构化几何指标，比较哪一个更符合导演意图。\n" +
            "硬约束已由几何模块筛选，你不能推翻硬约束、不能选择未通过硬约束的候选，也不能修改相机位置、姿态、路径或距离。\n" +
            "忽略候选图片在提示中的排列顺序，不要偏好第一张或第二张。\n" +
            "仅返回一个 JSON 对象，不要输出 Markdown：{\"winnerCandidateId\":\"候选ID或TIE或ABSTAIN\",\"reason\":\"简短中文理由\"}。\n" +
            "winnerCandidateId 必须严格等于给出的一对候选编号之一，或 TIE（两者相当）、ABSTAIN（证据不足或无法比较）。禁止输出任何坐标、移动距离、路径、新机位或额外文本。"

    fun buildUserText(request: PairwisePromptRequest): String {
        val first = request.first
        val second = request.second
        return buildString {
            appendLine("拍摄目标：${request.intent.goal}")
            if (request.intent.required.isNotEmpty()) {
                appendLine("必须满足：${request.intent.required.joinToString("、")}")
            }
            if (request.intent.preferences.isNotEmpty()) {
                appendLine("偏好：${request.intent.preferences.joinToString("、")}")
            }
            if (request.intent.fixed.isNotEmpty()) {
                appendLine("固定不变：${request.intent.fixed.joinToString("、")}")
            }
            if (request.intent.vary.isNotEmpty()) {
                appendLine("允许变化：${request.intent.vary.joinToString("、")}")
            }
            appendLine("候选比较：本次只比较 ${request.incumbent.candidateId}（当前最佳）与 ${request.challenger.candidateId}（挑战者）。")
            appendLine("图片顺序（仅用于阅读，不代表优劣）：第一组=${first.candidateId}，第二组=${second.candidateId}。")
            appendLine("图片可能依次包含：预演图、支持掩膜、目标单独渲染图。支持掩膜中绿色=有实际观测，黄色=低置信度，蓝色=代理预测，深色=未知。")
            appendLine("几何指标（由确定性模块计算，不能被你改写）：")
            appendLine(formatGeometry(first))
            appendLine(formatGeometry(second))
            appendLine("请比较主体关系、前景/背景层次、构图与意图契合度；若关键区域大多未知，不要假装看得到细节。")
            appendLine("再次强调：只返回 JSON，winnerCandidateId 只能是 ${request.incumbent.candidateId}、${request.challenger.candidateId}、TIE 或 ABSTAIN。")
        }
    }

    private fun formatGeometry(view: PairwiseCandidateView): String {
        val g = view.geometry
        return buildString {
            append("- ${view.candidateId}（${view.label}）：")
            append("保守可见率=${pct(g.conservativeVisibility)}，")
            append("可能可见率=${pct(g.possibleVisibility)}，")
            append("目标未知比例=${pct(g.unknownRatio)}，")
            append("主体高度占比=${optPct(g.heightRatio)}，")
            append("头顶空间=${optPct(g.headroomRatio)}，")
            append("中心偏移=${g.centerOffset?.let { fmt(it) } ?: "未知"}，")
            append("移动成本=${fmt(g.movementCost)}")
            g.pathLengthMeters?.let { append("，路径长度=${fmt(it)}m") }
        }
    }

    private fun pct(value: Float): String = "${(value * 100f).toInt()}%"
    private fun optPct(value: Float?): String = value?.let { "${(it * 100f).toInt()}%" } ?: "未知"
    private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)

    fun buildChatRequestBody(
        request: PairwisePromptRequest,
        model: String,
        imageMime: String = "image/png",
        jsonMode: Boolean = true
    ): String {
        val content = buildJsonArray {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", buildUserText(request))
                }
            )
            request.referenceFrameBase64?.takeIf { it.isNotBlank() }?.let { reference ->
                add(textPart("现场真实参考帧（仅供核对外观依据，不参与成对编号）："))
                add(imagePart(reference, imageMime))
            }
            addViewContent(content = this, view = request.first, groupLabel = "第一组", mime = imageMime)
            addViewContent(content = this, view = request.second, groupLabel = "第二组", mime = imageMime)
        }
        return buildJsonObject {
            put("model", model)
            put("stream", false)
            put("temperature", 0.0)
            put("max_tokens", 500)
            if (jsonMode) {
                put(
                    "response_format",
                    buildJsonObject { put("type", "json_object") }
                )
            }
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
                            put("content", content)
                        }
                    )
                }
            )
        }.toString()
    }

    private fun kotlinx.serialization.json.JsonArrayBuilder.addViewContent(
        content: kotlinx.serialization.json.JsonArrayBuilder,
        view: PairwiseCandidateView,
        groupLabel: String,
        mime: String
    ) {
        content.add(textPart("${groupLabel}候选 ${view.candidateId}（${view.label}）预演图："))
        content.add(imagePart(view.renderImageBase64, mime))
        view.supportMaskImageBase64?.takeIf { it.isNotBlank() }?.let { mask ->
            content.add(textPart("${groupLabel}候选 ${view.candidateId} 支持掩膜："))
            content.add(imagePart(mask, mime))
        }
        view.targetImageBase64?.takeIf { it.isNotBlank() }?.let { target ->
            content.add(textPart("${groupLabel}候选 ${view.candidateId} 目标单独渲染图："))
            content.add(imagePart(target, mime))
        }
    }

    private fun textPart(text: String): JsonObject = buildJsonObject {
        put("type", "text")
        put("text", text)
    }

    private fun imagePart(base64: String, mime: String): JsonObject = buildJsonObject {
        put("type", "image_url")
        put(
            "image_url",
            buildJsonObject {
                put("url", "data:$mime;base64,$base64")
            }
        )
    }
}

data class PairwiseHttpResponse(
    val statusCode: Int,
    val body: String
)

fun interface PairwiseHttpTransport {
    fun post(url: String, apiKey: String, body: String): PairwiseHttpResponse
}

class JdkPairwiseHttpTransport(
    private val connectTimeout: Duration = Duration.ofSeconds(10),
    private val requestTimeout: Duration = Duration.ofSeconds(30)
) : PairwiseHttpTransport {
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(connectTimeout)
        .build()

    override fun post(url: String, apiKey: String, body: String): PairwiseHttpResponse {
        val request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(requestTimeout)
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        return PairwiseHttpResponse(response.statusCode(), response.body())
    }
}

class OpenAiCompatiblePairwiseVlmClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    private val transport: PairwiseHttpTransport = JdkPairwiseHttpTransport(),
    private val imageMime: String = "image/png",
    private val jsonMode: Boolean = true
) : PairwiseVlmClient {

    override fun compare(request: PairwisePromptRequest): PairwiseCallResult {
        if (apiKey.isBlank()) {
            return PairwiseCallResult.Failure("NOT_CONFIGURED", "API Key 未配置")
        }
        val url = "${baseUrl.trim().trimEnd('/')}/chat/completions"
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            return PairwiseCallResult.Failure("NOT_CONFIGURED", "Base URL 无效")
        }
        val body = PairwisePromptBuilder.buildChatRequestBody(
            request = request,
            model = model,
            imageMime = imageMime,
            jsonMode = jsonMode
        )
        val started = System.currentTimeMillis()
        val response = try {
            transport.post(url, apiKey, body)
        } catch (e: HttpTimeoutException) {
            return PairwiseCallResult.Failure("TIMEOUT", "VLM 成对比较请求超时")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return PairwiseCallResult.Failure("INTERRUPTED", "VLM 请求被中断")
        } catch (e: IOException) {
            return PairwiseCallResult.Failure("NETWORK", e.message ?: "网络错误")
        } catch (e: IllegalArgumentException) {
            return PairwiseCallResult.Failure("NOT_CONFIGURED", e.message ?: "URL 无效")
        } catch (e: Exception) {
            return PairwiseCallResult.Failure("UNKNOWN", e.message ?: e::class.java.simpleName)
        }
        val latencyMs = System.currentTimeMillis() - started
        if (response.statusCode !in 200..299) {
            return PairwiseCallResult.Failure(
                "HTTP_${response.statusCode}",
                "VLM 服务错误（HTTP ${response.statusCode}）"
            )
        }
        val content = PairwiseResponseParser.extractChatContent(response.body)
            ?: return PairwiseCallResult.Failure("INVALID_RESPONSE", "响应格式不符合 chat/completions")
        val allowedIds = setOf(request.incumbent.candidateId, request.challenger.candidateId)
        return when (val parsed = PairwiseResponseParser.parseContent(content, allowedIds)) {
            is PairwiseParseResult.Success -> PairwiseCallResult.Success(
                decision = parsed.decision,
                rawContent = content.take(1000),
                latencyMs = latencyMs
            )
            is PairwiseParseResult.Failure -> PairwiseCallResult.Failure(parsed.code, parsed.message)
        }
    }
}
