package com.scenecue.spatial.engine

import com.scenecue.domain.model.CameraIntrinsics
import com.scenecue.domain.model.Pose
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.spatial.ar.ArCoreCoordinateMath
import com.scenecue.spatial.ar.SpatialOperatingTier
import com.scenecue.spatial.ar.SpatialQualityGate
import com.scenecue.spatial.contract.CandidateSummary
import com.scenecue.spatial.contract.DetectedPlane
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.NavigationCommand
import com.scenecue.spatial.contract.ObservedSubject2D
import com.scenecue.spatial.contract.PlaneOrientation
import com.scenecue.spatial.contract.RenderedCandidate
import com.scenecue.spatial.contract.ShotSpatialGoal
import com.scenecue.spatial.contract.SpatialCapabilities
import com.scenecue.spatial.contract.SpatialEngine
import com.scenecue.spatial.contract.SpatialGuidanceState
import com.scenecue.spatial.contract.SpatialObservationFrame
import com.scenecue.spatial.contract.SpatialTier
import com.scenecue.spatial.contract.VirtualPreviewPacket
import com.scenecue.spatial.core.CameraModel
import com.scenecue.spatial.core.CloudPoint
import com.scenecue.spatial.core.ColoredPointCloud
import com.scenecue.spatial.core.DepthBackprojector
import com.scenecue.spatial.core.FramingTarget
import com.scenecue.spatial.core.OcclusionDecisionKind
import com.scenecue.spatial.core.OcclusionDecisionRunner
import com.scenecue.spatial.core.PoseWC
import com.scenecue.spatial.core.RenderOptions
import com.scenecue.spatial.core.RgbdFrame
import com.scenecue.spatial.core.Vec3 as CoreVec3
import com.scenecue.spatial.core.VirtualViewRenderer
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class DecodedRgbImage(
    val width: Int,
    val height: Int,
    val argb: IntArray
)

/**
 * On-device pure-Kotlin 3D spatial camera planner and SE(3) navigation engine.
 *
 * Bridges `:spatial-core` ([DepthBackprojector] + [VirtualViewRenderer]) into the app's
 * [SpatialEngine] contract:
 *  1. Confidence-gated ingestion via [SpatialQualityGate] (handles depth timestamp drift,
 *     dark-scene invalid depth, and tracking loss with hysteresis);
 *  2. Incremental spatial proxy (floor/wall planes + 3D subject back-projection using
 *     pinhole intrinsics, depth patch median, and T_WC);
 *  3. Geometric candidate viewpoint sampling & multi-objective scoring;
 *  4. Real `:spatial-core` depth-reprojection virtual preview rendering emitting
 *     [VirtualPreviewPacket] with observed/unknown support ratios;
 *  5. Gravity-aligned SE(3) relative navigation, VLM semantic reranking and rejection.
 */
class LocalSpatialEngine(
    private val qualityGate: SpatialQualityGate = SpatialQualityGate(),
    private val rgbDecoder: ((ByteArray) -> DecodedRgbImage?)? = null,
    private val previewJpegEncoder: ((argb: IntArray, width: Int, height: Int) -> ByteArray)? = null
) : SpatialEngine {

    private val lock = Any()
    private val _guidanceState = MutableStateFlow(SpatialGuidanceState())
    override val guidanceState: StateFlow<SpatialGuidanceState> = _guidanceState.asStateFlow()
    private val _previewPackets = MutableSharedFlow<VirtualPreviewPacket>(
        replay = 1,
        extraBufferCapacity = 1
    )
    override val previewPackets: Flow<VirtualPreviewPacket> = _previewPackets.asSharedFlow()
    private val virtualRenderer = VirtualViewRenderer(RenderOptions(maxSplatRadiusPx = 2))

    private var capabilities: SpatialCapabilities = SpatialCapabilities(
        tier = SpatialTier.UNSUPPORTED,
        arCoreInstalled = false,
        depthSupported = false,
        concurrentVideoSupported = false
    )
    private var currentGoal: ShotSpatialGoal? = null
    private var mapVersion: Long = 0L
    private var loadDegradeLevel: Int = 0

    // Incremental spatial proxy
    private var estimatedSubjectWorld: Vec3? = null
    private var plannedSubjectWorld: Vec3? = null
    private var needsReplan: Boolean = true
    private var subjectConfidence: Float = 0f
    private var latestPlanes: List<DetectedPlane> = emptyList()
    private var latestCameraPose: Pose? = null

    // Candidate management
    private var candidates: List<CandidateSummary> = emptyList()
    private var activeCandidateId: String? = null
    private val rejectedCandidateIds = mutableSetOf<String>()

    override fun resetSession(capabilities: SpatialCapabilities) {
        synchronized(lock) {
            this.capabilities = capabilities
            qualityGate.reset()
            mapVersion = 0L
            estimatedSubjectWorld = null
            plannedSubjectWorld = null
            needsReplan = true
            subjectConfidence = 0f
            latestPlanes = emptyList()
            latestCameraPose = null
            candidates = emptyList()
            activeCandidateId = null
            rejectedCandidateIds.clear()

            _guidanceState.value = if (capabilities.tier == SpatialTier.UNSUPPORTED) {
                SpatialGuidanceState(
                    tracking = TrackingStatus.UNKNOWN,
                    phase = GuidancePhase.INACTIVE,
                    degradeReason = capabilities.reason?.let { "仅 2D 模式：$it" }
                        ?: "设备不支持 ARCore，保持 2D 导演闭环"
                )
            } else {
                SpatialGuidanceState(
                    tracking = TrackingStatus.UNKNOWN,
                    phase = GuidancePhase.NEEDS_MORE_OBSERVATION,
                    degradeReason = null
                )
            }
        }
    }

    override fun updateShotGoal(goal: ShotSpatialGoal) {
        synchronized(lock) {
            val changed = currentGoal?.shotId != goal.shotId ||
                currentGoal?.planVersion != goal.planVersion ||
                currentGoal?.shotType != goal.shotType ||
                currentGoal?.angle != goal.angle
            currentGoal = goal
            if (changed) {
                rejectedCandidateIds.clear()
                activeCandidateId = null
                candidates = emptyList()
                plannedSubjectWorld = null
                needsReplan = true
                val cam = latestCameraPose
                if (cam != null && estimatedSubjectWorld != null) {
                    replanLocked(cam, frameConfidence = subjectConfidence)
                }
            }
        }
    }

    override fun onObservation(frame: SpatialObservationFrame) {
        synchronized(lock) {
            if (capabilities.tier == SpatialTier.UNSUPPORTED || loadDegradeLevel >= 3) {
                _guidanceState.value = _guidanceState.value.copy(
                    tracking = frame.tracking,
                    phase = GuidancePhase.INACTIVE,
                    degradeReason = if (loadDegradeLevel >= 3) "端侧高负载降级：已暂停 3D 导航" else _guidanceState.value.degradeReason
                )
                return
            }

            // 1. Confidence-aware quality circuit breaker
            val verdict = qualityGate.evaluate(frame.quality)
            if (frame.tracking != TrackingStatus.TRACKING || verdict.reason != null) {
                needsReplan = true
                _guidanceState.value = _guidanceState.value.copy(
                    mapVersion = mapVersion,
                    tracking = frame.tracking,
                    phase = GuidancePhase.DEGRADED_TRACKING_LOST,
                    mapCoverageConfidence = verdict.confidence,
                    navigation = null,
                    degradeReason = verdict.reason
                        ?: "AR 跟踪丢失，已冻结旧机位并切回 2D 引导"
                )
                return
            }

            val camPose = frame.cameraPose

            latestCameraPose = camPose
            if (frame.planes.isNotEmpty()) {
                latestPlanes = frame.planes
            }

            // 2. Back-project primary 2D subject into 3D world coordinates
            val projected = backProjectPrimarySubject(frame, camPose)
            if (projected != null) {
                estimatedSubjectWorld = estimatedSubjectWorld?.let { prev ->
                    // Exponential moving average to damp jitter
                    Vec3(
                        prev.x * 0.65f + projected.first.x * 0.35f,
                        prev.y * 0.65f + projected.first.y * 0.35f,
                        prev.z * 0.65f + projected.first.z * 0.35f
                    )
                } ?: projected.first
                subjectConfidence = projected.second
                mapVersion += 1
                val planned = plannedSubjectWorld
                val currentSubject = estimatedSubjectWorld
                if (planned == null || currentSubject == null) {
                    needsReplan = true
                } else {
                    val moved = sqrt(
                        (currentSubject.x - planned.x) * (currentSubject.x - planned.x) +
                            (currentSubject.y - planned.y) * (currentSubject.y - planned.y) +
                            (currentSubject.z - planned.z) * (currentSubject.z - planned.z)
                    )
                    if (moved > SUBJECT_REPLAN_DISTANCE_M) needsReplan = true
                }
            }

            if (estimatedSubjectWorld == null) {
                _guidanceState.value = SpatialGuidanceState(
                    mapVersion = mapVersion,
                    tracking = frame.tracking,
                    phase = GuidancePhase.NEEDS_MORE_OBSERVATION,
                    mapCoverageConfidence = verdict.confidence,
                    degradeReason = "请将镜头对准主体或缓慢移动以建立局部空间代理"
                )
                return
            }

            val frameConf = verdict.confidence.coerceIn(0.1f, 1f)
            if (candidates.isEmpty() || activeCandidateId == null || needsReplan) {
                replanLocked(camPose, frameConf)
                renderVirtualPreviewsLocked(frame, camPose)
            } else {
                updateNavigationLocked(camPose, frameConf)
            }
        }
    }

    private fun renderVirtualPreviewsLocked(
        frame: SpatialObservationFrame,
        camPose: Pose
    ) {
        if (loadDegradeLevel >= 2) return
        val depthBuf = frame.depth ?: return
        val intr = frame.intrinsics
        if (candidates.isEmpty() || depthBuf.width <= 0 || depthBuf.height <= 0) return

        val decodedRgb = frame.keyframeRgbJpeg?.let { bytes ->
            runCatching { rgbDecoder?.invoke(bytes) }.getOrNull()
        }
        val cameraModel = CameraModel(
            fx = intr.fx,
            fy = intr.fy,
            cx = intr.cx,
            cy = intr.cy,
            width = intr.width,
            height = intr.height
        )
        val sourcePoseWc = PoseWC.fromQuaternion(
            camPose.tx, camPose.ty, camPose.tz,
            camPose.qx, camPose.qy, camPose.qz, camPose.qw
        )
        val rgbd = RgbdFrame(
            frameId = frame.frameId,
            pose = sourcePoseWc,
            intrinsics = cameraModel,
            depthWidth = depthBuf.width,
            depthHeight = depthBuf.height,
            depthMm = depthBuf.copyDepthMm(),
            confidence = depthBuf.copyConfidence(),
            rgbArgb = decodedRgb?.argb,
            rgbWidth = decodedRgb?.width ?: 0,
            rgbHeight = decodedRgb?.height ?: 0
        )
        val stride = if (depthBuf.width >= 320) 2 else 1
        val rawPoints = DepthBackprojector.backproject(rgbd, sampleStride = stride)
        if (rawPoints.isEmpty()) return

        // Tag points whose 2D projection lies inside the primary subject box as TARGET_OBJECT_ID
        val primarySubject = frame.subjects2D.firstOrNull { it.isUserSelected }
            ?: frame.subjects2D.maxByOrNull { (it.box.right - it.box.left) * (it.box.bottom - it.box.top) * it.confidence }
        val invSourcePose = sourcePoseWc.inverse()
        val taggedPoints: List<CloudPoint> = if (primarySubject != null) {
            val box = primarySubject.box
            rawPoints.map { pt ->
                val pc = invSourcePose.transformPoint(pt.position)
                val proj = cameraModel.project(pc)
                val inBox = proj != null &&
                    (proj.u / cameraModel.width) in box.left..box.right &&
                    (proj.v / cameraModel.height) in box.top..box.bottom
                if (inBox) pt.copy(objectId = TARGET_OBJECT_ID) else pt
            }
        } else {
            rawPoints
        }

        val cloud = ColoredPointCloud(
            points = taggedPoints,
            pointSizeMeters = 0.04f,
            sourceFrameIds = listOf(frame.frameId)
        )

        val previewW = PREVIEW_WIDTH
        val previewH = PREVIEW_HEIGHT
        val subjectWorld = estimatedSubjectWorld

        // Try deterministic :spatial-core OcclusionDecisionRunner (V/O/U visibility + keep-position baseline)
        if (primarySubject != null && subjectWorld != null && taggedPoints.any { it.objectId == TARGET_OBJECT_ID }) {
            val decision = runCatching {
                OcclusionDecisionRunner.decide(
                    sceneCloud = cloud,
                    targetObjectIds = setOf(TARGET_OBJECT_ID),
                    targetWorld = CoreVec3(subjectWorld.x, subjectWorld.y, subjectWorld.z),
                    currentPose = sourcePoseWc,
                    sourceCamera = cameraModel,
                    framing = FramingTarget(minTargetPixels = 12, minConservativeVisibility = 0.45f),
                    renderWidth = previewW,
                    renderHeight = previewH,
                    renderOptions = RenderOptions(maxSplatRadiusPx = 2)
                )
            }.getOrNull()

            if (decision != null && decision.kind != OcclusionDecisionKind.NO_SOLUTION &&
                decision.plan.accepted.isNotEmpty()
            ) {
                val evaluatedTop = decision.plan.accepted.take(3)
                val newCandidates = mutableListOf<CandidateSummary>()
                val rendered = mutableListOf<RenderedCandidate>()
                for (eval in evaluatedTop) {
                    val pose = poseWcToContractPose(eval.pose)
                    val summary = CandidateSummary(
                        candidateId = eval.id,
                        pose = pose,
                        score = eval.score.coerceIn(0f, 1f),
                        visibility = eval.visibility.conservativeVisibility.coerceIn(0f, 1f),
                        framingScore = (eval.framing?.framingScore ?: 0.7f).coerceIn(0f, 1f),
                        confidence = eval.render.sceneView.previewConfidence.coerceIn(0f, 1f),
                        movementCost = eval.movementCost.coerceIn(0f, 1f),
                        unknownRatio = eval.visibility.unknownRatio.coerceIn(0f, 1f)
                    )
                    newCandidates += summary
                    val jpegBytes = previewJpegEncoder?.let { encoder ->
                        runCatching { encoder(eval.render.sceneView.exportDebugArgb(), previewW, previewH) }.getOrNull()
                    } ?: ByteArray(0)
                    rendered += RenderedCandidate(
                        summary = summary,
                        previewJpeg = jpegBytes,
                        width = previewW,
                        height = previewH
                    )
                }
                if (newCandidates.isNotEmpty()) {
                    candidates = newCandidates
                    activeCandidateId = decision.recommendedCandidate?.id ?: newCandidates.first().candidateId
                    if (decision.kind == OcclusionDecisionKind.KEEP_POSITION) {
                        val active = newCandidates.firstOrNull { it.candidateId == activeCandidateId } ?: newCandidates.first()
                        _guidanceState.value = SpatialGuidanceState(
                            mapVersion = mapVersion,
                            tracking = TrackingStatus.TRACKING,
                            phase = GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE,
                            mapCoverageConfidence = active.confidence,
                            activeCandidate = active,
                            alternatives = newCandidates.filterNot { it.candidateId == active.candidateId },
                            navigation = computeNavigationCommand(camPose, active.pose).copy(
                                primaryActionText = "原位已满足（可见 ${(active.visibility * 100).toInt()}%），无需移动"
                            ),
                            degradeReason = null
                        )
                    } else {
                        updateNavigationLocked(camPose, _guidanceState.value.mapCoverageConfidence.coerceAtLeast(0.1f))
                    }
                    _previewPackets.tryEmit(
                        VirtualPreviewPacket(
                            mapVersion = mapVersion,
                            shotId = currentGoal?.shotId ?: "default",
                            isSimulatedPreview = true,
                            candidates = rendered
                        )
                    )
                    return
                }
            }
        }

        // Fallback: render top heuristic candidates with :spatial-core VirtualViewRenderer
        val topCandidates = candidates.take(3)
        val updatedById = LinkedHashMap<String, CandidateSummary>()
        val rendered = mutableListOf<RenderedCandidate>()

        for (candidate in topCandidates) {
            val candPoseWc = PoseWC.fromQuaternion(
                candidate.pose.tx, candidate.pose.ty, candidate.pose.tz,
                candidate.pose.qx, candidate.pose.qy, candidate.pose.qz, candidate.pose.qw
            )
            val view = virtualRenderer.render(
                cloud = cloud,
                virtualPose = candPoseWc,
                sourceCamera = cameraModel,
                width = previewW,
                height = previewH
            )
            val refined = candidate.copy(
                unknownRatio = view.unknownRatio.coerceIn(0f, 1f),
                confidence = ((candidate.confidence + view.previewConfidence) * 0.5f).coerceIn(0f, 1f)
            )
            updatedById[refined.candidateId] = refined
            val jpegBytes = previewJpegEncoder?.let { encoder ->
                runCatching { encoder(view.exportDebugArgb(), previewW, previewH) }.getOrNull()
            } ?: ByteArray(0)
            rendered += RenderedCandidate(
                summary = refined,
                previewJpeg = jpegBytes,
                width = previewW,
                height = previewH
            )
        }

        if (rendered.isEmpty()) return
        candidates = candidates.map { updatedById[it.candidateId] ?: it }
        updateNavigationLocked(camPose, _guidanceState.value.mapCoverageConfidence.coerceAtLeast(0.1f))
        _previewPackets.tryEmit(
            VirtualPreviewPacket(
                mapVersion = mapVersion,
                shotId = currentGoal?.shotId ?: "default",
                isSimulatedPreview = true,
                candidates = rendered
            )
        )
    }

    override fun selectCandidate(candidateId: String) {
        synchronized(lock) {
            if (candidates.any { it.candidateId == candidateId }) {
                activeCandidateId = candidateId
                latestCameraPose?.let { updateNavigationLocked(it, subjectConfidence.coerceAtLeast(0.5f)) }
            }
        }
    }

    override fun rejectActiveCandidate() {
        synchronized(lock) {
            val currentId = activeCandidateId ?: return
            rejectedCandidateIds += currentId
            val remaining = candidates.filterNot { it.candidateId in rejectedCandidateIds }
            candidates = remaining
            activeCandidateId = remaining.firstOrNull()?.candidateId
            val cam = latestCameraPose
            if (activeCandidateId == null) {
                _guidanceState.value = _guidanceState.value.copy(
                    phase = GuidancePhase.NO_VALID_CANDIDATE,
                    activeCandidate = null,
                    alternatives = emptyList(),
                    navigation = null,
                    degradeReason = "备选机位已全部跳过，已切回 2D 自由拍摄"
                )
            } else if (cam != null) {
                updateNavigationLocked(cam, subjectConfidence.coerceAtLeast(0.5f))
            }
        }
    }

    override fun applySemanticRanking(
        mapVersion: Long,
        shotId: String,
        orderedCandidateIds: List<String>
    ) {
        synchronized(lock) {
            if (mapVersion != this.mapVersion) return
            if (currentGoal?.shotId != null && currentGoal?.shotId != shotId) return
            if (orderedCandidateIds.isEmpty() || candidates.isEmpty()) return
            val byId = candidates.associateBy { it.candidateId }
            val reordered = mutableListOf<CandidateSummary>()
            for (id in orderedCandidateIds) {
                if (id !in rejectedCandidateIds) {
                    byId[id]?.let { reordered += it }
                }
            }
            for (c in candidates) {
                if (c.candidateId !in rejectedCandidateIds && reordered.none { it.candidateId == c.candidateId }) {
                    reordered += c
                }
            }
            if (reordered.isNotEmpty()) {
                candidates = reordered
                activeCandidateId = reordered.first().candidateId
                latestCameraPose?.let { updateNavigationLocked(it, subjectConfidence.coerceAtLeast(0.5f)) }
            }
        }
    }

    override fun setLoadDegradeLevel(level: Int) {
        synchronized(lock) {
            loadDegradeLevel = level.coerceIn(0, 3)
        }
    }

    private fun replanLocked(camPose: Pose, frameConfidence: Float) {
        val subject = estimatedSubjectWorld ?: return
        val goal = currentGoal
        val shotType = goal?.shotType ?: ShotType.MEDIUM
        val shotAngle = goal?.angle ?: ShotAngle.EYE_LEVEL
        val capturedPoses = goal?.capturedPoses ?: emptyList()

        val floorY = latestPlanes
            .filter { it.orientation == PlaneOrientation.HORIZONTAL_UPWARD }
            .minByOrNull { abs(it.centerPose.ty - (camPose.ty - DEFAULT_EYE_HEIGHT_M)) }
            ?.centerPose?.ty
            ?: (camPose.ty - DEFAULT_EYE_HEIGHT_M)

        val (idealDist, distSamples) = when (shotType) {
            ShotType.WIDE -> 3.0f to listOf(2.6f, 3.2f)
            ShotType.MEDIUM, ShotType.TWO_SHOT, ShotType.OVER_THE_SHOULDER -> 2.0f to listOf(1.7f, 2.3f)
            ShotType.CLOSE_UP, ShotType.EXTREME_CLOSE_UP, ShotType.DETAIL -> 1.15f to listOf(1.0f, 1.35f)
            ShotType.POV, ShotType.OTHER -> 1.8f to listOf(1.5f, 2.1f)
        }
        val targetCamY = when (shotAngle) {
            ShotAngle.LOW_ANGLE -> floorY + 0.95f
            ShotAngle.HIGH_ANGLE -> floorY + 1.85f
            ShotAngle.OVERHEAD -> floorY + 2.10f
            ShotAngle.EYE_LEVEL, ShotAngle.OTHER -> camPose.ty.coerceIn(floorY + 1.15f, floorY + 1.75f)
        }

        val azimuthSteps = if (loadDegradeLevel >= 1) 6 else 10
        val camPos = Vec3(camPose.tx, camPose.ty, camPose.tz)
        val baseAzimuth = atan2(camPos.x - subject.x, camPos.z - subject.z)

        val generated = mutableListOf<CandidateSummary>()
        var idx = 1
        for (dist in distSamples) {
            for (step in 0 until azimuthSteps) {
                val offsetRad = ((step - azimuthSteps / 2) * (Math.PI.toFloat() / azimuthSteps))
                val az = baseAzimuth + offsetRad
                val cx = subject.x + dist * sin(az)
                val cz = subject.z + dist * cos(az)
                val candPos = Vec3(cx, targetCamY, cz)
                val candidateId = "cand-${mapVersion}-${idx++}"
                if (candidateId in rejectedCandidateIds) continue

                // Check minimum clearance from vertical wall planes
                val wallTooClose = latestPlanes.any { plane ->
                    plane.orientation == PlaneOrientation.VERTICAL &&
                        hypot(candPos.x - plane.centerPose.tx, candPos.z - plane.centerPose.tz) < 0.35f
                }
                if (wallTooClose) continue

                val pose = buildLookAtCvPose(candPos, subject)
                val distMove = hypot(candPos.x - camPos.x, candPos.z - camPos.z)
                val movementCost = (distMove / 4.0f).coerceIn(0f, 1f)
                val framingScore = (1f - abs(dist - idealDist) / max(idealDist, 0.5f)).coerceIn(0.2f, 1f)
                val visibility = if (wallTooClose) 0.2f else (1f - abs(offsetRad) / Math.PI.toFloat() * 0.35f).coerceIn(0.4f, 1f)
                val redundancy = computeRedundancy(candPos, capturedPoses)
                val unknownRatio = (1f - frameConfidence).coerceIn(0f, 0.8f)

                val score = (
                    0.32f * visibility +
                        0.28f * framingScore +
                        0.20f * frameConfidence -
                        0.12f * movementCost -
                        0.08f * redundancy
                    ).coerceIn(0f, 1f)

                generated += CandidateSummary(
                    candidateId = candidateId,
                    pose = pose,
                    score = score,
                    visibility = visibility,
                    framingScore = framingScore,
                    confidence = frameConfidence,
                    movementCost = movementCost,
                    unknownRatio = unknownRatio
                )
            }
        }

        val ranked = generated.sortedByDescending { it.score }.take(5)
        candidates = ranked
        activeCandidateId = ranked.firstOrNull()?.candidateId
        plannedSubjectWorld = subject
        needsReplan = false
        if (activeCandidateId == null) {
            _guidanceState.value = SpatialGuidanceState(
                mapVersion = mapVersion,
                tracking = TrackingStatus.TRACKING,
                phase = GuidancePhase.NO_VALID_CANDIDATE,
                mapCoverageConfidence = frameConfidence,
                degradeReason = "未找到安全可达的候选机位，已切回 2D 引导"
            )
        } else {
            updateNavigationLocked(camPose, frameConfidence)
        }
    }

    private fun updateNavigationLocked(camPose: Pose, frameConfidence: Float) {
        val active = candidates.firstOrNull { it.candidateId == activeCandidateId }
            ?: candidates.firstOrNull()
        if (active == null) {
            _guidanceState.value = _guidanceState.value.copy(
                phase = GuidancePhase.NO_VALID_CANDIDATE,
                activeCandidate = null,
                navigation = null
            )
            return
        }

        val nav = computeNavigationCommand(camPose, active.pose)
        val arrived = nav.distanceMeters <= ARRIVAL_DISTANCE_M &&
            abs(nav.yawDeltaDeg) <= ARRIVAL_YAW_DEG &&
            abs(nav.upMeters) <= ARRIVAL_HEIGHT_M
        val phase = if (arrived) GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE else GuidancePhase.NAVIGATING

        _guidanceState.value = SpatialGuidanceState(
            mapVersion = mapVersion,
            tracking = TrackingStatus.TRACKING,
            phase = phase,
            mapCoverageConfidence = frameConfidence,
            activeCandidate = active,
            alternatives = candidates.filterNot { it.candidateId == active.candidateId },
            navigation = nav,
            degradeReason = null
        )
    }

    private fun backProjectPrimarySubject(
        frame: SpatialObservationFrame,
        camPose: Pose
    ): Pair<Vec3, Float>? {
        val primary: ObservedSubject2D = frame.subjects2D.firstOrNull { it.isUserSelected }
            ?: frame.subjects2D.maxByOrNull {
                (it.box.right - it.box.left) * (it.box.bottom - it.box.top) * it.confidence
            }
            ?: return null

        val uNorm = (primary.box.left + primary.box.right) / 2f
        val vNorm = (primary.box.top + primary.box.bottom) / 2f

        val depthBuf = frame.depth ?: return null
        if (depthBuf.width <= 0 || depthBuf.height <= 0) return null
        val px = (uNorm * (depthBuf.width - 1)).toInt().coerceIn(0, depthBuf.width - 1)
        val py = (vNorm * (depthBuf.height - 1)).toInt().coerceIn(0, depthBuf.height - 1)
        val sampled = samplePatchMedianDepth(depthBuf, px, py) ?: return null
        val depthMeters = sampled.first
        val conf = sampled.second

        val intr: CameraIntrinsics = frame.intrinsics
        if (intr.fx <= 1f || intr.fy <= 1f) return null
        val uPx = uNorm * intr.width
        val vPx = vNorm * intr.height
        val pCam = Vec3(
            x = (uPx - intr.cx) * depthMeters / intr.fx,
            y = (vPx - intr.cy) * depthMeters / intr.fy,
            z = depthMeters
        )

        val rot = ArCoreCoordinateMath.rotateVectorByQuaternion(
            pCam.x, pCam.y, pCam.z,
            camPose.qx, camPose.qy, camPose.qz, camPose.qw
        )
        val pWorld = Vec3(camPose.tx + rot[0], camPose.ty + rot[1], camPose.tz + rot[2])
        return pWorld to conf
    }

    private fun samplePatchMedianDepth(
        depth: com.scenecue.spatial.contract.DepthBuffer,
        cx: Int,
        cy: Int
    ): Pair<Float, Float>? {
        val values = mutableListOf<Int>()
        var confSum = 0f
        var confCount = 0
        for (dy in -2..2) {
            val y = (cy + dy).coerceIn(0, depth.height - 1)
            for (dx in -2..2) {
                val x = (cx + dx).coerceIn(0, depth.width - 1)
                val idx = y * depth.width + x
                if (idx >= depth.depthCount) continue
                val mm = depth.depthAt(idx).toInt() and 0xFFFF
                if (mm in MIN_DEPTH_MM..MAX_DEPTH_MM) {
                    values.add(mm)
                    depth.confidenceAt(idx)?.let {
                        confSum += it / 255f
                        confCount += 1
                    }
                }
            }
        }
        if (values.isEmpty()) return null
        values.sort()
        val medianMm = values[values.size / 2]
        val meanConf = if (confCount > 0) (confSum / confCount).coerceIn(0.25f, 1f) else 0.75f
        return (medianMm / 1000f) to meanConf
    }

    private fun computeRedundancy(candPos: Vec3, capturedPoses: List<Pose>): Float {
        if (capturedPoses.isEmpty()) return 0f
        var maxPenalty = 0f
        for (p in capturedPoses) {
            val d = hypot(candPos.x - p.tx, candPos.z - p.tz)
            if (d < 1.0f) {
                maxPenalty = max(maxPenalty, (1f - d).coerceIn(0f, 1f))
            }
        }
        return maxPenalty
    }

    companion object {
        private const val DEFAULT_EYE_HEIGHT_M = 1.45f
        private const val MIN_DEPTH_MM = 300
        private const val MAX_DEPTH_MM = 8_000
        private const val ARRIVAL_DISTANCE_M = 0.30f
        private const val ARRIVAL_YAW_DEG = 15f
        private const val PREVIEW_WIDTH = 160
        private const val PREVIEW_HEIGHT = 120
        private const val TARGET_OBJECT_ID = 1

        private fun poseWcToContractPose(pose: PoseWC): Pose {
            val m = pose.rotation
            val q = rotationMatrixToQuaternion(
                m.m00, m.m01, m.m02,
                m.m10, m.m11, m.m12,
                m.m20, m.m21, m.m22
            )
            return Pose(
                tx = pose.translation.x,
                ty = pose.translation.y,
                tz = pose.translation.z,
                qx = q[0],
                qy = q[1],
                qz = q[2],
                qw = q[3]
            )
        }
        private const val ARRIVAL_HEIGHT_M = 0.25f
        private const val SUBJECT_REPLAN_DISTANCE_M = 0.40f

        /**
         * Gravity-aligned SE(3) relative navigation command from current camera pose [cam]
         * to target pose [target] (both in CV camera axes: +X right, +Y down, +Z forward).
         */
        fun computeNavigationCommand(cam: Pose, target: Pose): NavigationCommand {
            val dx = target.tx - cam.tx
            val dy = target.ty - cam.ty
            val dz = target.tz - cam.tz

            // Camera forward (+Z in CV) rotated into world space, projected onto XZ ground plane
            val camFwdW = ArCoreCoordinateMath.rotateVectorByQuaternion(
                0f, 0f, 1f, cam.qx, cam.qy, cam.qz, cam.qw
            )
            val fwdLen = hypot(camFwdW[0], camFwdW[2]).coerceAtLeast(1e-4f)
            val fx = camFwdW[0] / fwdLen
            val fz = camFwdW[2] / fwdLen
            // World +Y up: right = forward x up = (-fz, 0, fx) in right-handed coordinates?
            // Check: if forward = (0,0,-1) [looking -Z], right = (+1,0,0) = (-(-1), 0, 0) = (-fz, 0, fx). Yes!
            val rx = -fz
            val rz = fx

            val forwardMeters = dx * fx + dz * fz
            val rightMeters = dx * rx + dz * rz
            val upMeters = dy
            val horizontalDist = hypot(dx, dz)

            // Target forward vector for yaw/pitch delta
            val tgtFwdW = ArCoreCoordinateMath.rotateVectorByQuaternion(
                0f, 0f, 1f, target.qx, target.qy, target.qz, target.qw
            )
            val camYaw = atan2(camFwdW[0], camFwdW[2])
            val tgtYaw = atan2(tgtFwdW[0], tgtFwdW[2])
            var yawDeltaDeg = Math.toDegrees((camYaw - tgtYaw).toDouble()).toFloat()
            while (yawDeltaDeg > 180f) yawDeltaDeg -= 360f
            while (yawDeltaDeg < -180f) yawDeltaDeg += 360f

            val camPitch = atan2(camFwdW[1], hypot(camFwdW[0], camFwdW[2]))
            val tgtPitch = atan2(tgtFwdW[1], hypot(tgtFwdW[0], tgtFwdW[2]))
            val pitchDeltaDeg = Math.toDegrees((tgtPitch - camPitch).toDouble()).toFloat()

            val actionText = buildPrimaryActionText(
                forwardMeters = forwardMeters,
                rightMeters = rightMeters,
                upMeters = upMeters,
                yawDeltaDeg = yawDeltaDeg,
                horizontalDist = horizontalDist
            )

            return NavigationCommand(
                forwardMeters = forwardMeters,
                rightMeters = rightMeters,
                upMeters = upMeters,
                yawDeltaDeg = yawDeltaDeg,
                pitchDeltaDeg = pitchDeltaDeg,
                distanceMeters = horizontalDist,
                primaryActionText = actionText
            )
        }

        private fun buildPrimaryActionText(
            forwardMeters: Float,
            rightMeters: Float,
            upMeters: Float,
            yawDeltaDeg: Float,
            horizontalDist: Float
        ): String {
            if (horizontalDist <= ARRIVAL_DISTANCE_M) {
                if (abs(yawDeltaDeg) > ARRIVAL_YAW_DEG) {
                    val dir = if (yawDeltaDeg > 0f) "向右转" else "向左转"
                    return "${dir}约 ${abs(yawDeltaDeg).toInt()}° 对准主体"
                }
                if (abs(upMeters) > 0.25f) {
                    return when {
                        upMeters >= 0.35f -> "抬高手机并微调构图"
                        upMeters <= -0.35f -> "蹲下或放低手机并微调构图"
                        upMeters > 0f -> "稍微抬高手机"
                        else -> "稍微放低手机"
                    }
                }
                return "已到达推荐机位，进入 2D 精细构图"
            }

            val horizontal = if (abs(rightMeters) >= abs(forwardMeters)) {
                val dir = if (rightMeters > 0f) "向右移动" else "向左移动"
                "$dir ${fmtM(abs(rightMeters))} 米"
            } else {
                val dir = if (forwardMeters > 0f) "向前推进" else "向后退"
                "$dir ${fmtM(abs(forwardMeters))} 米"
            }
            val vertical = when {
                upMeters >= 0.35f -> "抬高手机"
                upMeters <= -0.35f -> "蹲下"
                else -> null
            }
            return if (vertical != null && abs(upMeters) >= 0.25f) {
                "${horizontal}并$vertical"
            } else {
                horizontal
            }
        }

        private fun fmtM(v: Float): String = String.format(Locale.US, "%.1f", max(0.1f, v))

        /** Build a CV-axis (+X right, +Y down, +Z forward) look-at Pose from [eye] toward [target]. */
        internal fun buildLookAtCvPose(eye: Vec3, target: Vec3): Pose {
            val zAxis = normalize(Vec3(target.x - eye.x, target.y - eye.y, target.z - eye.z))
            val worldUp = Vec3(0f, 1f, 0f)
            // +X right = zAxis x worldUp (since +Z forward, +Y down => +X = +Y x +Z = (-up) x forward = forward x up)
            val xAxis = normalize(cross(zAxis, worldUp))
            // +Y down = zAxis x xAxis
            val yAxis = normalize(cross(zAxis, xAxis))
            val q = rotationMatrixToQuaternion(
                xAxis.x, yAxis.x, zAxis.x,
                xAxis.y, yAxis.y, zAxis.y,
                xAxis.z, yAxis.z, zAxis.z
            )
            return Pose(eye.x, eye.y, eye.z, q[0], q[1], q[2], q[3])
        }

        private fun cross(a: Vec3, b: Vec3): Vec3 = Vec3(
            a.y * b.z - a.z * b.y,
            a.z * b.x - a.x * b.z,
            a.x * b.y - a.y * b.x
        )

        private fun normalize(v: Vec3): Vec3 {
            val len = sqrt(v.x * v.x + v.y * v.y + v.z * v.z)
            if (len < 1e-5f) return Vec3(0f, 0f, 1f)
            return Vec3(v.x / len, v.y / len, v.z / len)
        }

        private fun rotationMatrixToQuaternion(
            m00: Float, m01: Float, m02: Float,
            m10: Float, m11: Float, m12: Float,
            m20: Float, m21: Float, m22: Float
        ): FloatArray {
            val trace = m00 + m11 + m22
            val qx: Float
            val qy: Float
            val qz: Float
            val qw: Float
            if (trace > 0f) {
                val s = sqrt(trace + 1f) * 2f
                qw = 0.25f * s
                qx = (m21 - m12) / s
                qy = (m02 - m20) / s
                qz = (m10 - m01) / s
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                qw = (m21 - m12) / s
                qx = 0.25f * s
                qy = (m01 + m10) / s
                qz = (m02 + m20) / s
            } else if (m11 > m22) {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                qw = (m02 - m20) / s
                qx = (m01 + m10) / s
                qy = 0.25f * s
                qz = (m12 + m21) / s
            } else {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                qw = (m10 - m01) / s
                qx = (m02 + m20) / s
                qy = (m12 + m21) / s
                qz = 0.25f * s
            }
            val norm = sqrt(qx * qx + qy * qy + qz * qz + qw * qw).coerceAtLeast(1e-5f)
            return floatArrayOf(qx / norm, qy / norm, qz / norm, qw / norm)
        }
    }

    data class Vec3(val x: Float, val y: Float, val z: Float)
}
