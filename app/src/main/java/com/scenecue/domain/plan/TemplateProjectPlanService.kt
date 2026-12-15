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
 */
class TemplateProjectPlanService(
    private val now: () -> Long = System::currentTimeMillis
) : ProjectPlanService {

    override suspend fun createPlan(intent: CreativeIntent): Project {
        val timestamp = now()
        val projectId = newId("project")
        val sceneId = newId("scene")
        val subjectId = newId("subject")
        val duration = intent.targetDurationSec ?: 30

        return Project(
            id = projectId,
            title = "校园舞台短片",
            brief = intent.text,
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
    }

    override suspend fun revisePlan(project: Project, instruction: String): PlanRevision {
        val updated = project.copy(
            brief = instruction,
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
        framing: FramingSpec = FramingSpec()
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
            durationRange = DurationRange(minDurationMs, maxDurationMs)
        )
    }

    private fun newId(prefix: String): String = "$prefix-${UUID.randomUUID()}"
}
