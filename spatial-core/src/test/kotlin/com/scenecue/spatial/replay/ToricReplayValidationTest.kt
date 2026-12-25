package com.scenecue.spatial.replay

import com.scenecue.spatial.core.CameraCandidatePlanner
import com.scenecue.spatial.core.CameraModel
import com.scenecue.spatial.core.CloudAccumulator
import com.scenecue.spatial.core.CloudPoint
import com.scenecue.spatial.core.ColoredPointCloud
import com.scenecue.spatial.core.DualSubjectCandidateSource
import com.scenecue.spatial.core.DualSubjectConstraint
import com.scenecue.spatial.core.ForegroundObstructionPolicy
import com.scenecue.spatial.core.FramingTarget
import com.scenecue.spatial.core.PoseWC
import com.scenecue.spatial.core.ToricCameraPlanner
import com.scenecue.spatial.core.ToricSpaceConfig
import com.scenecue.spatial.core.ToricSpaceSampler
import com.scenecue.spatial.core.Vec3
import java.io.File
import java.util.Locale
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Real-scene dual-subject validation on an AR observation dump (temporary scene annotation):
 * subject A = laptop screen, subject B = paper/notebook on the right.
 * Compares Toric dual-subject sampling against the default single-subject grid baseline on
 * real ARRGB-D frames, using the same layout error definition.
 */
class ToricReplayValidationTest {

    private val relaxedFraming = FramingTarget(
        minHeightRatio = 0.06f,
        maxHeightRatio = 0.92f,
        minHeadroomRatio = 0f,
        maxCenterOffset = 0.60f,
        minConservativeVisibility = 0.35f,
        maxTargetUnknownRatio = 0.60f,
        minTargetPixels = 40
    )

    @Test
    fun toricVsSingleSubjectGridOnRealDualObjectScene() {
        val dumpPath = System.getProperty("scenecue.dual.dir")
            ?: System.getenv("SCENECUE_DUAL_DIR")
        assumeTrue(
            "Set SCENECUE_DUAL_DIR to a real AR observation dump",
            !dumpPath.isNullOrBlank() && File(dumpPath).isDirectory
        )
        val dumpDir = File(dumpPath!!)
        val loader = ObservationDumpLoader(dumpDir)
        val allEligible = loader.loadEligibleFrames(maxFrames = 200, requireTimestampAligned = true)
        assertTrue("No eligible frames", allEligible.isNotEmpty())
        val ref = allEligible.firstOrNull { it.frameId == 646L } ?: allEligible.last()
        // Use the stable tail of the session around the reference frame; early frames on this
        // device had unreliable depth scale before ARCore depth stabilized.
        val eligible = allEligible.filter { it.frameId <= ref.frameId }.takeLast(10)
        // Real dump confidence is very low on this device; use geometry-only mode first.
        val rgbd = eligible.mapNotNull { loader.loadRgbd(it) }
            .map { it.copy(confidence = null, minConfidence = 0f) }
        assertTrue("No RGB-D frames", rgbd.size >= 2)
        val cloud = CloudAccumulator(voxelSizeMeters = 0.025f, maxPoints = 90_000)
            .fuse(rgbd, sampleStride = 1)
        val refInv = ref.pose.inverse()
        val camera = ref.intrinsics

        fun classify(point: CloudPoint): Int {
            val pc = refInv.transformPoint(point.position)
            if (pc.z <= 0.1f) return 0
            val u = camera.fx * pc.x / pc.z + camera.cx
            val v = camera.fy * pc.y / pc.z + camera.cy
            val isA = u in 70f..265f && v in 130f..470f && pc.z in 1.25f..2.20f
            val isB = u in 440f..580f && v in 250f..460f && pc.z in 0.40f..0.95f
            return when {
                isA -> 1
                isB -> 2
                else -> 0
            }
        }

        var countA = 0
        var countB = 0
        val labeled = cloud.points.map { p ->
            val id = classify(p)
            when (id) {
                1 -> countA++
                2 -> countB++
            }
            p.copy(objectId = id)
        }
        val labeledCloud = ColoredPointCloud(
            points = labeled,
            pointSizeMeters = cloud.pointSizeMeters,
            sourceFrameIds = cloud.sourceFrameIds
        )
        println("DUAL_CLOUD total=${labeledCloud.size} A=$countA B=$countB ref=${ref.frameId}")
        assertTrue("Subject A points too few: $countA", countA >= 100)
        assertTrue("Subject B points too few: $countB", countB >= 100)
        val worldA = centroid(labeled.filter { it.objectId == 1 })
        val worldB = centroid(labeled.filter { it.objectId == 2 })
        println("DUAL_WORLD A=$worldA B=$worldB")
        val constraint = DualSubjectConstraint(
            objectIdA = 1,
            objectIdB = 2,
            worldA = worldA,
            worldB = worldB,
            targetX_A = 0.35f,
            targetX_B = 0.65f,
            targetY_A = 0.5f,
            targetY_B = 0.5f
        )
        val config = ToricSpaceConfig(maxCandidates = 12, maxAcceptableLayoutError = 0.12f)
        val sampler = ToricSpaceSampler()
        val toric = sampler.generate(constraint, ref.pose, camera, config)
        assertTrue("No Toric candidates", toric.isNotEmpty())
        assertTrue(toric.any { it.source == DualSubjectCandidateSource.TORIC })
        val bestToric = toric.minByOrNull { it.layoutError }
        assertNotNull(bestToric)
        println(
            "TORIC_BEST id=${bestToric!!.id} err=${fmt(bestToric.layoutError)} " +
                "xA=${fmt(bestToric.normA?.first)} xB=${fmt(bestToric.normB?.first)} " +
                "pos=${bestToric.pose.translation} az=${fmt(bestToric.azimuthDeg)} d=${fmt(bestToric.distanceMeters)}"
        )

        val midpoint = (worldA + worldB) * 0.5f
        val baselinePlan = CameraCandidatePlanner().plan(
            sceneCloud = labeledCloud,
            targetObjectIds = setOf(1, 2),
            targetWorld = midpoint,
            currentPose = ref.pose,
            sourceCamera = camera,
            framing = relaxedFraming,
            renderWidth = 160,
            renderHeight = 120,
            foregroundPolicy = ForegroundObstructionPolicy(enabled = false)
        )
        val baselineErrors = baselinePlan.evaluated.map {
            sampler.layoutError(it.pose, camera, constraint, config)
        }
        val baselineBestError = baselineErrors.minOrNull() ?: Float.POSITIVE_INFINITY
        val baselineBestPose = baselinePlan.evaluated
            .minByOrNull { sampler.layoutError(it.pose, camera, constraint, config) }
        println(
            "BASELINE bestErr=${fmt(baselineBestError)} pose=${baselineBestPose?.pose?.translation} " +
                "accepted=${baselinePlan.accepted.size}/${baselinePlan.generatedCount}"
        )

        val toricPlan = ToricCameraPlanner(sampler).plan(
            sceneCloud = labeledCloud,
            dual = constraint,
            currentPose = ref.pose,
            sourceCamera = camera,
            framing = relaxedFraming,
            renderWidth = 160,
            renderHeight = 120,
            foregroundPolicy = ForegroundObstructionPolicy(enabled = false),
            toricConfig = config
        )
        println(
            "TORIC_PLAN candidates=${toricPlan.candidates.size} accepted=${toricPlan.accepted.size} " +
                "best=${toricPlan.best?.candidate?.id} err=${fmt(toricPlan.best?.candidate?.layoutError)} " +
                "score=${fmt(toricPlan.best?.score)} vis=${fmt(toricPlan.best?.evaluated?.visibility?.conservativeVisibility)} " +
                "reasons=${toricPlan.rejected.map { it.rejectionReasons }.flatten().groupingBy { it }.eachCount()}"
        )
        toricPlan.accepted.take(4).forEach { e ->
            println(
                " TORIC_ACC ${e.candidate.id} err=${fmt(e.candidate.layoutError)} " +
                    "xA=${fmt(e.candidate.normA?.first)} xB=${fmt(e.candidate.normB?.first)} " +
                    "vis=${fmt(e.evaluated.visibility.conservativeVisibility)} score=${fmt(e.score)}"
            )
        }
        baselinePlan.accepted.take(4).forEach { e ->
            val err = sampler.layoutError(e.pose, camera, constraint, config)
            println(
                " BASE_ACC ${e.id} ${e.label} err=${fmt(err)} " +
                    "vis=${fmt(e.visibility.conservativeVisibility)} score=${fmt(e.score)}"
            )
        }
        val outDir = File("build/reports/dual_subject_validation/${dumpDir.name}").apply { mkdirs() }
        File(outDir, "summary.txt").writeText(
            buildString {
                appendLine("dump=${dumpDir.name} frames=${rgbd.size}")
                appendLine("points=$countA/$countB total=${labeledCloud.size}")
                appendLine("worldA=$worldA worldB=$worldB")
                appendLine("toricCandidates=${toric.size} toricBestErr=$baselineBestError")
                appendLine("toricBestErr=${bestToric.layoutError}")
                appendLine("baselineBestErr=$baselineBestError baselineAccepted=${baselinePlan.accepted.size}")
                appendLine("toricAccepted=${toricPlan.accepted.size} toricPlanBest=${toricPlan.best?.candidate?.id}")
                appendLine("toricPlanMessage=${toricPlan.message}")
            },
            Charsets.UTF_8
        )
        assertTrue(
            "Expected Toric layout error <= single-subject grid baseline",
            bestToric.layoutError <= baselineBestError + 1e-4f
        )
        assertTrue("Expected at least one accepted Toric candidate with real constraints", toricPlan.accepted.isNotEmpty())
        assertTrue(toricPlan.best!!.candidate.layoutError <= config.maxAcceptableLayoutError)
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

    private fun fmt(value: Float?): String =
        value?.let { String.format(Locale.US, "%.3f", it) } ?: "null"
}
