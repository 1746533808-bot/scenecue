# SceneCue G0 工程启动规范

**版本：** 1.0  
**日期：** 2026-12-15  
**适用：** G0（工程基线、数据协议、关键风险验证）与 G1（单场景垂直切片）的启动  
**配套：** [总体方案 v3](<./SceneCue_通用AI影像导演_总体方案_v3.md>)、[Data Schema v1](<./SceneCue_Data_Schema_v1.md>)、[P0 AR 探针](</C:/Users/FISHROSE/Desktop/软件创新/SceneCue_P0_ARProbe/README.md>)

> **本规范的目标：** 在开始大量编码之前，把工程基线、数据协议、相机链路、导演状态机、空间探针顺序、AR/录像方案和第一批任务固定下来。它不重新讨论产品定位；产品定义以 v3 为准。
>
> **执行原则：** 数据协议、AR 探针、最小导演引擎、语义 API 测试并行推进；不按顺序等一个模块完全做完再做下一个。

---

## 1. 已冻结的工程决策

| 决策项 | G0/G1 决定 | 说明 |
|---|---|---|
| 产品工程 | 新建独立 Android 工程 `SceneCue`；不覆盖现有 `SceneCue_P0_ARProbe` | P0 保留为技术验证/证据；产品工程独立，避免 ARCore 强制依赖污染主工程 |
| 语言 | Kotlin | 与 P0 一致；不引入 Java/Kotlin 混编 |
| UI | Jetpack Compose + Material 3 | 产品 UI 用 Compose；AR 相机画面通过 `AndroidView` 承载 GLSurfaceView；不新建 XML 页面 |
| Gradle 结构 | G0 单 `:app` 模块，包结构按 v3 模块划分 | 先不拆多 Gradle 模块，避免工程复杂化；接口边界靠包和 Kotlin interface 约束 |
| 构建版本 | AGP 8.5.2 / Gradle 8.7 / Kotlin 1.9.24 / JDK 17 | 与现有 P0 工程一致，降低环境风险；升级需单独评估 |
| SDK | compileSdk 34、targetSdk 34、minSdk 24 | 与 P0 一致；ARCore 仍为可选能力，不能成为安装前提 |
| 图形/AR | ARCore + OpenGL ES 2.0（GLSurfaceView，沿用 P0 思路） | 不引入 Unity；3D 模式以 ARCore 为主相机源 |
| 2D 相机 | CameraX | 2D 模式/非 ARCore 设备/降级路径；ARCore 与 CameraX 不并发占相机 |
| AR 录像 | 3D 模式用 ARCore GL 纹理 → MediaCodec 编码；音频单独 AudioRecord/AAC 再合流 | P0 的直录目前只有视频无音轨；G0 必须先做“AR 录制 + 音频”技术验证 |
| 音频 | 3D 模式用 AudioRecord + MediaCodec AAC + MediaMuxer；2D 用 CameraX VideoCapture withAudio | 时间基用 `System.nanoTime()`；拍摄元数据记录起始/结束时间 |
| 位姿/时间戳 | Take 旁挂 `PoseTrack` sidecar（G0 JSON，10Hz 或每编码帧） | 至少保存单调时钟、AR frame timestamp（可得时）、位姿、tracking、内参；格式见 Data Schema v1 |
| 本地存储 | G0 用 JSON 文件 + kotlinx.serialization，经 `ProjectStore` 接口；不引入 Room | 数据模型仍在冻结期；JSON 快照利于版本化；G1 后视需要再迁 Room，不改变上层接口 |
| 模块通信 | Kotlin interface + `StateFlow`/`Flow`；手动 `AppContainer` 注入；不使用全局 EventBus | G0 不引入 Hilt/Dagger；减少构建和调试复杂度；依赖通过接口测试 |
| 网络/模型 | `SemanticEvaluator` 抽象；G0 测试用手机端直连 Key（debug build）；正式阶段换商家 API/后端 | 测试 Key 不进仓库、不进 release；G0 不强制搭自有后端 |
| 后台/并发 | AR/GL 专用线程；CameraX 用其 executor；编码用独立线程；网络/存储用 Coroutines IO | 生命周期暂停/恢复；不阻塞主线程；单请求在途；G0 不引入 WorkManager |
| 最低设备 | 普通 Android 真机（minSdk 24）可运行 2D 路径；AR 3D 路径需 ARCore（最好 Depth）真机 | P0 已有构建基础；必须补真机证据 |

### 1.1 为什么产品工程不直接改名 P0 工程

P0 的价值是证明底层技术；它的 manifest 强依赖 ARCore，UI/结构也是探针，不适合直接当产品。新产品工程不应继承：

- ARCore 强制安装/运行前提；
- 探针 UI、屏幕录制逻辑；
- 无音频的直录路径；
- 探针专用的文件/包名结构。

P0 的 AR 渲染、GL 纹理编码、权限/会话管理代码可在验证后**有选择地移植**到产品的 `platform/ar` 下；移植前必须记录来源、改动和验证结果。

### 1.2 路径与 Gradle 测试的已知问题

本机 Windows 的项目路径包含中文时，Gradle 的测试 worker 会把测试类路径写成 UTF-8 的 argfile，而 JVM 启动器按本地编码读取，导致所有单元测试在初始化时 `ClassNotFoundException`（工程仍可 assemble APK）。这是已知的 Gradle/Windows 路径编码问题（参见 [gradle#30391](https://github.com/gradle/gradle/issues/30391)、[gradle#30304](https://github.com/gradle/gradle/issues/30304)）。

**已采用的规避措施：** 产品工程按用户要求放在 `C:\Users\FISHROSE\Desktop\硅\SceneCue`；由于路径含中文，`gradle.properties` 已设置 `android.overridePathCheck=true`。运行单元测试时使用 `scripts/run-gradle.bat`（或 `scripts/run-gradle.ps1`；自动用 `subst` 映射临时 ASCII 盘符后调用 Gradle），或在纯 ASCII 路径下运行。直接在该中文路径下执行 `gradlew :app:testDebugUnitTest` 仍会因上述编码问题失败。P0 仍在中文目录，只做构建/真机验证。

---

## 2. 产品工程目录

产品根目录：`C:\Users\FISHROSE\Desktop\硅\SceneCue`（位于用户指定的 `硅` 文件夹内；路径含中文，测试请用 `scripts/run-gradle.bat`，原因见 1.2）。P0 工程保持在原位置，不改动。

```text
SceneCue/
├─ settings.gradle.kts
├─ build.gradle.kts
├─ gradle.properties
├─ gradle/wrapper/gradle-wrapper.properties
├─ docs/
│  ├─ SceneCue_Data_Schema_v1.md
│  └─ SceneCue_G0_工程启动规范.md
└─ app/
   ├─ build.gradle.kts
   ├─ proguard-rules.pro
   └─ src/
      ├─ main/
      │  ├─ AndroidManifest.xml
      │  ├─ res/                          # Compose 主题、图标、字符串
      │  └─ java/com/scenecue/
      │     ├─ SceneCueApp.kt
      │     ├─ AppContainer.kt            # 手动依赖装配
      │     ├─ domain/
      │     │  ├─ model/                  # Data Schema v1 数据类/枚举
      │     │  ├─ plan/PlanModels.kt      # CreativeIntent/PlanRevision
      │     │  ├─ plan/ProjectPlanService.kt
      │     │  ├─ engine/DirectorEngine.kt
      │     │  ├─ engine/DirectorState.kt
      │     │  ├─ engine/DirectorEvent.kt
      │     │  ├─ engine/PhaseReducer.kt  # 纯状态转移，便于单测
      │     │  ├─ spatial/SpatialWorld.kt
      │     │  ├─ spatial/SpatialModels.kt
      │     │  ├─ perception/LocalPerception.kt
      │     │  ├─ perception/PerceptionModels.kt
      │     │  ├─ planner/CameraPlanner.kt
      │     │  ├─ planner/CameraPlanModels.kt
      │     │  ├─ guidance/GuidanceController.kt
      │     │  ├─ guidance/GuidanceModels.kt
      │     │  ├─ capture/CaptureManager.kt
      │     │  ├─ capture/CaptureModels.kt
      │     │  ├─ asset/AssetStore.kt
      │     │  ├─ asset/CoverageManager.kt
      │     │  ├─ semantic/SemanticEvaluator.kt
      │     │  └─ semantic/SemanticModels.kt
      │     ├─ data/
      │     │  ├─ local/ProjectStore.kt
      │     │  ├─ local/JsonProjectStore.kt
      │     │  ├─ local/AssetStoreImpl.kt
      │     │  └─ api/
      │     │     ├─ ProviderConfig.kt
      │     │     ├─ SemanticApiClient.kt
      │     │     ├─ MockSemanticProvider.kt
      │     │     └─ DirectDeepSeekProvider.kt
      │     ├─ platform/
      │     │  ├─ ar/ArSessionManager.kt
      │     │  ├─ ar/ArRenderer.kt
      │     │  ├─ ar/GlTextureEncoder.kt
      │     │  ├─ ar/ArAudioRecorder.kt
      │     │  ├─ ar/PoseRecorder.kt
      │     │  ├─ ar/SpatialProbe.kt
      │     │  ├─ camera/CameraXCapture.kt
      │     │  └─ media/MediaOutput.kt
      │     ├─ ui/
      │     │  ├─ AppRoot.kt
      │     │  ├─ project/ProjectScreen.kt
      │     │  ├─ live/LiveScreen.kt
      │     │  ├─ review/CoverageScreen.kt
      │     │  └─ debug/SpatialProbeScreen.kt
      │     └─ metrics/
      │        └─ MetricsRecorder.kt
      └─ test/
         └─ java/com/scenecue/...
```

**要求：**

- `domain/plain Kotlin` 不依赖 Android、ARCore、CameraX、Compose；可以单元测试；
- `platform/` 只实现 domain 接口，不依赖 UI；
- `ui/` 只通过 `DirectorEngine`/ViewModel 读取状态和发送事件，不直接操作 ARCore 会话；
- `data/` 负责 JSON/文件/网络，不把存储细节泄露到 domain；
- G0 不拆多 Gradle 模块，但包边界要严格；之后若拆模块，接口和包结构不变。

---

## 3. 技术栈与构建配置（G0 冻结）

| 项 | 版本/选择 | 备注 |
|---|---|---|
| Android Studio | 当前已安装版本 | 现有机器已装 Android Studio；SDK 已安装 |
| JDK | 17 | 与 P0 构建一致 |
| Gradle | 8.7（wrapper） | 直接复用 P0 的 wrapper 配置 |
| Android Gradle Plugin | 8.5.2 | 与 P0 一致 |
| Kotlin | 1.9.24 | 与 P0 一致；Compose Compiler 1.5.14 |
| Compose | BOM 2024.06.00 | 只使用稳定版本；不引入实验 API |
| compileSdk / targetSdk | 34 / 34 | 与 P0 一致 |
| minSdk | 24 | 2D 路径覆盖面；3D 设备另测 |
| ARCore | 1.45.0 | 与 P0 一致；产品中 ARCore 为可选 |
| CameraX | 1.3.4 | 仅 2D 模式 |
| 网络 | OkHttp 4.12.0 | 直连 provider；后续后端同一客户端 |
| 序列化 | kotlinx-serialization-json 1.6.3 | 数据协议；不引入 Gson/Moshi |
| 协程 | kotlinx-coroutines-android 1.8.1 | 异步、Flow |
| 生命周期 | lifecycle-viewmodel-compose / runtime-ktx 2.8.0 | 与 Compose 配合 |
| 导航 | navigation-compose 2.7.7 | 页面切换 |
| 设置存储 | DataStore Preferences 1.1.1（可选） | 测试配置；也可先用 SharedPreferences |
| 测试 | JUnit 4.13.2 + kotlinx-coroutines-test | 状态机/数据/覆盖测试 |
| 服务/后台 | 无 WorkManager | G0 实时任务用协程/线程；WorkManager 属后续导入/上传 |

**构建配置要求：**

- debug 构建才允许读取测试 Key（`local.properties`/环境变量 → BuildConfig）；release 构建不注入测试 Key、不显示测试直连入口；
- 测试 Key 只能用于 debug/内部演示；设置消费上限；不提交到 Git；不得写入日志；
- 后续正式 `BackendProvider` 使用 HTTPS base URL 和短期设备 token；G0 只保留接口和配置占位；
- 所有新依赖需在 PR 中说明用途；不引入 Unity、MediaProjection 作为产品依赖；
- `local.properties` 已在 .gitignore；`.env`/Key 文件禁止入库。

---

## 4. 相机、AR 与录制链路决议

这是 v2/G0 前最容易埋雷的部分，G0 必须先验证再定产品实现。

### 4.1 相机源决策

- **3D 模式（默认产品路径）：** ARCore 拥有相机。显示用 ARCore 的 OES 相机纹理（GLSurfaceView），叠加层由 Compose/AndroidView 绘制；
- **2D 模式（降级/无 ARCore 设备）：** CameraX 拥有相机；Preview + VideoCapture/ImageAnalysis；
- **两者不并发。** 切换模式必须先停止并释放当前相机/AR 会话，再启动另一个；不要尝试同时打开；
- 帧源抽象供上层使用：`ARCoreFrameSource`、`CameraXFrameSource`；上层 `SpatialWorld` 只接受 AR 源；
- 语义请求的帧也从当前相机源取，避免“为了 VLM 另开一个 CameraX 相机”。

### 4.2 AR 录像链路

产品路径不使用屏幕录制（MediaProjection）；P0 的录屏仅作验证证据。

3D 模式录像：

1. 显示 ARCore 相机纹理；
2. 把同一 OES 纹理画到 `MediaCodec.createInputSurface()` 绑定的 EGL Surface，编码 H.264；
3. 音频用 `AudioRecord` 采集 PCM，再用 `MediaCodec` AAC-LC 编码；
4. 音频、视频共用同一个 `MediaMuxer`，以统一时间基写入；在开始/停止时记录 `System.nanoTime()`；
5. 停止时等待编码器排空、写入 `MediaMuxer.stop()`、释放 EGL/MediaCodec/AudioRecord。

**P0 现状：** 直录（`GlTextureEncoder`）目前只有视频轨，没有音频。G0 必须做“AR 视频 + 音频合流”的 spike，并记录真机结果，不能把“无音轨直录”当最终方案。

**音频同步约定：**

- 视频和音频首帧以同一 `startMonotonicNs` 为基准；
- AAC/视频编码时间戳用单调时钟差；编码器/封装允许的偏移要实测；
- Take 元数据保存 `startMonotonicNs`、`endMonotonicNs`、`hasAudio`；
- 若最终不能可靠同步，先降级为“2D 拍摄/无声 AR 视频”，必须明示，不能悄悄交付。

**并发验证：** 录制期间 ARCore 仍持续跟踪、深度可用；记录 tracking 状态、poseFrames 增量、深度可用率、FPS、发热；P0 的结论必须先复核。

### 4.3 位姿与时间戳

- ARCore 帧到达时取 `TrackingStatus`、相机 pose、内参、深度可用性；
- 以 `System.nanoTime()` 作统一时间基，记录 `PoseSample(timestampNs, pose, tracking, intrinsics)`；
- 能获得 ARCore `Frame.timestamp` 时一并保存，并记录与 `System.nanoTime()` 的偏移关系；
- G0 采样 10Hz，或每个编码帧；数据存 sidecar JSON；数据量大后再压缩/二进制；
- 每条 Take 的 `capture.poseTrackPath` 指向该 sidecar；`planVersion`、`mapVersion` 一并写入 Take；
- **视频帧 → 位姿的对应**：G0 以“录制期间的 PoseTrack + 起止时间戳”关联；G1 后期若需要逐帧精确对齐，再改成每编码帧时间戳落盘；不要一开始就设计复杂的帧级同步系统。

### 4.4 ARCore/录像能力的 G0 证据包

必须实际真机运行并保存：

- 设备型号、Android 版本、ARCore 版本、是否支持 Depth；
- 一段 ≥60 秒的录像（含音轨）或分阶段证据；
- logcat：tracking 状态序列、poseFrames 增量、depth 分辨率/可用率、录制期间 FPS；
- 视频/音频时长、分辨率、文件大小、播放验证；
- AR 会话与录制并发期间没有丢失跟踪、没有黑屏/花屏；
- 已知限制与失败复现步骤。

**判定：**

- 通过：AR 视频 + 音频可正常播放，追踪与深度持续可用 → 3D 主链路成立；
- 视频通过但音频失败：G0 不能宣布通过；G1 需决定是否 AR 指导 + 2D 拍摄两段式，或换方案；
- 追踪/录制并发失败：采用冻结机位→录制→重定位的降级；产品必须保留 2D 路径。

### 4.5 与 P0 的关系

- G0 第一件事是复核 P0 真机结果，而不是继续在 P0 上加功能；
- 从 P0 移植到产品的组件必须有明确的输入/输出和单测/真机记录；
- 产品 manifest 中 ARCore 设为可选（`required=false`，运行时检测）；不允许因缺 ARCore 导致应用无法安装；
- P0 的屏幕录制逻辑不进入产品路径。

---

## 5. 模块接口（G0 版本）

> 接口签名可在 G0 调整细节；**模块边界和职责不应变化**。领域层不依赖 Android；实现放在 `platform/`/`data/`。

### 5.1 ProjectPlanService

```kotlin
interface ProjectPlanService {
    /** 用户意图 → 可编辑计划；G0 可先用模板实现，LLM 作为可替换实现 */
    suspend fun createPlan(intent: CreativeIntent): Project

    /** 用户修改意图/计划 → 新版本计划；必须产生新 planVersion */
    suspend fun revisePlan(project: Project, instruction: String): PlanRevision
}

@Serializable
data class CreativeIntent(
    val text: String,
    val projectType: String? = null,
    val targetDurationSec: Int? = null,
    val references: List<String> = emptyList()
)

@Serializable
data class PlanRevision(
    val project: Project,
    val changeSummary: List<String>
)
```

### 5.2 SpatialWorld

```kotlin
interface SpatialWorld {
    val snapshots: StateFlow<SpatialSnapshot>

    suspend fun start()
    suspend fun stop()

    /** 将主体与空间关联；G0/G1 允许用户点选后确认 */
    fun bindSubject(subjectId: String, anchor: SubjectAnchor?)
    fun unbindSubject(subjectId: String)

    /** 供 CameraPlanner 查询；G0 可先用简化查询 */
    fun currentSnapshot(): SpatialSnapshot
}

data class SpatialSnapshot(
    val mapVersion: Int,
    val tracking: TrackingStatus,
    val cameraPose: Pose?,
    val intrinsics: CameraIntrinsics?,
    val mapConfidence: Float,
    val subjectAnchors: List<SubjectAnchor>,
    val freeSpaceVersion: Int? = null
)

data class Pose(
    val tx: Float, val ty: Float, val tz: Float,
    val qx: Float, val qy: Float, val qz: Float, val qw: Float
)

data class SubjectAnchor(
    val subjectId: String,
    val position: Pose?,
    val confidence: Float,
    val timestampMs: Long
)
```

> `SpatialSnapshot`/`SubjectAnchor` 是 G0 最小形状；候选机位、可见性、可达性的查询接口由 `CameraPlanner` 定义；地图内部结构（体素/点云/占据）不暴露给 UI。

### 5.3 LocalPerception

```kotlin
interface LocalPerception {
    val latest: StateFlow<PerceptionSnapshot?>

    /** 高频处理当前相机帧；只做本地 CV */
    fun submitFrame(frame: FrameData)

    fun stop()
}

data class FrameData(
    val jpeg: ByteArray,
    val width: Int,
    val height: Int,
    val timestampMs: Long
)

data class PerceptionSnapshot(
    val frameTimestampMs: Long,
    val detections: List<SubjectDetection>,
    val framing: FramingMetrics?,
    val quality: FrameQuality?,
    val cameraStable: Boolean?
)
```

- G0 可以先返回空检测/手动主体；不要把“未实现”掩盖成“没有主体”；
- 高频检测结果进入导演引擎的当前状态，不直接触发网络请求。

### 5.4 CameraPlanner / GuidanceController

```kotlin
interface CameraPlanner {
    suspend fun plan(request: CameraPlanRequest): CameraPlanResult
}

data class CameraPlanRequest(
    val planVersion: Int,
    val sceneId: String,
    val shotId: String,
    val spatial: SpatialSnapshot,
    val currentPose: Pose?,
    val constraints: CameraRequirements
)

data class CameraPlanResult(
    val candidates: List<CameraCandidate>,
    val recommended: CameraCandidate?,
    val warnings: List<String> = emptyList()
)

data class CameraCandidate(
    val id: String,
    val targetPose: Pose,
    val score: Float,
    val visibility: Float,
    val reachable: Boolean,
    val confidence: Float,
    val reason: String? = null
)

interface GuidanceController {
    fun guide(input: GuidanceInput): Flow<GuidanceAction>
}

data class GuidanceInput(
    val currentPose: Pose?,
    val targetPose: Pose?,
    val tracking: TrackingStatus,
    val mode: RuntimeMode
)

data class GuidanceAction(
    val type: GuidanceType,
    val instruction: String,
    val reason: String? = null,
    val expiresAtMs: Long? = null
)

enum class GuidanceType { MOVE_FORWARD, MOVE_BACK, MOVE_LEFT, MOVE_RIGHT, TURN_LEFT, TURN_RIGHT, RAISE, LOWER, WAIT, ARRIVED, CAPTURE_NOW, RETRY, PAUSE }
```

- G0 只需要 `GuidanceController` 的骨架/简单垂直方向指令；完整候选机位在 G1；
- 目标位姿与当前位姿的相对计算必须在重力对齐坐标系中做，不能直接用手机倾斜轴；
- VLM 不参与这里的坐标/距离计算。

### 5.5 CaptureManager / AssetStore / CoverageManager

```kotlin
interface CaptureManager {
    val state: StateFlow<CaptureState>
    suspend fun start(request: CaptureRequest): CaptureHandle
    suspend fun stop(handle: CaptureHandle): CaptureResult
}

interface AssetStore {
    suspend fun put(projectId: String, takeId: String, file: File, metadata: Take): Take
    suspend fun get(projectId: String, takeId: String): Take?
    suspend fun list(projectId: String): List<Take>
}

interface CoverageManager {
    fun observe(projectId: String): Flow<CoverageReport>
    suspend fun recompute(projectId: String): CoverageReport
}
```

- `CaptureResult` 必须包含 Take（或失败原因）；写 Take 是 `CaptureManager` 的职责；
- `CoverageManager` 是 `ShotProgress`/`CoverageReport` 的唯一生成者；UI 不手算覆盖；
- 素材文件与元数据写入必须有失败恢复（临时文件/原子 rename）。

### 5.6 SemanticEvaluator

```kotlin
interface SemanticEvaluator {
    suspend fun evaluate(request: SemanticRequest): SemanticResult
    suspend fun ask(request: SemanticRequest, question: String): String
}

data class SemanticRequest(
    val project: Project,
    val sceneId: String?,
    val shotId: String?,
    val frameJpeg: ByteArray,
    val localMetricsSummary: String? = null,
    val recentDecisions: List<String> = emptyList(),
    val question: String? = null
)
```

- G0 测试直连 provider/密钥；G0 不强制后端；
- 语义结果是低频事件，输入带项目/镜头/版本；过期/不匹配则丢弃；
- 只输出语义判断/问答/可选排序建议，不输出坐标/米数。

### 5.7 DirectorEngine

```kotlin
interface DirectorEngine {
    val state: StateFlow<DirectorState>
    fun onEvent(event: DirectorEvent)
    fun bindPlan(plan: Project)
    fun bindSpatial(world: SpatialWorld)
    // 其他依赖通过构造函数注入，不由 UI 直接调用底层模块
}

data class DirectorState(
    val projectId: String? = null,
    val planVersion: Int? = null,
    val phase: DirectorPhase = DirectorPhase.PLANNING,
    val runtimeMode: RuntimeMode = RuntimeMode.CAMERA_2D,
    val sceneId: String? = null,
    val shotId: String? = null,
    val tracking: TrackingStatus = TrackingStatus.UNKNOWN,
    val guidanceEnabled: Boolean = false,
    val activeCandidateId: String? = null,
    val lastTakeId: String? = null,
    val lastDecisionSummary: String? = null,
    val lastDecisionAtMs: Long? = null,
    val lastUserFeedback: String? = null,
    val lastError: String? = null,
    val pausedFromPhase: DirectorPhase? = null
)
```

- `DirectorEngine` 是唯一协调者；模块之间不通过 UI 或全局单例互相调用；
- 状态转移由 `PhaseReducer` 纯函数实现，G0 必须用单元测试覆盖；副作用（停止录制、保存 Take、更新计划等）在 `DirectorEngine` 的 use case 层执行；
- `DirectorEvent` 的完整集合见第 6 节；实现时用 sealed class。

### 5.8 数据存储接口

```kotlin
interface ProjectStore {
    suspend fun load(projectId: String): Project?
    suspend fun save(plan: Project)
    suspend fun saveSnapshot(plan: Project) // plan.v{n}.json
    suspend fun loadSnapshot(projectId: String, planVersion: Int): Project?
    suspend fun saveTake(take: Take)
    suspend fun loadTakes(projectId: String): List<Take>
    suspend fun deleteTake(projectId: String, takeId: String)
    suspend fun saveShotOverride(override: ShotOverride)
    suspend fun loadShotOverrides(projectId: String): List<ShotOverride>
}
```

G0 存储布局：

```text
files/scenecue/projects/{projectId}/
  plan.v{n}.json          # 不可变计划快照
  takes/{takeId}.json     # Take 元数据
  media/{takeId}.mp4      # 素材文件
  poses/{takeId}.json     # PoseTrack sidecar
  overrides.json          # ShotOverride 列表（跳过记录等）
```

- 写文件采用“临时文件 → rename”；
- 读取到损坏/不兼容 JSON 时明确报错，不静默丢弃；
- G0 不引入 Room；若后续需要多项目列表/查询，再实现 Room 版本 `ProjectStore`。

---

## 6. DirectorEngine 状态机

### 6.1 状态

```
PLANNING
  → SCOUTING
  → POSITIONING
  → READY_TO_CAPTURE
  → CAPTURING
  → REVIEWING
  → SHOT_COMPLETED
  → NEXT_SHOT
  → PROJECT_REVIEW
  → COMPLETED
```

`PAUSED` 为任意运行态的用户暂停。`NEXT_SHOT` 是短暂的“选择下一镜头”状态；`SHOT_COMPLETED` 是当前 Shot 已完成的状态。

### 6.2 事件（sealed class 建议）

```kotlin
sealed interface DirectorEvent {
    data object PlanConfirmed : DirectorEvent
    data class PlanRevised(val project: Project) : DirectorEvent
    data object StartScouting : DirectorEvent
    data object MapReady : DirectorEvent
    data object Use2D : DirectorEvent
    data class TargetReached(val candidateId: String) : DirectorEvent
    data class TargetLost(val reason: String) : DirectorEvent
    data class CandidateRejected(val candidateId: String) : DirectorEvent
    data object SubjectMoved : DirectorEvent
    data object TrackingLost : DirectorEvent
    data object TrackingRecovered : DirectorEvent
    data object StartCapture : DirectorEvent
    data object CaptureCompleted : DirectorEvent
    data class CaptureFailed(val reason: String) : DirectorEvent
    data object TakeAccepted : DirectorEvent
    data object TakeRejected : DirectorEvent
    data object RetakeRequested : DirectorEvent
    data object UserSkipShot : DirectorEvent
    data object UserPause : DirectorEvent
    data object UserResume : DirectorEvent
    data class UserReplanProject(val instruction: String) : DirectorEvent
    data object AllRequiredShotsDone : DirectorEvent
    data object FinishProject : DirectorEvent
    data class SelectShot(val shotId: String) : DirectorEvent
}
```

### 6.3 正常路径

| 当前状态 | 事件 | 守卫条件 | 下一状态 | 副作用 |
|---|---|---|---|---|
| PLANNING | PlanConfirmed | 计划有效（至少 1 Scene/Shot） | SCOUTING | 递增/确认 planVersion，写快照；准备当前 Shot |
| SCOUTING | MapReady | 地图满足最低置信度 | POSITIONING | 绑定当前 Scene/Shot，启用空间 |
| SCOUTING | Use2D | 用户选择/设备不支持 AR | POSITIONING | `runtimeMode = CAMERA_2D`，禁用精确空间指令 |
| POSITIONING | TargetReached | target 仍有效且当前 pose 在容差内 | READY_TO_CAPTURE | 记录 active candidate；切换实拍校验 |
| READY_TO_CAPTURE | StartCapture | 权限/存储/相机资源正常 | CAPTURING | 启动录制；写临时 Take 记录 |
| CAPTURING | CaptureCompleted | 录制成功并已落盘 | REVIEWING | 生成 Take，调用 CoverageManager 重算；不自动标为接受 |
| REVIEWING | TakeAccepted | Take 存在且有效 | SHOT_COMPLETED | 标记 Take 接受，更新覆盖 |
| SHOT_COMPLETED | （自动）NextShot | 存在下一必需/可选镜头 | NEXT_SHOT | 选择下一镜头，清理当前 candidate |
| NEXT_SHOT | （自动）EnterShot | 有下一镜头 | POSITIONING | 设当前 Scene/Shot；必要时进入 SCOUTING |
| NEXT_SHOT | （自动）ProjectReview | 必需 Shot 全部有终态（covered/skipped） | PROJECT_REVIEW | 生成覆盖报告 |
| PROJECT_REVIEW | FinishProject | 必需 Shot 全部覆盖 | COMPLETED | 标记项目完成，导出/保存摘要 |

**镜头选择策略（G0/G1）：**

1. 先按 Scene 顺序、Shot.order 选择“未完成（未覆盖/未跳过）的必需 Shot”；
2. 必需 Shot 全部完成后进入 `PROJECT_REVIEW`；可选 Shot 在审查页面提供，由用户手动选择（不自动强制拍摄）；
3. 用户跳过必需 Shot 时，它仍是缺失项；`PROJECT_REVIEW` 会列出，`FinishProject` 不允许通过 G1 基础验收；
4. 可选 Shot 未完成不影响 G1 基础验收。

### 6.4 边界事件与降级规则

| 事件/情形 | 处理 | 状态变化 | 关键副作用 |
|---|---|---|---|
| 用户暂停 | 仅允许在非 CAPTURING 状态；暂停相机/分析 | 任意运行态 → PAUSED | 记住 `pausedFromPhase`；停止网络/分析 |
| 用户恢复 | 从 PAUSED 恢复 | PAUSED → pausedFromPhase | 重新申请/恢复相机；恢复后重新校验过期结果 |
| 用户跳过当前 Shot | 仅允许在非 CAPTURING；标记 SKIPPED | POSITIONING / READY_TO_CAPTURE / REVIEWING → NEXT_SHOT | 覆盖报告显示 SKIPPED；不阻止以后补拍 |
| 用户拒绝推荐机位 | 可连续拒绝；重新生成备选 | POSITIONING 保持 | 记录拒绝原因；多次拒绝后允许手动选位/2D |
| 主体突然移动 | 重新做主体锚定/候选机位 | POSITIONING 保持；READY → POSITIONING | CAPTURING 中不打断录制，记录事件，拍完再审查 |
| AR 跟踪丢失 | 关闭精确距离/方向，保留 2D/人工取景提示 | 相位不变；READY_TO_CAPTURE → POSITIONING | 冻结当前候选；不清除已有 Take；恢复后重新规划 |
| AR 跟踪恢复 | 重新定位/重算 | 保持当前相位 | 旧候选/旧位姿过期；重新请求 plan |
| 用户重新规划作品 | 停止正在进行的录制并保存/标记已拍内容；递增 planVersion | 任意相位 → PLANNING | 旧 Take 标记 stale；旧计划快照保留；覆盖重算 |
| 当前 Shot 录制失败 | 不生成有效 Take；显示失败原因 | CAPTURING → READY_TO_CAPTURE（若目标仍有效）否则 POSITIONING | 释放相机/编码器；记录错误；不标记覆盖 |
| 用户取消录制 | 已录素材按有效/无效处理；不自动接受 | CAPTURING → READY_TO_CAPTURE 或 POSITIONING | 设备释放；不覆盖 |
| 用户接受 Take | 进入完成 | REVIEWING → SHOT_COMPLETED | 更新覆盖；保留 Take |
| 用户拒绝/要求重拍 | 退回 | REVIEWING → POSITIONING | Take 标记 REJECTED/NEEDS_RETAKE；不覆盖 |
| 计划变更（外部） | 同重新规划 | 任意相位 → PLANNING | 停止录制、保存/标记进行中 Take、重算覆盖 |
| 用户选择可选 Shot | 手动选择 | PROJECT_REVIEW → POSITIONING（或 SCOUTING） | 不改变必需/可选统计 |
| 必需 Shot 全部完成 | 进入审查 | NEXT_SHOT → PROJECT_REVIEW | 生成报告；允许补拍/重拍 |
| 缺少必需 Shot 时结束 | 不允许直接完成；提示缺失 | PROJECT_REVIEW 保持 | 提示先补拍/重拍 |
| 网络/语义不可用 | 不影响空间/拍摄；只降级语义 | 相位不变 | 保留上一语义结果并标注过期；不阻塞 |
| 计划修改正在 CAPTURING | 先请求停止录制，保存为“待审查/中断” | CAPTURING → PLANNING | 不静默丢文件；planVersion 递增 |

> **状态机实现要求：** `PhaseReducer` 是纯函数：`(DirectorState, DirectorEvent) -> Transition`。所有副作用（停止相机、保存 Take、创建计划快照、请求 VLM、更新覆盖）由 `DirectorEngine` 的执行器处理；单测必须覆盖正常路径和上表边界事件。

### 6.5 G1 验收口径（已修正）

- **固定 1 个 Scene；3 个必需 Shot + 1–2 个可选 Shot**；
- 基础验收要求：**3/3 必需 Shot 全部完成**（Take 被接受）；
- 至少 **1 个必需 Shot** 的机位是通过空间规划/指导找到并到达的，不是纯粹用户自由寻找；
- 可选 Shot 单独记录完成情况，不作为基础验收门槛；
- 用户跳过必需 Shot 或必需 Shot 未覆盖：G1 基础验收不通过；
- 所有状态变化可追溯：planVersion、mapVersion、Take、覆盖报告可查。

---

## 7. 空间探针与 G0/G1 边界

不要一开始就实现完整 CameraPlanner。按以下顺序验证：

### 7.1 探针顺序

1. **AR 数据**：相机位姿、内参、深度、tracking、Depth 支持检测；输出统计与日志；
2. **局部点云**：深度反投影到统一世界坐标系；显示/记录点数、范围、精度（定性/定量）；
3. **可用空间**：地面、障碍物、未知区域；占据栅格的粗略表示；验证“未知不是安全空地”；
4. **候选机位（简化）**：有限候选位置（不是全图搜索）；从目标主体到候选的可见性/遮挡粗略判断；
5. **移动指导**：当前位置与目标位姿的相对变换；在手机显示方向/高度/距离提示；验证用户跟随反馈。

### 7.2 G0 必须完成

- AR 数据与跟踪状态采集（结合 P0 现有代码）；
- 点云/地面/障碍/未知的探针页面或日志；
- P0 真机证据复核；
- 决定是否进入 G1 的完整 CameraPlanner。

### 7.3 G1 才完成

- 候选机位生成/评分（在探针基础上）；
- 遮挡/可达性完整规则；
- 目标位姿到指导指令的闭环；
- 主体锚定与动态更新（可先手动确认）；
- 接入 DirectorEngine 的 POSITIONING → READY_TO_CAPTURE。

### 7.4 探针的通过标准

- 目标设备支持 ARCore Depth 或至少位姿（记录实际）；
- 60 秒内 tracking 稳定可用，位姿/深度可读；
- 点云在已知尺度/距离上合理；地面/障碍识别可用；
- 能从至少一个候选位置判断可见性；
- 有真实日志/视频/截图证据，不能只写“应该可以”。

如果探针失败：

- 3D 路径降级为“位姿/平面辅助 + 2D 拍摄”；
- 或作为研究项保留，不阻塞 2D 产品路径；
- G1 的空间镜头需求必须在选定的真实设备上重新定义，不能假装通过。

---

## 8. 首批开发任务（可并行）

> 建议以“可在 1 天内看到文件/编译/单测结果”为粒度。G0 先完成以下 A/B/C/D 基础任务；G1 任务在其上进行。  
> **并行组：** A（工程/数据）、B（AR 证据/探针）、C（拍摄链路）、D（状态机）、F（语义测试）可并行；E（机位/指导）和 G（G1 集成）依赖 B/C/D 的结果。

### 8.1 G0 必须先做

| ID | 任务 | 产出 | 验收 | 依赖 |
|---|---|---|---|---|
| A0 | 新建产品工程 | `SceneCue` 工程、Gradle wrapper、包骨架、Compose 空首页、运行配置 | 真机可安装并启动；debug/release 可构建 | 无 |
| A1 | Data Schema v1 落地 | `domain/model` 数据类/枚举；序列化测试；`docs/schemas` 导出 | Data Schema v1 校验通过；JSON 往返测试 | A0 |
| A2 | ProjectStore（JSON） | `ProjectStore` + `JsonProjectStore`；计划快照；takes/media/poses 目录；原子写 | 保存/读取/版本快照/损坏恢复测试 | A1 |
| A3 | 工程规范与 CI | `.gitignore`、README、代码风格、JUnit/构建任务、分支/PR 流程 | 干净 clone 后构建/测试通过；Key 不入库 | A0 |
| B1 | P0 真机证据复核 | 设备/APK/录制/日志/追踪/深度结果文档；缺陷清单 | 有可复现证据；明确 AR 并发是否通过 | P0 设备 |
| B2 | AR 数据探针接入产品 | ARCore session、位姿/内参/深度/tracking 读取；`SpatialProbe` 调试页 | 真机 60 秒读到位姿/深度；页面可见 | B1, A0 |
| B3 | 点云/地面/障碍/未知探针 | 深度反投影、点云显示/记录、简略地面/占据 | 点云在已知场景可见；未知区域标识 | B2 |
| C1 | AR 录制 + 音频 spike | `GlTextureEncoder` 移植 + `AudioRecord/AAC` 合流；60 秒音视频 | 真机播放音画正常；音画偏移可接受；追踪不中断 | B1 |
| C2 | 2D CameraX 录制 | Preview + VideoCapture with audio | 真机录 MP4 有音轨、可播放 | A0 |
| C3 | Take + 位姿 sidecar | Take 写入、`PoseTrack` JSON、起止时间 | Take 文件/元数据/位姿可查；版本字段正确 | A2, C1/C2, B2 |
| D1 | 状态机纯核心 | `DirectorState/Event`、`PhaseReducer`；正常路径测试 | 单测覆盖 PLANNING→…→PROJECT_REVIEW 与第 6.4 节边界事件 | A1 |
| F1 | 语义测试夹具 | `SemanticEvaluator` 接口、mock/direct provider、视频模拟抽帧；测试 Key 仅 debug | 单帧/视频模拟调用成功或 mock 跑通；Key 不入库 | A0 |
| E1 | 最小模型计划服务（模板） | `ProjectPlanService` 模板实现：1 Scene + 3 required + 1-2 optional | 能生成/编辑符合 Schema 的计划 | A1 |
| E2 | CoverageManager v0 | 从 Take 计算 ShotProgress/CoverageReport | 覆盖状态单测覆盖；计划版本 stale 检测 | A1, A2 |

### 8.2 G1 任务（G0 验证通过后）

| ID | 任务 | 产出 | 验收 | 依赖 |
|---|---|---|---|---|
| G1-01 | 空间候选机位 v0 | `CameraPlanner` 简化实现：有限候选、可见性/遮挡、可达到性判断 | 对 1 个主体能返回至少 1 个合理目标位姿；有理由/置信度 | B3 |
| G1-02 | 移动指导 v0 | `GuidanceController`：当前/目标相对位姿 → 方向/高度/到位 | 在 AR 真机上用户按提示到达；有滞回/失去跟踪降级 | G1-01 |
| G1-03 | 拍摄/资产/覆盖集成 | 录制 Take → Shot 关联 → 覆盖；用户确认/拒绝 | 至少 3 个镜头可拍；覆盖报告正确 | C3, E2, D1 |
| G1-04 | 最小导演 UI | Compose：计划、取景、机位提示、覆盖看板 | 用户可完成 3 个必需镜头；流程无死路 | D1, G1-02, G1-03 |
| G1-05 | 语义低频接入（可选） | LLM 生成计划（可回退模板）；VLM 低频语义检查 | 真实 API/mock 可切换；失败不影响几何/拍摄 | F1 |
| G1-06 | 单场景垂直切片演示 | 真实场景：1 Scene，3 必需 + 1–2 可选；至少 1 个空间机位 | 3/3 必需完成 + 空间镜头通过；录屏/结果可复现 | G1-01..05 |

### 8.3 第一周就能开始的任务

1. **A0**：Create new project, Compose shell, build;
2. **A1**：落地 Data Schema v1；
3. **B1**：把 P0 真机证据补齐；
4. **D1**：写状态机 pureReducer 与单测（可用假事件/假会话）；
5. **F1**：语义 mock/direct provider 测试夹具（可选）；
6. **C1**：开始 AR 录制 + 音频 spike（与 B1 并行，需真机）。

---

## 9. 工作方式与代码质量

- **分支/PR：** 每个任务一个分支/PR；至少 1 人 review；合并前构建/测试通过；
- **单测优先：** 数据协议、状态机、覆盖计算、版本/过期逻辑必须有单测；相机/AR 用真机验证记录；
- **日志：** 每个关键事件带 `projectId/planVersion/shotId/mapVersion/takeId/requestId`；不记录 Key、原始图片、人脸数据；
- **文档：** 每个模块的输入/输出、失败模式、降级写入 README/接口注释；ADR 记录重大决策；
- **AI 辅助编程：** 可用；保留关键提示词/会话记录（官方可选材料）；确保能解释核心代码；
- **工程评测：** 从第一天规范目录、注释、测试、Git 历史、Issue；避免临时脚本无处放；
- **隐私：** 测试导入视频/用户照片需授权；上传模型说明用途；不采集无关信息；
- **范围纪律：** 不在 G0 做完整 CameraPlanner，不在 G1 做多场景/全自动剪辑/城市地图；每阶段以验收为准。

---

## 10. G0 退出清单

- [ ] 产品工程可构建并在真机启动（2D 空壳即可）；
- [ ] Data Schema v1 代码落地并通过序列化/校验/覆盖单测；
- [ ] `ProjectStore` JSON 保存、快照、损坏恢复通过；
- [ ] P0 真机证据复核完成；
- [ ] AR 数据探针（位姿/深度/tracking）可见；
- [ ] 点云/地面/障碍/未知探针有结果或明确失败记录；
- [ ] AR 录制 + 音频合流 spike 有真机结论（通过/失败/降级方案）；
- [ ] 2D CameraX 录制可工作；
- [ ] `PhaseReducer` 单测覆盖正常路径与边界事件；
- [ ] 语义测试夹具（mock 可运行，真实 Key 可选）；
- [ ] G1 场景、设备、3 个必需 Shot 清单已冻结；
- [ ] 项目计划书提交材料按赛程完成（1/15 与工程并行，不因开发延误）。

> **G0 允许失败：** 失败也必须形成明确结论和降级方案；不允许“编译通过但不知道真机是否可用”，也不允许把未验证能力写成已实现。

---

## 11. G1 入口冻结项

- 1 个 Scene；3 个必需 Shot + 1–2 个可选 Shot；
- 至少 1 个主体（可先手动确认）；
- 固定主摄焦段与竖屏；
- 3/3 必需 Shot 完成为基础验收；至少 1 个空间机位；
- 至少 1 台支持 ARCore（最好 Depth）的真机；2D 降级可用；
- 所有模块走第 5 节接口；不允许绕开 `DirectorEngine` 直接操作相机/覆盖；
- VLM/LLM 可开关、可 mock，不作为 G1 空间闭环的前提。

---

## 12. 未决事项（需尽快确认）

1. **目标真机型号**：是否有可实际跑 ARCore Depth 的 Android 设备；
2. **P0 真机证据**：现有工程是否已录过视频、是否验证过直接 GL 录制；需补齐；
3. **AR 录像音频**：AudioRecord + AAC + MediaMuxer 是否在目标机稳定；这是 G0 的硬门槛；
4. **G1 场景与镜头**：教室/小舞台的 3 个必需 Shot 具体是什么；
5. **语义 API 供应商/测试 Key**：仅测试直连；正式商家 API/后端后续再定；
6. **本地存储**：G0 已决定 JSON；如果团队坚持 Room，须在 A2 前一次性决定，避免两套并行；
7. **团队角色**：Android/AR、domain/状态机、AI/数据、产品/测试各由谁负责。

---

**本规范之后的唯一动作：** 开始 A0/A1（工程与数据协议）、B1（P0 证据）、D1（状态机）、C1（AR+音频）这四条并行线；B2/B3/E 在 B1 结论上推进；G1 集成在 C/D/E 就绪后进入。不要先做“AI 对话界面”，也不要把单独的单帧 API Demo 当产品里程碑。
