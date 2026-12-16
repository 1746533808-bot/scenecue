package com.scenecue.ui.live

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.scenecue.BuildConfig
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.live.LiveStatus
import com.scenecue.domain.live.isMockProviderId
import com.scenecue.domain.live.providerResultSourceLabel
import com.scenecue.domain.model.DirectorPhase
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveScreen(
    viewModel: LiveViewModel,
    onBack: () -> Unit
) {
    val uiState by viewModel.uiState.collectAsState()
    val director = uiState.director
    val analysis = director.liveAnalysis
    val canSwitchShot = director.phase == DirectorPhase.POSITIONING ||
        director.phase == DirectorPhase.READY_TO_CAPTURE
    val handleExit: () -> Unit = {
        viewModel.leaveLive()
        onBack()
    }
    BackHandler(onBack = handleExit)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = "Live AI 导演（G1）",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            text = uiState.activeProviderLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    TextButton(onClick = handleExit) { Text("返回") }
                },
                actions = {
                    if (BuildConfig.DEBUG) {
                        TextButton(onClick = viewModel::openSettings) { Text("设置") }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Spacer(Modifier.height(2.dp))

            TaskCard(
                uiState = uiState,
                onTaskChange = viewModel::onTaskTextChange,
                onGenerate = viewModel::generatePlan
            )

            uiState.errorMessage?.let { error ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }

            uiState.project?.let { project ->
                PlanCard(
                    projectTitle = project.title,
                    projectBrief = project.brief,
                    planVersion = project.planVersion,
                    phase = director.phase,
                    runtimeMode = director.runtimeMode.name
                )

                ShotSelectorCard(
                    uiState = uiState,
                    canSwitchShot = canSwitchShot,
                    onSwitchShot = viewModel::switchShot
                )

                uiState.currentShot?.let { current ->
                    CurrentShotCard(current)
                }

                VideoSimulationCard(
                    uiState = uiState,
                    analysis = analysis,
                    onToggle = {
                        if (uiState.liveRunning) viewModel.stopAnalysis() else viewModel.startAnalysis()
                    }
                )

                AnalysisStatusCard(
                    uiState = uiState,
                    analysis = analysis
                )


                if (analysis != null) {
                    LiveAnalysisContent(
                        analysis = analysis,
                        uiState = uiState,
                        canSwitchShot = canSwitchShot,
                        onSwitchShot = viewModel::switchShot
                    )
                }
            }

            if (uiState.project == null) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surface,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "输入任务后生成模板计划（1 Scene · 3 必需 + 1 可选 Shot），再开始视频模拟分析。当前 G1 只做视频模拟，不接实时相机/AR 机位。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
        }
    }

    if (uiState.showSettings && BuildConfig.DEBUG) {
        LiveSettingsDialog(
            settings = uiState.settings,
            onDismiss = viewModel::closeSettings,
            onSave = viewModel::saveSettings,
            onClearKey = viewModel::clearApiKey
        )
    }
}

@Composable
private fun TaskCard(
    uiState: LiveUiState,
    onTaskChange: (String) -> Unit,
    onGenerate: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "任务输入",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            OutlinedTextField(
                value = uiState.taskText,
                onValueChange = onTaskChange,
                label = { Text("拍摄任务") },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onGenerate,
                    enabled = !uiState.generatingPlan
                ) {
                    Text(if (uiState.generatingPlan) "生成中…" else "生成计划")
                }
                Text(
                    text = "模板计划（离线规则生成，非 LLM）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            uiState.statusMessage?.let { message ->
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun PlanCard(
    projectTitle: String,
    projectBrief: String,
    planVersion: Int,
    phase: DirectorPhase,
    runtimeMode: String
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.align(Alignment.Start)
            ) {
                Text(
                    text = "模板计划",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
            Text(
                text = projectTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = projectBrief,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "planVersion $planVersion · 阶段 $phase · 模式 $runtimeMode",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ShotSelectorCard(
    uiState: LiveUiState,
    canSwitchShot: Boolean,
    onSwitchShot: (String) -> Unit
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "镜头列表（点击切换）",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                uiState.shots.forEach { item ->
                    val selected = uiState.director.shotId == item.shot.id
                    FilterChip(
                        selected = selected,
                        enabled = canSwitchShot,
                        onClick = { onSwitchShot(item.shot.id) },
                        label = {
                            Text(
                                text = (if (item.shot.required) "必需 · " else "可选 · ") + item.shot.title
                            )
                        }
                    )
                }
            }
            if (!canSwitchShot) {
                Text(
                    text = "当前阶段不可切换镜头",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            uiState.director.lastError?.let { error ->
                Text(
                    text = "提示：$error",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun CurrentShotCard(current: ShotItem) {
    val shot = current.shot
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = "当前镜头",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = shot.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = "Scene：${current.sceneTitle} · ${if (shot.required) "必需" else "可选"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "景别：${shot.shotType.name} · 机位：${shot.angle.name}",
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                text = "目标主体：${current.subjectNames.joinToString("、").ifBlank { "未指定" }}",
                style = MaterialTheme.typography.bodyMedium
            )
            shot.purpose?.takeIf { it.isNotBlank() }?.let { purpose ->
                Text(text = "目的：$purpose", style = MaterialTheme.typography.bodyMedium)
            }
            Text(
                text = "拍摄要求：${shot.requirements.joinToString("；").ifBlank { "无额外要求" }}",
                style = MaterialTheme.typography.bodyMedium
            )
            shot.framing.notes?.takeIf { it.isNotBlank() }?.let { notes ->
                Text(
                    text = "构图提示：$notes",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun VideoSimulationCard(
    uiState: LiveUiState,
    analysis: LiveAnalysis?,
    onToggle: () -> Unit
) {
    val frame = uiState.previewFrame
    val analysisFrame = uiState.analysisFrame
    val overlayMatchesPreview = analysis != null &&
        frame != null &&
        analysisFrame != null &&
        analysisFrame.frameId == frame.frameId
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "视频模拟",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                StatusBadge(
                    text = if (uiState.liveRunning) "运行中" else "已停止",
                    containerColor = if (uiState.liveRunning) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant
                    },
                    contentColor = if (uiState.liveRunning) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            Text(
                text = "测试素材：合成视频（非真实场景拍摄） · 1 秒抽帧",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (frame != null) {
                FrameWithBoxes(
                    frame = frame,
                    analysis = if (overlayMatchesPreview) analysis else null,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(200.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        .clip(RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxSize()
                    ) {}
                    Text(
                        text = if (uiState.liveRunning) "正在抽取视频帧…" else "尚未开始：点击下方按钮开始视频模拟",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            frame?.let { f ->
                Text(
                    text = "当前预览帧 ${formatTimestamp(f.timestampMs)} · frameId ${f.frameId}" +
                        if (overlayMatchesPreview) {
                            " · 近似框来自该帧的分析结果"
                        } else {
                            " · 近似框不叠加在非分析帧上"
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (analysis != null && frame != null && analysisFrame != null &&
                analysisFrame.frameId != frame.frameId
            ) {
                Text(
                    text = "当前预览 frameId ${frame.frameId} 与最近分析对应帧 frameId ${analysisFrame.frameId} 不同；分析结果与近似框对应的是分析帧，见下方“分析状态”。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Button(
                onClick = onToggle,
                enabled = uiState.project != null
            ) {
                Text(if (uiState.liveRunning) "停止模拟" else "开始模拟分析")
            }
        }
    }
}

@Composable
private fun AnalysisStatusCard(
    uiState: LiveUiState,
    analysis: LiveAnalysis?
) {
    val director = uiState.director
    val resultProviderId = director.liveAnalysisProviderId
    val resultIsMock = isMockProviderId(resultProviderId)
    val resultSource = providerResultSourceLabel(resultProviderId)
    val resultContext = director.liveResultContext
    val analysisFrame = uiState.analysisFrame
    val previewFrame = uiState.previewFrame
    val statusTriple = when (director.liveStatus) {
        LiveStatus.IDLE -> Triple(
            "待分析",
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
        LiveStatus.ANALYZING -> Triple(
            "分析中…",
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        LiveStatus.READY -> when {
            resultProviderId == null -> Triple(
                "分析结果（来源未知）",
                MaterialTheme.colorScheme.surfaceVariant,
                MaterialTheme.colorScheme.onSurfaceVariant
            )
            resultIsMock -> Triple(
                "离线模拟结果（非真实 API）",
                Color(0xFFFFF3CD),
                Color(0xFF5C4400)
            )
            else -> Triple(
                resultSource,
                MaterialTheme.colorScheme.primaryContainer,
                MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
        LiveStatus.ERROR -> Triple(
            "分析错误${director.liveErrorCode?.let { "：$it" } ?: ""}",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer
        )
        LiveStatus.STOPPED -> Triple(
            "已停止",
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "分析状态",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                StatusBadge(
                    text = statusTriple.first,
                    containerColor = statusTriple.second,
                    contentColor = statusTriple.third
                )
            }
            if (director.liveStatus == LiveStatus.ERROR) {
                Text(
                    text = director.liveErrorMessage ?: "语义分析失败，不影响视频模拟继续运行",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
                if (analysis != null) {
                    Text(
                        text = "当前仍显示上一有效结果（来源：$resultSource）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (analysis != null) {
                Text(
                    text = "展示结果来源：$resultSource",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                val resultFrameId = resultContext?.frameId
                if (resultFrameId != null) {
                    val mismatch = previewFrame != null && previewFrame.frameId != resultFrameId
                    val frameSummary = buildString {
                        append(
                            "分析对应帧：frameId $resultFrameId · " +
                                formatTimestamp(resultContext.frameTimestampMs)
                        )
                        when {
                            previewFrame == null -> append("（当前无预览帧）")
                            mismatch -> append("（当前预览 frameId ${previewFrame.frameId}，与分析帧不同）")
                            else -> append("（与当前预览一致）")
                        }
                    }
                    Text(
                        text = frameSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (mismatch) {
                        if (analysisFrame != null && analysisFrame.frameId == resultFrameId) {
                            FrameWithBoxes(
                                frame = analysisFrame,
                                analysis = analysis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(150.dp)
                                    .clip(RoundedCornerShape(10.dp))
                            )
                            Text(
                                text = "分析对应帧预览（近似框仅基于该帧）",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Text(
                                text = "分析对应帧画面已不在缓存，仅保留分析文本。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
            val showMockBanner = (analysis != null && resultIsMock) ||
                (analysis == null && uiState.activeProviderIsMock)
            if (showMockBanner) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = Color(0xFFFFF3CD),
                    contentColor = Color(0xFF5C4400),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = if (analysis != null && resultIsMock) {
                            "当前离线模拟结果来自 MockLiveAnalysisProvider（不调用网络），不是真实模型输出。"
                        } else {
                            "当前会话使用离线模拟 Provider（Mock）；开始分析后的结果会明确标注为离线模拟。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
            if (analysis != null && (
                analysis.analysisStatus == AnalysisStatus.LOW_CONFIDENCE ||
                    analysis.analysisStatus == AnalysisStatus.UNABLE ||
                    analysis.confidence < 0.4f
                    )
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = "低置信度/分析不可用（${analysis.analysisStatus}，置信度 ${formatScore(analysis.confidence)}）：仅供参考，不会驱动切换镜头或阶段。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun FrameWithBoxes(
    frame: LiveFrame,
    analysis: LiveAnalysis?,
    modifier: Modifier = Modifier
) {
    val bitmap = remember(frame) {
        BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size)?.asImageBitmap()
    }
    if (bitmap == null) return
    Box(modifier = modifier) {
        Image(
            bitmap = bitmap,
            contentDescription = "帧预览",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop
        )
        if (analysis != null) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                analysis.subjects.forEach { subject ->
                    val box = subject.approximateBox ?: return@forEach
                    val left = box.left.coerceIn(0f, 1f) * size.width
                    val top = box.top.coerceIn(0f, 1f) * size.height
                    val right = box.right.coerceIn(0f, 1f) * size.width
                    val bottom = box.bottom.coerceIn(0f, 1f) * size.height
                    drawRect(
                        color = Color(0xFFFFD54F),
                        topLeft = Offset(left, top),
                        size = Size(
                            (right - left).coerceAtLeast(1f),
                            (bottom - top).coerceAtLeast(1f)
                        ),
                        style = Stroke(width = 2.dp.toPx())
                    )
                }
            }
        }
    }
}

@Composable
private fun LiveAnalysisContent(
    analysis: LiveAnalysis,
    uiState: LiveUiState,
    canSwitchShot: Boolean,
    onSwitchShot: (String) -> Unit
) {
    val suggested = analysis.nextShotSuggestion
    val suggestedShot = suggested?.suggestedShotId?.let { id ->
        uiState.shots.firstOrNull { it.shot.id == id }
    }

    AnalysisSection(title = "场景描述") {
        Text(analysis.sceneDescription, style = MaterialTheme.typography.bodyMedium)
    }

    if (analysis.subjects.isNotEmpty()) {
        AnalysisSection(title = "主体识别") {
            analysis.subjects.forEach { subject ->
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = buildString {
                            append(subject.label)
                            subject.planSubjectId?.let { append(" · 关联主体 $it") }
                            subject.confidence?.let { append(" · 置信度 ${formatScore(it)}") }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium
                    )
                    subject.description?.takeIf { it.isNotBlank() }?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }

    if (analysis.spatialRelations.isNotEmpty()) {
        AnalysisSection(title = "空间关系（定性描述）") {
            analysis.spatialRelations.forEach { relation ->
                Text(
                    text = buildString {
                        append("${relation.relation}：${relation.description}")
                        relation.confidence?.let { append("（置信度 ${formatScore(it)}）") }
                    },
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }

    AnalysisSection(title = "当前画面分析") {
        Text(analysis.currentFrameAnalysis.summary, style = MaterialTheme.typography.bodyMedium)
        IssueList("构图问题", analysis.currentFrameAnalysis.compositionIssues)
        IssueList("曝光/光线问题", analysis.currentFrameAnalysis.lightingIssues)
        IssueList("清晰度问题", analysis.currentFrameAnalysis.clarityIssues)
        analysis.currentFrameAnalysis.notes?.takeIf { it.isNotBlank() }?.let {
            Text(
                text = "备注：$it",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    AnalysisSection(title = "镜头目标匹配") {
        Text(
            text = "状态：${analysis.shotGoalMatch.status}" +
                (analysis.shotGoalMatch.score?.let { " · 启发式评分 ${formatScore(it)}（不是几何测量）" } ?: ""),
            style = MaterialTheme.typography.bodyMedium
        )
        if (analysis.shotGoalMatch.matched.isNotEmpty()) {
            Text(
                text = "已匹配：${analysis.shotGoalMatch.matched.joinToString("；")}",
                style = MaterialTheme.typography.bodySmall
            )
        }
        if (analysis.shotGoalMatch.missing.isNotEmpty()) {
            Text(
                text = "缺失：${analysis.shotGoalMatch.missing.joinToString("；")}",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }

    AnalysisSection(title = "导演决策（建议）") {
        Text(
            text = "${analysis.directorDecision.action}：${analysis.directorDecision.instruction}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        Text(
            text = "理由：${analysis.directorDecision.reason}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = "优先级 ${formatScore(analysis.directorDecision.priority)} · 仅为建议，G1 不自动执行动作或改变阶段",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (suggested != null) {
        AnalysisSection(title = "下一步建议") {
            Text(
                text = suggested.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            suggested.reason?.takeIf { it.isNotBlank() }?.let {
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (suggestedShot != null) {
                TextButton(
                    onClick = { onSwitchShot(suggestedShot.shot.id) },
                    enabled = canSwitchShot
                ) {
                    Text("切换到「${suggestedShot.shot.title}」（由用户点击）")
                }
            } else {
                Text(
                    text = "建议镜头未匹配当前计划，仅展示不提供切换。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }

    AnalysisSection(title = "置信度与异常") {
        Text(
            text = "analysisStatus ${analysis.analysisStatus} · 置信度 ${formatScore(analysis.confidence)}",
            style = MaterialTheme.typography.bodyMedium
        )
        if (analysis.anomalies.isEmpty()) {
            Text(
                text = "无异常上报",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            analysis.anomalies.forEach { anomaly ->
                Text(
                    text = "[${anomaly.severity}] ${anomaly.code}：${anomaly.message}",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

@Composable
private fun AnalysisSection(
    title: String,
    content: @Composable () -> Unit
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}

@Composable
private fun IssueList(title: String, items: List<String>) {
    if (items.isEmpty()) return
    Text(
        text = "$title：${items.joinToString("；")}",
        style = MaterialTheme.typography.bodySmall
    )
}

@Composable
private fun StatusBadge(
    text: String,
    containerColor: Color,
    contentColor: Color
) {
    Surface(
        shape = RoundedCornerShape(50),
        color = containerColor,
        contentColor = contentColor
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

private fun formatTimestamp(ms: Long): String {
    val totalSeconds = ms / 1_000L
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

private fun formatScore(value: Float): String =
    String.format(Locale.US, "%.2f", value)
