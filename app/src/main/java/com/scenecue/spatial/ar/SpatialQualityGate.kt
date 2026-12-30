package com.scenecue.spatial.ar

import com.scenecue.domain.model.TrackingStatus
import com.scenecue.spatial.contract.SpatialObservationQuality
import com.scenecue.spatial.contract.SpatialSessionState

enum class SpatialOperatingTier {
    AR_3D_RELIABLE,
    DEGRADED_2D_FALLBACK
}

data class SpatialQualityVerdict(
    val tier: SpatialOperatingTier,
    val confidence: Float,
    val reason: String?
)

/**
 * Confidence-aware circuit breaker for ARCore observations.
 *
 * Real-device observations on PLV110 showed two concrete failure modes even when ARCore reports
 * AR_DEPTH capability:
 *  1) Depth/confidence timestamps stalling while RGB keeps advancing (deltaMs drifting to ~79s);
 *  2) Dark or textureless scenes producing depthValidRatio == 0.0.
 *
 * This gate computes a composite frame confidence in [0, 1] and applies hysteresis:
 *  - [degradeTripFrames] consecutive degraded frames trip into [SpatialOperatingTier.DEGRADED_2D_FALLBACK];
 *  - [recoverHealthyFrames] consecutive healthy frames are required to recover [SpatialOperatingTier.AR_3D_RELIABLE].
 */
class SpatialQualityGate(
    private val minDepthValidRatio: Float = 0.08f,
    private val maxTimestampDeltaMs: Double = 250.0,
    private val degradeTripFrames: Int = 3,
    private val recoverHealthyFrames: Int = 5
) {
    private var currentTier = SpatialOperatingTier.AR_3D_RELIABLE
    private var consecutiveBad = 0
    private var consecutiveGood = 0
    private var lastReason: String? = null

    fun reset() {
        currentTier = SpatialOperatingTier.AR_3D_RELIABLE
        consecutiveBad = 0
        consecutiveGood = 0
        lastReason = null
    }

    fun evaluate(quality: SpatialObservationQuality?): SpatialQualityVerdict {
        if (quality == null) {
            return recordFailure(0f, "缺少空间质量元数据，已切回 2D 引导")
        }

        val confidence = computeConfidence(quality)
        val failureReason = detectFailureReason(quality)
        return if (failureReason != null) {
            recordFailure(confidence, failureReason)
        } else {
            recordSuccess(confidence)
        }
    }

    private fun detectFailureReason(q: SpatialObservationQuality): String? {
        if (q.tracking != TrackingStatus.TRACKING) {
            return "AR 跟踪未就绪（${q.tracking}），已切回 2D 引导"
        }
        if (q.sessionState != SpatialSessionState.RUNNING) {
            return "AR 会话未运行（${q.sessionState}），已切回 2D 引导"
        }
        if (!q.rgbAvailable) {
            return "RGB 帧不可用，已切回 2D 引导"
        }
        if (!q.depthAvailable) {
            return "当前帧无可用深度，已切回 2D 引导"
        }
        if (!q.depthToRgbAligned) {
            return "深度与 RGB 未对齐，已切回 2D 引导"
        }
        // The strict 34 ms timestampsAligned flag is only a metadata annotation; ARCore depth
        // commonly lags RGB by a frame or two. Use the measured delta with this gate's own
        // tolerance so a healthy 35-250 ms lag is not misclassified as stalled-depth drift.
        val delta = q.rgbDepthTimestampDeltaMs
        if (delta != null && delta > 0f) {
            if (delta > maxTimestampDeltaMs) {
                return "深度时间戳漂移（${delta.toInt()}ms），已熔断切回 2D 引导"
            }
        } else if (!q.timestampsAligned) {
            return "深度时间戳未对齐，已切回 2D 引导"
        }
        val validRatio = q.depthValidRatio
        if (validRatio < minDepthValidRatio) {
            return "当前环境有效深度不足（${(validRatio * 100).toInt()}%），已切回 2D 引导"
        }
        return null
    }

    private fun computeConfidence(q: SpatialObservationQuality): Float {
        if (q.tracking != TrackingStatus.TRACKING ||
            q.sessionState != SpatialSessionState.RUNNING ||
            !q.rgbAvailable ||
            !q.depthAvailable ||
            !q.depthToRgbAligned
        ) {
            return 0f
        }
        val valid = q.depthValidRatio.coerceIn(0f, 1f)
        val confMean = q.depthConfidenceMean.coerceIn(0f, 1f)
        val delta = q.rgbDepthTimestampDeltaMs
        val alignFactor = when {
            delta != null && delta > 0f && delta <= maxTimestampDeltaMs ->
                (1f - 0.5f * (delta / maxTimestampDeltaMs).toFloat()).coerceIn(0.35f, 1f)
            delta != null && delta > 0f -> 0.1f
            q.timestampsAligned -> 1f
            else -> 0.1f
        }
        return (0.4f + 0.35f * valid + 0.25f * confMean) * alignFactor
    }

    private fun recordFailure(confidence: Float, reason: String): SpatialQualityVerdict {
        consecutiveBad += 1
        consecutiveGood = 0
        lastReason = reason
        if (consecutiveBad >= degradeTripFrames) {
            currentTier = SpatialOperatingTier.DEGRADED_2D_FALLBACK
        }
        return SpatialQualityVerdict(
            tier = currentTier,
            confidence = confidence.coerceIn(0f, 1f),
            reason = lastReason
        )
    }

    private fun recordSuccess(confidence: Float): SpatialQualityVerdict {
        consecutiveGood += 1
        consecutiveBad = 0
        if (currentTier == SpatialOperatingTier.DEGRADED_2D_FALLBACK &&
            consecutiveGood >= recoverHealthyFrames
        ) {
            currentTier = SpatialOperatingTier.AR_3D_RELIABLE
            lastReason = null
        }
        return SpatialQualityVerdict(
            tier = currentTier,
            confidence = confidence.coerceIn(0f, 1f),
            reason = if (currentTier == SpatialOperatingTier.DEGRADED_2D_FALLBACK) lastReason else null
        )
    }
}
