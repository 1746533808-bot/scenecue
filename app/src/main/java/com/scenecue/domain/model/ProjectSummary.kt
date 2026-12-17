package com.scenecue.domain.model

data class ProjectSummary(
    val id: String,
    val title: String,
    val brief: String,
    val planVersion: Int,
    val status: ProjectStatus,
    val updatedAt: Long,
    val shotCount: Int,
    val requiredShotCount: Int
)

fun Project.toSummary(): ProjectSummary {
    val shots = scenes.flatMap { it.shots }
    return ProjectSummary(
        id = id,
        title = title,
        brief = brief,
        planVersion = planVersion,
        status = status,
        updatedAt = updatedAt,
        shotCount = shots.size,
        requiredShotCount = shots.count { it.required }
    )
}
