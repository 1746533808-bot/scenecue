package com.scenecue.domain.model

import kotlinx.serialization.Serializable

@Serializable
data class ShotProgress(
    val shotId: String,
    val sceneId: String,
    val required: Boolean,
    val status: CoverageStatus,
    val takeIds: List<String> = emptyList(),
    val acceptedTakeIds: List<String> = emptyList(),
    val staleTakeIds: List<String> = emptyList(),
    val updatedAt: Long
)

@Serializable
data class ShotView(
    val shot: Shot,
    val progress: ShotProgress
)

@Serializable
data class CoverageReport(
    val projectId: String,
    val planVersion: Int,
    val generatedAt: Long,
    val requiredTotal: Int,
    val requiredCovered: Int,
    val optionalTotal: Int,
    val optionalCovered: Int,
    val scenes: List<SceneCoverage> = emptyList(),
    val missingRequiredShotIds: List<String> = emptyList(),
    val missingOptionalShotIds: List<String> = emptyList(),
    val staleTakeIds: List<String> = emptyList()
)

@Serializable
data class SceneCoverage(
    val sceneId: String,
    val requiredTotal: Int,
    val requiredCovered: Int,
    val optionalTotal: Int,
    val optionalCovered: Int,
    val shots: List<ShotProgress> = emptyList()
)

@Serializable
data class ShotOverride(
    val projectId: String,
    val sceneId: String,
    val shotId: String,
    val planVersion: Int,
    val status: ShotOverrideStatus,
    val reason: String? = null,
    val updatedAt: Long
)
