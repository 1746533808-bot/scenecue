package com.scenecue.spatial.contract

import com.scenecue.domain.model.CameraIntrinsics
import com.scenecue.domain.model.Pose
import com.scenecue.domain.model.ShotAngle
import com.scenecue.domain.model.ShotType
import com.scenecue.domain.model.TrackingStatus
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow

enum class SpatialTier {
    UNSUPPORTED, // 模式 A：无 ARCore
    AR_6DOF,     // 模式 B：AR 位姿 + 平面，无深度
    AR_DEPTH     // 模式 C：AR 位姿 + Depth API
}

data class SpatialCapabilities(
    val tier: SpatialTier,
    val arCoreInstalled: Boolean,
    val depthSupported: Boolean,
    val concurrentVideoSupported: Boolean,
    val reason: String? = null
)

/** 深度图缓冲（已与相机内参/旋转对齐，单位：毫米，0 表示无效） */
data class DepthBuffer(
    val width: Int,
    val height: Int,
    val depthMm: ShortArray,
    val confidence: ByteArray? = null // 0..255，可选
)

enum class PlaneOrientation { HORIZONTAL_UPWARD, HORIZONTAL_DOWNWARD, VERTICAL }

data class DetectedPlane(
    val planeId: String,
    val orientation: PlaneOrientation,
    val centerPose: Pose,       // 世界坐标系下的平面中心与法向
    val extentX: Float,         // 米
    val extentZ: Float          // 米
)

data class ImuAttitude(
    val rollDeg: Float,
    val pitchDeg: Float,
    val yawDeg: Float
)

data class NormalizedBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

/** 2D 目标检测框或用户点选目标 */
data class ObservedSubject2D(
    val subjectId: String?,
    val label: String,
    val box: NormalizedBox,
    val confidence: Float,
    val isUserSelected: Boolean = false
)

/** 第一部分采集并规范化后送入第二部分的单帧空间观测 */
data class SpatialObservationFrame(
    val frameId: Long,
    val timestampNs: Long,
    val tracking: TrackingStatus,
    val cameraPose: Pose,               // T_WC：右手系、米制、+Y 向上，CV 相机轴（+X右、+Y下、+Z前）
    val intrinsics: CameraIntrinsics,   // 与当前图像尺寸匹配的真实内参
    val depth: DepthBuffer? = null,     // 关键帧按需附带
    val planes: List<DetectedPlane> = emptyList(),
    val imu: ImuAttitude? = null,
    val subjects2D: List<ObservedSubject2D> = emptyList(),
    val keyframeRgbJpeg: ByteArray? = null // 仅少量关键帧附带，供纹理投影/调试
)

/** 当前镜头的空间规划目标 */
data class ShotSpatialGoal(
    val projectId: String,
    val planVersion: Int,
    val shotId: String,
    val shotType: ShotType,
    val angle: ShotAngle,
    val targetSubjectIds: List<String>,
    val capturedPoses: List<Pose> = emptyList()
)

enum class GuidancePhase {
    INACTIVE,
    NEEDS_MORE_OBSERVATION,
    SEARCHING_CANDIDATE,
    NAVIGATING,
    ARRIVED_FOR_2D_FINE_TUNE,
    NO_VALID_CANDIDATE,
    DEGRADED_TRACKING_LOST
}

/** 重力对齐的水平移动与朝向指令 */
data class NavigationCommand(
    val forwardMeters: Float,      // >0 前进，<0 后退
    val rightMeters: Float,        // >0 右移，<0 左移
    val upMeters: Float,           // >0 抬高，<0 降低
    val yawDeltaDeg: Float,        // >0 右转，<0 左转
    val pitchDeltaDeg: Float,      // >0 抬头，<0 低头
    val distanceMeters: Float,
    val primaryActionText: String, // 单一简短行动提示
    val waypointsWorld: List<Pose> = emptyList() // 可选 A* 简化路点
)

data class CandidateSummary(
    val candidateId: String,
    val pose: Pose,
    val score: Float,
    val visibility: Float,         // 0..1
    val framingScore: Float,       // 0..1
    val confidence: Float,         // 0..1
    val movementCost: Float,       // 0..1
    val unknownRatio: Float        // 视野中未知区域占比 0..1
)

/** 第二部分持续输出的导航与机位决策状态 */
data class SpatialGuidanceState(
    val mapVersion: Long = 0L,
    val tracking: TrackingStatus = TrackingStatus.UNKNOWN,
    val phase: GuidancePhase = GuidancePhase.INACTIVE,
    val mapCoverageConfidence: Float = 0f,
    val activeCandidate: CandidateSummary? = null,
    val alternatives: List<CandidateSummary> = emptyList(),
    val navigation: NavigationCommand? = null,
    val degradeReason: String? = null
)

/** 阶段 2B 输出的低分辨率虚拟试拍包（供 VLM 排序与可选“模拟示意”预览） */
data class VirtualPreviewPacket(
    val mapVersion: Long,
    val shotId: String,
    val isSimulatedPreview: Boolean = true,
    val candidates: List<RenderedCandidate>
)

data class RenderedCandidate(
    val summary: CandidateSummary,
    val previewJpeg: ByteArray,
    val width: Int,
    val height: Int
)

/** 第二部分算法引擎暴露给第一部分的统一调用接口 */
interface SpatialEngine {
    val guidanceState: StateFlow<SpatialGuidanceState>
    val previewPackets: Flow<VirtualPreviewPacket>

    fun resetSession(capabilities: SpatialCapabilities)
    fun onObservation(frame: SpatialObservationFrame)
    fun updateShotGoal(goal: ShotSpatialGoal)
    fun selectCandidate(candidateId: String)
    fun rejectActiveCandidate()
    fun applySemanticRanking(mapVersion: Long, shotId: String, orderedCandidateIds: List<String>)
    fun setLoadDegradeLevel(level: Int) // 0=正常，逐级降频/降分辨率/暂停三维
}

/**
 * M0/M1 的独立占位实现：第一部分在未接入第二部分算法时使用，保证 2D 拍摄闭环可独立运行。
 */
class NoOpSpatialEngine : SpatialEngine {
    private val _guidanceState = MutableStateFlow(SpatialGuidanceState())
    override val guidanceState: StateFlow<SpatialGuidanceState> = _guidanceState.asStateFlow()
    override val previewPackets: Flow<VirtualPreviewPacket> = emptyFlow()

    override fun resetSession(capabilities: SpatialCapabilities) {
        _guidanceState.value = SpatialGuidanceState(
            tracking = TrackingStatus.UNKNOWN,
            phase = GuidancePhase.INACTIVE,
            degradeReason = if (capabilities.tier == SpatialTier.UNSUPPORTED) {
                capabilities.reason?.let { "2D mode only: $it" }
                    ?: "ARCore unavailable; 2D mode only"
            } else {
                "SpatialEngine NoOp: waiting for spatial-core implementation"
            }
        )
    }

    override fun onObservation(frame: SpatialObservationFrame) {
        _guidanceState.value = _guidanceState.value.copy(tracking = frame.tracking)
    }

    override fun updateShotGoal(goal: ShotSpatialGoal) = Unit
    override fun selectCandidate(candidateId: String) = Unit
    override fun rejectActiveCandidate() = Unit
    override fun applySemanticRanking(
        mapVersion: Long,
        shotId: String,
        orderedCandidateIds: List<String>
    ) = Unit

    override fun setLoadDegradeLevel(level: Int) = Unit
}
