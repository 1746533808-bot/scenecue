package com.scenecue.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class CreativeIntent(
    val text: String,
    val projectType: String? = null,
    val targetDurationSec: Int? = null,
    val references: List<String> = emptyList()
)

@Serializable
data class PlanRevision(
    val project: Project,
    val changeSummary: List<String>
)
