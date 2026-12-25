package com.scenecue.spatial.replay

import com.scenecue.spatial.core.CameraModel
import com.scenecue.spatial.core.PoseWC
import com.scenecue.spatial.core.RgbdFrame
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class DumpFrame(
    val frameId: Long,
    val timestampNs: Long,
    val tracking: String,
    val sessionState: String,
    val pose: PoseWC,
    val intrinsics: CameraModel,
    val depthWidth: Int,
    val depthHeight: Int,
    val depthFile: String?,
    val confidenceFile: String?,
    val keyframeFile: String?,
    val hasDepthAlignment: Boolean,
    val sourceDepthWidth: Int,
    val sourceDepthHeight: Int,
    val depthToRgbAligned: Boolean,
    val timestampsAligned: Boolean,
    val depthValidRatio: Float,
    val timestampDeltaMs: Float?
)

/**
 * Pure-JVM loader for the offline observation dump produced by Part 1.
 * It reads frames.jsonl + depth/confidence binaries + keyframe JPEGs, without Android.
 */
class ObservationDumpLoader(private val rootDir: File) {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun loadFrames(): List<DumpFrame> {
        val framesFile = File(rootDir, "frames.jsonl")
        if (!framesFile.isFile) return emptyList()
        return framesFile.readLines(Charsets.UTF_8)
            .mapNotNull { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@mapNotNull null
                runCatching { parseFrame(json.parseToJsonElement(trimmed).jsonObject) }.getOrNull()
            }
    }

    fun loadEligibleFrames(
        maxFrames: Int = 10,
        requireTimestampAligned: Boolean = true
    ): List<DumpFrame> {
        return loadFrames().filter { frame ->
            frame.tracking == "TRACKING" &&
                frame.sessionState == "RUNNING" &&
                frame.depthFile != null &&
                frame.keyframeFile != null &&
                frame.depthWidth > 0 &&
                frame.depthHeight > 0 &&
                frame.depthValidRatio >= 0.02f &&
                frame.depthToRgbAligned &&
                (!requireTimestampAligned || frame.timestampsAligned)
        }.take(maxFrames.coerceAtLeast(1))
    }

    fun loadRgbd(
        frame: DumpFrame,
        legacySourceSize: Pair<Int, Int>? = null
    ): RgbdFrame? {
        val depthRel = frame.depthFile ?: return null
        val depthFile = File(rootDir, depthRel)
        if (!depthFile.isFile) return null
        val width = frame.depthWidth
        val height = frame.depthHeight
        if (width <= 0 || height <= 0) return null
        val expected = width * height
        val depthBytes = runCatching { depthFile.readBytes() }.getOrNull() ?: return null
        if (depthBytes.size < expected * 2) return null
        val depthMm = ShortArray(expected)
        ByteBuffer.wrap(depthBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(depthMm)

        val confidence = frame.confidenceFile?.let { rel ->
            val file = File(rootDir, rel)
            if (!file.isFile) return@let null
            runCatching { file.readBytes() }.getOrNull()?.takeIf { it.size >= expected }
        }

        var rgba: IntArray? = null
        var rgbWidth = 0
        var rgbHeight = 0
        frame.keyframeFile?.let { rel ->
            val file = File(rootDir, rel)
            if (file.isFile) {
                runCatching {
                    val image = ImageIO.read(file)
                    if (image != null) {
                        rgbWidth = image.width
                        rgbHeight = image.height
                        rgba = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
                    }
                }
            }
        }

        val sourceW: Int
        val sourceH: Int
        if (frame.hasDepthAlignment && frame.sourceDepthWidth > 0 && frame.sourceDepthHeight > 0) {
            sourceW = frame.sourceDepthWidth
            sourceH = frame.sourceDepthHeight
        } else if (legacySourceSize != null) {
            sourceW = legacySourceSize.first
            sourceH = legacySourceSize.second
        } else {
            sourceW = width
            sourceH = height
        }

        return RgbdFrame(
            frameId = frame.frameId,
            pose = frame.pose,
            intrinsics = frame.intrinsics,
            depthWidth = width,
            depthHeight = height,
            depthMm = depthMm,
            confidence = confidence,
            rgbArgb = rgba,
            rgbWidth = rgbWidth,
            rgbHeight = rgbHeight,
            sourceDepthWidth = sourceW,
            sourceDepthHeight = sourceH
        )
    }

    private fun parseFrame(obj: JsonObject): DumpFrame? {
        val poseObj = obj["cameraPose"]?.takeIf { it !is JsonNull }?.jsonObject ?: return null
        val pose = PoseWC.fromQuaternion(
            tx = poseObj.float("tx") ?: 0f,
            ty = poseObj.float("ty") ?: 0f,
            tz = poseObj.float("tz") ?: 0f,
            qx = poseObj.float("qx") ?: 0f,
            qy = poseObj.float("qy") ?: 0f,
            qz = poseObj.float("qz") ?: 0f,
            qw = poseObj.float("qw") ?: 1f
        )
        val intrObj = obj["intrinsics"]?.takeIf { it !is JsonNull }?.jsonObject ?: return null
        val camera = CameraModel(
            fx = intrObj.float("fx") ?: return null,
            fy = intrObj.float("fy") ?: return null,
            cx = intrObj.float("cx") ?: 0f,
            cy = intrObj.float("cy") ?: 0f,
            width = intrObj.int("width") ?: return null,
            height = intrObj.int("height") ?: return null
        )
        val depthObj = obj["depth"]?.takeIf { it is JsonObject }?.jsonObject
        val depthWidth = depthObj?.int("width") ?: camera.width
        val depthHeight = depthObj?.int("height") ?: camera.height
        val depthFile = depthObj?.get("file")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        val confidenceFile = depthObj?.get("confidenceFile")?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
        val alignObj = obj["depthAlignment"]?.takeIf { it is JsonObject }?.jsonObject
        val qualityObj = obj["quality"]?.takeIf { it is JsonObject }?.jsonObject
        return DumpFrame(
            frameId = obj.long("frameId") ?: 0L,
            timestampNs = obj.long("timestampNs") ?: 0L,
            tracking = obj.string("tracking") ?: "UNKNOWN",
            sessionState = obj.string("sessionState") ?: "RUNNING",
            pose = pose,
            intrinsics = camera,
            depthWidth = depthWidth,
            depthHeight = depthHeight,
            depthFile = depthFile,
            confidenceFile = confidenceFile,
            keyframeFile = obj.string("keyframeFile"),
            hasDepthAlignment = alignObj != null,
            sourceDepthWidth = alignObj?.int("sourceWidth") ?: 0,
            sourceDepthHeight = alignObj?.int("sourceHeight") ?: 0,
            depthToRgbAligned = alignObj?.bool("alignedToRgb")
                ?: qualityObj?.bool("depthToRgbAligned")
                ?: true,
            timestampsAligned = qualityObj?.bool("timestampsAligned") ?: true,
            depthValidRatio = qualityObj?.float("depthValidRatio") ?: 1f,
            timestampDeltaMs = qualityObj?.float("rgbDepthTimestampDeltaMs")
                ?: alignObj?.float("timestampDeltaFromRgbMs")
        )
    }

    private fun JsonObject.float(key: String): Float? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.floatOrNull

    private fun JsonObject.int(key: String): Int? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull

    private fun JsonObject.long(key: String): Long? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.longOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.booleanOrNull

    private fun JsonObject.string(key: String): String? =
        this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
}
