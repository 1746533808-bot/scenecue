package com.scenecue

import com.scenecue.domain.live.MOCK_PROVIDER_ID
import com.scenecue.domain.live.isMockProviderId
import com.scenecue.domain.live.providerResultSourceLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveProviderLabelsTest {

    @Test
    fun mockProviderLabelIsExplicitlyNotRealApi() {
        assertEquals("离线模拟（Mock，非真实 API）", providerResultSourceLabel(MOCK_PROVIDER_ID))
        assertTrue(isMockProviderId(MOCK_PROVIDER_ID))
    }

    @Test
    fun realProviderLabelIncludesModel() {
        assertEquals(
            "真实 API · deepseek-flash",
            providerResultSourceLabel("openai-compatible:deepseek-flash")
        )
        assertFalse(isMockProviderId("openai-compatible:deepseek-flash"))
    }

    @Test
    fun missingProviderIdIsReportedAsUnknown() {
        assertEquals("来源未知", providerResultSourceLabel(null))
        assertFalse(isMockProviderId(null))
    }
}
