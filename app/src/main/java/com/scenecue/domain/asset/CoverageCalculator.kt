package com.scenecue.domain.asset

import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.CoverageStatus
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.SceneCoverage
import com.scenecue.domain.model.ShotOverride
import com.scenecue.domain.model.ShotOverrideStatus
import com.scenecue.domain.model.ShotProgress
import com.scenecue.domain.model.Take
import com.scenecue.domain.model.TakeStatus

/**
 * Pure derivation of ShotProgress / CoverageReport from the plan, takes and persisted
 * ShotOverride records. It has no storage dependency and is fully unit-testable.
 */
object CoverageCalculator {

    fun compute(
        project: Project,
        takes: List<Take>,
        overrides: List<ShotOverride> = emptyList(),
        generatedAt: Long,
        inProgressShotId: String? = null
    ): CoverageReport {
        val currentOverrides = overrides
            .filter { it.projectId == project.id && it.planVersion == project.planVersion }
            .groupBy { it.shotId }
            .mapValues { (_, values) -> values.maxByOrNull { it.updatedAt } }

        val sceneCoverages = project.scenes.sortedBy { it.order }.map { scene ->
            val shotProgress = scene.shots.sortedBy { it.order }.map { shot ->
                val allShotTakes = takes.filter { it.shotId == shot.id }
                val currentTakes = allShotTakes.filter { it.planVersion == project.planVersion }
                val staleTakes = allShotTakes.filter { it.planVersion != project.planVersion }
                val accepted = currentTakes.filter { it.status == TakeStatus.ACCEPTED }
                val pending = currentTakes.filter { it.status == TakeStatus.PENDING_REVIEW }
                val needsRetake = currentTakes.any {
                    it.status == TakeStatus.NEEDS_RETAKE || it.status == TakeStatus.REJECTED
                }
                val skipped = currentOverrides[shot.id]?.status == ShotOverrideStatus.SKIPPED

                val status = when {
                    accepted.isNotEmpty() -> CoverageStatus.COVERED
                    inProgressShotId == shot.id -> CoverageStatus.IN_PROGRESS
                    skipped -> CoverageStatus.SKIPPED
                    pending.isNotEmpty() -> CoverageStatus.PENDING_REVIEW
                    needsRetake -> CoverageStatus.NEEDS_RETAKE
                    staleTakes.isNotEmpty() -> CoverageStatus.PENDING_REVIEW
                    shot.required -> CoverageStatus.NOT_STARTED
                    else -> CoverageStatus.OPTIONAL_UNCOVERED
                }

                ShotProgress(
                    shotId = shot.id,
                    sceneId = scene.id,
                    required = shot.required,
                    status = status,
                    takeIds = allShotTakes.map { it.id },
                    acceptedTakeIds = accepted.map { it.id },
                    staleTakeIds = staleTakes.map { it.id },
                    updatedAt = generatedAt
                )
            }

            SceneCoverage(
                sceneId = scene.id,
                requiredTotal = scene.shots.count { it.required },
                requiredCovered = shotProgress.count { it.required && it.status == CoverageStatus.COVERED },
                optionalTotal = scene.shots.count { !it.required },
                optionalCovered = shotProgress.count { !it.required && it.status == CoverageStatus.COVERED },
                shots = shotProgress
            )
        }

        val requiredShots = project.scenes.flatMap { it.shots }.filter { it.required }
        val optionalShots = project.scenes.flatMap { it.shots }.filter { !it.required }
        val requiredCovered = sceneCoverages.sumOf { it.requiredCovered }
        val optionalCovered = sceneCoverages.sumOf { it.optionalCovered }
        val allProgress = sceneCoverages.flatMap { it.shots }

        return CoverageReport(
            projectId = project.id,
            planVersion = project.planVersion,
            generatedAt = generatedAt,
            requiredTotal = requiredShots.size,
            requiredCovered = requiredCovered,
            optionalTotal = optionalShots.size,
            optionalCovered = optionalCovered,
            scenes = sceneCoverages,
            missingRequiredShotIds = requiredShots
                .filter { shot -> allProgress.first { it.shotId == shot.id }.status != CoverageStatus.COVERED }
                .map { it.id },
            missingOptionalShotIds = optionalShots
                .filter { shot ->
                    val status = allProgress.first { it.shotId == shot.id }.status
                    status != CoverageStatus.COVERED && status != CoverageStatus.SKIPPED
                }
                .map { it.id },
            staleTakeIds = takes
                .filter { it.planVersion != project.planVersion }
                .map { it.id }
        )
    }
}
