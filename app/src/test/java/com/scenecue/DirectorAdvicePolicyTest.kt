package com.scenecue

import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.CurrentFrameAnalysis
import com.scenecue.domain.live.DirectorAction
import com.scenecue.domain.live.DirectorAdvicePolicy
import com.scenecue.domain.live.DirectorDecision
import com.scenecue.domain.live.DirectorStepPolicy
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.domain.live.GoalMatchStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.ShotGoalMatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DirectorAdvicePolicyTest {

    private fun analysis(
        action: DirectorAction,
        instruction: String,
        stepCompleted: Boolean? = null,
        goalStatus: GoalMatchStatus = GoalMatchStatus.PARTIAL
    ) = LiveAnalysis(
        analysisStatus = AnalysisStatus.OK,
        sceneDescription = "窗外建筑",
        currentFrameAnalysis = CurrentFrameAnalysis(summary = "ok"),
        shotGoalMatch = ShotGoalMatch(status = goalStatus),
        directorDecision = DirectorDecision(
            action = action,
            instruction = instruction,
            reason = "test",
            stepCompleted = stepCompleted
        ),
        confidence = 0.9f
    )

    @Test
    fun forbiddenHighPlaceAndTripodAdviceIsReplacedWithFramingAction() {
        val sanitized = DirectorAdvicePolicy.sanitize(
            analysis(
                DirectorAction.MOVE_CAMERA,
                "带上三脚架下楼走到远处重新拍摄，然后向左移动"
            )
        )
        assertEquals(DirectorAction.ADJUST_FRAMING, sanitized.directorDecision.action)
        assertTrue(sanitized.directorDecision.instruction.contains("保持位置"))
        assertFalse(sanitized.directorDecision.instruction.contains("三脚架"))
        assertFalse(sanitized.directorDecision.instruction.contains("下楼"))
        assertTrue(sanitized.directorDecision.instruction.length <= DirectorAdvicePolicy.MAX_INSTRUCTION_CHARS)
    }

    @Test
    fun longMultiStepAdviceBecomesOneShortAction() {
        val sanitized = DirectorAdvicePolicy.sanitize(
            analysis(
                DirectorAction.ADJUST_FRAMING,
                "先把焦距稍微拉近一点，然后把手机稍微向左转动一点，最后再调整曝光"
            )
        )
        val text = sanitized.directorDecision.instruction
        assertTrue(text.length <= DirectorAdvicePolicy.MAX_INSTRUCTION_CHARS)
        assertTrue(text.startsWith("先把焦距稍微拉近一点"))
        assertFalse(text.contains("；"))
    }

    @Test
    fun speechTextOnlyReadsSingleSafeAction() {
        val short = DirectorAdvicePolicy.speechText("稍微向左转动手机。然后调整曝光和焦距")
        assertEquals("稍微向左转动手机", short)
        val safe = DirectorAdvicePolicy.speechText("焦距拉近一点，使用三脚架拍摄")
        assertFalse(safe.contains("三脚架"))
        assertTrue(safe.contains("保持位置") || safe.length <= DirectorAdvicePolicy.MAX_INSTRUCTION_CHARS)
    }

    @Test
    fun horizonCorrectionOnlyAppearsWhenTilted() {
        assertNull(DirectorAdvicePolicy.horizonCorrection(ImuAttitude(rollDeg = 2f, pitchDeg = 0f, yawDeg = 0f)))
        assertTrue(
            DirectorAdvicePolicy.horizonCorrection(ImuAttitude(rollDeg = 8f, pitchDeg = 0f, yawDeg = 0f))
                .orEmpty()
                .contains("向右倾斜")
        )
        assertTrue(
            DirectorAdvicePolicy.horizonCorrection(ImuAttitude(rollDeg = -8f, pitchDeg = 0f, yawDeg = 0f))
                .orEmpty()
                .contains("向左倾斜")
        )
    }

    @Test
    fun stepPolicyLocksStepUntilModelConfirmsCompletion() {
        val policy = DirectorStepPolicy()
        val first = policy.onAnalysis(
            analysis(DirectorAction.ADJUST_FRAMING, "把画面压到下三分线", stepCompleted = false)
        )
        assertEquals("把画面压到下三分线", first)

        val contradictory = policy.onAnalysis(
            analysis(DirectorAction.ADJUST_FRAMING, "向上抬一点", stepCompleted = false)
        )
        assertEquals("把画面压到下三分线", contradictory)

        val next = policy.onAnalysis(
            analysis(DirectorAction.ADJUST_FRAMING, "稍微拉近焦距", stepCompleted = true)
        )
        assertEquals("稍微拉近焦距", next)

        val keep = policy.onAnalysis(
            analysis(DirectorAction.KEEP_FRAMING, "保持当前构图", stepCompleted = true)
        )
        assertEquals("保持当前构图", keep)
        assertNull(policy.currentLockedStep())
    }
}
