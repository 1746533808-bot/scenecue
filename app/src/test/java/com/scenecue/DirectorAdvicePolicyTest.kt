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
    fun jargonIsReplacedWithPlainFramingWords() {
        val cleaned = DirectorAdvicePolicy.speechText("手机略下压，让整辆车身落在画面下三分之一")
        assertTrue(cleaned.contains("画面下方"))
        assertFalse(cleaned.contains("三分之一"))
        assertTrue(DirectorAdvicePolicy.speechText("降到下三分线").contains("画面下方"))
    }

    @Test
    fun landscapeAdviceCannotAskToRotatePhoneUpright() {
        val sanitized = DirectorAdvicePolicy.sanitize(
            analysis(DirectorAction.ADJUST_FRAMING, "把手机转正后，再竖着拍"),
            deviceOrientation = "landscape"
        )
        assertTrue(sanitized.directorDecision.instruction.contains("保持横屏"))
        assertFalse(sanitized.directorDecision.instruction.contains("竖"))
        assertEquals(
            "保持横屏，微调构图或焦距",
            DirectorAdvicePolicy.sanitizeDialogueReply("把手机转正竖握", "landscape")
        )
        assertEquals(
            "向左横移半步",
            DirectorAdvicePolicy.sanitizeDialogueReply("向左横移半步", "landscape")
        )
    }

    @Test
    fun horizonReminderUsesHysteresisAndIgnoresPitch() {
        val tracker = DirectorAdvicePolicy.HorizonReminderTracker()
        val tiltedPitch = ImuAttitude(rollDeg = 50f, pitchDeg = 30f, yawDeg = 0f, screenRollDeg = 2f)
        assertNull(tracker.update(tiltedPitch))
        assertTrue(tracker.update(tiltedPitch.copy(screenRollDeg = 12f)).orEmpty().contains("向右倾斜"))
        assertTrue(tracker.update(tiltedPitch.copy(screenRollDeg = 7f)).orEmpty().contains("向右倾斜"))
        assertNull(tracker.update(tiltedPitch.copy(screenRollDeg = 4f)))
    }

    @Test
    fun stepPolicySuppressesImmediateOppositeDirectionAfterCompletion() {
        val policy = DirectorStepPolicy()
        val left = policy.onAnalysis(
            analysis(DirectorAction.ADJUST_FRAMING, "向左横移半步", stepCompleted = false),
            nowMs = 1_000L
        )
        assertEquals("向左横移半步", left)
        policy.completeCurrent(nowMs = 2_000L)
        val blocked = policy.onAnalysis(
            analysis(DirectorAction.ADJUST_FRAMING, "向右横移半步", stepCompleted = false),
            nowMs = 3_000L
        )
        assertTrue(blocked.orEmpty().contains("保持当前位置"))
        val allowedLater = policy.onAnalysis(
            analysis(DirectorAction.ADJUST_FRAMING, "向右横移半步", stepCompleted = false),
            nowMs = 30_000L
        )
        assertEquals("向右横移半步", allowedLater)
    }

    @Test
    fun stepPolicyLocksStepUntilModelConfirmsCompletion() {
        val policy = DirectorStepPolicy()
        val first = policy.onAnalysis(
            analysis(DirectorAction.ADJUST_FRAMING, "把画面压到下三分线", stepCompleted = false)
        )
        assertEquals("把画面压到画面下方", first)

        val contradictory = policy.onAnalysis(
            analysis(DirectorAction.ADJUST_FRAMING, "向上抬一点", stepCompleted = false)
        )
        assertEquals("把画面压到画面下方", contradictory)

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
