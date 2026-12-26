package com.scenecue.ui.live

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import android.view.Surface
import android.view.ViewGroup
import android.widget.VideoView
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.scenecue.BuildConfig
import com.scenecue.ar.ArProbeActivity
import com.scenecue.domain.composition.CompositionResult
import com.scenecue.domain.dialogue.DialogueRole
import com.scenecue.domain.engine.DirectingMode
import com.scenecue.domain.engine.DirectorState
import com.scenecue.domain.edit.StoryGapSuggestion
import com.scenecue.domain.interaction.InputChannel
import com.scenecue.domain.interaction.InputInteractionState
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.live.LiveStatus
import com.scenecue.domain.live.isMockProviderId
import com.scenecue.domain.live.providerResultSourceLabel
import com.scenecue.domain.model.CoverageReport
import com.scenecue.domain.model.CoverageStatus
import com.scenecue.domain.model.DirectorPhase
import com.scenecue.domain.model.Project
import com.scenecue.domain.model.ProjectSummary
import com.scenecue.domain.model.Shot
import com.scenecue.domain.model.ShotMediaType
import com.scenecue.domain.model.Take
import com.scenecue.platform.camera.CameraCaptureMode
import com.scenecue.platform.camera.CameraControlState
import com.scenecue.spatial.contract.GuidancePhase
import com.scenecue.spatial.contract.SpatialGuidanceState
import com.scenecue.spatial.contract.VirtualPreviewPacket
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.delay


@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DetailsSheet(
    uiState: LiveUiState,
    analysis: LiveAnalysis?,
    canSwitchShot: Boolean,
    onClose: () -> Unit,
    onTaskChange: (String) -> Unit,
    onGenerate: () -> Unit,
    onSwitchShot: (String) -> Unit,
    onToggleSimulation: () -> Unit,
    onClearProject: () -> Unit,
    onExport: () -> Unit,
    onAddReference: (String) -> Unit,
    onRemoveReference: (String) -> Unit,
    onSingleShotModeChange: (Boolean) -> Unit,
    onRefreshProjects: () -> Unit,
    onOpenProject: (String) -> Unit,
    onRenameProject: (String, String) -> Unit,
    onDeleteProject: (String) -> Unit,
    onAddShot: () -> Unit,
    onUpdateShot: (String, String, String?, List<String>, Boolean) -> Unit,
    onDeleteShot: (String) -> Unit,
    onMoveShot: (String, Int) -> Unit,
    onAssembleRoughCut: () -> Unit = {},
    onMoveRoughCutClip: (String, Int) -> Unit = { _, _ -> },
    onToggleRoughCutClip: (String, Boolean) -> Unit = { _, _ -> },
    onRetakeShot: (String) -> Unit = {},
    onSelectSpatialCandidate: (String) -> Unit = {},
    onRejectSpatialCandidate: () -> Unit = {},
    onRerankVirtualPreviews: () -> Unit = {},
    onImportGalleryVideos: (List<String>) -> Unit = {},
    onSelectRoughCutBgm: (String?) -> Unit = {},
    onAddShotFromGap: (StoryGapSuggestion) -> Unit = {}
) {
    var showClearConfirm by remember { mutableStateOf(false) }
    var showProjects by remember { mutableStateOf(false) }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .clickable(onClick = onClose)
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
            color = MaterialTheme.colorScheme.background,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .pointerInput(Unit) {
                    detectTapGestures(onTap = {})
                }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "拍摄计划与观察详情",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                    TextButton(onClick = onClose) { Text("关闭") }
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    uiState.project?.let { project ->
                        PlanCard(
                            projectTitle = project.title,
                            projectBrief = project.brief,
                            planVersion = project.planVersion,
                            phase = uiState.director.phase,
                            runtimeMode = uiState.director.runtimeMode.name,
                            sourceLabel = uiState.planSourceLabel ?: "拍摄计划"
                        )
                        OutlinedButton(
                            onClick = { showProjects = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("项目列表 / 切换项目")
                        }
                        PlanEditorCard(
                            project = project,
                            onAddShot = onAddShot,
                            onUpdateShot = onUpdateShot,
                            onDeleteShot = onDeleteShot,
                            onMoveShot = onMoveShot
                        )
                        OutlinedButton(
                            onClick = onExport,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("导出已接受素材（相册 + 素材包）")
                        }
                        uiState.exportMessage?.let { message ->
                            Text(
                                text = message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        RoughCutAndGapsCard(
                            uiState = uiState,
                            onAssembleRoughCut = onAssembleRoughCut,
                            onMoveClip = onMoveRoughCutClip,
                            onToggleClip = onToggleRoughCutClip,
                            onRetakeShot = onRetakeShot,
                            onImportGalleryVideos = onImportGalleryVideos,
                            onSelectRoughCutBgm = onSelectRoughCutBgm,
                            onAddShotFromGap = onAddShotFromGap
                        )
                        OutlinedButton(
                            onClick = { showClearConfirm = true },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text("清除当前项目，开始新拍摄")
                        }
                        uiState.coverage?.let { coverage ->
                            CoverageSummaryCard(coverage = coverage, shots = uiState.shots)
                        }
                        ShotSelectorCard(
                            uiState = uiState,
                            canSwitchShot = canSwitchShot,
                            onSwitchShot = onSwitchShot
                        )
                        uiState.currentShot?.let { CurrentShotCard(it) }
                        SimulationControlCard(
                            uiState = uiState,
                            onToggle = onToggleSimulation
                        )
                    }
                    AnalysisStatusCard(
                        uiState = uiState,
                        analysis = analysis
                    )
                    SpatialGuidanceCard(guidance = uiState.spatialGuidance)
                    uiState.virtualPreviewPacket?.takeIf { it.candidates.isNotEmpty() }?.let { packet ->
                        VirtualPreviewComparisonCard(
                            packet = packet,
                            activeCandidateId = uiState.spatialGuidance.activeCandidate?.candidateId,
                            reranking = uiState.rerankingPreviews,
                            rerankReason = uiState.virtualPreviewRerankReason,
                            onSelectCandidate = onSelectSpatialCandidate,
                            onRejectActive = onRejectSpatialCandidate,
                            onRerank = onRerankVirtualPreviews
                        )
                    }
                    analysis?.let {
                        LiveAnalysisContent(
                            analysis = it,
                            uiState = uiState,
                            canSwitchShot = canSwitchShot,
                            onSwitchShot = onSwitchShot
                        )
                    }
                    TaskCard(
                        uiState = uiState,
                        onTaskChange = onTaskChange,
                        onGenerate = onGenerate,
                        onAddReference = onAddReference,
                        onRemoveReference = onRemoveReference,
                        onSingleShotModeChange = onSingleShotModeChange
                    )
                    if (uiState.project == null) {
                        RoughCutAndGapsCard(
                            uiState = uiState,
                            onAssembleRoughCut = onAssembleRoughCut,
                            onMoveClip = onMoveRoughCutClip,
                            onToggleClip = onToggleRoughCutClip,
                            onRetakeShot = onRetakeShot,
                            onImportGalleryVideos = onImportGalleryVideos,
                            onSelectRoughCutBgm = onSelectRoughCutBgm,
                            onAddShotFromGap = onAddShotFromGap
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                }
            }
        }
    }
    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            title = { Text("清除当前项目？") },
            text = { Text("将删除当前项目的计划、Take 与覆盖记录，并返回相机主界面重新输入拍摄目标。API 设置会保留。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearConfirm = false
                        onClearProject()
                    }
                ) { Text("清除并新建") }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) { Text("取消") }
            }
        )
    }
    if (showProjects) {
        ProjectListDialog(
            projects = uiState.projects,
            currentProjectId = uiState.project?.id,
            onDismiss = { showProjects = false },
            onRefresh = onRefreshProjects,
            onOpen = onOpenProject,
            onRename = onRenameProject,
            onDelete = onDeleteProject
        )
    }
}

@Composable
private fun TaskCard(
    uiState: LiveUiState,
    onTaskChange: (String) -> Unit,
    onGenerate: () -> Unit,
    onAddReference: (String) -> Unit,
    onRemoveReference: (String) -> Unit,
    onSingleShotModeChange: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val referencePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            onAddReference(uri.toString())
        }
    }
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
                text = if (uiState.project != null) "重新规划任务" else "任务输入",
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
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(onClick = { referencePicker.launch(arrayOf("image/*")) }) {
                    Text("添加参考图")
                }
                Text(
                    text = if (uiState.referenceImages.isEmpty()) {
                        "未添加参考图"
                    } else {
                        "已选 ${uiState.referenceImages.size} 张参考图"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            uiState.referenceImages.forEach { uri ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = uri.substringAfterLast('/').take(32).ifBlank { uri.take(32) },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = { onRemoveReference(uri) }) {
                        Text("移除", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Switch(
                    checked = uiState.singleShotMode,
                    onCheckedChange = onSingleShotModeChange
                )
                Text(
                    text = "单镜头直拍（只生成 1 个镜头）",
                    style = MaterialTheme.typography.bodySmall
                )
            }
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
                    text = if (uiState.settings.isMockEffective) {
                        "离线模拟：将生成模板兜底计划（非 LLM）"
                    } else {
                        "AI 将按你的需求分析并生成计划"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            uiState.errorMessage?.let { error ->
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@Composable
private fun PlanEditorCard(
    project: Project,
    onAddShot: () -> Unit,
    onUpdateShot: (String, String, String?, List<String>, Boolean) -> Unit,
    onDeleteShot: (String) -> Unit,
    onMoveShot: (String, Int) -> Unit
) {
    var editingShot by remember { mutableStateOf<Shot?>(null) }
    val totalShots = project.scenes.sumOf { it.shots.size }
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
                text = "镜头清单编辑",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = "增删改/调序会自动递增 planVersion；旧 Take 仍保留但不再自动匹配新镜头。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            project.scenes.sortedBy { it.order }.forEach { scene ->
                if (project.scenes.size > 1) {
                    Text(
                        text = "场景 ${scene.order} · ${scene.title}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val shots = scene.shots.sortedBy { it.order }
                shots.forEachIndexed { index, shot ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${shot.order}. ${shot.title}",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${shot.shotType.name} · ${shot.angle.name} · ${if (shot.required) "必需" else "可选"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        TextButton(
                            onClick = { editingShot = shot },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("改", style = MaterialTheme.typography.labelMedium) }
                        TextButton(
                            onClick = { onMoveShot(shot.id, -1) },
                            enabled = index > 0,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("↑", style = MaterialTheme.typography.labelMedium) }
                        TextButton(
                            onClick = { onMoveShot(shot.id, 1) },
                            enabled = index < shots.lastIndex,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("↓", style = MaterialTheme.typography.labelMedium) }
                        TextButton(
                            onClick = { onDeleteShot(shot.id) },
                            enabled = totalShots > 1,
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp)
                        ) { Text("删", style = MaterialTheme.typography.labelMedium) }
                    }
                }
            }
            OutlinedButton(
                onClick = onAddShot,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("＋ 添加镜头")
            }
        }
    }
    editingShot?.let { shot ->
        ShotEditorDialog(
            shot = shot,
            onDismiss = { editingShot = null },
            onSave = { title, purpose, requirements, required ->
                editingShot = null
                onUpdateShot(shot.id, title, purpose, requirements, required)
            }
        )
    }
}

@Composable
private fun ShotEditorDialog(
    shot: Shot,
    onDismiss: () -> Unit,
    onSave: (String, String?, List<String>, Boolean) -> Unit
) {
    var title by remember(shot.id) { mutableStateOf(shot.title) }
    var purpose by remember(shot.id) { mutableStateOf(shot.purpose.orEmpty()) }
    var requirementsText by remember(shot.id) { mutableStateOf(shot.requirements.joinToString("\n")) }
    var required by remember(shot.id) { mutableStateOf(shot.required) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑镜头") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("镜头标题") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = purpose,
                    onValueChange = { purpose = it },
                    label = { Text("镜头目的（可空）") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = requirementsText,
                    onValueChange = { requirementsText = it },
                    label = { Text("拍摄要求（每行一条）") },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = required, onCheckedChange = { required = it })
                    Spacer(Modifier.width(8.dp))
                    Text("必需镜头")
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onSave(
                        title,
                        purpose.trim().takeIf { it.isNotEmpty() },
                        requirementsText.lines().map { it.trim() }.filter { it.isNotEmpty() },
                        required
                    )
                }
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

@Composable
private fun ProjectListDialog(
    projects: List<ProjectSummary>,
    currentProjectId: String?,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit,
    onOpen: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit
) {
    var renameTarget by remember { mutableStateOf<ProjectSummary?>(null) }
    var renameText by remember { mutableStateOf("") }
    var deleteTarget by remember { mutableStateOf<ProjectSummary?>(null) }
    LaunchedEffect(Unit) { onRefresh() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("项目列表") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (projects.isEmpty()) {
                    Text(
                        text = "暂无已保存项目",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                projects.forEach { project ->
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = project.title,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "v${project.planVersion} · 必需 ${project.requiredShotCount}/${project.shotCount} · " +
                                    formatProjectTime(project.updatedAt) +
                                    if (project.id == currentProjectId) " · 当前" else "",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (project.id != currentProjectId) {
                                    TextButton(onClick = { onOpen(project.id) }) { Text("切换") }
                                }
                                TextButton(
                                    onClick = {
                                        renameTarget = project
                                        renameText = project.title
                                    }
                                ) { Text("重命名") }
                                TextButton(onClick = { deleteTarget = project }) { Text("删除") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名项目") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("项目名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val text = renameText.trim()
                        renameTarget = null
                        if (text.isNotEmpty()) onRename(target.id, text)
                    }
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text("取消") }
            }
        )
    }
    deleteTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除项目？") },
            text = { Text("将删除「${target.title}」的计划、Take 与素材文件，无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleteTarget = null
                        onDelete(target.id)
                    }
                ) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("取消") }
            }
        )
    }
}

private fun formatProjectTime(timestampMs: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(timestampMs))

@Composable
private fun PlanCard(
    projectTitle: String,
    projectBrief: String,
    planVersion: Int,
    phase: DirectorPhase,
    runtimeMode: String,
    sourceLabel: String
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
                    text = sourceLabel,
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
                    val status = uiState.coverage?.scenes
                        ?.firstOrNull { it.sceneId == item.sceneId }
                        ?.shots
                        ?.firstOrNull { it.shotId == item.shot.id }
                        ?.status
                    val suffix = status?.let { " · ${coverageStatusLabel(it)}" } ?: ""
                    FilterChip(
                        selected = selected,
                        enabled = canSwitchShot,
                        onClick = { onSwitchShot(item.shot.id) },
                        label = {
                            Text(
                                text = (if (item.shot.required) "必需 · " else "可选 · ") +
                                    item.shot.title + suffix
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
private fun CoverageSummaryCard(coverage: CoverageReport, shots: List<ShotItem>) {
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
                text = "覆盖状态",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = "必需 ${coverage.requiredCovered}/${coverage.requiredTotal} · " +
                    "可选 ${coverage.optionalCovered}/${coverage.optionalTotal}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            coverage.scenes.flatMap { it.shots }.forEach { progress ->
                val title = shots.firstOrNull { it.shot.id == progress.shotId }?.shot?.title
                    ?: progress.shotId
                Text(
                    text = "${if (progress.required) "必需" else "可选"} · $title：${coverageStatusLabel(progress.status)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (coverage.missingRequiredShotIds.isNotEmpty()) {
                Text(
                    text = "缺失必需镜头：${coverage.missingRequiredShotIds.size} 个",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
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
            shot.durationRange?.let { range ->
                Text(
                    text = "时长范围：${range.minMs}–${range.maxMs} ms",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            val framing = shot.framing
            val framingParts = buildList {
                framing.subjectFrameRatioMin?.let { add("主体占比≥${"%.0f".format(Locale.US, it * 100)}%") }
                framing.subjectFrameRatioMax?.let { add("主体占比≤${"%.0f".format(Locale.US, it * 100)}%") }
                framing.headroomRatioMin?.let { add("头顶留白≥${"%.0f".format(Locale.US, it * 100)}%") }
                framing.ruleOfThirds?.let { add(if (it) "三分法则" else "三分法则关闭") }
                framing.notes?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
            if (framingParts.isNotEmpty()) {
                Text(
                    text = "构图约束：${framingParts.joinToString("；")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun SimulationControlCard(
    uiState: LiveUiState,
    onToggle: () -> Unit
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
            uiState.previewFrame?.let { frame ->
                Text(
                    text = "当前预览帧 ${formatTimestamp(frame.timestampMs)} · frameId ${frame.frameId}",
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
internal fun FrameWithBoxes(
    frame: LiveFrame,
    analysis: LiveAnalysis?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    showGrid: Boolean = false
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
            contentScale = contentScale
        )
        if (showGrid) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val gridColor = Color.White.copy(alpha = 0.20f)
                val stroke = 1.dp.toPx()
                for (i in 1..2) {
                    val x = size.width * i / 3f
                    val y = size.height * i / 3f
                    drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), stroke)
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), stroke)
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

private fun coverageStatusLabel(status: CoverageStatus): String = when (status) {
    CoverageStatus.NOT_STARTED -> "未开始"
    CoverageStatus.IN_PROGRESS -> "拍摄中"
    CoverageStatus.PENDING_REVIEW -> "待审核"
    CoverageStatus.COVERED -> "已覆盖"
    CoverageStatus.NEEDS_RETAKE -> "需重拍"
    CoverageStatus.SKIPPED -> "已跳过"
    CoverageStatus.OPTIONAL_UNCOVERED -> "可选未拍"
}

private fun sceneShotLabel(uiState: LiveUiState): String {
    val current = uiState.currentShot ?: return "SCENE -- · SHOT --"
    val sceneOrder = uiState.project?.scenes?.firstOrNull { it.id == current.sceneId }?.order
    val sceneText = sceneOrder?.let { String.format(Locale.US, "%02d", it) } ?: "--"
    val shotText = String.format(Locale.US, "%02d", current.shot.order)
    return "SCENE $sceneText · SHOT $shotText"
}

internal fun formatTimestamp(ms: Long): String {
    val totalSeconds = ms / 1_000L
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

@Composable
private fun RoughCutAndGapsCard(
    uiState: LiveUiState,
    onAssembleRoughCut: () -> Unit,
    onMoveClip: (String, Int) -> Unit,
    onToggleClip: (String, Boolean) -> Unit,
    onRetakeShot: (String) -> Unit,
    onImportGalleryVideos: (List<String>) -> Unit,
    onSelectRoughCutBgm: (String?) -> Unit,
    onAddShotFromGap: (StoryGapSuggestion) -> Unit
) {
    val timeline = uiState.roughCutTimeline
    val gaps = uiState.storyGaps
    val galleryPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetMultipleContents()
    ) { uris ->
        if (uris.isNotEmpty()) {
            onImportGalleryVideos(uris.map { it.toString() })
        }
    }
    val bgmPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        uri?.let { onSelectRoughCutBgm(it.toString()) }
    }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "拍剪一体粗剪与叙事缺口",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            OutlinedButton(
                onClick = { galleryPicker.launch("video/*") },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("从相册导入已有视频（反推叙事缺口）")
            }
            if (timeline == null || timeline.clips.isEmpty()) {
                Text(
                    text = "暂无已接受素材。接受至少 1 个镜头 Take 后，可按分镜顺序一键合成粗剪成片。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    text = "已选片段：${timeline.activeClips.size}/${timeline.clips.size} · 预计成片 ${formatTimestamp(timeline.totalDurationMs)}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                timeline.clips.sortedBy { it.order }.forEachIndexed { idx, clip ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${clip.order}. ${clip.shotTitle}",
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = "${clip.shotType} · ${clip.mediaType} · ${formatTimestamp(clip.durationMs)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(
                                onClick = { onMoveClip(clip.clipId, -1) },
                                enabled = idx > 0,
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) { Text("↑") }
                            TextButton(
                                onClick = { onMoveClip(clip.clipId, 1) },
                                enabled = idx < timeline.clips.lastIndex,
                                contentPadding = PaddingValues(horizontal = 4.dp)
                            ) { Text("↓") }
                            TextButton(
                                onClick = { onToggleClip(clip.clipId, !clip.included) },
                                contentPadding = PaddingValues(horizontal = 6.dp)
                            ) { Text(if (clip.included) "保留" else "跳过") }
                            TextButton(
                                onClick = { onRetakeShot(clip.shotId) },
                                contentPadding = PaddingValues(horizontal = 6.dp)
                            ) { Text("补拍") }
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        onClick = { bgmPicker.launch("audio/*") },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = uiState.roughCutBgmLabel?.let { "配乐：$it" } ?: "选择配乐 BGM（可选）",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (uiState.roughCutBgmUri != null) {
                        TextButton(onClick = { onSelectRoughCutBgm(null) }) {
                            Text("清除")
                        }
                    }
                }
                Button(
                    onClick = onAssembleRoughCut,
                    enabled = !uiState.roughCutBusy && timeline.activeVideoClips.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (uiState.roughCutBusy) "正在合成粗剪成片…" else "一键合成粗剪成片（MP4）")
                }
                uiState.roughCutMessage?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                val roughCutPath = uiState.lastRoughCutPath
                if (!roughCutPath.isNullOrBlank() && File(roughCutPath).exists()) {
                    var showPreview by remember { mutableStateOf(false) }
                    OutlinedButton(
                        onClick = { showPreview = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("播放刚合成的粗剪成片")
                    }
                    if (showPreview) {
                        RoughCutPreviewDialog(
                            videoPath = roughCutPath,
                            onDismiss = { showPreview = false }
                        )
                    }
                }
            }
            if (gaps.isNotEmpty()) {
                Text(
                    text = "即兴叙事缺口建议：",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
                gaps.forEach { gap ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "• ${gap.title}：${gap.reason}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f)
                        )
                        if (uiState.project != null) {
                            TextButton(
                                onClick = { onAddShotFromGap(gap) },
                                contentPadding = PaddingValues(horizontal = 6.dp)
                            ) {
                                Text("+ 补拍")
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun formatScore(value: Float): String =
    String.format(Locale.US, "%.2f", value)

@Composable
private fun VirtualPreviewComparisonCard(
    packet: VirtualPreviewPacket,
    activeCandidateId: String?,
    reranking: Boolean,
    rerankReason: String?,
    onSelectCandidate: (String) -> Unit,
    onRejectActive: () -> Unit,
    onRerank: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "虚拟试拍候选对比（模拟示意）",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = onRerank,
                    enabled = !reranking && packet.candidates.size >= 2
                ) {
                    Text(if (reranking) "评审中…" else "AI 评审重排")
                }
                TextButton(onClick = onRejectActive) {
                    Text("跳过")
                }
            }
            rerankReason?.takeIf { it.isNotBlank() }?.let { reason ->
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Text(
                text = "地图版本 v${packet.mapVersion} · 深度重投影预演，未知区域以暗格标注，非实拍画面",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                packet.candidates.forEachIndexed { idx, rendered ->
                    val summary = rendered.summary
                    val isSelected = summary.candidateId == activeCandidateId
                    val bitmap = remember(rendered.previewJpeg) {
                        if (rendered.previewJpeg.isNotEmpty()) {
                            BitmapFactory.decodeByteArray(
                                rendered.previewJpeg,
                                0,
                                rendered.previewJpeg.size
                            )?.asImageBitmap()
                        } else {
                            null
                        }
                    }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        modifier = Modifier
                            .width(156.dp)
                            .clickable { onSelectCandidate(summary.candidateId) }
                    ) {
                        Column(
                            modifier = Modifier.padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(92.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Color(0xFF1A1A1F)),
                                contentAlignment = Alignment.Center
                            ) {
                                if (bitmap != null) {
                                    Image(
                                        bitmap = bitmap,
                                        contentDescription = "虚拟试拍候选 ${idx + 1}",
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Text(
                                        text = "模拟示意 #${idx + 1}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFFB0BEC5)
                                    )
                                }
                            }
                            Text(
                                text = if (isSelected) "★ 候选 #${idx + 1}（当前）" else "候选 #${idx + 1}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "评分 ${formatScore(summary.score)} · 可见 ${(summary.visibility * 100).roundToInt()}%",
                                style = MaterialTheme.typography.labelSmall
                            )
                            Text(
                                text = "未知区 ${(summary.unknownRatio * 100).roundToInt()}% · 移动 ${formatScore(summary.movementCost)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RoughCutPreviewDialog(
    videoPath: String,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("粗剪成片预览") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                560
                            )
                            setVideoPath(videoPath)
                            setOnPreparedListener { mp ->
                                mp.isLooping = true
                                start()
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(220.dp)
                        .clip(RoundedCornerShape(12.dp))
                )
                Text(
                    text = File(videoPath).name,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        }
    )
}