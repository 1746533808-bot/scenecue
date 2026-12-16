package com.scenecue

import android.content.Context
import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.LiveSettingsStore
import com.scenecue.data.live.MockLiveAnalysisProvider
import com.scenecue.data.live.OpenAiCompatibleLiveProvider
import com.scenecue.data.live.PrefsLiveSettingsStore
import com.scenecue.data.local.JsonProjectStore
import com.scenecue.data.local.ProjectStore
import com.scenecue.domain.engine.DirectorEngine
import com.scenecue.domain.live.LiveAnalysisCoordinator
import com.scenecue.domain.live.LiveAnalysisProvider
import com.scenecue.domain.live.LiveAnalysisSink
import com.scenecue.domain.plan.ProjectPlanService
import com.scenecue.domain.plan.TemplateProjectPlanService
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient

/**
 * Manual dependency container. Keep it deliberately small: no Hilt/Dagger yet.
 * Modules depend on interfaces from the domain layer, never on this container.
 */
class AppContainer(context: Context) {
    private val appContext = context.applicationContext
    val projectStore: ProjectStore = JsonProjectStore(appContext.filesDir)
    val projectPlanService: ProjectPlanService = TemplateProjectPlanService()
    val liveSettingsStore: LiveSettingsStore = PrefsLiveSettingsStore(appContext)
    val directorEngine: DirectorEngine = DirectorEngine()

    private val liveHttpClient: OkHttpClient by lazy {
        OpenAiCompatibleLiveProvider.defaultClient()
    }

    fun createLiveProvider(settings: LiveSettings): LiveAnalysisProvider =
        if (settings.isMockEffective) {
            MockLiveAnalysisProvider()
        } else {
            OpenAiCompatibleLiveProvider(
                apiKey = settings.apiKey,
                baseUrl = settings.baseUrl,
                model = settings.model,
                client = liveHttpClient
            )
        }

    fun createLiveCoordinator(
        provider: LiveAnalysisProvider,
        sink: LiveAnalysisSink,
        scope: CoroutineScope
    ): LiveAnalysisCoordinator = LiveAnalysisCoordinator(
        provider = provider,
        sink = sink,
        scope = scope
    )
}
