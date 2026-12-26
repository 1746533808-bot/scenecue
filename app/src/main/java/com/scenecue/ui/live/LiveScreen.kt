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
import com.scenecue.domain.rhythm.BeatSyncState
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

    var autoLaunchedSpatialShot by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(
        uiState.spatialPositionPending,
        uiState.currentShot?.shot?.id,
        uiState.interaction.state,
        showDetails,
        cameraPermission
    ) {
        val shotId = uiState.currentShot?.shot?.id
        if (uiState.spatialPositionPending &&
            shotId != null &&
            shotId != autoLaunchedSpatialShot &&
            uiState.interaction.state == InputInteractionState.COLLAPSED &&
            !showDetails &&
            cameraPermission
        ) {
            autoLaunchedSpatialShot = shotId
            context.startActivity(
                Intent(context, ArProbeActivity::class.java)
                    .putExtra(ArProbeActivity.EXTRA_DECISION_MODE, true)
                    .putExtra(ArProbeActivity.EXTRA_PROJECT_ID, uiState.project?.id)
                    .putExtra(ArProbeActivity.EXTRA_SCENE_ID, uiState.currentShot?.sceneId)
                    .putExtra(ArProbeActivity.EXTRA_SHOT_ID, shotId)
            )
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
            hudNotice = "语音识别不可用，请用键盘输入"
        } else if (!audioPermission) {
            permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO))
            hudNotice = "请先允许麦克风权限，再点击语音输入"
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
            onOpenSpatialDecision = {
                if (uiState.captureRecording) {
                    hudNotice = "录制中无法切换空间找机位"
                } else {
                    if (uiState.interaction.state != InputInteractionState.COLLAPSED) {
                        viewModel.collapseInput()
                    }
                    context.startActivity(
                        Intent(context, ArProbeActivity::class.java)
                            .putExtra(ArProbeActivity.EXTRA_DECISION_MODE, true)
                            .putExtra(ArProbeActivity.EXTRA_PROJECT_ID, uiState.project?.id)
                            .putExtra(ArProbeActivity.EXTRA_SCENE_ID, uiState.currentShot?.sceneId)
                            .putExtra(ArProbeActivity.EXTRA_SHOT_ID, uiState.currentShot?.shot?.id)
                    )
                }
            },
            onToggleDirectorMode = viewModel::setDirectorModeEnabled,
            onToggleBeatSync = viewModel::toggleBeatSync,
            onCycleBeatPreset = viewModel::cycleBeatPreset,
            onOpenText = viewModel::openTextInput,
            onOpenVoice = handleOpenVoice,
            onCollapseInput = viewModel::collapseInput,
            onTextInputChange = viewModel::onDialogueInputChange,
            onSubmitText = viewModel::submitDialogue,
            onStartVoice = viewModel::startVoiceListening,
            onStopVoice = viewModel::cancelVoiceListening,
            onConfirmStep = viewModel::confirmCurrentStep,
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
                onMoveShot = viewModel::moveShotInPlan,
                onAssembleRoughCut = viewModel::assembleRoughCut,
                onMoveRoughCutClip = viewModel::moveRoughCutClip,
                onToggleRoughCutClip = viewModel::toggleRoughCutClip,
                onRetakeShot = { shotId ->
                    showDetails = false
                    viewModel.retakeShotFromRoughCut(shotId)
                },
                onSelectSpatialCandidate = viewModel::selectSpatialCandidate,
                onRejectSpatialCandidate = viewModel::rejectSpatialCandidate,
                onRerankVirtualPreviews = viewModel::rerankVirtualPreviews,
                onImportGalleryVideos = viewModel::importGalleryVideos,
                onSelectRoughCutBgm = viewModel::setRoughCutBgm,
                onAddShotFromGap = { gap ->
                    showDetails = false
                    viewModel.addShotFromStoryGap(gap)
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
    onOpenSpatialDecision: () -> Unit,
    onToggleDirectorMode: (Boolean) -> Unit,
    onToggleBeatSync: () -> Unit,
    onCycleBeatPreset: () -> Unit,
    onOpenText: () -> Unit,
    onOpenVoice: () -> Unit,
    onCollapseInput: () -> Unit,
    onTextInputChange: (String) -> Unit,
    onSubmitText: () -> Unit,
    onStartVoice: () -> Unit,
    onStopVoice: () -> Unit,
    onConfirmStep: () -> Unit,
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
                    OverlayTextButton(
                        text = if (uiState.beatSync.enabled) "节拍开" else "节拍",
                        onClick = onToggleBeatSync
                    )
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
                    OverlayTextButton(
                        text = "空间",
                        onClick = onOpenSpatialDecision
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

        if (uiState.beatSync.enabled) {
            BeatSyncOverlayBar(
                state = uiState.beatSync,
                onCyclePreset = onCycleBeatPreset,
                modifier = Modifier
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .let { if (landscape) it.widthIn(max = 380.dp) else it.fillMaxWidth() }
            )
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

        if (uiState.project != null) {
            Box(
                modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                ConfirmStepButton(onClick = onConfirmStep)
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
                                onStartVoice = onStartVoice,
                                onStopVoice = onStopVoice,
                                onSwitchText = onOpenText,
                                onCollapse = onCollapseInput
                            )
                        }
                    }
                }
            }
            else -> {
                if (!keyboardVisible) {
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
                    uiState.continuityReport?.issues?.firstOrNull()?.let { continuityIssue ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color(0xCC1A1A1F),
                            contentColor = Color.White,
                            modifier = (if (landscape) Modifier.widthIn(max = 360.dp) else Modifier.fillMaxWidth())
                                .padding(top = 4.dp)
                        ) {
                            Text(
                                text = "连续性守卫：${continuityIssue.message}",
                                color = Color(0xFFFFB74D),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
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
                                        .clickable(onClick = onOpenDetails)
                                )
                            }
                        } else {
                            SpatialGuidanceChip(
                                guidance = uiState.spatialGuidance,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 4.dp)
                                    .clickable(onClick = onOpenDetails)
                            )
                        }
                    }
                    if (landscape) {
                        Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                            CompactAdviceBubble(
                                mode = director.directingMode,
                                director = director,
                                analysis = analysis,
                                directorAdvice = uiState.directorAdvice,
                                modifier = Modifier
                                    .widthIn(max = 360.dp)
                                    .align(Alignment.CenterStart)
                            )
                        }
                    } else {
                        Box(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                            CompactAdviceBubble(
                                mode = director.directingMode,
                                director = director,
                                analysis = analysis,
                                directorAdvice = uiState.directorAdvice,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(32.dp)
                            .padding(top = 4.dp)
                    ) {
                        uiState.horizonAdvice?.takeIf { it.isNotBlank() }?.let { horizon ->
                            HorizonReminderChip(
                                text = horizon,
                                modifier = if (landscape) {
                                    Modifier.widthIn(max = 360.dp)
                                } else {
                                    Modifier.fillMaxWidth()
                                }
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
private fun BeatSyncOverlayBar(
    state: BeatSyncState,
    onCyclePreset: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xCC12141A),
        contentColor = Color.White,
        modifier = modifier
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (b in 1..state.beatsPerBar) {
                        val active = b == state.beatInBar
                        val isDownbeat = b == 1
                        Box(
                            modifier = Modifier
                                .size(if (active) 12.dp else 8.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        active && isDownbeat -> Color(0xFF4CAF50)
                                        active -> Color(0xFFFFB74D)
                                        else -> Color(0x55FFFFFF)
                                    }
                                )
                        )
                    }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = "Bar ${state.barIndex} · ${state.countdownLabel}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        color = if (state.countdownLabel == "切!") Color(0xFF69F0AE) else Color.White
                    )
                }
                Text(
                    text = "${state.preset.displayName} ↻",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF90CAF9),
                    modifier = Modifier.clickable(onClick = onCyclePreset)
                )
            }
            Text(
                text = state.coachingHint,
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFE8EAED),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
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

internal fun spatialPhaseLabel(phase: GuidancePhase): String = when (phase) {
    GuidancePhase.INACTIVE -> "未激活"
    GuidancePhase.NEEDS_MORE_OBSERVATION -> "请继续观察环境"
    GuidancePhase.SEARCHING_CANDIDATE -> "正在搜索机位…"
    GuidancePhase.NAVIGATING -> "按导航移动"
    GuidancePhase.ARRIVED_FOR_2D_FINE_TUNE -> "已到位，切 2D 细调"
    GuidancePhase.NO_VALID_CANDIDATE -> "暂无可靠机位，按 2D 指导调整"
    GuidancePhase.DEGRADED_TRACKING_LOST -> "空间追踪丢失，已降级 2D"
}

@Composable
internal fun SpatialGuidanceCard(guidance: SpatialGuidanceState) {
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
    directorAdvice: String?,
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
                !directorAdvice.isNullOrBlank() -> directorAdvice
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
    var expanded by remember { mutableStateOf(false) }
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = Color(0xCC1A1A1F),
        contentColor = Color.White,
        modifier = modifier.clickable { expanded = !expanded }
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
                maxLines = if (expanded) Int.MAX_VALUE else 2,
                overflow = if (expanded) TextOverflow.Clip else TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun HorizonReminderChip(text: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = Color(0xCC3E2723),
        contentColor = Color.White,
        modifier = modifier
    ) {
        Text(
            text = "画面回正：$text",
            color = Color(0xFFFFCC80),
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
        )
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
private fun ConfirmStepButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0xFFFFD54F))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp)
    ) {
        Text(
            text = "已完成，下一步",
            color = Color(0xFF1A1A1A),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold
        )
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
private fun VoiceInputPanel(
    uiState: LiveUiState,
    onStartVoice: () -> Unit,
    onStopVoice: () -> Unit,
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
        InputInteractionState.VOICE_EXPANDED -> "等待下一句 · 点击“开始说话”"
        InputInteractionState.VOICE_LISTENING -> "正在录音（说完停顿约 0.7 秒自动识别）"
        InputInteractionState.VOICE_PROCESSING -> "正在识别语音…"
        InputInteractionState.AI_RESPONDING ->
            if (uiState.dialogueSending) "AI 正在思考…" else "可直接打断当前回答"
        else -> ""
    }
    val micStatus = when (state) {
        InputInteractionState.VOICE_LISTENING -> "麦克风：录音中"
        InputInteractionState.VOICE_PROCESSING,
        InputInteractionState.AI_RESPONDING -> "麦克风：已暂停"
        else -> "麦克风：待机"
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
                    text = micStatus,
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
                    text = uiState.voiceRecognitionText?.takeIf { it.isNotBlank() }
                        ?: "正在聆听你的语音…",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.75f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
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
                    Button(onClick = onStartVoice) {
                        Text("开始说话")
                    }
                }
                InputInteractionState.VOICE_LISTENING -> {
                    Button(onClick = onStopVoice) {
                        Text("停止")
                    }
                }
                InputInteractionState.AI_RESPONDING -> {
                    Button(onClick = onStartVoice) {
                        Text("打断并再说")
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
