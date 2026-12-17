package com.scenecue.domain.plan

import com.scenecue.domain.model.Project
import com.scenecue.domain.model.Scene
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.ShotType
import java.util.UUID

object PlanEditor {

    fun updateMeta(
        project: Project,
        title: String = project.title,
        brief: String = project.brief,
        goal: String = project.goal,
        now: Long = System.currentTimeMillis()
    ): Project {
        val newTitle = title.trim().ifBlank { project.title }
        val newBrief = brief.trim().ifBlank { project.brief }
        val newGoal = goal.trim().ifBlank { project.goal }
        if (newTitle == project.title && newBrief == project.brief && newGoal == project.goal) {
            return project
        }
        return bumped(project.copy(title = newTitle, brief = newBrief, goal = newGoal), now)
    }

    fun updateShot(
        project: Project,
        shotId: String,
        title: String,
        purpose: String?,
        requirements: List<String>,
        required: Boolean,
        now: Long = System.currentTimeMillis()
    ): Project {
        val newTitle = title.trim().ifBlank { "未命名镜头" }
        val newPurpose = purpose?.trim()?.takeIf { it.isNotEmpty() }
        val newRequirements = requirements.map { it.trim() }.filter { it.isNotEmpty() }
        var changed = false
        val scenes = project.scenes.map { scene ->
            val shots = scene.shots.map { shot ->
                if (shot.id != shotId) return@map shot
                if (shot.title == newTitle && shot.purpose == newPurpose &&
                    shot.requirements == newRequirements && shot.required == required
                ) {
                    return@map shot
                }
                changed = true
                shot.copy(
                    title = newTitle,
                    purpose = newPurpose,
                    requirements = newRequirements,
                    required = required
                )
            }
            if (changed) scene.copy(shots = shots) else scene
        }
        return if (changed) bumped(project.copy(scenes = scenes), now) else project
    }

    fun addShot(
        project: Project,
        sceneId: String? = null,
        afterShotId: String? = null,
        title: String = "新镜头",
        now: Long = System.currentTimeMillis()
    ): Project {
        val targetScene = project.scenes.firstOrNull { it.id == sceneId }
            ?: project.scenes.firstOrNull()
            ?: Scene(
                id = "scene-${UUID.randomUUID()}",
                projectId = project.id,
                order = 1,
                title = "当前拍摄场景"
            )
        val sceneIdFinal = targetScene.id
        val newShot = Shot(
            id = "shot-${UUID.randomUUID()}",
            sceneId = sceneIdFinal,
            order = targetScene.shots.size + 1,
            title = title.trim().ifBlank { "新镜头" },
            mediaType = ShotMediaType.VIDEO,
            required = true,
            priority = 0.5f,
            shotType = ShotType.MEDIUM,
            angle = ShotAngle.EYE_LEVEL,
            durationRange = com.scenecue.domain.model.DurationRange(3_000L, 5_000L)
        )
        val updatedScene = run {
            val mutable = targetScene.shots.toMutableList()
            val afterIndex = if (afterShotId != null) {
                mutable.indexOfFirst { it.id == afterShotId }
            } else {
                -1
            }
            if (afterIndex >= 0) mutable.add(afterIndex + 1, newShot) else mutable.add(newShot)
            targetScene.copy(shots = reindexShots(mutable))
        }
        val scenes = if (project.scenes.any { it.id == sceneIdFinal }) {
            project.scenes.map { if (it.id == sceneIdFinal) updatedScene else it }
        } else {
            project.scenes + updatedScene
        }
        return bumped(project.copy(scenes = reindexScenes(scenes)), now)
    }

    fun deleteShot(
        project: Project,
        shotId: String,
        now: Long = System.currentTimeMillis()
    ): Project {
        val totalShots = project.scenes.sumOf { it.shots.size }
        if (totalShots <= 1) return project
        var removed = false
        val scenes = project.scenes.map { scene ->
            val filtered = scene.shots.filterNot { it.id == shotId }
            if (filtered.size != scene.shots.size) {
                removed = true
                scene.copy(shots = reindexShots(filtered))
            } else {
                scene
            }
        }
        return if (removed) bumped(project.copy(scenes = scenes), now) else project
    }

    fun moveShot(
        project: Project,
        shotId: String,
        delta: Int,
        now: Long = System.currentTimeMillis()
    ): Project {
        if (delta == 0) return project
        val scene = project.scenes.firstOrNull { scene -> scene.shots.any { it.id == shotId } }
            ?: return project
        val shots = scene.shots.sortedBy { it.order }.toMutableList()
        val index = shots.indexOfFirst { it.id == shotId }
        if (index < 0) return project
        val targetIndex = (index + delta).coerceIn(0, shots.lastIndex)
        if (targetIndex == index) return project
        val moved = shots.removeAt(index)
        shots.add(targetIndex, moved)
        val updatedScene = scene.copy(shots = reindexShots(shots))
        val scenes = project.scenes.map { if (it.id == scene.id) updatedScene else it }
        return bumped(project.copy(scenes = scenes), now)
    }

    fun renameProject(
        project: Project,
        newTitle: String,
        now: Long = System.currentTimeMillis()
    ): Project {
        val title = newTitle.trim()
        if (title.isEmpty() || title == project.title) return project
        return project.copy(title = title, updatedAt = now)
    }

    fun touch(project: Project, now: Long = System.currentTimeMillis()): Project =
        project.copy(updatedAt = now)

    private fun bumped(project: Project, now: Long): Project =
        project.copy(planVersion = project.planVersion + 1, updatedAt = now)

    private fun reindexShots(shots: List<Shot>): List<Shot> =
        shots.mapIndexed { index, shot -> shot.copy(order = index + 1) }

    private fun reindexScenes(scenes: List<Scene>): List<Scene> =
        scenes.sortedBy { it.order }.mapIndexed { index, scene -> scene.copy(order = index + 1) }
}
