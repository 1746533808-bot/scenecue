package com.scenecue.domain.edit

import com.scenecue.domain.model.Project
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus

/**
 * Single clip inside a plan-driven rough-cut timeline.
 * Keeps explicit back-links to [shotId] and [shotTitle] so the user can jump directly
 * from rough-cut preview back into targeted retake for that exact shot.
 */
data class RoughCutClip(
    val clipId: String,
    val order: Int,
    val sceneId: String,
    val sceneTitle: String,
    val shotId: String,
    val shotTitle: String,
    val shotType: ShotType,
    val takeId: String,
    val assetUri: String,
    val mediaType: ShotMediaType,
    val durationMs: Long,
    val included: Boolean = true
)

data class RoughCutTimeline(
    val projectId: String,
    val projectTitle: String,
    val planVersion: Int,
    val clips: List<RoughCutClip>
) {
    val activeClips: List<RoughCutClip>
        get() = clips.filter { it.included }.sortedBy { it.order }

    val activeVideoClips: List<RoughCutClip>
        get() = activeClips.filter { it.mediaType == ShotMediaType.VIDEO }

    val totalDurationMs: Long
        get() = activeClips.sumOf { it.durationMs }
}

data class StoryGapSuggestion(
    val code: String,
    val recommendedShotType: ShotType,
    val title: String,
    val reason: String
)

/**
 * Pure Kotlin plan-driven rough-cut builder & improvisational story-gap analyzer.
 *
 * Bridges shooting and editing using the shared Project/Shot/Take data model:
 *  - builds an ordered rough-cut timeline from accepted takes (choosing the latest accepted take per shot);
 *  - supports user adjustments (reorder, toggle include, remove) without mutating raw takes;
 *  - analyzes narrative gaps in already-captured material to recommend targeted follow-up shots.
 */
object RoughCutPlanner {

    private const val DEFAULT_PHOTO_DURATION_MS = 2_500L
    private const val DEFAULT_VIDEO_DURATION_MS = 3_000L

    fun buildTimeline(project: Project, takes: List<Take>): RoughCutTimeline {
        val acceptedByShot = takes
            .filter { it.status == TakeStatus.ACCEPTED }
            .groupBy { it.shotId }
            .mapValues { (_, list) -> list.maxByOrNull { it.recordedAt } }

        val clips = mutableListOf<RoughCutClip>()
        var order = 1
        for (scene in project.scenes.sortedBy { it.order }) {
            for (shot in scene.shots.sortedBy { it.order }) {
                val best = acceptedByShot[shot.id] ?: continue
                val duration = best.durationMs?.takeIf { it > 0L }
                    ?: if (best.mediaType == ShotMediaType.PHOTO) DEFAULT_PHOTO_DURATION_MS else DEFAULT_VIDEO_DURATION_MS
                clips += RoughCutClip(
                    clipId = "clip-${shot.id}-${best.id.take(8)}",
                    order = order++,
                    sceneId = scene.id,
                    sceneTitle = scene.title,
                    shotId = shot.id,
                    shotTitle = shot.title,
                    shotType = shot.shotType,
                    takeId = best.id,
                    assetUri = best.assetUri,
                    mediaType = best.mediaType,
                    durationMs = duration,
                    included = true
                )
            }
        }
        return RoughCutTimeline(
            projectId = project.id,
            projectTitle = project.title,
            planVersion = project.planVersion,
            clips = clips
        )
    }

    fun moveClip(timeline: RoughCutTimeline, clipId: String, delta: Int): RoughCutTimeline {
        if (delta == 0) return timeline
        val sorted = timeline.clips.sortedBy { it.order }.toMutableList()
        val index = sorted.indexOfFirst { it.clipId == clipId }
        if (index < 0) return timeline
        val target = (index + delta).coerceIn(0, sorted.lastIndex)
        if (target == index) return timeline
        val item = sorted.removeAt(index)
        sorted.add(target, item)
        return timeline.copy(
            clips = sorted.mapIndexed { i, clip -> clip.copy(order = i + 1) }
        )
    }

    fun setClipIncluded(timeline: RoughCutTimeline, clipId: String, included: Boolean): RoughCutTimeline =
        timeline.copy(
            clips = timeline.clips.map { clip ->
                if (clip.clipId == clipId) clip.copy(included = included) else clip
            }
        )

    /**
     * Improvisational Story Gap Analyzer: inspects what has already been captured and suggests
     * missing narrative/structural pieces (establishing shot, close-up detail, target duration shortfall).
     */
    fun analyzeStoryGaps(project: Project, timeline: RoughCutTimeline): List<StoryGapSuggestion> {
        val active = timeline.activeClips
        if (active.isEmpty()) {
            return listOf(
                StoryGapSuggestion(
                    code = "MISSING_OPENING",
                    recommendedShotType = ShotType.WIDE,
                    title = "环境建立全景",
                    reason = "目前还没有已接受素材，建议先拍一个 3–5 秒环境全景交代空间"
                )
            )
        }

        val gaps = mutableListOf<StoryGapSuggestion>()
        val types = active.map { it.shotType }.toSet()

        if (ShotType.WIDE !in types) {
            gaps += StoryGapSuggestion(
                code = "MISSING_ESTABLISHING",
                recommendedShotType = ShotType.WIDE,
                title = "补拍环境建立镜头",
                reason = "已有素材缺少全景/环境镜头，观众较难快速建立空间感"
            )
        }

        if (ShotType.CLOSE_UP !in types && ShotType.EXTREME_CLOSE_UP !in types && ShotType.DETAIL !in types) {
            gaps += StoryGapSuggestion(
                code = "MISSING_DETAIL_OR_CLOSEUP",
                recommendedShotType = ShotType.CLOSE_UP,
                title = "补拍主体特写或细节",
                reason = "缺少特写/细节镜头，成片情绪和视觉层次会偏平"
            )
        }

        val targetMs = (project.targetDurationSec ?: 0) * 1_000L
        if (targetMs > 0L && timeline.totalDurationMs < (targetMs * 0.7).toLong()) {
            val missingSec = ((targetMs - timeline.totalDurationMs) / 1000L).coerceAtLeast(2L)
            gaps += StoryGapSuggestion(
                code = "DURATION_SHORTFALL",
                recommendedShotType = ShotType.MEDIUM,
                title = "补拍过渡中景（约 ${missingSec}s）",
                reason = "当前粗剪总时长约 ${timeline.totalDurationMs / 1000L}s，距目标 ${project.targetDurationSec}s 还差约 ${missingSec}s"
            )
        }

        return gaps
    }
}
