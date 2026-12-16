package com.scenecue.data.dialogue

import com.scenecue.domain.dialogue.DialogueOutcome
import com.scenecue.domain.dialogue.DialogueProvider
import com.scenecue.domain.dialogue.DialogueRequest

/**
 * Deterministic offline dialogue provider. Replies reference the current shot, latest
 * analysis and user text so the dialogue loop is testable without API keys.
 */
class MockDialogueProvider : DialogueProvider {

    override val id: String = ID

    override suspend fun reply(request: DialogueRequest): DialogueOutcome {
        val shot = request.shot
        val analysis = request.latestAnalysis
        val userText = request.userText.trim()
        val reply = when {
            shot == null -> "告诉我你想拍什么，我会为你生成拍摄计划并开始观察。"
            asksAboutCurrentFrame(userText) -> {
                if (analysis != null) {
                    "当前镜头「${shot.title}」：${analysis.currentFrameAnalysis.summary}。" +
                        "建议：${analysis.directorDecision.instruction}"
                } else {
                    "我还在观察镜头「${shot.title}」，暂时没有新的画面分析。"
                }
            }
            mentionsAdjustment(userText) -> {
                "收到调整「$userText」。我会把它作为当前镜头「${shot.title}」的连续调整来考虑；" +
                    "可以继续微调，或开启导演模式查看主动建议。"
            }
            asksAboutShot(userText) -> {
                val requirements = shot.requirements.joinToString("；").ifBlank { "无额外要求" }
                "当前镜头「${shot.title}」的要求：$requirements。" +
                    "项目目标：${request.project?.goal?.ifBlank { "未指定" } ?: "未指定"}。"
            }
            else -> {
                val observation = analysis?.sceneDescription?.take(60)?.let { "当前观察：$it。" } ?: ""
                "收到「$userText」。当前镜头是「${shot.title}」。$observation" +
                    "需要我主动给建议时可以开启导演模式。"
            }
        }
        return DialogueOutcome.Success(reply)
    }

    private fun asksAboutCurrentFrame(text: String): Boolean =
        listOf("怎么样", "可以吗", "看看", "如何", "效果", "行不行").any { text.contains(it) }

    private fun mentionsAdjustment(text: String): Boolean =
        listOf("左", "右", "近", "远", "高", "低", "移动", "靠近", "拉远").any { text.contains(it) }

    private fun asksAboutShot(text: String): Boolean =
        listOf("目标", "拍什么", "要求", "镜头要求", "拍什么").any { text.contains(it) }

    companion object {
        const val ID = "mock-dialogue"
    }
}
