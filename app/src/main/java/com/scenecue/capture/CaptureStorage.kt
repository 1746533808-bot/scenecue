package com.scenecue.capture

import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal data class SceneFinalizeMeta(
    val sceneId: String,
    val sceneName: String,
    val sceneCreatedAtMs: Long,
    val finishedAtMs: Long,
    val sessionId: String,
    val sessionStartedAtMs: Long,
    val cameraConfig: String,
    val depthMode: String,
    val originPose: PoseWc?,
    val originSetAtMs: Long,
    val originSetAtNs: Long,
    val interrupted: Boolean,
    val deviceSummary: String,
    val manufacturer: String,
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val arCoreVersion: String,
    val appVersion: String
)

internal data class ExportResult(
    val success: Boolean,
    val uri: Uri?,
    val displayPath: String,
    val error: String? = null
)

internal object CaptureStorage {

    private val jsonPretty = Json { prettyPrint = true }

    fun isoTimestamp(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date(ms))

    fun sanitizeSceneName(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("[^A-Za-z0-9_\\-\\u4e00-\\u9fa5]+"), "_")
            .trim('_')
            .take(24)
        return cleaned.ifBlank { "scene" }
    }

    fun yuvToNv21(c: CapturedFrame): ByteArray {
        val w = c.width
        val h = c.height
        val out = ByteArray(w * h + w * h / 2)
        var pos = 0
        for (row in 0 until h) {
            val rowStart = row * c.yRowStride
            for (col in 0 until w) {
                val idx = rowStart + col * c.yPixelStride
                out[pos++] = if (idx in c.y.indices) c.y[idx] else 0
            }
        }
        val cw = w / 2
        val ch = h / 2
        for (row in 0 until ch) {
            for (col in 0 until cw) {
                val ui = row * c.uRowStride + col * c.uPixelStride
                val vi = row * c.vRowStride + col * c.vPixelStride
                out[pos++] = if (vi in c.v.indices) c.v[vi] else 0
                out[pos++] = if (ui in c.u.indices) c.u[ui] else 0
            }
        }
        return out
    }

    fun encodeJpeg(nv21: ByteArray, width: Int, height: Int, quality: Int): ByteArray? {
        val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
        val out = ByteArrayOutputStream()
        val ok = yuv.compressToJpeg(Rect(0, 0, width, height), quality, out)
        return if (ok) out.toByteArray() else null
    }

    /** Optional ARCore depth baseline: raw uint16 mm (+ uint8 confidence) at native depth resolution. */
    fun writeDepthFiles(dir: File, frameId: String, c: CapturedFrame): DepthRef? {
        val depthMm = c.depthMm ?: return null
        if (c.depthWidth <= 0 || c.depthHeight <= 0) return null
        val need = c.depthWidth * c.depthHeight
        if (depthMm.size < need) return null
        val depthRel = "depth/$frameId.bin"
        val depthFile = File(dir, depthRel)
        depthFile.parentFile?.mkdirs()
        val buf = ByteBuffer.allocate(need * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.asShortBuffer().put(depthMm, 0, need)
        depthFile.writeBytes(buf.array())
        var confRel: String? = null
        val conf = c.confidence
        if (conf != null && conf.size >= need) {
            confRel = "confidence/$frameId.bin"
            val confFile = File(dir, confRel)
            confFile.parentFile?.mkdirs()
            confFile.writeBytes(conf.copyOf(need))
        }
        return DepthRef(
            width = c.depthWidth,
            height = c.depthHeight,
            file = depthRel,
            confidenceFile = confRel,
            timestampNs = c.depthTimestampNs,
            confidenceTimestampNs = if (conf != null) c.confidenceTimestampNs else null,
            timestampDeltaMs = if (c.depthTimestampNs > 0L) {
                kotlin.math.abs(c.imageTimestampNs - c.depthTimestampNs) / 1_000_000f
            } else null
        )
    }

    fun writeFramesJsonl(dir: File, recs: List<FrameRecord>) {
        val inputs = recs.filter { it.split == "input" }
            .sortedWith(compareBy({ it.timestampNs }, { it.frameId }))
        val evalOrder = listOf("origin", "left", "right")
        val evals = evalOrder.mapNotNull { label -> recs.firstOrNull { it.split == "eval" && it.label == label } } +
            recs.filter { it.split == "eval" && it.label !in evalOrder }
        val ordered = inputs + evals
        val text = ordered.joinToString("\n") { it.toJson().toString() } + if (ordered.isEmpty()) "" else "\n"
        File(dir, "frames.jsonl").writeText(text, Charsets.UTF_8)
    }

    fun writeValidationJson(dir: File, report: ValidationReport, origin: PoseWc?, frameCount: Int) {
        val obj = report.toJson(origin, frameCount)
        File(dir, "validation.json").writeText(
            jsonPretty.encodeToString(JsonObject.serializer(), obj),
            Charsets.UTF_8
        )
    }

    fun writeManifestJson(dir: File, meta: SceneFinalizeMeta, recs: List<FrameRecord>, report: ValidationReport) {
        val inputs = recs.filter { it.split == "input" }
        val evals = recs.filter { it.split == "eval" }
        val manifest = buildJsonObject {
            put("formatVersion", CAPTURE_FORMAT_VERSION)
            put("createdAt", isoTimestamp(meta.sceneCreatedAtMs))
            put("finishedAt", isoTimestamp(meta.finishedAtMs))
            put("tool", buildJsonObject {
                put("name", "SceneCue Capture")
                put("appVersion", meta.appVersion)
                put("jpegQuality", CAPTURE_JPEG_QUALITY)
                put("burstFramesPerStop", 4)
            })
            put("scene", buildJsonObject {
                put("id", meta.sceneId)
                put("name", meta.sceneName)
                put("folder", meta.sceneId)
            })
            put("device", buildJsonObject {
                put("summary", meta.deviceSummary)
                put("manufacturer", meta.manufacturer)
                put("model", meta.model)
                put("androidRelease", meta.androidRelease)
                put("sdkInt", meta.sdkInt)
                put("arCoreVersion", meta.arCoreVersion)
            })
            put("session", buildJsonObject {
                put("id", meta.sessionId)
                put("startedAtMs", meta.sessionStartedAtMs)
                put("startedAt", isoTimestamp(meta.sessionStartedAtMs))
                put("interrupted", meta.interrupted)
                put(
                    "note",
                    "All input + eval frames of this scene belong to this single ARCore session unless interrupted=true."
                )
            })
            put("camera", buildJsonObject {
                put("lens", "back main camera 1x (ARCore camera config; no zoom / no lens switch)")
                put("config", meta.cameraConfig)
                put("depthMode", meta.depthMode)
                put("jpegQuality", CAPTURE_JPEG_QUALITY)
                put("jpeg", "YUV_420_888 -> NV21 -> JPEG; raw sensor pixel grid; no rotation or crop applied")
                put("intrinsics", "pinhole fx,fy,cx,cy in pixels for the exact saved JPEG grid (origin top-left)")
            })
            put("conventions", buildJsonObject {
                put("world", "ARCore world: right-handed, +Y up, metres")
                put("cameraPose", "T_WC (camera-to-world), CV camera axes: +X right, +Y down, +Z forward; quaternion [x,y,z,w]")
                put(
                    "origin",
                    "Origin pose is set while standing at the middle position facing the subject; " +
                        "dxRight/dyDown/dzForward are expressed in the origin camera frame"
                )
                put(
                    "timestampNs",
                    "ARCore frame timestamp of the same frame that provided cameraPose and intrinsics; " +
                        "rgbTimestampNs is the camera image timestamp from the same frame update"
                )
                put(
                    "eval",
                    "Held-out validation frames: origin (same position), left (-0.5 m along origin camera +X), " +
                        "right (+0.5 m); never used for modeling"
                )
                put(
                    "depth",
                    "Optional ARCore Depth API baseline; native resolution, aligned to camera image FOV " +
                        "(scale RGB intrinsics by depthWidth/width and depthHeight/height)"
                )
            })
            put("origin", buildJsonObject {
                put("T_WC", meta.originPose?.let { poseToJson(it) } ?: JsonNull)
                put("setAtMs", meta.originSetAtMs)
                put("setAtNs", meta.originSetAtNs)
            })
            put("counts", buildJsonObject {
                put("input", inputs.size)
                put("inputStops", inputs.mapNotNull { it.stopId }.distinct().size)
                put("eval", evals.size)
                put("depth", recs.count { it.depth != null })
                put("total", recs.size)
            })
            put("files", buildJsonObject {
                put("frames", "frames.jsonl")
                put("validation", "validation.json")
                put("inputDir", "input")
                put("evalDir", "eval")
                put("depthDir", "depth")
                put("confidenceDir", "confidence")
            })
            put("validation", buildJsonObject {
                put("overall", report.overall)
                put("summary", report.summaryText())
            })
        }
        File(dir, "manifest.json").writeText(
            jsonPretty.encodeToString(JsonObject.serializer(), manifest),
            Charsets.UTF_8
        )
    }

    fun writeVideoManifestJson(dir: File, meta: VideoSessionMeta) {
        val manifest = videoManifestToJson(meta)
        File(dir, "manifest.json").writeText(
            jsonPretty.encodeToString(JsonObject.serializer(), manifest),
            Charsets.UTF_8
        )
    }

    /**
     * Publishes <scene>.zip to Downloads/SceneCueCapture via MediaStore (API 29+), so it can be
     * copied from a PC or shared directly. Falls back to app external files dir.
     */
    fun exportZip(context: Context, dir: File): ExportResult {
        val zipName = dir.name + ".zip"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, zipName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/SceneCueCapture")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = try {
                resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            } catch (e: Throwable) {
                null
            }
            if (uri != null) {
                try {
                    resolver.openOutputStream(uri)?.use { out -> zipDirectory(dir, out) }
                        ?: throw IllegalStateException("无法打开下载输出流")
                    resolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) },
                        null,
                        null
                    )
                    return ExportResult(true, uri, "下载/SceneCueCapture/$zipName")
                } catch (e: Throwable) {
                    runCatching { resolver.delete(uri, null, null) }
                }
            }
        }
        return try {
            val outDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "capture_exports").apply { mkdirs() }
            val outFile = File(outDir, zipName)
            FileOutputStream(outFile).use { out -> zipDirectory(dir, out) }
            ExportResult(true, null, outFile.absolutePath)
        } catch (e: Throwable) {
            ExportResult(false, null, "", "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun zipDirectory(dir: File, out: OutputStream) {
        ZipOutputStream(BufferedOutputStream(out)).use { zos ->
            zos.setLevel(Deflater.BEST_SPEED)
            val files = dir.walkTopDown()
                .filter { it.isFile }
                .map { it.relativeTo(dir).path.replace('\\', '/') }
                .sorted()
                .toList()
            val buf = ByteArray(64 * 1024)
            for (rel in files) {
                val f = File(dir, rel)
                val entry = if (rel.endsWith(".mp4", ignoreCase = true)) {
                    // Store already-compressed H.264 MP4 directly for fast export.
                    val crc = computeCrc32(f, buf)
                    ZipEntry(rel).apply {
                        method = ZipEntry.STORED
                        size = f.length()
                        compressedSize = f.length()
                        this.crc = crc
                    }
                } else {
                    ZipEntry(rel)
                }
                zos.putNextEntry(entry)
                f.inputStream().use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        zos.write(buf, 0, n)
                    }
                }
                zos.closeEntry()
            }
        }
    }

    private fun computeCrc32(file: File, buf: ByteArray): Long {
        val crc = CRC32()
        file.inputStream().use { input ->
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                crc.update(buf, 0, n)
            }
        }
        return crc.value
    }
}
