# SceneCue 第一部分（平台适配、数据采集与产品闭环）实现进度

**日期：** 2026-12-17  
**依据：** `SceneCue_模块拆分与工作要求说明书.md` 第 2、4 节  
**设备：** OPPO PLV110 / Android 16 (SDK 36) / 无线 ADB `10.21.173.128:36883`

## 1. 已完成

### 1.1 两部分契约（M0）
- 新增 `com.scenecue.spatial.contract` 包（`app/src/main/java/com/scenecue/spatial/contract/SpatialContract.kt`），落地文档第 4 节全部类型：
  `SpatialTier / SpatialCapabilities / DepthBuffer / DetectedPlane / ImuAttitude / NormalizedBox / ObservedSubject2D / SpatialObservationFrame / ShotSpatialGoal / GuidancePhase / NavigationCommand / CandidateSummary / SpatialGuidanceState / VirtualPreviewPacket / RenderedCandidate / SpatialEngine`。
- 新增 `NoOpSpatialEngine` 并挂入 `AppContainer.spatialEngine`；ARCore 不可用/第二部分未接入时保持 2D 闭环可独立运行。
- 契约暂放在 `:app` 的纯 Kotlin 包内（无 Android import），后续 M0 抽离 `:spatial-core` 模块时可直接迁移。
- 说明：`cameraPose` 明确为 `T_WC`，相机轴为 CV 右手系（+X右、+Y下、+Z前），世界系为右手系、米制、+Y向上；`DetectedPlane.centerPose` 保留 ARCore 世界轴（不套用相机轴变换）。

### 1.2 ARCore 能力探测与会话适配
- 新增 `platform/ar/ArCoreCapabilityProbe`：无崩溃检查 ARCore 可用性，安装后在短生命周期 Session 内检测 Depth API，输出 `SpatialCapabilities`（UNSUPPORTED / AR_6DOF / AR_DEPTH）。
- 新增 `platform/ar/ArCoreSessionController`：Session 创建/配置/暂停/关闭、平面发现（HORIZONTAL_AND_VERTICAL）、Depth（AUTOMATIC/RAW_DEPTH_ONLY/DISABLED 自动降级）、CameraConfig 摘要与支持列表。
- 新增 `platform/ar/ArCoreObservationMapper` + `spatial/ar/ArCoreCoordinateMath`：
  - ARCore 相机轴 → 契约 CV 相机轴（`R_W_CV = R_W_AR * diag(1,-1,-1)`，四元数换算可单测）；
  - 平面/跟踪状态/内参映射；
  - YUV_420_888 相机图像 → JPEG（640×480，约 30KB）；
  - Depth16 + rawConfidence 读取并最近邻重采样到相机内参尺寸（640×480，mm，0 无效）；
  - 关键帧 RGB、Depth、Confidence 时间戳统一使用 ARCore Frame timestamp。
- `AndroidManifest` 已加 ARCore 1.45.0 依赖与 `optional` 元数据、`camera.ar` optional feature。
- **真机问题与修复：** 手机预装 `com.google.ar.core` 为 `versionCode=0` 占位包，而 SDK 1.45 要求最低 `241930000`，`checkAvailability` 返回 `UNKNOWN_ERROR`。探针改为在 `UNKNOWN_ERROR` 时调用 `requestInstall`，拉起 OPPO 软件商店并更新到 **1.57.262640093**；更新后 `availability=SUPPORTED_INSTALLED`。

### 1.3 标准化观测数据与离线回放数据包
- 新增 `platform/ar/ObservationDumpRecorder`：按 `SpatialObservationFrame` 自动导出离线数据包：
  ```
  observation_dumps/session-YYYYMMDD-HHmmss/
    session.json       能力/设备/相机配置/坐标系说明/计数/截断标记
    frames.jsonl       每帧 tracking、cameraPose、intrinsics、depth 引用、planes、imu、subjects2D、keyframe 引用
    depth/<id>.bin     640×480 uint16 little-endian mm，0 无效
    confidence/<id>.bin 640×480 Y8 置信度
    keyframes/<id>.jpg 640×480 JPEG
  ```
- 自动截断保护：最多 1200 帧 / 45 个 depth 帧 / 45 个 keyframe，避免调试录制撑爆存储。
- 新增 `platform/sensor/ImuSensorController`（`TYPE_ROTATION_VECTOR` → roll/pitch/yaw 度），失败不阻塞观测流。
- 新增 `platform/perception/MlKitSubjectDetector` + `domain/perception/Subject2DTracker`：ML Kit Pose Detection（离线内置模型）输出人体框，IoU 跟踪稳定 subjectId；已在 AR 观测回调中异步检测并写入 `subjects2D`（不阻塞 GL/观测采样）。

### 1.4 AR 录像并发方案（P0 关键风险）
- 实机验证选定路线：**ARCore 内置 Recording API 录视频 MP4 + 音频专用 MediaRecorder 录 AAC + MediaExtractor/MediaMuxer 合成**，不并发打开 CameraX。
- 新增 `platform/ar/ArCoreRecordingController`：开始/停止、音轨录制、mux、MediaMetadataRetriever 校验；音频权限缺失或 mux 失败自动回退视频-only。
- 真机 5 秒测试结果：`success=true, muxed=true, hasVideo=true, hasAudio=true, durationMs=5183, bytes=522351`，输出 `/storage/emulated/0/Android/data/com.scenecue/files/ar_record_test.mp4`。
- 探针 Activity 提供 `AR录5s`、`并发相机` 测试按钮与报告字段；并发 Camera2 `openCamera` 在 ARCore 活动时可打开（`OPENED concurrently while ARCore active`），但未采用该路线。
- 相机互斥：AR 探针为独立 Activity，打开时主界面生命周期停止，CameraX 自动释放相机；返回后实测 MainActivity 相机预览与 `23mm · 1x` 控件正常恢复，无崩溃。

### 1.5 2D 规则与产品导出（阶段起步）
- 新增 `domain/composition/CompositionEvaluator`：基于 `ObservedSubject2D` + `ImuAttitude` 的纯 Kotlin 2D 构图规则（主体比例、头顶空间、居中/三分、水平倾斜），已单测；供 2D 回退与 AR 到位后细调使用。
- 新增 `domain/export/ProjectExportManifest` + `platform/export/ProjectExporter`：已接受 Take 导出到 `exports/<projectId>-<timestamp>/`（`media/` + `manifest.json` + `manifest.md`）并通过 MediaStore 写入系统相册（Android 10+）；`计划/详情` 增加“导出已接受素材（相册 + 素材包）”按钮与结果提示。

### 1.7 计划编辑与多项目管理（本轮完成）
- 新增 `domain/plan/PlanEditor` 纯 Kotlin 编辑内核：项目元信息更新、镜头编辑（标题/目的/要求/必需）、添加镜头（插入到当前镜头后）、删除镜头（保留至少 1 个镜头）、上下移动镜头、项目重命名；除重命名外所有镜头编辑都会递增 `planVersion` 并刷新 `updatedAt`，镜头顺序自动重排。
- `ProjectStore` 新增 `listProjects()`，`JsonProjectStore` 读取每个项目最新 `plan.vN.json`，按 `updatedAt` 倒序返回；新增 `ProjectSummary`（标题/简介/版本/状态/更新时间/镜头数/必需镜头数）。
- `LiveViewModel` 新增：
  - 镜头编辑 `updateShotInPlan / addShotToPlan / deleteShotFromPlan / moveShotInPlan`：保存新快照、重新绑定 DirectorEngine/Coverage、重启 Live 分析并刷新项目列表；
  - `openProject(projectId)`：切换项目（重置会话/缓存/主体选择，载入目标项目/Takes/Overrides，绑定并启动分析）；
  - `renameProject`、`deleteProject`（当前项目删除时清空并回到新拍摄界面）；
  - `refreshProjects`、`addReferenceImage/removeReferenceImage`、`onSingleShotModeChange`；
  - 生成计划时把参考图 URI 列表与 `SINGLE_SHOT`（单镜头直拍）传给 `CreativeIntent`；LLM prompt 增加“只规划 1 个 Shot”，模板兜底也支持单镜头。
- `计划/详情` UI 新增：
  - “项目列表 / 切换项目”按钮 → 项目列表对话框（显示版本、必需/总镜头数、更新时间、当前标记；支持切换、重命名、删除）；
  - “镜头清单编辑”卡片：逐镜头显示标题、景别/角度/必需属性，支持改（弹窗编辑标题/目的/要求/必需）、上移/下移、删除、添加镜头；
  - 任务卡片新增参考图选择（系统文件选择器，持久化 URI 权限；可移除/显示数量）与“单镜头直拍”开关。
- 单测：`PlanEditorTest` 4 项、`JsonProjectStoreTest.listProjects` 1 项、`ProjectPlanServiceTest.singleShotMode` 1 项；全量 **129 tests, 0 failed / 2 skipped**。
- 真机（PLV110）：打开项目列表可见 3 个项目并成功切换项目；在旧项目上执行“添加镜头”后 `planVersion 1 → 2`、必需镜头 `3/4 → 4/5`、新镜头出现在列表中；随后切换回用户项目 `操场全景建立镜头`，CameraX/分析链路正常、无 FATAL。
- 说明：参考图当前仅选择并传入计划 prompt（作为 URI 列表），尚未把参考图内容送入 VLM/LLM 多模态输入；标记为后续增强。

### 1.6 2D 感知与构图提示接入 CameraX 主拍摄链路（本轮完成）
- `CameraXController` 的分析帧间隔从 1000ms 调整为 300ms，本地感知约 3.3fps 运行；`LiveAnalysisCoordinator` 仍保持 1s 请求节流，不增加 VLM 调用成本。
- `LiveViewModel` 持有 `MlKitSubjectDetector` 与 `ImuSensorController`，在每帧回调中异步启动 ML Kit Pose 检测（单飞行，失败/无人物不影响 VLM 与相机）；`ObservedSubject2D` + `ImuAttitude` 输入 `CompositionEvaluator`，结果写入 `LiveUiState.subjects2D/composition/imuAttitude/selectedSubjectId`。
- 点击取景器：先尝试命中检测到的 2D 主体框并设为 `isUserSelected` 主体（`selectSubjectAt`），再执行原有对焦；构图规则优先评估被选主体。
- HUD：在建议气泡下方新增单行 `CompositionHintChip`（如“2D 构图良好 · 主体 60% · 头顶 15%”或第一条构图问题提示），横屏限制宽度 360dp；不新增识别框，避免遮挡取景画面。
- 单元测试：`CompositionEvaluatorTest` 4 项、`Subject2DTrackerTest` 2 项；全量 **123 tests, 0 failed / 2 skipped**。
- 真机：最新 APK 已安装，CameraX/VLM 链路运行无 ML Kit/FATAL 异常；当前镜头中没有人物入镜，因此构图提示条尚未在真机出现，需对着人物/人体照片补一次视觉确认。

### 1.6 真机验证记录
- 能力：`arcoreAvailability=SUPPORTED_INSTALLED`、`spatialTier=AR_DEPTH`、`depthMode=AUTOMATIC`、`configSupported=true`、`imuSensorAvailable=true`、`subjectDetector=mlkit-pose`。
- 相机配置：`640x480 / 1280x720 / 1920x1080 @30fps` 后置可选；当前模式 `image=640x480, texture=1920x1080`；`depthSensor=DO_NOT_USE`（运动视差深度）。
- 跟踪：`tracking=TRACKING/NONE`；内参 `fx=438.7 fy=439.0 cx=319.7 cy=240.2`；640×480 YUV420 相机帧可转 JPEG。
- 深度：`depth16=160x90 format=48` 有数据，重采样后 640×480；rawConfidence 160×90 → 640×480 Y8。
- 24 秒观测数据包：`frames=47, depth=39, keyframes=41, truncated=false`，adb pull 112 文件约 34.5MB；验证 `tracking=TRACKING` 39 帧、深度值约 3501mm、置信度最大 93、keyframe `FF D8 FF E0` 合法 JPEG。
- 单测：**130 tests, 0 failed / 2 skipped**（128 常规 + 2 opt-in skipped）。

### 1.9 SpatialGuidanceState 注入、AR_3D 状态流转、真机导出与 3 分钟稳定性复核（本轮完成）
- **空间状态注入与 AR_3D 流转（NoOp/Mock 可用）**：
  - `DirectorEvent`/`PhaseReducer`/`DirectorEngine` 新增 `EnterAr3D`、`Enter2DFineTune(reason)`；`TrackingLost` 会降级 `runtimeMode=CAMERA_2D`；`EnterAr3D` 仅在 POSITIONING/READY_TO_CAPTURE 且有 shot 时生效，并设置 `AR_3D/TRACKING/guidanceEnabled=true`；`Enter2DFineTune` 切回 `CAMERA_2D/UNKNOWN/guidanceEnabled=false`。
  - `LiveViewModel` 启动时用 `ArCoreCapabilityProbe.probeAvailability()` 调用 `spatialEngine.resetSession`，并收集 `container.spatialEngine.guidanceState` 写入 `LiveUiState.spatialGuidance`；根据第二部分契约映射：`NAVIGATING/SEARCHING_CANDIDATE + TRACKING -> EnterAr3D`，`ARRIVED_FOR_2D_FINE_TUNE -> TargetReached + Enter2DFineTune`，`DEGRADED_TRACKING_LOST -> TrackingLost`，`NO_VALID_CANDIDATE -> Enter2DFineTune`。
  - `LiveUiState.spatialGuidance` 接入 HUD 与详情：`计划/详情` 新增“空间导演状态（第二部分契约）”卡片，显示 phase/tracking/mapVersion/候选评分/导航距离/降级原因；HUD 在 `phase != INACTIVE` 时显示 `空间导航：...` 提示条（NoOp 下不显示）。
  - 单测：`enterAr3DThenArrivalSwitchesTo2DFineTune`、`trackingLossDemotesReadyAndClearsGuides` 增加 `CAMERA_2D` 断言；全量 **130 tests, 0 failed / 2 skipped**。真机详情页实测显示 `phase=INACTIVE · tracking=UNKNOWN · mapVersion=0` 与 `SpatialEngine NoOp: waiting for spatial-core implementation`。
- **真机素材导出验收**：
  - 切到旧测试项目 `操场全景拍摄计划`（planVersion 2）实拍照片 → 接受 Take（coverage `1/4`）→ 点击“导出已接受素材”。
  - 生成素材包 `exports/project-f068...-20261217-230725/`：`media/take-9e3e35fa...jpg`、`manifest.json`、`manifest.md`；相册生成 `/sdcard/Pictures/SceneCue/操场全景拍摄计划_take-9e3e35f.jpg`（约 1.68MB）。验证后切回用户项目 `操场全景建立镜头`。
- **3 分钟稳定性复核（静态场景）**：
  - CameraX + 真实 DeepSeek 连续运行 188s，每 15s 采样一次共 10 次；Activity 始终保持前台；预览 frameId 3 秒内从 991 → 1011，分析对应 frameId 964 → 978（请求持续完成并更新）；`adb logcat` 精确搜索 `FATAL EXCEPTION` 为 0。
  - 说明：本次仅静态桌面场景、未做移动相机/录像并发压力；完整的移动场景 + 录像并发 3 分钟复核仍建议后续补测。

### 1.10 空间观测契约收紧、真机元数据验证与参考图多模态输入（本轮完成）
- **契约修订**（`spatial/contract/SpatialContract.kt`）：
  - `DepthBuffer` 改为不可变类：构造时防御性复制 `depthMm/confidence`，仅暴露 `depthAt/confidenceAt/copyDepthMm/copyConfidence/depthCount/hasConfidence`，外部修改原数组或导出副本不会影响已有观测；
  - `SpatialObservationFrame` 改为不可变类：`planes` 与 `subjects2D` 使用 `Collections.unmodifiableList` 且构造时防御性复制，关键帧 JPEG 仅在构造时复制、getter 返回新副本，避免跨线程异步建图/渲染时被原调用方修改；
  - 新增 `RgbFrameMetadata`（width/height/rotationDegrees/归一化 crop 四边/lensProfileId/timestampNs）、`DepthAlignmentMetadata`（对齐模式、源/目标尺寸、depth/confidence 时间戳、是否对齐、相对 RGB 时间差 ms）、`CalibrationMetadata`（坐标系、CV 相机轴、calibrationVersion、畸变模型/系数）、`SpatialSessionState`（INACTIVE/INITIALIZING/RUNNING/PAUSED/DEGRADED/ERROR）、`SpatialObservationQuality`（tracking、sessionState、rgbAvailable、depthAvailable、depthValidRatio、depthConfidenceMean、depthConfidenceHighRatio、rgbDepthTimestampDeltaMs、timestampsAligned、depthToRgbAligned）；
  - `SpatialCapabilities` 明确仅表示设备能力；会话状态与逐帧质量分别由 `sessionState`/`quality` 和观测帧携带，避免“设备支持 Depth 就默认当前帧可靠”。
- **ARCore 真机数据填充与验证**：
  - `ArCoreObservationMapper` 采集 RGB 图像 timestamp、cropRect 归一化、`arcore-cpu-640x480-raw` lensProfileId；采集 depth/confidence 各自 `Image.timestamp`；计算深度有效像素比例、置信度均值/高置信比例（>=128）；输出 `DepthAlignmentMetadata` 与 `SpatialObservationQuality`；
  - 探针报告新增 `metadata=` 行：真机实测（新开会话并缓慢移动相机）`rgbTs=depthTs=confTs`、`deltaMs=0.00`、`depthToRgbAligned=true`、`timestampsAligned=true`、`valid=1.00`，置信度随指向纹理/光线变化从 `confMean=0.01` 上升到 `confMean=0.35 / confHigh=0.31`；`calib=arcore-pinhole-cv-v1`。
  - **真实异常样本**：另一次长时间会话中观测到 RGB 时间戳持续前进而 depth/confidence 时间戳停滞（`deltaMs` 累积到约 79s），新字段正确标记 `timestampsAligned=false`；重新开启会话并移动相机后恢复 `deltaMs=0.00`，验证了“会话/帧质量必须单独评估、不能仅凭 AR_DEPTH 能力直接规划”；暗场帧也可出现 `valid=0.00 confMean=0.00`，同样被 quality 捕获；后续平面测试会话中还出现一次 `deltaMs=199.99ms / timestampsAligned=false`，同样被逐帧质量记录捕获；
- **ARCore 平面检测真机验证**：
  - 在纹理明显的地面/桌面场景缓慢横扫后，新会话报告 `planes=total=2 tracking=2`，离线数据包 `frames.jsonl` 的 `planes` 字段同步输出 2 个平面且生成 depth 文件（110.bin 等）；确认平面输出链路可用。
- **AR 录像边界与会话状态补齐**：
  - `ArCoreSessionController` 增加 `sessionState`（INITIALIZING/RUNNING/PAUSED/DEGRADED/INACTIVE/ERROR）并在探针报告输出；`open()` 失败时进入 ERROR，`pause()/close()` 更新状态。
  - 极短录制实测：点击 `AR录5s` 后约 0.3s 返回主界面触发 `onPause` 停止，结果 `success=true, muxed=true, hasVideo=true, hasAudio=true, durationMs=1216, bytes=964545`，视频与音轨仍正常合成；普通 5 秒录制在纹理场景实测输出约 3.9MB 视频。
  - 音频权限拒绝边界：ColorOS 禁止 adb `pm revoke/grant` 运行时权限（`SecurityException: Neither user 2000 nor current process has REVOKE_RUNTIME_PERMISSIONS`），无法用 adb 自动模拟拒权；需用户在系统设置中手动关闭麦克风权限后点 `AR录5s` 验证视频-only 回退。
  - 离线观测包 `frames.jsonl` 已写入 `sessionState/calibration/rgb/depthAlignment/quality`，并保持 depth/confidence/keyframe 文件导出；`ObservationDumpRecorder` 使用不可变副本读取。
- **参考图多模态输入**：
  - 新增 `platform/media/ReferenceImageLoader`：通过 ContentResolver 读取用户选择的参考图，最长边缩放到 768px、JPEG 75 重编码（失败返回 null）；
  - `SceneCuePlanService` 支持 `image_url` 多模态消息：已加载参考图会以 `data:image/jpeg;base64,...` 与文本一起发给模型，prompt 说明“已附上 N 张参考图，请结合图片内容理解主体、构图、风格与镜头需求”；加载失败则退回 URI 文本说明；
  - 单测 `referenceImagesAreSentAsMultimodalContent` 验证 payload 包含 `image_url`、base64 数据与数量提示。
- 单测：新增不可变性与元数据离线包断言、参考图多模态测试；全量 **132 tests, 0 failed / 2 skipped**（130 常规 + 2 opt-in skipped）。
- 真机：最新 APK 已安装；ARCore 探针使用新契约正常运行并输出 metadata/quality；返回 MainActivity 后用户项目与相机链路正常。

## 2. 第一部分尚未完成项（下一步）

1. **2D 构图真机人物入镜确认**：主链路已接入，但当前真机镜头无人物，`CompositionHintChip` 的实际人物框/构图提示显示还需用人物入镜复测一次。
2. **移动场景 + 录像并发 3 分钟复核**：静态 188s 真实 API 稳定性已通过；移动相机/光线变化/遮挡 + 录制并发压力仍需专项复核。
3. **真实 ASR**：`SpeechInput` 仍为 `UnavailableSpeechInput`；当前 PLV110 无系统 RecognitionService，需接云端/离线 ASR + VAD。
4. **真实 SpatialEngine 与 VirtualPreviewPacket 联调**：第一部分契约（含元数据/不可变封装/质量分层）、NoOp 注入、AR_3D 状态流转与 HUD 消费已就绪；等待第二部分 `:spatial-core` 算法与 `:spatial-viz` 渲染输出后替换 NoOp 并联调 `applySemanticRanking`。
5. **BackendProvider 与密钥安全**：当前仍为 debug 直连 API Key，正式交付前替换为后端短期凭证并移除 release 直连路径。
6. **`:spatial-core` 模块抽离**：契约目前位于 `:app` 纯 Kotlin 包，后续按 M0 抽独立模块。
7. **AR 视频录制边界**：5 秒与约 1.2 秒短录制均已验证视频+音频 mux 成功；需人工在系统设置关闭麦克风权限验证音频拒权回退（adb 无权修改运行时权限），mux 失败强制回退视频-only 仍未实机注入测试。

## 3. 复现命令

```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-17.0.15.6-hotspot"
$env:ANDROID_HOME = "C:\Users\FISHROSE\AppData\Local\Android\Sdk"
.\scripts\run-gradle.bat :app:testDebugUnitTest :app:assembleDebug
```

应用内入口：`API 设置` → `打开 ARCore 空间能力探针（G2-A）`。  
报告：`files/ar_probe_report.txt`；离线观测包：`/storage/emulated/0/Android/data/com.scenecue/files/observation_dumps/`；AR 录制测试：`/storage/emulated/0/Android/data/com.scenecue/files/ar_record_test.mp4`。
