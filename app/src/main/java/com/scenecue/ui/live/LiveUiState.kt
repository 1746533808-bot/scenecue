package com.scenecue.ui.live

import com.scenecue.data.live.LiveSettings
import com.scenecue.domain.dialogue.DialogueTurn
import com.scenecue.domain.engine.DirectorState
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.Project
import com.scenecue.domain.interaction.InputInteraction
import com.scenecue.domain.perception.LocalFrameMetrics
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.Take

data class ShotItem(
    val sceneId: String,
    val sceneTitle: String,
    val shot: Shot,
    val subjectNames: List<String>
)

data class LiveUiState(
    val taskText: String = "拍一段 30 秒校园演出短片，突出主唱和现场氛围",
    val generatingPlan: Boolean = false,
    val project: Project? = null,
    val shots: List<ShotItem> = emptyList(),
    val currentShot: ShotItem? = null,
    val director: DirectorState = DirectorState(),
    val liveRunning: Boolean = false,
    val previewFrame: LiveFrame? = null,
    val analysisFrame: LiveFrame? = null,
    val localMetrics: LocalFrameMetrics? = null,
    val activeProviderIsMock: Boolean = true,
    val activeProviderLabel: String = "离线模拟（Mock）",
    val settings: LiveSettings = LiveSettings(),
    val showSettings: Boolean = false,
    val statusMessage: String? = null,
    val errorMessage: String? = null,
    val dialogueTurns: List<DialogueTurn> = emptyList(),
    val dialogueInput: String = "",
    val dialogueSending: Boolean = false,
    val dialogueProviderIsMock: Boolean = true,
    val dialogueError: String? = null,
    val speechInputAvailable: Boolean = false,
    val interaction: InputInteraction = InputInteraction(),
    val voiceRecognitionText: String? = null,
    val cameraReady: Boolean = false,
    val audioPermissionGranted: Boolean = false,
    val captureRecording: Boolean = false,
    val recordingStartedAtMs: Long? = null,
    val reviewTake: Take? = null,
    val reviewVideoPath: String? = null,
    val takes: List<Take> = emptyList(),
    val coverage: CoverageReport? = null,
    val captureError: String? = null,
    val apiTesting: Boolean = false,
    val apiTestMessage: String? = null,
    val planSourceLabel: String? = null
)

fun Project.toShotItems(): List<ShotItem> =
    scenes.sortedBy { it.order }.flatMap { scene ->
        scene.shots.sortedBy { it.order }.map { shot ->
            ShotItem(
                sceneId = scene.id,
                sceneTitle = scene.title,
                shot = shot,
                subjectNames = shot.targetSubjectIds.mapNotNull { id ->
                    subjects.firstOrNull { it.id == id }?.name
                }
            )
        }
    }
