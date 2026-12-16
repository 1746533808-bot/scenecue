package com.scenecue.domain.plan

import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.model.PlanRevision
import com.scenecue.domain.model.Project

enum class PlanSource { AI_GENERATED, TEMPLATE_FALLBACK }

data class PlanCreationOutcome(
    val project: Project,
    val source: PlanSource = PlanSource.TEMPLATE_FALLBACK,
    val notice: String? = null
)

interface ProjectPlanService {
    /** Turn a creative intent into an editable project plan. */
    suspend fun createPlan(intent: CreativeIntent): Project

    /** Apply a user instruction to a plan and produce a new planVersion. */
    suspend fun revisePlan(project: Project, instruction: String): PlanRevision

    /**
     * Same as createPlan but also reports whether the plan came from a real model or the
     * deterministic fallback, so the UI can label it honestly.
     */
    suspend fun createPlanOutcome(intent: CreativeIntent): PlanCreationOutcome =
        PlanCreationOutcome(createPlan(intent), PlanSource.TEMPLATE_FALLBACK)
}
