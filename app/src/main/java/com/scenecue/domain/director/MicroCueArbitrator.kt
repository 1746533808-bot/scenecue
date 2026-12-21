package com.scenecue.domain.director

import com.scenecue.domain.composition.CompositionResult
import com.scenecue.domain.continuity.ContinuityReport
import com.scenecue.domain.continuity.ContinuitySeverity
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.SpatialGuidanceState

enum class MicroCueSource {
    SPATIAL_SAFETY,
    SPATIAL_NAVIGATION,
    CONTINUITY_GUARD,
    COMPOSITION_2D,
    VLM_DIRECTOR,
    READY
}

data class MicroCue(
    val source: MicroCueSource,
    val message: String,
    val isWarning: Boolean = false
)

/**
 * One-Best-Action arbitrator: merges spatial navigation, continuity guard, 2D composition,
 * and VLM advice into a single actionable micro-cue so the viewfinder stays clutter-free.
 *
 * Priority order:
 *  1. Spatial tracking loss / safety degrade notice
 *  2. Active 3D spatial navigation command
 *  3. Continuity WARNING (axis flip / exposure jump)
 *  4. Local 2D composition issue
 *  5. Continuity INFO (jump-cut / horizon consistency)
 *  6. Cloud VLM director advice
 *  7. Ready state
 */
object MicroCueArbitrator {

    fun selectBestCue(
        spatial: SpatialGuidanceState?,
        continuity: ContinuityReport?,
        composition: CompositionResult?,
        vlmAdvice: String?
    ): MicroCue? {
        if (spatial != null) {
            if (spatial.phase == GuidancePhase.DEGRADED_TRACKING_LOST) {
                val reason = spatial.degradeReason?.takeIf { it.isNotBlank() } ?: "空间跟踪波动，已平滑切回 2D 引导"
                return MicroCue(MicroCueSource.SPATIAL_SAFETY, reason, isWarning = true)
            }
            val navText = spatial.navigation?.primaryActionText?.takeIf { it.isNotBlank() }
            if (spatial.phase == GuidancePhase.NAVIGATING && navText != null) {
                return MicroCue(MicroCueSource.SPATIAL_NAVIGATION, navText, isWarning = false)
            }
        }

        val warningContinuity = continuity?.issues?.firstOrNull { it.severity == ContinuitySeverity.WARNING }
        if (warningContinuity != null) {
            return MicroCue(MicroCueSource.CONTINUITY_GUARD, warningContinuity.message, isWarning = true)
        }

        val compositionIssue = composition?.issues?.firstOrNull { it.code != "NO_SUBJECT" }
        if (compositionIssue != null) {
            return MicroCue(MicroCueSource.COMPOSITION_2D, compositionIssue.message, isWarning = false)
        }

        val infoContinuity = continuity?.issues?.firstOrNull()
        if (infoContinuity != null) {
            return MicroCue(MicroCueSource.CONTINUITY_GUARD, infoContinuity.message, isWarning = false)
        }

        val vlm = vlmAdvice?.trim()?.takeIf { it.isNotBlank() }
        if (vlm != null) {
            return MicroCue(MicroCueSource.VLM_DIRECTOR, vlm, isWarning = false)
        }

        if (composition != null && composition.passed) {
            return MicroCue(MicroCueSource.READY, "构图与衔接良好，可以开拍", isWarning = false)
        }

        return null
    }
}
