# SceneCue 技术交接文档（v0.3-g1.4）

**用途：** 提供给其他 AI / 开发者快速理解当前工程架构、前端结构、数据流、状态机、接口、测试与后续开发约束。  
**工程路径：** `C:\Users\FISHROSE\Desktop\硅\SceneCue`  
**包名 / applicationId：** `com.scenecue`  
**版本：** `versionCode 3` / `versionName "0.3-g1.4"`  
**当前提交：** `2ef2395 G1.4: CameraX preview, audio video capture, take review and coverage loop`  
**验证设备：** PLV110 / Android 16（SDK 36）/ 无线 ADB  
**测试基线：** `103 tests, 0 failed, 1 skipped`（102 个常规单测通过；`RealApiSmokeTest` 默认按环境变量门禁跳过）  
**Debug APK：** `app/build/outputs/apk/debug/app-debug.apk`

---

## 1. 一句话定位

SceneCue 是一个“AI 摄影导演”Android 应用：以相机为主界面，实时观察画面（本地快速感知 + 低频多模态 API），通过文字或语音与 AI 导演交流，由用户决定拍摄；支持用户自行开启“导演模式”获得主动指导，最终完成 Shot 拍摄、Take 审核与 Coverage 覆盖检查。

当前已完成：
- G0 工程基线 / Data Schema v1 / JSON 存储 / Director 状态机
- G1 Live AI 多模态分析链路（Mock + DeepSeek 兼容 Provider + TTS）
- G1.1 相机主界面（无项目首页、详细内容收进“计划/详情”抽屉）
- G1.2 本地快速感知（亮度/对比度/清晰度/帧间变化/稳定性）+ 真实 API 场景理解
- G1.3 对话内核、意图路由、TTS、底部“文字输入 | 语音交流”双入口交互原型、语音状态机与模拟语音（真实 ASR 未接）
- G1.4 CameraX 真实取景、带音频录制、Take 审核、Coverage 覆盖、完成项目、重启恢复

当前未完成：
- 真实 ASR（手机无系统语音识别服务；语音通道目前为可交互原型模拟）
- ARCore 3D 模式 / 空间探针 / 机位规划 / 位姿 sidecar
- 多项目列表管理（当前只恢复最近项目）
- 真实语音实时 VAD 上传

---

## 2. 技术栈与构建

| 项 | 版本 / 选择 |
|---|---|
| 语言 | Kotlin 1.9.24 |
| UI | Jetpack Compose + Material 3，Compose BOM 2024.06.00，Compose Compiler 1.5.14 |
| 构建 | AGP 8.5.2 / Gradle 8.7 / JDK 17 |
| SDK | compileSdk 34 / targetSdk 34 / minSdk 24 |
| 相机 | CameraX 1.3.4：camera-core / camera-camera2 / camera-lifecycle / camera-view / camera-video |
| 网络 | OkHttp 4.12.0 |
| 序列化 | kotlinx-serialization-json 1.6.3 |
| 协程 | kotlinx-coroutines-android 1.8.1 |
| 测试 | JUnit 4.13.2 + kotlinx-coroutines-test 1.8.1 + MockWebServer 4.12.0 |
| 其他 | lifecycle-runtime-ktx / lifecycle-viewmodel-compose 2.8.0；activity-compose 1.9.0 |

### 构建注意：中文路径问题
项目位于中文路径 `硅\SceneCue`，`gradle.properties` 已设置 `android.overridePathCheck=true`。直接运行 `gradlew :app:testDebugUnitTest` 会触发 Windows 中文路径下 Gradle test worker argfile 编码问题导致 `ClassNotFoundException`。

**统一使用：**
```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-17.0.15.6-hotspot"
$env:ANDROID_HOME = "C:\Users\FISHROSE\AppData\Local\Android\Sdk"

.\scripts\run-gradle.bat :app:testDebugUnitTest :app:assembleDebug
```
脚本会用 `subst` 临时映射 ASCII 盘符后运行 Gradle。也可手动 `subst S: "C:\Users\FISHROSE\Desktop\硅\SceneCue"` 后在 `S:\` 下构建。

### 真实 API 冒烟（可选门禁）
```powershell
$env:SCENECUE_RUN_REAL_API_SMOKE = "1"
# DEEPSEEK_API_KEY 从环境变量读取，不写入仓库
.\scripts\run-gradle.bat :app:testDebugUnitTest --tests com.scenecue.RealApiSmokeTest --no-daemon
```
- 默认跳过，不联网。
- 报告写入 `app/build/reports/live_api_smoke.txt`（不提交），包含脱敏摘要，不含 Key/图片。
- 可选环境变量：`SCENECUE_SMOKE_BASE_URL`、`SCENECUE_SMOKE_MODEL`。
- 已知：`deepseek-flash` 带 `reasoning_content`，`max_tokens=1200/2048` 会耗尽推理 token 导致空 content；Provider 已设为 `max_tokens=8192`。

---

## 3. 工程结构与模块边界

```text
app/src/main/java/com/scenecue/
├─ SceneCueApp.kt / MainActivity.kt / AppContainer.kt
├─ domain/                         纯 Kotlin，可 JVM 单测，不依赖 Android/ARCore/CameraX/Compose
│  ├─ model/                       Data Schema v1: Project/Scene/Shot/Take/Coverage/枚举/Pose
│  ├─ plan/                        ProjectPlanService + TemplateProjectPlanService
│  ├─ asset/                       CoverageCalculator
│  ├─ engine/                      DirectorState/Event/Effect/Context/PhaseReducer/DirectingMode/DirectorEngine
│  ├─ live/                        LiveAnalysis 协议、LiveShotContext、LiveFrameSource、
│  │                               LiveAnalysisProvider、LiveAnalysisCoordinator、ProviderLabels
│  ├─ interaction/                 InputInteractionState/Channel/Event/Reducer（底部双入口状态机）
│  ├─ perception/                  LocalFrameMetrics + LocalFrameAnalyzer（纯算法）
│  ├─ dialogue/                    DialogueModels/DialogueProvider/DialogueIntentRouter
│  └─ voice/                       VoicePorts(VoiceOutput/SpeechInput)
├─ data/
│  ├─ local/                       ProjectStore、JsonProjectStore、SceneCueJson
│  ├─ live/                        LiveAnalysisParser、Mock/OpenAiCompatibleLiveProvider、
│  │                               LiveSettingsStore(Prefs)
│  └─ dialogue/                    MockDialogueProvider、OpenAiCompatibleDialogueProvider
├─ platform/
│  ├─ camera/CameraXController.kt  Preview + ImageAnalysis(1fps JPEG) + VideoCapture(withAudio)
│  ├─ media/                       VideoFileFrameSource、JpegFrameMetricsExtractor
│  └─ voice/                       AndroidTtsVoiceOutput
└─ ui/
   ├─ SceneCueRoot.kt              直接进入 LiveScreen
   ├─ theme/SceneCueTheme.kt
   └─ live/                        LiveScreen、LiveViewModel、LiveUiState、LiveSettingsDialog
```

**边界规则：**
- `domain/` 纯 Kotlin，不依赖 Android/UI；可单测。
- `platform/` 实现底层能力，不依赖 UI。
- `ui/` 只通过 `DirectorEngine` / `Interaction` / `ViewModel` 交互，不直接操作 CameraX 会话。
- `data/` 不把存储/网络细节泄露给 domain。
- 手动依赖装配在 `AppContainer`，未引入 Hilt/Dagger。

---

## 4. 数据模型与持久化（Data Schema v1）

### 核心模型
- `Project`：id、schemaVersion="1.0"、title、brief（任务文本）、goal、style、targetDurationSec、constraints、subjects、scenes、planVersion、status、createdAt/updatedAt
- `Scene`：id、projectId、order、title、narrativeRole、description、participantSubjectIds、shots
- `Shot`：id、sceneId、order、title、purpose、mediaType、required、priority、targetSubjectIds、shotType、angle、framing、durationRange、actionDescription、requirements、continuity、camera、acceptanceNotes
- `Take`：id、projectId、sceneId、shotId、planVersion、assetUri、mediaType、durationMs、recordedAt、capture、quality、semantic、status、userNote
- `CaptureMeta`：cameraMode、arMapVersion、poseTrackPath、hasAudio、startMonotonicNs、endMonotonicNs、trackingAtStart/End、intrinsics、error
- 枚举：`ProjectStatus`、`ShotType`、`ShotAngle`、`SubjectKind`、`TakeStatus{PENDING_REVIEW,ACCEPTED,REJECTED,NEEDS_RETAKE}`、`CoverageStatus{NOT_STARTED,IN_PROGRESS,PENDING_REVIEW,COVERED,NEEDS_RETAKE,SKIPPED,OPTIONAL_UNCOVERED}`、`CameraMode`、`TrackingStatus`、`DirectorPhase`、`RuntimeMode`

### 存储实现
接口：`data/local/ProjectStore.kt`
```kotlin
interface ProjectStore {
    suspend fun load(projectId: String): Project?
    suspend fun loadLatestProject(): Project?
    suspend fun save(plan: Project)
    suspend fun saveSnapshot(plan: Project)
    suspend fun loadSnapshot(projectId: String, planVersion: Int): Project?
    suspend fun saveTake(take: Take)
    suspend fun loadTakes(projectId: String): List<Take>
    suspend fun deleteTake(projectId: String, takeId: String)
    suspend fun saveShotOverride(override: ShotOverride)
    suspend fun loadShotOverrides(projectId: String): List<ShotOverride>
}
```
`JsonProjectStore(rootDir = filesDir)` 布局：
```text
files/projects/{projectId}/
  plan.v{n}.json
  takes/{takeId}.json
  media/{takeId}.mp4
  poses/{takeId}.json（预留给 AR）
  overrides.json
```
- 原子写：临时文件写入 → rename。
- 损坏 JSON 明确抛错（`SerializationException`），不静默丢弃。
- `loadLatestProject()` 扫描 `projects/*` 中最新 `plan.v{n}.json`，按 `Project.updatedAt` 优先、文件修改时间次之选择最近项目。
- `SceneCueJson`：`ignoreUnknownKeys=true`、`encodeDefaults=true`、`explicitNulls=false`。

---

## 5. DirectorEngine 与核心状态机

文件：`domain/engine/`
- `DirectingMode`：工作模式 `OBSERVING`（默认观察）/ `DIALOGUE`（对话）/ `DIRECTING`（导演模式，用户开启）
- `DirectorState` 关键字段：
  - projectId、planVersion、phase、runtimeMode、sceneId、shotId、tracking、guidanceEnabled、activeCandidateId、lastTakeId、lastError、pausedFromPhase
  - live 字段：`liveStatus: LiveStatus{IDLE,ANALYZING,READY,ERROR,STOPPED}`、`liveAnalysis`、`liveAnalysisContext`、`liveErrorCode/Message`、`liveRequestProviderId`、`liveAnalysisProviderId`、`liveResultContext`
  - 模式字段：`directorModeEnabled: Boolean`、`directingMode: DirectingMode`
- `DirectorEvent`（sealed interface）：
  - 计划/流程：PlanConfirmed、PlanRevised、StartScouting、MapReady、Use2D、TargetReached(candidateId)、TargetLost、CandidateRejected、SubjectMoved、TrackingLost/Recovered、StartCapture、CaptureCompleted(takeId)、CaptureFailed(reason)、TakeAccepted(takeId)、TakeRejected、RetakeRequested、UserSkipShot、UserPause/Resume、UserReplanProject、AllRequiredShotsDone、FinishProject、SelectShot、NextShotResolved
  - Live：SwitchLiveShot(shotId)、LiveAnalysisStarted(context, providerId?)、LiveAnalysisSucceeded(context, analysis, providerId?)、LiveAnalysisFailed(context, code, message, providerId?)、StopLive
  - 模式：EnterDialogueMode、ExitDialogueMode、SetDirectorModeEnabled(enabled)
- `PhaseReducer`：纯函数 `reduce(state,event,context) -> DirectorTransition(state,effects,accepted)`。
  - `DirectorContext(plan, coverage)`；`DirectorEffect`：StopCapture、SavePlanSnapshot、MarkShotSkipped、RecomputeCoverage、RequestCandidates、StartCapture、ResolveNextShot。
  - 正常路径：PLANNING→SCOUTING→POSITIONING→READY_TO_CAPTURE→CAPTURING→REVIEWING→SHOT_COMPLETED→NEXT_SHOT→PROJECT_REVIEW→COMPLETED；PAUSED 可暂停任意非 CAPTURING 状态。
  - Live 分析分支只更新 live 字段，不自动改 shot/phase。`LiveAnalysisStarted/Succeeded/Failed` 会校验 projectId/planVersion/sceneId/shotId/context/frameId；过期结果直接忽略（不改状态）。
  - `SwitchLiveShot`：仅 POSITIONING/READY_TO_CAPTURE 可切；清空 live 分析/来源/结果帧并重置模式（保留导演模式用户偏好，对话中保持对话）。
  - `NextShotResolved`：进入下一镜头时清空上一镜头的 live 状态。
  - `FinishProject`：校验 coverage 的 projectId/planVersion 与 `missingRequiredShotIds.isEmpty()`。
  - `EnterDialogueMode` 允许在 PLANNING 或 live 阶段；`ExitDialogueMode` 依据 `directorModeEnabled` 回到 DIRECTING/OBSERVING。
  - `SetDirectorModeEnabled(true)`：`directingMode=DIRECTING`；`false`：若在对话中保持 DIALOGUE，否则 OBSERVING。
- `DirectorEngine`：
  - 持 `MutableStateFlow<DirectorState>`，所有事件串行进入 reducer；副作用通过 `effectHandler`（默认空）异步执行。
  - `bindPlan(project)`、`bindCoverage(report)`；`onEvent(event)`；`startLive()`（重置为干净状态并走 PlanConfirmed → Use2D 进入 POSITIONING/CAMERA_2D）；`switchLiveShot`、`stopLive`、`enterDialogueMode`、`exitDialogueMode`、`setDirectorModeEnabled`。
  - 实现 `LiveAnalysisSink`（Coordinator 回调 → reducer 事件）。

---

## 6. 底部双入口交互状态机

文件：`domain/interaction/InputInteraction.kt`
- `InputChannel { NONE, TEXT, VOICE }`
- `InputInteractionState { COLLAPSED, TEXT_EXPANDED, VOICE_EXPANDED, VOICE_LISTENING, VOICE_PROCESSING, AI_RESPONDING }`
- `InputInteraction(state, channel)`
- `InputInteractionEvent { OPEN_TEXT, OPEN_VOICE, COLLAPSE, VOICE_SPEECH_START, VOICE_SPEECH_END, VOICE_RECOGNIZED, TEXT_SUBMITTED, AI_RESPONSE_STARTED, RESPONSE_FINISHED, INTERRUPT }`

关键转移：
| 当前 | 事件 | 结果 |
|---|---|---|
| 任意 | OPEN_TEXT | TEXT_EXPANDED / TEXT |
| 任意 | OPEN_VOICE | VOICE_EXPANDED / VOICE |
| 任意 | COLLAPSE | COLLAPSED / NONE |
| VOICE_EXPANDED/LISTENING/AI_RESPONDING(voice) | VOICE_SPEECH_START | VOICE_LISTENING / VOICE |
| VOICE_LISTENING | VOICE_SPEECH_END | VOICE_PROCESSING / VOICE |
| VOICE_PROCESSING/LISTENING | VOICE_RECOGNIZED | AI_RESPONDING / VOICE |
| TEXT_EXPANDED/AI_RESPONDING(text) | TEXT_SUBMITTED | AI_RESPONDING / TEXT |
| VOICE_EXPANDED/LISTENING/PROCESSING | AI_RESPONSE_STARTED | AI_RESPONDING / VOICE |
| AI_RESPONDING / VOICE_PROCESSING | RESPONSE_FINISHED | TEXT_EXPANDED 或 VOICE_EXPANDED（按 channel） |
| AI_RESPONDING + INTERRUPT | TEXT_EXPANDED 或 VOICE_LISTENING |

交互规则：
- 底部 COLLAPSED 时左侧“文字输入”、右侧“语音交流”各 50% 宽度，同高 56dp。
- 文字面板：多行输入框（2–4 行）、发送、语音切换、收起；发送中继续发送可打断；键盘 `adjustResize + imePadding`，顶部 HUD 保持可见。
- 语音面板：麦克风状态、`AudioWaveform` 动态波形、识别/回答状态、文字/关闭入口；关闭停止采集与播报。
- 文字与语音共用同一 `dialogueHistory / dialogueTurns`；切换渠道不清空上下文。
- 输入交互状态与 `DirectingMode` 工作模式独立；打开任一输入渠道在未开启导演模式时进入 DIALOGUE；导演模式开启时保持 DIRECTING。
- 导演模式开启且交互栏 COLLAPSED 时自动展开语音渠道（可手动关闭）；仅在语音渠道空闲且出现新的有效建议时进行简短主动 TTS 播报（同建议去重、15 秒最小间隔、低置信度/UNABLE 跳过）。
- 未接真实 ASR 时原型按钮：“模拟说话（原型）”“说完了”“打断并再说（原型）”，用 1.2s 聆听 / 0.6s 识别 + 现有对话 Provider + TTS 驱动完整状态演示。

---

## 7. Live AI 流水线

### 帧源
- `LiveFrameSource.frames(): Flow<LiveFrame>`；`LiveFrame(frameId, timestampMs, jpeg, sourceWidth, sourceHeight)`
- `platform/media/VideoFileFrameSource`：合成/本地视频每 1s 抽 JPEG（`intervalMs=1000`, `realtime=true`）
- `platform/camera/CameraXController` 的 `frames`：真实相机 `ImageAnalysis` 每 1s 将 YUV_420_888 → NV21 → JPEG 发射（`KEEP_ONLY_LATEST`）
- 相机权限拒绝时自动使用 `VideoFileFrameSource` 合成素材 `assets/live_demo/demo_stage.mp4`。

### 本地快速感知（G1.2）
- `LocalFrameAnalyzer`（纯 Kotlin，输入灰度数组）：亮度、对比度、清晰度（平均 |Laplacian|/32）、帧间变化分、`cameraStable`（变化 <0.03）
- `JpegFrameMetricsExtractor`：JPEG 采样解码到 ≤96px → 灰度 → Analyzer
- HUD 显示 `本地感知：亮度偏暗/正常/偏亮 · 清晰度可能模糊/清晰 · 画面稳定/有变化`
- 摘要写入 `LiveShotContext.localMetricsSummary` 并进入 Provider prompt（标注为粗略估计）

### 分析协议 `LiveAnalysis`（schemaVersion 1.0）
```kotlin
data class LiveAnalysis(
    val schemaVersion: String = "1.0",
    val analysisStatus: AnalysisStatus, // OK/PARTIAL/LOW_CONFIDENCE/UNABLE
    val sceneDescription: String,
    val subjects: List<ObservedSubject>, // planSubjectId?/label/description/approximateBox/confidence
    val spatialRelations: List<SpatialRelation>,
    val currentFrameAnalysis: CurrentFrameAnalysis, // summary/compositionIssues/lightingIssues/clarityIssues/notes
    val shotGoalMatch: ShotGoalMatch, // status MATCH/PARTIAL/MISMATCH/UNKNOWN, score, matched, missing
    val directorDecision: DirectorDecision, // action, instruction, reason, priority
    val nextShotSuggestion: NextShotSuggestion?,
    val confidence: Float,
    val anomalies: List<AnalysisAnomaly> // code/message/severity
)
```
- `LiveAnalysisParser`：提取 JSON（支持 markdown fence），严格校验 schemaVersion 1.x、confidence/score 0..1、box 0..1 且 left<right/top<bottom、必填文本非空、枚举合法。
- 未知枚举/非法 JSON → `LiveAnalysisParseException` → Provider `INVALID_RESPONSE`。

### 上下文 `LiveShotContext`
包含：projectId/planVersion/sceneId/shotId/shotTitle/shotType/angle/targetSubjectIds/requirements/frameId/frameTimestampMs，以及完整项目场景镜头约束：
`projectTitle/projectBrief/projectGoal/projectStyle/targetDurationSec/sceneTitle/sceneDescription/shotPurpose/actionDescription/targetSubjectNames/framing(FramingSpec)/durationRange/acceptanceNotes/localMetricsSummary`。
- 构建位置：`LiveViewModel.buildLiveContext()` 从真实 Project/Scene/Shot + 当前帧 + 本地指标填充。
- Provider prompt 会将任务/目标/style/场景/Shot 约束/framing/duration/acceptance/localMetrics 全部带入。

### Provider
接口：`LiveAnalysisProvider { val id; suspend fun analyze(LiveAnalysisRequest): ProviderOutcome }`
- `MockLiveAnalysisProvider`：确定性离线结果，id `mock`，明确标注“离线模拟”、anomaly `MOCK_PROVIDER`，建议 `微调构图`。
- `OpenAiCompatibleLiveProvider`：POST `{baseUrl}/chat/completions`，默认 `https://api.deepseek.com` + `deepseek-flash`，支持 OpenAI 多模态 `image_url` data URL；解析 `choices[0].message.content`；`max_tokens=8192`；错误映射：AUTH(401/403)/RATE_LIMIT(429)/SERVER(5xx/4xx)/TIMEOUT/NETWORK/INVALID_RESPONSE/NOT_CONFIGURED。
- `LiveSettingsStore`（`PrefsLiveSettingsStore`）：SharedPreferences 存 `base_url/model/api_key/use_mock`；Key 不回显明文/不写日志/不入库；无 Key 或 useMock 自动走 Mock；设置入口仅 `BuildConfig.DEBUG` 显示。

### 单请求调度 `LiveAnalysisCoordinator`
- 参数：默认 `minRequestIntervalMs=1000`, `requestTimeoutMs=20000`, `ioDispatcher=Dispatchers.IO`，可注入 clock/scope。
- 约束：同一时间最多 1 个在途；请求间隔 ≥1s；在途期间只保留最新待处理帧；镜头/计划变化 `onContextChanged()` 取消在途并清空 pending；generation token 丢弃旧结果；超时→TIMEOUT Failure；异常→UNKNOWN；关闭→取消全部。
- 回调 `LiveAnalysisSink.onLiveAnalysisStarted/Succeeded/Failed(context, ..., providerId)`；Engine 将 providerId/结果帧写入 state。

### 结果来源与帧对齐
- `DirectorState.liveAnalysisProviderId` 记录实际产出结果的 Provider；UI 用 `providerResultSourceLabel()` 显示“离线模拟（Mock，非真实 API）”或“真实 API · 模型名”。
- `liveResultContext` 记录分析结果对应的帧上下文；`LiveViewModel` 维护 30 帧缓存；`analysisFrame` 绑定结果帧；近似框只叠加在相匹配的帧；不一致时在“分析状态/详情”显示分析帧缩略图和 frameId 提示。
- 失败/保留上一有效结果时，来源和结果帧不随设置切换而漂移。

---

## 8. 对话与语音

### 意图路由 `DialogueIntentRouter`
本地确定性解析：
- 开启导演模式（开启/打开/启动/进入 + 导演模式；含“不要/关闭/退出/停止/取消”则关闭）
- 关闭导演模式
- 下一个镜头 / 上一个镜头 / 这个拍好了（SHOT_DONE）
- 其他 → UNKNOWN 交给对话 Provider

### 对话 Provider
- `DialogueRequest(project, sceneTitle, shot, latestAnalysis, localMetricsSummary, history, userText)`
- `DialogueOutcome.Success(reply) / Failure(code, message)`，`DialogueErrorCode` 与 Live 类似。
- `MockDialogueProvider`：离线短回复（≤约 20 字），如“建议：微调构图”“收到，继续微调。”“告诉我你想拍什么。”。
- `OpenAiCompatibleDialogueProvider`：OpenAI 兼容文本 chat，带项目/镜头/分析/本地指标/最近 10 条历史；prompt 强制一句短句（≤25 字，只给一个动作）；返回截断第一句且 ≤60 字；错误映射同上。
- 对话历史 `dialogueHistory` 最多保留 60 轮，UI 不铺开聊天墙。

### 语音输出
- `VoiceOutput { speak(text, onDone); stop(); release() }`
- `AndroidTtsVoiceOutput`：系统 TTS，中文优先（失败回退默认语言），`UtteranceProgressListener` 回调 onDone/onError，`QUEUE_FLUSH` 打断前一条；manifest 配置 `TTS_SERVICE` queries；日志 tag `SceneCueTts`。
- `LiveViewModel.speakReply(text)` 维护 `playbackToken` 与超时兜底（2s + 150ms/字，最多 20s），播放完成/超时触发 `RESPONSE_FINISHED`，按 channel 回到 TEXT_EXPANDED / VOICE_EXPANDED；新请求/关闭/切换会递增 token 并 `voiceOutput.stop()`，旧回调被丢弃。

### 语音输入（预留，未接真实 ASR）
- `SpeechInput { val isAvailable; suspend fun listen(): SpeechInputResult }`；当前 `UnavailableSpeechInput`（isAvailable=false，返回 Unavailable）。
- 设计契约：未来接本地 VAD + 云端/离线 ASR；只在会话开启且检测到语音片段时上传；权限失败不能影响文字输入；VAD/ASR 接入后替换“模拟说话（原型）”入口即可，状态机不变。
- 当前设备无系统 `RecognitionService`/`RECOGNIZE_SPEECH`，仅系统 TTS 可用；语音通道为原型模拟（模拟说话 → 聆听 → 识别中 → AI 回答 → 等待下一句 / 打断）。模拟语句：无项目时“拍一段 30 秒校园演出短片”，有项目时“现在画面怎么样”。

---

## 9. G1.4 CameraX 拍摄闭环

### CameraXController（`platform/camera/CameraXController.kt`）
- `attach(lifecycleOwner, previewView, onReady)`：`ProcessCameraProvider` 绑定 `Preview`（PreviewView surfaceProvider）+ `VideoCapture<Recorder>` + `ImageAnalysis(KEEP_ONLY_LATEST)`；默认后置摄像头；成功 `isReady=true`，日志 `SceneCueCamera: camera ready`。
- 分析帧：`analyzeFrame(ImageProxy)` 每 1000ms 将 YUV 转 NV21 → `YuvImage.compressToJpeg(75)` → `LiveFrame` 发射到 `MutableSharedFlow(extraBufferCapacity=1)`；`frames` 供 `LiveViewModel.collectFrames()` 使用。
- 录制：`Recorder` Quality.HD（fallback SD）；`VideoCapture.output.prepareRecording(context, FileOutputOptions(file))`；有 `RECORD_AUDIO` 权限且 withAudio=true 时 `.withAudioEnabled()`；`start(mainExecutor, Consumer<VideoRecordEvent>)` 监听 `VideoRecordEvent.Finalize`：`hasError()` 判定成功/失败。
- `stopRecording()` 调用 `recording.stop()`；`detach()` 解绑并释放。

### 权限
- Manifest：`INTERNET`、`CAMERA`、`RECORD_AUDIO`；TTS queries。
- `LiveScreen` 启动时通过 `rememberLauncherForActivityResult(RequestMultiplePermissions)` 请求 CAMERA + RECORD_AUDIO。
- 相机权限拒绝：`cameraReady=false`，UI 显示视频模拟画面提示“未授权相机：使用视频模拟”，文字输入/对话/计划正常；分析自动使用 `VideoFileFrameSource`。
- 音频权限拒绝：相机与录像仍可用，Take `hasAudio=false`（无声降级）。

### 拍摄与 Take 生命周期（`LiveViewModel`）
1. `startCapture()`：检查 project/cameraReady/phase；若交互面板展开先 `collapseInput()`；POSITIONING 时先发 `TargetReached("camera-2d")`，再 `StartCapture`；phase 必须到 CAPTURING；输出文件 `files/projects/{projectId}/media/{takeId}.mp4`；启动 CameraX 录制；状态 `captureRecording=true`、`recordingStartedAtMs`。
2. 录制中 HUD：模式行显示 `● REC mm:ss`；快门变红色方形“停止”。
3. `stopCapture()` → `CameraXController.stopRecording()` → Finalize 回调 → 创建 `Take(status=PENDING_REVIEW, capture=CaptureMeta(cameraMode=CAMERA_2D, hasAudio, startMonotonicNs, endMonotonicNs), durationMs, assetUri="projects/{projectId}/media/{takeId}.mp4")` → `store.saveTake` → `engine.bindCoverage` → `engine.onEvent(CaptureCompleted(takeId))` → phase REVIEWING → 设置 `reviewTake/reviewVideoPath`。
4. 审核面板 `TakeReviewPanel`：`VideoView` 循环播放 + 时长/音频标记；按钮：
   - 接受 → take.status=ACCEPTED，保存，重算 coverage，`TakeAccepted` → phase SHOT_COMPLETED → 若缺失必需为空则 `AllRequiredShotsDone` → PROJECT_REVIEW；否则取 coverage.missingRequiredShotIds.first()，`coordinator.onContextChanged()`，`NextShotResolved(sceneId, shotId)` → POSITIONING（清空上一镜头 live 分析）并进入下一镜头。
   - 重拍 → take.status=NEEDS_RETAKE，`RetakeRequested` → POSITIONING。
   - 拒绝 → take.status=REJECTED，`TakeRejected` → POSITIONING。
5. `finishProject()`：`FinishProject`（需 coverage 绑定且缺失必需为空）→ COMPLETED；项目状态更新为 COMPLETED 并 `saveSnapshot`。
6. 失败：录制 Finalize 错误或保存异常 → `CaptureFailed(reason)` → 按 reducer 回到 READY_TO_CAPTURE/POSITIONING，`captureError` 显示一行。

### 覆盖与恢复
- `CoverageCalculator.compute(project, takes, overrides, generatedAt)`：纯函数，统计每个 Shot 状态/必需与可选覆盖数/缺失必需 ID/staleTakeIds；存在 accepted → COVERED；否则 skipped/pending/needs_retake/stale/未开始。
- UI：镜头 chip 追加覆盖状态（未开始/拍摄中/待审核/已覆盖/需重拍/已跳过）；“计划/详情”新增 `CoverageSummaryCard`；`PROJECT_REVIEW` 显示“必需镜头覆盖 x/y · 可选 x/y”+“完成项目”；`COMPLETED` 显示“项目已完成”。
- 恢复：`LiveViewModel.init` 调 `store.loadLatestProject()` → 加载 Takes/Overrides → 计算 coverage → `engine.bindPlan/bindCoverage/startLive()` → 若缺失必需首个镜头存在且不是当前则 `engine.switchLiveShot()` → 更新 UI（project/shots/tasks/takes/coverage/当前镜头）→ `startAnalysis()`；相机 ready 后自动把帧源从合成视频切换到真实相机。

---

## 10. 前端 UI 结构

入口：`MainActivity` → `SceneCueRoot()` → 直接 `LiveScreen(viewModel)`（无项目管理首页）。
依赖注入：`SceneCueApp.container`（`projectStore`, `projectPlanService`, `liveSettingsStore`, `directorEngine`, `voiceOutput`, `speechInput`, `cameraController`, `createLiveProvider`, `createLiveCoordinator`, `createDialogueProvider`）。
`LiveViewModel` 通过手动 `Factory(context, container)` 创建。

`LiveScreen` 层级：
1. 背景：
   - 相机权限允许：`AndroidView(PreviewView)` + Canvas 三分线 + 分析近似框（`cameraReady=true`）；未 ready 时若已有 previewFrame 则显示合成帧，否则“正在启动相机…”。
   - 无相机权限：`FrameWithBoxes(previewFrame)`（合成视频模拟）或占位网格。
2. 渐变遮罩。
3. `LiveHud`：
   - 顶部：LIVE 状态点 + `SCENE 01 · SHOT 01` + 当前镜头标题；右上“计划/详情”（无项目时“计划”）+ debug“设置”。
   - 模式行：`ModeChip`（观察中/对话中/导演模式）+ `● REC mm:ss`（录制中）+ “开启/关闭导演模式”（有项目时）。
   - 状态行：`AI 正在分析当前画面…/场景已识别/分析异常/已停止/AI 正在观察场景`；`主体识别：...`；`本地感知：...`。
   - 底部区域（按优先级）：
     - 录制错误显示；hudNotice（3s 自动消失）
     - 若 `reviewTake != null`：`TakeReviewPanel`
     - 若 phase 为 `PROJECT_REVIEW/COMPLETED`：`ProjectReviewPanel`
     - 否则 `Crossfade(inputInteraction)`：
       - COLLAPSED：`AdviceBubble`（观察/场景观察/导演建议/对话/准备）+ 镜头要求或“还缺”行 + `ShutterButton`（拍摄/停止）+ `CollapsedInputBar`（文字输入 | 语音交流 50/50）
       - TEXT_EXPANDED / AI_RESPONDING(TEXT)：`TextInputPanel`（多行输入、发送、语音交流、收起；自动聚焦；显示上一句/正在回答/错误）
       - VOICE_* / AI_RESPONDING(VOICE)：`VoiceInputPanel`（状态标题/副标题、文字/关闭入口、麦克风已开启、离线模拟/真实 API、动态 `AudioWaveform`、识别/回答文本、错误、原型按钮“模拟说话”“说完了”“打断并再说”）
   - 键盘：Activity `adjustResize`，HUD `imePadding`；展开/收起动画 `Crossfade(tween 220ms) + animateContentSize`。
4. `DetailsSheet`（底部抽屉，输入栏 COLLAPSED 时打开）：
   - PlanCard、CoverageSummaryCard、ShotSelectorCard（带覆盖状态）、CurrentShotCard（完整约束：类型/机位/目标主体/目的/要求/时长/构图约束）、SimulationControlCard、AnalysisStatusCard（来源/帧对齐/分析帧缩略图/Mock 标注/低置信度）、`LiveAnalysisContent`（场景描述/主体/空间关系/当前画面分析/目标匹配/导演决策/下一步建议/置信度与异常）、TaskCard（重新规划，开发兜底）。
5. `LiveSettingsDialog`（仅 debug）：baseUrl/model/API Key（留空保持、掩码显示、可清除）、useMock 开关。
6. `BackHandler`：输入展开时先收起输入；详情抽屉打开时先关抽屉；系统返回退出时 `onCleared` 停止录制/分析/TTS/相机。

截图（`docs/screenshots/`）：
- `01_collapsed.png`：底部双入口收拢
- `02_text_expanded.png`：文字展开 + 键盘 Insets
- `03_text_responding.png`：文字回答
- `04_voice_expanded.png`：语音展开（上下文保留）
- `05_voice_listening.png`：语音聆听/动态波形
- `07_voice_responding.png`：AI 回答中
- `08_project_review.png`：项目审查 3/3 覆盖
- `09_project_completed.png`：项目已完成

---

## 11. 测试地图与验证记录

统一运行：`.\scripts\run-gradle.bat :app:testDebugUnitTest :app:assembleDebug`

| 测试类 | 数量 | 覆盖 |
|---|---:|---|
| SchemaSerializationTest | 5 | Data Schema 序列化/反序列化 |
| CoverageCalculatorTest | 10 | 覆盖派生/版本/stale/跳过/重拍 |
| JsonProjectStoreTest | 7 | 快照/Take/Override/原子读写/损坏失败/loadLatestProject |
| PhaseReducerTest | 14 | G0 状态机正常路径与边界 |
| ProjectPlanServiceTest | 3 | 模板计划 1 Scene+3 必需+1 可选 |
| LiveAnalysisTest | 9 | LiveAnalysis JSON 协议、解析严格校验、sanitize、Mock Provider |
| LiveAnalysisCoordinatorTest | 8 | 节流/单在途/最新帧合并/取消/超时/异常/providerId |
| LiveDirectorTest | 12 | live reducer、来源/结果帧上下文、用户控制三模式、engine |
| OpenAiCompatibleLiveProviderTest | 8 | 请求构造/多模态/上下文 prompt/401·429·500/超时/非法响应/缺 Key |
| LiveProviderLabelsTest | 3 | 离线/真实/未知来源标签 |
| LocalFrameAnalyzerTest | 6 | 亮度/对比度/清晰度/变化/稳定/重置/摘要 |
| DialogueIntentRouterTest | 3 | 导演模式/切镜头/拍好了指令路由 |
| MockDialogueProviderTest | 3 | 离线短上下文回复 |
| OpenAiCompatibleDialogueProviderTest | 3 | 上下文+历史注入/错误/缺 Key |
| InputInteractionReducerTest | 8 | 底部双入口六状态与渠道切换/打断 |
| RealApiSmokeTest | 1（默认 skipped） | 环境变量门禁真实 DeepSeek 冒烟 |
| **合计** | **103（102 常规 + 1 skipped）** | |

历史验证摘要（PLV110 / Android 16）：
- G1 主链路：生成计划、Mock 结果、帧对齐/切镜头/来源不漂移、NETWORK 错误显示且模拟继续、返回停止、20s 自然结束。
- G1.1：相机界面默认观察、用户开启/关闭导演模式、对话三态、计划/详情抽屉与切镜头。
- G1.2：本地感知行、场景观察摘要；真实 `deepseek-flash` UI 端到端调用成功（来源“真实 API · deepseek-flash”，合成画面识别完整），验证后清除 Key。
- G1.3：对话核心/TTS、底部双入口、键盘 Insets、状态切换、共享上下文、模拟语音/打断、动态波形。
- G1.4：CameraX `camera ready`；录制 9.8s 含音频 MP4；Take 审核；3/3 必需覆盖 → 完成项目；接受 1 Take 后 force-stop 重启恢复项目并定位到缺失镜头；无 FATAL/AndroidRuntime。
- 注：连续 CameraX + 真实 DeepSeek 的 3 分钟稳定性与录像并发验证尚未完成，详见 `docs/SceneCue_ROADMAP_AND_G1.4_REVIEW_PLAN.md`。

---

## 12. 已知限制与后续路线

### 限制
- 语音输入只有原型模拟，没有真实录音/ASR/本地 VAD；系统无 `RecognitionService`。`SpeechInput` 仅为接口预留。
- 没有 ARCore 3D 模式/空间探针/机位规划/位姿 sidecar；目前只有 2D CameraX。
- 只有最近项目自动恢复；没有多项目列表管理 UI。
- 项目路径含中文，必须用 `scripts/run-gradle.bat`（subst）跑单测。
- `deepseek-flash` 推理较慢（约 9s 冒烟），视觉分析按单请求 1s 节流且实际受模型延迟限制；语音/对话与视觉是独立 Provider。
- Take 播放使用平台 `VideoView`；未生成缩略图/转码/剪辑导出。
- 相机权限被拒时只能视频模拟，不能拍摄；需用户重新授权。
- `RealApiSmokeTest` 需 `DEEPSEEK_API_KEY`，尚未在 release 策略中接正式后端。
- 正式发布前不得在 APK 内置长期 DeepSeek Key；当前 debug SharedPreferences 仅测试用。

### 推荐下一步
1. 先完成 G1.4 真机验收复核（连续 CameraX + DeepSeek、录像并发、语音原型对齐、ASR 可行性），见路线图文档。
2. **真实 ASR（G1.5）**：接云端 `/audio/transcriptions`（需 baseUrl/model/key）或离线 ASR；本地 VAD 仅在检测到语音片段时上传；替换原型“模拟说话”按钮，保持 `InputInteractionState` 与 `SpeechInput` 接口不变；支持 barge-in 打断。
3. **G1.6 拍摄意图/导演能力增强**：自然语言生成/修改拍摄目标，AI 规划多个 Shot，导演模式持续跟踪当前 Shot。
4. **G2/G3 ARCore 空间能力**：P0 真机证据复核 → 空间探针（位姿/深度/点云/地面/障碍/未知）→ 简化候选机位 → 移动指导 → 空间导演。
5. **多项目/素材管理**：项目列表、重命名/归档、Take 回放/删除、覆盖看板、导出摘要。

---

## 13. 给其他 AI 的协作规则

1. **先读约束**：保持 `domain/` 纯 Kotlin 边界；不要直接让 UI 操作 CameraX/存储；所有流程变化走 `DirectorEngine/PhaseReducer` 与 `InputInteractionReducer`。
2. **不要破坏基线**：修改后必须跑 `scripts/run-gradle.bat :app:testDebugUnitTest :app:assembleDebug`，保持现有 103 测试（102 常规通过 + 1 skipped）不回归；新增逻辑补单测。
3. **不要在仓库写入 Key/真实图片/日志**：`local.properties`、`.env`、SharedPreferences Key 均不入库；测试 Key 仅 debug UI 输入，不写日志。
4. **不要引入未验证服务**：真实 ASR/其他模型先通过 Provider 接口 + Mock/单测验证，再替换原型入口。
5. **真机验证**：改动 CameraX/录制/权限/Insets 时必须在真机或模拟器验证并记录设备/步骤/日志；不要只凭编译通过宣称完成。
6. **当前权威路径**：仅使用 `C:\Users\FISHROSE\Desktop\硅\SceneCue`；旧 `Desktop\SceneCue` 已不存在。后续所有操作以当前 Git 仓库和实际路径为准。
7. **提交规范**：一个任务一个 commit，先看 `git status`/`git diff`，提交信息用 `G1.x: ...` 风格；不要提交构建产物。

---

## 14. 压缩版上下文 Prompt（可直接发给其他 AI）

```text
项目：SceneCue Android AI 摄影导演，Kotlin 1.9.24 + Compose + CameraX 1.3.4 + OkHttp + kotlinx.serialization；
路径 C:\Users\FISHROSE\Desktop\硅\SceneCue，versionName 0.3-g1.4，commit 2ef2395，103 tests（102常规通过+1 skipped）。
架构：domain 纯 Kotlin（model/plan/asset/engine/live/interaction/perception/dialogue/voice），
data/（local/live/dialogue），platform/（camera/media/voice），ui/live（LiveScreen/LiveViewModel）。
核心状态机：
- DirectorEngine/PhaseReducer：DirectorPhase PLANNING→SCOUTING→POSITIONING→READY_TO_CAPTURE→CAPTURING→REVIEWING→SHOT_COMPLETED→NEXT_SHOT→PROJECT_REVIEW→COMPLETED；DirectingMode OBSERVING/DIALOGUE/DIRECTING（导演模式用户开启）；Analysis 结果不自动切阶段/镜头。
- 底部交互 InputInteractionState：COLLAPSED/TEXT_EXPANDED/VOICE_EXPANDED/VOICE_LISTENING/VOICE_PROCESSING/AI_RESPONDING；InputChannel NONE/TEXT/VOICE；文字/语音共享 dialogueHistory，切换不清空；AI 回答可打断；关闭语音停止采集。
实时链路：LiveFrameSource（VideoFileFrameSource 合成1fps / CameraXController ImageAnalysis 1fps JPEG）→ LiveAnalysisCoordinator（单请求在途、1s节流、最新帧合并、20s超时、旧结果丢弃）→ Mock/OpenAiCompatibleLiveProvider（默认 https://api.deepseek.com deepseek-flash，max_tokens=8192）→ LiveAnalysisParser → PhaseReducer live 分支；LiveShotContext 带项目任务/goal/场景/完整 Shot 约束(framing/duration/requirements/acceptanceNotes)/localMetricsSummary。
G1.4：CameraX PreviewView 真实取景 + VideoCapture withAudio（权限拒绝无声降级/相机拒绝回退合成视频）；快门由用户触发录制→Take(JsonProjectStore+mp4)→TakeReviewPanel 接受/重拍/拒绝→CoverageCalculator→3/3必需→PROJECT_REVIEW→FinishProject→COMPLETED；启动 loadLatestProject 恢复进度。
语音：AndroidTtsVoiceOutput 系统TTS+完成回调；真实ASR未接（SpeechInput/本地VAD接口预留，当前原型“模拟说话”驱动状态机）。
已知限制：无 ARCore 空间机位/探针；中文路径必须用 scripts/run-gradle.bat（subst）跑测试；不要提交 Key/图片；连续 CameraX + 真实 DeepSeek 3 分钟稳定性与录像并发验证尚未完成；改动后保持 103 测试基线通过并真机验证。
```
