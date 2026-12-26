package com.scenecue.ui.live

import com.scenecue.AppContainer
import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.LiveSettingsStore
import com.scenecue.domain.dialogue.DialogueErrorCode
import com.scenecue.domain.dialogue.DialogueOutcome
import com.scenecue.domain.dialogue.DialogueRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Coordinates debug API settings dialog state, dual-model persistence, and connection testing.
 */
internal class LiveSettingsController(
    private val container: AppContainer,
    private val settingsStore: LiveSettingsStore,
    private val ui: MutableStateFlow<LiveUiState>,
    private val scope: CoroutineScope,
    private val onRestartLiveWithSettings: (LiveSettings) -> Unit
) {

    fun openSettings() {
        ui.update {
            it.copy(
                showSettings = true,
                settings = settingsStore.load(),
                apiTesting = false,
                apiTestMessage = null
            )
        }
    }

    fun closeSettings() {
        ui.update { it.copy(showSettings = false, apiTesting = false) }
    }

    fun saveSettings(
        baseUrl: String,
        model: String,
        planningModel: String = "",
        apiKeyInput: String,
        useMock: Boolean
    ) {
        val existing = settingsStore.load()
        val merged = LiveSettings(
            baseUrl = baseUrl.trim().ifBlank { LiveSettings.DEFAULT_BASE_URL },
            model = model.trim().ifBlank { LiveSettings.DEFAULT_MODEL },
            planningModel = planningModel.trim(),
            apiKey = apiKeyInput.trim().ifBlank { existing.apiKey },
            useMock = useMock
        )
        settingsStore.save(merged)
        ui.update {
            it.copy(
                settings = merged,
                showSettings = false,
                apiTesting = false,
                apiTestMessage = null,
                dialogueProviderIsMock = merged.isMockEffective
            )
        }
        applyProviderSettings(merged)
    }

    fun clearApiKey() {
        val existing = settingsStore.load()
        val cleared = existing.copy(apiKey = "", useMock = true)
        settingsStore.save(cleared)
        ui.update {
            it.copy(
                settings = cleared,
                apiTestMessage = null,
                apiTesting = false,
                dialogueProviderIsMock = true
            )
        }
        applyProviderSettings(cleared)
    }

    fun testApiConnection(baseUrl: String, model: String, apiKeyInput: String, useMock: Boolean) {
        if (ui.value.apiTesting) return
        val existing = settingsStore.load()
        val merged = LiveSettings(
            baseUrl = baseUrl.trim().ifBlank { LiveSettings.DEFAULT_BASE_URL },
            model = model.trim().ifBlank { LiveSettings.DEFAULT_MODEL },
            apiKey = apiKeyInput.trim().ifBlank { existing.apiKey },
            useMock = useMock
        )
        if (merged.isMockEffective) {
            ui.update {
                it.copy(apiTestMessage = "当前为离线模拟或未配置 API Key，不会调用真实 API。")
            }
            return
        }
        ui.update { it.copy(apiTesting = true, apiTestMessage = "正在测试连接…") }
        scope.launch {
            val startedAt = System.currentTimeMillis()
            val provider = container.createDialogueProvider(merged)
            val outcome = try {
                provider.reply(
                    DialogueRequest(
                        project = null,
                        sceneTitle = null,
                        shot = null,
                        latestAnalysis = null,
                        localMetricsSummary = null,
                        history = emptyList(),
                        userText = "连接测试：请只回复 OK"
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DialogueOutcome.Failure(
                    DialogueErrorCode.UNKNOWN,
                    e.message ?: e::class.java.simpleName
                )
            }
            val elapsedMs = System.currentTimeMillis() - startedAt
            val message = when (outcome) {
                is DialogueOutcome.Success ->
                    "连接成功（${elapsedMs}ms）：${outcome.reply.take(40)}"
                is DialogueOutcome.Failure ->
                    "连接失败（${outcome.code}，${elapsedMs}ms）：${outcome.message.take(80)}"
            }
            ui.update { it.copy(apiTesting = false, apiTestMessage = message) }
        }
    }

    private fun applyProviderSettings(updated: LiveSettings) {
        if (ui.value.liveRunning && ui.value.project != null) {
            onRestartLiveWithSettings(updated)
        } else {
            ui.update { current ->
                current.copy(
                    settings = updated,
                    activeProviderIsMock = updated.isMockEffective,
                    activeProviderLabel = providerLabel(updated)
                )
            }
        }
    }

    companion object {
        fun providerLabel(settings: LiveSettings): String =
            if (settings.isMockEffective) "离线模拟（Mock）" else "真实 API · ${settings.model}"
    }
}
