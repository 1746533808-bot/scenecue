package com.scenecue.capture

import com.scenecue.spatial.ar.ArCoreCoordinateMath
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Task-1 pure data model + validation rules for the RGB + pose + intrinsics capture package.
 * Kept free of Android/ARCore imports (except the pure-math ArCoreCoordinateMath helper) so the
 * math and validation rules run on the JVM in unit tests.
 */

const val CAPTURE_FORMAT_VERSION = "scenecue-capture-1.0"
const val CAPTURE_JPEG_QUALITY = 95
const val CAPTURE_APP_VERSION_LABEL = "0.4-g1.5-capture"

/** Camera-to-world pose T_WC. World: ARCore right-handed, +Y up, metres. Camera axes: CV (+X right, +Y down, +Z forward). */
data class PoseWc(
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float
) {
    companion object {
        /** ARCore camera.pose (axes +X right, +Y up, +Z back) -> CV camera axes T_WC. */
        fun fromArCore(tx: Float, ty: Float, tz: Float, qx: Float, qy: Float, qz: Float, qw: Float): PoseWc {
            val q = ArCoreCoordinateMath.arToCvQuaternion(qx, qy, qz, qw)
            return PoseWc(tx, ty, tz, q[0], q[1], q[2], q[3])
        }
    }
}

data class Intrinsics(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val width: Int,
    val height: Int
)

/** Current camera position expressed in the origin camera frame (CV axes): dx right, dy down, dz forward. */
data class OriginOffset(
    val dxRight: Float,
    val dyDown: Float,
    val dzForward: Float,
    val rotationDeg: Float
)

data class DepthRef(
    val width: Int,
    val height: Int,
    val file: String,
    val confidenceFile: String?,
    val timestampNs: Long,
    val confidenceTimestampNs: Long?,
    val timestampDeltaMs: Float?
)

data class FrameRecord(
    val frameId: String,
    val split: String,
    val file: String,
    val label: String?,
    val stopId: String?,
    val burstIndex: Int?,
    val jpegQuality: Int,
    val jpegBytes: Long,
    val width: Int,
    val height: Int,
    val timestampNs: Long,
    val rgbTimestampNs: Long,
    val rgbFrameDeltaMs: Float,
    val tracking: String,
    val pose: PoseWc,
    val intrinsics: Intrinsics,
    val sharpness: Float,
    val depth: DepthRef?,
    val offset: OriginOffset?,
    val evalTargetErrorM: Float?,
    val evalOrientationErrorDeg: Float?,
    val intrinsicsScaled: Boolean = false
)

data class EvalCheck(val ok: Boolean, val message: String)

object CaptureMath {
    const val INPUT_MIN = 25
    const val INPUT_MAX = 50
    const val STEP_FAIL_M = 0.50f
    const val STEP_WARN_M = 0.35f
    const val STEP_FAIL_DEG = 25f
    const val STEP_WARN_DEG = 15f
    const val BASELINE_MIN_M = 0.80f
    const val BASELINE_MAX_M = 1.60f
    const val STOP_SPREAD_WARN_M = 0.05f
    const val STOP_SPREAD_WARN_DEG = 3.0f
    const val EVAL_CENTER_TOL_DX_M = 0.08f
    const val EVAL_FWD_TOL_M = 0.12f
    const val EVAL_HEIGHT_TOL_M = 0.10f
    const val EVAL_SIDE_TOL_M = 0.12f
    const val EVAL_ROT_TOL_DEG = 8f
    const val EVAL_SIDE_TARGET_M = 0.50f
    const val EVAL_SEP_MIN_M = 0.84f
    const val EVAL_SEP_MAX_M = 1.16f
    const val SHARPNESS_REL_MIN = 0.35f
    const val SHARPNESS_ABS_MIN = 12f

    private fun normalize(q: FloatArray): FloatArray {
        val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        if (n < 1e-9f) return floatArrayOf(0f, 0f, 0f, 1f)
        return floatArrayOf(q[0] / n, q[1] / n, q[2] / n, q[3] / n)
    }

    private fun poseQuat(pose: PoseWc): FloatArray =
        normalize(floatArrayOf(pose.qx, pose.qy, pose.qz, pose.qw))

    fun quatMultiply(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
        a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1],
        a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
        a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3],
        a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2]
    )

    fun quatConjugate(q: FloatArray): FloatArray = floatArrayOf(-q[0], -q[1], -q[2], q[3])

    private fun rotate(q: FloatArray, v: FloatArray): FloatArray {
        val qn = normalize(q)
        return ArCoreCoordinateMath.rotateVectorByQuaternion(v[0], v[1], v[2], qn[0], qn[1], qn[2], qn[3])
    }

    fun distanceM(a: PoseWc, b: PoseWc): Float {
        val dx = a.tx - b.tx
        val dy = a.ty - b.ty
        val dz = a.tz - b.tz
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Relative rotation angle between two camera orientations in degrees. */
    fun rotationAngleDeg(a: PoseWc, b: PoseWc): Float {
        val qRel = quatMultiply(quatConjugate(poseQuat(a)), poseQuat(b))
        val w = abs(qRel[3]).coerceIn(0f, 1f)
        return Math.toDegrees(2.0 * acos(w.toDouble())).toFloat()
    }

    /** Translation + rotation of [current] relative to [origin], expressed in the origin camera frame. */
    fun offsetFromOrigin(origin: PoseWc, current: PoseWc): OriginOffset {
        val oq = poseQuat(origin)
        val cq = poseQuat(current)
        val d = floatArrayOf(current.tx - origin.tx, current.ty - origin.ty, current.tz - origin.tz)
        val local = rotate(quatConjugate(oq), d)
        val qRel = quatMultiply(quatConjugate(oq), cq)
        val w = abs(qRel[3]).coerceIn(0f, 1f)
        val rotDeg = Math.toDegrees(2.0 * acos(w.toDouble())).toFloat()
        return OriginOffset(local[0], local[1], local[2], rotDeg)
    }

    fun evalTargetDx(label: String): Float? = when (label) {
        "origin" -> 0f
        "left" -> -EVAL_SIDE_TARGET_M
        "right" -> EVAL_SIDE_TARGET_M
        else -> null
    }

    fun evalTargetErrorM(label: String, offset: OriginOffset): Float? {
        val targetDx = evalTargetDx(label) ?: return null
        val ex = offset.dxRight - targetDx
        val ez = offset.dzForward
        return sqrt(ex * ex + ez * ez)
    }

    fun evalCheck(label: String, offset: OriginOffset): EvalCheck {
        val dx = offset.dxRight
        val dyUp = -offset.dyDown
        val dz = offset.dzForward
        val rot = offset.rotationDeg
        val dxOk: Boolean
        val dxTolText: String
        val targetText: String
        when (label) {
            "origin" -> {
                dxOk = abs(dx) <= EVAL_CENTER_TOL_DX_M
                dxTolText = "左右±${fmt(EVAL_CENTER_TOL_DX_M)}m"
                targetText = "原位（左右 0.00m）"
            }
            "left" -> {
                dxOk = abs(dx + EVAL_SIDE_TARGET_M) <= EVAL_SIDE_TOL_M
                dxTolText = "左右 -0.50±${fmt(EVAL_SIDE_TOL_M)}m"
                targetText = "左移 0.50m"
            }
            "right" -> {
                dxOk = abs(dx - EVAL_SIDE_TARGET_M) <= EVAL_SIDE_TOL_M
                dxTolText = "左右 +0.50±${fmt(EVAL_SIDE_TOL_M)}m"
                targetText = "右移 0.50m"
            }
            else -> return EvalCheck(false, "未知 eval 标签：$label")
        }
        val dzOk = abs(dz) <= EVAL_FWD_TOL_M
        val dyOk = abs(dyUp) <= EVAL_HEIGHT_TOL_M
        val rotOk = rot <= EVAL_ROT_TOL_DEG
        if (dxOk && dzOk && dyOk && rotOk) return EvalCheck(true, "位置/朝向在容差内")
        val dxText = if (dx >= 0f) "右${fmt(dx)}m" else "左${fmt(-dx)}m"
        val dzText = if (dz >= 0f) "前${fmt(dz)}m" else "后${fmt(-dz)}m"
        val dyText = if (dyUp >= 0f) "上${fmt(dyUp)}m" else "下${fmt(-dyUp)}m"
        return EvalCheck(
            false,
            "未到 $targetText：当前 $dxText / $dzText / $dyText / 朝向${fmt1(rot)}°；" +
                "要求 $dxTolText、前后±${fmt(EVAL_FWD_TOL_M)}m、高低±${fmt(EVAL_HEIGHT_TOL_M)}m、朝向≤${fmt(EVAL_ROT_TOL_DEG)}°"
        )
    }

    /**
     * Sharpness proxy: variance of the 4-neighbour Laplacian of luma, sampled on a grid ~640 px wide.
     * The Y plane is expected in the first width*height bytes of an NV21 buffer.
     */
    fun lumaSharpness(nv21: ByteArray, width: Int, height: Int): Float {
        if (width < 16 || height < 16 || nv21.size < width * height) return 0f
        val step = max(1, width / 640)
        val cols = width / step
        val rows = height / step
        if (cols < 8 || rows < 8) return 0f
        val grid = FloatArray(cols * rows)
        var idx = 0
        for (r in 0 until rows) {
            val base = r * step * width
            for (c in 0 until cols) {
                grid[idx++] = (nv21[base + c * step].toInt() and 0xFF).toFloat()
            }
        }
        var sum = 0.0
        var sumSq = 0.0
        var n = 0
        for (r in 1 until rows - 1) {
            val rowBase = r * cols
            for (c in 1 until cols - 1) {
                val i = rowBase + c
                val lap = 4f * grid[i] - grid[i - 1] - grid[i + 1] - grid[i - cols] - grid[i + cols]
                val l = lap.toDouble()
                sum += l
                sumSq += l * l
                n++
            }
        }
        if (n == 0) return 0f
        val mean = sum / n
        val variance = sumSq / n - mean * mean
        return if (variance.isFinite() && variance > 0.0) variance.toFloat() else 0f
    }

    internal fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)
    internal fun fmt1(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)
}

// ---------------------------------------------------------------------------
// JSON serialization
// ---------------------------------------------------------------------------

private fun r(value: Float, digits: Int = 6): JsonPrimitive {
    if (value.isNaN() || value.isInfinite()) return JsonPrimitive(0.0)
    val scale = 10.0.pow(digits)
    return JsonPrimitive(Math.round(value.toDouble() * scale) / scale)
}

private fun rOpt(value: Float?, digits: Int = 6): JsonPrimitive =
    if (value == null) JsonNull else r(value, digits)

fun poseToJson(pose: PoseWc): JsonObject = buildJsonObject {
    put("tx", r(pose.tx))
    put("ty", r(pose.ty))
    put("tz", r(pose.tz))
    put("qx", r(pose.qx))
    put("qy", r(pose.qy))
    put("qz", r(pose.qz))
    put("qw", r(pose.qw))
}

fun intrinsicsToJson(intrinsics: Intrinsics): JsonObject = buildJsonObject {
    put("fx", r(intrinsics.fx, 4))
    put("fy", r(intrinsics.fy, 4))
    put("cx", r(intrinsics.cx, 4))
    put("cy", r(intrinsics.cy, 4))
    put("width", intrinsics.width)
    put("height", intrinsics.height)
}

fun FrameRecord.toJson(): JsonObject = buildJsonObject {
    put("frameId", frameId)
    put("split", split)
    put("file", file)
    put("label", label?.let { JsonPrimitive(it) } ?: JsonNull)
    put("stopId", stopId?.let { JsonPrimitive(it) } ?: JsonNull)
    put("burstIndex", burstIndex?.let { JsonPrimitive(it) } ?: JsonNull)
    put("jpegQuality", jpegQuality)
    put("jpegBytes", jpegBytes)
    put("width", width)
    put("height", height)
    put("timestampNs", timestampNs)
    put("rgbTimestampNs", rgbTimestampNs)
    put("rgbFrameDeltaMs", r(rgbFrameDeltaMs, 3))
    put("tracking", tracking)
    put("T_WC", poseToJson(pose))
    put("intrinsics", intrinsicsToJson(intrinsics))
    put("intrinsicsScaled", intrinsicsScaled)
    put("imageRotationAppliedDeg", 0)
    put("imageCropApplied", false)
    put("sharpness", r(sharpness, 2))
    put("depth", depth?.let { d ->
        buildJsonObject {
            put("file", d.file)
            put("confidenceFile", d.confidenceFile?.let { JsonPrimitive(it) } ?: JsonNull)
            put("width", d.width)
            put("height", d.height)
            put("unit", "mm")
            put("format", "uint16-little-endian row-major")
            put("confidenceFormat", "uint8 row-major")
            put("timestampNs", d.timestampNs)
            put("confidenceTimestampNs", d.confidenceTimestampNs?.let { JsonPrimitive(it) } ?: JsonNull)
            put("timestampDeltaMs", rOpt(d.timestampDeltaMs, 3))
            put(
                "note",
                "ARCore Depth API native resolution, aligned to camera image FOV; " +
                    "scale RGB intrinsics by depthWidth/width and depthHeight/height. Optional baseline only."
            )
        }
    } ?: JsonNull)
    put("offsetFromOriginM", offset?.let { o ->
        buildJsonObject {
            put("dxRight", r(o.dxRight))
            put("dyDown", r(o.dyDown))
            put("dzForward", r(o.dzForward))
            put("rotationDeg", r(o.rotationDeg, 3))
        }
    } ?: JsonNull)
    put("evalTargetErrorM", rOpt(evalTargetErrorM, 4))
    put("evalOrientationErrorDeg", rOpt(evalOrientationErrorDeg, 3))
}

// ---------------------------------------------------------------------------
// Scene validation
// ---------------------------------------------------------------------------

data class ValidationCheck(val id: String, val status: String, val message: String)

data class ValidationReport(
    val checks: List<ValidationCheck>,
    val metrics: Map<String, String>,
    val interrupted: Boolean
) {
    val overall: String
        get() = when {
            checks.any { it.status == "FAIL" } -> "FAIL"
            checks.any { it.status == "WARN" } -> "WARN"
            else -> "PASS"
        }

    fun summaryText(): String {
        val fails = checks.count { it.status == "FAIL" }
        val warns = checks.count { it.status == "WARN" }
        return "校验 $overall（FAIL $fails / WARN $warns）"
    }

    fun problems(maxCount: Int = 3): List<String> =
        checks.filter { it.status == "FAIL" || it.status == "WARN" }
            .sortedBy { if (it.status == "FAIL") 0 else 1 }
            .take(maxCount)
            .map { "[${it.status}] ${it.message}" }

    fun toJson(origin: PoseWc?, frames: Int): JsonObject = buildJsonObject {
        put("formatVersion", CAPTURE_FORMAT_VERSION)
        put("overall", overall)
        put("interrupted", interrupted)
        put("frames", frames)
        put("originT_WC", origin?.let { poseToJson(it) } ?: JsonNull)
        put("summary", buildJsonObject {
            put("pass", checks.count { it.status == "PASS" })
            put("warn", checks.count { it.status == "WARN" })
            put("fail", checks.count { it.status == "FAIL" })
        })
        put("metrics", buildJsonObject {
            metrics.forEach { (k, v) -> put(k, v) }
        })
        put("checks", buildJsonArray {
            checks.forEach { c ->
                add(buildJsonObject {
                    put("id", c.id)
                    put("status", c.status)
                    put("message", c.message)
                })
            }
        })
    }
}

fun validateScene(
    records: List<FrameRecord>,
    origin: PoseWc?,
    interrupted: Boolean
): ValidationReport {
    val checks = mutableListOf<ValidationCheck>()
    val metrics = LinkedHashMap<String, String>()
    val inputs = records.filter { it.split == "input" }
        .sortedWith(compareBy({ it.timestampNs }, { it.frameId }))
    val evals = records.filter { it.split == "eval" }
    val evalByLabel = evals.groupBy { it.label ?: "" }
    val requiredLabels = listOf("origin", "left", "right")

    fun f2(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)
    fun f3(v: Float): String = String.format(java.util.Locale.US, "%.3f", v)
    fun f1(v: Float): String = String.format(java.util.Locale.US, "%.1f", v)

    // 0. origin
    checks += if (origin != null) {
        ValidationCheck("origin.present", "PASS", "起点位姿已记录")
    } else {
        ValidationCheck("origin.present", "FAIL", "缺少起点位姿（未按「设起点」）")
    }

    // 1. input count
    val inputCount = inputs.size
    val stopCount = inputs.mapNotNull { it.stopId }.distinct().size
    metrics["inputFrames"] = inputCount.toString()
    metrics["inputStops"] = stopCount.toString()
    checks += if (inputCount in CaptureMath.INPUT_MIN..CaptureMath.INPUT_MAX) {
        ValidationCheck(
            "frames.input.count",
            "PASS",
            "input 帧数 $inputCount（$stopCount 组），要求 ${CaptureMath.INPUT_MIN}–${CaptureMath.INPUT_MAX}"
        )
    } else {
        ValidationCheck(
            "frames.input.count",
            "FAIL",
            "input 帧数 $inputCount 不在 ${CaptureMath.INPUT_MIN}–${CaptureMath.INPUT_MAX} 范围内"
        )
    }

    // 2. eval completeness
    val missingEval = requiredLabels.filter { evalByLabel[it].isNullOrEmpty() }
    val dupEval = requiredLabels.filter { (evalByLabel[it]?.size ?: 0) > 1 }
    metrics["evalFrames"] = evals.size.toString()
    checks += if (missingEval.isEmpty() && dupEval.isEmpty()) {
        ValidationCheck("frames.eval.complete", "PASS", "eval 验真帧齐全：原位/左移/右移各 1 张")
    } else {
        val parts = mutableListOf<String>()
        if (missingEval.isNotEmpty()) parts += "缺少 ${missingEval.joinToString("、")}"
        if (dupEval.isNotEmpty()) parts += "重复 ${dupEval.joinToString("、")}"
        ValidationCheck("frames.eval.complete", "FAIL", "eval 验真帧不完整：${parts.joinToString("；")}")
    }

    // 3. tracking
    val notTracking = records.count { it.tracking != "TRACKING" }
    checks += if (records.isEmpty()) {
        ValidationCheck("tracking.all", "FAIL", "没有任何已保存的帧")
    } else if (notTracking == 0) {
        ValidationCheck("tracking.all", "PASS", "全部 ${records.size} 帧 tracking=TRACKING")
    } else {
        ValidationCheck("tracking.all", "FAIL", "$notTracking 帧不是 TRACKING（共 ${records.size} 帧）")
    }

    // 4. session continuity
    checks += if (interrupted) {
        ValidationCheck("session.continuous", "FAIL", "拍摄中页面曾退出/切后台，ARCore 会话中断；本场景需重拍")
    } else {
        ValidationCheck("session.continuous", "PASS", "同一 ARCore 会话内连续完成（input + eval 未中断）")
    }

    // 5. timestamps
    val badTs = records.filter { it.timestampNs <= 0L || it.rgbTimestampNs <= 0L }
    var monotonic = true
    for (i in 1 until inputs.size) {
        if (inputs[i].timestampNs <= inputs[i - 1].timestampNs) monotonic = false
    }
    val maxRgbDelta = records.mapNotNull { it.rgbFrameDeltaMs }.maxOrNull() ?: 0f
    metrics["maxRgbFrameDeltaMs"] = f3(maxRgbDelta)
    checks += if (badTs.isEmpty() && monotonic) {
        ValidationCheck("timestamps.valid", "PASS", "帧时间戳有效且 input 严格递增")
    } else {
        val why = mutableListOf<String>()
        if (badTs.isNotEmpty()) why += "${badTs.size} 帧时间戳无效"
        if (!monotonic) why += "input 时间戳非严格递增"
        ValidationCheck("timestamps.valid", "FAIL", why.joinToString("；"))
    }
    checks += if (maxRgbDelta <= 34f) {
        ValidationCheck("timestamps.rgb_frame", "PASS", "同帧 RGB 与位姿时间差最大 ${f1(maxRgbDelta)}ms（≤34ms）")
    } else {
        ValidationCheck("timestamps.rgb_frame", "WARN", "同帧 RGB 与位姿时间差最大 ${f1(maxRgbDelta)}ms（>34ms）")
    }

    // 6. intrinsics / image consistency
    val badIntr = records.filter { rec ->
        rec.width <= 0 || rec.height <= 0 ||
            rec.intrinsics.width != rec.width || rec.intrinsics.height != rec.height ||
            rec.intrinsics.fx <= 0f || rec.intrinsics.fy <= 0f ||
            rec.intrinsics.cx < 0f || rec.intrinsics.cx > rec.width.toFloat() ||
            rec.intrinsics.cy < 0f || rec.intrinsics.cy > rec.height.toFloat()
    }
    checks += if (badIntr.isEmpty()) {
        val sample = records.firstOrNull()
        val sampleText = sample?.let {
            "${it.width}x${it.height}, fx=${f1(it.intrinsics.fx)}, fy=${f1(it.intrinsics.fy)}, " +
                "cx=${f1(it.intrinsics.cx)}, cy=${f1(it.intrinsics.cy)}"
        }.orEmpty()
        ValidationCheck("frames.intrinsics", "PASS", "内参与 JPEG 尺寸一致（$sampleText）")
    } else {
        ValidationCheck("frames.intrinsics", "FAIL", "${badIntr.size} 帧内参与图像尺寸不一致或无效")
    }

    // 7. pose continuity between consecutive saved input frames
    var maxStep = 0f
    var maxRot = 0f
    var worstStep = "-"
    var worstRot = "-"
    for (i in 1 until inputs.size) {
        val a = inputs[i - 1]
        val b = inputs[i]
        val d = CaptureMath.distanceM(a.pose, b.pose)
        val rot = CaptureMath.rotationAngleDeg(a.pose, b.pose)
        if (d > maxStep) {
            maxStep = d
            worstStep = "${a.frameId}->${b.frameId}"
        }
        if (rot > maxRot) {
            maxRot = rot
            worstRot = "${a.frameId}->${b.frameId}"
        }
    }
    metrics["maxStepM"] = f3(maxStep)
    metrics["maxStepPair"] = worstStep
    metrics["maxRotDeg"] = f2(maxRot)
    metrics["maxRotPair"] = worstRot
    val stepStatus = when {
        maxStep > CaptureMath.STEP_FAIL_M || maxRot > CaptureMath.STEP_FAIL_DEG -> "FAIL"
        maxStep > CaptureMath.STEP_WARN_M || maxRot > CaptureMath.STEP_WARN_DEG -> "WARN"
        else -> "PASS"
    }
    checks += ValidationCheck(
        "pose.continuity",
        stepStatus,
        "相邻 input 最大跳变：平移 ${f2(maxStep)}m（$worstStep），旋转 ${f1(maxRot)}°（$worstRot）；" +
            "阈值：警告 >${f2(CaptureMath.STEP_WARN_M)}m/${f1(CaptureMath.STEP_WARN_DEG)}°，" +
            "失败 >${f2(CaptureMath.STEP_FAIL_M)}m/${f1(CaptureMath.STEP_FAIL_DEG)}°"
    )

    // 8. lateral baseline (not just rotation in place)
    val dxs = inputs.mapNotNull { it.offset?.dxRight }
    if (dxs.isEmpty()) {
        checks += ValidationCheck("pose.baseline", "FAIL", "缺少相对起点的横向偏移（未先设起点）")
    } else {
        val minDx = dxs.min()
        val maxDx = dxs.max()
        val span = maxDx - minDx
        metrics["baselineM"] = f3(span)
        metrics["inputDxMinM"] = f3(minDx)
        metrics["inputDxMaxM"] = f3(maxDx)
        val status = when {
            span < CaptureMath.BASELINE_MIN_M -> "FAIL"
            span > CaptureMath.BASELINE_MAX_M -> "WARN"
            else -> "PASS"
        }
        checks += ValidationCheck(
            "pose.baseline",
            status,
            "input 横向基线 ${f2(span)}m（${f2(minDx)} ~ ${f2(maxDx)}m），要求 0.8–1.5m"
        )
    }

    // 9. per-stop burst stability
    val inputGroups = inputs.groupBy { it.stopId ?: "single-${it.frameId}" }
    var worstSpread = 0f
    var worstSpreadStop = "-"
    var worstStopRot = 0f
    var worstRotStop = "-"
    for ((sid, frames) in inputGroups) {
        if (frames.size < 2) continue
        for (i in frames.indices) {
            for (j in i + 1 until frames.size) {
                val d = CaptureMath.distanceM(frames[i].pose, frames[j].pose)
                val rot = CaptureMath.rotationAngleDeg(frames[i].pose, frames[j].pose)
                if (d > worstSpread) {
                    worstSpread = d
                    worstSpreadStop = sid
                }
                if (rot > worstStopRot) {
                    worstStopRot = rot
                    worstRotStop = sid
                }
            }
        }
    }
    metrics["worstStopSpreadM"] = f3(worstSpread)
    metrics["worstStopSpreadId"] = worstSpreadStop
    metrics["worstStopRotDeg"] = f2(worstStopRot)
    metrics["worstStopRotId"] = worstRotStop
    val stopStatus = if (
        worstSpread > CaptureMath.STOP_SPREAD_WARN_M || worstStopRot > CaptureMath.STOP_SPREAD_WARN_DEG
    ) "WARN" else "PASS"
    checks += ValidationCheck(
        "pose.stop_stability",
        stopStatus,
        "同组连拍最大跨度：平移 ${f2(worstSpread)}m（$worstSpreadStop），旋转 ${f1(worstStopRot)}°（$worstRotStop）；" +
            "阈值 ${f2(CaptureMath.STOP_SPREAD_WARN_M)}m / ${f1(CaptureMath.STOP_SPREAD_WARN_DEG)}°"
    )

    // 10. sharpness (relative within each stop; absolute floor for eval frames)
    val suspicious = mutableListOf<String>()
    var lowStops = 0
    for ((sid, frames) in inputGroups) {
        val stopMax = frames.maxOf { it.sharpness }
        if (stopMax < CaptureMath.SHARPNESS_ABS_MIN) {
            lowStops++
            continue
        }
        frames.forEach { rec ->
            if (rec.sharpness < stopMax * CaptureMath.SHARPNESS_REL_MIN) {
                suspicious += "${rec.frameId}(${f1(rec.sharpness)} vs 组内最高 ${f1(stopMax)})"
            }
        }
    }
    val blurryEvals = evals.filter { it.sharpness < CaptureMath.SHARPNESS_ABS_MIN }.map { it.frameId }
    val allSharp = records.map { it.sharpness }
    metrics["sharpnessMin"] = allSharp.minOrNull()?.let { f2(it) } ?: "-"
    metrics["sharpnessMedian"] = allSharp.sorted().let { if (it.isEmpty()) "-" else f2(it[it.size / 2]) }
    metrics["sharpnessMax"] = allSharp.maxOrNull()?.let { f2(it) } ?: "-"
    val sharpCheck = when {
        suspicious.isNotEmpty() -> ValidationCheck(
            "sharpness.quality",
            "WARN",
            "有 ${suspicious.size} 张清晰度明显低于同组最佳帧（<${(CaptureMath.SHARPNESS_REL_MIN * 100).toInt()}%）：" +
                suspicious.take(6).joinToString("；") + "；建模前可剔除"
        )
        lowStops > 0 -> ValidationCheck(
            "sharpness.quality",
            "WARN",
            "$lowStops 组整体清晰度偏低（<${CaptureMath.SHARPNESS_ABS_MIN}），可能失焦、运动模糊或纹理弱"
        )
        blurryEvals.isNotEmpty() -> ValidationCheck(
            "sharpness.quality",
            "WARN",
            "eval 清晰度偏低：${blurryEvals.joinToString("、")}"
        )
        records.isEmpty() -> ValidationCheck("sharpness.quality", "FAIL", "没有帧可评估清晰度")
        else -> ValidationCheck(
            "sharpness.quality",
            "PASS",
            "清晰度正常（最小 ${metrics["sharpnessMin"]}，中位 ${metrics["sharpnessMedian"]}）"
        )
    }
    checks += sharpCheck

    // 11. eval positions + orientation
    val evalProblems = mutableListOf<String>()
    val evalOkTexts = mutableListOf<String>()
    for (label in requiredLabels) {
        val rec = evalByLabel[label]?.firstOrNull()
        if (rec == null) {
            evalProblems += "缺少 $label"
            continue
        }
        val off = rec.offset
        if (off == null) {
            evalProblems += "$label 无相对起点偏移"
            continue
        }
        val chk = CaptureMath.evalCheck(label, off)
        if (chk.ok) {
            evalOkTexts += "$label(左右${f2(off.dxRight)}m/前后${f2(off.dzForward)}m/朝向${f1(off.rotationDeg)}°)"
        } else {
            evalProblems += "$label: ${chk.message}"
        }
    }
    checks += if (evalProblems.isEmpty()) {
        ValidationCheck("eval.positions", "PASS", "eval 位置/朝向全部达标：${evalOkTexts.joinToString("；")}")
    } else {
        ValidationCheck("eval.positions", "FAIL", evalProblems.joinToString(" | "))
    }

    // 12. left/right separation
    val leftOff = evalByLabel["left"]?.firstOrNull()?.offset
    val rightOff = evalByLabel["right"]?.firstOrNull()?.offset
    if (leftOff != null && rightOff != null) {
        val sep = rightOff.dxRight - leftOff.dxRight
        val sepOk = sep in CaptureMath.EVAL_SEP_MIN_M..CaptureMath.EVAL_SEP_MAX_M
        checks += ValidationCheck(
            "eval.separation",
            if (sepOk) "PASS" else "FAIL",
            "左右 eval 横向间距 ${f2(sep)}m（目标约 1.0m，允许 0.84–1.16m）"
        )
    } else {
        checks += ValidationCheck("eval.separation", "FAIL", "缺少左/右 eval，无法计算间距")
    }

    // 13. depth coverage (optional baseline, never blocks)
    val depthFrames = records.count { it.depth != null }
    metrics["depthFrames"] = depthFrames.toString()
    checks += ValidationCheck(
        "depth.coverage",
        "PASS",
        "ARCore 深度对照帧 $depthFrames/${records.size}（可选项，不参与通过判定）"
    )

    return ValidationReport(checks = checks, metrics = metrics, interrupted = interrupted)
}
