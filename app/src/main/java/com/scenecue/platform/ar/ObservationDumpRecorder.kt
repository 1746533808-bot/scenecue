package com.scenecue.platform.ar

import com.scenecue.spatial.contract.CandidateSummary
import com.scenecue.spatial.contract.DepthBuffer
import com.scenecue.spatial.contract.RenderedCandidate
import com.scenecue.spatial.contract.SpatialCapabilities
import com.scenecue.spatial.contract.SpatialGuidanceState
import com.scenecue.spatial.contract.SpatialObservationFrame
import com.scenecue.spatial.contract.SpatialTier
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class ObservationDumpMetadata(
    val capabilities: SpatialCapabilities,
    val cameraConfig: String,
    val intrinsicsSummary: String,
    val device: String = "unknown",
    val android: String = "unknown",
    val notes: String = ""
)

data class ObservationDumpStats(
    val directory: String,
    val totalFrames: Int,
    val depthFrames: Int,
    val keyframeFrames: Int,
    val truncated: Boolean
)

/**
 * Writes a lightweight offline replay package for Part 2 (spatial-core):
 *   session.json      metadata + capabilities + summary/counters
 *   frames.jsonl      one SpatialObservationFrame metadata JSON per line (no binary payloads)
 *   depth/<id>.bin       raw little-endian uint16 millimetres, resampled to intrinsics resolution
 *   confidence/<id>.bin  raw depth confidence bytes (Y8), same resolution as depth
 *   keyframes/<id>.jpg   keyframe RGB (YUV_420_888 -> JPEG)
 */
class ObservationDumpRecorder(
    baseDir: File,
    private val metadata: ObservationDumpMetadata,
    private val maxFrames: Int = 1200,
    private val maxDepthFrames: Int = 45,
    private val maxKeyframes: Int = 45
) {
    private val startedAtMs = System.currentTimeMillis()
    private val sessionId: String = "session-" +
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(startedAtMs))
    val directory: File = File(baseDir, sessionId).apply { mkdirs() }
    private val depthDir = File(directory, "depth").apply { mkdirs() }
    private val confidenceDir = File(directory, "confidence").apply { mkdirs() }
    private val keyframesDir = File(directory, "keyframes").apply { mkdirs() }
    private val framesFile = File(directory, "frames.jsonl")
    private val sessionFile = File(directory, "session.json")
    private val executor = Executors.newSingleThreadExecutor()
    private val frameCounter = AtomicInteger(0)
    private val depthCounter = AtomicInteger(0)
    private val keyframeCounter = AtomicInteger(0)
    private val truncated = AtomicInteger(0)
    private val enqueued = AtomicLong(0)
    @Volatile
    private var finished = false

    init {
        writeSessionSummary(finishedAtMs = null, durationMs = 0L)
    }

    fun enqueue(frame: SpatialObservationFrame) {
        if (finished) return
        if (frameCounter.get() >= maxFrames) {
            truncated.set(1)
            return
        }
        val index = enqueued.incrementAndGet()
        if (index > maxFrames) {
            truncated.set(1)
            return
        }
        executor.execute {
            runCatching { writeFrame(frame) }
        }
    }

    private fun writeFrame(frame: SpatialObservationFrame) {
        val frameNumber = frameCounter.incrementAndGet()
        var depthRef: String? = null
        var confidenceRef: String? = null
        if (frame.depth != null && depthCounter.get() < maxDepthFrames) {
            val depth = frame.depth
            val depthFile = File(depthDir, "${frame.frameId}.bin")
            if (writeDepthBinary(depth, depthFile)) {
                depthRef = "depth/${depthFile.name}"
                depthCounter.incrementAndGet()
                val confidence = depth.copyConfidence()
                if (confidence != null) {
                    val confFile = File(confidenceDir, "${frame.frameId}.bin")
                    confFile.writeBytes(confidence)
                    confidenceRef = "confidence/${confFile.name}"
                }
            }
        }
        var keyframeRef: String? = null
        if (frame.hasKeyframe && keyframeCounter.get() < maxKeyframes) {
            val jpeg = frame.keyframeRgbJpeg
            if (jpeg != null) {
                val jpgFile = File(keyframesDir, "${frame.frameId}.jpg")
                jpgFile.writeBytes(jpeg)
                keyframeRef = "keyframes/${jpgFile.name}"
                keyframeCounter.incrementAndGet()
            }
        }
        val json = buildJsonObject {
            put("frameId", frame.frameId)
            put("timestampNs", frame.timestampNs)
            put("tracking", frame.tracking.name)
            put("sessionState", frame.sessionState.name)
            put("cameraPose", poseJson(frame.cameraPose.tx, frame.cameraPose.ty, frame.cameraPose.tz, frame.cameraPose.qx, frame.cameraPose.qy, frame.cameraPose.qz, frame.cameraPose.qw))
            put("intrinsics", buildJsonObject {
                put("fx", frame.intrinsics.fx)
                put("fy", frame.intrinsics.fy)
                put("cx", frame.intrinsics.cx)
                put("cy", frame.intrinsics.cy)
                put("width", frame.intrinsics.width)
                put("height", frame.intrinsics.height)
            })
            put("calibration", buildJsonObject {
                put("coordinateSystem", frame.calibration.coordinateSystem)
                put("cameraAxes", frame.calibration.cameraAxes)
                put("calibrationVersion", frame.calibration.calibrationVersion)
                put("distortionModel", frame.calibration.distortionModel)
                put("distortionCoefficients", buildJsonArray {
                    frame.calibration.distortionCoefficients.forEach { add(JsonPrimitive(it)) }
                })
            })
            frame.rgb?.let { rgb ->
                put("rgb", buildJsonObject {
                    put("width", rgb.width)
                    put("height", rgb.height)
                    put("rotationDegrees", rgb.rotationDegrees)
                    put("cropLeft", rgb.cropLeft)
                    put("cropTop", rgb.cropTop)
                    put("cropRight", rgb.cropRight)
                    put("cropBottom", rgb.cropBottom)
                    put("lensProfileId", rgb.lensProfileId)
                    put("timestampNs", rgb.timestampNs)
                })
            }
            frame.depthAlignment?.let { align ->
                put("depthAlignment", buildJsonObject {
                    put("mode", align.mode)
                    put("sourceWidth", align.sourceWidth)
                    put("sourceHeight", align.sourceHeight)
                    put("targetWidth", align.targetWidth)
                    put("targetHeight", align.targetHeight)
                    put("timestampNs", align.timestampNs?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("confidenceTimestampNs", align.confidenceTimestampNs?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("alignedToRgb", align.alignedToRgb)
                    put("timestampDeltaFromRgbMs", align.timestampDeltaFromRgbMs?.let { JsonPrimitive(it) } ?: JsonNull)
                })
            }
            frame.quality?.let { q ->
                put("quality", buildJsonObject {
                    put("tracking", q.tracking.name)
                    put("sessionState", q.sessionState.name)
                    put("rgbAvailable", q.rgbAvailable)
                    put("depthAvailable", q.depthAvailable)
                    put("depthValidRatio", q.depthValidRatio)
                    put("depthConfidenceMean", q.depthConfidenceMean)
                    put("depthConfidenceHighRatio", q.depthConfidenceHighRatio)
                    put("rgbDepthTimestampDeltaMs", q.rgbDepthTimestampDeltaMs?.let { JsonPrimitive(it) } ?: JsonNull)
                    put("timestampsAligned", q.timestampsAligned)
                    put("depthToRgbAligned", q.depthToRgbAligned)
                })
            }
            put("depth", if (frame.depth != null) {
                buildJsonObject {
                    put("width", frame.depth.width)
                    put("height", frame.depth.height)
                    put("unit", "mm")
                    put("file", depthRef)
                    put("confidenceFile", confidenceRef)
                    put("binary", "raw uint16 little-endian row-major")
                }
            } else {
                JsonNull
            })
            put("planes", buildJsonArray {
                frame.planes.forEach { plane ->
                    add(buildJsonObject {
                        put("planeId", plane.planeId)
                        put("orientation", plane.orientation.name)
                        put("centerPose", poseJson(plane.centerPose.tx, plane.centerPose.ty, plane.centerPose.tz, plane.centerPose.qx, plane.centerPose.qy, plane.centerPose.qz, plane.centerPose.qw))
                        put("extentX", plane.extentX)
                        put("extentZ", plane.extentZ)
                    })
                }
            })
            frame.imu?.let { imu ->
                put("imu", buildJsonObject {
                    put("rollDeg", imu.rollDeg)
                    put("pitchDeg", imu.pitchDeg)
                    put("yawDeg", imu.yawDeg)
                })
            }
            put("subjects2D", buildJsonArray {
                frame.subjects2D.forEach { subject ->
                    add(buildJsonObject {
                        put("subjectId", subject.subjectId)
                        put("label", subject.label)
                        put("confidence", subject.confidence)
                        put("isUserSelected", subject.isUserSelected)
                        put("box", buildJsonObject {
                            put("left", subject.box.left)
                            put("top", subject.box.top)
                            put("right", subject.box.right)
                            put("bottom", subject.box.bottom)
                        })
                    })
                }
            })
            put("keyframeFile", keyframeRef)
        }
        framesFile.appendText(json.toString() + "\n", Charsets.UTF_8)
    }

    private fun poseJson(tx: Float, ty: Float, tz: Float, qx: Float, qy: Float, qz: Float, qw: Float): JsonObject =
        buildJsonObject {
            put("tx", tx)
            put("ty", ty)
            put("tz", tz)
            put("qx", qx)
            put("qy", qy)
            put("qz", qz)
            put("qw", qw)
        }

    private fun writeDepthBinary(depth: DepthBuffer, file: File): Boolean {
        return runCatching {
            val expected = depth.width * depth.height
            if (expected <= 0 || depth.depthCount < expected) return false
            val depthCopy = depth.copyDepthMm()
            val buffer = ByteBuffer.allocate(expected * 2).order(ByteOrder.LITTLE_ENDIAN)
            val shorts = buffer.asShortBuffer()
            shorts.put(depthCopy, 0, expected)
            file.writeBytes(buffer.array())
            true
        }.getOrDefault(false)
    }

    private fun writeSessionSummary(finishedAtMs: Long?, durationMs: Long) {
        val json = buildJsonObject {
            put("formatVersion", "1.0")
            put("sessionId", sessionId)
            put("createdAtMs", startedAtMs)
            put("finishedAtMs", finishedAtMs)
            put("durationMs", durationMs)
            put("device", metadata.device)
            put("android", metadata.android)
            put("capabilities", buildJsonObject {
                put("tier", metadata.capabilities.tier.name)
                put("arCoreInstalled", metadata.capabilities.arCoreInstalled)
                put("depthSupported", metadata.capabilities.depthSupported)
                put("concurrentVideoSupported", metadata.capabilities.concurrentVideoSupported)
                put("reason", metadata.capabilities.reason)
            })
            put("cameraConfig", metadata.cameraConfig)
            put("intrinsics", metadata.intrinsicsSummary)
            put("notes", metadata.notes)
            put("coordinateConvention", "World: right-handed, +Y up, metres (ARCore world). cameraPose: T_WC with CV camera axes (+X right, +Y down, +Z forward). depth: millimetres, resampled to intrinsics width/height.")
            put("counts", buildJsonObject {
                put("frames", frameCounter.get())
                put("depthFrames", depthCounter.get())
                put("keyframeFrames", keyframeCounter.get())
            })
            put("truncated", truncated.get() != 0)
            put("files", buildJsonObject {
                put("framesJsonl", "frames.jsonl")
                put("depthDir", "depth")
                put("confidenceDir", "confidence")
                put("keyframesDir", "keyframes")
            })
        }
        sessionFile.writeText(json.toString(), Charsets.UTF_8)
    }

    fun finish(): ObservationDumpStats {
        if (finished) return stats()
        finished = true
        runCatching {
            executor.execute {
                runCatching {
                    writeSessionSummary(
                        finishedAtMs = System.currentTimeMillis(),
                        durationMs = System.currentTimeMillis() - startedAtMs
                    )
                }
            }
            executor.shutdown()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
        return stats()
    }

    fun stats(): ObservationDumpStats = ObservationDumpStats(
        directory = directory.absolutePath,
        totalFrames = frameCounter.get(),
        depthFrames = depthCounter.get(),
        keyframeFrames = keyframeCounter.get(),
        truncated = truncated.get() != 0
    )
}
