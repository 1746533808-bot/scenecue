package com.scenecue.domain.plan

import com.scenecue.domain.model.CreativeIntent
import com.scenecue.domain.model.PlanRevision
import com.scenecue.domain.model.Project

interface ProjectPlanService {
    /** Turn a creative intent into an editable project plan. */
    suspend fun createPlan(intent: CreativeIntent): Project

    /** Apply a user instruction to a plan and produce a new planVersion. */
    suspend fun revisePlan(project: Project, instruction: String): PlanRevision
}
