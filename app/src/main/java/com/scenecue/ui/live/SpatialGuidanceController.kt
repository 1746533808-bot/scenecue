package com.scenecue.ui.live

import android.content.Context
import com.scenecue.AppContainer
import com.scenecue.domain.engine.DirectorEngine
import com.scenecue.domain.engine.DirectorEvent
import com.scenecue.domain.model.DirectorPhase
import com.scenecue.domain.model.RuntimeMode
import com.scenecue.domain.model.TrackingStatus
import com.scenecue.platform.ar.ArCoreCapabilityProbe
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.SpatialGuidanceState
import com.scenecue.spatial.contract.SpatialTier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates spatial session lifecycle, AR_3D <-> CAMERA_2D director transitions,
 * candidate selection/rejection, and pairwise VLM virtual-preview reranking.
 */
internal class SpatialGuidanceController(
    private val context: Context,
    private val container: AppContainer,
    private val engine: DirectorEngine,
    private val ui: MutableStateFlow<LiveUiState>,
    private val scope: CoroutineScope
) {

    fun resetSpatialSession() {
        runCatching {
            val availability = ArCoreCapabilityProbe(context).probeAvailability()
            val capabilities = availability.copy(
                tier = SpatialTier.UNSUPPORTED,
                depthSupported = false,
                concurrentVideoSupported = false,
                reason = if (availability.tier == SpatialTier.UNSUPPORTED) {
                    "设备不支持或未安装 ARCore；保持 2D 导演闭环"
                } else {
                    "2D 预览由 CameraX 负责；AR 三维走位在独立 AR 页完成"
                }
            )
            container.spatialEngine.resetSession(capabilities)
        }.onFailure { error ->
            ui.update {
                it.copy(
                    spatialGuidance = it.spatialGuidance.copy(
                        degradeReason = "spatial reset failed: ${error.message ?: error::class.java.simpleName}"
                    )
                )
            }
        }
    }

    fun applyGuidanceToDirector(guidance: SpatialGuidanceState) {
        val director = engine.state.value
        if (director.phase != DirectorPhase.POSITIONING &&
            director.phase != DirectorPhase.READY_TO_CAPTURE
        ) {
            return
        }
        when (guidance.phase) {
            GuidancePhase.NAVIGATING, GuidancePhase.SEARCHING_CANDIDATE -> {
                if (guidance.tracking == TrackingStatus.TRACKING &&
                    director.runtimeMode != RuntimeMode.AR_3D
                ) {
                    engine.enterAr3D()
                }
            }
            GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE -> {
                if (director.runtimeMode == RuntimeMode.AR_3D) {
                    if (director.phase == DirectorPhase.POSITIONING) {
                        engine.onEvent(
                            DirectorEvent.TargetReached(
                                guidance.activeCandidate?.candidateId ?: "spatial-candidate"
                            )
                        )
                    }
                    if (engine.state.value.phase == DirectorPhase.READY_TO_CAPTURE) {
                        engine.enter2DFineTune("arrived_for_2d_fine_tune")
                    }
                }
            }
            GuidancePhase.DEGRADED_TRACKING_LOST -> {
                if (director.runtimeMode == RuntimeMode.AR_3D) {
                    engine.onEvent(DirectorEvent.TrackingLost)
                }
            }
            GuidancePhase.NO_VALID_CANDIDATE -> {
                if (director.runtimeMode == RuntimeMode.AR_3D) {
                    engine.enter2DFineTune("no_valid_candidate")
                }
            }
            else -> Unit
        }
    }

    fun rerankVirtualPreviews() {
        val current = ui.value
        val packet = current.virtualPreviewPacket ?: return
        if (current.rerankingPreviews) return
        val shot = current.currentShot?.shot
        val shotGoal = shot?.purpose?.takeIf { it.isNotBlank() }
            ?: shot?.title
            ?: current.project?.goal
            ?: "优化当前镜头主体构图与可见性"
        val requirements = shot?.requirements ?: emptyList()
        val refJpeg = current.previewFrame?.jpeg
        scope.launch {
            ui.update { it.copy(rerankingPreviews = true, virtualPreviewRerankReason = "正在进行成对机位评审…") }
            try {
                val outcome = withContext(Dispatchers.IO) {
                    container.previewReranker.rerank(
                        packet = packet,
                        shotGoal = shotGoal,
                        requirements = requirements,
                        referenceFrameJpeg = refJpeg
                    )
                }
                if (outcome.orderedCandidateIds.isNotEmpty()) {
                    container.spatialEngine.applySemanticRanking(
                        mapVersion = packet.mapVersion,
                        shotId = packet.shotId,
                        orderedCandidateIds = outcome.orderedCandidateIds
                    )
                }
                ui.update {
                    it.copy(
                        rerankingPreviews = false,
                        virtualPreviewRerankReason = outcome.reason
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ui.update {
                    it.copy(
                        rerankingPreviews = false,
                        virtualPreviewRerankReason = "成对评审失败，沿用几何最优：${e.message ?: e::class.java.simpleName}"
                    )
                }
            }
        }
    }

    fun selectCandidate(candidateId: String) {
        container.spatialEngine.selectCandidate(candidateId)
        ui.update { it.copy(statusMessage = "已切换推荐机位：$candidateId") }
    }

    fun rejectActiveCandidate() {
        container.spatialEngine.rejectActiveCandidate()
        ui.update { it.copy(statusMessage = "已跳过当前推荐机位") }
    }
}
