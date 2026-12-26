package com.scenecue.domain.live

/**
 * Keeps one clear director objective locked until the frame analysis marks it completed.
 * New instructions that are not confirmed as a completed step are ignored, preventing
 * frame-to-frame oscillation such as "lower" then "raise".
 */
class DirectorStepPolicy {

    private var lockedStep: String? = null
    private var lastCompletedStep: String? = null
    private var lastCompletedAtMs: Long = 0L

    fun reset() {
        lockedStep = null
        lastCompletedStep = null
        lastCompletedAtMs = 0L
    }

    fun completeCurrent(nowMs: Long = System.currentTimeMillis()) {
        if (!lockedStep.isNullOrBlank()) {
            lastCompletedStep = lockedStep
            lastCompletedAtMs = nowMs
        }
        lockedStep = null
    }

    fun currentLockedStep(): String? = lockedStep

    fun onAnalysis(
        analysis: LiveAnalysis?,
        nowMs: Long = System.currentTimeMillis()
    ): String? {
        if (analysis == null) return lockedStep
        val decision = analysis.directorDecision
        val incoming = DirectorAdvicePolicy.speechText(decision.instruction)
        val completed = when {
            decision.stepCompleted != null -> decision.stepCompleted
            decision.action == DirectorAction.KEEP_FRAMING ||
                decision.action == DirectorAction.SHOOT_NOW -> true
            analysis.shotGoalMatch.status == GoalMatchStatus.MATCH -> true
            else -> false
        }
        val now = nowMs
        val current = lockedStep
        if (current == null) {
            if (!completed && incoming.isNotBlank()) {
                if (isRecentOpposite(incoming, now)) return NEUTRAL_HOLD_ADVICE
                lockedStep = incoming
                return incoming
            }
            return incoming.takeIf { it.isNotBlank() }
        }
        if (!completed) return current
        val nextAction = decision.action == DirectorAction.ADJUST_FRAMING ||
            decision.action == DirectorAction.MOVE_CAMERA
        if (nextAction && incoming.isNotBlank() && incoming != current) {
            if (isOppositeDirection(current, incoming)) {
                lastCompletedStep = current
                lastCompletedAtMs = now
                lockedStep = null
                return NEUTRAL_HOLD_ADVICE
            }
            lockedStep = incoming
            return incoming
        }
        lockedStep = null
        lastCompletedStep = current
        lastCompletedAtMs = now
        return incoming.takeIf { it.isNotBlank() }
    }

    private fun isRecentOpposite(incoming: String, now: Long): Boolean {
        val previous = lastCompletedStep ?: return false
        val elapsed = now - lastCompletedAtMs
        return elapsed in 0..OPPOSITE_SUPPRESSION_MS && isOppositeDirection(previous, incoming)
    }

    private fun isOppositeDirection(a: String, b: String): Boolean {
        val da = directionOf(a)
        val db = directionOf(b)
        if (da == 0 || db == 0) return false
        return da == -db
    }

    private fun directionOf(step: String): Int = when {
        listOf("向左", "左移", "左转", "往左", "向左横移").any { step.contains(it) } -> -1
        listOf("向右", "右移", "右转", "往右", "向右横移").any { step.contains(it) } -> 1
        listOf("抬高", "向上", "升高", "抬头").any { step.contains(it) } -> 2
        listOf("蹲下", "放低", "向下", "降低", "低头").any { step.contains(it) } -> -2
        listOf("向前", "前进", "推进", "靠近", "拉近").any { step.contains(it) } -> 3
        listOf("向后退", "后退", "拉远", "远离").any { step.contains(it) } -> -3
        else -> 0
    }

    private companion object {
        const val OPPOSITE_SUPPRESSION_MS = 16_000L
        const val NEUTRAL_HOLD_ADVICE = "保持当前位置，微调构图或焦距"
    }
}
