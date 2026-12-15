package com.scenecue

import com.scenecue.domain.asset.CoverageCalculator
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.Scene
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.ShotOverride
import com.scenecue.domain.model.ShotOverrideStatus
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.Subject
import com.scenecue.domain.model.SubjectKind
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus

object TestFixtures {
    const val PROJECT_ID = "project-demo-001"
    const val SCENE_ID = "scene-stage"
    const val WIDE_ID = "shot-wide"
    const val MEDIUM_ID = "shot-medium"
    const val CLOSE_ID = "shot-close"
    const val OPTIONAL_ID = "shot-broll"

    fun project(planVersion: Int = 1): Project = Project(
        id = PROJECT_ID,
        title = "校园舞台短片",
        brief = "拍一段 30 秒校园演出短片，突出主唱和现场氛围",
        goal = "舞台演出短片",
        style = "自然、纪实",
        targetDurationSec = 30,
        subjects = listOf(
            Subject(
                id = "subject-singer",
                projectId = PROJECT_ID,
                name = "主唱",
                kind = SubjectKind.PERSON
            )
        ),
        scenes = listOf(
            Scene(
                id = SCENE_ID,
                projectId = PROJECT_ID,
                order = 1,
                title = "舞台演出",
                narrativeRole = "开场与主体",
                shots = listOf(
                    shot(WIDE_ID, 1, required = true, type = ShotType.WIDE, title = "舞台全景"),
                    shot(MEDIUM_ID, 2, required = true, type = ShotType.MEDIUM, title = "主唱中景"),
                    shot(CLOSE_ID, 3, required = true, type = ShotType.CLOSE_UP, title = "主唱特写"),
                    shot(OPTIONAL_ID, 4, required = false, type = ShotType.DETAIL, title = "观众/灯光 B-roll")
                )
            )
        ),
        planVersion = planVersion,
        createdAt = 1_765_800_000_000,
        updatedAt = 1_765_800_000_000
    )

    fun take(
        id: String,
        shotId: String,
        status: TakeStatus = TakeStatus.PENDING_REVIEW,
        planVersion: Int = 1,
        recordedAt: Long = 2_000L
    ): Take = Take(
        id = id,
        projectId = PROJECT_ID,
        sceneId = SCENE_ID,
        shotId = shotId,
        planVersion = planVersion,
        assetUri = "projects/$PROJECT_ID/media/$id.mp4",
        mediaType = ShotMediaType.VIDEO,
        durationMs = 4_000,
        recordedAt = recordedAt,
        status = status
    )

    fun skipOverride(
        shotId: String,
        planVersion: Int = 1,
        updatedAt: Long = 3_000L
    ): ShotOverride = ShotOverride(
        projectId = PROJECT_ID,
        sceneId = SCENE_ID,
        shotId = shotId,
        planVersion = planVersion,
        status = ShotOverrideStatus.SKIPPED,
        updatedAt = updatedAt
    )

    fun coverage(
        project: Project = project(),
        takes: List<Take> = emptyList(),
        overrides: List<ShotOverride> = emptyList(),
        inProgressShotId: String? = null
    ): CoverageReport = CoverageCalculator.compute(
        project = project,
        takes = takes,
        overrides = overrides,
        generatedAt = 5_000L,
        inProgressShotId = inProgressShotId
    )

    private fun shot(
        id: String,
        order: Int,
        required: Boolean,
        type: ShotType,
        title: String
    ): Shot = Shot(
        id = id,
        sceneId = SCENE_ID,
        order = order,
        title = title,
        required = required,
        priority = if (required) 0.8f else 0.4f,
        targetSubjectIds = listOf("subject-singer"),
        shotType = type,
        angle = ShotAngle.EYE_LEVEL,
        durationRange = com.scenecue.domain.model.DurationRange(2_000, 6_000)
    )
}
