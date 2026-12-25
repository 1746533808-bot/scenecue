package com.scenecue.spatial.core

import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO

object PngImageEncoder {

    fun encodeArgb(width: Int, height: Int, argb: IntArray): String {
        require(width > 0 && height > 0) { "invalid image size" }
        require(argb.size >= width * height) { "argb buffer too small" }
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        image.setRGB(0, 0, width, height, argb, 0, width)
        val bytes = ByteArrayOutputStream().use { output ->
            check(ImageIO.write(image, "png", output)) { "PNG encoder unavailable" }
            output.toByteArray()
        }
        return Base64.getEncoder().encodeToString(bytes)
    }

    fun encodeView(view: VirtualView, debug: Boolean = true): String {
        val argb = if (debug) view.exportDebugArgb() else view.exportArgb()
        return encodeArgb(view.width, view.height, argb)
    }

    /** Color-coded support mask: unknown dark, observed green, low-confidence yellow, proxy blue. */
    fun encodeSupportMask(view: VirtualView): String {
        val mask = view.exportSupportMask()
        val argb = IntArray(view.width * view.height) { index ->
            when (mask[index]) {
                SupportMask.OBSERVED -> 0xFF2ECC71.toInt()
                SupportMask.LOW_CONFIDENCE -> 0xFFF1C40F.toInt()
                SupportMask.PROXY -> 0xFF3498DB.toInt()
                else -> 0xFF202020.toInt()
            }
        }
        return encodeArgb(view.width, view.height, argb)
    }
}

object PairwiseViews {

    fun fromCandidate(candidate: EvaluatedCandidate): PairwiseCandidateView {
        val framing = candidate.framing
        return PairwiseCandidateView(
            candidateId = candidate.id,
            label = candidate.label,
            renderImageBase64 = PngImageEncoder.encodeView(candidate.render.sceneView, debug = true),
            supportMaskImageBase64 = PngImageEncoder.encodeSupportMask(candidate.render.sceneView),
            targetImageBase64 = PngImageEncoder.encodeView(candidate.render.targetView, debug = true),
            geometry = PairwiseGeometrySnapshot(
                conservativeVisibility = candidate.visibility.conservativeVisibility,
                possibleVisibility = candidate.visibility.possibleVisibility,
                unknownRatio = candidate.visibility.unknownRatio,
                heightRatio = framing?.heightRatio,
                headroomRatio = framing?.headroomRatio,
                centerOffset = framing?.centerOffset,
                movementCost = candidate.movementCost,
                pathLengthMeters = candidate.path?.lengthMeters,
                hardConstraintsPassed = candidate.accepted && candidate.rejectionReasons.isEmpty(),
                acceptedByGeometry = candidate.accepted
            )
        )
    }
}
