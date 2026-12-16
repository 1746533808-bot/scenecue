package com.scenecue.data.live

import com.scenecue.domain.live.AnalysisAnomaly
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.AnomalySeverity
import com.scenecue.domain.live.CurrentFrameAnalysis
import com.scenecue.domain.live.DirectorAction
import com.scenecue.domain.live.DirectorDecision
import com.scenecue.domain.live.GoalMatchStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveAnalysisProvider
import com.scenecue.domain.live.LiveAnalysisRequest
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.MOCK_PROVIDER_ID
import com.scenecue.domain.live.NormalizedBox
import com.scenecue.domain.live.ObservedSubject
import com.scenecue.domain.live.ProviderOutcome
import com.scenecue.domain.live.ShotGoalMatch
import com.scenecue.domain.live.SpatialRelation
import kotlinx.coroutines.delay

/**
 * Deterministic offline provider for tests and demos without an API key. Every output is
 * explicitly marked as simulated (id "mock", sceneDescription prefix, MOCK_PROVIDER anomaly)
 * and must never be presented as a real model result.
 */
class MockLiveAnalysisProvider(
    private val delayMs: Long = 0L
) : LiveAnalysisProvider {

    override val id: String = ID

    override suspend fun analyze(request: LiveAnalysisRequest): ProviderOutcome {
        if (delayMs > 0L) delay(delayMs)
        return ProviderOutcome.Success(buildAnalysis(request.context))
    }

    private fun buildAnalysis(context: LiveShotContext): LiveAnalysis {
        val targetIds = context.targetSubjectIds
        val subjects = if (targetIds.isEmpty()) {
            listOf(
                ObservedSubject(
                    planSubjectId = null,
                    label = "模拟主体",
                    description = "【离线模拟】未指定目标主体，展示占位主体",
                    approximateBox = NormalizedBox(0.25f, 0.20f, 0.65f, 0.82f),
                    confidence = 0.55f
                )
            )
        } else {
            targetIds.map { id ->
                ObservedSubject(
                    planSubjectId = id,
                    label = "模拟主体",
                    description = "【离线模拟】对应镜头目标主体 $id",
                    approximateBox = NormalizedBox(0.25f, 0.20f, 0.65f, 0.82f),
                    confidence = 0.55f
                )
            }
        }
        return LiveAnalysis(
            schemaVersion = "1.0",
            analysisStatus = AnalysisStatus.OK,
            sceneDescription = "【离线模拟】${context.shotTitle}：这是固定的模拟分析结果，未调用真实模型",
            subjects = subjects,
            spatialRelations = listOf(
                SpatialRelation(
                    subjectRefs = targetIds.take(1),
                    relation = "near_center",
                    description = "【模拟】主体位于画面中部附近（仅定性占位描述）",
                    confidence = 0.5f
                )
            ),
            currentFrameAnalysis = CurrentFrameAnalysis(
                summary = "【离线模拟】曝光与构图仅作占位评估",
                compositionIssues = listOf("【模拟】请检查主体在画面中的位置"),
                lightingIssues = emptyList(),
                clarityIssues = emptyList(),
                notes = "离线模拟 Provider，不调用网络，不代表真实画面内容"
            ),
            shotGoalMatch = ShotGoalMatch(
                status = GoalMatchStatus.PARTIAL,
                score = 0.5f,
                matched = listOf("主体入框（模拟）"),
                missing = listOf("构图细节需真实模型分析")
            ),
            directorDecision = DirectorDecision(
                action = DirectorAction.ADJUST_FRAMING,
                instruction = "【模拟】保持当前镜头，微调构图使「${context.shotTitle}」更清晰",
                reason = "离线模拟占位建议，不会驱动真实流程变化",
                priority = 0.3f
            ),
            nextShotSuggestion = null,
            confidence = 0.55f,
            anomalies = listOf(
                AnalysisAnomaly(
                    code = MOCK_ANOMALY_CODE,
                    message = "离线模拟结果，非真实模型分析",
                    severity = AnomalySeverity.INFO
                )
            )
        )
    }

    companion object {
        const val ID = MOCK_PROVIDER_ID
        const val MOCK_ANOMALY_CODE = "MOCK_PROVIDER"
    }
}
