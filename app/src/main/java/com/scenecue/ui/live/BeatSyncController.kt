package com.scenecue.ui.live

import com.scenecue.domain.rhythm.BeatSyncDirector
import com.scenecue.domain.rhythm.BeatSyncState
import com.scenecue.domain.rhythm.RhythmPreset
import com.scenecue.spatial.contract.ImuAttitude
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordinates the Beat-Synced Directing HUD ticker and rhythm preset switching.
 */
internal class BeatSyncController(
    private val ui: MutableStateFlow<LiveUiState>,
    private val scope: CoroutineScope,
    private val latestImu: () -> ImuAttitude?
) {
    private val director = BeatSyncDirector()
    private var job: Job? = null
    private var startedAtMs: Long = 0L

    fun toggle() {
        val current = ui.value.beatSync
        if (current.enabled) {
            stopAndReset(keepPreset = true)
        } else {
            director.reset()
            startedAtMs = System.currentTimeMillis()
            val preset = current.preset
            job?.cancel()
            job = scope.launch {
                while (true) {
                    val elapsed = System.currentTimeMillis() - startedAtMs
                    val next = director.evaluate(
                        enabled = true,
                        preset = ui.value.beatSync.preset.takeIf { ui.value.beatSync.enabled } ?: preset,
                        elapsedMs = elapsed,
                        imu = latestImu(),
                        metrics = ui.value.localMetrics
                    )
                    ui.update { it.copy(beatSync = next) }
                    delay(100L)
                }
            }
        }
    }

    fun cyclePreset() {
        val presets = RhythmPreset.entries
        val current = ui.value.beatSync
        val nextPreset = presets[(presets.indexOf(current.preset) + 1) % presets.size]
        startedAtMs = System.currentTimeMillis()
        director.reset()
        ui.update {
            it.copy(
                beatSync = current.copy(preset = nextPreset),
                statusMessage = "节拍预设：${nextPreset.displayName}"
            )
        }
    }

    fun stopAndReset(keepPreset: Boolean = false) {
        job?.cancel()
        job = null
        director.reset()
        if (keepPreset) {
            val preset = ui.value.beatSync.preset
            ui.update { it.copy(beatSync = BeatSyncState(enabled = false, preset = preset)) }
        }
    }
}
