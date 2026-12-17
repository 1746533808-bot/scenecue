package com.scenecue.domain.perception

import com.scenecue.spatial.contract.NormalizedBox
import com.scenecue.spatial.contract.ObservedSubject2D

/**
 * Lightweight IoU tracker for local 2D subject boxes. Keeps stable subjectId across frames
 * without any server/VLM dependency; misses are tolerated for [maxMissedFrames] updates.
 */
class Subject2DTracker(private val maxMissedFrames: Int = 3) {

    private data class Track(
        var id: String,
        var box: NormalizedBox,
        var label: String,
        var confidence: Float,
        var isUserSelected: Boolean,
        var missed: Int = 0
    )

    private val tracks = mutableListOf<Track>()
    private var nextId = 1

    fun update(observations: List<ObservedSubject2D>): List<ObservedSubject2D> {
        val unmatchedObs = observations.toMutableList()
        val assigned = mutableListOf<ObservedSubject2D>()
        for (track in tracks) {
            val match = unmatchedObs
                .filter { it.label == track.label }
                .maxByOrNull { iou(track.box, it.box) }
                ?.takeIf { iou(track.box, it.box) >= MIN_IOU }
            if (match != null) {
                track.box = match.box
                track.confidence = match.confidence
                track.isUserSelected = match.isUserSelected
                track.missed = 0
                unmatchedObs.remove(match)
                assigned += match.copy(subjectId = track.id)
            } else {
                track.missed++
            }
        }
        tracks.removeAll { it.missed > maxMissedFrames }
        for (obs in unmatchedObs) {
            val id = "subject-${nextId++}"
            tracks += Track(
                id = id,
                box = obs.box,
                label = obs.label,
                confidence = obs.confidence,
                isUserSelected = obs.isUserSelected
            )
            assigned += obs.copy(subjectId = id)
        }
        // Keep output ordered deterministically by subjectId numeric suffix / insertion.
        return assigned
    }

    fun reset() {
        tracks.clear()
        nextId = 1
    }

    private fun iou(a: NormalizedBox, b: NormalizedBox): Float {
        val left = maxOf(a.left, b.left)
        val top = maxOf(a.top, b.top)
        val right = minOf(a.right, b.right)
        val bottom = minOf(a.bottom, b.bottom)
        val interW = (right - left).coerceAtLeast(0f)
        val interH = (bottom - top).coerceAtLeast(0f)
        val inter = interW * interH
        val areaA = ((a.right - a.left).coerceAtLeast(0f)) * ((a.bottom - a.top).coerceAtLeast(0f))
        val areaB = ((b.right - b.left).coerceAtLeast(0f)) * ((b.bottom - b.top).coerceAtLeast(0f))
        val union = areaA + areaB - inter
        return if (union <= 0f) 0f else inter / union
    }

    companion object {
        private const val MIN_IOU = 0.25f
    }
}
