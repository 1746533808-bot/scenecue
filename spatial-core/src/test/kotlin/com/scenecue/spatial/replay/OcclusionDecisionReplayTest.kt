package com.scenecue.spatial.replay

import com.scenecue.spatial.core.CandidatePlan
import com.scenecue.spatial.core.CloudAccumulator
import com.scenecue.spatial.core.CloudPoint
import com.scenecue.spatial.core.ColoredPointCloud
import com.scenecue.spatial.core.FramingTarget
import com.scenecue.spatial.core.OcclusionDecisionKind
import com.scenecue.spatial.core.OcclusionDecisionResult
import com.scenecue.spatial.core.OcclusionDecisionRunner
import com.scenecue.spatial.core.PngImageEncoder
import com.scenecue.spatial.core.RenderOptions
import com.scenecue.spatial.core.Vec3
import java.io.File
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Real-scene occlusion test: laptop screen (target) partially occluded by a foreground cup.
 * Reference frame 590 is annotated in raw 640x480 image coordinates with depth gates:
 * target screen = x[165..340], y[195..480], depth 0.52..0.85m;
 * occluder cup = x[185..640], y[0..230], depth 0.22..0.50m.
 */
class OcclusionDecisionReplayTest {

    @Test
    fun decideForLaptopScreenOccludedByCup() {
        val dumpPath = System.getProperty("scenecue.occlusion.dir")
            ?: System.getenv("SCENECUE_OCCLUSION_DIR")
        assumeTrue(
            "Set SCENECUE_OCCLUSION_DIR to an occlusion observation dump",
            !dumpPath.isNullOrBlank() && File(dumpPath).isDirectory
        )
        val dumpDir = File(dumpPath!!)
        val loader = ObservationDumpLoader(dumpDir)
        val eligible = loader.loadEligibleFrames(maxFrames = 10, requireTimestampAligned = true)
        assertTrue("No eligible frames in ${dumpDir.name}", eligible.isNotEmpty())
        val rgbd = eligible.mapNotNull { loader.loadRgbd(it) }.map { it.copy(minConfidence = 0.05f) }
        assertTrue("No RGB-D frames loaded", rgbd.isNotEmpty())
        val refFrame = eligible.firstOrNull { it.frameId == 590L } ?: eligible[eligible.size / 2]
        val refPose = refFrame.pose
        val refInv = refPose.inverse()
        val refCamera = refFrame.intrinsics

        val rawCloud = CloudAccumulator(voxelSizeMeters = 0.025f, maxPoints = 90_000)
            .fuse(rgbd, sampleStride = 2)
        var targetCount = 0
        var occluderCount = 0
        val labeledPoints = rawCloud.points.map { point ->
            val pc = refInv.transformPoint(point.position)
            var objectId = 0
            if (pc.z > 0.10f) {
                val u = refCamera.fx * pc.x / pc.z + refCamera.cx
                val v = refCamera.fy * pc.y / pc.z + refCamera.cy
                val inTarget = u in 165f..340f && v in 195f..480f && pc.z in 0.52f..0.85f
                val inOccluder = u in 185f..640f && v in 0f..230f && pc.z in 0.22f..0.50f
                objectId = when {
                    inTarget -> 1
                    inOccluder -> 2
                    else -> 0
                }
            }
            when (objectId) {
                1 -> targetCount++
                2 -> occluderCount++
            }
            CloudPoint(
                position = point.position,
                rgb = point.rgb,
                confidence = point.confidence,
                sourceFrameId = point.sourceFrameId,
                objectId = objectId,
                splatScale = point.splatScale,
                viewScore = point.viewScore
            )
        }
        val cloud = ColoredPointCloud(
            points = labeledPoints,
            pointSizeMeters = rawCloud.pointSizeMeters,
            sourceFrameIds = rawCloud.sourceFrameIds
        )
        println("OCCLUSION_CLOUD total=${cloud.size} target=$targetCount occluder=$occluderCount refFrame=${refFrame.frameId}")
        assertTrue("Target screen points too few: $targetCount", targetCount >= 100)
        assertTrue("Occluder cup points too few: $occluderCount", occluderCount >= 100)

        val targetPoints = labeledPoints.filter { it.objectId == 1 }
        val targetWorld = centroid(targetPoints)
        val decision = OcclusionDecisionRunner.decide(
            sceneCloud = cloud,
            targetObjectIds = setOf(1),
            targetWorld = targetWorld,
            currentPose = refPose,
            sourceCamera = refCamera,
            framing = FramingTarget(),
            renderWidth = 160,
            renderHeight = 120,
            minScoreGain = 0.03f,
            // Calibrated for Android ARCore confidence distribution on this device (mostly < 0.15)
            // and the sparse 160x90 source depth (nearest-neighbor upsampled to 640x480).
            renderOptions = RenderOptions(lowConfidenceThreshold = 0.05f, maxSplatRadiusPx = 3)
        )
        val outDir = File("build/reports/occlusion_decision/${dumpDir.name}").apply { mkdirs() }
        writeArtifacts(outDir, decision, cloud, refPose, refCamera, targetWorld, targetCount, occluderCount)
        println("OCCLUSION_DECISION kind=${decision.kind} ${decision.summary}")
        decision.plan.evaluated.forEach { c ->
            println(
                "CAND ${c.id} ${c.label} accepted=${c.accepted} reasons=${c.rejectionReasons} " +
                    "conv=${c.visibility.conservativeVisibility} poss=${c.visibility.possibleVisibility} " +
                    "V/O/U=${c.visibility.visiblePixels}/${c.visibility.occludedPixels}/${c.visibility.unknownPixels} " +
                    "score=${c.score} move=${c.movementCost}"
            )
        }
        assertTrue(decision.kind != OcclusionDecisionKind.NO_SOLUTION)
        assertNotNull(decision.current)
        assertNotNull(decision.recommendedCandidate)
        assertTrue(decision.recommendedCandidate!!.accepted)
        assertTrue(decision.recommendedCandidate!!.rejectionReasons.isEmpty())
    }

    private fun centroid(points: List<CloudPoint>): Vec3 {
        var sx = 0.0
        var sy = 0.0
        var sz = 0.0
        for (point in points) {
            sx += point.position.x
            sy += point.position.y
            sz += point.position.z
        }
        val n = points.size.toDouble().coerceAtLeast(1.0)
        return Vec3((sx / n).toFloat(), (sy / n).toFloat(), (sz / n).toFloat())
    }

    private fun writeArtifacts(
        outDir: File,
        decision: OcclusionDecisionResult,
        cloud: ColoredPointCloud,
        currentPose: com.scenecue.spatial.core.PoseWC,
        camera: com.scenecue.spatial.core.CameraModel,
        targetWorld: Vec3,
        targetCount: Int,
        occluderCount: Int
    ) {
        decision.recommendedCandidate?.let { candidate ->
            val view = candidate.render.sceneView
            writeBase64Png(File(outDir, "recommended_scene.png"), PngImageEncoder.encodeView(view, debug = true))
            writeBase64Png(File(outDir, "recommended_mask.png"), PngImageEncoder.encodeSupportMask(view))
            val targetView = candidate.render.targetView
            writeBase64Png(File(outDir, "recommended_target.png"), PngImageEncoder.encodeView(targetView, debug = true))
        }
        val currentCandidate = decision.currentCandidateForRender(decision)
        currentCandidate?.let { candidate ->
            val view = candidate.render.sceneView
            writeBase64Png(File(outDir, "current_scene.png"), PngImageEncoder.encodeView(view, debug = true))
            writeBase64Png(File(outDir, "current_mask.png"), PngImageEncoder.encodeSupportMask(view))
        }
        File(outDir, "decision.txt").writeText(decision.summary + "\n", Charsets.UTF_8)
        val json = StringBuilder()
        json.appendLine("{")
        json.appendLine("  \"decision\": \"${decision.kind}\",")
        json.appendLine("  \"summary\": ${jsonString(decision.summary)},")
        json.appendLine("  \"cloudPoints\": ${cloud.size},")
        json.appendLine("  \"targetPoints\": $targetCount,")
        json.appendLine("  \"occluderPoints\": $occluderCount,")
        json.appendLine("  \"targetWorld\": [${targetWorld.x}, ${targetWorld.y}, ${targetWorld.z}],")
        json.appendLine("  \"current\": ${snapshotJson(decision.current)},")
        json.appendLine("  \"recommended\": ${snapshotJson(decision.recommended)},")
        json.appendLine("  \"candidates\": [")
        val evaluated = decision.plan.evaluated
        evaluated.forEachIndexed { index, c ->
            val comma = if (index < evaluated.lastIndex) "," else ""
            json.appendLine(
                "    {\"id\": \"${c.id}\", \"label\": \"${c.label}\", \"accepted\": ${c.accepted}, " +
                    "\"reasons\": [${c.rejectionReasons.joinToString(",") { "\"$it\"" }}], " +
                    "\"conservative\": ${c.visibility.conservativeVisibility}, " +
                    "\"possible\": ${c.visibility.possibleVisibility}, " +
                    "\"unknown\": ${c.visibility.unknownRatio}, " +
                    "\"V\": ${c.visibility.visiblePixels}, \"O\": ${c.visibility.occludedPixels}, " +
                    "\"U\": ${c.visibility.unknownPixels}, " +
                    "\"score\": ${c.score}, \"movementCost\": ${c.movementCost}, " +
                    "\"translation\": [${c.pose.translation.x}, ${c.pose.translation.y}, ${c.pose.translation.z}]}$comma"
            )
        }
        json.appendLine("  ]")
        json.appendLine("}")
        File(outDir, "metrics.json").writeText(json.toString(), Charsets.UTF_8)
    }

    private fun OcclusionDecisionResult.currentCandidateForRender(
        decision: OcclusionDecisionResult
    ): com.scenecue.spatial.core.EvaluatedCandidate? {
        return decision.plan.evaluated.firstOrNull { it.label == "current" }
    }

    private fun writeBase64Png(file: File, base64: String) {
        file.writeBytes(Base64.getDecoder().decode(base64))
    }

    private fun snapshotJson(s: com.scenecue.spatial.core.CandidateDecisionSnapshot?): String {
        if (s == null) return "null"
        return "{\"id\": ${jsonString(s.id)}, \"label\": ${jsonString(s.label)}, " +
            "\"accepted\": ${s.accepted}, " +
            "\"reasons\": [${s.rejectionReasons.joinToString(",") { jsonString(it) }}], " +
            "\"conservative\": ${s.conservativeVisibility}, \"possible\": ${s.possibleVisibility}, " +
            "\"unknown\": ${s.unknownRatio}, \"V\": ${s.visiblePixels}, \"O\": ${s.occludedPixels}, " +
            "\"U\": ${s.unknownPixels}, \"targetPixels\": ${s.targetPixels}, " +
            "\"score\": ${s.score}, \"movementCost\": ${s.movementCost}, " +
            "\"pose\": [${s.pose.translation.x}, ${s.pose.translation.y}, ${s.pose.translation.z}]}"
    }

    private fun jsonString(value: String): String =
        "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}
