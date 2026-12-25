package com.scenecue.domain.rhythm

import com.scenecue.domain.perception.LocalFrameMetrics
import com.scenecue.spatial.contract.ImuAttitude
import kotlin.math.abs

enum class RhythmPreset(
    val displayName: String,
    val bpm: Int,
    val beatsPerBar: Int = 4
) {
    CINEMATIC_SLOW("电影慢推 · 76 BPM", 76, 4),
    VLOG_UPBEAT("轻快 Vlog · 108 BPM", 108, 4),
    CAMPUS_DYNAMIC("校园动感 · 124 BPM", 124, 4)
}

enum class BeatCameraMove(
    val label: String,
    val targetMotionEnergy: Float
) {
    HOLD_ESTABLISH("定格稳拍 · 建立主体", 0.04f),
    SMOOTH_PUSH("随节拍匀速推进", 0.22f),
    LATERAL_TRACK("平滑横移跟拍", 0.26f),
    BEAT_DROP_ACCENT("重拍收尾 / 准备切镜", 0.40f)
}

data class BeatSyncState(
    val enabled: Boolean = false,
    val preset: RhythmPreset = RhythmPreset.VLOG_UPBEAT,
    val barIndex: Int = 1,
    val beatInBar: Int = 1,
    val beatsPerBar: Int = 4,
    val beatProgress: Float = 0f,
    val msToNextStrongBeat: Long = 0L,
    val countdownLabel: String = "",
    val targetMove: BeatCameraMove = BeatCameraMove.HOLD_ESTABLISH,
    val motionSyncScore: Int = 100,
    val coachingHint: String = ""
)

/**
 * Pure-Kotlin Beat-Synced Directing Engine ("声画共生：节拍前置运镜引导").
 *
 * Moves music beat-matching from post-production editing into live shooting:
 *  - computes musical bar/beat grid and countdown to the next downbeat/cut point;
 *  - assigns a 4-bar camera choreography (hold -> push -> lateral track -> beat-drop cut);
 *  - evaluates real-time motion energy from IMU angular delta + frame changeScore against
 *    the expected energy of the current phrase to give a live synchronization score (0..100).
 */
class BeatSyncDirector {

    private var lastYawDeg: Float? = null
    private var lastPitchDeg: Float? = null
    private var lastSampleMs: Long? = null

    fun reset() {
        lastYawDeg = null
        lastPitchDeg = null
        lastSampleMs = null
    }

    fun evaluate(
        enabled: Boolean,
        preset: RhythmPreset,
        elapsedMs: Long,
        imu: ImuAttitude? = null,
        metrics: LocalFrameMetrics? = null
    ): BeatSyncState {
        if (!enabled) {
            return BeatSyncState(enabled = false, preset = preset)
        }

        val beatDurationMs = (60_000.0 / preset.bpm).toLong().coerceAtLeast(250L)
        val barDurationMs = beatDurationMs * preset.beatsPerBar
        val safeElapsed = elapsedMs.coerceAtLeast(0L)

        val totalBeats = safeElapsed / beatDurationMs
        val barIndex = ((totalBeats / preset.beatsPerBar) + 1L).toInt()
        val beatInBar = ((totalBeats % preset.beatsPerBar) + 1L).toInt()
        val beatProgress = ((safeElapsed % beatDurationMs).toFloat() / beatDurationMs.toFloat()).coerceIn(0f, 1f)
        val msIntoBar = safeElapsed % barDurationMs
        val msToNextStrongBeat = if (msIntoBar == 0L) 0L else (barDurationMs - msIntoBar).coerceAtLeast(0L)

        val phraseIndex = (barIndex - 1) % 4
        val targetMove = when (phraseIndex) {
            0 -> BeatCameraMove.HOLD_ESTABLISH
            1 -> BeatCameraMove.SMOOTH_PUSH
            2 -> BeatCameraMove.LATERAL_TRACK
            else -> BeatCameraMove.BEAT_DROP_ACCENT
        }

        val countdownLabel = when {
            beatInBar == preset.beatsPerBar && beatProgress >= 0.65f -> "切!"
            beatInBar == preset.beatsPerBar -> "1"
            beatInBar == preset.beatsPerBar - 1 -> "2"
            beatInBar == preset.beatsPerBar - 2 -> "3"
            else -> "●"
        }

        val motionEnergy = computeMotionEnergy(safeElapsed, imu, metrics)
        val error = abs(motionEnergy - targetMove.targetMotionEnergy)
        val syncScore = ((1f - (error / 0.45f)).coerceIn(0.25f, 1f) * 100f).toInt()

        val coachingHint = when {
            beatInBar == preset.beatsPerBar && beatProgress >= 0.55f ->
                "即将重拍切镜（${msToNextStrongBeat}ms）· 节奏贴合 ${syncScore}%"
            targetMove == BeatCameraMove.HOLD_ESTABLISH && motionEnergy > 0.20f ->
                "当前为定格拍，请稳住手机 · 贴合 ${syncScore}%"
            targetMove != BeatCameraMove.HOLD_ESTABLISH && motionEnergy < 0.06f ->
                "可以开始${targetMove.label} · 贴合 ${syncScore}%"
            else ->
                "${targetMove.label} · 节奏贴合 ${syncScore}%"
        }

        return BeatSyncState(
            enabled = true,
            preset = preset,
            barIndex = barIndex,
            beatInBar = beatInBar,
            beatsPerBar = preset.beatsPerBar,
            beatProgress = beatProgress,
            msToNextStrongBeat = msToNextStrongBeat,
            countdownLabel = countdownLabel,
            targetMove = targetMove,
            motionSyncScore = syncScore,
            coachingHint = coachingHint
        )
    }

    private fun computeMotionEnergy(
        nowMs: Long,
        imu: ImuAttitude?,
        metrics: LocalFrameMetrics?
    ): Float {
        var imuEnergy = 0f
        if (imu != null) {
            val prevYaw = lastYawDeg
            val prevPitch = lastPitchDeg
            val prevMs = lastSampleMs
            if (prevYaw != null && prevPitch != null && prevMs != null && nowMs > prevMs) {
                val dtSec = ((nowMs - prevMs) / 1000f).coerceAtLeast(0.05f)
                val yawRate = abs(shortestDeltaDeg(prevYaw, imu.yawDeg)) / dtSec
                val pitchRate = abs(imu.pitchDeg - prevPitch) / dtSec
                // ~45 deg/s maps to 1.0 energy
                imuEnergy = ((yawRate + pitchRate) / 45f).coerceIn(0f, 1f)
            }
            lastYawDeg = imu.yawDeg
            lastPitchDeg = imu.pitchDeg
            lastSampleMs = nowMs
        }
        val frameEnergy = ((metrics?.changeScore ?: 0f) * 4f).coerceIn(0f, 1f)
        return if (imu != null) (imuEnergy * 0.6f + frameEnergy * 0.4f) else frameEnergy
    }

    private fun shortestDeltaDeg(a: Float, b: Float): Float {
        var d = (b - a) % 360f
        if (d > 180f) d -= 360f
        if (d < -180f) d += 360f
        return d
    }
}
