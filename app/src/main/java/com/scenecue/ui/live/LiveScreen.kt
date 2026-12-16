package com.scenecue.ui.live

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.BitmapFactory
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
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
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
import com.scenecue.domain.dialogue.DialogueRole
import com.scenecue.domain.engine.DirectingMode
import com.scenecue.domain.engine.DirectorState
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
import com.scenecue.domain.model.Take
import java.util.Locale
import kotlinx.coroutines.delay

@Composable
fun LiveScreen(viewModel: LiveViewModel) {
    val uiState by viewModel.uiState.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val configuration = LocalConfiguration.current
    val view = LocalView.current
    val density = LocalDensity.current
    val displayRotation = view.display?.rotation ?: when (configuration.orientation) {
        Configuration.ORIENTATION_LANDSCAPE -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
    }
    val isLandscape = configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    val keyboardVisible = WindowInsets.ime.getBottom(density) > 0
    val director = uiState.director
    val analysis = director.liveAnalysis
    val canSwitchShot = director.phase == DirectorPhase.POSITIONING ||
        director.phase == DirectorPhase.READY_TO_CAPTURE
    var showDetails by remember { mutableStateOf(false) }
    var hudNotice by remember { mutableStateOf<String?>(null) }
    var cameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var audioPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionRequested by remember { mutableStateOf(false) }
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        cameraPermission = result[Manifest.permission.CAMERA] ?: cameraPermission
        audioPermission = result[Manifest.permission.RECORD_AUDIO] ?: audioPermission
        viewModel.setAudioPermission(audioPermission)
    }
    LaunchedEffect(Unit) {
        if (!permissionRequested && (!cameraPermission || !audioPermission)) {
            permissionRequested = true
            permissionLauncher.launch(
                arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
            )
        }
    }
    LaunchedEffect(audioPermission) {
        viewModel.setAudioPermission(audioPermission)
    }
    LaunchedEffect(displayRotation) {
        viewModel.updateCameraRotation(displayRotation)
    }
    DisposableEffect(cameraPermission) {
        onDispose {
            if (cameraPermission) {
                viewModel.detachCamera()
            }
        }
    }

    LaunchedEffect(hudNotice) {
        if (hudNotice != null) {
            delay(3_000L)
            hudNotice = null
        }
    }

    val previewFrame = uiState.previewFrame
    val analysisFrame = uiState.analysisFrame
    val overlayMatchesPreview = analysis != null &&
        previewFrame != null &&
        analysisFrame != null &&
        analysisFrame.frameId == previewFrame.frameId

    val interactionActive = uiState.interaction.state != InputInteractionState.COLLAPSED
    BackHandler(enabled = interactionActive) {
        viewModel.collapseInput()
    }
    BackHandler(enabled = showDetails && !interactionActive) {
        showDetails = false
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (cameraPermission) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                        implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                        viewModel.attachCamera(lifecycleOwner, this, displayRotation)
                    }
                },
                update = { viewModel.setAudioPermission(audioPermission) },
                modifier = Modifier.fillMaxSize()
            )
            if (uiState.cameraReady) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val gridColor = Color.White.copy(alpha = 0.18f)
                    val stroke = 1.dp.toPx()
                    for (i in 1..2) {
                        val x = size.width * i / 3f
                        val y = size.height * i / 3f
                        drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), stroke)
                        drawLine(gridColor, Offset(0f, y), Offset(size.width, y), stroke)
                    }
                    analysis?.subjects?.forEach { subject ->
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
            } else if (previewFrame != null) {
                FrameWithBoxes(
                    frame = previewFrame,
                    analysis = if (overlayMatchesPreview) analysis else null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                    showGrid = true
                )
            } else {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "正在启动相机…",
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        } else if (previewFrame != null) {
            FrameWithBoxes(
                frame = previewFrame,
                analysis = if (overlayMatchesPreview) analysis else null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
                showGrid = true
            )
        } else {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val gridColor = Color.White.copy(alpha = 0.12f)
                val stroke = 1.dp.toPx()
                for (i in 1..2) {
                    val x = size.width * i / 3f
                    val y = size.height * i / 3f
                    drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), stroke)
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), stroke)
                }
            }
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "●",
                        color = Color(0xFFFF5252),
                        style = MaterialTheme.typography.displaySmall
                    )
                    Text(
                        text = if (uiState.project == null) {
                            "未授权相机：使用视频模拟，仍可文字输入生成计划"
                        } else {
                            "未授权相机：正在使用视频模拟画面…"
                        },
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Color(0xAA000000),
                        0.30f to Color.Transparent,
                        0.62f to Color.Transparent,
                        1f to Color(0xDD000000)
                    )
                )
        )

        LiveHud(
            uiState = uiState,
            analysis = analysis,
            canSwitchShot = canSwitchShot,
            hudNotice = hudNotice,
            onOpenDetails = {
                if (uiState.interaction.state != InputInteractionState.COLLAPSED) {
                    viewModel.collapseInput()
                }
                showDetails = true
            },
            onOpenSettings = viewModel::openSettings,
            onToggleDirectorMode = viewModel::setDirectorModeEnabled,
            onOpenText = viewModel::openTextInput,
            onOpenVoice = viewModel::openVoiceInput,
            onCollapseInput = viewModel::collapseInput,
            onTextInputChange = viewModel::onDialogueInputChange,
            onSubmitText = viewModel::submitDialogue,
            onSimulateVoice = viewModel::startSimulatedVoiceTurn,
            onFinishListening = viewModel::finishVoiceListening,
            onAcceptTake = viewModel::acceptTake,
            onRetakeTake = viewModel::retakeTake,
            onRejectTake = viewModel::rejectTake,
            onFinishProject = viewModel::finishProject,
            dense = isLandscape || keyboardVisible,
            hideTop = isLandscape && keyboardVisible,
            onShutter = {
                when {
                    uiState.project == null -> hudNotice = "请先与 AI 导演对话，确定拍摄目标"
                    !uiState.cameraReady -> hudNotice = "相机未授权或未就绪，无法拍摄"
                    uiState.captureRecording -> viewModel.stopCapture()
                    else -> viewModel.startCapture()
                }
            }
        )

        if (showDetails && uiState.interaction.state == InputInteractionState.COLLAPSED) {
            DetailsSheet(
                uiState = uiState,
                analysis = analysis,
                canSwitchShot = canSwitchShot,
                onClose = { showDetails = false },
                onTaskChange = viewModel::onTaskTextChange,
                onGenerate = viewModel::generatePlan,
                onSwitchShot = viewModel::switchShot,
                onToggleSimulation = {
                    if (uiState.liveRunning) viewModel.stopAnalysis() else viewModel.startAnalysis()
                },
                onClearProject = {
                    showDetails = false
                    viewModel.clearProject()
                }
            )
        }

    }

    if (uiState.showSettings && BuildConfig.DEBUG) {
        LiveSettingsDialog(
            settings = uiState.settings,
            apiTesting = uiState.apiTesting,
            apiTestMessage = uiState.apiTestMessage,
            onDismiss = viewModel::closeSettings,
            onSave = viewModel::saveSettings,
            onTest = viewModel::testApiConnection,
            onClearKey = viewModel::clearApiKey
        )
    }
}

@Composable
private fun LiveHud(
    uiState: LiveUiState,
    analysis: LiveAnalysis?,
    canSwitchShot: Boolean,
    hudNotice: String?,
    onOpenDetails: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleDirectorMode: (Boolean) -> Unit,
    onOpenText: () -> Unit,
    onOpenVoice: () -> Unit,
    onCollapseInput: () -> Unit,
    onTextInputChange: (String) -> Unit,
    onSubmitText: () -> Unit,
    onSimulateVoice: () -> Unit,
    onFinishListening: () -> Unit,
    onAcceptTake: () -> Unit,
    onRetakeTake: () -> Unit,
    onRejectTake: () -> Unit,
    onFinishProject: () -> Unit,
    dense: Boolean,
    hideTop: Boolean,
    onShutter: () -> Unit
) {
    val director = uiState.director
    val current = uiState.currentShot
    val inputEnabled = (director.phase == DirectorPhase.PLANNING || canSwitchShot) &&
        !uiState.captureRecording
    val recordingSeconds by produceState(0L, uiState.captureRecording, uiState.recordingStartedAtMs) {
        while (uiState.captureRecording && uiState.recordingStartedAtMs != null) {
            value = ((System.currentTimeMillis() - uiState.recordingStartedAtMs) / 1_000L)
                .coerceAtLeast(0L)
            delay(500L)
        }
    }
    val statusText = when {
        director.liveStatus == LiveStatus.ANALYZING -> "AI 正在分析当前画面…"
        director.liveStatus == LiveStatus.READY && analysis != null -> "场景已识别"
        director.liveStatus == LiveStatus.ERROR -> "分析异常"
        director.liveStatus == LiveStatus.STOPPED -> "已停止"
        else -> "AI 正在观察场景"
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(horizontal = 16.dp, vertical = if (dense) 6.dp else 12.dp)
    ) {
        if (!hideTop) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xB3000000),
                            contentColor = Color.White
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(
                                            if (uiState.liveRunning) Color(0xFFFF5252) else Color(0xFF9E9E9E)
                                        )
                                )
                                Text(
                                    text = "LIVE",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    Text(
                        text = sceneShotLabel(uiState),
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = current?.shot?.title ?: "准备拍摄",
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = uiState.activeProviderLabel,
                        color = if (uiState.activeProviderIsMock) {
                            Color.White.copy(alpha = 0.55f)
                        } else {
                            Color(0xFF81C784)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OverlayTextButton(
                    text = if (uiState.project != null) "计划/详情" else "计划",
                    onClick = onOpenDetails
                )
                if (BuildConfig.DEBUG) {
                    OverlayTextButton(text = "API 设置", onClick = onOpenSettings)
                }
            }
            }

            if (dense) {
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ModeChip(director.directingMode)
                    if (uiState.captureRecording) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xCCD32F2F),
                            contentColor = Color.White
                        ) {
                            Text(
                                text = "● REC ${formatTimestamp(recordingSeconds * 1000L)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Text(
                        text = statusText,
                        color = Color.White.copy(alpha = 0.82f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (uiState.project != null) {
                        OverlayTextButton(
                            text = if (director.directorModeEnabled) "关闭导演模式" else "开启导演模式",
                            onClick = { onToggleDirectorMode(!director.directorModeEnabled) }
                        )
                    }
                }
            } else {
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        ModeChip(director.directingMode)
                        if (uiState.captureRecording) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = Color(0xCCD32F2F),
                                contentColor = Color.White
                            ) {
                                Text(
                                    text = "● REC ${formatTimestamp(recordingSeconds * 1000L)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                    if (uiState.project != null) {
                        OverlayTextButton(
                            text = if (director.directorModeEnabled) "关闭导演模式" else "开启导演模式",
                            onClick = { onToggleDirectorMode(!director.directorModeEnabled) }
                        )
                    }
                }

                Text(
                    text = statusText,
                    color = Color.White.copy(alpha = 0.8f),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 6.dp)
                )

                analysis?.let { currentAnalysis ->
                    val subjects = currentAnalysis.subjects.joinToString(" / ") { it.label }.ifBlank { "未识别" }
                    Text(
                        text = "主体识别：$subjects",
                        color = Color.White.copy(alpha = 0.75f),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }

                uiState.localMetrics?.let { metrics ->
                    Text(
                        text = metrics.toDisplayLine(),
                        color = Color.White.copy(alpha = 0.72f),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
            }
        }

        Spacer(Modifier.weight(1f))

        hudNotice?.let { notice ->
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xCC1B1B1F),
                contentColor = Color.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Text(
                    text = notice,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        uiState.captureError?.let { error ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xCC7F1D1D),
                contentColor = Color.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp)
            ) {
                Text(
                    text = "拍摄：$error",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        val reviewTake = uiState.reviewTake
        when {
            reviewTake != null -> {
                TakeReviewPanel(
                    take = reviewTake,
                    videoPath = uiState.reviewVideoPath,
                    onAccept = onAcceptTake,
                    onRetake = onRetakeTake,
                    onReject = onRejectTake
                )
            }
            director.phase == DirectorPhase.PROJECT_REVIEW ||
                director.phase == DirectorPhase.COMPLETED -> {
                ProjectReviewPanel(
                    coverage = uiState.coverage,
                    completed = director.phase == DirectorPhase.COMPLETED,
                    onFinishProject = onFinishProject
                )
            }
            else -> {
                Crossfade(
                    targetState = uiState.interaction,
                    animationSpec = tween(220),
                    label = "bottom-input-bar",
                    modifier = Modifier.animateContentSize()
                ) { interaction ->
                    when (interaction.state) {
                        InputInteractionState.COLLAPSED -> {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                AdviceBubble(
                                    mode = director.directingMode,
                                    director = director,
                                    analysis = analysis
                                )
                                if (!dense) {
                                    val shortLine = when {
                                        director.directingMode == DirectingMode.DIRECTING &&
                                            analysis != null && analysis.shotGoalMatch.missing.isNotEmpty() ->
                                            "还缺：${analysis.shotGoalMatch.missing.joinToString(" / ")}"
                                        current != null && current.shot.requirements.isNotEmpty() ->
                                            "镜头要求：${current.shot.requirements.joinToString(" / ")}"
                                        current != null -> "当前镜头：${current.shot.title}"
                                        else -> ""
                                    }
                                    if (shortLine.isNotBlank()) {
                                        Text(
                                            text = shortLine,
                                            color = Color.White.copy(alpha = 0.82f),
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    ShutterButton(
                                        recording = uiState.captureRecording,
                                        onClick = onShutter
                                    )
                                }
                                CollapsedInputBar(
                                    enabled = inputEnabled,
                                    onOpenText = onOpenText,
                                    onOpenVoice = onOpenVoice
                                )
                            }
                        }
                        InputInteractionState.TEXT_EXPANDED -> {
                            TextInputPanel(
                                uiState = uiState,
                                onInputChange = onTextInputChange,
                                onSend = onSubmitText,
                                onSwitchVoice = onOpenVoice,
                                onCollapse = onCollapseInput
                            )
                        }
                        InputInteractionState.AI_RESPONDING -> {
                            if (interaction.channel == InputChannel.TEXT) {
                                TextInputPanel(
                                    uiState = uiState,
                                    onInputChange = onTextInputChange,
                                    onSend = onSubmitText,
                                    onSwitchVoice = onOpenVoice,
                                    onCollapse = onCollapseInput
                                )
                            } else {
                                VoiceInputPanel(
                                    uiState = uiState,
                                    onSimulateVoice = onSimulateVoice,
                                    onFinishListening = onFinishListening,
                                    onSwitchText = onOpenText,
                                    onCollapse = onCollapseInput
                                )
                            }
                        }
                        InputInteractionState.VOICE_EXPANDED,
                        InputInteractionState.VOICE_LISTENING,
                        InputInteractionState.VOICE_PROCESSING -> {
                            VoiceInputPanel(
                                uiState = uiState,
                                onSimulateVoice = onSimulateVoice,
                                onFinishListening = onFinishListening,
                                onSwitchText = onOpenText,
                                onCollapse = onCollapseInput
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AdviceBubble(
    mode: DirectingMode,
    director: DirectorState,
    analysis: LiveAnalysis?
) {
    var label: String? = null
    var accent = Color(0xFF90CAF9)
    val text: String? = when (mode) {
        DirectingMode.DIALOGUE -> {
            label = "对话模式"
            accent = Color(0xFF66BB6A)
            "正在对话中。"
        }
        DirectingMode.DIRECTING -> {
            label = "导演建议"
            accent = Color(0xFFFFCA28)
            when {
                analysis != null -> analysis.directorDecision.instruction
                director.liveStatus == LiveStatus.ANALYZING -> "导演模式已开启，正在分析当前画面…"
                else -> "导演模式已开启；等待画面分析后给出建议。"
            }
        }
        DirectingMode.OBSERVING -> {
            when {
                director.projectId == null -> {
                    label = "准备"
                    accent = Color(0xFF90CAF9)
                    "点下方“文字输入”填写拍摄目标（如：在窗边拍操场），或点“语音交流”体验原型；我会生成计划并开始分析。"
                }
                director.liveStatus == LiveStatus.ERROR -> {
                    accent = Color(0xFFFF7043)
                    "分析错误：${director.liveErrorCode ?: "UNKNOWN"} · ${director.liveErrorMessage.orEmpty()}"
                }
                director.liveStatus == LiveStatus.ANALYZING -> "AI 正在观察当前画面…"
                analysis != null -> {
                    label = "场景观察"
                    val description = analysis.sceneDescription.trim()
                    val base = if (description.isNotEmpty()) {
                        description
                    } else {
                        "AI 正在观察当前画面"
                    }
                    "$base · 开启导演模式可查看主动建议。"
                }
                else -> null
            }
        }
    }
    if (text == null) return
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color(0xD91A1A1F),
        contentColor = Color.White,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            label?.let {
                Text(
                    text = it,
                    color = accent,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 4,
                overflow = TextOverflow.Ellipsis
            )
            if (mode != DirectingMode.DIALOGUE && analysis != null) {
                if (isMockProviderId(director.liveAnalysisProviderId) ||
                    director.liveStatus == LiveStatus.ERROR
                ) {
                    val source = providerResultSourceLabel(director.liveAnalysisProviderId)
                    val suffix = if (director.liveStatus == LiveStatus.ERROR) {
                        " · 保留上一有效结果"
                    } else {
                        ""
                    }
                    Text(
                        text = "来源：$source$suffix",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.copy(alpha = 0.65f)
                    )
                }
            }
        }
    }
}

@Composable
private fun ModeChip(mode: DirectingMode) {
    val label: String
    val dotColor: Color
    when (mode) {
        DirectingMode.OBSERVING -> {
            label = "观察中"
            dotColor = Color(0xFF64B5F6)
        }
        DirectingMode.DIALOGUE -> {
            label = "对话中"
            dotColor = Color(0xFF66BB6A)
        }
        DirectingMode.DIRECTING -> {
            label = "导演模式"
            dotColor = Color(0xFFFFCA28)
        }
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0x99000000)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                color = Color.White,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun OverlayTextButton(text: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0x99000000))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text = text,
            color = Color.White,
            style = MaterialTheme.typography.labelMedium
        )
    }
}

@Composable
private fun CollapsedInputBar(
    enabled: Boolean,
    onOpenText: () -> Unit,
    onOpenVoice: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = Color(0xDD1A1A1F),
        contentColor = Color.White,
        modifier = Modifier
            .fillMaxWidth()
            .height(56.dp)
            .animateContentSize()
    ) {
        Row(
            modifier = Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable(enabled = enabled, onClick = onOpenText),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "文字输入",
                    color = if (enabled) Color.White else Color.White.copy(alpha = 0.45f),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Box(
                modifier = Modifier
                    .width(1.dp)
                    .height(24.dp)
                    .background(Color.White.copy(alpha = 0.22f))
            )
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clickable(enabled = enabled, onClick = onOpenVoice),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "语音交流",
                    color = if (enabled) Color.White else Color.White.copy(alpha = 0.45f),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }
    }
}

@Composable
private fun ShutterButton(recording: Boolean, onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(Color.White.copy(alpha = 0.18f))
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            if (recording) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFFE53935))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                )
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFE53935))
                )
            }
        }
        Text(
            text = if (recording) "停止" else "拍摄",
            color = Color.White,
            style = MaterialTheme.typography.labelSmall
        )
    }
}

@Composable
private fun TakeReviewPanel(
    take: Take,
    videoPath: String?,
    onAccept: () -> Unit,
    onRetake: () -> Unit,
    onReject: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xF21A1A1F),
        contentColor = Color.White,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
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
                    text = "Take 审核",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                val seconds = String.format(Locale.US, "%.1f", (take.durationMs ?: 0L) / 1000.0)
                Text(
                    text = "${seconds}s · ${if (take.capture?.hasAudio == true) "含音频" else "无音频"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.7f)
                )
            }
            if (!videoPath.isNullOrBlank()) {
                AndroidView(
                    factory = { ctx ->
                        VideoView(ctx).apply {
                            setVideoPath(videoPath)
                            setOnPreparedListener { mp ->
                                mp.isLooping = true
                                start()
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(160.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onAccept,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2E7D32),
                        contentColor = Color.White
                    ),
                    modifier = Modifier.weight(1f)
                ) { Text("接受") }
                OutlinedButton(
                    onClick = onRetake,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                    modifier = Modifier.weight(1f)
                ) { Text("重拍") }
                OutlinedButton(
                    onClick = onReject,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                    modifier = Modifier.weight(1f)
                ) { Text("拒绝") }
            }
        }
    }
}

@Composable
private fun ProjectReviewPanel(
    coverage: CoverageReport?,
    completed: Boolean,
    onFinishProject: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xF21A1A1F),
        contentColor = Color.White,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = if (completed) "项目已完成" else "项目审查",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            if (coverage != null) {
                Text(
                    text = "必需镜头覆盖 ${coverage.requiredCovered}/${coverage.requiredTotal} · " +
                        "可选 ${coverage.optionalCovered}/${coverage.optionalTotal}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White.copy(alpha = 0.85f)
                )
            }
            if (!completed) {
                Button(
                    onClick = onFinishProject,
                    enabled = coverage != null && coverage.missingRequiredShotIds.isEmpty(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2E7D32),
                        contentColor = Color.White
                    )
                ) { Text("完成项目") }
            } else {
                Text(
                    text = "必需镜头已全部覆盖，可继续查看“计划/详情”。",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.7f)
                )
            }
        }
    }
}

@Composable
private fun darkFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White,
    unfocusedTextColor = Color.White,
    cursorColor = Color.White,
    focusedLabelColor = Color(0xFF90CAF9),
    unfocusedLabelColor = Color.White.copy(alpha = 0.7f),
    focusedBorderColor = Color(0xFF90CAF9),
    unfocusedBorderColor = Color.White.copy(alpha = 0.45f)
)

@Composable
private fun TextInputPanel(
    uiState: LiveUiState,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onSwitchVoice: () -> Unit,
    onCollapse: () -> Unit
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }
    val interaction = uiState.interaction
    val latestReply = uiState.dialogueTurns.lastOrNull { it.role == DialogueRole.DIRECTOR }?.text
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xF21A1A1F),
        contentColor = Color.White,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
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
                    text = "文字输入",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OverlayTextButton(text = "语音交流", onClick = onSwitchVoice)
                    OverlayTextButton(text = "收起", onClick = onCollapse)
                }
            }
            if (interaction.state == InputInteractionState.AI_RESPONDING && uiState.dialogueSending) {
                Text(
                    text = "AI 正在回答…",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF64B5F6)
                )
            } else if (!latestReply.isNullOrBlank()) {
                Text(
                    text = "AI：$latestReply",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.8f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            uiState.dialogueError?.let { error ->
                Text(
                    text = "错误：$error",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFF8A80),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = uiState.dialogueInput,
                    onValueChange = onInputChange,
                    placeholder = {
                        Text("输入想对导演说的话", color = Color.White.copy(alpha = 0.5f))
                    },
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(focusRequester),
                    minLines = 2,
                    maxLines = 4,
                    colors = darkFieldColors()
                )
                Button(
                    onClick = onSend,
                    enabled = uiState.dialogueInput.isNotBlank()
                ) {
                    Text("发送")
                }
            }
        }
    }
}

@Composable
private fun VoiceInputPanel(
    uiState: LiveUiState,
    onSimulateVoice: () -> Unit,
    onFinishListening: () -> Unit,
    onSwitchText: () -> Unit,
    onCollapse: () -> Unit
) {
    val state = uiState.interaction.state
    val title = when (state) {
        InputInteractionState.VOICE_EXPANDED -> "语音已开启"
        InputInteractionState.VOICE_LISTENING -> "我在听……"
        InputInteractionState.VOICE_PROCESSING -> "正在处理…"
        InputInteractionState.AI_RESPONDING -> "AI 正在回答"
        else -> ""
    }
    val subtitle = when (state) {
        InputInteractionState.VOICE_EXPANDED ->
            if (uiState.speechInputAvailable) "等待下一句" else "等待下一句 · 当前为原型模拟"
        InputInteractionState.VOICE_LISTENING -> "正在采集语音（点击“说完了”结束）"
        InputInteractionState.VOICE_PROCESSING -> "正在识别语音…"
        InputInteractionState.AI_RESPONDING ->
            if (uiState.dialogueSending) "AI 正在思考…" else "可直接打断当前回答"
        else -> ""
    }
    val accent = when (state) {
        InputInteractionState.VOICE_LISTENING -> Color(0xFF66BB6A)
        InputInteractionState.AI_RESPONDING -> Color(0xFF64B5F6)
        InputInteractionState.VOICE_PROCESSING -> Color(0xFFFFCA28)
        else -> Color(0xFFB0BEC5)
    }
    val latestReply = uiState.dialogueTurns.lastOrNull { it.role == DialogueRole.DIRECTOR }?.text
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xF21A1A1F),
        contentColor = Color.White,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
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
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        color = accent,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = subtitle,
                        color = Color.White.copy(alpha = 0.7f),
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OverlayTextButton(text = "文字", onClick = onSwitchText)
                    OverlayTextButton(text = "关闭", onClick = onCollapse)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "麦克风：已开启",
                    color = Color.White.copy(alpha = 0.65f),
                    style = MaterialTheme.typography.labelSmall
                )
                Text(
                    text = if (uiState.dialogueProviderIsMock) "离线模拟" else "真实 API",
                    color = Color.White.copy(alpha = 0.45f),
                    style = MaterialTheme.typography.labelSmall
                )
            }
            AudioWaveform(
                active = state == InputInteractionState.VOICE_LISTENING ||
                    state == InputInteractionState.AI_RESPONDING,
                speaking = state == InputInteractionState.AI_RESPONDING,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp)
            )
            when (state) {
                InputInteractionState.VOICE_LISTENING -> Text(
                    text = "正在聆听你的语音…",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.75f)
                )
                InputInteractionState.VOICE_PROCESSING -> Text(
                    text = uiState.voiceRecognitionText?.let { "识别结果：$it" } ?: "识别中…",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.75f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                InputInteractionState.AI_RESPONDING -> {
                    if (uiState.dialogueSending) {
                        Text(
                            text = "AI 正在思考…",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF64B5F6)
                        )
                    } else if (!latestReply.isNullOrBlank()) {
                        Text(
                            text = latestReply,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White.copy(alpha = 0.92f),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                InputInteractionState.VOICE_EXPANDED -> {
                    if (!latestReply.isNullOrBlank()) {
                        Text(
                            text = "上一句：$latestReply",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.55f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                else -> Unit
            }
            uiState.dialogueError?.let { error ->
                Text(
                    text = "错误：$error",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFFF8A80),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            when (state) {
                InputInteractionState.VOICE_EXPANDED -> {
                    if (!uiState.speechInputAvailable) {
                        Button(onClick = onSimulateVoice) {
                            Text("模拟说话（原型）")
                        }
                    } else {
                        Text(
                            text = "直接说话即可，我会自动识别。",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.6f)
                        )
                    }
                }
                InputInteractionState.VOICE_LISTENING -> {
                    Button(onClick = onFinishListening) {
                        Text("说完了")
                    }
                }
                InputInteractionState.AI_RESPONDING -> {
                    if (!uiState.speechInputAvailable) {
                        Button(onClick = onSimulateVoice) {
                            Text("打断并再说（原型）")
                        }
                    }
                }
                else -> Unit
            }
        }
    }
}

@Composable
private fun AudioWaveform(
    active: Boolean,
    speaking: Boolean,
    modifier: Modifier = Modifier
) {
    val barCount = 9
    val color = when {
        speaking -> Color(0xFF64B5F6)
        active -> Color(0xFF66BB6A)
        else -> Color.White.copy(alpha = 0.45f)
    }
    val infinite = rememberInfiniteTransition(label = "voice-waveform")
    val animatedValues = List(barCount) { index ->
        infinite.animateFloat(
            initialValue = 0.22f,
            targetValue = 0.62f + (index % 4) * 0.1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 420 + (index % 5) * 70),
                repeatMode = RepeatMode.Reverse
            ),
            label = "wave-$index"
        )
    }
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically
    ) {
        for (index in 0 until barCount) {
            val fraction = if (active) animatedValues[index].value else 0.25f + (index % 3) * 0.12f
            Box(
                modifier = Modifier
                    .width(4.dp)
                    .height((40 * fraction).dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(color)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DetailsSheet(
    uiState: LiveUiState,
    analysis: LiveAnalysis?,
    canSwitchShot: Boolean,
    onClose: () -> Unit,
    onTaskChange: (String) -> Unit,
    onGenerate: () -> Unit,
    onSwitchShot: (String) -> Unit,
    onToggleSimulation: () -> Unit,
    onClearProject: () -> Unit
) {
    var showClearConfirm by remember { mutableStateOf(false) }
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
                        onGenerate = onGenerate
                    )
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
private fun FrameWithBoxes(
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

private fun formatTimestamp(ms: Long): String {
    val totalSeconds = ms / 1_000L
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}

private fun formatScore(value: Float): String =
    String.format(Locale.US, "%.2f", value)
