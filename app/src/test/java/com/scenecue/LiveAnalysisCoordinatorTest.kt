package com.scenecue

import com.scenecue.domain.live.AnalysisError
import com.scenecue.domain.live.AnalysisErrorCode
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.CurrentFrameAnalysis
import com.scenecue.domain.live.DirectorAction
import com.scenecue.domain.live.DirectorDecision
import com.scenecue.domain.live.GoalMatchStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveAnalysisCoordinator
import com.scenecue.domain.live.LiveAnalysisProvider
import com.scenecue.domain.live.LiveAnalysisRequest
import com.scenecue.domain.live.LiveAnalysisSink
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.live.LiveShotContext
import com.scenecue.domain.live.ProviderOutcome
import com.scenecue.domain.live.ShotGoalMatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class LiveAnalysisCoordinatorTest {

    private class FakeProvider(
        private val handler: suspend (LiveAnalysisRequest) -> ProviderOutcome
    ) : LiveAnalysisProvider {
        override val id: String = "fake"
        val requests = mutableListOf<LiveAnalysisRequest>()
        val startTimes = mutableListOf<Long>()
        var startTimeSource: () -> Long = { 0L }
        var active = 0
        var maxActive = 0

        override suspend fun analyze(request: LiveAnalysisRequest): ProviderOutcome {
            startTimes += startTimeSource()
            requests += request
            active += 1
            maxActive = maxOf(maxActive, active)
            try {
                return handler(request)
            } finally {
                active -= 1
            }
        }
    }

    private class RecordingSink : LiveAnalysisSink {
        val started = mutableListOf<LiveShotContext>()
        val succeeded = mutableListOf<Pair<LiveShotContext, LiveAnalysis>>()
        val failed = mutableListOf<Triple<LiveShotContext, String, String>>()
        val providerIds = mutableListOf<String>()

        override fun onLiveAnalysisStarted(context: LiveShotContext, providerId: String) {
            providerIds += providerId
            started += context
        }

        override fun onLiveAnalysisSucceeded(
            context: LiveShotContext,
            analysis: LiveAnalysis,
            providerId: String
        ) {
            providerIds += providerId
            succeeded += context to analysis
        }

        override fun onLiveAnalysisFailed(
            context: LiveShotContext,
            code: String,
            message: String,
            providerId: String
        ) {
            providerIds += providerId
            failed += Triple(context, code, message)
        }
    }

    private fun context(shotId: String, frameId: Long, timestampMs: Long = frameId * 1_000L) =
        LiveShotContext(
            projectId = TestFixtures.PROJECT_ID,
            planVersion = 1,
            sceneId = TestFixtures.SCENE_ID,
            shotId = shotId,
            shotTitle = "镜头-$shotId",
            shotType = "MEDIUM",
            angle = "EYE_LEVEL",
            targetSubjectIds = listOf("subject-singer"),
            requirements = listOf("主体入框"),
            frameId = frameId,
            frameTimestampMs = timestampMs
        )

    private fun frame(id: Long) = LiveFrame(
        frameId = id,
        timestampMs = id * 1_000L,
        jpeg = byteArrayOf(id.toByte())
    )

    private fun sampleAnalysis(frameId: Long): LiveAnalysis = LiveAnalysis(
        schemaVersion = "1.0",
        analysisStatus = AnalysisStatus.OK,
        sceneDescription = "frame-$frameId",
        currentFrameAnalysis = CurrentFrameAnalysis(summary = "summary-$frameId"),
        shotGoalMatch = ShotGoalMatch(status = GoalMatchStatus.MATCH, score = 0.9f),
        directorDecision = DirectorDecision(
            action = DirectorAction.KEEP_FRAMING,
            instruction = "hold",
            reason = "ok"
        ),
        confidence = 0.9f
    )

    private fun successFor(request: LiveAnalysisRequest): ProviderOutcome.Success =
        ProviderOutcome.Success(sampleAnalysis(request.context.frameId))

    private class Harness(
        val scheduler: TestScope,
        val provider: FakeProvider,
        val sink: RecordingSink,
        val scope: CoroutineScope,
        val coordinator: LiveAnalysisCoordinator
    )

    private fun TestScope.harness(
        minRequestIntervalMs: Long = 1_000L,
        requestTimeoutMs: Long = 20_000L,
        handler: suspend (LiveAnalysisRequest) -> ProviderOutcome = { successFor(it) }
    ): Harness {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val provider = FakeProvider(handler)
        val sink = RecordingSink()
        provider.startTimeSource = { testScheduler.currentTime }
        val coordinator = LiveAnalysisCoordinator(
            provider = provider,
            sink = sink,
            scope = scope,
            clock = { testScheduler.currentTime },
            minRequestIntervalMs = minRequestIntervalMs,
            requestTimeoutMs = requestTimeoutMs,
            ioDispatcher = dispatcher
        )
        return Harness(this, provider, sink, scope, coordinator)
    }

    @Test
    fun throttlesAndMergesRapidFramesToLatestPending() = runTest {
        val h = harness()

        for (i in 0L..9L) {
            h.coordinator.submit(frame(i), context(TestFixtures.MEDIUM_ID, i))
        }
        advanceUntilIdle()

        assertEquals(2, h.provider.requests.size)
        assertEquals(listOf(0L, 9L), h.provider.requests.map { it.context.frameId })
        assertEquals(listOf(0L, 1_000L), h.provider.startTimes)
        assertEquals(1, h.provider.maxActive)
        assertEquals(2, h.sink.started.size)
        assertEquals(2, h.sink.succeeded.size)
        assertEquals(9L, h.sink.succeeded.last().first.frameId)
        assertEquals("frame-9", h.sink.succeeded.last().second.sceneDescription)
        assertTrue(h.sink.providerIds.isNotEmpty())
        assertTrue(h.sink.providerIds.all { it == "fake" })
        h.scope.cancel()
    }

    @Test
    fun slowProviderDropsIntermediateFramesAndNeverOverlaps() = runTest {
        val h = harness(handler = { request ->
            delay(2_500L)
            successFor(request)
        })

        h.coordinator.submit(frame(0), context(TestFixtures.MEDIUM_ID, 0))
        advanceTimeBy(100L)
        h.coordinator.submit(frame(1), context(TestFixtures.MEDIUM_ID, 1))
        advanceTimeBy(100L)
        h.coordinator.submit(frame(2), context(TestFixtures.MEDIUM_ID, 2))
        advanceUntilIdle()

        assertEquals(listOf(0L, 2L), h.provider.requests.map { it.context.frameId })
        assertEquals(listOf(0L, 2_500L), h.provider.startTimes)
        assertEquals(1, h.provider.maxActive)
        assertEquals(2, h.sink.succeeded.size)
        h.scope.cancel()
    }

    @Test
    fun contextChangeCancelsInFlightAndIgnoresOldResult() = runTest {
        val h = harness(handler = { request ->
            if (request.context.shotId == TestFixtures.MEDIUM_ID) {
                delay(10_000L)
            } else {
                delay(50L)
            }
            successFor(request)
        })

        h.coordinator.submit(frame(0), context(TestFixtures.MEDIUM_ID, 0))
        runCurrent()
        assertEquals(1, h.provider.requests.size)

        h.coordinator.onContextChanged()
        h.coordinator.submit(frame(0), context(TestFixtures.CLOSE_ID, 0))
        advanceUntilIdle()

        assertEquals(2, h.provider.requests.size)
        assertEquals(TestFixtures.CLOSE_ID, h.provider.requests.last().context.shotId)
        assertEquals(1, h.sink.succeeded.size)
        assertEquals(TestFixtures.CLOSE_ID, h.sink.succeeded.single().first.shotId)
        assertTrue(h.sink.failed.isEmpty())
        h.scope.cancel()
    }

    @Test
    fun submittingFrameForAnotherShotImplicitlyResetsOldRequest() = runTest {
        val h = harness(handler = { request ->
            if (request.context.shotId == TestFixtures.MEDIUM_ID) {
                awaitCancellation()
            } else {
                successFor(request)
            }
        })

        h.coordinator.submit(frame(0), context(TestFixtures.MEDIUM_ID, 0))
        runCurrent()
        h.coordinator.submit(frame(1), context(TestFixtures.CLOSE_ID, 1))
        advanceUntilIdle()

        assertEquals(1, h.sink.succeeded.size)
        assertEquals(TestFixtures.CLOSE_ID, h.sink.succeeded.single().first.shotId)
        assertTrue(h.sink.failed.isEmpty())
        h.scope.cancel()
    }

    @Test
    fun providerFailureIsDeliveredAndNextRequestStillRuns() = runTest {
        var failNext = true
        val h = harness(handler = { request ->
            if (failNext) {
                failNext = false
                ProviderOutcome.Failure(
                    AnalysisError(AnalysisErrorCode.NETWORK, "network down", retryable = true)
                )
            } else {
                successFor(request)
            }
        })

        h.coordinator.submit(frame(0), context(TestFixtures.MEDIUM_ID, 0))
        advanceUntilIdle()
        assertEquals(1, h.sink.failed.size)
        assertEquals("NETWORK", h.sink.failed.single().second)

        h.coordinator.submit(frame(1), context(TestFixtures.MEDIUM_ID, 1))
        advanceUntilIdle()
        assertEquals(2, h.provider.requests.size)
        assertEquals(1, h.sink.succeeded.size)
        assertEquals(1L, h.sink.succeeded.single().first.frameId)
        h.scope.cancel()
    }

    @Test
    fun timeoutBecomesExplicitTimeoutFailure() = runTest {
        val h = harness(requestTimeoutMs = 20_000L, handler = {
            delay(60_000L)
            successFor(it)
        })

        h.coordinator.submit(frame(0), context(TestFixtures.MEDIUM_ID, 0))
        advanceUntilIdle()

        assertEquals(1, h.sink.failed.size)
        assertEquals("TIMEOUT", h.sink.failed.single().second)
        assertTrue(h.sink.succeeded.isEmpty())
        h.scope.cancel()
    }

    @Test
    fun unexpectedExceptionBecomesUnknownFailure() = runTest {
        val h = harness(handler = { throw IllegalStateException("boom") })

        h.coordinator.submit(frame(0), context(TestFixtures.MEDIUM_ID, 0))
        advanceUntilIdle()

        assertEquals("UNKNOWN", h.sink.failed.single().second)
        assertTrue(h.sink.failed.single().third.contains("boom"))
        h.scope.cancel()
    }

    @Test
    fun closeCancelsInFlightAndIgnoresLaterSubmissions() = runTest {
        val h = harness(handler = {
            awaitCancellation()
        })

        h.coordinator.submit(frame(0), context(TestFixtures.MEDIUM_ID, 0))
        runCurrent()
        h.coordinator.close()
        h.coordinator.submit(frame(1), context(TestFixtures.MEDIUM_ID, 1))
        advanceUntilIdle()

        assertEquals(1, h.provider.requests.size)
        assertTrue(h.sink.succeeded.isEmpty())
        assertTrue(h.sink.failed.isEmpty())
        h.scope.cancel()
    }
}
