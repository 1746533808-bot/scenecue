package com.scenecue.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class Project(
    val id: String,
    val schemaVersion: String = "1.0",
    val title: String,
    val brief: String,
    val goal: String,
    val style: String? = null,
    val targetDurationSec: Int? = null,
    val audience: String? = null,
    val constraints: ProjectConstraints = ProjectConstraints(),
    val subjects: List<Subject> = emptyList(),
    val scenes: List<Scene> = emptyList(),
    val planVersion: Int = 1,
    val status: ProjectStatus = ProjectStatus.DRAFT,
    val createdAt: Long,
    val updatedAt: Long
)

@Serializable
data class ProjectConstraints(
    val locationHint: String? = null,
    val indoor: Boolean? = null,
    val maxParticipants: Int? = null,
    val equipmentNote: String? = null,
    val notes: String? = null
)

@Serializable
data class Subject(
    val id: String,
    val projectId: String,
    val name: String,
    val kind: SubjectKind,
    val description: String? = null,
    val referenceAssetIds: List<String> = emptyList()
)
