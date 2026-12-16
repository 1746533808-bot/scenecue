package com.scenecue

import com.scenecue.data.dialogue.MockDialogueProvider
import com.scenecue.domain.dialogue.DialogueOutcome
import com.scenecue.domain.dialogue.DialogueRequest
import com.scenecue.domain.dialogue.DialogueRole
import com.scenecue.domain.dialogue.DialogueTurn
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.CurrentFrameAnalysis
import com.scenecue.domain.live.DirectorAction
import com.scenecue.domain.live.DirectorDecision
import com.scenecue.domain.live.GoalMatchStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.ShotGoalMatch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class MockDialogueProviderTest {

    private val provider = MockDialogueProvider()
    private val project = TestFixtures.project()
    private val shot = project.scenes.single().shots[1]

    private fun analysis() = LiveAnalysis(
        schemaVersion = "1.0",
        analysisStatus = AnalysisStatus.OK,
        sceneDescription = "主唱位于画面左侧，背景偏暗",
        currentFrameAnalysis = CurrentFrameAnalysis(summary = "主体清晰，构图略偏左"),
        shotGoalMatch = ShotGoalMatch(status = GoalMatchStatus.PARTIAL, score = 0.6f),
        directorDecision = DirectorDecision(
            action = DirectorAction.ADJUST_FRAMING,
            instruction = "略微向右移动",
            reason = "让主体更居中"
        ),
        confidence = 0.7f
    )

    private fun request(
        text: String,
        targetShot: com.scenecue.domain.model.Shot? = shot
    ) = DialogueRequest(
        project = project,
        sceneTitle = "舞台演出",
        shot = targetShot,
        latestAnalysis = analysis(),
        localMetricsSummary = "亮度偏暗(0.20)",
        history = listOf(DialogueTurn(DialogueRole.USER, "拍中景", 1L)),
        userText = text
    )

    @Test
    fun answersQuestionAboutCurrentFrameUsingLatestAnalysis() = runBlocking {
        val outcome = provider.reply(request("现在画面怎么样")) as DialogueOutcome.Success

        assertTrue(outcome.reply.contains("主体清晰"))
        assertTrue(outcome.reply.contains("略微向右移动"))
    }

    @Test
    fun acknowledgesFollowUpAdjustmentAsCurrentShotContext() = runBlocking {
        val outcome = provider.reply(request("再往左一点")) as DialogueOutcome.Success

        assertTrue(outcome.reply.contains("再往左一点"))
        assertTrue(outcome.reply.contains(shot.title))
    }

    @Test
    fun answersShotRequirementQuestionAndHandlesNoShot() = runBlocking {
        val aboutGoal = provider.reply(request("这个镜头要求是什么")) as DialogueOutcome.Success
        assertTrue(aboutGoal.reply.contains(shot.title))

        val noShot = provider.reply(request("我想拍一个舞台短片", targetShot = null)) as DialogueOutcome.Success
        assertTrue(noShot.reply.contains("拍摄计划"))
    }
}
