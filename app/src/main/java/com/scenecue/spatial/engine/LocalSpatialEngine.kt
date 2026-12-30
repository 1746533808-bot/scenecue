package com.scenecue.spatial.engine

import com.scenecue.domain.model.CameraIntrinsics
import com.scenecue.domain.model.Pose
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.spatial.ar.ArCoreCoordinateMath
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
import com.scenecue.spatial.core.CameraCandidatePlanner
import com.scenecue.spatial.core.CameraCandidateSearch
import com.scenecue.spatial.core.CameraModel as CoreCameraModel
import com.scenecue.spatial.core.CandidateFraming as CoreCandidateFraming
import com.scenecue.spatial.core.DualSubjectConstraint
import com.scenecue.spatial.core.EvaluatedCandidate
import com.scenecue.spatial.core.ForegroundObstructionPolicy
import com.scenecue.spatial.core.FramingTarget
import com.scenecue.spatial.core.PoseGuidancePhase
import com.scenecue.spatial.core.PoseWC as CorePoseWC
import com.scenecue.spatial.core.PoseGuidancePlanner
import com.scenecue.spatial.core.RgbdFrame as CoreRgbdFrame
import com.scenecue.spatial.core.RefinementConfig
import com.scenecue.spatial.core.RealViewCheck
import com.scenecue.spatial.core.SpatialSceneFrameInput
import com.scenecue.spatial.core.SpatialSceneModelBuilder
import com.scenecue.spatial.core.SpatialTargetRegion
import com.scenecue.spatial.core.SubjectDepthBand
import com.scenecue.spatial.core.SubjectDepthBandSelector
import com.scenecue.spatial.core.ToricCameraPlanner
import com.scenecue.spatial.core.ToricSpaceSampler
import com.scenecue.spatial.core.TraversabilityMap as CoreTraversabilityMap
import com.scenecue.spatial.core.TargetVisibility
import com.scenecue.spatial.core.Vec3 as CoreVec3
import com.scenecue.spatial.core.GroundCell
import java.util.ArrayDeque
import com.scenecue.spatial.core.CloudPoint
import com.scenecue.spatial.core.ColoredPointCloud
import com.scenecue.spatial.core.DepthBackprojector
import com.scenecue.spatial.core.FloorPlaneEstimate
import com.scenecue.spatial.core.FloorPlaneEstimator
import com.scenecue.spatial.core.RenderOptions
import com.scenecue.spatial.core.VirtualViewRenderer
import java.util.Locale
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlin.math.acos
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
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
    private var keyframesSincePlan: Int = 0
    private var subjectMissFrames: Int = 0
    private var subjectConfidence: Float = 0f
    private var latestSceneCloud: ColoredPointCloud? = null
    private var latestGroundMap: CoreTraversabilityMap? = null
    private var latestPlanes: List<DetectedPlane> = emptyList()
    private var latestCameraPose: Pose? = null
    private var latestObservation: SpatialObservationFrame? = null
    private val recentObservations = ArrayDeque<SpatialObservationFrame>()
    private val sceneModelBuilder = SpatialSceneModelBuilder(
        voxelSizeMeters = 0.04f,
        maxPoints = MAX_SCENE_POINTS,
        sampleStride = 2,
        minTargetPoints = MIN_TARGET_POINTS
    )
    private val candidatePlanner = CameraCandidatePlanner()
    private val candidateSearch = CameraCandidateSearch(planner = candidatePlanner)

    // Candidate management
    private var candidates: List<CandidateSummary> = emptyList()
    private var activeCandidateId: String? = null
    private val rejectedCandidateIds = mutableSetOf<String>()
    private val candidateWaypoints = mutableMapOf<String, List<Pose>>()

    private data class CandidateOption(
        val id: String,
        val label: String,
        val pose: CorePoseWC,
        val score: Float,
        val visibility: Float,
        val framingScore: Float,
        val confidence: Float,
        val movementCost: Float,
        val unknownRatio: Float,
        val path: List<CoreVec3>
    )

    override fun resetSession(capabilities: SpatialCapabilities) {
        synchronized(lock) {
            this.capabilities = capabilities
            qualityGate.reset()
            mapVersion = 0L
            estimatedSubjectWorld = null
            plannedSubjectWorld = null
            needsReplan = true
            keyframesSincePlan = 0
            subjectMissFrames = 0
            subjectConfidence = 0f
            latestSceneCloud = null
            latestGroundMap = null
            latestPlanes = emptyList()
            latestCameraPose = null
            latestObservation = null
            recentObservations.clear()
            candidates = emptyList()
            activeCandidateId = null
            candidateWaypoints.clear()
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
            val previousGoal = currentGoal
            val changed = previousGoal == null ||
                previousGoal.projectId != goal.projectId ||
                previousGoal.planVersion != goal.planVersion ||
                previousGoal.shotId != goal.shotId ||
                previousGoal.shotType != goal.shotType ||
                previousGoal.angle != goal.angle ||
                previousGoal.targetSubjectIds != goal.targetSubjectIds ||
                previousGoal.framing != goal.framing ||
                previousGoal.camera != goal.camera
            currentGoal = goal
            if (changed) {
                rejectedCandidateIds.clear()
                activeCandidateId = null
                candidates = emptyList()
                candidateWaypoints.clear()
                recentObservations.clear()
                estimatedSubjectWorld = null
                plannedSubjectWorld = null
                latestSceneCloud = null
                latestGroundMap = null
                latestObservation = null
                subjectConfidence = 0f
                needsReplan = true
                keyframesSincePlan = 0
                subjectMissFrames = 0
                mapVersion += 1
                _guidanceState.value = _guidanceState.value.copy(
                    mapVersion = mapVersion,
                    phase = GuidancePhase.NEEDS_MORE_OBSERVATION,
                    activeCandidate = null,
                    alternatives = emptyList(),
                    navigation = null,
                    degradeReason = "镜头目标已更新，请重新观察主体和周边空间"
                )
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

            // 1. Confidence-aware quality circuit breaker.
            // Keep the already-built local map/candidates on transient failures; a single bad
            // depth frame must not force the user to rescan the whole scene. On recovery a replan
            // refreshes candidates from the retained keyframes plus the new observation.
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
            latestObservation = frame
            if (frame.planes.isNotEmpty()) {
                latestPlanes = frame.planes
            }
            if (shouldStoreSpatialKeyframe(frame)) {
                recentObservations.addLast(frame)
                while (recentObservations.size > MAX_SCENE_FRAMES) {
                    recentObservations.removeFirst()
                }
                keyframesSincePlan += 1
                if (candidates.isEmpty() || needsReplan ||
                    keyframesSincePlan >= REPLAN_KEYFRAME_INTERVAL
                ) {
                    mapVersion += 1
                    needsReplan = true
                }
            }

            // 2. Back-project primary 2D subject into 3D world coordinates
            val projected = backProjectPrimarySubject(frame, camPose)
            if (projected != null) {
                subjectMissFrames = 0
                estimatedSubjectWorld = estimatedSubjectWorld?.let { prev ->
                    // Exponential moving average to damp jitter
                    Vec3(
                        prev.x * 0.65f + projected.first.x * 0.35f,
                        prev.y * 0.65f + projected.first.y * 0.35f,
                        prev.z * 0.65f + projected.first.z * 0.35f
                    )
                } ?: projected.first
                subjectConfidence = projected.second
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
                    if (moved > SUBJECT_REPLAN_DISTANCE_M) {
                        mapVersion += 1
                        needsReplan = true
                    }
                }
            } else {
                subjectMissFrames += 1
                if (estimatedSubjectWorld == null || subjectMissFrames >= MAX_SUBJECT_MISS_FRAMES) {
                    estimatedSubjectWorld = null
                    plannedSubjectWorld = null
                    latestSceneCloud = null
                    latestGroundMap = null
                    candidates = emptyList()
                    activeCandidateId = null
                    candidateWaypoints.clear()
                    recentObservations.clear()
                    keyframesSincePlan = 0
                    needsReplan = true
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
        val intr = frame.intrinsics
        if (candidates.isEmpty() || intr.width <= 0 || intr.height <= 0) return

        val cameraModel = CoreCameraModel(
            fx = intr.fx,
            fy = intr.fy,
            cx = intr.cx,
            cy = intr.cy,
            width = intr.width,
            height = intr.height
        )

        // Prefer the multi-frame fused scene model built during replanning; only fall back to
        // back-projecting the current frame when no fused model is available yet. Re-rendering
        // never replaces the ground-constrained candidate list produced by replanLocked.
        val cloud: ColoredPointCloud = latestSceneCloud?.takeIf { it.points.isNotEmpty() }
            ?: buildSingleFrameCloud(frame, camPose, cameraModel)
            ?: return

        val previewW = PREVIEW_WIDTH
        val previewH = PREVIEW_HEIGHT
        val updatedById = LinkedHashMap<String, CandidateSummary>()
        val rendered = mutableListOf<RenderedCandidate>()

        for (candidate in candidates.take(3)) {
            val candPoseWc = CorePoseWC.fromQuaternion(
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
        val order = candidates.map { updatedById[it.candidateId] ?: it }
        candidates = order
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

    private fun buildSingleFrameCloud(
        frame: SpatialObservationFrame,
        camPose: Pose,
        cameraModel: CoreCameraModel
    ): ColoredPointCloud? {
        val depthBuf = frame.depth ?: return null
        if (depthBuf.width <= 0 || depthBuf.height <= 0) return null
        val decodedRgb = frame.keyframeRgbJpeg?.let { bytes ->
            runCatching { rgbDecoder?.invoke(bytes) }.getOrNull()
        }
        val sourcePoseWc = CorePoseWC.fromQuaternion(
            camPose.tx, camPose.ty, camPose.tz,
            camPose.qx, camPose.qy, camPose.qz, camPose.qw
        )
        val rgbd = CoreRgbdFrame(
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
        if (rawPoints.isEmpty()) return null

        val primarySubject = frame.subjects2D.firstOrNull { it.isUserSelected }
            ?: frame.subjects2D.maxByOrNull { (it.box.right - it.box.left) * (it.box.bottom - it.box.top) * it.confidence }
        val taggedPoints: List<CloudPoint> = if (primarySubject != null) {
            val box = primarySubject.box
            val invSourcePose = sourcePoseWc.inverse()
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
        return ColoredPointCloud(
            points = taggedPoints,
            pointSizeMeters = 0.04f,
            sourceFrameIds = listOf(frame.frameId)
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
            candidateWaypoints.remove(currentId)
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

    private fun candidateOption(
        evaluated: EvaluatedCandidate,
        id: String = evaluated.id,
        label: String = evaluated.label,
        pose: CorePoseWC = evaluated.pose,
        score: Float = evaluated.score
    ): CandidateOption = CandidateOption(
        id = id,
        label = label,
        pose = pose,
        score = score,
        visibility = evaluated.visibility.conservativeVisibility,
        framingScore = evaluated.framing?.framingScore ?: 0f,
        confidence = evaluated.render.sceneView.previewConfidence,
        movementCost = evaluated.movementCost,
        unknownRatio = evaluated.visibility.unknownRatio,
        path = evaluated.path?.waypoints.orEmpty()
    )

    private fun planSingleSubjectCandidates(
        sceneCloud: com.scenecue.spatial.core.ColoredPointCloud,
        targetObjectIds: Set<Int>,
        targetWorld: CoreVec3,
        currentPose: CorePoseWC,
        sourceCamera: CoreCameraModel,
        framing: FramingTarget,
        groundMap: CoreTraversabilityMap?,
        maxWalkPathMeters: Float
    ): Pair<List<CandidateOption>, String> {
        val search = candidateSearch.search(
            sceneCloud = sceneCloud,
            targetObjectIds = targetObjectIds,
            targetWorld = targetWorld,
            currentPose = currentPose,
            sourceCamera = sourceCamera,
            framing = framing,
            renderWidth = PLAN_RENDER_WIDTH,
            renderHeight = PLAN_RENDER_HEIGHT,
            groundMap = groundMap,
            clearanceMeters = STANDING_CLEARANCE_METERS,
            maxPathLengthMeters = maxWalkPathMeters,
            config = RefinementConfig(
                maxRounds = if (loadDegradeLevel == 0) 1 else 0,
                lateralStepMeters = 0.20f,
                depthStepMeters = 0.20f,
                heightStepMeters = 0.12f,
                minScoreGain = MIN_REFINEMENT_SCORE_GAIN,
                sceneVersion = mapVersion
            )
        )
        val candidates = search.initialPlan.accepted.toMutableList()
        search.finalBest?.let { refined ->
            if (candidates.none { it.id == refined.id }) candidates += refined
        }
        return candidates.map { candidateOption(it) } to search.message
    }

    private fun planDualSubjectCandidates(
        sceneCloud: com.scenecue.spatial.core.ColoredPointCloud,
        objectA: Int,
        objectB: Int,
        worldA: CoreVec3,
        worldB: CoreVec3,
        currentPose: CorePoseWC,
        sourceCamera: CoreCameraModel,
        framing: FramingTarget,
        groundMap: CoreTraversabilityMap?,
        maxWalkPathMeters: Float,
        shotType: ShotType?
    ): Pair<List<CandidateOption>, String> {
        val dual = DualSubjectConstraint(
            objectIdA = objectA,
            objectIdB = objectB,
            worldA = worldA,
            worldB = worldB,
            targetX_A = if (shotType == ShotType.OVER_THE_SHOULDER) 0.18f else 0.35f,
            targetX_B = 0.68f,
            targetY_A = 0.52f,
            targetY_B = 0.50f
        )
        val toricConfig = com.scenecue.spatial.core.ToricSpaceConfig()
        val result = ToricCameraPlanner(planner = candidatePlanner).plan(
            sceneCloud = sceneCloud,
            dual = dual,
            currentPose = currentPose,
            sourceCamera = sourceCamera,
            framing = framing,
            renderWidth = PLAN_RENDER_WIDTH,
            renderHeight = PLAN_RENDER_HEIGHT,
            groundMap = groundMap,
            clearanceMeters = STANDING_CLEARANCE_METERS,
            maxPathLengthMeters = maxWalkPathMeters,
            toricConfig = toricConfig
        )
        val candidates = result.accepted.map { toric ->
            candidateOption(
                evaluated = toric.evaluated,
                id = toric.candidate.id,
                label = toric.candidate.label,
                pose = toric.candidate.pose,
                score = toric.score
            )
        }.toMutableList()

        val current = candidatePlanner.evaluatePose(
            id = "current",
            label = "current",
            pose = currentPose,
            sceneCloud = sceneCloud,
            targetObjectIds = setOf(objectA, objectB),
            targetWorld = (worldA + worldB) * 0.5f,
            currentPose = currentPose,
            sourceCamera = sourceCamera,
            framing = framing,
            renderWidth = PLAN_RENDER_WIDTH,
            renderHeight = PLAN_RENDER_HEIGHT,
            groundMap = groundMap,
            clearanceMeters = STANDING_CLEARANCE_METERS,
            maxPathLengthMeters = maxWalkPathMeters
        )
        val currentLayoutError = ToricSpaceSampler().layoutError(
            pose = currentPose,
            camera = sourceCamera,
            dual = dual,
            config = toricConfig
        )
        if (current.accepted && currentLayoutError <= toricConfig.maxAcceptableLayoutError) {
            val layoutScore = (1f - currentLayoutError.coerceIn(0f, 1f))
            candidates += candidateOption(
                evaluated = current,
                score = current.score * (0.75f + 0.25f * layoutScore)
            )
        }
        return candidates to result.message
    }

    private fun replanLocked(camPose: Pose, frameConfidence: Float) {
        candidateWaypoints.clear()
        val goal = currentGoal
        val frameInputs = recentObservations.mapNotNull(::toSceneFrameInput)
        if (frameInputs.isEmpty()) {
            publishNeedMoreObservation(frameConfidence, "没有可用的目标区域与对齐深度帧")
            return
        }
        val requestedObjectIds = frameInputs
            .flatMap { it.targetRegions }
            .map { it.objectId }
            .toSet()
        if (requestedObjectIds.isEmpty()) {
            publishNeedMoreObservation(frameConfidence, "当前观测没有可绑定的目标主体区域")
            return
        }
        val latestDepthPixels = frameInputs.last().rgbd.sourceDepthWidth *
            frameInputs.last().rgbd.sourceDepthHeight
        val sampleStride = when {
            latestDepthPixels >= 100_000 -> 4
            latestDepthPixels >= 20_000 -> 2
            else -> 1
        }
        val sceneResult = sceneModelBuilder.build(
            frames = frameInputs,
            targetObjectIds = requestedObjectIds,
            sampleStride = sampleStride
        )
        val model = sceneResult.model
        if (model == null) {
            latestSceneCloud = null
            latestGroundMap = null
            candidates = emptyList()
            activeCandidateId = null
            plannedSubjectWorld = null
            needsReplan = true
            publishNeedMoreObservation(
                frameConfidence,
                "三维主体支持点不足（${sceneResult.targetPointCount} 点；${sceneResult.reason}），请重新对准主体并缓慢移动采集"
            )
            return
        }
        latestSceneCloud = model.cloud

        val pointsPerObject = model.cloud.points.groupingBy { it.objectId }.eachCount()
        val dualRequired = goal?.targetSubjectIds?.size?.let { it >= 2 } == true ||
            goal?.shotType == ShotType.TWO_SHOT ||
            goal?.shotType == ShotType.OVER_THE_SHOULDER
        val availableObjectIds = requestedObjectIds.filter {
            (pointsPerObject[it] ?: 0) >= MIN_TARGET_POINTS_PER_SUBJECT
        }
        if (dualRequired && (1 !in availableObjectIds || 2 !in availableObjectIds)) {
            publishNeedMoreObservation(
                frameConfidence,
                "当前镜头需要两个主体，但三维支持点为 A=${pointsPerObject[1] ?: 0}、B=${pointsPerObject[2] ?: 0}；请让两个主体都入框并再缓慢观察"
            )
            return
        }
        val useDualToric = dualRequired && 1 in availableObjectIds && 2 in availableObjectIds
        val planningObjectIds = if (useDualToric) {
            setOf(1, 2)
        } else {
            val mainObjectId = availableObjectIds.maxByOrNull { pointsPerObject[it] ?: 0 }
                ?: requestedObjectIds.first()
            setOf(mainObjectId)
        }
        val targetA = if (useDualToric) model.cloud.filterObjectIds(setOf(1)).centroid() else null
        val targetB = if (useDualToric) model.cloud.filterObjectIds(setOf(2)).centroid() else null
        val planTargetWorld = if (targetA != null && targetB != null) {
            (targetA + targetB) * 0.5f
        } else {
            model.cloud.filterObjectIds(planningObjectIds).centroid() ?: model.targetWorld
        }

        val currentCorePose = camPose.toCorePose()
        val sourceCamera = frameInputs.last().rgbd.intrinsics
        val groundMap = buildGroundMap(model.cloud, camPose)
        latestGroundMap = groundMap
        val maxWalkPathMeters = maximumWalkPathMeters(goal)
        val planningResult = runCatching {
            if (useDualToric && targetA != null && targetB != null) {
                planDualSubjectCandidates(
                    sceneCloud = model.cloud,
                    objectA = 1,
                    objectB = 2,
                    worldA = targetA,
                    worldB = targetB,
                    currentPose = currentCorePose,
                    sourceCamera = sourceCamera,
                    framing = framingTarget(goal),
                    groundMap = groundMap,
                    maxWalkPathMeters = maxWalkPathMeters,
                    shotType = goal?.shotType
                )
            } else {
                planSingleSubjectCandidates(
                    sceneCloud = model.cloud,
                    targetObjectIds = planningObjectIds,
                    targetWorld = planTargetWorld,
                    currentPose = currentCorePose,
                    sourceCamera = sourceCamera,
                    framing = framingTarget(goal),
                    groundMap = groundMap,
                    maxWalkPathMeters = maxWalkPathMeters
                )
            }
        }.getOrElse { error ->
            candidates = emptyList()
            activeCandidateId = null
            plannedSubjectWorld = null
            needsReplan = true
            _guidanceState.value = SpatialGuidanceState(
                mapVersion = mapVersion,
                tracking = TrackingStatus.TRACKING,
                phase = GuidancePhase.NO_VALID_CANDIDATE,
                mapCoverageConfidence = frameConfidence,
                degradeReason = "三维候选评估失败：${error.message ?: error.javaClass.simpleName}"
            )
            return
        }

        val plannerCandidates = planningResult.first
        val planMessage = planningResult.second
        val evaluated = plannerCandidates.mapNotNull { candidate ->
            val movementMeters = (candidate.pose.translation - currentCorePose.translation).length()
            if (groundMap == null && movementMeters > MAX_UNMAPPED_MOVE_METERS) return@mapNotNull null
            val targetDistance = (candidate.pose.translation - planTargetWorld).length()
            goal?.camera?.minDistanceM?.let { minDistance ->
                if (targetDistance < minDistance) return@mapNotNull null
            }
            goal?.camera?.maxDistanceM?.let { maxDistance ->
                if (targetDistance > maxDistance) return@mapNotNull null
            }
            val appPose = candidate.pose.toDomainPose()
            val redundancy = computeRedundancy(
                Vec3(candidate.pose.translation.x, candidate.pose.translation.y, candidate.pose.translation.z),
                goal?.capturedPoses ?: emptyList()
            )
            val floorY = groundMap?.floorY
                ?: latestPlanes.firstOrNull { it.orientation == PlaneOrientation.HORIZONTAL_UPWARD }
                    ?.centerPose?.ty
                ?: (camPose.ty - DEFAULT_EYE_HEIGHT_M)
            val desiredCameraY = desiredCameraHeightFor(goal, floorY, camPose.ty)
            val angleHeightPenalty = if (desiredCameraY != null) {
                (abs(candidate.pose.translation.y - desiredCameraY) / HEIGHT_PENALTY_RANGE_M)
                    .coerceIn(0f, 1f) * PREFERRED_HEIGHT_SCORE_WEIGHT
            } else {
                0f
            }
            val stableScore = (
                candidate.score - REDUNDANCY_SCORE_WEIGHT * redundancy - angleHeightPenalty
                ).coerceIn(0f, 1f)
            val candidateId = "m$mapVersion-${candidate.id}"
            val eyeOffset = groundMap?.let { camPose.ty - it.floorY } ?: 0f
            candidateWaypoints[candidateId] = candidate.path
                .map { waypoint ->
                    val eye = CoreVec3(waypoint.x, waypoint.y + eyeOffset, waypoint.z)
                    CorePoseWC.lookAt(eye, planTargetWorld).toDomainPose()
                }
                .orEmpty()
            candidateId to CandidateSummary(
                candidateId = candidateId,
                pose = appPose,
                score = stableScore,
                visibility = candidate.visibility,
                framingScore = candidate.framingScore,
                confidence = candidate.confidence * model.targetConfidence,
                movementCost = candidate.movementCost,
                unknownRatio = candidate.unknownRatio
            )
        }.sortedByDescending { it.second.score }

        if (evaluated.isEmpty()) {
            candidates = emptyList()
            activeCandidateId = null
            plannedSubjectWorld = null
            needsReplan = true
            publishNeedMoreObservation(
                frameConfidence,
                if (groundMap == null) {
                    "未建立可靠地面通行图；三维算法不建议离开当前位置，请扫到地面后重试"
                } else {
                    planMessage.ifBlank { "没有通过硬约束的安全候选机位" }
                }
            )
            return
        }

        val currentId = plannerCandidates.firstOrNull { it.label == "current" }
            ?.let { "m$mapVersion-${it.id}" }
        val currentCandidate = evaluated.firstOrNull { it.first == currentId }?.second
        val bestCandidate = evaluated.first().second
        val selected = if (currentCandidate != null &&
            bestCandidate.candidateId != currentCandidate.candidateId &&
            bestCandidate.score - currentCandidate.score < MIN_MOVE_SCORE_GAIN
        ) {
            currentCandidate
        } else {
            bestCandidate
        }
        candidates = (listOf(selected) + evaluated.map { it.second }
            .filterNot { it.candidateId == selected.candidateId })
            .take(MAX_GUIDANCE_CANDIDATES)
        activeCandidateId = selected.candidateId
        estimatedSubjectWorld = Vec3(model.targetWorld.x, model.targetWorld.y, model.targetWorld.z)
        subjectConfidence = (model.targetConfidence * frameConfidence).coerceIn(0f, 1f)
        plannedSubjectWorld = estimatedSubjectWorld
        needsReplan = false
        keyframesSincePlan = 0
        updateNavigationLocked(camPose, subjectConfidence)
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

        val currentCorePose = camPose.toCorePose()
        val remainingWaypoints = candidateWaypoints[active.candidateId]
            .orEmpty()
            .dropWhile { waypoint ->
                (waypoint.tx - camPose.tx) * (waypoint.tx - camPose.tx) +
                    (waypoint.ty - camPose.ty) * (waypoint.ty - camPose.ty) +
                    (waypoint.tz - camPose.tz) * (waypoint.tz - camPose.tz) <=
                    PATH_WAYPOINT_ARRIVAL_METERS * PATH_WAYPOINT_ARRIVAL_METERS
            }
        val usingIntermediateWaypoint = remainingWaypoints.size > 1
        val guidanceTarget = if (usingIntermediateWaypoint) {
            remainingWaypoints.first()
        } else {
            active.pose
        }
        val framing = framingTarget(currentGoal)
        val realViewCheck = latestObservation?.let { observation ->
            buildRealViewCheck(observation, framing)
        }
        val result = PoseGuidancePlanner.plan(
            currentPose = currentCorePose,
            targetPose = guidanceTarget.toCorePose(),
            framing = framing,
            foregroundPolicy = ForegroundObstructionPolicy(),
            realViewCheck = realViewCheck
        )
        val actionText = if (usingIntermediateWaypoint &&
            result.phase == PoseGuidancePhase.ARRIVED_FOR_2D_FINE_TUNE
        ) {
            "已到达路径点，继续下一段"
        } else {
            result.primaryActionText
        }
        val nav = NavigationCommand(
            forwardMeters = result.forwardMeters,
            rightMeters = result.rightMeters,
            upMeters = result.upMeters,
            yawDeltaDeg = result.yawDeltaDeg,
            pitchDeltaDeg = result.pitchDeltaDeg,
            distanceMeters = result.horizontalDistanceMeters,
            primaryActionText = actionText,
            waypointsWorld = remainingWaypoints
        )
        val phase = if (usingIntermediateWaypoint &&
            result.phase == PoseGuidancePhase.ARRIVED_FOR_2D_FINE_TUNE
        ) {
            GuidancePhase.NAVIGATING
        } else when (result.phase) {
            PoseGuidancePhase.ARRIVED_FOR_2D_FINE_TUNE,
            PoseGuidancePhase.EARLY_ACHIEVED -> GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE
            PoseGuidancePhase.NAVIGATING -> GuidancePhase.NAVIGATING
            PoseGuidancePhase.PREDICTION_ERROR -> GuidancePhase.NO_VALID_CANDIDATE
        }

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

    private fun shouldStoreSpatialKeyframe(frame: SpatialObservationFrame): Boolean {
        val depth = frame.depth ?: return false
        if (depth.width <= 0 || depth.height <= 0 || frame.intrinsics.fx <= 1f || frame.intrinsics.fy <= 1f) {
            return false
        }
        if (frame.subjects2D.isEmpty()) return false
        if (frame.subjects2D.none { sampleSubjectDepth(depth, it.box) != null }) return false
        val previous = recentObservations.peekLast() ?: return true
        val previousPose = previous.cameraPose
        val currentPose = frame.cameraPose
        val dx = currentPose.tx - previousPose.tx
        val dy = currentPose.ty - previousPose.ty
        val dz = currentPose.tz - previousPose.tz
        val translation = sqrt(dx * dx + dy * dy + dz * dz)
        if (translation >= KEYFRAME_TRANSLATION_METERS) return true

        val previousForward = ArCoreCoordinateMath.rotateVectorByQuaternion(
            0f, 0f, 1f,
            previousPose.qx, previousPose.qy, previousPose.qz, previousPose.qw
        )
        val currentForward = ArCoreCoordinateMath.rotateVectorByQuaternion(
            0f, 0f, 1f,
            currentPose.qx, currentPose.qy, currentPose.qz, currentPose.qw
        )
        val dot = (
            previousForward[0] * currentForward[0] +
                previousForward[1] * currentForward[1] +
                previousForward[2] * currentForward[2]
            ).coerceIn(-1f, 1f)
        val rotationDeg = Math.toDegrees(acos(dot).toDouble()).toFloat()
        return rotationDeg >= KEYFRAME_ROTATION_DEG
    }

    private fun toSceneFrameInput(frame: SpatialObservationFrame): SpatialSceneFrameInput? {
        val depth = frame.depth ?: return null
        val intrinsics = frame.intrinsics
        if (depth.width <= 0 || depth.height <= 0 || intrinsics.width <= 0 || intrinsics.height <= 0) {
            return null
        }
        val scaleX = depth.width.toFloat() / intrinsics.width
        val scaleY = depth.height.toFloat() / intrinsics.height
        val coreCamera = CoreCameraModel(
            fx = intrinsics.fx * scaleX,
            fy = intrinsics.fy * scaleY,
            cx = intrinsics.cx * scaleX,
            cy = intrinsics.cy * scaleY,
            width = depth.width,
            height = depth.height
        )
        val corePose = CorePoseWC.fromQuaternion(
            tx = frame.cameraPose.tx,
            ty = frame.cameraPose.ty,
            tz = frame.cameraPose.tz,
            qx = frame.cameraPose.qx,
            qy = frame.cameraPose.qy,
            qz = frame.cameraPose.qz,
            qw = frame.cameraPose.qw
        )
        val sourceWidth = frame.depthAlignment?.sourceWidth?.takeIf { it > 0 } ?: depth.width
        val sourceHeight = frame.depthAlignment?.sourceHeight?.takeIf { it > 0 } ?: depth.height
        val confidenceUsable = hasUsableDepthConfidence(frame)
        val decodedRgb = frame.keyframeRgbJpeg?.let { bytes ->
            runCatching { rgbDecoder?.invoke(bytes) }.getOrNull()
        }
        val rgbd = CoreRgbdFrame(
            frameId = frame.frameId,
            pose = corePose,
            intrinsics = coreCamera,
            depthWidth = depth.width,
            depthHeight = depth.height,
            depthMm = depth.copyDepthMm(),
            confidence = if (confidenceUsable) depth.copyConfidence() else null,
            rgbArgb = decodedRgb?.argb,
            rgbWidth = decodedRgb?.width ?: 0,
            rgbHeight = decodedRgb?.height ?: 0,
            sourceDepthWidth = sourceWidth.coerceAtMost(depth.width),
            sourceDepthHeight = sourceHeight.coerceAtMost(depth.height),
            minConfidence = if (confidenceUsable) MIN_DEPTH_CONFIDENCE else 0f
        )
        return SpatialSceneFrameInput(rgbd, targetRegionsFor(frame, depth))
    }

    private fun targetRegionsFor(
        frame: SpatialObservationFrame,
        depth: com.scenecue.spatial.contract.DepthBuffer
    ): List<SpatialTargetRegion> {
        val subjects = frame.subjects2D
        if (subjects.isEmpty()) return emptyList()
        val goal = currentGoal
        val requestedIds = goal?.targetSubjectIds.orEmpty()
        val dualRequired = requestedIds.size >= 2 ||
            goal?.shotType == ShotType.TWO_SHOT ||
            goal?.shotType == ShotType.OVER_THE_SHOULDER
        val selected = if (dualRequired) {
            val explicit = requestedIds.take(2).mapIndexedNotNull { index, id ->
                subjects.firstOrNull { it.subjectId == id }?.let { (index + 1) to it }
            }
            when {
                explicit.size >= 2 -> explicit
                requestedIds.isEmpty() && subjects.size >= 2 -> subjects
                    .sortedByDescending { subjectAreaScore(it) }
                    .take(2)
                    .mapIndexed { index, subject -> (index + 1) to subject }
                explicit.isNotEmpty() -> explicit
                else -> listOf(SPATIAL_TARGET_OBJECT_ID to primarySubject(subjects))
            }
        } else {
            listOf(SPATIAL_TARGET_OBJECT_ID to primarySubject(subjects))
        }
        return selected.mapNotNull { (objectId, subject) ->
            val band = sampleSubjectDepth(depth, subject.box) ?: return@mapNotNull null
            SpatialTargetRegion(
                objectId = objectId,
                left = subject.box.left.coerceIn(0f, 1f),
                top = subject.box.top.coerceIn(0f, 1f),
                right = subject.box.right.coerceIn(0f, 1f),
                bottom = subject.box.bottom.coerceIn(0f, 1f),
                confidence = subject.confidence.coerceIn(0f, 1f),
                centerDepthMeters = band.centerMeters,
                depthToleranceMeters = max(
                    MIN_TARGET_DEPTH_BAND_M,
                    band.toleranceMeters
                )
            )
        }
    }

    private fun primarySubject(subjects: List<ObservedSubject2D>): ObservedSubject2D =
        subjects.firstOrNull { it.isUserSelected }
            ?: subjects.maxBy { subjectAreaScore(it) }

    private fun subjectAreaScore(subject: ObservedSubject2D): Float =
        (subject.box.right - subject.box.left) *
            (subject.box.bottom - subject.box.top) * subject.confidence

    private fun sampleSubjectDepth(
        depth: com.scenecue.spatial.contract.DepthBuffer,
        box: com.scenecue.spatial.contract.NormalizedBox
    ): SubjectDepthBand? {
        val x0 = (box.left * depth.width).toInt().coerceIn(0, depth.width - 1)
        val x1 = (box.right * depth.width).toInt().coerceIn(x0, depth.width - 1)
        val y0 = (box.top * depth.height).toInt().coerceIn(0, depth.height - 1)
        val y1 = (box.bottom * depth.height).toInt().coerceIn(y0, depth.height - 1)
        val stride = (max(x1 - x0, y1 - y0) / SUBJECT_DEPTH_SAMPLE_BUDGET).coerceAtLeast(1)
        val values = ArrayList<Int>()
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                val index = y * depth.width + x
                if (index < depth.depthCount) {
                    val millimeters = depth.depthAt(index).toInt() and 0xFFFF
                    if (millimeters in MIN_DEPTH_MM..MAX_DEPTH_MM) values += millimeters
                }
                x += stride
            }
            y += stride
        }
        if (values.isEmpty()) return null
        return SubjectDepthBandSelector.select(
            valuesMm = values,
            minDepthMm = MIN_DEPTH_MM,
            maxDepthMm = MAX_DEPTH_MM,
            minSamples = MIN_SUBJECT_DEPTH_SAMPLES
        )
    }

    private fun hasUsableDepthConfidence(frame: SpatialObservationFrame): Boolean {
        val mean = frame.quality?.depthConfidenceMean ?: return true
        return mean >= MIN_DEPTH_CONFIDENCE
    }

    private fun buildRealViewCheck(
        frame: SpatialObservationFrame,
        framing: FramingTarget
    ): RealViewCheck? {
        if (currentGoal?.targetSubjectIds?.size?.let { it >= 2 } == true) return null
        val subject = frame.subjects2D.firstOrNull { it.isUserSelected }
            ?: frame.subjects2D.maxByOrNull { subjectAreaScore(it) }
            ?: return null
        if (subject.subjectId == "spatial-center") return null
        val depth = frame.depth ?: return null
        val depthBand = sampleSubjectDepth(depth, subject.box) ?: return null
        val centerDepth = depthBand.centerMeters
        val confidenceUsable = hasUsableDepthConfidence(frame)
        val box = subject.box
        val x0 = (box.left * depth.width).toInt().coerceIn(0, depth.width - 1)
        val x1 = (box.right * depth.width).toInt().coerceIn(x0, depth.width - 1)
        val y0 = (box.top * depth.height).toInt().coerceIn(0, depth.height - 1)
        val y1 = (box.bottom * depth.height).toInt().coerceIn(y0, depth.height - 1)
        val regionStep = (max(x1 - x0, y1 - y0) / REAL_VIEW_REGION_SAMPLE_BUDGET).coerceAtLeast(1)
        val depthTolerance = max(MIN_TARGET_DEPTH_BAND_M, depthBand.toleranceMeters)
        var targetSamples = 0
        var visible = 0
        var occluded = 0
        var unknown = 0
        var y = y0
        while (y <= y1) {
            var x = x0
            while (x <= x1) {
                targetSamples++
                val index = y * depth.width + x
                val millimeters = if (index < depth.depthCount) depth.depthAt(index).toInt() and 0xFFFF else 0
                val confidence = if (!confidenceUsable) {
                    1f
                } else if (index < depth.depthCount) {
                    depth.confidenceAt(index)?.div(255f) ?: 1f
                } else {
                    0f
                }
                if (millimeters !in MIN_DEPTH_MM..MAX_DEPTH_MM ||
                    (confidenceUsable && confidence < MIN_DEPTH_CONFIDENCE)
                ) {
                    unknown++
                } else {
                    val meters = millimeters / 1000f
                    when {
                        abs(meters - centerDepth) <= depthTolerance -> visible++
                        meters < centerDepth - depthTolerance -> occluded++
                        else -> unknown++
                    }
                }
                x += regionStep
            }
            y += regionStep
        }
        if (targetSamples == 0) return null

        val fullFrameStep = max(depth.width, depth.height) / REAL_VIEW_FRAME_SAMPLE_BUDGET
        val sampleStep = fullFrameStep.coerceAtLeast(1)
        var totalValid = 0
        var nearOutsideTarget = 0
        var py = 0
        while (py < depth.height) {
            var px = 0
            while (px < depth.width) {
                val index = py * depth.width + px
                val millimeters = if (index < depth.depthCount) depth.depthAt(index).toInt() and 0xFFFF else 0
                if (millimeters in MIN_DEPTH_MM..MAX_DEPTH_MM) {
                    totalValid++
                    val u = (px + 0.5f) / depth.width
                    val v = (py + 0.5f) / depth.height
                    val outsideTarget = u !in box.left..box.right || v !in box.top..box.bottom
                    if (outsideTarget && millimeters / 1000f < centerDepth * FOREGROUND_RELATIVE_DEPTH) {
                        nearOutsideTarget++
                    }
                }
                px += sampleStep
            }
            py += sampleStep
        }
        val totalTarget = (visible + occluded + unknown).coerceAtLeast(1)
        val heightRatio = (box.bottom - box.top).coerceIn(0f, 1f)
        val headroom = box.top.coerceIn(0f, 1f)
        val centerX = ((box.left + box.right) * 0.5f).coerceIn(0f, 1f)
        val centerOffset = abs(centerX - 0.5f)
        val clipped = box.left <= 0.01f || box.top <= 0.01f ||
            box.right >= 0.99f || box.bottom >= 0.99f
        val framingScore = (
            0.6f * heightRatio.coerceIn(0f, 1f) +
                0.25f * (1f - centerOffset.coerceIn(0f, 0.5f) * 2f) +
                0.15f * headroom.coerceIn(0f, 1f)
            ).coerceIn(0f, 1f)
        return RealViewCheck(
            visibility = TargetVisibility(
                targetObjectIds = setOf(SPATIAL_TARGET_OBJECT_ID),
                targetPixels = totalTarget,
                visiblePixels = visible,
                occludedPixels = occluded,
                unknownPixels = unknown,
                conservativeVisibility = visible.toFloat() / totalTarget,
                possibleVisibility = (visible + unknown).toFloat() / totalTarget,
                unknownRatio = unknown.toFloat() / totalTarget,
                reliable = totalTarget >= framing.minTargetPixels && subject.confidence >= MIN_REAL_VIEW_CONFIDENCE
            ),
            framing = CoreCandidateFraming(
                minX = (box.left * depth.width).toInt(),
                minY = (box.top * depth.height).toInt(),
                maxX = (box.right * depth.width).toInt(),
                maxY = (box.bottom * depth.height).toInt(),
                heightRatio = heightRatio,
                headroomRatio = headroom,
                centerOffset = centerOffset,
                clipped = clipped,
                framingScore = framingScore
            ),
            foregroundObstructionRatio = if (totalValid > 0) {
                nearOutsideTarget.toFloat() / totalValid
            } else {
                0f
            }
        )
    }

    private fun buildGroundMap(
        sceneCloud: com.scenecue.spatial.core.ColoredPointCloud,
        camPose: Pose
    ): CoreTraversabilityMap? {
        val floor = latestPlanes
            .filter { it.orientation == PlaneOrientation.HORIZONTAL_UPWARD }
            .maxByOrNull { min(it.extentX, it.extentZ) }
        if (floor != null) {
            buildPlaneGroundMap(floor, sceneCloud)?.let { return it }
        }
        // ARCore plane finding is often slow or unavailable on low-texture / small scenes.
        // Fall back to a conservative gravity-aligned floor estimate from the fused point cloud.
        val estimate = FloorPlaneEstimator.estimate(
            points = sceneCloud.points,
            cameraPose = camPose.toCorePose()
        ) ?: return null
        return buildEstimatedGroundMap(estimate, sceneCloud, camPose)
    }

    private fun buildPlaneGroundMap(
        floor: DetectedPlane,
        sceneCloud: com.scenecue.spatial.core.ColoredPointCloud
    ): CoreTraversabilityMap? {
        val safeRadius = min(floor.extentX, floor.extentZ) * 0.45f - STANDING_CLEARANCE_METERS
        if (safeRadius < MIN_KNOWN_FLOOR_RADIUS_M) return null
        val cellSize = GROUND_CELL_SIZE_M
        val cells = (safeRadius * 2f / cellSize).toInt().coerceIn(4, MAX_GROUND_MAP_CELLS)
        val span = cells * cellSize
        val originX = floor.centerPose.tx - span * 0.5f
        val originZ = floor.centerPose.tz - span * 0.5f
        val states = ByteArray(cells * cells) { GroundCell.UNKNOWN.code }
        for (iy in 0 until cells) {
            for (ix in 0 until cells) {
                val x = originX + (ix + 0.5f) * cellSize
                val z = originZ + (iy + 0.5f) * cellSize
                if (hypot(x - floor.centerPose.tx, z - floor.centerPose.tz) <= safeRadius) {
                    states[iy * cells + ix] = GroundCell.FREE.code
                }
            }
        }
        markObstacles(
            sceneCloud = sceneCloud,
            floorY = floor.centerPose.ty,
            originX = originX,
            originZ = originZ,
            cellSize = cellSize,
            cells = cells,
            states = states
        )
        return CoreTraversabilityMap(
            originX = originX,
            originZ = originZ,
            floorY = floor.centerPose.ty,
            cellSize = cellSize,
            width = cells,
            height = cells,
            states = states
        )
    }

    private fun buildEstimatedGroundMap(
        estimate: FloorPlaneEstimate,
        sceneCloud: com.scenecue.spatial.core.ColoredPointCloud,
        camPose: Pose
    ): CoreTraversabilityMap? {
        val cellSize = GROUND_CELL_SIZE_M
        val extent = max(estimate.extentX, estimate.extentZ)
        val radius = max(ESTIMATED_MIN_GROUND_RADIUS_M, extent * 0.5f + cellSize)
            .coerceAtMost(ESTIMATED_MAX_GROUND_RADIUS_M)
        val cells = (radius * 2f / cellSize).toInt().coerceIn(6, MAX_GROUND_MAP_CELLS)
        val span = cells * cellSize
        val originX = camPose.tx - span * 0.5f
        val originZ = camPose.tz - span * 0.5f
        val states = ByteArray(cells * cells) { GroundCell.UNKNOWN.code }
        val freeRadius = STANDING_CLEARANCE_METERS + cellSize * 1.4f
        for (point in sceneCloud.points) {
            if (abs(point.position.y - estimate.floorY) > ESTIMATED_FLOOR_TOLERANCE_M) continue
            stampFree(
                centerX = point.position.x,
                centerZ = point.position.z,
                radius = freeRadius,
                originX = originX,
                originZ = originZ,
                cellSize = cellSize,
                cells = cells,
                states = states
            )
        }
        markObstacles(
            sceneCloud = sceneCloud,
            floorY = estimate.floorY,
            originX = originX,
            originZ = originZ,
            cellSize = cellSize,
            cells = cells,
            states = states
        )
        // The user is standing at the camera position; keep a small safe disc around it after
        // obstacle marking so a path can start there even when the floor below is not visible.
        stampFree(
            centerX = camPose.tx,
            centerZ = camPose.tz,
            radius = ESTIMATED_CAMERA_SAFE_RADIUS_M,
            originX = originX,
            originZ = originZ,
            cellSize = cellSize,
            cells = cells,
            states = states
        )
        return CoreTraversabilityMap(
            originX = originX,
            originZ = originZ,
            floorY = estimate.floorY,
            cellSize = cellSize,
            width = cells,
            height = cells,
            states = states
        )
    }

    private fun markObstacles(
        sceneCloud: com.scenecue.spatial.core.ColoredPointCloud,
        floorY: Float,
        originX: Float,
        originZ: Float,
        cellSize: Float,
        cells: Int,
        states: ByteArray
    ) {
        for (point in sceneCloud.points) {
            val heightAboveFloor = point.position.y - floorY
            if (heightAboveFloor !in MIN_WALK_OBSTACLE_HEIGHT_M..MAX_WALK_OBSTACLE_HEIGHT_M) continue
            val ix = floor((point.position.x - originX) / cellSize).toInt()
            val iy = floor((point.position.z - originZ) / cellSize).toInt()
            if (ix in 0 until cells && iy in 0 until cells) {
                states[iy * cells + ix] = GroundCell.OCCUPIED.code
            }
        }
    }

    private fun stampFree(
        centerX: Float,
        centerZ: Float,
        radius: Float,
        originX: Float,
        originZ: Float,
        cellSize: Float,
        cells: Int,
        states: ByteArray
    ) {
        val radiusCells = ceil(radius / cellSize).toInt()
        val centerIx = floor((centerX - originX) / cellSize).toInt()
        val centerIz = floor((centerZ - originZ) / cellSize).toInt()
        for (iz in (centerIz - radiusCells)..(centerIz + radiusCells)) {
            if (iz !in 0 until cells) continue
            for (ix in (centerIx - radiusCells)..(centerIx + radiusCells)) {
                if (ix !in 0 until cells) continue
                val dx = originX + (ix + 0.5f) * cellSize - centerX
                val dz = originZ + (iz + 0.5f) * cellSize - centerZ
                if (dx * dx + dz * dz <= radius * radius) {
                    states[iz * cells + ix] = GroundCell.FREE.code
                }
            }
        }
    }

    private fun framingTarget(goal: ShotSpatialGoal?): FramingTarget = when (goal?.shotType) {
        ShotType.WIDE -> FramingTarget(
            minHeightRatio = 0.08f,
            maxHeightRatio = 0.68f,
            minHeadroomRatio = 0.01f,
            maxCenterOffset = 0.45f,
            minConservativeVisibility = 0.50f,
            maxTargetUnknownRatio = 0.45f,
            minTargetPixels = 12
        )
        ShotType.CLOSE_UP, ShotType.EXTREME_CLOSE_UP -> FramingTarget(
            minHeightRatio = 0.30f,
            maxHeightRatio = 0.92f,
            minHeadroomRatio = 0.01f,
            maxCenterOffset = 0.30f,
            minConservativeVisibility = 0.58f,
            maxTargetUnknownRatio = 0.38f,
            minTargetPixels = 16
        )
        ShotType.DETAIL -> FramingTarget(
            minHeightRatio = 0.35f,
            maxHeightRatio = 0.98f,
            minHeadroomRatio = 0.005f,
            maxCenterOffset = 0.35f,
            minConservativeVisibility = 0.55f,
            maxTargetUnknownRatio = 0.42f,
            minTargetPixels = 12,
            allowClipping = true
        )
        else -> FramingTarget(
            minHeightRatio = 0.18f,
            maxHeightRatio = 0.78f,
            minHeadroomRatio = 0.02f,
            maxCenterOffset = 0.35f,
            minConservativeVisibility = 0.55f,
            maxTargetUnknownRatio = 0.40f,
            minTargetPixels = 12
        )
    }.let { defaults ->
        val framing = goal?.framing ?: return@let defaults
        defaults.copy(
            minHeightRatio = framing.subjectFrameRatioMin ?: defaults.minHeightRatio,
            maxHeightRatio = framing.subjectFrameRatioMax ?: defaults.maxHeightRatio,
            minHeadroomRatio = framing.headroomRatioMin ?: defaults.minHeadroomRatio,
            maxCenterOffset = if (framing.ruleOfThirds == true) {
                min(defaults.maxCenterOffset, RULE_OF_THIRDS_CENTER_LIMIT)
            } else {
                defaults.maxCenterOffset
            }
        )
    }

    private fun maximumWalkPathMeters(goal: ShotSpatialGoal?): Float = when (goal?.shotType) {
        ShotType.WIDE -> WIDE_SHOT_MAX_WALK_METERS
        ShotType.CLOSE_UP, ShotType.EXTREME_CLOSE_UP, ShotType.DETAIL -> CLOSE_SHOT_MAX_WALK_METERS
        ShotType.TWO_SHOT, ShotType.OVER_THE_SHOULDER -> TWO_SHOT_MAX_WALK_METERS
        else -> MAX_WALK_PATH_METERS
    }

    private fun publishNeedMoreObservation(frameConfidence: Float, reason: String) {
        candidates = emptyList()
        activeCandidateId = null
        _guidanceState.value = SpatialGuidanceState(
            mapVersion = mapVersion,
            tracking = TrackingStatus.TRACKING,
            phase = GuidancePhase.NEEDS_MORE_OBSERVATION,
            mapCoverageConfidence = frameConfidence,
            degradeReason = reason
        )
    }

    private fun Pose.toCorePose(): CorePoseWC = CorePoseWC.fromQuaternion(
        tx = tx,
        ty = ty,
        tz = tz,
        qx = qx,
        qy = qy,
        qz = qz,
        qw = qw
    )

    private fun CorePoseWC.toDomainPose(): Pose {
        val r = rotation
        val q = rotationMatrixToQuaternion(
            r.m00, r.m01, r.m02,
            r.m10, r.m11, r.m12,
            r.m20, r.m21, r.m22
        )
        return Pose(translation.x, translation.y, translation.z, q[0], q[1], q[2], q[3])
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

        private fun poseWcToContractPose(pose: CorePoseWC): Pose {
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
        private const val SPATIAL_TARGET_OBJECT_ID = 1
        private const val MAX_SCENE_FRAMES = 8
        private const val REPLAN_KEYFRAME_INTERVAL = 4
        private const val MAX_SUBJECT_MISS_FRAMES = 3
        private const val KEYFRAME_TRANSLATION_METERS = 0.06f
        private const val KEYFRAME_ROTATION_DEG = 4f
        private const val MAX_SCENE_POINTS = 24_000
        private const val MAX_GUIDANCE_CANDIDATES = 5
        private const val MIN_TARGET_POINTS = 12
        private const val MIN_TARGET_POINTS_PER_SUBJECT = 8
        private const val SUBJECT_DEPTH_SAMPLE_BUDGET = 32
        private const val MIN_SUBJECT_DEPTH_SAMPLES = 5
        private const val MIN_DEPTH_CONFIDENCE = 0.05f
        private const val MIN_TARGET_DEPTH_BAND_M = 0.25f
        private const val MIN_REAL_VIEW_CONFIDENCE = 0.40f
        private const val REAL_VIEW_REGION_SAMPLE_BUDGET = 32
        private const val REAL_VIEW_FRAME_SAMPLE_BUDGET = 64
        private const val FOREGROUND_RELATIVE_DEPTH = 0.75f
        private const val PLAN_RENDER_WIDTH = 96
        private const val PLAN_RENDER_HEIGHT = 72
        private const val STANDING_CLEARANCE_METERS = 0.30f
        private const val MAX_WALK_PATH_METERS = 3.0f
        private const val WIDE_SHOT_MAX_WALK_METERS = 0.60f
        private const val CLOSE_SHOT_MAX_WALK_METERS = 2.0f
        private const val TWO_SHOT_MAX_WALK_METERS = 1.5f
        private const val PATH_WAYPOINT_ARRIVAL_METERS = 0.22f
        private const val MAX_UNMAPPED_MOVE_METERS = 0.25f
        private const val MIN_KNOWN_FLOOR_RADIUS_M = 0.60f
        private const val GROUND_CELL_SIZE_M = 0.25f
        private const val MAX_GROUND_MAP_CELLS = 64
        private const val ESTIMATED_FLOOR_TOLERANCE_M = 0.10f
        private const val ESTIMATED_MIN_GROUND_RADIUS_M = 1.20f
        private const val ESTIMATED_MAX_GROUND_RADIUS_M = 2.50f
        private const val ESTIMATED_CAMERA_SAFE_RADIUS_M = 0.65f
        private const val MIN_WALK_OBSTACLE_HEIGHT_M = 0.20f
        private const val MAX_WALK_OBSTACLE_HEIGHT_M = 1.90f
        private const val REDUNDANCY_SCORE_WEIGHT = 0.08f
        private const val PREFERRED_HEIGHT_SCORE_WEIGHT = 0.08f
        private const val HEIGHT_PENALTY_RANGE_M = 1.5f
        private const val LOW_ANGLE_CAMERA_HEIGHT_M = 0.95f
        private const val HIGH_ANGLE_CAMERA_HEIGHT_M = 1.85f
        private const val OVERHEAD_CAMERA_HEIGHT_M = 2.10f
        private const val MIN_MOVE_SCORE_GAIN = 0.04f
        private const val MIN_REFINEMENT_SCORE_GAIN = 0.025f
        private const val RULE_OF_THIRDS_CENTER_LIMIT = 0.28f

        internal fun desiredCameraHeightFor(
            goal: ShotSpatialGoal?,
            floorY: Float,
            currentCameraY: Float
        ): Float? {
            goal?.camera?.preferredCameraHeightM?.let { return floorY + it }
            return when (goal?.angle) {
                ShotAngle.LOW_ANGLE -> floorY + LOW_ANGLE_CAMERA_HEIGHT_M
                ShotAngle.HIGH_ANGLE -> floorY + HIGH_ANGLE_CAMERA_HEIGHT_M
                ShotAngle.OVERHEAD -> floorY + OVERHEAD_CAMERA_HEIGHT_M
                ShotAngle.EYE_LEVEL -> currentCameraY
                else -> null
            }
        }

        /**
         * Gravity-aligned SE(3) relative navigation command from current camera pose [cam]
         * to target pose [target] (both in CV camera axes: +X right, +Y down, +Z forward).
         */
        fun computeNavigationCommand(cam: Pose, target: Pose): NavigationCommand {
            val guidance = PoseGuidancePlanner.plan(
                currentPose = CorePoseWC.fromQuaternion(
                    cam.tx, cam.ty, cam.tz, cam.qx, cam.qy, cam.qz, cam.qw
                ),
                targetPose = CorePoseWC.fromQuaternion(
                    target.tx, target.ty, target.tz, target.qx, target.qy, target.qz, target.qw
                )
            )
            return NavigationCommand(
                forwardMeters = guidance.forwardMeters,
                rightMeters = guidance.rightMeters,
                upMeters = guidance.upMeters,
                yawDeltaDeg = guidance.yawDeltaDeg,
                pitchDeltaDeg = guidance.pitchDeltaDeg,
                distanceMeters = guidance.horizontalDistanceMeters,
                primaryActionText = guidance.primaryActionText
            )
        }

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
