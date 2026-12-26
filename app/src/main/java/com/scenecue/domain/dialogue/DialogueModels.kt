package com.scenecue.domain.dialogue

import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.Shot

enum class DialogueRole { USER, DIRECTOR }

data class DialogueTurn(
    val role: DialogueRole,
    val text: String,
    val timestampMs: Long
)

data class DialogueRequest(
    val project: Project?,
    val sceneTitle: String?,
    val shot: Shot?,
    val latestAnalysis: LiveAnalysis?,
    val localMetricsSummary: String?,
    val history: List<DialogueTurn>,
    val userText: String,
    val currentDirectorStep: String? = null,
    val deviceOrientation: String? = null
)

sealed interface DialogueOutcome {
    data class Success(val reply: String) : DialogueOutcome
    data class Failure(val code: DialogueErrorCode, val message: String) : DialogueOutcome
}

enum class DialogueErrorCode {
    NOT_CONFIGURED, NETWORK, TIMEOUT, AUTH, RATE_LIMIT, SERVER, INVALID_RESPONSE, UNKNOWN
}

interface DialogueProvider {
    val id: String
    suspend fun reply(request: DialogueRequest): DialogueOutcome
}
