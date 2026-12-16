package com.scenecue.domain.live

/** AI provider boundary. Providers only build requests and parse responses. */
interface LiveAnalysisProvider {
    val id: String

    suspend fun analyze(request: LiveAnalysisRequest): ProviderOutcome
}

data class LiveAnalysisRequest(
    val imageJpeg: ByteArray,
    val context: LiveShotContext
)

sealed interface ProviderOutcome {
    data class Success(val analysis: LiveAnalysis) : ProviderOutcome
    data class Failure(val error: AnalysisError) : ProviderOutcome
}

data class AnalysisError(
    val code: AnalysisErrorCode,
    val message: String,
    val retryable: Boolean
)

enum class AnalysisErrorCode {
    NOT_CONFIGURED, NETWORK, TIMEOUT, AUTH, RATE_LIMIT,
    SERVER, INVALID_RESPONSE, CANCELLED, UNKNOWN
}

const val MOCK_PROVIDER_ID = "mock"
