package com.scenecue.domain.live

/**
 * Keeps one clear director objective locked until the frame analysis marks it completed.
 * New instructions that are not confirmed as a completed step are ignored, preventing
 * frame-to-frame oscillation such as "lower" then "raise".
 */
class DirectorStepPolicy {

    private var lockedStep: String? = null

    fun reset() {
        lockedStep = null
    }

    fun completeCurrent() {
        lockedStep = null
    }

    fun currentLockedStep(): String? = lockedStep

    fun onAnalysis(analysis: LiveAnalysis?): String? {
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
        val current = lockedStep
        if (current == null) {
            if (!completed && incoming.isNotBlank()) {
                lockedStep = incoming
                return incoming
            }
            return incoming.takeIf { it.isNotBlank() }
        }
        if (!completed) return current
        val nextAction = decision.action == DirectorAction.ADJUST_FRAMING ||
            decision.action == DirectorAction.MOVE_CAMERA
        if (nextAction && incoming.isNotBlank() && incoming != current) {
            lockedStep = incoming
            return incoming
        }
        lockedStep = null
        return incoming.takeIf { it.isNotBlank() }
    }
}
