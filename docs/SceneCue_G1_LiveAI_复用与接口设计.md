# SceneCue G1：Live AI 导演能力——复用方案与接口设计

**状态：** 已确认并实施 Phase 1–4（Mock/单测/构建已通过；Phase 5 真实 API 冒烟待测试 Key）  
**日期：** 2026-12-15  
**对应工程：** `C:\Users\FISHROSE\Desktop\硅\SceneCue`（G0 基线 + G1 Live AI Phase 1–4，69 个单测通过）  
**依据：** 用户 G1 需求、[总体方案 v3](<./SceneCue_通用AI影像导演_总体方案_v3.md>)、[G0 工程启动规范](<./SceneCue_G0_工程启动规范.md>)、[Data Schema v1](<./SceneCue_Data_Schema_v1.md>)

---

## 1. 现有工程检查结论

当前工程已有：

| 已有能力 | 位置 | G1 中如何使用 |
|---|---|---|
| Project/Scene/Shot/Take/ShotOverride/Coverage 数据模型与枚举 | `domain/model` | 直接复用；作为 Live 请求上下文和 UI 展示的真实数据来源 |
| 计划生成接口 `ProjectPlanService` 与模板实现 | `domain/plan` | 输入任务后生成 G1 测试计划（1 Scene、3 必需 + 1 可选 Shot） |
| `ProjectStore`/`JsonProjectStore` | `data/local` | 保存/读取计划快照；Live 任务使用现有项目 |
| `CoverageCalculator` | `domain/asset` | 保留；G1 可展示 Shot/覆盖状态，但不依赖它做 Live 分析 |
| `DirectorState/Event/Effect/PhaseReducer/DirectorContext` | `domain/engine` | 复用阶段状态机；**只做加法扩展**以承载 Live 分析和镜头切换 |
| `SceneCueJson` | `data/local` | 复用 JSON 配置；AI 协议独立 schemaVersion |
| Compose 主题、MainActivity、AppContainer | `ui`/根部 | 复用；增加 Live 页面、ViewModel、Provider 依赖装配 |

当前没有：

- `DirectorEngine` 的具体实现；
- AI Provider、抽帧、请求调度、Live 分析模型；
- 任何相机/AR 代码（P0 工程独立，未改）；
- 真实 API Key 配置界面。

**G1 的明确边界：** 本轮只做“视频模拟 → 多模态 API → 结构化分析 → 导演决策/建议展示”。不做 CameraX 实时采集、AR 机位、精确移动、拍摄保存和覆盖闭环。`LiveFrameSource` 接口会为后续 CameraX 留好，但 G1 的实现只有视频源。

---

## 2. 总体数据流

```text
输入任务文本
  → ProjectPlanService.createPlan()
  → ProjectStore 保存计划快照
  → DirectorEngine.bindPlan(project)
  → DirectorEngine.startLive()（复用 PhaseReducer 进入 2D 实时指导阶段）

视频素材（assets/本地文件）
  → VideoFileFrameSource（每 1 秒抽一帧）
  → LiveAnalysisCoordinator
       单请求在途 / 节流 / 最新帧合并 / 超时取消
  → LiveAnalysisProvider
       ├─ OpenAiCompatibleLiveProvider（真实 API）
       └─ MockLiveAnalysisProvider（离线测试，明确标注）
  → LiveAnalysis（严格按 JSON schema 解析/校验）
  → DirectorEngine.submitLiveAnalysisSuccess/Failure(context, result)
  → PhaseReducer（验证 projectId/planVersion/sceneId/shotId/timestamp）
  → StateFlow<DirectorState>
  → LiveViewModel / LiveScreen
```

**关键原则：**

- UI 不直接调用 Provider，不直接修改 `DirectorState`。
- Provider 结果不能改变当前镜头、切换镜头或重排计划；它只能作为当前上下文的“分析结果”，由 `DirectorEngine` 决定是否接受。
- 镜头切换由用户触发 `SwitchLiveShot` 事件；切换后旧请求的返回结果必须被丢弃。
- 不把 AI 的文本或近似框当作精确几何/米制测量结果。

---

## 3. 模块复用与改动边界

### 3.1 原样保留

- `domain/model/*`（Data Schema v1、Project/Scene/Shot/Take/Coverage/枚举）
- `data/local/ProjectStore`、`JsonProjectStore`、`SceneCueJson`
- `domain/asset/CoverageCalculator`
- `domain/plan/ProjectPlanService`、`TemplateProjectPlanService`
- `domain/engine/DirectorContext`
- 现有 37 个单元测试

### 3.2 只做加法扩展

- `DirectorState` 增加 Live 运行时字段（默认值，不影响既有构造/测试）；
- `DirectorEvent` 增加 Live 相关事件；
- `PhaseReducer` 增加对应的新分支，**不改已有事件分支和已有状态转移**；
- `DirectorEffect` 如需要，只增加新效果，不改已有含义。

### 3.3 新增模块

```text
domain/live/
  LiveAnalysisModels.kt        # 稳定 JSON 协议 + 枚举
  LiveAnalysisContext.kt       # projectId/planVersion/sceneId/shotId/frameId...
  LiveAnalysisProvider.kt      # AI Provider 抽象 + 结果/错误
  LiveFrameSource.kt           # 帧源抽象 + LiveFrame
  LiveAnalysisCoordinator.kt   # 单请求/节流/取消/stale 防线的纯逻辑

domain/engine/
  DirectorEngine.kt            # 状态持有 + reducer 调度 + 副作用执行

data/live/
  OpenAiCompatibleLiveProvider.kt  # OpenAI 兼容图像理解 API（默认 DeepSeek）
  MockLiveAnalysisProvider.kt      # 离线测试 Provider（明确标记）
  LiveSettingsStore.kt             # 测试 Key/模型/是否 mock 的本地设置（仅 debug 使用）

platform/media/
  VideoFileFrameSource.kt      # MediaMetadataRetriever / MediaCodec 抽帧

ui/live/
  LiveScreen.kt
  LiveViewModel.kt
  LiveUiState.kt
  LiveSettingsDialog.kt
```

另外：

- `AppContainer` 增加 Provider、Coordinator、DirectorEngine、Settings 的装配；
- `SceneCueRoot` 增加“开始 Live 导演”入口；
- `app/build.gradle.kts` 新增 `OkHttp`（真实 API），测试新增 `MockWebServer`；
- `AndroidManifest.xml` 已有 `INTERNET`；G1 视频模拟**不需要**相机权限；
- 不修改 P0 工程；
- 不修改 Data Schema v1（Live 分析是运行时 DTO，不写入现有计划/素材协议；若后续要持久化分析结果，另立 schema v1.1）。

---

## 4. 稳定 AI 协议（LiveAnalysis）

### 4.1 设计约束

- 必须包含用户要求的：场景描述、主体识别、空间关系、当前画面分析、镜头目标匹配、导演决策、下一步建议、置信度、异常状态；
- 字段稳定、可版本化；模型只能输出这个协议，应用侧进行严格解析和校验；
- “空间关系”只用定性/近似描述；`approximateBox` 是画面内的归一化近似框，不是 3D 坐标；不允许米制距离/机位坐标；
- `analysisStatus` 表达模型对本次分析的自评状态；网络/超时/401/429 等传输错误不走这个字段，而是 Provider 失败和 `DirectorEngine` 的 Live 错误状态；
- 每次请求带上下文，响应由应用侧绑定 context，**不信任模型回传的 ID**。

### 4.2 Kotlin 模型（建议）

```kotlin
@Serializable
data class LiveAnalysis(
    val schemaVersion: String = "1.0",
    val analysisStatus: AnalysisStatus = AnalysisStatus.OK,
    val sceneDescription: String,
    val subjects: List<ObservedSubject> = emptyList(),
    val spatialRelations: List<SpatialRelation> = emptyList(),
    val currentFrameAnalysis: CurrentFrameAnalysis,
    val shotGoalMatch: ShotGoalMatch,
    val directorDecision: DirectorDecision,
    val nextShotSuggestion: NextShotSuggestion? = null,
    val confidence: Float,
    val anomalies: List<AnalysisAnomaly> = emptyList()
)

@Serializable
data class ObservedSubject(
    val planSubjectId: String? = null, // 仅当对应 Project.subjects 时可填
    val label: String,
    val description: String? = null,
    val approximateBox: NormalizedBox? = null, // 0..1，近似画面框
    val confidence: Float? = null
)

@Serializable
data class NormalizedBox(
    val left: Float, val top: Float, val right: Float, val bottom: Float
)

@Serializable
data class SpatialRelation(
    val subjectRefs: List<String> = emptyList(),
    val relation: String,          // 例如 left_of / behind / occluded_by / near
    val description: String,
    val confidence: Float? = null
)

@Serializable
data class CurrentFrameAnalysis(
    val summary: String,
    val compositionIssues: List<String> = emptyList(),
    val lightingIssues: List<String> = emptyList(),
    val clarityIssues: List<String> = emptyList(),
    val notes: String? = null
)

@Serializable
data class ShotGoalMatch(
    val status: GoalMatchStatus,
    val score: Float? = null,      // 0..1 启发式评分，不是几何测量
    val matched: List<String> = emptyList(),
    val missing: List<String> = emptyList()
)

@Serializable
data class DirectorDecision(
    val action: DirectorAction,
    val instruction: String,
    val reason: String,
    val priority: Float = 0.5f
)

@Serializable
data class NextShotSuggestion(
    val suggestedShotId: String? = null, // 仅作建议；不由 API 自动切换
    val title: String,
    val reason: String? = null
)

@Serializable
data class AnalysisAnomaly(
    val code: String,
    val message: String,
    val severity: AnomalySeverity = AnomalySeverity.WARNING
)

enum class AnalysisStatus { OK, PARTIAL, LOW_CONFIDENCE, UNABLE }
enum class GoalMatchStatus { MATCH, PARTIAL, MISMATCH, UNKNOWN }
enum class DirectorAction {
    KEEP_FRAMING, ADJUST_FRAMING, MOVE_CAMERA, WAIT, SHOOT_NOW, RETRY, ASK_USER, NONE
}
enum class AnomalySeverity { INFO, WARNING, ERROR }
```

**字段含义：**

| 用户要求 | 协议字段 |
|---|---|
| 场景描述 | `sceneDescription` |
| 主体识别 | `subjects[]`（可带 `planSubjectId`、label、description、近似框） |
| 空间关系 | `spatialRelations[]`（定性关系，非精确测量） |
| 当前画面分析 | `currentFrameAnalysis`（总结、构图/曝光/清晰问题） |
| 镜头目标匹配 | `shotGoalMatch`（MATCH/PARTIAL/MISMATCH/UNKNOWN + 匹配/缺失项） |
| 导演决策 | `directorDecision`（动作类型、指令、理由、优先级） |
| 下一步建议 | `nextShotSuggestion`（可空；建议镜头 ID + 说明） |
| 置信度与异常 | `confidence`、`analysisStatus`、`anomalies[]` |

### 4.3 示例 JSON

```json
{
  "schemaVersion": "1.0",
  "analysisStatus": "PARTIAL",
  "sceneDescription": "校园舞台侧拍，主唱在画面左侧，右侧留白较多",
  "subjects": [
    {
      "planSubjectId": "subject-singer",
      "label": "主唱",
      "description": "位于画面左侧，面朝右前方",
      "approximateBox": {"left": 0.08, "top": 0.18, "right": 0.42, "bottom": 0.84},
      "confidence": 0.82
    }
  ],
  "spatialRelations": [
    {
      "subjectRefs": ["subject-singer"],
      "relation": "left_of_center",
      "description": "主体偏向画面左侧，右侧空白较大",
      "confidence": 0.75
    }
  ],
  "currentFrameAnalysis": {
    "summary": "主体可辨认，但头顶空间不足，构图重心偏左",
    "compositionIssues": ["头顶空间不足", "主体偏左"],
    "lightingIssues": [],
    "clarityIssues": [],
    "notes": "舞台灯光较亮，主体面部细节一般"
  },
  "shotGoalMatch": {
    "status": "PARTIAL",
    "score": 0.58,
    "matched": ["主体入框", "中景景别"],
    "missing": ["头顶空间", "主体居中"]
  },
  "directorDecision": {
    "action": "ADJUST_FRAMING",
    "instruction": "略微抬高手机并向右移动半步，让主体更居中",
    "reason": "给头顶留出空间，同时把右侧留白缩回来",
    "priority": 0.78
  },
  "nextShotSuggestion": {
    "suggestedShotId": "shot-close",
    "title": "主唱特写",
    "reason": "当前中景建立后，补一个特写可以增强节奏"
  },
  "confidence": 0.73,
  "anomalies": [
    {"code": "HEADROOM_LOW", "message": "头顶空间不足", "severity": "WARNING"}
  ]
}
```

### 4.4 应用侧校验与仲裁规则

1. 解析失败 → `INVALID_RESPONSE`，不更新分析；保留上一有效结果并显示错误状态。
2. 上下文不匹配（旧镜头/旧计划版本/旧请求/旧时间戳）→ 丢弃；不更新 UI；`liveStatus` 不变或仅记录 discarded 计数（可做调试指标）。
3. `analysisStatus == UNABLE` 或 `confidence` 过低 → 可以展示为“分析不可用/低置信度”，不得当成有效决策；`DirectorEngine` 不自动切换阶段/镜头。
4. `directorDecision` 仅作为建议展示。G1 不自动执行 `MOVE_CAMERA`、`SHOOT_NOW` 等动作，也不根据它改变 PhaseReducer 阶段。
5. `nextShotSuggestion` 只展示；如果 `suggestedShotId` 匹配计划中的 Shot，UI 可以提供“切到这个镜头”按钮；点击后由用户触发 `SwitchLiveShot`，而不是 API 自动切换。
6. `planSubjectId` 必须匹配 `Project.subjects`；未知 ID 忽略/降级为普通文本主体，不伪造关联。
7. `approximateBox` 仅作为画面叠加辅助；不进入 AR/几何计算，不作为精确几何。
8. 语义关系 `relation` 为定性标签；不用于精确距离或机位计算。

---

## 5. 接口设计

### 5.1 帧源：`LiveFrameSource`

```kotlin
interface LiveFrameSource {
    /** 调用方负责 collect 的取消；实现需在取消时释放 MediaMetadataRetriever / MediaCodec。 */
    fun frames(): Flow<LiveFrame>
}

data class LiveFrame(
    val frameId: Long,
    val timestampMs: Long,
    val jpeg: ByteArray,
    val sourceWidth: Int? = null,
    val sourceHeight: Int? = null
)
```

- G1 实现：`VideoFileFrameSource`（来自 assets 或本地 URI），按 1s 间隔抽帧，输出 JPEG；
- 后续实现：`CameraXFrameSource`（同一接口，`STRATEGY_KEEP_ONLY_LATEST`），G1 不实现；
- 视频模拟**不需要相机权限**；
- 帧源不直接调用 Provider，也不写应用状态。

### 5.2 上下文：`LiveShotContext`

```kotlin
@Serializable
data class LiveShotContext(
    val projectId: String,
    val planVersion: Int,
    val sceneId: String,
    val shotId: String,
    val shotTitle: String,
    val shotType: String,
    val angle: String,
    val targetSubjectIds: List<String> = emptyList(),
    val requirements: List<String> = emptyList(),
    val frameId: Long,
    val frameTimestampMs: Long
)
```

- 由 `LiveViewModel`/`DirectorEngine` 从当前 Project/Scene/Shot + 帧生成；
- 发给 Provider 作为 Prompt 的控制上下文；
- 引擎保存最近一次 context，结果必须与当前状态匹配才接受；
- 该对象不是 Data Schema 的持久化模型，但它引用真实 ID 与数据字段。

### 5.3 AI Provider：`LiveAnalysisProvider`

```kotlin
interface LiveAnalysisProvider {
    val id: String

    suspend fun analyze(request: LiveAnalysisRequest): ProviderOutcome
}

data class LiveAnalysisRequest(
    val imageJpeg: ByteArray,
    val context: LiveShotContext
)

sealed interface ProviderOutcome {
    data class Success(val analysis: LiveAnalysis) : ProviderOutcome
    data class Failure(val error: AnalysisError) : ProviderOutcome
}

data class AnalysisError(
    val code: AnalysisErrorCode,
    val message: String,
    val retryable: Boolean
)

enum class AnalysisErrorCode {
    NOT_CONFIGURED, NETWORK, TIMEOUT, AUTH, RATE_LIMIT,
    SERVER, INVALID_RESPONSE, CANCELLED, UNKNOWN
}
```

**实现：**

- `OpenAiCompatibleLiveProvider`：默认 `https://api.deepseek.com`，模型 `deepseek-flash`；请求构造与 JSON 解析封装在 `data/live`；使用 OkHttp；不依赖 UI；
- `MockLiveAnalysisProvider`：无 Key/离线测试时返回**明确标注为模拟**的 deterministic 结果，输出仍走同一个 `LiveAnalysis` 协议；UI 必须显示 `离线模拟`，禁止看起来像真实模型调用；
- Provider 只负责请求与解析，不负责单请求控制、不负责改 UI 状态；
- 测试用 Key 只由 debug 设置项注入；正式阶段换商家/服务商 API 或后端，UI/业务层不动。

### 5.4 单请求调度：`LiveAnalysisCoordinator`

职责：

1. 接收 `LiveFrame` + 当前 `LiveShotContext`；
2. 节流（最小请求间隔，默认 1000ms；测试可注入虚拟时钟）；
3. **同一时间最多 1 个在途请求**；
4. 在途期间只保留最新待处理帧（不堆积请求）；
5. 镜头/计划变化时取消在途请求、清空待处理帧，旧结果即使返回也由引擎丢弃；
6. 请求超时、取消、异常都转为明确结果或失败事件；
7. 调用 `DirectorEngine` 的 `onLiveAnalysisStarted/Success/Failure`，不直接修改 State。

```kotlin
class LiveAnalysisCoordinator(
    private val provider: LiveAnalysisProvider,
    private val engine: DirectorEngine,
    private val clock: () -> Long,
    private val minRequestIntervalMs: Long = 1000L,
    private val requestTimeoutMs: Long = 20_000L,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO
) {
    fun submit(frame: LiveFrame, context: LiveShotContext)
    fun onContextChanged() { /* 取消在途 + 清空 pending */ }
    fun close()
}
```

**单测点：**

- 连续提交 10 帧 → 同时最多 1 个调用、请求间隔 ≥ 1s；
- 请求慢于帧率 → 中间帧被合并/丢弃，不堆请求；
- 切换镜头 → 在途请求被取消，旧完成结果不进入 UI；
- 网络失败 → 发送 Failure，不破坏上一有效分析；
- 超时/取消 → 明确错误状态，不泄漏协程。

### 5.5 DirectorEngine 与现有状态机的衔接

**推荐方案：对现有 `DirectorState/DirectorEvent/PhaseReducer` 做加法扩展。**

原因：保持单一当前镜头/阶段来源，复用现有 PhaseReducer 和测试，不在 G1 另起第二套“当前镜头”状态。

#### 新增状态字段（默认值，不影响现有构造）

```kotlin
val liveStatus: LiveStatus = LiveStatus.IDLE,
val liveAnalysis: LiveAnalysis? = null,
val liveAnalysisContext: LiveShotContext? = null,
val liveErrorCode: String? = null,
val liveErrorMessage: String? = null
```

```kotlin
enum class LiveStatus { IDLE, ANALYZING, READY, ERROR, STOPPED }
```

#### 新增事件

```kotlin
data class SwitchLiveShot(val shotId: String) : DirectorEvent
data class LiveAnalysisStarted(val context: LiveShotContext) : DirectorEvent
data class LiveAnalysisSucceeded(
    val context: LiveShotContext,
    val analysis: LiveAnalysis
) : DirectorEvent
data class LiveAnalysisFailed(
    val context: LiveShotContext,
    val errorCode: String,
    val message: String
) : DirectorEvent
data object StopLive : DirectorEvent
```

#### 新增 reducer 分支（只加不改）

- `SwitchLiveShot`：只在 Live 可交互阶段（推荐 POSITIONING；必要时允许 READY_TO_CAPTURE）接受；校验 Shot 存在；更新 sceneId/shotId；清空 liveAnalysis/context/error；`liveStatus = IDLE`；
- `LiveAnalysisStarted`：校验 context 与当前状态一致；`liveStatus = ANALYZING`；清空错误；不修改 phase；
- `LiveAnalysisSucceeded`：校验 context（projectId/planVersion/sceneId/shotId/frameId）；过期→拒绝且不改状态；有效→写入 `liveAnalysis`、`liveStatus=READY`；不修改 phase，不自动切换 shot；
- `LiveAnalysisFailed`：校验 context；`liveStatus=ERROR`，写 error code/message；**保留上一有效 analysis**，不破坏状态；
- `StopLive`：`liveStatus=STOPPED`；不删除上一结果，UI 可展示最后结果。

#### `DirectorEngine`（新增实现）

```kotlin
class DirectorEngine(
    private val reducer: PhaseReducer = PhaseReducer,
    // plan/coverage context provider or store
) {
    val state: StateFlow<DirectorState>

    fun onEvent(event: DirectorEvent)           // 用户/系统事件
    fun bindPlan(project: Project)              // 设置 DirectorContext.plan
    fun startLive()                             // PlanConfirmed → Use2D，进入 Live 2D 阶段
    fun switchLiveShot(shotId: String)          // 仅生成 SwitchLiveShot
    fun onAnalysisStarted(context: LiveShotContext)
    fun onAnalysisSucceeded(context: LiveShotContext, analysis: LiveAnalysis)
    fun onAnalysisFailed(context: LiveShotContext, code: String, message: String)
    fun stopLive()
}
```

**G1 状态约定：**

- 任务开始后沿用 `PhaseReducer` 的 `PLANNING → SCOUTING → POSITIONING`，通过 `Use2D` 进入 2D Live 指导；
- G1 不触发 `READY_TO_CAPTURE/CAPTURING/REVIEWING`；没有真实拍摄/空间机位；
- AI 分析结果只更新 live 字段，不改变 phase；避免 API 控制应用流程；
- API 不能切镜头：`switchLiveShot` 只能由用户操作触发；
- 旧结果/错误在 reducer 内再次校验 context，不依赖 UI 或 Provider 自觉。

> 如果要求 `PhaseReducer` 一行都不能改，替代方案是新增独立的 `LiveDirectorState` 与 `LiveDirectorReducer`，由 `DirectorEngine` 同时持有；但不推荐：会出现两套当前镜头状态，切换时容易出现不一致。本方案选择加法扩展。

### 5.6 UI / ViewModel

`LiveViewModel` 负责：

- 持有任务输入、计划、当前 Shot、帧预览、Provider 选择/设置状态；
- 调用 `ProjectPlanService` 生成计划（G1 默认模板），持久化到 `ProjectStore`；
- 启动/停止 `VideoFileFrameSource`；
- 把帧 + 当前 context 交给 `LiveAnalysisCoordinator`；
- 监听 `DirectorEngine.state` 并合并为 `LiveUiState`；
- 用户切镜头时调用 `engine.switchLiveShot` + `coordinator.onContextChanged()`；
- 不直接调用 Provider、不直接修改 DirectorState。

`LiveScreen` 展示：

1. 任务输入框 + 生成计划；
2. 当前 Project/Scene、可选 Shot 列表（必需/可选标记）；
3. 当前 Shot 要求（标题、景别、目标主体、拍摄要求）；
4. 视频模拟状态、当前抽帧预览、时间戳；
5. 分析状态徽标：真实 API / 离线模拟 / 分析中 / 超时 / 错误；
6. 场景描述、主体、空间关系、当前画面问题、镜头目标匹配、导演决策、下一步建议、置信度、异常；
7. “切换镜头”操作和“重新开始/停止”；
8. 测试设置入口（API Key/模型/baseUrl/是否离线模拟）。

**UI 不允许：**

- 不显示“已验证”或精确米制信息；
- 不把 MockProvider 的结果显示成真实 API 结果；
- 不直接读取 Key 明文（只显示掩码/“已配置”）；
- 不因 API 返回建议而自动切镜头或自动进入拍摄阶段。

### 5.7 API Key / 测试设置

G1 只做测试直连：

- `LiveSettingsStore` 使用应用私有 `SharedPreferences`（或 DataStore，实施时选一个）存 `baseUrl`、`model`、`apiKey`、`useMock`；
- 仅 debug 构建显示设置入口；UI 中 Key 掩码显示；永不写日志、不写测试报告、不进 Git；
- 未配置 Key 时自动进入 Mock 模式，UI 明确显示“离线模拟”；
- 正式阶段：删除/隐藏测试直连入口，改为商家 API/后端，接口不变；
- 不把 Key 写进 `BuildConfig`、资源文件或提交到 Git。

---

## 6. 测试素材与可重复演示流程

### 6.1 测试素材

需要一套短素材（建议 15–30 秒，720p，≤20MB）：

- 建议来源：团队自己拍摄（有授权），或明确 CC0/许可可用的素材；在 `docs/TEST_ASSETS.md` 记录来源和许可；
- 计划放在 `app/src/main/assets/live_demo/`；没有外部依赖；
- 如果无法拿到真实场景素材，可用合成素材跑通技术链路，但测试报告和 UI 必须标明“合成测试素材”，不得声称是真实场景分析；
- 视频中的场景/主体应能对应 G1 测试计划（例如舞台/教室/桌面静物），并至少有 2 个不同镜头目标可验证切换。

### 6.2 演示流程（可重复）

1. 安装 debug APK（无相机权限也可以）；
2. 进入 Live，输入任务文本（如“校园演出 30 秒短片”）→ 生成模板计划（1 Scene、3 必需 + 1 可选 Shot）；
3. 无 Key：切换“离线模拟” → 确认页面显示离线徽标；有 Key：打开测试设置填入 Key，选择真实 API；
4. 选择视频模拟素材 → 开始；
5. 观察每秒抽帧、请求状态、当前镜头和 AI 分析卡片；
6. 在计划中切换到“主唱中景/特写”等镜头 → 旧请求结果被丢弃，下一帧请求使用新镜头上下文；
7. 模拟异常：断网/错误 Key/错误模型 → 状态显示错误，上一有效结果保留；恢复后继续；
8. 记录真实 API 调用的 provider/model/latency/JSON 解析结果（不记录 Key/图片）；
9. 停止并生成测试报告。

---

## 7. 实施阶段与构建/测试门禁

| 阶段 | 内容 | 构建/测试 | 交付 |
|---|---|---|---|
| Phase 1 | 新增 Live 数据协议、Provider/FrameSource 接口、Mock Provider；不接 UI | `testDebugUnitTest` 新增协议/序列化/Provider mock 测试；现有 37 测试保持通过 | 可评审的协议与接口 |
| Phase 2 | `VideoFileFrameSource` + 测试素材；`LiveAnalysisCoordinator`（节流/单请求/stale/取消） | 用 fake provider/虚拟时钟测试；真实视频素材手动抽帧验证 | 视频模拟分析链路（无 UI 或 debug 页面） |
| Phase 3 | `DirectorEngine` 实现 + PhaseReducer 加法扩展 + context 校验；真实 Provider + Settings | 旧 14 个 reducer 测试 + 新 live 测试；MockWebServer 测试请求/解析/401/超时；构建 APK | 可解析真实 API 结果的引擎 |
| Phase 4 | LiveScreen / ViewModel / 设置 / 镜头切换 / 错误展示；AppContainer 接线 | 真机/模拟器手动走演示流程；构建 APK；截图/录屏 | 可演示的 G1 Live 页面 |
| Phase 5 | 真实 API 冒烟（需测试 Key）、测试报告、模块说明、演示脚本 | 真实 API 调用记录、结构化结果、失败场景复现；最终 APK | 全部验收材料 |

**实施中强约束：**

- 每个阶段先跑现有 37 个测试，确保不破坏 G0；
- 不修改 Data Schema v1；不随意改 `ProjectStore`/`CoverageCalculator`；
- `PhaseReducer` 只允许新增 live 分支；
- 任何 API Key/真实图片不进入日志和 Git；
- Mock 结果必须显式标注；真实 API 是验收必需项，不能只交付 Demo 假数据；
- 不实现 AR 机位、CameraX 实时、精确移动；保留 `LiveFrameSource` 扩展点。

---

## 8. 需要确认的决策

1. **PhaseReducer 加法扩展**：是否接受在 `DirectorState/DirectorEvent/PhaseReducer` 增加 live 字段/事件，而不是新建第二套状态机？推荐接受；如不行就改用独立 `LiveDirectorReducer`。
2. **G1 是否只做视频模拟**：`CameraX` 实时与 AR 留到下一阶段；`LiveFrameSource` 预留下接口。
3. **任务计划**：G1 先用 `TemplateProjectPlanService`（模板计划，明确标注），LLM 计划生成后续再接；还是 G1 就要接入 LLM 生成 Project/Scene/Shot？
4. **默认 VLM API**：是否用 DeepSeek `deepseek-flash`（OpenAI 兼容）作为默认；测试 Key 在手机设置里填入；正式阶段换商家 API/后端。
5. **测试素材**：由你提供一段可授权的短片，还是我用 CC0/合成素材？两者都需要在 `docs/TEST_ASSETS.md` 记录来源和许可。
6. **测试 Key 存储**：G1 先用手机应用私有 `SharedPreferences` 存测试 Key（仅 debug、掩码、不入 Git），是否接受？正式阶段不放手机。

---

**下一步：** 确认以上决策后，按 Phase 1 → Phase 5 逐步实现；每个阶段都运行构建和测试，先交付可评估的协议与接口，再交付可运行 APK 和可重复演示流程。
