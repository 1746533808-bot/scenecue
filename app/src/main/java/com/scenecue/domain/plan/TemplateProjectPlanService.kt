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
import com.scenecue.domain.model.Subject
import com.scenecue.domain.model.SubjectKind
import java.util.UUID

/**
 * G0/G1 deterministic plan generator. It gives the product a real schema-conformant plan
 * while the LLM-backed ProjectPlanService is still under evaluation. The UI must label it
 * as a template/offline plan, not pretend it is model output.
 *
 * Stage/performance tasks get the stage-shot template; other tasks get a generic
 * scene template driven by the user's task text so the AI does not force a singer/stage
 * interpretation onto unrelated scenes (e.g. shooting a playground through a window).
 */
class TemplateProjectPlanService(
    private val now: () -> Long = System::currentTimeMillis
) : ProjectPlanService {

    override suspend fun createPlan(intent: CreativeIntent): Project {
        val taskText = intent.text.trim().ifBlank { "随手记录一段场景" }
        val timestamp = now()
        val projectId = newId("project")
        val sceneId = newId("scene")
        val subjectId = newId("subject")
        val duration = intent.targetDurationSec ?: 30
        val stageTask = STAGE_KEYWORDS.any { taskText.contains(it) }

        return if (stageTask) {
            stagePlan(projectId, sceneId, subjectId, taskText, duration, timestamp)
        } else {
            genericPlan(projectId, sceneId, taskText, duration, timestamp)
        }
    }

    private fun stagePlan(
        projectId: String,
        sceneId: String,
        subjectId: String,
        taskText: String,
        duration: Int,
        timestamp: Long
    ): Project = Project(
        id = projectId,
        title = "校园舞台短片",
        brief = taskText,
        goal = "校园演出短片",
        style = "自然、纪实",
        targetDurationSec = duration,
        subjects = listOf(
            Subject(
                id = subjectId,
                projectId = projectId,
                name = "主唱",
                kind = SubjectKind.PERSON
            )
        ),
        scenes = listOf(
            Scene(
                id = sceneId,
                projectId = projectId,
                order = 1,
                title = "舞台演出",
                narrativeRole = "开场与主体",
                shots = listOf(
                    shot(
                        projectId = projectId,
                        sceneId = sceneId,
                        order = 1,
                        title = "舞台全景",
                        required = true,
                        priority = 0.8f,
                        subjectId = subjectId,
                        type = ShotType.WIDE,
                        angle = ShotAngle.EYE_LEVEL,
                        minDurationMs = 3_000,
                        maxDurationMs = 6_000
                    ),
                    shot(
                        projectId = projectId,
                        sceneId = sceneId,
                        order = 2,
                        title = "主唱中景",
                        required = true,
                        priority = 0.9f,
                        subjectId = subjectId,
                        type = ShotType.MEDIUM,
                        angle = ShotAngle.EYE_LEVEL,
                        minDurationMs = 3_000,
                        maxDurationMs = 5_000,
                        framing = FramingSpec(
                            subjectFrameRatioMin = 0.2f,
                            subjectFrameRatioMax = 0.5f,
                            ruleOfThirds = true
                        )
                    ),
                    shot(
                        projectId = projectId,
                        sceneId = sceneId,
                        order = 3,
                        title = "主唱特写",
                        required = true,
                        priority = 0.7f,
                        subjectId = subjectId,
                        type = ShotType.CLOSE_UP,
                        angle = ShotAngle.LOW_ANGLE,
                        minDurationMs = 2_000,
                        maxDurationMs = 4_000
                    ),
                    shot(
                        projectId = projectId,
                        sceneId = sceneId,
                        order = 4,
                        title = "观众/灯光 B-roll",
                        required = false,
                        priority = 0.4f,
                        subjectId = null,
                        type = ShotType.DETAIL,
                        angle = ShotAngle.EYE_LEVEL,
                        minDurationMs = 1_500,
                        maxDurationMs = 3_000
                    )
                )
            )
        ),
        planVersion = 1,
        status = ProjectStatus.DRAFT,
        createdAt = timestamp,
        updatedAt = timestamp
    )

    private fun genericPlan(
        projectId: String,
        sceneId: String,
        taskText: String,
        duration: Int,
        timestamp: Long
    ): Project {
        val contextRequirement = "按用户拍摄任务取景：${taskText.take(60)}"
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
                    shots = listOf(
                        shot(
                            projectId = projectId,
                            sceneId = sceneId,
                            order = 1,
                            title = "全景",
                            required = true,
                            priority = 0.8f,
                            subjectId = null,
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
                            subjectId = null,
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
                            subjectId = null,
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
                            subjectId = null,
                            type = ShotType.DETAIL,
                            angle = ShotAngle.EYE_LEVEL,
                            minDurationMs = 1_500,
                            maxDurationMs = 3_000,
                            requirements = listOf("补充环境/氛围细节")
                        )
                    )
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
            title = if (project.subjects.isEmpty() && text.isNotBlank()) text.take(24) else project.title,
            goal = if (project.subjects.isEmpty() && text.isNotBlank()) "按任务描述记录当前场景" else project.goal,
            brief = instruction,
            scenes = project.scenes.map { scene ->
                if (project.subjects.isEmpty()) {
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
                } else {
                    scene
                }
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
        subjectId: String?,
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
            targetSubjectIds = listOfNotNull(subjectId),
            shotType = type,
            angle = angle,
            framing = framing,
            durationRange = DurationRange(minDurationMs, maxDurationMs),
            requirements = requirements
        )
    }

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"

    companion object {
        private val STAGE_KEYWORDS = listOf("舞台", "演出", "主唱", "校园歌手", "演唱会")
    }
}
