package com.scenecue.domain.plan

import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.model.DurationRange
import com.scenecue.domain.model.FramingSpec
import com.scenecue.domain.model.PlanRevision
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.ProjectStatus
import com.scenecue.domain.model.Scene
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.ShotType
import java.util.UUID

/**
 * Deterministic fallback plan generator used when no real model is configured or the model
 * call fails. It never assumes a stage/singer scene: it derives a neutral 1 Scene + 3
 * required + 1 optional Shot plan from the user's task text, and the UI labels it as fallback.
 * The real intent analysis is performed by SceneCuePlanService (LLM).
 */
class TemplateProjectPlanService(
    private val now: () -> Long = System::currentTimeMillis
) : ProjectPlanService {

    override suspend fun createPlan(intent: CreativeIntent): Project {
        val taskText = intent.text.trim().ifBlank { "随手记录一段场景" }
        val timestamp = now()
        val projectId = newId("project")
        val sceneId = newId("scene")
        val duration = intent.targetDurationSec ?: 30
        val contextRequirement = "按用户拍摄任务取景：${taskText.take(60)}"
        val shots = if (intent.projectType == "SINGLE_SHOT") {
            listOf(
                shot(
                    projectId = projectId,
                    sceneId = sceneId,
                    order = 1,
                    title = "主镜头",
                    required = true,
                    priority = 0.9f,
                    type = ShotType.MEDIUM,
                    angle = ShotAngle.EYE_LEVEL,
                    minDurationMs = 2_000,
                    maxDurationMs = 6_000,
                    framing = FramingSpec(
                        subjectFrameRatioMin = 0.2f,
                        subjectFrameRatioMax = 0.7f,
                        ruleOfThirds = true
                    ),
                    requirements = listOf(contextRequirement)
                )
            )
        } else {
            listOf(
                shot(
                    projectId = projectId,
                    sceneId = sceneId,
                    order = 1,
                    title = "全景",
                    required = true,
                    priority = 0.8f,
                    type = ShotType.WIDE,
                    angle = ShotAngle.EYE_LEVEL,
                    minDurationMs = 3_000,
                    maxDurationMs = 6_000,
                    requirements = listOf(contextRequirement, "交代环境与主体位置")
                ),
                shot(
                    projectId = projectId,
                    sceneId = sceneId,
                    order = 2,
                    title = "中景",
                    required = true,
                    priority = 0.9f,
                    type = ShotType.MEDIUM,
                    angle = ShotAngle.EYE_LEVEL,
                    minDurationMs = 3_000,
                    maxDurationMs = 5_000,
                    framing = FramingSpec(
                        subjectFrameRatioMin = 0.2f,
                        subjectFrameRatioMax = 0.5f,
                        ruleOfThirds = true
                    ),
                    requirements = listOf(contextRequirement, "主体清晰、构图平衡")
                ),
                shot(
                    projectId = projectId,
                    sceneId = sceneId,
                    order = 3,
                    title = "特写",
                    required = true,
                    priority = 0.7f,
                    type = ShotType.CLOSE_UP,
                    angle = ShotAngle.EYE_LEVEL,
                    minDurationMs = 2_000,
                    maxDurationMs = 4_000,
                    requirements = listOf(contextRequirement, "突出主要细节、对焦清晰")
                ),
                shot(
                    projectId = projectId,
                    sceneId = sceneId,
                    order = 4,
                    title = "环境细节 B-roll",
                    required = false,
                    priority = 0.4f,
                    type = ShotType.DETAIL,
                    angle = ShotAngle.EYE_LEVEL,
                    minDurationMs = 1_500,
                    maxDurationMs = 3_000,
                    requirements = listOf("补充环境/氛围细节")
                )
            )
        }

        return Project(
            id = projectId,
            title = taskText.take(24),
            brief = taskText,
            goal = "按任务描述记录当前场景",
            style = null,
            targetDurationSec = duration,
            subjects = emptyList(),
            scenes = listOf(
                Scene(
                    id = sceneId,
                    projectId = projectId,
                    order = 1,
                    title = "当前拍摄场景",
                    narrativeRole = "现场记录",
                    description = taskText,
                    shots = shots
                )
            ),
            planVersion = 1,
            status = ProjectStatus.DRAFT,
            createdAt = timestamp,
            updatedAt = timestamp
        )
    }

    override suspend fun revisePlan(project: Project, instruction: String): PlanRevision {
        val text = instruction.trim()
        val updated = project.copy(
            title = if (text.isNotBlank()) text.take(24) else project.title,
            goal = "按任务描述记录当前场景",
            brief = instruction,
            scenes = project.scenes.map { scene ->
                val updatedShots = scene.shots.map { shot ->
                    shot.copy(
                        requirements = shot.requirements.map { req ->
                            if (req.startsWith("按用户拍摄任务取景：")) {
                                "按用户拍摄任务取景：${text.take(60)}"
                            } else {
                                req
                            }
                        }
                    )
                }
                scene.copy(description = instruction, shots = updatedShots)
            },
            planVersion = project.planVersion + 1,
            updatedAt = now()
        )
        return PlanRevision(
            project = updated,
            changeSummary = listOf("brief updated by template revision; planVersion=${updated.planVersion}")
        )
    }

    private fun shot(
        projectId: String,
        sceneId: String,
        order: Int,
        title: String,
        required: Boolean,
        priority: Float,
        type: ShotType,
        angle: ShotAngle,
        minDurationMs: Long,
        maxDurationMs: Long,
        framing: FramingSpec = FramingSpec(),
        requirements: List<String> = emptyList()
    ): Shot {
        require(projectId.isNotBlank()) { "projectId required" }
        return Shot(
            id = newId("shot"),
            sceneId = sceneId,
            order = order,
            title = title,
            mediaType = ShotMediaType.VIDEO,
            required = required,
            priority = priority,
            targetSubjectIds = emptyList(),
            shotType = type,
            angle = angle,
            framing = framing,
            durationRange = DurationRange(minDurationMs, maxDurationMs),
            requirements = requirements
        )
    }

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
}
