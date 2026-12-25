package com.scenecue.data.dialogue

import com.scenecue.domain.dialogue.DialogueOutcome
import com.scenecue.domain.dialogue.DialogueProvider
import com.scenecue.domain.dialogue.DialogueRequest

/**
 * Deterministic offline dialogue provider. Replies are deliberately short and reference
 * the current shot/latest analysis so the dialogue loop is testable without API keys.
 */
class MockDialogueProvider : DialogueProvider {

    override val id: String = ID

    override suspend fun reply(request: DialogueRequest): DialogueOutcome {
        val shot = request.shot
        val analysis = request.latestAnalysis
        val userText = request.userText.trim()
        val reply = when {
            shot == null -> "告诉我你想拍什么。"
            asksAboutCurrentFrame(userText) -> {
                val step = request.currentDirectorStep?.takeIf { it.isNotBlank() }
                    ?: analysis?.directorDecision?.instruction
                if (step != null) {
                    "建议：$step"
                } else {
                    "还在观察。"
                }
            }
            mentionsAdjustment(userText) -> "收到，继续微调。"
            asksAboutShot(userText) -> {
                val requirement = shot.requirements.firstOrNull() ?: "无额外要求"
                "「${shot.title}」要求：$requirement"
            }
            else -> "收到。"
        }
        return DialogueOutcome.Success(reply)
    }

    private fun asksAboutCurrentFrame(text: String): Boolean =
        listOf("怎么样", "可以吗", "看看", "如何", "效果", "行不行").any { text.contains(it) }

    private fun mentionsAdjustment(text: String): Boolean =
        listOf("左", "右", "近", "远", "高", "低", "移动", "靠近", "拉远").any { text.contains(it) }

    private fun asksAboutShot(text: String): Boolean =
        listOf("目标", "拍什么", "要求", "镜头要求").any { text.contains(it) }

    companion object {
        const val ID = "mock-dialogue"
    }
}
