package com.scenecue.domain.live

import com.scenecue.spatial.contract.ImuAttitude
import kotlin.math.abs

/**
 * Keeps live director advice safe for high-place/window/large-landscape shooting:
 * - one short action per frame (no multi-step paragraphs);
 * - never instructs going downstairs / changing floors / using a tripod / long walking when
 *   the user is at a high vantage point;
 * - speech only reads this single concise action.
 */
object DirectorAdvicePolicy {

    const val MAX_INSTRUCTION_CHARS = 24

    private val forbiddenWords = listOf(
        "三脚架",
        "下楼",
        "楼下",
        "换楼层",
        "换层",
        "走远",
        "走到远",
        "走到外面",
        "出去拍",
        "搬过去",
        "换场地",
        "绕到远处"
    )

    fun sanitize(analysis: LiveAnalysis): LiveAnalysis {
        val decision = analysis.directorDecision
        val raw = decision.instruction.trim()
        if (raw.isEmpty()) return analysis
        val hasForbidden = forbiddenWords.any { raw.contains(it) }
        if (hasForbidden) {
            val newAction = if (decision.action == DirectorAction.MOVE_CAMERA) {
                DirectorAction.ADJUST_FRAMING
            } else {
                decision.action
            }
            val fallback = when (newAction) {
                DirectorAction.KEEP_FRAMING, DirectorAction.SHOOT_NOW -> "保持机位，微调构图或焦距"
                else -> "保持位置，优先微调焦距与构图"
            }
            return analysis.copy(
                directorDecision = decision.copy(
                    action = newAction,
                    instruction = fallback
                )
            )
        }
        val single = firstSentence(raw)
        val shortened = if (single.length > MAX_INSTRUCTION_CHARS) {
            single.take(MAX_INSTRUCTION_CHARS - 1) + "…"
        } else {
            single
        }
        return analysis.copy(
            directorDecision = decision.copy(instruction = shortened)
        )
    }

    const val HORIZON_TOLERANCE_DEG = 4f

    fun horizonCorrection(
        imu: ImuAttitude?,
        toleranceDeg: Float = HORIZON_TOLERANCE_DEG
    ): String? {
        if (imu == null) return null
        if (abs(imu.rollDeg) <= toleranceDeg) return null
        return if (imu.rollDeg > 0f) {
            "画面向右倾斜，稍微向左回正"
        } else {
            "画面向左倾斜，稍微向右回正"
        }
    }

    fun speechText(instruction: String): String {
        val trimmed = instruction.trim()
        if (trimmed.isEmpty()) return ""
        if (forbiddenWords.any { trimmed.contains(it) }) {
            return "保持位置，优先微调焦距与构图"
        }
        val single = firstSentence(trimmed)
        return if (single.length > MAX_INSTRUCTION_CHARS) {
            single.take(MAX_INSTRUCTION_CHARS)
        } else {
            single
        }
    }

    private fun firstSentence(text: String): String {
        val cut = text.split('。', '；', ';', '\n').firstOrNull()?.trim().orEmpty()
        val chosen = cut.ifEmpty { text }
        for (marker in listOf("然后", "接着", "再", "并且", "同时")) {
            val idx = chosen.indexOf(marker)
            if (idx >= 4) return chosen.substring(0, idx).trim()
        }
        return chosen
    }
}
