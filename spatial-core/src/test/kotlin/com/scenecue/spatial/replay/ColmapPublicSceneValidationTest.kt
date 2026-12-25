package com.scenecue.spatial.replay

import com.scenecue.spatial.core.CameraModel
import com.scenecue.spatial.core.CloudPoint
import com.scenecue.spatial.core.ColoredPointCloud
import com.scenecue.spatial.core.MultiViewColorFusion
import com.scenecue.spatial.core.PngImageEncoder
import com.scenecue.spatial.core.PoseWC
import com.scenecue.spatial.core.RenderOptions
import com.scenecue.spatial.core.Vec3
import com.scenecue.spatial.core.VirtualViewRenderer
import com.scenecue.spatial.core.WeightedColor
import java.awt.image.BufferedImage
import java.io.File
import java.util.Base64
import java.util.Locale
import javax.imageio.ImageIO
import javax.imageio.ImageReadParam
import kotlin.math.hypot
import kotlin.math.roundToInt
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Public multi-view landscape/architecture validation using the COLMAP sample dataset
 * "South Building" (128 real outdoor photos with known camera poses and sparse 3D points).
 *
 * Protocol: split images by sorted name (every 4th held out). Build the scene cloud only from
 * SfM points observed by input views, then for each held-out real camera pose measure:
 *  - reprojection error of cloud points vs real image observations;
 *  - how much of the held-out observed reconstruction is covered by the input cloud;
 *  - virtual-view render coverage/unknown from the held-out camera pose.
 */
class ColmapPublicSceneValidationTest {

    private data class ColmapImage(
        val id: Int,
        val name: String,
        val pose: PoseWC,
        val observations: List<Triple<Float, Float, Int>>
    )

    private data class ColmapPoint(
        val id: Int,
        val xyz: Vec3,
        val rgb: Int,
        val trackImageIds: Set<Int>
    )

    private data class CameraDistortion(
        val k1: Float,
        val k2: Float,
        val p1: Float,
        val p2: Float
    ) {
        fun distort(u: Float, v: Float, camera: CameraModel): Pair<Float, Float> {
            if (k1 == 0f && k2 == 0f && p1 == 0f && p2 == 0f) return u to v
            val x = (u - camera.cx) / camera.fx
            val y = (v - camera.cy) / camera.fy
            val r2 = x * x + y * y
            val radial = 1f + k1 * r2 + k2 * r2 * r2
            val xd = x * radial + 2f * p1 * x * y + p2 * (r2 + 2f * x * x)
            val yd = y * radial + p1 * (r2 + 2f * y * y) + 2f * p2 * x * y
            return (camera.fx * xd + camera.cx) to (camera.fy * yd + camera.cy)
        }
    }

    private data class ColmapCamera(
        val model: CameraModel,
        val distortion: CameraDistortion
    )

    @Test
    fun publicColmapMultiViewHoldoutValidation() {
        val rootPath = System.getProperty("scenecue.colmap.dir")
            ?: System.getenv("SCENECUE_COLMAP_DIR")
        assumeTrue(
            "Set SCENECUE_COLMAP_DIR to the extracted COLMAP South Building root",
            !rootPath.isNullOrBlank() && File(rootPath).isDirectory
        )
        val root = File(rootPath!!)
        val sparse = File(root, "sparse")
        val camerasFile = File(sparse, "cameras.txt")
        val imagesFile = File(sparse, "images.txt")
        val pointsFile = File(sparse, "points3D.txt")
        assertTrue("Missing COLMAP sparse files", camerasFile.isFile && imagesFile.isFile && pointsFile.isFile)

        val camera = parseCamera(camerasFile)
        val cameraModel = camera.model
        val images = parseImages(imagesFile, cameraModel)
        val points = parsePoints(pointsFile)
        val ordered = images.sortedBy { it.name }
        val heldOut = ordered.filterIndexed { index, _ -> index % 4 == 3 }
        val inputIds = ordered.filterIndexed { index, _ -> index % 4 != 3 }.map { it.id }.toSet()
        assertTrue(heldOut.size >= 16)
        val cloudPointsMap = points.values.filter { p -> p.trackImageIds.any { it in inputIds } }
            .associateBy { it.id }
        val samplesByPoint = HashMap<Int, MutableList<WeightedColor>>()
        for (image in ordered) {
            if (image.id !in inputIds) continue
            val imageFile = File(root, "images/${image.name}")
            if (!imageFile.isFile) continue
            val bitmap = loadSubsampledImage(imageFile, maxDimension = 1600) ?: continue
            val sx = bitmap.width.toFloat() / cameraModel.width.toFloat()
            val sy = bitmap.height.toFloat() / cameraModel.height.toFloat()
            for ((u, v, pointId) in image.observations) {
                if (pointId !in cloudPointsMap) continue
                val px = (u * sx).roundToInt().coerceIn(0, bitmap.width - 1)
                val py = (v * sy).roundToInt().coerceIn(0, bitmap.height - 1)
                val argb = bitmap.getRGB(px, py)
                val dx = (u - cameraModel.cx) / cameraModel.width.toFloat()
                val dy = (v - cameraModel.cy) / cameraModel.height.toFloat()
                val radius = hypot(dx, dy)
                val weight = (1f - 0.8f * radius).coerceAtLeast(0.1f)
                samplesByPoint.getOrPut(pointId) { mutableListOf() } += WeightedColor(
                    red = (argb shr 16) and 0xFF,
                    green = (argb shr 8) and 0xFF,
                    blue = argb and 0xFF,
                    weight = weight
                )
            }
        }
        var fusedPointCount = 0
        val fusedPoints = cloudPointsMap.values.map { p ->
            val fused = samplesByPoint[p.id]?.let { MultiViewColorFusion.fuse(it) }
            if (fused != null) fusedPointCount++
            CloudPoint(
                position = p.xyz,
                rgb = fused?.rgb ?: p.rgb,
                confidence = 1f,
                objectId = 0
            )
        }
        val cloud = ColoredPointCloud(points = fusedPoints, pointSizeMeters = 0.15f)
        val originalCloud = ColoredPointCloud(
            points = cloudPointsMap.values.map { p ->
                CloudPoint(position = p.xyz, rgb = p.rgb, confidence = 1f, objectId = 0)
            },
            pointSizeMeters = 0.15f
        )
        println(
            "COLMAP images=${images.size} input=${inputIds.size} held=${heldOut.size} " +
                "points=${points.size} cloud=${cloud.size} fusedPoints=$fusedPointCount/${cloud.size}"
        )
        val renderer = VirtualViewRenderer(
            RenderOptions(
                nearMeters = 0.1f,
                farMeters = 600f,
                maxSplatRadiusPx = 5,
                lowConfidenceThreshold = 0.01f
            )
        )
        val reprojectionMedians = mutableListOf<Float>()
        val observedCoverage = mutableListOf<Float>()
        val renderCoverages = mutableListOf<Float>()
        val renderUnknowns = mutableListOf<Float>()
        val renderedSamples = mutableListOf<Int>()
        val colorErrors = mutableListOf<Float>()
        val originalColorErrors = mutableListOf<Float>()
        var saveExample = true
        val datasetName = root.parentFile?.name ?: root.name
        val outDir = File("build/reports/public_multiview_validation/$datasetName").apply { mkdirs() }

        for (image in heldOut) {
            val observed = image.observations.filter { it.third > 0 }
            val coveredObs = observed.filter { it.third in cloudPointsMap }
            observedCoverage += if (observed.isEmpty()) 0f else coveredObs.size.toFloat() / observed.size.toFloat()
            val inverse = image.pose.inverse()
            val errors = mutableListOf<Float>()
            for ((u, v, pointId) in coveredObs) {
                val point = cloudPointsMap[pointId]?.xyz ?: continue
                val pc = inverse.transformPoint(point)
                if (pc.z <= 0.1f) continue
                val proj = cameraModel.project(pc) ?: continue
                val (du, dv) = camera.distortion.distort(proj.u, proj.v, cameraModel)
                errors += hypot(du - u, dv - v)
            }
            if (errors.isNotEmpty()) {
                errors.sort()
                reprojectionMedians += errors[errors.size / 2]
            }
            val view = renderer.render(cloud, image.pose, cameraModel, 160, 120)
            val originalView = renderer.render(originalCloud, image.pose, cameraModel, 160, 120)
            renderCoverages += view.coverageRatio
            renderUnknowns += view.unknownRatio
            renderedSamples += view.renderedPointCount
            val realImage = File(root, "images/${image.name}")
            if (realImage.isFile) {
                val real = ImageIO.read(realImage)
                if (real != null) {
                    val scaled = BufferedImage(160, 120, BufferedImage.TYPE_INT_RGB)
                    val g = scaled.createGraphics()
                    g.setRenderingHint(
                        java.awt.RenderingHints.KEY_INTERPOLATION,
                        java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR
                    )
                    g.drawImage(real, 0, 0, 160, 120, null)
                    g.dispose()
                    meanColorError(view, scaled)?.let { colorErrors += it }
                    meanColorError(originalView, scaled)?.let { originalColorErrors += it }
                }
            }
            if (saveExample) {
                saveExample = false
                val bytes = Base64.getDecoder().decode(PngImageEncoder.encodeView(view, debug = true))
                File(outDir, "heldout_${image.name.substringBefore('.')}_virtual.png").writeBytes(bytes)
            }
        }
        val meanReprojection = reprojectionMedians.average().toFloat()
        val maxMedianReprojection = reprojectionMedians.maxOrNull() ?: 0f
        val meanObsCoverage = observedCoverage.average().toFloat()
        val minObsCoverage = observedCoverage.minOrNull() ?: 0f
        val meanRenderCoverage = renderCoverages.average().toFloat()
        val meanRenderUnknown = renderUnknowns.average().toFloat()
        val summary = buildString {
            appendLine("dataset=COLMAP $datasetName (public outdoor multi-view)")
            appendLine("images=${images.size} input=${inputIds.size} heldOut=${heldOut.size}")
            appendLine("points3D=${points.size} cloudPoints=${cloud.size}")
            appendLine("fusedPoints=$fusedPointCount/${cloud.size}")
            appendLine("medianReprojPxMean=${fmt(meanReprojection)}")
            appendLine("medianReprojPxMaxView=${fmt(maxMedianReprojection)}")
            appendLine("observedCloudCoverageMean=${fmt(meanObsCoverage)}")
            appendLine("observedCloudCoverageMin=${fmt(minObsCoverage)}")
            appendLine("renderCoverageMean=${fmt(meanRenderCoverage)}")
            appendLine("renderUnknownMean=${fmt(meanRenderUnknown)}")
            appendLine("renderedPointsMean=${renderedSamples.average().toFloat()}")
            appendLine("colorMaeMeanOriginal=${fmt(originalColorErrors.average().toFloat())}")
            appendLine("colorMaeMeanFused=${fmt(colorErrors.average().toFloat())}")
            appendLine("colorMaeMean=${fmt(colorErrors.average().toFloat())}")
        }
        println(summary)
        File(outDir, "summary.txt").writeText(summary, Charsets.UTF_8)
        assertTrue("Reprojection error too high: $meanReprojection", meanReprojection < 5f)
        assertTrue("Observed reconstruction coverage too low: $meanObsCoverage", meanObsCoverage > 0.90f)
        assertTrue("Virtual render coverage too low: $meanRenderCoverage", meanRenderCoverage > 0.05f)
        assertTrue("Render unknown ratio too high: $meanRenderUnknown", meanRenderUnknown < 0.98f)
        assertTrue("Color error too high: ${colorErrors.average()}", colorErrors.isEmpty() || colorErrors.average() < 80.0)
        assertTrue("Expected multi-view color fusion to reduce color error", fusedPointCount > 0 &&
            (originalColorErrors.isEmpty() || colorErrors.average() <= originalColorErrors.average() + 0.5))
    }

    private fun meanColorError(view: com.scenecue.spatial.core.VirtualView, real: BufferedImage): Float? {
        var sum = 0.0
        var count = 0
        for (y in 0 until view.height) {
            for (x in 0 until view.width) {
                if (!view.isObserved(x, y)) continue
                val a = view.argbAt(x, y)
                val b = real.getRGB(x, y)
                sum += kotlin.math.abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF))
                sum += kotlin.math.abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF))
                sum += kotlin.math.abs((a and 0xFF) - (b and 0xFF))
                count += 3
            }
        }
        return if (count > 0) (sum / count).toFloat() else null
    }

    private fun loadSubsampledImage(file: File, maxDimension: Int): BufferedImage? {
        return runCatching {
            val input = ImageIO.createImageInputStream(file) ?: return@runCatching null
            input.use { stream ->
                val readers = ImageIO.getImageReaders(stream)
                if (!readers.hasNext()) return@use null
                val reader = readers.next()
                try {
                    reader.input = stream
                    val width = reader.getWidth(0)
                    val height = reader.getHeight(0)
                    val step = ((maxOf(width, height) + maxDimension - 1) / maxDimension).coerceAtLeast(1)
                    val param: ImageReadParam = reader.defaultReadParam
                    param.setSourceSubsampling(step, step, 0, 0)
                    reader.read(0, param)
                } finally {
                    reader.dispose()
                }
            }
        }.getOrNull()
    }

    private fun parseCamera(file: File): ColmapCamera {
        val line = file.readLines().first { it.isNotBlank() && !it.startsWith("#") }
        val parts = line.split(Regex("\\s+"))
        val model = parts[1]
        val width = parts[2].toInt()
        val height = parts[3].toInt()
        return when {
            model == "SIMPLE_RADIAL" || model == "RADIAL" -> {
                val f = parts[4].toFloat()
                val cx = parts[5].toFloat()
                val cy = parts[6].toFloat()
                val k1 = parts.getOrNull(7)?.toFloatOrNull() ?: 0f
                val k2 = parts.getOrNull(8)?.toFloatOrNull() ?: 0f
                ColmapCamera(
                    model = CameraModel(fx = f, fy = f, cx = cx, cy = cy, width = width, height = height),
                    distortion = CameraDistortion(k1 = k1, k2 = k2, p1 = 0f, p2 = 0f)
                )
            }
            model == "SIMPLE_PINHOLE" -> {
                val f = parts[4].toFloat()
                val cx = parts[5].toFloat()
                val cy = parts[6].toFloat()
                ColmapCamera(
                    model = CameraModel(fx = f, fy = f, cx = cx, cy = cy, width = width, height = height),
                    distortion = CameraDistortion(0f, 0f, 0f, 0f)
                )
            }
            else -> {
                // PINHOLE / OPENCV: fx fy cx cy [k1 k2 p1 p2 ...]
                val fx = parts[4].toFloat()
                val fy = parts[5].toFloat()
                val cx = parts[6].toFloat()
                val cy = parts[7].toFloat()
                ColmapCamera(
                    model = CameraModel(fx = fx, fy = fy, cx = cx, cy = cy, width = width, height = height),
                    distortion = CameraDistortion(
                        k1 = parts.getOrNull(8)?.toFloatOrNull() ?: 0f,
                        k2 = parts.getOrNull(9)?.toFloatOrNull() ?: 0f,
                        p1 = parts.getOrNull(10)?.toFloatOrNull() ?: 0f,
                        p2 = parts.getOrNull(11)?.toFloatOrNull() ?: 0f
                    )
                )
            }
        }
    }

    private fun parseImages(file: File, camera: CameraModel): List<ColmapImage> {
        val lines = file.readLines()
        val result = mutableListOf<ColmapImage>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i].trim()
            if (line.isEmpty() || line.startsWith("#")) {
                i++
                continue
            }
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 10) {
                val id = parts[0].toInt()
                val qw = parts[1].toFloat()
                val qx = parts[2].toFloat()
                val qy = parts[3].toFloat()
                val qz = parts[4].toFloat()
                val tx = parts[5].toFloat()
                val ty = parts[6].toFloat()
                val tz = parts[7].toFloat()
                val name = parts[9]
                val rotationCw = rotationFromQuaternion(qx, qy, qz, qw)
                val translationCw = Vec3(tx, ty, tz)
                val rotationWc = rotationCw.transpose()
                val translationWc = rotationWc * translationCw * -1f
                val pose = PoseWC(rotationWc, translationWc)
                val observations = mutableListOf<Triple<Float, Float, Int>>()
                i++
                if (i < lines.size) {
                    val obsTokens = lines[i].trim().split(Regex("\\s+"))
                    var j = 0
                    while (j + 2 < obsTokens.size) {
                        val u = obsTokens[j].toFloatOrNull()
                        val v = obsTokens[j + 1].toFloatOrNull()
                        val pointId = obsTokens[j + 2].toIntOrNull()
                        if (u != null && v != null && pointId != null) {
                            observations += Triple(u, v, pointId)
                        }
                        j += 3
                    }
                }
                result += ColmapImage(id = id, name = name, pose = pose, observations = observations)
            }
            i++
        }
        return result
    }

    private fun parsePoints(file: File): Map<Int, ColmapPoint> {
        val result = HashMap<Int, ColmapPoint>()
        for (line in file.readLines()) {
            if (line.isBlank() || line.startsWith("#")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size < 8) continue
            val id = parts[0].toIntOrNull() ?: continue
            val x = parts[1].toFloatOrNull() ?: continue
            val y = parts[2].toFloatOrNull() ?: continue
            val z = parts[3].toFloatOrNull() ?: continue
            val r = parts[4].toIntOrNull()?.coerceIn(0, 255) ?: 128
            val g = parts[5].toIntOrNull()?.coerceIn(0, 255) ?: 128
            val b = parts[6].toIntOrNull()?.coerceIn(0, 255) ?: 128
            val trackIds = HashSet<Int>()
            var j = 8
            while (j + 1 < parts.size) {
                val imageId = parts[j].toIntOrNull()
                if (imageId != null) trackIds += imageId
                j += 2
            }
            result[id] = ColmapPoint(
                id = id,
                xyz = Vec3(x, y, z),
                rgb = (0xFF shl 24) or (r shl 16) or (g shl 8) or b,
                trackImageIds = trackIds
            )
        }
        return result
    }

    private fun rotationFromQuaternion(qx: Float, qy: Float, qz: Float, qw: Float): com.scenecue.spatial.core.Mat3 {
        val len = kotlin.math.sqrt(qx * qx + qy * qy + qz * qz + qw * qw).coerceAtLeast(1e-8f)
        val x = qx / len
        val y = qy / len
        val z = qz / len
        val w = qw / len
        return com.scenecue.spatial.core.Mat3(
            1f - 2f * (y * y + z * z), 2f * (x * y - z * w), 2f * (x * z + y * w),
            2f * (x * y + z * w), 1f - 2f * (x * x + z * z), 2f * (y * z - x * w),
            2f * (x * z - y * w), 2f * (y * z + x * w), 1f - 2f * (x * x + y * y)
        )
    }

    private fun fmt(value: Float): String = String.format(Locale.US, "%.4f", value)
}
