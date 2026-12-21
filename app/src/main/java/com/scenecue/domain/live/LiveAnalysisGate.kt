package com.scenecue.domain.live

import com.scenecue.domain.perception.LocalFrameMetrics

enum class GateDecisionReason {
    SHOT_CHANGED,
    SCENE_STABILIZED_AFTER_MOTION,
    SIGNIFICANT_VISUAL_CHANGE,
    PERIODIC_REFRESH,
    SKIPPED_UNSTABLE_MOTION,
    SKIPPED_UNCHANGED_SCENE
}

data class AnalysisGateDecision(
    val shouldAnalyze: Boolean,
    val reason: GateDecisionReason
)

/**
 * Event-driven local gate sitting in front of [LiveAnalysisCoordinator].
 *
 * Instead of polling a slow VLM every second even when the camera is stationary or mid-pan,
 * this gate uses cheap on-device [LocalFrameMetrics] to trigger cloud VLM calls only when:
 *  - the active shot/plan changed;
 *  - the camera moved and just stabilized on a new framing;
 *  - brightness/contrast/composition shifted noticeably; or
 *  - a fallback heartbeat interval elapsed while the scene is stable.
 */
class LiveAnalysisGate(
    private val minStableFramesAfterMotion: Int = 2,
    private val significantChangeThreshold: Float = 0.08f,
    private val brightnessDeltaThreshold: Float = 0.12f,
    private val periodicRefreshIntervalMs: Long = 12_000L
) {
    private var lastShotKey: String? = null
    private var lastSentAtMs: Long? = null
    private var lastSentBrightness: Float? = null
    private var sawMotionSinceLastSend = false
    private var consecutiveStableFrames = 0

    fun reset() {
        lastShotKey = null
        lastSentAtMs = null
        lastSentBrightness = null
        sawMotionSinceLastSend = false
        consecutiveStableFrames = 0
    }

    fun evaluate(
        shotKey: String,
        metrics: LocalFrameMetrics?,
        nowMs: Long
    ): AnalysisGateDecision {
        if (shotKey != lastShotKey) {
            markSent(shotKey, metrics, nowMs)
            return AnalysisGateDecision(true, GateDecisionReason.SHOT_CHANGED)
        }

        if (metrics == null) {
            val last = lastSentAtMs
            if (last == null || nowMs - last >= periodicRefreshIntervalMs) {
                markSent(shotKey, null, nowMs)
                return AnalysisGateDecision(true, GateDecisionReason.PERIODIC_REFRESH)
            }
            return AnalysisGateDecision(false, GateDecisionReason.SKIPPED_UNCHANGED_SCENE)
        }

        if (!metrics.cameraStable) {
            sawMotionSinceLastSend = true
            consecutiveStableFrames = 0
            return AnalysisGateDecision(false, GateDecisionReason.SKIPPED_UNSTABLE_MOTION)
        }

        consecutiveStableFrames += 1

        if (sawMotionSinceLastSend && consecutiveStableFrames >= minStableFramesAfterMotion) {
            markSent(shotKey, metrics, nowMs)
            return AnalysisGateDecision(true, GateDecisionReason.SCENE_STABILIZED_AFTER_MOTION)
        }

        val prevBrightness = lastSentBrightness
        val brightnessShift = prevBrightness != null &&
            kotlin.math.abs(metrics.brightness - prevBrightness) >= brightnessDeltaThreshold
        if (metrics.changeScore >= significantChangeThreshold || brightnessShift) {
            markSent(shotKey, metrics, nowMs)
            return AnalysisGateDecision(true, GateDecisionReason.SIGNIFICANT_VISUAL_CHANGE)
        }

        val last = lastSentAtMs
        if (last == null || nowMs - last >= periodicRefreshIntervalMs) {
            markSent(shotKey, metrics, nowMs)
            return AnalysisGateDecision(true, GateDecisionReason.PERIODIC_REFRESH)
        }

        return AnalysisGateDecision(false, GateDecisionReason.SKIPPED_UNCHANGED_SCENE)
    }

    private fun markSent(shotKey: String, metrics: LocalFrameMetrics?, nowMs: Long) {
        lastShotKey = shotKey
        lastSentAtMs = nowMs
        lastSentBrightness = metrics?.brightness
        sawMotionSinceLastSend = false
        consecutiveStableFrames = 0
    }
}
