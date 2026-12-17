package com.scenecue.platform.ar

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Pose as ArPose
import com.google.ar.core.TrackingState
import com.scenecue.domain.model.CameraIntrinsics as DomainCameraIntrinsics
import com.scenecue.domain.model.Pose as ContractPose
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.spatial.ar.ArCoreCoordinateMath
import com.scenecue.spatial.contract.CalibrationMetadata
import com.scenecue.spatial.contract.DepthAlignmentMetadata
import com.scenecue.spatial.contract.DepthBuffer
import com.scenecue.spatial.contract.DetectedPlane
import com.scenecue.spatial.contract.ImuAttitude
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.PlaneOrientation
import com.scenecue.spatial.contract.RgbFrameMetadata
import com.scenecue.spatial.contract.SpatialObservationFrame
import com.scenecue.spatial.contract.SpatialObservationQuality
import com.scenecue.spatial.contract.SpatialSessionState
import kotlin.math.abs
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer

object ArCoreObservationMapper {

    fun mapTracking(state: TrackingState): TrackingStatus = when (state) {
        TrackingState.TRACKING -> TrackingStatus.TRACKING
        TrackingState.PAUSED -> TrackingStatus.PAUSED
        TrackingState.STOPPED -> TrackingStatus.STOPPED
    }

    /**
     * Camera pose conversion: ARCore camera axes (x right, y up, z back) -> contract CV axes
     * (x right, y down, z forward). World axes remain ARCore right-handed Y-up metres.
     */
    fun mapCameraPose(pose: ArPose): ContractPose {
        val q = ArCoreCoordinateMath.arToCvQuaternion(pose.qx(), pose.qy(), pose.qz(), pose.qw())
        return ContractPose(
            tx = pose.tx(),
            ty = pose.ty(),
            tz = pose.tz(),
            qx = q[0],
            qy = q[1],
            qz = q[2],
            qw = q[3]
        )
    }

    /** World-frame pose (e.g. plane center pose): keep ARCore world axes unchanged. */
    fun mapWorldPose(pose: ArPose): ContractPose = ContractPose(
        tx = pose.tx(),
        ty = pose.ty(),
        tz = pose.tz(),
        qx = pose.qx(),
        qy = pose.qy(),
        qz = pose.qz(),
        qw = pose.qw()
    )

    fun mapIntrinsics(intrinsics: com.google.ar.core.CameraIntrinsics): DomainCameraIntrinsics {
        val focal = intrinsics.focalLength
        val principal = intrinsics.principalPoint
        val dims = intrinsics.imageDimensions
        return DomainCameraIntrinsics(
            fx = focal[0],
            fy = focal[1],
            cx = principal[0],
            cy = principal[1],
            width = dims[0],
            height = dims[1]
        )
    }

    fun mapPlanes(planes: Collection<Plane>): List<DetectedPlane> = planes.mapNotNull { plane ->
        if (plane.trackingState != TrackingState.TRACKING) return@mapNotNull null
        val orientation = when (plane.type) {
            Plane.Type.HORIZONTAL_UPWARD_FACING -> PlaneOrientation.HORIZONTAL_UPWARD
            Plane.Type.HORIZONTAL_DOWNWARD_FACING -> PlaneOrientation.HORIZONTAL_DOWNWARD
            Plane.Type.VERTICAL -> PlaneOrientation.VERTICAL
            else -> PlaneOrientation.VERTICAL
        }
        DetectedPlane(
            planeId = "plane-${plane.hashCode()}",
            orientation = orientation,
            centerPose = mapWorldPose(plane.centerPose),
            extentX = plane.extentX,
            extentZ = plane.extentZ
        )
    }

    fun readDepthRaw(image: android.media.Image): ShortArray? {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val shorts: ShortBuffer = buffer.order(ByteOrder.nativeOrder()).asShortBuffer()
        val out = ShortArray(width * height)
        val pixelStrideShorts = (plane.pixelStride / 2).coerceAtLeast(1)
        val rowStrideShorts = (plane.rowStride / 2).coerceAtLeast(width * pixelStrideShorts)
        if (shorts.remaining() >= width * height &&
            pixelStrideShorts == 1 &&
            rowStrideShorts == width
        ) {
            shorts.get(out)
            return out
        }
        val needed = (height - 1) * rowStrideShorts + (width - 1) * pixelStrideShorts + 1
        if (shorts.remaining() < needed) return null
        for (y in 0 until height) {
            val rowStart = y * rowStrideShorts
            for (x in 0 until width) {
                out[y * width + x] = shorts.get(rowStart + x * pixelStrideShorts)
            }
        }
        return out
    }

    fun readConfidenceRaw(image: android.media.Image?): ByteArray? {
        if (image == null) return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val plane = image.planes.firstOrNull() ?: return null
        val buffer = plane.buffer.duplicate()
        buffer.rewind()
        val out = ByteArray(width * height)
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride.coerceAtLeast(1)
        val needed = (height - 1) * rowStride + (width - 1) * pixelStride + 1
        if (buffer.remaining() < needed) return null
        for (y in 0 until height) {
            val rowStart = y * rowStride
            for (x in 0 until width) {
                out[y * width + x] = buffer.get(rowStart + x * pixelStride)
            }
        }
        return out
    }

    fun yuv420ToJpeg(image: android.media.Image, quality: Int = 70): ByteArray? {
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0 || image.planes.size < 3) return null
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val ySize = width * height
        val nv21 = ByteArray(ySize + width * height / 2)
        var pos = 0
        for (row in 0 until height) {
            val rowStart = row * yPlane.rowStride
            for (col in 0 until width) {
                nv21[pos++] = yBuffer.get(rowStart + col * yPlane.pixelStride)
            }
        }
        val chromaHeight = height / 2
        val chromaWidth = width / 2
        for (row in 0 until chromaHeight) {
            for (col in 0 until chromaWidth) {
                val uIndex = row * uPlane.rowStride + col * uPlane.pixelStride
                val vIndex = row * vPlane.rowStride + col * vPlane.pixelStride
                nv21[pos++] = vBuffer.get(vIndex)
                nv21[pos++] = uBuffer.get(uIndex)
            }
        }
        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream()
        val ok = yuv.compressToJpeg(Rect(0, 0, width, height), quality, out)
        return if (ok) out.toByteArray() else null
    }

    data class DepthSample(
        val depth: DepthBuffer?,
        val depthInfo: String,
        val confidenceInfo: String,
        val nonzeroCount: Int,
        val totalCount: Int,
        val sourceWidth: Int = 0,
        val sourceHeight: Int = 0,
        val depthTimestampNs: Long? = null,
        val confidenceTimestampNs: Long? = null,
        val confidenceMean: Float = 0f,
        val confidenceHighRatio: Float = 0f,
        val confidenceAvailable: Boolean = false
    ) {
        val validRatio: Float get() = if (totalCount > 0) nonzeroCount.toFloat() / totalCount else 0f
    }

    /**
     * Acquires depth16 + raw confidence from the ARCore Frame and resamples them to the
     * current camera image/intrinsics dimensions so DepthBuffer matches SpatialObservationFrame.intrinsics.
     */
    fun sampleDepthAndConfidence(
        frame: Frame,
        targetWidth: Int,
        targetHeight: Int
    ): DepthSample {
        var depthInfo = "depth16=not-yet-available"
        var confidenceInfo = "rawConfidence=not-yet-available"
        var depthBuffer: DepthBuffer? = null
        var nonzero = 0
        var total = 0
        var rawDepth: ShortArray? = null
        var rawDepthW = 0
        var rawDepthH = 0
        var depthTimestampNs: Long? = null
        try {
            val depthImage = frame.acquireDepthImage16Bits()
            try {
                rawDepthW = depthImage.width
                rawDepthH = depthImage.height
                depthTimestampNs = depthImage.timestamp
                rawDepth = readDepthRaw(depthImage)
                total = rawDepth?.size ?: 0
                if (rawDepth != null) {
                    for (value in rawDepth) {
                        if (value.toInt() and 0xFFFF != 0) nonzero++
                    }
                }
                depthInfo = "depth16=${depthImage.width}x${depthImage.height} format=${depthImage.format} " +
                    "planes=${depthImage.planes.size} nonzero=$nonzero/$total tsNs=$depthTimestampNs"
            } finally {
                depthImage.close()
            }
        } catch (e: Throwable) {
            depthInfo = if (e is com.google.ar.core.exceptions.NotYetAvailableException) {
                "depth16=not-yet-available"
            } else {
                "depth16=err:${e.javaClass.simpleName}:${e.message}"
            }
        }
        var rawConfidence: ByteArray? = null
        var rawConfW = 0
        var rawConfH = 0
        var confidenceTimestampNs: Long? = null
        var confidenceMean = 0f
        var confidenceHighRatio = 0f
        var confidenceAvailable = false
        try {
            val confidenceImage = frame.acquireRawDepthConfidenceImage()
            try {
                rawConfW = confidenceImage.width
                rawConfH = confidenceImage.height
                confidenceTimestampNs = confidenceImage.timestamp
                rawConfidence = readConfidenceRaw(confidenceImage)
                if (rawConfidence != null && rawConfidence.isNotEmpty()) {
                    var sum = 0L
                    var high = 0
                    for (b in rawConfidence) {
                        val v = b.toInt() and 0xFF
                        sum += v
                        if (v >= 128) high++
                    }
                    confidenceMean = (sum.toFloat() / rawConfidence.size) / 255f
                    confidenceHighRatio = high.toFloat() / rawConfidence.size
                    confidenceAvailable = true
                }
                confidenceInfo = "rawConfidence=${confidenceImage.width}x${confidenceImage.height} " +
                    "format=${confidenceImage.format} bytes=${rawConfidence?.size ?: 0} " +
                    "mean=${String.format(java.util.Locale.US, "%.2f", confidenceMean)} " +
                    "highRatio=${String.format(java.util.Locale.US, "%.2f", confidenceHighRatio)} " +
                    "tsNs=$confidenceTimestampNs"
            } finally {
                confidenceImage.close()
            }
        } catch (e: Throwable) {
            confidenceInfo = if (e is com.google.ar.core.exceptions.NotYetAvailableException) {
                "rawConfidence=not-yet-available"
            } else {
                "rawConfidence=err:${e.javaClass.simpleName}:${e.message}"
            }
        }
        if (rawDepth != null && rawDepthW > 0 && rawDepthH > 0) {
            val confSameSize = rawConfidence?.takeIf {
                rawConfW == rawDepthW && rawConfH == rawDepthH && it.size >= rawDepthW * rawDepthH
            }
            val resampled = ArCoreCoordinateMath.resampleDepthNearest(
                depth = rawDepth,
                srcW = rawDepthW,
                srcH = rawDepthH,
                confidence = confSameSize,
                dstW = targetWidth,
                dstH = targetHeight
            )
            depthBuffer = DepthBuffer(
                width = targetWidth,
                height = targetHeight,
                depthMm = resampled.depthMm,
                confidence = resampled.confidence
            )
        }
        return DepthSample(
            depth = depthBuffer,
            depthInfo = depthInfo,
            confidenceInfo = confidenceInfo,
            nonzeroCount = nonzero,
            totalCount = total,
            sourceWidth = rawDepthW,
            sourceHeight = rawDepthH,
            depthTimestampNs = depthTimestampNs,
            confidenceTimestampNs = confidenceTimestampNs,
            confidenceMean = confidenceMean,
            confidenceHighRatio = confidenceHighRatio,
            confidenceAvailable = confidenceAvailable
        )
    }

    fun buildQuality(
        tracking: TrackingStatus,
        sessionState: SpatialSessionState,
        rgbAvailable: Boolean,
        rgbTimestampNs: Long?,
        depthSample: DepthSample,
        targetWidth: Int,
        targetHeight: Int
    ): SpatialObservationQuality {
        val deltaMs = if (rgbTimestampNs != null && depthSample.depthTimestampNs != null) {
            abs(rgbTimestampNs - depthSample.depthTimestampNs) / 1_000_000f
        } else {
            null
        }
        val depthAvailable = depthSample.depth != null
        val aligned = depthAvailable &&
            depthSample.depth?.width == targetWidth &&
            depthSample.depth?.height == targetHeight
        return SpatialObservationQuality(
            tracking = tracking,
            sessionState = sessionState,
            rgbAvailable = rgbAvailable,
            depthAvailable = depthAvailable,
            depthValidRatio = depthSample.validRatio,
            depthConfidenceMean = depthSample.confidenceMean,
            depthConfidenceHighRatio = depthSample.confidenceHighRatio,
            rgbDepthTimestampDeltaMs = deltaMs,
            timestampsAligned = deltaMs != null && deltaMs <= 34f,
            depthToRgbAligned = aligned
        )
    }

    fun buildObservation(
        frameId: Long,
        timestampNs: Long,
        tracking: TrackingStatus,
        arPose: ArPose,
        intrinsics: com.google.ar.core.CameraIntrinsics,
        depth: DepthBuffer?,
        planes: List<DetectedPlane>,
        imu: ImuAttitude?,
        subjects2D: List<ObservedSubject2D>,
        keyframeJpeg: ByteArray?,
        rgb: RgbFrameMetadata? = null,
        depthAlignment: DepthAlignmentMetadata? = null,
        calibration: CalibrationMetadata = CalibrationMetadata(),
        sessionState: SpatialSessionState = SpatialSessionState.RUNNING,
        quality: SpatialObservationQuality? = null
    ): SpatialObservationFrame {
        return SpatialObservationFrame(
            frameId = frameId,
            timestampNs = timestampNs,
            tracking = tracking,
            cameraPose = mapCameraPose(arPose),
            intrinsics = mapIntrinsics(intrinsics),
            depth = depth,
            planes = planes,
            imu = imu,
            subjects2D = subjects2D,
            keyframeRgbJpeg = keyframeJpeg,
            rgb = rgb,
            depthAlignment = depthAlignment,
            calibration = calibration,
            sessionState = sessionState,
            quality = quality
        )
    }
}
