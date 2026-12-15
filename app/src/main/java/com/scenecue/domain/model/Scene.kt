package com.scenecue.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class Scene(
    val id: String,
    val projectId: String,
    val order: Int,
    val title: String,
    val narrativeRole: String? = null,
    val description: String? = null,
    val locationHint: String? = null,
    val timeOfDay: String? = null,
    val participantSubjectIds: List<String> = emptyList(),
    val continuity: SceneContinuity = SceneContinuity(),
    val shots: List<Shot> = emptyList()
)

@Serializable
data class SceneContinuity(
    val notes: String? = null,
    val keepParticipantContinuity: Boolean? = null
)
