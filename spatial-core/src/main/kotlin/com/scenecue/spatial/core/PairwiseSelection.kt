package com.scenecue.spatial.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class PairwiseIntent(
    val goal: String,
    val required: List<String> = emptyList(),
    val preferences: List<String> = emptyList(),
    val vary: List<String> = listOf("camera_position", "camera_rotation"),
    val fixed: List<String> = emptyList()
)

data class PairwiseGeometrySnapshot(
    val conservativeVisibility: Float,
    val possibleVisibility: Float,
    val unknownRatio: Float,
    val heightRatio: Float?,
    val headroomRatio: Float?,
    val centerOffset: Float?,
    val movementCost: Float,
    val pathLengthMeters: Float?,
    val hardConstraintsPassed: Boolean,
    val acceptedByGeometry: Boolean
)

data class PairwiseCandidateView(
    val candidateId: String,
    val label: String,
    val renderImageBase64: String,
    val supportMaskImageBase64: String? = null,
    val targetImageBase64: String? = null,
    val geometry: PairwiseGeometrySnapshot
)

data class PairwiseVersionStamp(
    val sessionId: String,
    val mapVersion: Long,
    val planVersion: Long,
    val frameTimestampMs: Long
)

object PairwiseVersionGate {
    fun isFresh(
        request: PairwiseVersionStamp,
        current: PairwiseVersionStamp,
        nowMs: Long,
        maxAgeMs: Long = 15_000L
    ): Boolean {
        if (request.sessionId != current.sessionId) return false
        if (request.mapVersion != current.mapVersion) return false
        if (request.planVersion != current.planVersion) return false
        if (request.frameTimestampMs <= 0L) return false
        if (nowMs < request.frameTimestampMs) return false
        if (nowMs - request.frameTimestampMs > maxAgeMs) return false
        if (current.frameTimestampMs < request.frameTimestampMs) return false
        if (current.frameTimestampMs - request.frameTimestampMs > maxAgeMs) return false
        return true
    }
}

enum class PairwiseImageOrder {
    INCUMBENT_FIRST,
    CHALLENGER_FIRST
}

data class PairwisePromptRequest(
    val comparisonId: String,
    val versions: PairwiseVersionStamp,
    val intent: PairwiseIntent,
    val incumbent: PairwiseCandidateView,
    val challenger: PairwiseCandidateView,
    val order: PairwiseImageOrder,
    val referenceFrameBase64: String? = null
) {
    val first: PairwiseCandidateView
        get() = if (order == PairwiseImageOrder.INCUMBENT_FIRST) incumbent else challenger
    val second: PairwiseCandidateView
        get() = if (order == PairwiseImageOrder.INCUMBENT_FIRST) challenger else incumbent
}

sealed class PairwiseWinner {
    data class Candidate(val candidateId: String) : PairwiseWinner()
    data object Tie : PairwiseWinner()
    data object Abstain : PairwiseWinner()
}

data class PairwiseModelDecision(
    val winner: PairwiseWinner,
    val reason: String,
    val confidence: Float? = null
)

sealed class PairwiseCallResult {
    data class Success(
        val decision: PairwiseModelDecision,
        val rawContent: String? = null,
        val latencyMs: Long? = null
    ) : PairwiseCallResult()

    data class Failure(
        val code: String,
        val message: String
    ) : PairwiseCallResult()
}

fun interface PairwiseVlmClient {
    fun compare(request: PairwisePromptRequest): PairwiseCallResult
}

sealed class PairwiseParseResult {
    data class Success(val decision: PairwiseModelDecision) : PairwiseParseResult()
    data class Failure(val code: String, val message: String) : PairwiseParseResult()
}

object PairwiseResponseParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun extractChatContent(responseBody: String): String? {
        return runCatching {
            val root = json.parseToJsonElement(responseBody).jsonObject
            val choices = root["choices"]?.jsonArray ?: return null
            val message = choices.firstOrNull()?.jsonObject?.get("message")?.jsonObject ?: return null
            when (val content = message["content"]) {
                is JsonPrimitive -> content.contentOrNull
                is JsonArray -> content.mapNotNull { element ->
                    when (val item = element) {
                        is JsonPrimitive -> item.contentOrNull
                        is JsonObject -> item["text"]?.jsonPrimitive?.contentOrNull
                        else -> null
                    }
                }.joinToString("").takeIf { it.isNotBlank() }
                else -> null
            }
        }.getOrNull()
    }

    fun parseContent(content: String, allowedCandidateIds: Set<String>): PairwiseParseResult {
        val stripped = content.trim()
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        val start = stripped.indexOf('{')
        val end = stripped.lastIndexOf('}')
        if (start < 0 || end <= start) {
            return PairwiseParseResult.Failure("INVALID_FORMAT", "模型输出不包含 JSON 对象")
        }
        val element = runCatching {
            json.parseToJsonElement(stripped.substring(start, end + 1))
        }.getOrNull() ?: return PairwiseParseResult.Failure("INVALID_FORMAT", "模型 JSON 无法解析")
        val obj = element as? JsonObject
            ?: return PairwiseParseResult.Failure("INVALID_FORMAT", "模型输出不是 JSON 对象")
        val rawWinner = (obj["winnerCandidateId"] ?: obj["winner"] ?: obj["decision"])
            ?.let { value -> (value as? JsonPrimitive)?.contentOrNull }
            ?.trim()
            .orEmpty()
        if (rawWinner.isEmpty()) {
            return PairwiseParseResult.Failure("MISSING_WINNER", "模型未返回 winnerCandidateId")
        }
        val winner = when {
            rawWinner.equals("TIE", ignoreCase = true) -> PairwiseWinner.Tie
            rawWinner.equals("ABSTAIN", ignoreCase = true) -> PairwiseWinner.Abstain
            rawWinner in allowedCandidateIds -> PairwiseWinner.Candidate(rawWinner)
            else -> return PairwiseParseResult.Failure(
                "INVALID_WINNER",
                "模型返回了不在本次成对候选中的编号：$rawWinner"
            )
        }
        val reason = obj["reason"]?.let { (it as? JsonPrimitive)?.contentOrNull }
            ?.trim()
            ?.take(500)
            .orEmpty()
        val confidence = obj["confidence"]?.let { (it as? JsonPrimitive)?.doubleOrNull }
            ?.toFloat()
            ?.takeIf { it in 0f..1f }
        return PairwiseParseResult.Success(PairwiseModelDecision(winner, reason, confidence))
    }
}

enum class PairwiseComparisonOutcome {
    PROMOTED,
    KEPT_INCUMBENT,
    TIE,
    ABSTAIN,
    DISAGREED_ORDER,
    CALL_FAILED,
    STALE_RESULT,
    HARD_CONSTRAINT_BLOCKED
}

data class PairwiseComparisonRecord(
    val comparisonId: String,
    val incumbentId: String,
    val challengerId: String,
    val firstOrder: PairwiseImageOrder,
    val firstDecision: PairwiseModelDecision?,
    val secondDecision: PairwiseModelDecision?,
    val outcome: PairwiseComparisonOutcome,
    val reason: String,
    val staleDiscarded: Boolean = false
)

data class PairwiseSelectionResult(
    val geometryWinnerId: String?,
    val selectedCandidateId: String?,
    val selectedCandidate: EvaluatedCandidate?,
    val selectedByVlm: Boolean,
    val comparisons: List<PairwiseComparisonRecord>,
    val staleDiscardedCount: Int,
    val message: String
)

/**
 * Pairwise VLM selector. It only ever considers geometry-accepted candidates and only promotes a
 * challenger when both image orders independently choose that same challenger. VLM output is
 * limited to a candidate ID + reason; coordinates, paths and hard-constraint decisions are never
 * taken from the model.
 */
class PairwiseSelector(private val client: PairwiseVlmClient) {

    fun select(
        plan: CandidatePlan,
        intent: PairwiseIntent,
        versions: PairwiseVersionStamp,
        viewFactory: (EvaluatedCandidate) -> PairwiseCandidateView,
        referenceFrameBase64: String? = null,
        maxComparisons: Int = 2,
        isStillFresh: (PairwiseVersionStamp) -> Boolean = { true }
    ): PairwiseSelectionResult {
        val geometryAccepted = plan.accepted
            .filter { it.accepted && it.rejectionReasons.isEmpty() }
            .sortedByDescending { it.score }
        val geometryWinner: EvaluatedCandidate = geometryAccepted.firstOrNull()
            ?: return PairwiseSelectionResult(
                geometryWinnerId = null,
                selectedCandidateId = null,
                selectedCandidate = null,
                selectedByVlm = false,
                comparisons = emptyList(),
                staleDiscardedCount = 0,
                message = "无通过几何硬约束的候选，不调用 VLM"
            )
        val records = mutableListOf<PairwiseComparisonRecord>()
        var staleDiscarded = 0
        if (!isStillFresh(versions)) {
            return PairwiseSelectionResult(
                geometryWinnerId = geometryWinner.id,
                selectedCandidateId = geometryWinner.id,
                selectedCandidate = geometryWinner,
                selectedByVlm = false,
                comparisons = emptyList(),
                staleDiscardedCount = 1,
                message = "场景或计划版本已过期，保留几何优胜者"
            )
        }
        var incumbent: EvaluatedCandidate = geometryWinner
        val challengers = geometryAccepted
            .filter { it.id != geometryWinner.id }
            .take(maxComparisons.coerceAtLeast(0))
        for (challenger in challengers) {
            if (!isStillFresh(versions)) {
                staleDiscarded++
                break
            }
            val comparisonId = "cmp-${records.size + 1}"
            if (!challenger.accepted || challenger.rejectionReasons.isNotEmpty()) {
                records += PairwiseComparisonRecord(
                    comparisonId = comparisonId,
                    incumbentId = incumbent.id,
                    challengerId = challenger.id,
                    firstOrder = PairwiseImageOrder.INCUMBENT_FIRST,
                    firstDecision = null,
                    secondDecision = null,
                    outcome = PairwiseComparisonOutcome.HARD_CONSTRAINT_BLOCKED,
                    reason = "挑战者未通过几何硬约束"
                )
                continue
            }
            val incumbentView = runCatching { viewFactory(incumbent) }.getOrNull()
            val challengerView = runCatching { viewFactory(challenger) }.getOrNull()
            if (incumbentView == null || challengerView == null ||
                incumbentView.candidateId != incumbent.id ||
                challengerView.candidateId != challenger.id ||
                !incumbentView.geometry.hardConstraintsPassed ||
                !challengerView.geometry.hardConstraintsPassed ||
                !incumbentView.geometry.acceptedByGeometry ||
                !challengerView.geometry.acceptedByGeometry
            ) {
                records += PairwiseComparisonRecord(
                    comparisonId = comparisonId,
                    incumbentId = incumbent.id,
                    challengerId = challenger.id,
                    firstOrder = PairwiseImageOrder.INCUMBENT_FIRST,
                    firstDecision = null,
                    secondDecision = null,
                    outcome = PairwiseComparisonOutcome.HARD_CONSTRAINT_BLOCKED,
                    reason = "候选视图缺失、编号不匹配或硬约束未通过"
                )
                continue
            }
            val firstRequest = PairwisePromptRequest(
                comparisonId = "$comparisonId-a",
                versions = versions,
                intent = intent,
                incumbent = incumbentView,
                challenger = challengerView,
                order = PairwiseImageOrder.INCUMBENT_FIRST,
                referenceFrameBase64 = referenceFrameBase64
            )
            val firstCall = safeCompare(firstRequest)
            if (!isStillFresh(versions)) {
                staleDiscarded++
                records += PairwiseComparisonRecord(
                    comparisonId = comparisonId,
                    incumbentId = incumbent.id,
                    challengerId = challenger.id,
                    firstOrder = PairwiseImageOrder.INCUMBENT_FIRST,
                    firstDecision = (firstCall as? PairwiseCallResult.Success)?.decision,
                    secondDecision = null,
                    outcome = PairwiseComparisonOutcome.STALE_RESULT,
                    reason = "VLM 回包时地图/计划版本或帧时效已变化，丢弃结果",
                    staleDiscarded = true
                )
                break
            }
            val firstDecision = validateCall(firstCall, incumbent.id, challenger.id)
            if (firstDecision is PairwiseCallResult.Failure) {
                records += PairwiseComparisonRecord(
                    comparisonId = comparisonId,
                    incumbentId = incumbent.id,
                    challengerId = challenger.id,
                    firstOrder = PairwiseImageOrder.INCUMBENT_FIRST,
                    firstDecision = null,
                    secondDecision = null,
                    outcome = PairwiseComparisonOutcome.CALL_FAILED,
                    reason = "${firstDecision.code}: ${firstDecision.message}"
                )
                break
            }
            val firstSuccess = firstDecision as PairwiseCallResult.Success
            val secondRequest = PairwisePromptRequest(
                comparisonId = "$comparisonId-b",
                versions = versions,
                intent = intent,
                incumbent = incumbentView,
                challenger = challengerView,
                order = PairwiseImageOrder.CHALLENGER_FIRST,
                referenceFrameBase64 = referenceFrameBase64
            )
            val secondCall = safeCompare(secondRequest)
            if (!isStillFresh(versions)) {
                staleDiscarded++
                records += PairwiseComparisonRecord(
                    comparisonId = comparisonId,
                    incumbentId = incumbent.id,
                    challengerId = challenger.id,
                    firstOrder = PairwiseImageOrder.CHALLENGER_FIRST,
                    firstDecision = firstSuccess.decision,
                    secondDecision = (secondCall as? PairwiseCallResult.Success)?.decision,
                    outcome = PairwiseComparisonOutcome.STALE_RESULT,
                    reason = "交换顺序复核回包时版本或帧时效已变化，丢弃结果",
                    staleDiscarded = true
                )
                break
            }
            val secondDecision = validateCall(secondCall, incumbent.id, challenger.id)
            if (secondDecision is PairwiseCallResult.Failure) {
                records += PairwiseComparisonRecord(
                    comparisonId = comparisonId,
                    incumbentId = incumbent.id,
                    challengerId = challenger.id,
                    firstOrder = PairwiseImageOrder.CHALLENGER_FIRST,
                    firstDecision = firstSuccess.decision,
                    secondDecision = null,
                    outcome = PairwiseComparisonOutcome.CALL_FAILED,
                    reason = "${secondDecision.code}: ${secondDecision.message}"
                )
                break
            }
            val secondSuccess = secondDecision as PairwiseCallResult.Success
            val vote1 = vote(firstSuccess.decision, incumbent.id, challenger.id)
            val vote2 = vote(secondSuccess.decision, incumbent.id, challenger.id)
            val (outcome, reason) = combine(vote1, vote2, firstSuccess.decision, secondSuccess.decision)
            records += PairwiseComparisonRecord(
                comparisonId = comparisonId,
                incumbentId = incumbent.id,
                challengerId = challenger.id,
                firstOrder = PairwiseImageOrder.INCUMBENT_FIRST,
                firstDecision = firstSuccess.decision,
                secondDecision = secondSuccess.decision,
                outcome = outcome,
                reason = reason
            )
            if (outcome == PairwiseComparisonOutcome.PROMOTED) {
                incumbent = challenger
            }
        }
        val selectedByVlm = incumbent.id != geometryWinner.id
        val comparisonsText = if (records.isEmpty()) {
            "未进行 VLM 比较"
        } else {
            records.joinToString("；") { "${it.challengerId}->${it.outcome}" }
        }
        val message = if (selectedByVlm) {
            "VLM 双向一致，采纳 $comparisonsText"
        } else {
            "保留几何优胜者 ${geometryWinner.id}（$comparisonsText）"
        }
        return PairwiseSelectionResult(
            geometryWinnerId = geometryWinner.id,
            selectedCandidateId = incumbent.id,
            selectedCandidate = incumbent,
            selectedByVlm = selectedByVlm,
            comparisons = records,
            staleDiscardedCount = staleDiscarded,
            message = message
        )
    }

    private fun safeCompare(request: PairwisePromptRequest): PairwiseCallResult {
        return try {
            client.compare(request)
        } catch (e: Exception) {
            PairwiseCallResult.Failure("CLIENT_EXCEPTION", e.message ?: e::class.java.simpleName)
        }
    }

    private fun validateCall(
        result: PairwiseCallResult,
        incumbentId: String,
        challengerId: String
    ): PairwiseCallResult {
        if (result is PairwiseCallResult.Failure) return result
        val success = result as PairwiseCallResult.Success
        val winner = success.decision.winner
        if (winner is PairwiseWinner.Candidate && winner.candidateId !in setOf(incumbentId, challengerId)) {
            return PairwiseCallResult.Failure(
                "INVALID_WINNER",
                "模型返回了不在本次比较中的候选：${winner.candidateId}"
            )
        }
        return result
    }

    private enum class Vote { INCUMBENT, CHALLENGER, TIE, ABSTAIN }

    private fun vote(decision: PairwiseModelDecision, incumbentId: String, challengerId: String): Vote {
        return when (val winner = decision.winner) {
            is PairwiseWinner.Candidate -> when (winner.candidateId) {
                incumbentId -> Vote.INCUMBENT
                challengerId -> Vote.CHALLENGER
                else -> Vote.ABSTAIN
            }
            PairwiseWinner.Tie -> Vote.TIE
            PairwiseWinner.Abstain -> Vote.ABSTAIN
        }
    }

    private fun combine(
        firstVote: Vote,
        secondVote: Vote,
        firstDecision: PairwiseModelDecision,
        secondDecision: PairwiseModelDecision
    ): Pair<PairwiseComparisonOutcome, String> {
        return when {
            firstVote == Vote.CHALLENGER && secondVote == Vote.CHALLENGER ->
                PairwiseComparisonOutcome.PROMOTED to firstDecision.reason
            firstVote == Vote.INCUMBENT && secondVote == Vote.INCUMBENT ->
                PairwiseComparisonOutcome.KEPT_INCUMBENT to firstDecision.reason
            firstVote == Vote.TIE || secondVote == Vote.TIE ->
                PairwiseComparisonOutcome.TIE to
                    (firstDecision.reason.ifBlank { secondDecision.reason })
            firstVote == Vote.ABSTAIN || secondVote == Vote.ABSTAIN ->
                PairwiseComparisonOutcome.ABSTAIN to
                    (firstDecision.reason.ifBlank { secondDecision.reason })
            else -> PairwiseComparisonOutcome.DISAGREED_ORDER to
                "交换图片顺序后结论不一致，保留当前最佳"
        }
    }
}
