package com.scenecue.ui.live

import android.net.Uri
import com.scenecue.AppContainer
import com.scenecue.data.local.ProjectStore
import com.scenecue.domain.edit.RoughCutPlanner
import com.scenecue.domain.edit.StoryGapSuggestion
import com.scenecue.domain.engine.DirectorEngine
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.Scene
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.Take
import com.scenecue.domain.plan.PlanEditor
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates plan-driven rough-cut timeline operations, BGM selection, MP4 assembly,
 * accepted-take export, gallery video import, and story-gap shot creation.
 */
internal class RoughCutWorkflowController(
    private val container: AppContainer,
    private val store: ProjectStore,
    private val engine: DirectorEngine,
    private val ui: MutableStateFlow<LiveUiState>,
    private val scope: CoroutineScope,
    private val computeCoverage: (Project, List<Take>) -> CoverageReport,
    private val refreshProjects: suspend () -> Unit,
    private val applyEditedProject: suspend (Project, String) -> Unit,
    private val onRetakeShot: (String) -> Unit
) {

    fun exportAcceptedTakes() {
        val project = ui.value.project ?: return
        val takes = ui.value.takes
        scope.launch {
            ui.update { it.copy(exportMessage = "正在导出已接受素材…") }
            try {
                val result = withContext(Dispatchers.IO) {
                    container.projectExporter.export(project, takes)
                }
                ui.update { it.copy(exportMessage = result.summary()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.update {
                    it.copy(exportMessage = "导出失败：${e.message ?: e::class.java.simpleName}")
                }
            }
        }
    }

    fun moveClip(clipId: String, delta: Int) {
        val project = ui.value.project ?: return
        val current = ui.value.roughCutTimeline ?: return
        val updated = RoughCutPlanner.moveClip(current, clipId, delta)
        ui.update {
            it.copy(
                roughCutTimeline = updated,
                storyGaps = RoughCutPlanner.analyzeStoryGaps(project, updated)
            )
        }
    }

    fun toggleClip(clipId: String, included: Boolean) {
        val project = ui.value.project ?: return
        val current = ui.value.roughCutTimeline ?: return
        val updated = RoughCutPlanner.setClipIncluded(current, clipId, included)
        ui.update {
            it.copy(
                roughCutTimeline = updated,
                storyGaps = RoughCutPlanner.analyzeStoryGaps(project, updated)
            )
        }
    }

    fun setBgm(uriString: String?) {
        val label = uriString?.let { str ->
            val uri = runCatching { Uri.parse(str) }.getOrNull()
            uri?.lastPathSegment?.substringAfterLast('/')?.take(28) ?: "已选配乐"
        }
        ui.update {
            it.copy(
                roughCutBgmUri = uriString,
                roughCutBgmLabel = label,
                roughCutMessage = if (label != null) "已选配乐：$label（合成粗剪时自动混入）" else "已清除配乐"
            )
        }
    }

    fun assembleRoughCut() {
        val project = ui.value.project ?: return
        val timeline = ui.value.roughCutTimeline
            ?: RoughCutPlanner.buildTimeline(project, ui.value.takes)
        val bgmUri = ui.value.roughCutBgmUri
        if (ui.value.roughCutBusy) return
        scope.launch {
            ui.update { it.copy(roughCutBusy = true, roughCutMessage = "正在按镜头计划合成粗剪成片…") }
            try {
                val result = withContext(Dispatchers.IO) {
                    container.roughCutAssembler.assemble(timeline, bgmContentUri = bgmUri)
                }
                ui.update {
                    it.copy(
                        roughCutBusy = false,
                        roughCutMessage = result.summary(),
                        lastRoughCutPath = if (result.success) result.outputPath else it.lastRoughCutPath
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.update {
                    it.copy(
                        roughCutBusy = false,
                        roughCutMessage = "粗剪合成失败：${e.message ?: e::class.java.simpleName}"
                    )
                }
            }
        }
    }

    fun importGalleryVideos(uris: List<String>) {
        if (uris.isEmpty()) return
        scope.launch {
            ui.update { it.copy(roughCutMessage = "正在从相册导入 ${uris.size} 段素材并分析叙事缺口…") }
            try {
                val existingProject = ui.value.project
                val now = System.currentTimeMillis()
                val baseProject = existingProject ?: Project(
                    id = "project-${UUID.randomUUID()}",
                    title = "相册素材补拍项目",
                    brief = "基于已有相册素材反推叙事缺口并补拍成片",
                    goal = "将导入素材与现场补拍镜头合成完整短片",
                    targetDurationSec = 25,
                    planVersion = 1,
                    createdAt = now,
                    updatedAt = now,
                    scenes = listOf(
                        Scene(
                            id = "scene-imported-1",
                            projectId = "",
                            order = 1,
                            title = "主场景",
                            shots = emptyList()
                        )
                    )
                ).let { p ->
                    p.copy(scenes = p.scenes.map { s -> s.copy(projectId = p.id) })
                }

                val targetScene = baseProject.scenes.first()
                val newShots = targetScene.shots.toMutableList()
                val importedTakes = mutableListOf<Take>()
                var importedCount = 0

                withContext(Dispatchers.IO) {
                    for (uriStr in uris) {
                        val imported = container.galleryImporter.importVideo(baseProject.id, uriStr) ?: continue
                        val shotId = "shot-imp-${UUID.randomUUID().toString().take(8)}"
                        newShots += Shot(
                            id = shotId,
                            sceneId = targetScene.id,
                            order = newShots.size + 1,
                            title = "导入：${imported.displayName.take(18)}",
                            mediaType = ShotMediaType.VIDEO,
                            required = true,
                            shotType = ShotType.MEDIUM,
                            angle = ShotAngle.EYE_LEVEL
                        )
                        importedTakes += container.galleryImporter.toAcceptedTake(
                            projectId = baseProject.id,
                            planVersion = baseProject.planVersion + if (existingProject != null) 1 else 0,
                            sceneId = targetScene.id,
                            shotId = shotId,
                            imported = imported,
                            nowMs = now + importedCount
                        )
                        importedCount += 1
                    }
                }

                if (importedCount == 0) {
                    ui.update { it.copy(roughCutMessage = "未能读取所选相册视频，请重试") }
                    return@launch
                }

                val updatedProject = baseProject.copy(
                    planVersion = baseProject.planVersion + if (existingProject != null) 1 else 0,
                    updatedAt = System.currentTimeMillis(),
                    scenes = baseProject.scenes.mapIndexed { idx, s ->
                        if (idx == 0) s.copy(shots = newShots) else s
                    }
                )
                val allTakes = ui.value.takes + importedTakes
                withContext(Dispatchers.IO) {
                    store.save(updatedProject)
                    store.saveSnapshot(updatedProject)
                    importedTakes.forEach { store.saveTake(it) }
                }

                val coverage = computeCoverage(updatedProject, allTakes)
                val timeline = RoughCutPlanner.buildTimeline(updatedProject, allTakes)
                val gaps = RoughCutPlanner.analyzeStoryGaps(updatedProject, timeline)
                val items = updatedProject.toShotItems()

                engine.bindPlan(updatedProject)
                engine.bindCoverage(coverage)
                if (existingProject == null) {
                    engine.startLive()
                }
                ui.update {
                    it.copy(
                        project = updatedProject,
                        shots = items,
                        currentShot = items.firstOrNull { s -> s.shot.id == engine.state.value.shotId } ?: items.lastOrNull(),
                        takes = allTakes,
                        coverage = coverage,
                        roughCutTimeline = timeline,
                        storyGaps = gaps,
                        planSourceLabel = if (existingProject == null) "相册素材导入计划" else it.planSourceLabel,
                        roughCutMessage = "已导入 $importedCount 段相册视频，检测到 ${gaps.size} 项叙事缺口"
                    )
                }
                refreshProjects()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.update {
                    it.copy(roughCutMessage = "导入失败：${e.message ?: e::class.java.simpleName}")
                }
            }
        }
    }

    fun addShotFromStoryGap(gap: StoryGapSuggestion) {
        val project = ui.value.project ?: return
        val currentShotId = ui.value.currentShot?.shot?.id
        val updatedBase = PlanEditor.addShot(
            project = project,
            afterShotId = currentShotId,
            title = gap.title
        )
        val addedShot = updatedBase.scenes.flatMap { it.shots }
            .firstOrNull { s -> project.scenes.flatMap { it.shots }.none { it.id == s.id } }
        val updated = if (addedShot != null) {
            updatedBase.copy(
                scenes = updatedBase.scenes.map { scene ->
                    scene.copy(
                        shots = scene.shots.map { shot ->
                            if (shot.id == addedShot.id) {
                                shot.copy(
                                    shotType = gap.recommendedShotType,
                                    purpose = gap.reason
                                )
                            } else {
                                shot
                            }
                        }
                    )
                }
            )
        } else {
            updatedBase
        }
        scope.launch {
            applyEditedProject(updated, "已追加补拍镜头：${gap.title}")
            addedShot?.let { onRetakeShot(it.id) }
        }
    }
}
