package com.scenecue.ui.live

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.scenecue.domain.live.AnalysisStatus
import com.scenecue.domain.live.LiveAnalysis
import com.scenecue.domain.live.LiveFrame
import com.scenecue.domain.live.LiveStatus
import com.scenecue.domain.live.isMockProviderId
import com.scenecue.domain.live.providerResultSourceLabel
import com.scenecue.domain.model.DirectorPhase
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.yield

@Composable
fun LiveScreen(viewModel: LiveViewModel) {
    val uiState by viewModel.uiState.collectAsState()
    val director = uiState.director
    val analysis = director.liveAnalysis
    val canSwitchShot = director.phase == DirectorPhase.POSITIONING ||
        director.phase == DirectorPhase.READY_TO_CAPTURE
    var showDetails by remember { mutableStateOf(false) }
    var hudNotice by remember { mutableStateOf<String?>(null) }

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

    BackHandler(enabled = director.directingMode == DirectingMode.DIALOGUE) {
        viewModel.endVoiceDialogue()
    }
    BackHandler(enabled = showDetails && director.directingMode != DirectingMode.DIALOGUE) {
        showDetails = false
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (previewFrame != null) {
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
                        text = if (uiState.project == null) "等待拍摄目标" else "正在准备相机画面…",
                        color = Color.White.copy(alpha = 0.8f),
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (uiState.project == null) {
                        Text(
                            text = "按住说话说出拍摄目标（G1.3 接入语音）",
                            color = Color.White.copy(alpha = 0.65f),
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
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
            onOpenDetails = { showDetails = true },
            onOpenSettings = viewModel::openSettings,
            onToggleDirectorMode = viewModel::setDirectorModeEnabled,
            onOpenDialogue = viewModel::beginVoiceDialogue,
            onShutter = {
                hudNotice = if (uiState.project == null) {
                    "请先与 AI 导演对话，确定拍摄目标"
                } else {
                    "拍摄功能将在 G1.4 接入（当前仅展示用户拍摄入口）"
                }
            }
        )

        if (showDetails && uiState.project != null) {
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
                }
            )
        }

        if (director.directingMode == DirectingMode.DIALOGUE) {
            DialogueSheet(
                uiState = uiState,
                onInputChange = viewModel::onDialogueInputChange,
                onSubmit = viewModel::submitDialogue,
                onClose = viewModel::endVoiceDialogue
            )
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
private fun LiveHud(
    uiState: LiveUiState,
    analysis: LiveAnalysis?,
    canSwitchShot: Boolean,
    hudNotice: String?,
    onOpenDetails: () -> Unit,
    onOpenSettings: () -> Unit,
    onToggleDirectorMode: (Boolean) -> Unit,
    onOpenDialogue: () -> Unit,
    onShutter: () -> Unit
) {
    val director = uiState.director
    val current = uiState.currentShot
    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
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
                Text(
                    text = current?.shot?.title ?: "准备拍摄",
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (uiState.project != null) {
                    OverlayTextButton(text = "计划/详情", onClick = onOpenDetails)
                }
                if (BuildConfig.DEBUG) {
                    OverlayTextButton(text = "设置", onClick = onOpenSettings)
                }
            }
        }

        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            ModeChip(director.directingMode)
            if (uiState.project != null) {
                OverlayTextButton(
                    text = if (director.directorModeEnabled) "关闭导演模式" else "开启导演模式",
                    onClick = { onToggleDirectorMode(!director.directorModeEnabled) }
                )
            }
        }

        val statusText = when {
            director.liveStatus == LiveStatus.ANALYZING -> "AI 正在分析当前画面…"
            director.liveStatus == LiveStatus.READY && analysis != null -> "场景已识别"
            director.liveStatus == LiveStatus.ERROR -> "分析异常"
            director.liveStatus == LiveStatus.STOPPED -> "已停止"
            else -> "AI 正在观察场景"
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

        AdviceBubble(
            mode = director.directingMode,
            director = director,
            analysis = analysis
        )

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
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 8.dp, bottom = 10.dp)
            )
        } else {
            Spacer(Modifier.height(10.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            HoldToTalkButton(
                active = director.directingMode == DirectingMode.DIALOGUE,
                enabled = director.phase == DirectorPhase.PLANNING || canSwitchShot,
                onOpen = onOpenDialogue,
                modifier = Modifier.weight(1f)
            )
            ShutterButton(onClick = onShutter)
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
            "正在聆听…松开结束。语音交互将在 G1.3 接入，当前为按住说话入口。"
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
                    "按住说话或输入文字，告诉我你的拍摄目标；我会生成镜头计划并开始观察。"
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
private fun HoldToTalkButton(
    active: Boolean,
    enabled: Boolean,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier
) {
    val background = when {
        !enabled -> Color(0x661E1E1E)
        active -> Color(0xFF2E7D32)
        else -> Color(0xCC1E1E1E)
    }
    Box(
        modifier = modifier
            .height(54.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(background)
            .clickable(enabled = enabled, onClick = onOpen),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (active) "对话进行中…" else "按住说话 · 与 AI 导演沟通",
            color = if (enabled) Color.White else Color.White.copy(alpha = 0.45f),
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 14.dp)
        )
    }
}

@Composable
private fun ShutterButton(onClick: () -> Unit) {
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
        Text(
            text = "拍摄",
            color = Color.White,
            style = MaterialTheme.typography.labelSmall
        )
    }
}

@Composable
private fun DialogueSheet(
    uiState: LiveUiState,
    onInputChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onClose: () -> Unit
) {
    val scrollState = rememberScrollState()
    LaunchedEffect(uiState.dialogueTurns.size, uiState.dialogueSending) {
        yield()
        scrollState.scrollTo(scrollState.maxValue)
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0x99000000))
            .pointerInput(Unit) {
                detectTapGestures(onTap = {})
            }
    ) {
        Surface(
            shape = RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp),
            color = Color(0xF21B1B1F),
            contentColor = Color.White,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(0.78f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .imePadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(
                            text = "与 AI 导演对话",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White
                        )
                        Text(
                            text = if (uiState.dialogueProviderIsMock) {
                                "离线模拟对话（非真实 API）"
                            } else {
                                "真实 API 对话 · ${uiState.settings.model}"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White.copy(alpha = 0.65f)
                        )
                    }
                    TextButton(onClick = onClose) {
                        Text("结束对话", color = Color(0xFF90CAF9))
                    }
                }
                Text(
                    text = if (uiState.speechInputAvailable) {
                        "按住说话，松开后发送语音指令。"
                    } else {
                        "本机暂无可用的语音识别服务，当前使用文字对话兜底；语音输入接口（SpeechInput）已预留。"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.68f),
                    modifier = Modifier.padding(horizontal = 16.dp)
                )
                Spacer(Modifier.height(8.dp))
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .verticalScroll(scrollState)
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (uiState.dialogueTurns.isEmpty()) {
                        Text(
                            text = "直接说出拍摄目标（如“拍一段 30 秒校园演出短片”），或者问：“现在画面怎么样？”“开启导演模式”“下一个镜头”。",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.7f)
                        )
                    }
                    uiState.dialogueTurns.forEach { turn ->
                        val isUser = turn.role == DialogueRole.USER
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
                        ) {
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = if (isUser) Color(0xFF2F6FEB) else Color(0xFF2C2C33),
                                contentColor = Color.White,
                                modifier = Modifier.fillMaxWidth(0.86f)
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = if (isUser) "你" else "AI 导演",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White.copy(alpha = 0.65f)
                                    )
                                    Text(
                                        text = turn.text,
                                        style = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }
                    }
                    if (uiState.dialogueSending) {
                        Text(
                            text = "AI 导演正在思考…",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.White.copy(alpha = 0.7f)
                        )
                    }
                    uiState.dialogueError?.let { error ->
                        Text(
                            text = "错误：$error",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFFF8A80)
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = uiState.dialogueInput,
                        onValueChange = onInputChange,
                        placeholder = {
                            Text("输入想对导演说的话", color = Color.White.copy(alpha = 0.5f))
                        },
                        modifier = Modifier.weight(1f),
                        maxLines = 3,
                        colors = darkFieldColors()
                    )
                    Button(
                        onClick = onSubmit,
                        enabled = uiState.dialogueInput.isNotBlank() && !uiState.dialogueSending
                    ) {
                        Text("发送")
                    }
                }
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
    onToggleSimulation: () -> Unit
) {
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
                            runtimeMode = uiState.director.runtimeMode.name
                        )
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
                    text = "模板计划（离线规则生成，非 LLM）",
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
