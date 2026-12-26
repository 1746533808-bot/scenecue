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

    private val landscapeForbiddenPortraitWords = listOf(
        "竖屏", "竖着", "竖握", "竖拿", "竖拍", "转成竖", "改成竖", "把手机转正", "转正手机",
        "竖向", "摆正画面", "顺时针转90", "逆时针转90", "转90度", "旋转90度", "竖立", "不要横倾"
    )

    private val jargonReplacements = listOf(
        "画面下三分之一" to "画面下方",
        "下三分之一" to "画面下方",
        "画面上三分之一" to "画面上方",
        "上三分之一" to "画面上方",
        "左三分之一" to "画面左侧",
        "右三分之一" to "画面右侧",
        "画面下三分线" to "画面下方",
        "下三分线" to "画面下方",
        "画面上三分线" to "画面上方",
        "上三分线" to "画面上方",
        "三分线" to "中间",
        "三分法" to "构图位置",
        "九宫格" to "构图位置",
        "黄金分割" to "构图位置"
    )

    private fun plainify(text: String): String {
        var result = text
        for ((from, to) in jargonReplacements) {
            result = result.replace(from, to)
        }
        return result
    }

    fun sanitize(analysis: LiveAnalysis, deviceOrientation: String? = null): LiveAnalysis {
        val decision = analysis.directorDecision
        val raw = plainify(decision.instruction.trim())
        if (raw.isEmpty()) return analysis
        val orientationConflict = deviceOrientation.equals("landscape", ignoreCase = true) &&
            landscapeForbiddenPortraitWords.any { raw.contains(it) }
        val hasForbidden = forbiddenWords.any { raw.contains(it) } || orientationConflict
        if (hasForbidden) {
            val newAction = if (decision.action == DirectorAction.MOVE_CAMERA) {
                DirectorAction.ADJUST_FRAMING
            } else {
                decision.action
            }
            val fallback = when {
                orientationConflict -> "保持横屏，微调构图或焦距"
                newAction == DirectorAction.KEEP_FRAMING || newAction == DirectorAction.SHOOT_NOW ->
                    "保持机位，微调构图或焦距"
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

    fun sanitizeDialogueReply(reply: String, deviceOrientation: String?): String {
        val cleaned = plainify(reply)
        if (deviceOrientation.equals("landscape", ignoreCase = true) &&
            landscapeForbiddenPortraitWords.any { cleaned.contains(it) }
        ) {
            return "保持横屏，微调构图或焦距"
        }
        return cleaned
    }

    fun horizonCorrection(
        imu: ImuAttitude?,
        toleranceDeg: Float = HORIZON_TOLERANCE_DEG
    ): String? {
        if (imu == null) return null
        val roll = imu.screenRollDeg ?: imu.rollDeg
        if (abs(roll) <= toleranceDeg) return null
        return if (roll > 0f) {
            "画面向右倾斜，稍微向左回正"
        } else {
            "画面向左倾斜，稍微向右回正"
        }
    }

    class HorizonReminderTracker(
        private val showThresholdDeg: Float = 10f,
        private val clearThresholdDeg: Float = 5f
    ) {
        private var active: Boolean = false

        fun reset() {
            active = false
        }

        fun update(imu: ImuAttitude?): String? {
            if (imu == null) {
                active = false
                return null
            }
            val roll = imu.screenRollDeg ?: imu.rollDeg
            val magnitude = abs(roll)
            if (!active) {
                if (magnitude < showThresholdDeg) return null
                active = true
            } else if (magnitude <= clearThresholdDeg) {
                active = false
                return null
            }
            return if (roll > 0f) {
                "画面向右倾斜，稍微向左回正"
            } else {
                "画面向左倾斜，稍微向右回正"
            }
        }
    }

    fun speechText(instruction: String): String {
        val trimmed = plainify(instruction.trim())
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
