package com.scenecue.ui.live

import com.scenecue.data.live.LiveSettings
import com.scenecue.domain.dialogue.DialogueTurn
import com.scenecue.domain.engine.DirectorState
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.ProjectSummary
import com.scenecue.domain.interaction.InputInteraction
import com.scenecue.domain.perception.LocalFrameMetrics
import com.scenecue.domain.composition.CompositionResult
import com.scenecue.domain.continuity.ContinuityReport
import com.scenecue.domain.director.MicroCue
import com.scenecue.domain.edit.RoughCutTimeline
import com.scenecue.domain.edit.StoryGapSuggestion
import com.scenecue.domain.rhythm.BeatSyncState
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.Take
import com.scenecue.platform.camera.CameraControlState
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.SpatialGuidanceState
import com.scenecue.spatial.contract.VirtualPreviewPacket

data class ShotItem(
    val sceneId: String,
    val sceneTitle: String,
    val shot: Shot,
    val subjectNames: List<String>
)

data class LiveUiState(
    val taskText: String = "拍一段记录当前场景的短片",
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
    val directorAdvice: String? = null,
    val horizonAdvice: String? = null,
    val spatialPositionPending: Boolean = false,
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
    val planSourceLabel: String? = null,
    val cameraControls: CameraControlState = CameraControlState(),
    val exportMessage: String? = null,
    val subjects2D: List<ObservedSubject2D> = emptyList(),
    val composition: CompositionResult? = null,
    val imuAttitude: ImuAttitude? = null,
    val selectedSubjectId: String? = null,
    val projects: List<ProjectSummary> = emptyList(),
    val referenceImages: List<String> = emptyList(),
    val singleShotMode: Boolean = false,
    val spatialGuidance: SpatialGuidanceState = SpatialGuidanceState(),
    val continuityReport: ContinuityReport? = null,
    val microCue: MicroCue? = null,
    val roughCutTimeline: RoughCutTimeline? = null,
    val storyGaps: List<StoryGapSuggestion> = emptyList(),
    val roughCutBusy: Boolean = false,
    val roughCutMessage: String? = null,
    val lastRoughCutPath: String? = null,
    val roughCutBgmUri: String? = null,
    val roughCutBgmLabel: String? = null,
    val beatSync: BeatSyncState = BeatSyncState(),
    val virtualPreviewPacket: VirtualPreviewPacket? = null,
    val rerankingPreviews: Boolean = false,
    val virtualPreviewRerankReason: String? = null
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
