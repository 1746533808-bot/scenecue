package com.scenecue.data.spatial

import com.scenecue.data.live.LiveSettingsStore
import com.scenecue.data.live.OpenAiCompatibleLiveProvider
import com.scenecue.spatial.contract.RenderedCandidate
import com.scenecue.spatial.contract.VirtualPreviewPacket
import com.scenecue.spatial.core.PairwiseParseResult
import com.scenecue.spatial.core.PairwiseResponseParser
import com.scenecue.spatial.core.PairwiseWinner
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

data class PreviewRerankOutcome(
    val success: Boolean,
    val orderedCandidateIds: List<String>,
    val selectedCandidateId: String?,
    val selectedByVlm: Boolean,
    val reason: String
)

interface SpatialPreviewReranker {
    suspend fun rerank(
        packet: VirtualPreviewPacket,
        shotGoal: String,
        requirements: List<String> = emptyList(),
        referenceFrameJpeg: ByteArray? = null
    ): PreviewRerankOutcome
}

/**
 * Pairwise VLM reranker for [VirtualPreviewPacket] candidates.
 *
 * Implements section 3.5 of the virtual-preview architecture:
 *  - compares the current geometry incumbent against the top challenger using their
 *    depth-reprojected preview JPEGs + visibility/unknown/movement metrics;
 *  - parses responses strictly via `:spatial-core`'s [PairwiseResponseParser];
 *  - allows TIE / ABSTAIN (falling back to the geometry incumbent);
 *  - never modifies coordinates or overrides geometric feasibility constraints;
 *  - provides a deterministic offline geometry comparison when running in Mock mode.
 */
class PairwisePreviewReranker(
    private val settingsStore: LiveSettingsStore,
    private val client: OkHttpClient = OpenAiCompatibleLiveProvider.defaultClient()
) : SpatialPreviewReranker {

    override suspend fun rerank(
        packet: VirtualPreviewPacket,
        shotGoal: String,
        requirements: List<String>,
        referenceFrameJpeg: ByteArray?
    ): PreviewRerankOutcome {
        val candidates = packet.candidates
        if (candidates.isEmpty()) {
            return PreviewRerankOutcome(
                success = false,
                orderedCandidateIds = emptyList(),
                selectedCandidateId = null,
                selectedByVlm = false,
                reason = "当前没有可评审的虚拟试拍候选"
            )
        }
        val baseIds = candidates.map { it.summary.candidateId }
        if (candidates.size == 1) {
            return PreviewRerankOutcome(
                success = true,
                orderedCandidateIds = baseIds,
                selectedCandidateId = baseIds.first(),
                selectedByVlm = false,
                reason = "当前仅有 1 个满足约束的候选机位，保持几何最优"
            )
        }

        val incumbent = candidates[0]
        val challenger = candidates[1]
        val settings = settingsStore.load()

        if (settings.isMockEffective) {
            return offlineGeometricDecision(incumbent, challenger, baseIds)
        }

        val hasPreviewImages = incumbent.previewJpeg.isNotEmpty() && challenger.previewJpeg.isNotEmpty()
        if (!hasPreviewImages) {
            return offlineGeometricDecision(incumbent, challenger, baseIds)
        }

        val endpoint = OpenAiCompatibleLiveProvider.endpoint(settings.baseUrl)
        val bodyJson = buildPairwisePayload(
            model = settings.model,
            shotGoal = shotGoal,
            requirements = requirements,
            incumbent = incumbent,
            challenger = challenger,
            referenceFrameJpeg = referenceFrameJpeg
        )
        val request = try {
            Request.Builder()
                .url(endpoint)
                .header("Authorization", "Bearer ${settings.apiKey}")
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()
        } catch (e: IllegalArgumentException) {
            return fallback(baseIds, "Base URL 无效，沿用几何最优：${e.message}")
        }

        val response = try {
            executeCancellable(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            return fallback(baseIds, "VLM 成对评审超时，沿用几何最优")
        } catch (e: IOException) {
            return fallback(baseIds, "网络不可用，沿用几何最优（${e.message ?: "IO"}）")
        } catch (e: Exception) {
            return fallback(baseIds, "评审异常，沿用几何最优（${e.message ?: e::class.java.simpleName}）")
        }

        response.use { resp ->
            val rawBody = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                return fallback(baseIds, "VLM 返回 HTTP ${resp.code}，沿用几何最优")
            }
            val content = PairwiseResponseParser.extractChatContent(rawBody)
                ?: return fallback(baseIds, "VLM 未返回有效内容，沿用几何最优")
            val allowed = setOf(incumbent.summary.candidateId, challenger.summary.candidateId)
            return when (val parsed = PairwiseResponseParser.parseContent(content, allowed)) {
                is PairwiseParseResult.Failure ->
                    fallback(baseIds, "评审解析失败（${parsed.code}），沿用几何最优")
                is PairwiseParseResult.Success -> {
                    val decision = parsed.decision
                    when (val winner = decision.winner) {
                        is PairwiseWinner.Candidate -> {
                            val winnerId = winner.candidateId
                            val reordered = listOf(winnerId) + baseIds.filterNot { it == winnerId }
                            val tag = if (winnerId == challenger.summary.candidateId) "挑战者胜出" else "保留几何最优"
                            val detail = decision.reason.ifBlank { "画面主体关系更符合当前镜头意图" }
                            PreviewRerankOutcome(
                                success = true,
                                orderedCandidateIds = reordered,
                                selectedCandidateId = winnerId,
                                selectedByVlm = true,
                                reason = "VLM 成对评审（$tag）：$detail"
                            )
                        }
                        PairwiseWinner.Tie -> PreviewRerankOutcome(
                            success = true,
                            orderedCandidateIds = baseIds,
                            selectedCandidateId = incumbent.summary.candidateId,
                            selectedByVlm = true,
                            reason = "VLM 判定平局，沿用几何最优：${decision.reason.ifBlank { "两机位效果接近" }}"
                        )
                        PairwiseWinner.Abstain -> PreviewRerankOutcome(
                            success = true,
                            orderedCandidateIds = baseIds,
                            selectedCandidateId = incumbent.summary.candidateId,
                            selectedByVlm = true,
                            reason = "VLM 弃权（未知区或信息不足），沿用几何最优：${decision.reason.ifBlank { "建议保持几何方案" }}"
                        )
                    }
                }
            }
        }
    }

    private fun offlineGeometricDecision(
        incumbent: RenderedCandidate,
        challenger: RenderedCandidate,
        baseIds: List<String>
    ): PreviewRerankOutcome {
        val inc = incumbent.summary
        val cha = challenger.summary
        val incVis = (inc.visibility * 100).toInt()
        val chaVis = (cha.visibility * 100).toInt()
        val incUnk = (inc.unknownRatio * 100).toInt()
        val chaUnk = (cha.unknownRatio * 100).toInt()
        return PreviewRerankOutcome(
            success = true,
            orderedCandidateIds = baseIds,
            selectedCandidateId = inc.candidateId,
            selectedByVlm = false,
            reason = "【离线几何评审】对比候选 #1（可见 ${incVis}% / 未知 ${incUnk}%）与候选 #2（可见 ${chaVis}% / 未知 ${chaUnk}%），保留综合评分更高的 #1"
        )
    }

    private fun fallback(baseIds: List<String>, reason: String): PreviewRerankOutcome =
        PreviewRerankOutcome(
            success = false,
            orderedCandidateIds = baseIds,
            selectedCandidateId = baseIds.firstOrNull(),
            selectedByVlm = false,
            reason = reason
        )

    @OptIn(ExperimentalEncodingApi::class)
    private fun buildPairwisePayload(
        model: String,
        shotGoal: String,
        requirements: List<String>,
        incumbent: RenderedCandidate,
        challenger: RenderedCandidate,
        referenceFrameJpeg: ByteArray?
    ): String {
        val inc = incumbent.summary
        val cha = challenger.summary
        val reqText = if (requirements.isEmpty()) "无" else requirements.joinToString("；")
        val promptText = buildString {
            appendLine("你是 SceneCue 移动端 AI 影像导演的成对机位评审器。")
            appendLine("请比较以下两个通过几何硬约束的虚拟试拍候选（暗格为未知区，不可当作可见画面）：")
            appendLine("镜头目标：$shotGoal")
            appendLine("镜头要求：$reqText")
            appendLine("候选 A（id=${inc.candidateId}）：评分=${fmt(inc.score)}，可见=${pct(inc.visibility)}，未知区=${pct(inc.unknownRatio)}，移动成本=${fmt(inc.movementCost)}")
            appendLine("候选 B（id=${cha.candidateId}）：评分=${fmt(cha.score)}，可见=${pct(cha.visibility)}，未知区=${pct(cha.unknownRatio)}，移动成本=${fmt(cha.movementCost)}")
            appendLine("规则：只允许返回 JSON，不得修改坐标。如果两者接近返回 TIE，如果未知区过多无法判断返回 ABSTAIN。")
            append("""输出格式：{"winnerCandidateId":"<id|TIE|ABSTAIN>","reason":"一句简短中文理由","confidence":0.0}""")
        }

        val contentArray = buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", promptText)
            })
            if (referenceFrameJpeg != null && referenceFrameJpeg.isNotEmpty()) {
                add(imagePart(Base64.encode(referenceFrameJpeg)))
            }
            add(imagePart(Base64.encode(incumbent.previewJpeg)))
            add(imagePart(Base64.encode(challenger.previewJpeg)))
        }

        return buildJsonObject {
            put("model", model)
            put("temperature", 0.1)
            put("max_tokens", 512)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", contentArray)
                })
            })
        }.toString()
    }

    private fun imagePart(base64Jpeg: String) = buildJsonObject {
        put("type", "image_url")
        put("image_url", buildJsonObject {
            put("url", "data:image/jpeg;base64,$base64Jpeg")
        })
    }

    private suspend fun executeCancellable(request: Request): Response =
        suspendCancellableCoroutine { cont ->
            val call = client.newCall(request)
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: okhttp3.Call, response: Response) {
                    if (cont.isActive) {
                        cont.resumeWith(Result.success(response))
                    } else {
                        response.close()
                    }
                }
            })
        }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.2f", v)
    private fun pct(v: Float): String = "${(v * 100).toInt()}%"

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
