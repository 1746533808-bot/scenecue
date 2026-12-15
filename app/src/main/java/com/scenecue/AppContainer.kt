package com.scenecue

import android.content.Context
import com.scenecue.data.local.JsonProjectStore
import com.scenecue.data.local.ProjectStore
import com.scenecue.domain.plan.ProjectPlanService
import com.scenecue.domain.plan.TemplateProjectPlanService

/**
 * G0 manual dependency container. Keep it deliberately small: no Hilt/Dagger yet.
 * Modules depend on interfaces from the domain layer, never on this container.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val projectStore: ProjectStore = JsonProjectStore(appContext.filesDir)
    val projectPlanService: ProjectPlanService = TemplateProjectPlanService()
}
