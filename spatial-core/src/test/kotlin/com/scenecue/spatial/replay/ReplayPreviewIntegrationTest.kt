package com.scenecue.spatial.replay

import com.scenecue.spatial.core.CloudAccumulator
import com.scenecue.spatial.core.VirtualView
import com.scenecue.spatial.core.VirtualViewRenderer
import com.scenecue.spatial.core.ViewpointSampler
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * M1 integration over a real Part-1 observation dump. Runs only when SCENECUE_REPLAY_DIR
 * (or -Dscenecue.replay.dir) points to an observation_dumps/session-* directory.
 * Writes three virtual-view PNGs + masks + metrics.json under build/reports/virtual_views.
 */
class ReplayPreviewIntegrationTest {

    @Test
    fun renderThreeVirtualViewsFromRealObservationDump() {
        val dumpPath = System.getProperty("scenecue.replay.dir")
            ?: System.getenv("SCENECUE_REPLAY_DIR")
        assumeTrue(
            "Set SCENECUE_REPLAY_DIR to a real observation dump directory to run this test",
            !dumpPath.isNullOrBlank() && File(dumpPath).isDirectory
        )
        val dumpDir = File(dumpPath!!)
        val loader = ObservationDumpLoader(dumpDir)
        val allFrames = loader.loadFrames()
        val eligible = loader.loadEligibleFrames(maxFrames = 10, requireTimestampAligned = true)
        assertTrue("No eligible TRACKING frames with depth/keyframe", eligible.isNotEmpty())

        val hasAlignment = allFrames.any { it.hasDepthAlignment }
        val legacySourceSize = if (!hasAlignment && eligible.first().depthWidth == 640 && eligible.first().depthHeight == 480) {
            160 to 90
        } else {
            null
        }
        val rgbdFrames = eligible.mapNotNull { loader.loadRgbd(it, legacySourceSize) }
        assertTrue("No RGB-D frames could be loaded", rgbdFrames.isNotEmpty())

        val cloud = CloudAccumulator(voxelSizeMeters = 0.05f, maxPoints = 60_000)
            .fuse(rgbdFrames, sampleStride = 1)
        assertTrue("Point cloud too small: ${cloud.size}", cloud.size > 200)
        val target = cloud.centroid() ?: error("cloud has no centroid")

        val original = eligible.first()
        val views = ViewpointSampler.orbitViews(original.pose, target)
        val renderer = VirtualViewRenderer()
        val outDir = File("build/reports/virtual_views/${dumpDir.name}").apply { mkdirs() }

        val metrics = StringBuilder()
        metrics.appendLine("{")
        metrics.appendLine("  \"dump\": \"${dumpDir.name}\",")
        metrics.appendLine("  \"cloudPoints\": ${cloud.size},")
        metrics.appendLine("  \"sourceFrames\": ${cloud.sourceFrameIds.size},")
        metrics.appendLine("  \"targetWorld\": [${target.x}, ${target.y}, ${target.z}],")
        metrics.appendLine("  \"views\": [")
        var previous: VirtualView? = null
        views.forEachIndexed { index, sampled ->
            val view = renderer.render(
                cloud = cloud,
                virtualPose = sampled.pose,
                sourceCamera = original.intrinsics,
                width = 320,
                height = 240
            )
            assertTrue("view $index has no observed pixels", view.observedPixelCount > 0)
            assertTrue(view.coverageRatio in 0f..1f)
            assertTrue(view.unknownRatio in 0f..1f)
            assertTrue(view.previewConfidence in 0f..1f)
            val prefix = "view_${index}_${sampled.label}"
            writePng(File(outDir, "$prefix.png"), view.exportDebugArgb(), view.width, view.height)
            writeMaskPng(File(outDir, "${prefix}_observed_mask.png"), view)
            val pose = sampled.pose
            val comma = if (index < views.lastIndex) "," else ""
            metrics.appendLine(
                "    {\"index\": $index, \"label\": \"${sampled.label}\", " +
                    "\"cameraPos\": [${pose.translation.x}, ${pose.translation.y}, ${pose.translation.z}], " +
                    "\"coverage\": ${view.coverageRatio}, \"unknown\": ${view.unknownRatio}, " +
                    "\"previewConfidence\": ${view.previewConfidence}, " +
                    "\"observedPixels\": ${view.observedPixelCount}, " +
                    "\"renderedPoints\": ${view.renderedPointCount}}$comma"
            )
            previous?.let { prev ->
                assertTrue(
                    "view $index is too similar to previous view",
                    diffPixels(prev, view) > 100
                )
            }
            previous = view
        }
        metrics.appendLine("  ]")
        metrics.appendLine("}")
        File(outDir, "metrics.json").writeText(metrics.toString(), Charsets.UTF_8)
        println("REPLAY_VIEW_OUT=${outDir.absolutePath}")
        println(metrics.toString())
    }

    private fun writePng(file: File, argb: IntArray, width: Int, height: Int) {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, width, height, argb, 0, width)
        ImageIO.write(image, "png", file)
    }

    private fun writeMaskPng(file: File, view: VirtualView) {
        val argb = IntArray(view.width * view.height)
        for (y in 0 until view.height) {
            for (x in 0 until view.width) {
                argb[y * view.width + x] = if (view.isObserved(x, y)) {
                    0xFFFFFFFF.toInt()
                } else {
                    0xFF000000.toInt()
                }
            }
        }
        writePng(file, argb, view.width, view.height)
    }

    private fun diffPixels(a: VirtualView, b: VirtualView): Int {
        var count = 0
        for (y in 0 until a.height) {
            for (x in 0 until a.width) {
                if (a.isObserved(x, y) != b.isObserved(x, y) || a.argbAt(x, y) != b.argbAt(x, y)) {
                    count++
                }
            }
        }
        return count
    }
}
