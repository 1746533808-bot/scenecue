package com.scenecue.domain.live

/**
 * Pure provider/result-source labels shared by UI and tests. The displayed analysis source
 * must always come from the provider that actually produced the result, not from whatever
 * provider is currently selected in settings.
 */
fun providerResultSourceLabel(providerId: String?): String = when {
    providerId == null -> "来源未知"
    providerId == MOCK_PROVIDER_ID -> "离线模拟（Mock，非真实 API）"
    providerId.startsWith(OPENAI_COMPATIBLE_PREFIX) ->
        "真实 API · ${providerId.removePrefix(OPENAI_COMPATIBLE_PREFIX)}"
    else -> "真实 API · $providerId"
}

fun isMockProviderId(providerId: String?): Boolean = providerId == MOCK_PROVIDER_ID

const val OPENAI_COMPATIBLE_PREFIX = "openai-compatible:"
