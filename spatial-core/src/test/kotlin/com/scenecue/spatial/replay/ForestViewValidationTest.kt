package com.scenecue.spatial.replay

import com.scenecue.spatial.core.CameraCandidatePlanner
import com.scenecue.spatial.core.CameraCandidateSearch
import com.scenecue.spatial.core.CameraModel
import com.scenecue.spatial.core.CameraPathConfig
import com.scenecue.spatial.core.CameraPathPlanner
import com.scenecue.spatial.core.CloudPoint
import com.scenecue.spatial.core.ColoredPointCloud
import com.scenecue.spatial.core.EvaluatedCandidate
import com.scenecue.spatial.core.ForegroundObstructionPolicy
import com.scenecue.spatial.core.FramingTarget
import com.scenecue.spatial.core.Mat3
import com.scenecue.spatial.core.PoseWC
import com.scenecue.spatial.core.RefinementConfig
import com.scenecue.spatial.core.RenderOptions
import com.scenecue.spatial.core.Vec3
import com.scenecue.spatial.core.VirtualViewRenderer
import java.awt.image.BufferedImage
import java.io.File
import java.util.Locale
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Step 3 evaluation on the VPhotoBench forest candidate camera set rendered by Blender:
 * - held-out view simulation fidelity (target mask IoU, coverage error, color MAE);
 * - single-subject grid vs local refinement vs short-path strategy comparison.
 */
class ForestViewValidationTest {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private data class RenderedView(
        val id: String,
        val label: String,
        val pose: PoseWC,
        val rgb: IntArray,
        val targetMask: BooleanArray,
        val depthMeters: FloatArray,
        val width: Int,
        val height: Int
    )

    private data class ForestSet(
        val views: List<RenderedView>,
        val camera: CameraModel,
        val targetCenter: Vec3,
        val targetSize: Vec3
    )

    @Test
    fun forestHeldOutSimulationAndStrategyComparison() {
        val rootPath = System.getProperty("scenecue.forest.dir")
            ?: System.getenv("SCENECUE_FOREST_VIEWS_DIR")
        assumeTrue(
            "Set SCENECUE_FOREST_VIEWS_DIR to the forest_views directory",
            !rootPath.isNullOrBlank() && File(rootPath).isDirectory
        )
        val root = File(rootPath!!)
        val viewsJson = json.parseToJsonElement(File(root, "views.json").readText(Charsets.UTF_8)).jsonObject
        val intr = viewsJson["intrinsics"]!!.jsonObject
        val camera = CameraModel(
            fx = intr["fx"]!!.jsonPrimitive.content.toFloat(),
            fy = intr["fy"]!!.jsonPrimitive.content.toFloat(),
            cx = intr["cx"]!!.jsonPrimitive.content.toFloat(),
            cy = intr["cy"]!!.jsonPrimitive.content.toFloat(),
            width = intr["width"]!!.jsonPrimitive.content.toInt(),
            height = intr["height"]!!.jsonPrimitive.content.toInt()
        )
        val depthMax = viewsJson["depth_pass_max_meters"]!!.jsonPrimitive.content.toFloat()
        val centerArr = viewsJson["target_center_yup"]!!.jsonArray
        val sizeArr = viewsJson["target_size_yup"]!!.jsonArray
        val targetCenter = Vec3(
            centerArr[0].jsonPrimitive.content.toFloat(),
            centerArr[1].jsonPrimitive.content.toFloat(),
            centerArr[2].jsonPrimitive.content.toFloat()
        )
        val targetSize = Vec3(
            abs(sizeArr[0].jsonPrimitive.content.toFloat()),
            abs(sizeArr[1].jsonPrimitive.content.toFloat()),
            abs(sizeArr[2].jsonPrimitive.content.toFloat())
        )
        val views = viewsJson["views"]!!.jsonArray.map { element ->
            val v = element.jsonObject
            val cols = v["rotation_columns_yup"]!!.jsonArray.map { col ->
                val a = col.jsonArray
                Vec3(
                    a[0].jsonPrimitive.content.toFloat(),
                    a[1].jsonPrimitive.content.toFloat(),
                    a[2].jsonPrimitive.content.toFloat()
                )
            }
            val pose = PoseWC(Mat3.fromColumns(cols[0], cols[1], cols[2]), parseVec(v["pose_t_wc_yup"]!!.jsonArray))
            loadView(
                root = root,
                id = v["id"]!!.jsonPrimitive.content,
                label = v["label"]!!.jsonPrimitive.content,
                pose = pose,
                rgbFile = File(root, v["rgb_file"]!!.jsonPrimitive.content),
                maskFile = File(root, v["target_mask_file"]!!.jsonPrimitive.content),
                depthFile = File(root, v["depth_file"]!!.jsonPrimitive.content),
                depthMax = depthMax
            )
        }
        val set = ForestSet(views, camera, targetCenter, targetSize)
        println("FOREST_SET views=${set.views.size} targetCenter=$targetCenter targetSize=$targetSize")

        val outDir = File("build/reports/forest_view_validation").apply { mkdirs() }
        val heldOutSummary = evaluateHeldOut(set)
        println(heldOutSummary)
        val strategySummary = evaluateStrategies(set)
        println(strategySummary)
        File(outDir, "summary.txt").writeText(
            heldOutSummary + "\n" + strategySummary,
            Charsets.UTF_8
        )
        assertTrue(heldOutSummary.contains("maskIouMean="))
    }

    private fun parseVec(arr: kotlinx.serialization.json.JsonArray): Vec3 = Vec3(
        arr[0].jsonPrimitive.content.toFloat(),
        arr[1].jsonPrimitive.content.toFloat(),
        arr[2].jsonPrimitive.content.toFloat()
    )

    private fun loadView(
        root: File,
        id: String,
        label: String,
        pose: PoseWC,
        rgbFile: File,
        maskFile: File,
        depthFile: File,
        depthMax: Float
    ): RenderedView {
        val rgbImg = ImageIO.read(rgbFile)
        val maskImg = ImageIO.read(maskFile)
        val depthImg = ImageIO.read(depthFile)
        val w = rgbImg.width
        val h = rgbImg.height
        val rgb = rgbImg.getRGB(0, 0, w, h, null, 0, w)
        val mask = BooleanArray(w * h)
        val depth = FloatArray(w * h)
        val maskRaster = maskImg.raster
        val depthRaster = depthImg.raster
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val maskValue = if (maskRaster.numBands >= 1) maskRaster.getSample(x, y, 0) else maskImg.getRGB(x, y)
                mask[i] = maskValue > 128 || ((maskValue shr 16) and 0xFF) > 128
                val rawDepth = depthRaster.getSample(x, y, 0)
                depth[i] = rawDepth / 65535f * depthMax
            }
        }
        return RenderedView(id, label, pose, rgb, mask, depth, w, h)
    }

    private fun buildCloud(views: List<RenderedView>, camera: CameraModel, stride: Int = 1): ColoredPointCloud {
        data class VoxelKey(val x: Int, val y: Int, val z: Int)
        val voxelSize = 0.025f
        val inv = 1f / voxelSize
        val voxels = HashMap<VoxelKey, CloudPoint>()
        for (view in views) {
            val inverse = view.pose.inverse()
            for (y in 0 until view.height step stride) {
                for (x in 0 until view.width step stride) {
                    val idx = y * view.width + x
                    val depth = view.depthMeters[idx]
                    if (depth <= 0.10f || depth >= 29.5f) continue
                    val pCamera = camera.unproject(x + 0.5f, y + 0.5f, depth)
                    val pWorld = view.pose.transformPoint(pCamera)
                    val key = VoxelKey(
                        (pWorld.x * inv).toInt(),
                        (pWorld.y * inv).toInt(),
                        (pWorld.z * inv).toInt()
                    )
                    voxels[key] = CloudPoint(
                        position = pWorld,
                        rgb = view.rgb[idx],
                        confidence = 1f,
                        sourceFrameId = view.id.removePrefix("view_").toLongOrNull() ?: 0L,
                        objectId = if (view.targetMask[idx]) 1 else 0
                    )
                }
            }
        }
        return ColoredPointCloud(points = voxels.values.toList(), pointSizeMeters = voxelSize)
    }

    private fun evaluateHeldOut(set: ForestSet): String {
        val renderer = VirtualViewRenderer(
            RenderOptions(
                nearMeters = 0.1f,
                farMeters = 40f,
                maxSplatRadiusPx = 2,
                lowConfidenceThreshold = 0.01f
            )
        )
        val ious = mutableListOf<Float>()
        val covErrors = mutableListOf<Float>()
        val colorErrors = mutableListOf<Float>()
        for (held in set.views) {
            val input = set.views.filter { it.id != held.id }
            val cloud = buildCloud(input, set.camera, stride = 1)
            val result = renderer.renderWithTargetVisibility(
                cloud = cloud,
                virtualPose = held.pose,
                sourceCamera = set.camera,
                targetObjectIds = setOf(1),
                width = held.width,
                height = held.height
            )
            val predictedMask = BooleanArray(held.width * held.height)
            val targetView = result.targetView
            for (y in 0 until held.height) {
                for (x in 0 until held.width) {
                    val idx = y * held.width + x
                    predictedMask[idx] = targetView.isObserved(x, y) &&
                        targetView.objectIdAt(x, y) == 1
                }
            }
            var inter = 0
            var union = 0
            var predCov = 0
            var realCov = 0
            val sceneView = result.sceneView
            var colorSum = 0.0
            var colorCount = 0
            for (i in predictedMask.indices) {
                val p = predictedMask[i]
                val r = held.targetMask[i]
                if (p) predCov++
                if (r) realCov++
                if (p && r) inter++
                if (p || r) union++
                if (sceneView.isObserved(i % held.width, i / held.width)) {
                    val a = sceneView.argbAt(i % held.width, i / held.width)
                    val b = held.rgb[i]
                    colorSum += abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
                    colorSum += abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
                    colorSum += abs((a and 0xFF) - (b and 0xFF))
                    colorCount += 3
                }
            }
            val iou = if (union > 0) inter.toFloat() / union.toFloat() else 0f
            val predCovNorm = predCov.toFloat() / held.width / held.height
            val realCovNorm = realCov.toFloat() / held.width / held.height
            println(
                "HELDOUT_DETAIL ${held.id} ${held.label} iou=${fmt(iou)} " +
                    "predCov=${fmt(predCovNorm)} realCov=${fmt(realCovNorm)} " +
                    "predVis=${fmt(result.visibility.conservativeVisibility)}"
            )
            ious += iou
            covErrors += abs(predCovNorm - realCovNorm)
            if (colorCount > 0) colorErrors += (colorSum / colorCount).toFloat()
        }
        return "FOREST_HELDOUT views=${set.views.size} " +
            "maskIouMean=${fmt(ious.average().toFloat())} " +
            "maskIouMin=${fmt(ious.minOrNull() ?: 0f)} " +
            "coverageAbsErrMean=${fmt(covErrors.average().toFloat())} " +
            "colorMaeMean=${fmt(colorErrors.average().toFloat())}"
    }

    private fun evaluateStrategies(set: ForestSet): String {
        val cloud = buildCloud(set.views, set.camera, stride = 1)
        val base = set.views.first { it.label == "orbit_+0_mid" || it.label == "base" }
        // Start from an off-target pose so the strategies must actually search, not just keep base.
        val currentPose = PoseWC.lookAt(
            base.pose.translation,
            set.targetCenter + Vec3(0f, 0f, 12.0f)
        )
        val framing = FramingTarget(
            minHeightRatio = 0.65f,
            maxHeightRatio = 1.0f,
            minHeadroomRatio = 0f,
            maxCenterOffset = 0.55f,
            minConservativeVisibility = 0.20f,
            maxTargetUnknownRatio = 0.60f,
            minTargetPixels = 60,
            allowClipping = true
        )
        val policy = ForegroundObstructionPolicy(enabled = false)
        val planner = CameraCandidatePlanner()
        val baseline = planner.plan(
            sceneCloud = cloud,
            targetObjectIds = setOf(1),
            targetWorld = set.targetCenter,
            currentPose = currentPose,
            sourceCamera = set.camera,
            framing = framing,
            renderWidth = 256,
            renderHeight = 144,
            foregroundPolicy = policy
        )
        val search = CameraCandidateSearch(planner = planner).search(
            sceneCloud = cloud,
            targetObjectIds = setOf(1),
            targetWorld = set.targetCenter,
            currentPose = currentPose,
            sourceCamera = set.camera,
            framing = framing,
            renderWidth = 256,
            renderHeight = 144,
            foregroundPolicy = policy,
            config = RefinementConfig(maxRounds = 2, sceneVersion = 3L)
        )
        val path = CameraPathPlanner(planner).plan(
            sceneCloud = cloud,
            targetObjectIds = setOf(1),
            targetWorld = set.targetCenter,
            currentPose = currentPose,
            sourceCamera = set.camera,
            framing = framing,
            renderWidth = 160,
            renderHeight = 90,
            foregroundPolicy = policy,
            config = CameraPathConfig(
                truckMeters = 0.8f,
                dollyMeters = 0.8f,
                orbitDegrees = 25f,
                craneMeters = 0.5f,
                sampleCount = 5,
                durationMs = 3000L
            )
        )
        val baseCandidate = baseline.evaluated.firstOrNull { it.label == "current" }
        val baselineBest = baseline.best
        val refinedBest = search.finalBest
        val pathBest = path.best
        val summary = buildString {
            appendLine("FOREST_STRATEGY cloud=${cloud.size} acceptedGrid=${baseline.accepted.size}/${baseline.generatedCount}")
            appendLine(" gridBest=${baselineBest?.id ?: "none"} score=${fmt(baselineBest?.score ?: 0f)} " +
                "vis=${fmt(baselineBest?.visibility?.conservativeVisibility ?: 0f)} move=${fmt(baselineBest?.movementCost ?: 0f)} " +
                "pos=${baselineBest?.pose?.translation}")
            appendLine(" refineBest=${refinedBest?.id ?: "none"} score=${fmt(refinedBest?.score ?: 0f)} " +
                "rounds=${search.rounds.size} promoted=${search.rounds.count { !it.rolledBack }} " +
                "rolledBack=${search.rounds.count { it.rolledBack }} deadZones=${search.rejectedRegions.size}")
            appendLine(" pathBest=${pathBest?.id ?: "none"} kind=${pathBest?.kind} " +
                "score=${fmt(pathBest?.score ?: 0f)} worstVis=${fmt(pathBest?.metrics?.worstConservativeVisibility ?: 0f)} " +
                "outOfFrame=${pathBest?.metrics?.outOfFrameFrames} smooth=${fmt(pathBest?.metrics?.smoothness ?: 0f)} " +
                "length=${fmt(pathBest?.metrics?.pathLengthMeters ?: 0f)}")
            appendLine(" pathAccepted=${path.accepted.size}/${path.paths.size} message=${path.message}")
            if (baseCandidate != null) {
                appendLine(" baseCurrent accepted=${baseCandidate.accepted} reasons=${baseCandidate.rejectionReasons} " +
                    "vis=${fmt(baseCandidate.visibility.conservativeVisibility)} " +
                    "fg=${fmt(baseCandidate.foregroundObstructionRatio)} " +
                    "currentForward=${currentPose.cameraForward()} candidateForward=${baseCandidate.pose.cameraForward()} " +
                    "currentPos=${currentPose.translation} candPos=${baseCandidate.pose.translation}")
            }
        }
        // Write recommended poses for optional Blender ground-truth rendering.
        writeStrategyPoses(File("build/reports/forest_view_validation"), set, baselineBest, refinedBest, pathBest, base)
        return summary.trim()
    }

    private fun writeStrategyPoses(
        outDir: File,
        set: ForestSet,
        baseline: EvaluatedCandidate?,
        refined: EvaluatedCandidate?,
        path: com.scenecue.spatial.core.EvaluatedCameraPath?,
        base: RenderedView
    ) {
        fun poseJson(pose: PoseWC): String {
            val r = pose.rotation
            return "{\"t\":[${pose.translation.x},${pose.translation.y},${pose.translation.z}]," +
                "\"cols\":[[" +
                "${r.m00},${r.m10},${r.m20}],[" +
                "${r.m01},${r.m11},${r.m21}],[" +
                "${r.m02},${r.m12},${r.m22}]]}"
        }
        val entries = mutableListOf<Triple<String, PoseWC, Float>>()
        baseline?.let { entries += Triple("grid_best", it.pose, it.score) }
        refined?.let { entries += Triple("refine_best", it.pose, it.score) }
        path?.let { entries += Triple("path_best", it.frames.last().pose, it.score) }
        entries += Triple("base", base.pose, 0f)
        val txt = buildString {
            appendLine("{")
            appendLine("\"target_center_yup\":[${set.targetCenter.x},${set.targetCenter.y},${set.targetCenter.z}],")
            appendLine("\"target_size_yup\":[${set.targetSize.x},${set.targetSize.y},${set.targetSize.z}],")
            appendLine("\"intrinsics\":{\"fx\":${set.camera.fx},\"fy\":${set.camera.fy},\"cx\":${set.camera.cx},\"cy\":${set.camera.cy},\"width\":${set.camera.width},\"height\":${set.camera.height}},")
            appendLine("\"candidates\":[")
            entries.forEachIndexed { i, (name, pose, score) ->
                val comma = if (i < entries.lastIndex) "," else ""
                appendLine("{\"name\":\"$name\",\"pose_yup\":${poseJson(pose)},\"score\":$score}$comma")
            }
            appendLine("]")
            appendLine("}")
        }
        File(outDir, "strategy_poses.json").writeText(txt, Charsets.UTF_8)
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.3f", value)
}
