package com.scenecue.spatial.core

import java.io.ByteArrayInputStream
import java.util.Base64
import javax.imageio.ImageIO
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairwiseSelectionTest {

    private fun testView(): VirtualView {
        val w = 8
        val h = 6
        val n = w * h
        return VirtualView(
            width = w,
            height = h,
            argb = IntArray(n) { 0xFF336699.toInt() },
            depthMeters = FloatArray(n) { 2f },
            observedMask = ByteArray(n) { 1 },
            confidenceMask = ByteArray(n) { 255.toByte() },
            supportMask = ByteArray(n) { SupportMask.OBSERVED },
            objectIdMap = IntArray(n) { 2 },
            coverageRatio = 1f,
            unknownRatio = 0f,
            previewConfidence = 0.8f,
            observedPixelCount = n,
            lowConfidencePixelCount = 0,
            renderedPointCount = n
        )
    }

    private fun candidate(
        id: String,
        score: Float,
        accepted: Boolean = true,
        rejectionReasons: List<String> = emptyList(),
        x: Float = 0f
    ): EvaluatedCandidate {
        val view = testView()
        val visibility = TargetVisibility(
            targetObjectIds = setOf(2),
            targetPixels = 100,
            visiblePixels = 80,
            occludedPixels = 10,
            unknownPixels = 10,
            conservativeVisibility = 0.8f,
            possibleVisibility = 0.9f,
            unknownRatio = 0.1f,
            reliable = true
        )
        return EvaluatedCandidate(
            id = id,
            label = id,
            pose = PoseWC(Mat3.IDENTITY, Vec3(x, 0f, 0f)),
            render = VirtualViewRenderer.TargetRenderResult(view, view, visibility),
            visibility = visibility,
            framing = CandidateFraming(1, 1, 4, 4, 0.3f, 0.1f, 0.1f, false, 0.8f),
            path = PathPlan(listOf(Vec3.ZERO, Vec3(x, 0f, 0f)), kotlin.math.abs(x), 1, 2),
            movementCost = 0.1f,
            score = score,
            accepted = accepted,
            rejectionReasons = rejectionReasons
        )
    }

    private fun planOf(
        accepted: List<EvaluatedCandidate>,
        rejected: List<EvaluatedCandidate> = emptyList()
    ) = CandidatePlan(
        generatedCount = accepted.size + rejected.size,
        accepted = accepted,
        rejected = rejected,
        rejectionSummary = emptyMap(),
        message = null
    )

    private fun viewOf(candidate: EvaluatedCandidate) = PairwiseCandidateView(
        candidateId = candidate.id,
        label = candidate.label,
        renderImageBase64 = "render-${candidate.id}",
        supportMaskImageBase64 = "mask-${candidate.id}",
        targetImageBase64 = "target-${candidate.id}",
        geometry = PairwiseGeometrySnapshot(
            conservativeVisibility = candidate.visibility.conservativeVisibility,
            possibleVisibility = candidate.visibility.possibleVisibility,
            unknownRatio = candidate.visibility.unknownRatio,
            heightRatio = candidate.framing?.heightRatio,
            headroomRatio = candidate.framing?.headroomRatio,
            centerOffset = candidate.framing?.centerOffset,
            movementCost = candidate.movementCost,
            pathLengthMeters = candidate.path?.lengthMeters,
            hardConstraintsPassed = candidate.accepted && candidate.rejectionReasons.isEmpty(),
            acceptedByGeometry = candidate.accepted
        )
    )

    private fun versions(map: Long = 7L, plan: Long = 3L, frame: Long = 1_000L) =
        PairwiseVersionStamp("session-1", map, plan, frame)

    private fun intent() = PairwiseIntent(
        goal = "过肩镜头：保留前景肩膀，看清对面人的表情",
        required = listOf("listener_face_visible", "foreground_shoulder_in_frame"),
        preferences = listOf("shoulder_at_left_edge", "quiet_background")
    )

    private class RecordingClient(
        private val responder: (PairwisePromptRequest, Int) -> PairwiseCallResult
    ) : PairwiseVlmClient {
        val requests = mutableListOf<PairwisePromptRequest>()
        override fun compare(request: PairwisePromptRequest): PairwiseCallResult {
            requests += request
            return responder(request, requests.size)
        }
    }

    private fun success(id: String, reason: String = "consistent") = PairwiseCallResult.Success(
        PairwiseModelDecision(PairwiseWinner.Candidate(id), reason)
    )

    @Test
    fun selectorPromotesChallengerOnlyWhenBothImageOrdersAgree() {
        val incumbent = candidate("cand-0", 0.9f)
        val challenger = candidate("cand-1", 0.6f, x = 0.8f)
        val client = RecordingClient { request, _ ->
            if (request.order == PairwiseImageOrder.INCUMBENT_FIRST) {
                assertEquals("cand-0", request.first.candidateId)
                assertEquals("cand-1", request.second.candidateId)
            } else {
                assertEquals("cand-1", request.first.candidateId)
                assertEquals("cand-0", request.second.candidateId)
            }
            success("cand-1", "挑战者露出脸部且保留前景")
        }
        val result = PairwiseSelector(client).select(
            plan = planOf(listOf(incumbent, challenger)),
            intent = intent(),
            versions = versions(),
            viewFactory = ::viewOf,
            maxComparisons = 1
        )
        assertTrue(result.selectedByVlm)
        assertEquals("cand-0", result.geometryWinnerId)
        assertEquals("cand-1", result.selectedCandidateId)
        assertEquals(challenger.pose, result.selectedCandidate!!.pose)
        assertEquals(2, client.requests.size)
        assertEquals(PairwiseImageOrder.INCUMBENT_FIRST, client.requests[0].order)
        assertEquals(PairwiseImageOrder.CHALLENGER_FIRST, client.requests[1].order)
        assertEquals(PairwiseComparisonOutcome.PROMOTED, result.comparisons.single().outcome)
        assertEquals(0, result.staleDiscardedCount)
    }

    @Test
    fun selectorKeepsGeometryWinnerWhenModelOnlyPrefersImagePosition() {
        val incumbent = candidate("cand-0", 0.9f)
        val challenger = candidate("cand-1", 0.6f)
        for (pickFirst in listOf(true, false)) {
            val client = RecordingClient { request, _ ->
                val picked = if (pickFirst) request.first.candidateId else request.second.candidateId
                success(picked, "position bias")
            }
            val result = PairwiseSelector(client).select(
                plan = planOf(listOf(incumbent, challenger)),
                intent = intent(),
                versions = versions(),
                viewFactory = ::viewOf,
                maxComparisons = 1
            )
            assertFalse("Position bias must not promote challenger", result.selectedByVlm)
            assertEquals("cand-0", result.selectedCandidateId)
            assertEquals(incumbent.pose, result.selectedCandidate!!.pose)
            assertEquals(PairwiseComparisonOutcome.DISAGREED_ORDER, result.comparisons.single().outcome)
            assertEquals(2, client.requests.size)
        }
    }

    @Test
    fun selectorTreatsTieAbstainAndFailureAsKeepGeometryWinner() {
        val incumbent = candidate("cand-0", 0.9f)
        val challenger = candidate("cand-1", 0.6f)

        val tieClient = RecordingClient { _, _ ->
            PairwiseCallResult.Success(PairwiseModelDecision(PairwiseWinner.Tie, "equivalent"))
        }
        val tie = PairwiseSelector(tieClient).select(
            planOf(listOf(incumbent, challenger)), intent(), versions(), ::viewOf, maxComparisons = 1
        )
        assertEquals("cand-0", tie.selectedCandidateId)
        assertFalse(tie.selectedByVlm)
        assertEquals(PairwiseComparisonOutcome.TIE, tie.comparisons.single().outcome)

        val abstainClient = RecordingClient { _, _ ->
            PairwiseCallResult.Success(PairwiseModelDecision(PairwiseWinner.Abstain, "unknown"))
        }
        val abstain = PairwiseSelector(abstainClient).select(
            planOf(listOf(incumbent, challenger)), intent(), versions(), ::viewOf, maxComparisons = 1
        )
        assertEquals("cand-0", abstain.selectedCandidateId)
        assertFalse(abstain.selectedByVlm)
        assertEquals(PairwiseComparisonOutcome.ABSTAIN, abstain.comparisons.single().outcome)

        val failClient = RecordingClient { _, _ ->
            PairwiseCallResult.Failure("TIMEOUT", "timeout")
        }
        val failed = PairwiseSelector(failClient).select(
            planOf(listOf(incumbent, challenger)), intent(), versions(), ::viewOf, maxComparisons = 1
        )
        assertEquals("cand-0", failed.selectedCandidateId)
        assertFalse(failed.selectedByVlm)
        assertEquals(PairwiseComparisonOutcome.CALL_FAILED, failed.comparisons.single().outcome)
        assertEquals(1, failClient.requests.size)
    }

    @Test
    fun selectorDiscardsResultWhenVersionOrFreshnessChangesDuringCall() {
        val incumbent = candidate("cand-0", 0.9f)
        val challenger = candidate("cand-1", 0.6f)
        var fresh = true
        val client = RecordingClient { _, _ ->
            fresh = false
            success("cand-1")
        }
        val result = PairwiseSelector(client).select(
            plan = planOf(listOf(incumbent, challenger)),
            intent = intent(),
            versions = versions(),
            viewFactory = ::viewOf,
            maxComparisons = 1,
            isStillFresh = { fresh }
        )
        assertEquals("cand-0", result.selectedCandidateId)
        assertFalse(result.selectedByVlm)
        assertEquals(1, result.staleDiscardedCount)
        assertEquals(PairwiseComparisonOutcome.STALE_RESULT, result.comparisons.single().outcome)
        assertTrue(result.comparisons.single().staleDiscarded)
        assertEquals(1, client.requests.size)
    }

    @Test
    fun versionGateRejectsMapPlanSessionAndAgeMismatch() {
        val request = versions(map = 7, plan = 3, frame = 1_000L)
        assertTrue(PairwiseVersionGate.isFresh(request, request.copy(frameTimestampMs = 1_500L), 2_000L, 5_000L))
        assertFalse(PairwiseVersionGate.isFresh(request, request.copy(mapVersion = 8), 2_000L, 5_000L))
        assertFalse(PairwiseVersionGate.isFresh(request, request.copy(planVersion = 4), 2_000L, 5_000L))
        assertFalse(PairwiseVersionGate.isFresh(request, request.copy(sessionId = "other"), 2_000L, 5_000L))
        assertFalse(PairwiseVersionGate.isFresh(request, request, 6_001L, 5_000L))
        assertFalse(
            PairwiseVersionGate.isFresh(
                request,
                request.copy(frameTimestampMs = 0L),
                2_000L,
                5_000L
            )
        )
    }

    @Test
    fun selectorNeverSelectsRejectedOrHardConstraintFailedCandidates() {
        val incumbent = candidate("cand-0", 0.9f)
        val rejected = candidate("cand-bad", 0.99f, accepted = false, rejectionReasons = listOf("OCCLUDED_OR_UNKNOWN"))
        val client = RecordingClient { _, _ -> success("cand-1") }
        val result = PairwiseSelector(client).select(
            plan = planOf(listOf(incumbent), listOf(rejected)),
            intent = intent(),
            versions = versions(),
            viewFactory = ::viewOf,
            maxComparisons = 2
        )
        assertEquals("cand-0", result.selectedCandidateId)
        assertTrue(client.requests.isEmpty())
        assertEquals(0, result.comparisons.size)

        // Even a malformed plan entry claiming accepted=true is blocked if factory says hard constraint failed.
        val fakeAccepted = candidate("cand-1", 0.6f)
        val blockedClient = RecordingClient { _, _ -> success("cand-1") }
        val blocked = PairwiseSelector(blockedClient).select(
            plan = planOf(listOf(incumbent, fakeAccepted)),
            intent = intent(),
            versions = versions(),
            viewFactory = { c ->
                if (c.id == "cand-1") {
                    viewOf(c).copy(
                        geometry = viewOf(c).geometry.copy(hardConstraintsPassed = false)
                    )
                } else {
                    viewOf(c)
                }
            },
            maxComparisons = 1
        )
        assertEquals("cand-0", blocked.selectedCandidateId)
        assertFalse(blocked.selectedByVlm)
        assertTrue(blockedClient.requests.isEmpty())
        assertEquals(PairwiseComparisonOutcome.HARD_CONSTRAINT_BLOCKED, blocked.comparisons.single().outcome)
    }

    @Test
    fun responseParserAcceptsOnlyPairIdsTieOrAbstainAndIgnoresCoordinateFields() {
        val allowed = setOf("cand-0", "cand-1")
        val chosen = PairwiseResponseParser.parseContent(
            """{"winnerCandidateId":"cand-1","reason":"ok","pose":{"x":99},"cameraPosition":[1,2,3]}""",
            allowed
        )
        assertTrue(chosen is PairwiseParseResult.Success)
        val decision = (chosen as PairwiseParseResult.Success).decision
        assertEquals(PairwiseWinner.Candidate("cand-1"), decision.winner)
        assertEquals("ok", decision.reason)

        val tie = PairwiseResponseParser.parseContent("""```json
            {"winnerCandidateId":"TIE","reason":"equivalent"}
        ```""", allowed)
        assertEquals(PairwiseWinner.Tie, (tie as PairwiseParseResult.Success).decision.winner)

        val abstain = PairwiseResponseParser.parseContent("""{"winnerCandidateId":"ABSTAIN"}""", allowed)
        assertEquals(PairwiseWinner.Abstain, (abstain as PairwiseParseResult.Success).decision.winner)

        val invalid = PairwiseResponseParser.parseContent("""{"winnerCandidateId":"cand-9"}""", allowed)
        assertTrue(invalid is PairwiseParseResult.Failure)
        assertEquals("INVALID_WINNER", (invalid as PairwiseParseResult.Failure).code)

        val missing = PairwiseResponseParser.parseContent("""{"reason":"no winner"}""", allowed)
        assertEquals("MISSING_WINNER", (missing as PairwiseParseResult.Failure).code)
    }

    @Test
    fun openAiCompatibleClientSendsSwappedImagesAndParsesReply() {
        val incumbent = viewOf(candidate("cand-0", 0.9f))
        val challenger = viewOf(candidate("cand-1", 0.6f))
        val request = PairwisePromptRequest(
            comparisonId = "cmp-1-a",
            versions = versions(),
            intent = intent(),
            incumbent = incumbent,
            challenger = challenger,
            order = PairwiseImageOrder.INCUMBENT_FIRST,
            referenceFrameBase64 = "REF"
        )
        val body = PairwisePromptBuilder.buildChatRequestBody(request, "test-vlm")
        assertTrue(body.contains("\"model\":\"test-vlm\""))
        assertTrue(body.indexOf("render-cand-0") < body.indexOf("render-cand-1"))
        val swappedBody = PairwisePromptBuilder.buildChatRequestBody(
            request.copy(order = PairwiseImageOrder.CHALLENGER_FIRST),
            "test-vlm"
        )
        assertTrue(swappedBody.indexOf("render-cand-1") < swappedBody.indexOf("render-cand-0"))
        assertTrue(body.contains("winnerCandidateId"))

        val captured = mutableListOf<Triple<String, String, String>>()
        val transport = PairwiseHttpTransport { url, key, requestBody ->
            captured += Triple(url, key, requestBody)
            PairwiseHttpResponse(
                statusCode = 200,
                body = chatResponse("""{"winnerCandidateId":"cand-1","reason":"better"}""")
            )
        }
        val client = OpenAiCompatiblePairwiseVlmClient(
            baseUrl = "https://example.test/v1/",
            apiKey = "test-key",
            model = "test-vlm",
            transport = transport
        )
        val result = client.compare(request)
        assertTrue(result is PairwiseCallResult.Success)
        assertEquals(
            PairwiseWinner.Candidate("cand-1"),
            (result as PairwiseCallResult.Success).decision.winner
        )
        assertEquals("https://example.test/v1/chat/completions", captured.single().first)
        assertEquals("test-key", captured.single().second)

        val httpErrorClient = OpenAiCompatiblePairwiseVlmClient(
            "https://example.test/v1", "test-key", "test-vlm",
            transport = PairwiseHttpTransport { _, _, _ -> PairwiseHttpResponse(500, "oops") }
        )
        val failure = httpErrorClient.compare(request)
        assertTrue(failure is PairwiseCallResult.Failure)
        assertEquals("HTTP_500", (failure as PairwiseCallResult.Failure).code)
    }

    @Test
    fun pngEncoderAndDefaultViewFactoryProduceValidPng() {
        val candidate = candidate("cand-0", 0.9f)
        val view = PairwiseViews.fromCandidate(candidate)
        val bytes = Base64.getDecoder().decode(view.renderImageBase64)
        val signature = bytes.copyOfRange(0, 8)
        assertTrue(
            signature.contentEquals(
                byteArrayOf(
                    0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
                )
            )
        )
        val decoded = ImageIO.read(ByteArrayInputStream(bytes))
        assertNotNull(decoded)
        assertEquals(candidate.render.sceneView.width, decoded.width)
        assertEquals(candidate.render.sceneView.height, decoded.height)
        assertTrue(view.geometry.hardConstraintsPassed)
        assertNull(view.geometry.pathLengthMeters?.takeIf { it.isNaN() })
    }

    private fun chatResponse(content: String): String = buildJsonObject {
        put(
            "choices",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put(
                            "message",
                            buildJsonObject {
                                put("role", "assistant")
                                put("content", content)
                            }
                        )
                    }
                )
            }
        )
    }.toString()
}
