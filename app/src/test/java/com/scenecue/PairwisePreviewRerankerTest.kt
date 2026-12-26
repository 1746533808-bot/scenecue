package com.scenecue

import com.scenecue.data.live.LiveSettings
import com.scenecue.data.live.LiveSettingsStore
import com.scenecue.data.spatial.PairwisePreviewReranker
import com.scenecue.domain.model.Pose
import com.scenecue.spatial.contract.CandidateSummary
import com.scenecue.spatial.contract.RenderedCandidate
import com.scenecue.spatial.contract.VirtualPreviewPacket
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PairwisePreviewRerankerTest {

    private class FakeSettingsStore(private var settings: LiveSettings) : LiveSettingsStore {
        override fun load(): LiveSettings = settings
        override fun save(settings: LiveSettings) {
            this.settings = settings
        }
    }

    private fun samplePacket(): VirtualPreviewPacket {
        val c1 = RenderedCandidate(
            summary = CandidateSummary("cand-1", Pose(0f, 1.4f, 0f, 0f, 0f, 0f, 1f), 0.78f, 0.72f, 0.8f, 0.8f, 0.1f, 0.15f),
            previewJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02),
            width = 160,
            height = 120
        )
        val c2 = RenderedCandidate(
            summary = CandidateSummary("cand-2", Pose(0.8f, 1.4f, 0f, 0f, 0f, 0f, 1f), 0.75f, 0.85f, 0.78f, 0.75f, 0.25f, 0.10f),
            previewJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x03, 0x04),
            width = 160,
            height = 120
        )
        return VirtualPreviewPacket(
            mapVersion = 3L,
            shotId = "shot-1",
            isSimulatedPreview = true,
            candidates = listOf(c1, c2)
        )
    }

    @Test
    fun offlineModeReturnsDeterministicGeometricDecision() = runBlocking {
        val store = FakeSettingsStore(LiveSettings(useMock = true))
        val reranker = PairwisePreviewReranker(store)
        val outcome = reranker.rerank(samplePacket(), shotGoal = "拍过肩镜头")

        assertTrue(outcome.success)
        assertFalse(outcome.selectedByVlm)
        assertEquals("cand-1", outcome.selectedCandidateId)
        assertEquals(listOf("cand-1", "cand-2"), outcome.orderedCandidateIds)
        assertTrue(outcome.reason.contains("离线几何评审"))
    }

    @Test
    fun vlmCanPromoteChallengerWithReason() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody(
                    """{"choices":[{"message":{"content":"{\"winnerCandidateId\":\"cand-2\",\"reason\":\"右移后主体面部完全露出且背景更干净\",\"confidence\":0.88}"}}]}"""
                )
        )
        server.start()
        try {
            val store = FakeSettingsStore(
                LiveSettings(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                    model = "test-vision",
                    apiKey = "test-key",
                    useMock = false
                )
            )
            val reranker = PairwisePreviewReranker(store)
            val outcome = reranker.rerank(samplePacket(), shotGoal = "保留前景肩膀并看清脸")

            assertTrue(outcome.success)
            assertTrue(outcome.selectedByVlm)
            assertEquals("cand-2", outcome.selectedCandidateId)
            assertEquals(listOf("cand-2", "cand-1"), outcome.orderedCandidateIds)
            assertTrue(outcome.reason.contains("挑战者胜出"))
            assertTrue(outcome.reason.contains("主体面部完全露出"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun vlmTieAndInvalidIdBothKeepGeometryIncumbent() = runBlocking {
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"{\"winnerCandidateId\":\"TIE\",\"reason\":\"两者构图相近\"}"}}]}""")
        )
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setBody("""{"choices":[{"message":{"content":"{\"winnerCandidateId\":\"cand-999\",\"reason\":\"幻觉编号\"}"}}]}""")
        )
        server.start()
        try {
            val store = FakeSettingsStore(
                LiveSettings(
                    baseUrl = server.url("/").toString().trimEnd('/'),
                    model = "test-vision",
                    apiKey = "test-key",
                    useMock = false
                )
            )
            val reranker = PairwisePreviewReranker(store)

            val tie = reranker.rerank(samplePacket(), shotGoal = "拍全景")
            assertTrue(tie.success)
            assertEquals("cand-1", tie.selectedCandidateId)
            assertTrue(tie.reason.contains("平局"))

            val invalid = reranker.rerank(samplePacket(), shotGoal = "拍全景")
            assertFalse(invalid.success)
            assertFalse(invalid.selectedByVlm)
            assertEquals("cand-1", invalid.selectedCandidateId)
            assertTrue(invalid.reason.contains("沿用几何最优"))
        } finally {
            server.shutdown()
        }
    }
}
