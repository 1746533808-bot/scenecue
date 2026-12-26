package com.scenecue.ui.live

import android.content.Context
import com.scenecue.domain.composition.CompositionEvaluator
import com.scenecue.domain.continuity.ContinuityGuard
import com.scenecue.domain.continuity.ShotVisualFingerprint
import com.scenecue.domain.director.MicroCueArbitrator
import com.scenecue.domain.engine.DirectorEngine
import com.scenecue.domain.live.LiveFrame
import com.scenecue.platform.perception.MlKitSubjectDetector
import com.scenecue.platform.sensor.ImuSensorController
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.ObservedSubject2D
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates on-device fast perception: ML Kit subject detection, IMU attitude sampling,
 * tap-to-select subject tracking, 2D composition rules, cross-shot continuity checks,
 * and One-Best-Action micro-cue arbitration.
 */
internal class PerceptionController(
    context: Context,
    private val engine: DirectorEngine,
    private val ui: MutableStateFlow<LiveUiState>,
    private val scope: CoroutineScope,
    private val getLastAcceptedFingerprint: () -> ShotVisualFingerprint?,
    private val onPerceptionUpdated: () -> Unit
) {
    private val subjectDetector = MlKitSubjectDetector()
    private val imuSensor = ImuSensorController(context)
    private val detectionInFlight = AtomicBoolean(false)

    @Volatile
    var selectedSubjectId: String? = null
        private set

    val latestImu: ImuAttitude?
        get() = imuSensor.latest

    fun startSensors() {
        runCatching { imuSensor.start() }
    }

    fun setDisplayRotation(rotation: Int) {
        runCatching { imuSensor.setDisplayRotation(rotation) }
    }

    fun clearSelection() {
        selectedSubjectId = null
    }

    fun selectSubjectAt(normalizedX: Float, normalizedY: Float): Boolean {
        val current = ui.value
        val hit = current.subjects2D.firstOrNull { subject ->
            normalizedX in subject.box.left..subject.box.right &&
                normalizedY in subject.box.top..subject.box.bottom
        } ?: return false
        selectedSubjectId = hit.subjectId
        val updated = applySelection(current.subjects2D, selectedSubjectId)
        val composition = CompositionEvaluator.evaluate(updated, imuSensor.latest ?: current.imuAttitude)
        ui.update {
            it.copy(
                subjects2D = updated,
                selectedSubjectId = selectedSubjectId,
                composition = composition,
                imuAttitude = imuSensor.latest ?: it.imuAttitude
            )
        }
        return true
    }

    fun launchPerception(frame: LiveFrame) {
        if (!detectionInFlight.compareAndSet(false, true)) return
        scope.launch(Dispatchers.Default) {
            try {
                val detected = subjectDetector.detect(frame.jpeg)
                val imu = imuSensor.latest
                val merged = applySelection(detected, selectedSubjectId)
                val composition = CompositionEvaluator.evaluate(merged, imu)
                val snapshot = ui.value
                val currentShot = snapshot.currentShot?.shot
                val continuity = if (currentShot != null) {
                    ContinuityGuard.evaluate(
                        previous = getLastAcceptedFingerprint(),
                        currentShotId = currentShot.id,
                        currentShotType = currentShot.shotType,
                        currentMetrics = snapshot.localMetrics,
                        currentComposition = composition,
                        currentImu = imu
                    )
                } else {
                    null
                }
                val microCue = MicroCueArbitrator.selectBestCue(
                    spatial = snapshot.spatialGuidance,
                    continuity = continuity,
                    composition = composition,
                    vlmAdvice = snapshot.director.liveAnalysis?.directorDecision?.instruction
                )
                withContext(Dispatchers.Main) {
                    ui.update {
                        it.copy(
                            subjects2D = merged,
                            composition = composition,
                            imuAttitude = imu,
                            selectedSubjectId = selectedSubjectId,
                            continuityReport = continuity,
                            microCue = microCue
                        )
                    }
                    onPerceptionUpdated()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            } finally {
                detectionInFlight.set(false)
            }
        }
    }

    fun close() {
        runCatching { imuSensor.stop() }
        runCatching { subjectDetector.close() }
    }

    private fun applySelection(
        subjects: List<ObservedSubject2D>,
        selectedId: String?
    ): List<ObservedSubject2D> = subjects.map { subject ->
        subject.copy(isUserSelected = selectedId != null && subject.subjectId == selectedId)
    }
}
