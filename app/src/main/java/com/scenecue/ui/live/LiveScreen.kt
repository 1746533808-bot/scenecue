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
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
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
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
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
    val handleOpenVoice: () -> Unit = {
        if (!uiState.speechInputAvailable) {
            hudNotice = "此手机没有系统语音识别服务，请用键盘输入"
        } else {
            viewModel.openVoiceInput()
        }
    }
    LaunchedEffect(focusPoint) {
        if (focusPoint != null) {
            delay(900L)
            focusPoint = null
        }
    }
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
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures { offset ->
                                val nx = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                                val ny = (offset.y / size.height.toFloat()).coerceIn(0f, 1f)
                                focusPoint = offset
                                viewModel.selectSubjectAt(nx, ny)
                                viewModel.focusAt(nx, ny)
                            }
                        }
                        .pointerInput(Unit) {
                            detectTransformGestures { _, _, zoom, _ ->
                                if (zoom != 1f) viewModel.zoomBy(zoom)
                            }
                        }
                )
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

        focusPoint?.let { point ->
            Canvas(modifier = Modifier.fillMaxSize()) {
                drawCircle(
                    color = Color.White,
                    radius = 26.dp.toPx(),
                    center = point,
                    style = Stroke(width = 2.dp.toPx())
                )
            }
        }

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
            onOpenVoice = handleOpenVoice,
            onCollapseInput = viewModel::collapseInput,
            onTextInputChange = viewModel::onDialogueInputChange,
            onSubmitText = viewModel::submitDialogue,
            onSimulateVoice = viewModel::startSimulatedVoiceTurn,
            onFinishListening = viewModel::finishVoiceListening,
            onAcceptTake = viewModel::acceptTake,
            onRetakeTake = viewModel::retakeTake,
            onRejectTake = viewModel::rejectTake,
            onFinishProject = viewModel::finishProject,
            landscape = isLandscape,
            keyboardVisible = keyboardVisible,
            onCaptureModeChange = viewModel::setCaptureMode,
            onZoomRatioChange = viewModel::setZoomRatio,
            onZoomBy = viewModel::zoomBy,
            onFocus = viewModel::focusCenter,
            onExposureChange = viewModel::setExposureIndex,
            onShutter = {
                when {
                    uiState.project == null -> hudNotice = "请先用键盘输入拍摄目标"
                    !uiState.cameraReady -> hudNotice = "相机未授权或未就绪，无法拍摄"
                    uiState.captureRecording -> viewModel.stopCapture()
                    uiState.cameraControls.photoCapturing -> hudNotice = "正在保存照片…"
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
                },
                onExport = viewModel::exportAcceptedTakes,
                onAddReference = viewModel::addReferenceImage,
                onRemoveReference = viewModel::removeReferenceImage,
                onSingleShotModeChange = viewModel::onSingleShotModeChange,
                onRefreshProjects = viewModel::refreshProjects,
                onOpenProject = { projectId ->
                    showDetails = false
                    viewModel.openProject(projectId)
                },
                onRenameProject = viewModel::renameProject,
                onDeleteProject = { projectId ->
                    if (uiState.project?.id == projectId) showDetails = false
                    viewModel.deleteProject(projectId)
                },
                onAddShot = viewModel::addShotToPlan,
                onUpdateShot = viewModel::updateShotInPlan,
                onDeleteShot = viewModel::deleteShotFromPlan,
                onMoveShot = viewModel::moveShotInPlan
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
            onClearKey = viewModel::clearApiKey,
            onOpenArProbe = {
                viewModel.closeSettings()
                context.startActivity(Intent(context, ArProbeActivity::class.java))
            }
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
    landscape: Boolean,
    keyboardVisible: Boolean,
    onCaptureModeChange: (CameraCaptureMode) -> Unit,
    onZoomRatioChange: (Float) -> Unit,
    onZoomBy: (Float) -> Unit,
    onFocus: () -> Unit,
    onExposureChange: (Int) -> Unit,
    onShutter: () -> Unit
) {
    val director = uiState.director
    val current = uiState.currentShot
    val interaction = uiState.interaction
    val inputActive = interaction.state != InputInteractionState.COLLAPSED
    val controls = uiState.cameraControls
    val inputEnabled = (director.phase == DirectorPhase.PLANNING || canSwitchShot) &&
        !uiState.captureRecording
    var showExposure by remember { mutableStateOf(false) }
    val recordingSeconds by produceState(0L, uiState.captureRecording, uiState.recordingStartedAtMs) {
        while (uiState.captureRecording && uiState.recordingStartedAtMs != null) {
            value = ((System.currentTimeMillis() - uiState.recordingStartedAtMs) / 1_000L)
                .coerceAtLeast(0L)
            delay(500L)
        }
    }
    val statusText = when {
        director.liveStatus == LiveStatus.ANALYZING -> "分析中…"
        director.liveStatus == LiveStatus.READY -> "AI 观察中"
        director.liveStatus == LiveStatus.ERROR -> "分析异常"
        director.liveStatus == LiveStatus.STOPPED -> "已停止"
        else -> if (uiState.liveRunning) "分析中…" else "准备"
    }
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .padding(
                horizontal = if (landscape) 12.dp else 14.dp,
                vertical = if (landscape) 4.dp else 8.dp
            )
    ) {
        if (!keyboardVisible) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = current?.shot?.title ?: if (uiState.project == null) "准备拍摄" else "拍摄",
                            color = Color.White,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = statusText,
                            color = Color.White.copy(alpha = 0.68f),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (uiState.captureRecording) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xCCD32F2F),
                            contentColor = Color.White
                        ) {
                            Text(
                                text = "● ${formatTimestamp(recordingSeconds * 1000L)}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (uiState.project != null) {
                        OverlayTextButton(
                            text = if (director.directorModeEnabled) "导演开" else "导演",
                            onClick = { onToggleDirectorMode(!director.directorModeEnabled) }
                        )
                    }
                    OverlayTextButton(
                        text = if (uiState.project != null) "计划" else "计划/新建",
                        onClick = onOpenDetails
                    )
                    if (BuildConfig.DEBUG) {
                        OverlayIconButton(
                            onClick = onOpenSettings,
                            size = 32.dp,
                            contentDescription = "设置"
                        ) {
                            SlidersGlyph(color = Color.White, modifier = Modifier.size(17.dp))
                        }
                    }
                }
            }
        }

        Spacer(Modifier.weight(1f))

        hudNotice?.let { notice ->
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xDD1B1B1F),
                contentColor = Color.White,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 6.dp)
            ) {
                Text(
                    text = notice,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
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
                    .padding(bottom = 6.dp)
            ) {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                )
            }
        }

        val reviewTake = uiState.reviewTake
        when {
            reviewTake != null -> {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(Modifier.widthIn(max = if (landscape) 440.dp else 600.dp)) {
                        TakeReviewPanel(
                            take = reviewTake,
                            videoPath = uiState.reviewVideoPath,
                            onAccept = onAcceptTake,
                            onRetake = onRetakeTake,
                            onReject = onRejectTake
                        )
                    }
                }
            }
            director.phase == DirectorPhase.PROJECT_REVIEW ||
                director.phase == DirectorPhase.COMPLETED -> {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(Modifier.widthIn(max = 420.dp)) {
                        ProjectReviewPanel(
                            coverage = uiState.coverage,
                            completed = director.phase == DirectorPhase.COMPLETED,
                            onFinishProject = onFinishProject
                        )
                    }
                }
            }
            inputActive -> {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Box(Modifier.widthIn(max = 520.dp)) {
                        if (interaction.channel == InputChannel.TEXT) {
                            CompactTextInputPanel(
                                uiState = uiState,
                                onInputChange = onTextInputChange,
                                onSend = onSubmitText,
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
                }
            }
            else -> {
                if (!keyboardVisible) {
                    if (landscape) {
                        Box(Modifier.fillMaxWidth()) {
                            CompactAdviceBubble(
                                mode = director.directingMode,
                                director = director,
                                analysis = analysis,
                                modifier = Modifier
                                    .widthIn(max = 360.dp)
                                    .align(Alignment.CenterStart)
                            )
                        }
                    } else {
                        CompactAdviceBubble(
                            mode = director.directingMode,
                            director = director,
                            analysis = analysis,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    uiState.composition?.takeIf { uiState.subjects2D.isNotEmpty() }?.let { composition ->
                        if (landscape) {
                            Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                CompositionHintChip(
                                    result = composition,
                                    modifier = Modifier
                                        .widthIn(max = 360.dp)
                                        .align(Alignment.CenterStart)
                                )
                            }
                        } else {
                            CompositionHintChip(
                                result = composition,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp)
                            )
                        }
                    }
                    if (uiState.spatialGuidance.phase != GuidancePhase.INACTIVE) {
                        if (landscape) {
                            Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                                SpatialGuidanceChip(
                                    guidance = uiState.spatialGuidance,
                                    modifier = Modifier
                                        .widthIn(max = 360.dp)
                                        .align(Alignment.CenterStart)
                                )
                            }
                        } else {
                            SpatialGuidanceChip(
                                guidance = uiState.spatialGuidance,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp)
                            )
                        }
                    }
                    CameraControlsBar(
                        controls = controls,
                        enabled = uiState.cameraReady,
                        busy = uiState.captureRecording || controls.photoCapturing,
                        showExposure = showExposure,
                        onToggleExposure = { showExposure = !showExposure },
                        onCaptureModeChange = onCaptureModeChange,
                        onZoomRatioChange = onZoomRatioChange,
                        onZoomBy = onZoomBy,
                        onFocus = onFocus
                    )
                    if (showExposure && controls.exposureSupported) {
                        ExposureSliderRow(
                            controls = controls,
                            onExposureChange = onExposureChange
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(72.dp)
                    ) {
                        InputIconButtons(
                            enabled = inputEnabled,
                            onOpenText = onOpenText,
                            onOpenVoice = onOpenVoice,
                            modifier = Modifier.align(Alignment.CenterStart)
                        )
                        ShutterButton(
                            recording = uiState.captureRecording,
                            captureMode = controls.captureMode,
                            enabled = uiState.cameraReady && !controls.photoCapturing,
                            onClick = onShutter,
                            modifier = Modifier.align(Alignment.Center)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompositionHintChip(
    result: CompositionResult,
    modifier: Modifier = Modifier
) {
    val issue = result.issues.firstOrNull()
    val text = if (issue == null) {
        val subjectPct = ((result.subjectHeightRatio ?: 0f) * 100f).roundToInt()
        val headPct = ((result.headroomRatio ?: 0f) * 100f).roundToInt()
        "2D 构图良好 · 主体 ${subjectPct}% · 头顶 ${headPct}%"
    } else {
        "2D 构图：${issue.message}"
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xCC1A1A1F),
        contentColor = Color.White,
        modifier = modifier
    ) {
        Text(
            text = text,
            color = if (issue == null) Color(0xFF81C784) else Color(0xFFFFD54F),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

@Composable
private fun SpatialGuidanceChip(
    guidance: SpatialGuidanceState,
    modifier: Modifier = Modifier
) {
    val text = guidance.navigation?.primaryActionText?.takeIf { it.isNotBlank() }
        ?: spatialPhaseLabel(guidance.phase)
    val accent = when (guidance.phase) {
        GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE -> Color(0xFF81C784)
        GuidancePhase.DEGRADED_TRACKING_LOST,
        GuidancePhase.NO_VALID_CANDIDATE -> Color(0xFFFF7043)
        GuidancePhase.NAVIGATING -> Color(0xFF64B5F6)
        else -> Color(0xFFFFD54F)
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xCC1A1A1F),
        contentColor = Color.White,
        modifier = modifier
    ) {
        Text(
            text = "空间导航：$text",
            color = accent,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
    }
}

private fun spatialPhaseLabel(phase: GuidancePhase): String = when (phase) {
    GuidancePhase.INACTIVE -> "未激活"
    GuidancePhase.NEEDS_MORE_OBSERVATION -> "请继续观察环境"
    GuidancePhase.SEARCHING_CANDIDATE -> "正在搜索机位…"
    GuidancePhase.NAVIGATING -> "按导航移动"
    GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE -> "已到位，切 2D 细调"
    GuidancePhase.NO_VALID_CANDIDATE -> "暂无可靠机位，按 2D 指导调整"
    GuidancePhase.DEGRADED_TRACKING_LOST -> "空间追踪丢失，已降级 2D"
}

@Composable
private fun SpatialGuidanceCard(guidance: SpatialGuidanceState) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "空间导演状态（第二部分契约）",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = "phase=${guidance.phase} · tracking=${guidance.tracking} · mapVersion=${guidance.mapVersion}",
                style = MaterialTheme.typography.bodySmall
            )
            guidance.activeCandidate?.let { candidate ->
                Text(
                    text = String.format(
                        Locale.US,
                        "候选 %s · 评分 %.2f · 可见 %.0f%% · 构图 %.2f · 未知区 %.0f%%",
                        candidate.candidateId.take(16),
                        candidate.score,
                        candidate.visibility * 100f,
                        candidate.framingScore,
                        candidate.unknownRatio * 100f
                    ),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            guidance.navigation?.let { nav ->
                Text(
                    text = String.format(
                        Locale.US,
                        "%s（前 %.2fm / 右 %.2fm / 高 %.2fm / 转 %.0f°）",
                        nav.primaryActionText,
                        nav.forwardMeters,
                        nav.rightMeters,
                        nav.upMeters,
                        nav.yawDeltaDeg
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            guidance.degradeReason?.takeIf { it.isNotBlank() }?.let { reason ->
                Text(
                    text = "说明：$reason",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun CompactAdviceBubble(
    mode: DirectingMode,
    director: DirectorState,
    analysis: LiveAnalysis?,
    modifier: Modifier = Modifier
) {
    var label: String? = null
    var accent = Color(0xFF90CAF9)
    val text: String? = when (mode) {
        DirectingMode.DIALOGUE -> {
            label = "对话"
            accent = Color(0xFF66BB6A)
            "输入或说出你的想法，可随时打断。"
        }
        DirectingMode.DIRECTING -> {
            label = "导演建议"
            accent = Color(0xFFFFCA28)
            when {
                analysis != null -> analysis.directorDecision.instruction
                director.liveStatus == LiveStatus.ANALYZING -> "正在分析当前画面…"
                else -> "等待画面分析后给出建议。"
            }
        }
        DirectingMode.OBSERVING -> {
            when {
                director.projectId == null -> {
                    accent = Color(0xFF90CAF9)
                    "用键盘输入拍摄目标（如：窗边拍操场）"
                }
                director.liveStatus == LiveStatus.ERROR -> {
                    label = "提示"
                    accent = Color(0xFFFF7043)
                    "分析异常，可重试或检查设置。"
                }
                director.liveStatus == LiveStatus.ANALYZING -> "AI 正在观察画面…"
                analysis != null -> {
                    label = "观察"
                    analysis.sceneDescription.trim().ifEmpty { "AI 正在观察画面" }
                }
                else -> null
            }
        }
    }
    if (text == null) return
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xCC1A1A1F),
        contentColor = Color.White,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            label?.let {
                Text(
                    text = it,
                    color = accent,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun CameraControlsBar(
    controls: CameraControlState,
    enabled: Boolean,
    busy: Boolean,
    showExposure: Boolean,
    onToggleExposure: () -> Unit,
    onCaptureModeChange: (CameraCaptureMode) -> Unit,
    onZoomRatioChange: (Float) -> Unit,
    onZoomBy: (Float) -> Unit,
    onFocus: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = Color(0xAA000000),
            contentColor = Color.White
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clickable(enabled = enabled) { onZoomBy(0.8f) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "−",
                        color = if (enabled) Color.White else Color.White.copy(alpha = 0.4f),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                val focal = controls.focalLengthMm
                val zoomLabel = formatZoom(controls.zoomRatio)
                val label = if (focal != null) "${focal}mm · $zoomLabel" else zoomLabel
                Box(
                    modifier = Modifier
                        .clickable(enabled = enabled) {
                            onZoomRatioChange(1f.coerceIn(controls.minZoomRatio, controls.maxZoomRatio))
                        }
                        .padding(horizontal = 2.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = label,
                        color = if (enabled) Color.White else Color.White.copy(alpha = 0.45f),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1
                    )
                }
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clickable(enabled = enabled) { onZoomBy(1.25f) },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "+",
                        color = if (enabled) Color.White else Color.White.copy(alpha = 0.4f),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
        Spacer(Modifier.width(6.dp))
        Surface(
            shape = RoundedCornerShape(50),
            color = Color(0xAA000000),
            contentColor = Color.White
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CaptureModeOption(
                    text = "照片",
                    selected = controls.captureMode == CameraCaptureMode.PHOTO,
                    enabled = enabled && !busy
                ) { onCaptureModeChange(CameraCaptureMode.PHOTO) }
                CaptureModeOption(
                    text = "视频",
                    selected = controls.captureMode == CameraCaptureMode.VIDEO,
                    enabled = enabled && !busy
                ) { onCaptureModeChange(CameraCaptureMode.VIDEO) }
            }
        }
        Spacer(Modifier.width(6.dp))
        OverlayIconButton(
            onClick = onFocus,
            enabled = enabled,
            size = 34.dp,
            contentDescription = "自动对焦"
        ) {
            FocusGlyph(
                color = if (controls.focusActive) Color(0xFF80CBC4) else Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(Modifier.width(4.dp))
        OverlayIconButton(
            onClick = onToggleExposure,
            enabled = enabled && controls.exposureSupported,
            size = 34.dp,
            contentDescription = "亮度调节"
        ) {
            SunGlyph(
                color = if (showExposure) Color(0xFF80CBC4) else Color.White,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

@Composable
private fun CaptureModeOption(
    text: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) Color.White else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp)
    ) {
        Text(
            text = text,
            color = when {
                selected && enabled -> Color.Black
                selected -> Color.Black.copy(alpha = 0.5f)
                enabled -> Color.White.copy(alpha = 0.9f)
                else -> Color.White.copy(alpha = 0.4f)
            },
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ExposureSliderRow(
    controls: CameraControlState,
    onExposureChange: (Int) -> Unit
) {
    val start = controls.minExposureIndex.toFloat()
    val end = controls.maxExposureIndex.toFloat()
    val rangeEnd = if (end > start) end else start + 1f
    val steps = ((controls.maxExposureIndex - controls.minExposureIndex) - 1).coerceIn(0, 12)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 2.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = Color(0xAA000000),
            contentColor = Color.White
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "亮度",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.8f)
                )
                Slider(
                    value = controls.exposureIndex.toFloat().coerceIn(start, rangeEnd),
                    onValueChange = { onExposureChange(it.roundToInt()) },
                    valueRange = start..rangeEnd,
                    steps = if (end > start) steps else 0,
                    colors = SliderDefaults.colors(
                        thumbColor = Color.White,
                        activeTrackColor = Color.White,
                        inactiveTrackColor = Color.White.copy(alpha = 0.3f)
                    ),
                    modifier = Modifier
                        .width(140.dp)
                        .height(32.dp)
                )
                Text(
                    text = formatExposureEv(controls.exposureEv),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.85f)
                )
            }
        }
    }
}

@Composable
private fun InputIconButtons(
    enabled: Boolean,
    onOpenText: () -> Unit,
    onOpenVoice: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        OverlayIconButton(
            onClick = onOpenText,
            enabled = enabled,
            size = 42.dp,
            contentDescription = "键盘输入"
        ) {
            KeyboardGlyph(
                color = if (enabled) Color.White else Color.White.copy(alpha = 0.4f),
                modifier = Modifier.size(20.dp)
            )
        }
        OverlayIconButton(
            onClick = onOpenVoice,
            enabled = enabled,
            size = 42.dp,
            contentDescription = "语音输入"
        ) {
            MicGlyph(
                color = if (enabled) Color.White.copy(alpha = 0.9f) else Color.White.copy(alpha = 0.4f),
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun OverlayIconButton(
    onClick: () -> Unit,
    enabled: Boolean = true,
    size: Dp = 42.dp,
    contentDescription: String,
    content: @Composable () -> Unit
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .background(Color(0x99000000))
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center
    ) {
        content()
    }
}

@Composable
private fun KeyboardGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.6.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.06f, h * 0.2f),
            size = Size(w * 0.88f, h * 0.6f),
            cornerRadius = CornerRadius(w * 0.12f),
            style = Stroke(stroke)
        )
        val dot = w * 0.045f
        for (row in 0..1) {
            for (col in 0..3) {
                drawCircle(
                    color = color,
                    radius = dot,
                    center = Offset(w * (0.24f + col * 0.17f), h * (0.38f + row * 0.14f))
                )
            }
        }
        drawLine(
            color = color,
            start = Offset(w * 0.32f, h * 0.67f),
            end = Offset(w * 0.68f, h * 0.67f),
            strokeWidth = stroke
        )
    }
}

@Composable
private fun MicGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.6.dp.toPx()
        drawRoundRect(
            color = color,
            topLeft = Offset(w * 0.36f, h * 0.08f),
            size = Size(w * 0.28f, h * 0.48f),
            cornerRadius = CornerRadius(w * 0.14f),
            style = Stroke(stroke)
        )
        drawArc(
            color = color,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(w * 0.22f, h * 0.2f),
            size = Size(w * 0.56f, h * 0.5f),
            style = Stroke(stroke)
        )
        drawLine(
            color = color,
            start = Offset(w * 0.5f, h * 0.68f),
            end = Offset(w * 0.5f, h * 0.86f),
            strokeWidth = stroke
        )
        drawLine(
            color = color,
            start = Offset(w * 0.34f, h * 0.88f),
            end = Offset(w * 0.66f, h * 0.88f),
            strokeWidth = stroke
        )
    }
}

@Composable
private fun SunGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.6.dp.toPx()
        val center = Offset(w * 0.5f, h * 0.5f)
        drawCircle(color = color, radius = w * 0.17f, center = center, style = Stroke(stroke))
        for (i in 0 until 8) {
            val angle = Math.toRadians((i * 45).toDouble())
            val dx = kotlin.math.cos(angle).toFloat()
            val dy = kotlin.math.sin(angle).toFloat()
            drawLine(
                color = color,
                start = Offset(center.x + dx * w * 0.29f, center.y + dy * h * 0.29f),
                end = Offset(center.x + dx * w * 0.42f, center.y + dy * h * 0.42f),
                strokeWidth = stroke,
                cap = androidx.compose.ui.graphics.StrokeCap.Round
            )
        }
    }
}

@Composable
private fun FocusGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.7.dp.toPx()
        val arm = w * 0.24f
        val inset = w * 0.12f
        drawLine(color, Offset(inset, inset + arm), Offset(inset, inset), stroke)
        drawLine(color, Offset(inset, inset), Offset(inset + arm, inset), stroke)
        drawLine(color, Offset(w - inset - arm, inset), Offset(w - inset, inset), stroke)
        drawLine(color, Offset(w - inset, inset), Offset(w - inset, inset + arm), stroke)
        drawLine(color, Offset(inset, h - inset - arm), Offset(inset, h - inset), stroke)
        drawLine(color, Offset(inset, h - inset), Offset(inset + arm, h - inset), stroke)
        drawLine(color, Offset(w - inset - arm, h - inset), Offset(w - inset, h - inset), stroke)
        drawLine(color, Offset(w - inset, h - inset), Offset(w - inset, h - inset - arm), stroke)
        drawCircle(color = color, radius = w * 0.055f, center = Offset(w * 0.5f, h * 0.5f))
    }
}

@Composable
private fun SlidersGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.7.dp.toPx()
        for (row in 0..2) {
            val y = h * (0.24f + row * 0.26f)
            drawLine(
                color = color,
                start = Offset(w * 0.1f, y),
                end = Offset(w * 0.9f, y),
                strokeWidth = stroke,
                cap = androidx.compose.ui.graphics.StrokeCap.Round
            )
            val knobX = when (row) {
                0 -> w * 0.36f
                1 -> w * 0.68f
                else -> w * 0.48f
            }
            drawCircle(color = color, radius = w * 0.1f, center = Offset(knobX, y))
        }
    }
}

@Composable
private fun CompactTextInputPanel(
    uiState: LiveUiState,
    onInputChange: (String) -> Unit,
    onSend: () -> Unit,
    onCollapse: () -> Unit
) {
    var text by remember { mutableStateOf(uiState.dialogueInput) }
    val focusRequester = remember { FocusRequester() }
    val keyboardController = LocalSoftwareKeyboardController.current
    val sending = uiState.dialogueSending
    val latestReply = uiState.dialogueTurns.lastOrNull { it.role == DialogueRole.DIRECTOR }?.text
    LaunchedEffect(Unit) {
        delay(120L)
        runCatching { focusRequester.requestFocus() }
    }
    fun submit() {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || sending) return
        onInputChange(trimmed)
        onSend()
        text = ""
        keyboardController?.hide()
    }
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color(0xF21A1A1F),
        contentColor = Color.White,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize()
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            if (sending) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(horizontal = 4.dp)
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                        color = Color(0xFF64B5F6)
                    )
                    Text(
                        text = if (uiState.generatingPlan) "AI 正在按你的需求生成计划…" else "AI 正在思考…",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF64B5F6)
                    )
                }
            } else if (!latestReply.isNullOrBlank()) {
                Text(
                    text = "AI：$latestReply",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.75f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = 4.dp)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    placeholder = {
                        Text(
                            "输入拍摄目标或想说的话",
                            color = Color.White.copy(alpha = 0.5f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { submit() }),
                    textStyle = MaterialTheme.typography.bodySmall,
                    colors = darkFieldColors(),
                    modifier = Modifier
                        .weight(1f)
                        .focusRequester(focusRequester)
                )
                Button(
                    onClick = { submit() },
                    enabled = text.isNotBlank() && !sending,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text("发送", style = MaterialTheme.typography.labelSmall)
                }
                OverlayIconButton(
                    onClick = onCollapse,
                    size = 34.dp,
                    contentDescription = "收起输入"
                ) {
                    Text(
                        text = "×",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium
                    )
                }
            }
        }
    }
}

private fun formatZoom(zoom: Float): String {
    val rounded = zoom.roundToInt()
    return if (abs(zoom - rounded) < 0.05f) {
        "${rounded}x"
    } else {
        String.format(Locale.US, "%.1fx", zoom)
    }
}

private fun formatExposureEv(ev: Float): String =
    if (abs(ev) < 0.05f) "0.0 EV" else String.format(Locale.US, "%+.1f EV", ev)

private fun loadOrientedBitmap(path: String): android.graphics.Bitmap? {
    return runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(File(path))
            ImageDecoder.decodeBitmap(source) { decoder, _, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else {
            BitmapFactory.decodeFile(path)
        }
    }.getOrNull()
}

@Composable
private fun LegacyLiveHud(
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
private fun ShutterButton(
    recording: Boolean,
    onClick: () -> Unit,
    captureMode: CameraCaptureMode = CameraCaptureMode.VIDEO,
    enabled: Boolean = true,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Box(
            modifier = Modifier
                .size(62.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.35f))
                .clickable(enabled = enabled, onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            if (recording) {
                Box(
                    modifier = Modifier
                        .size(34.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(Color(0xFFE53935))
                )
            } else if (captureMode == CameraCaptureMode.PHOTO) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(if (enabled) Color.White else Color.White.copy(alpha = 0.55f))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(if (enabled) Color.White else Color.White.copy(alpha = 0.55f))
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
            text = if (recording) "停止" else if (captureMode == CameraCaptureMode.PHOTO) "拍照" else "拍摄",
            color = Color.White.copy(alpha = if (enabled || recording) 0.95f else 0.55f),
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
                    text = if (take.mediaType == ShotMediaType.PHOTO) "照片审核" else "Take 审核",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
                val seconds = String.format(Locale.US, "%.1f", (take.durationMs ?: 0L) / 1000.0)
                Text(
                    text = if (take.mediaType == ShotMediaType.PHOTO) {
                        "照片 · 静态图像"
                    } else {
                        "${seconds}s · ${if (take.capture?.hasAudio == true) "含音频" else "无音频"}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.copy(alpha = 0.7f)
                )
            }
            if (!videoPath.isNullOrBlank()) {
                if (take.mediaType == ShotMediaType.PHOTO) {
                    val bitmap = remember(videoPath) { loadOrientedBitmap(videoPath)?.asImageBitmap() }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap,
                            contentDescription = "照片预览",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(160.dp)
                                .clip(RoundedCornerShape(10.dp))
                        )
                    } else {
                        Text(
                            text = "照片已保存",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.75f)
                        )
                    }
                } else {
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
    onMoveShot: (String, Int) -> Unit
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
