# SceneCue Data Schema v1

**版本：** 1.0（G0 冻结候选）  
**日期：** 2026-12-15  
**适用范围：** Project/Scene/Shot/Take/Coverage 的数据协议；与 [总体方案 v3](<./SceneCue_通用AI影像导演_总体方案_v3.md>) 和 [G0 工程启动规范](<./SceneCue_G0_工程启动规范.md>) 配套。  
**规范形式：** Kotlin 数据类为唯一真源（kotlinx.serialization）；JSON 为线格式/文件格式。若后端使用其他语言，应从这份 schema 生成/同步，不另手写一套。

---

## 1. 约定

### 1.1 基本类型

| 约定 | 规则 |
|---|---|
| ID | 运行时使用 UUID 字符串；测试/文档示例可用可读字符串 |
| 时间 | 计划/记录时间用 `Long` 毫秒时间戳（Unix epoch）；实时/编码用 `Long` 纳秒单调时钟 |
| 时长 | `Long` 毫秒；比值/分数用 `Float`（0.0–1.0）或 Int 百分比 |
| 枚举 | 线格式用 `UPPER_SNAKE_CASE`；未知枚举值必须报错，不静默降级 |
| 可选字段 | 使用 Kotlin 可空类型 + 默认值；必填字段不设默认值 |
| 列表 | 默认空列表，不返回 null |
| 版本 | `schemaVersion` 固定 `"1.0"`；`planVersion` 是用户可见计划的修订号，从 1 递增 |
| 未知字段 | JSON 解析使用 `ignoreUnknownKeys = true` 以兼容未来字段；但未知枚举仍报错 |
| 单位 | 距离/高度用米，焦距用毫米，时间用上述单位；字段名带单位后缀时以字段名为准 |

### 1.2 Plan 与 Progress 分离

- **计划数据（持久化、可版本化）**：`Project`、`Subject`、`Scene`、`Shot`、`Project.planVersion`；
- **素材数据（持久化）**：`Take`（含文件、状态、拍摄元数据、质量/语义分析）；
- **派生状态（不持久化为真源，可缓存）**：`ShotProgress`、`CoverageReport`；
- **运行态（DirectorEngine 内存/会话态）**：当前阶段、当前 Scene/Shot、最近决策、用户反馈、设备降级模式等。

用户关注的 Shot“拍摄状态”和“关联 Take”属于运行态/素材态，由 `ShotProgress` 表达，由 `CoverageManager` 从 `Take` 派生。`Shot` 本身只保存计划字段，避免“计划”和“素材”形成两份真源。UI 可使用 `ShotView(shot, progress)` 聚合展示。

### 1.3 计划版本规则

1. 任何用户可见的计划变化（增删 Scene/Shot、修改镜头要求、顺序、主体、必需性、风格/时长等）都会使 `Project.planVersion + 1`；
2. 每次版本变化写一份不可变计划快照（见 G0 规范中的 `ProjectStore` 存储布局）；
3. `Take.planVersion` 记录拍摄时对应的计划版本；
4. `CoverageManager` 遇到 `Take.planVersion != Project.planVersion` 时，将该 Take 标记为 `stale`，要求用户复看，不能静默算作已覆盖；
5. 计划快照保留旧版本，用于复看旧素材与回溯；不要求无限保留，但 G0 至少保留当前版本和上一版本。

---

## 2. 枚举

```kotlin
enum class ProjectStatus { DRAFT, ACTIVE, REVIEWING, COMPLETED, ARCHIVED }

enum class ShotMediaType { VIDEO, PHOTO }

enum class ShotType {
    WIDE, MEDIUM, CLOSE_UP, EXTREME_CLOSE_UP, DETAIL,
    TWO_SHOT, OVER_THE_SHOULDER, POV, OTHER
}

enum class ShotAngle { EYE_LEVEL, HIGH_ANGLE, LOW_ANGLE, OVERHEAD, OTHER }

enum class SubjectKind { PERSON, OBJECT, GROUP, PLACE, OTHER }

enum class TakeStatus { PENDING_REVIEW, ACCEPTED, REJECTED, NEEDS_RETAKE }

enum class ShotOverrideStatus { SKIPPED }

enum class CoverageStatus {
    NOT_STARTED,
    IN_PROGRESS,
    PENDING_REVIEW,
    COVERED,
    NEEDS_RETAKE,
    SKIPPED,
    OPTIONAL_UNCOVERED
}

enum class CameraMode { AR_3D, CAMERA_2D, IMPORTED }

enum class TrackingStatus { TRACKING, PAUSED, STOPPED, LOST, UNKNOWN }

enum class DirectorPhase {
    PLANNING, SCOUTING, POSITIONING, READY_TO_CAPTURE,
    CAPTURING, REVIEWING, SHOT_COMPLETED, NEXT_SHOT,
    PROJECT_REVIEW, COMPLETED, PAUSED
}

enum class RuntimeMode { AR_3D, CAMERA_2D, MANUAL }
```

---

## 3. 核心数据类

> 包名建议：`com.scenecue.domain.model`。以下类均使用 `kotlinx.serialization.Serializable`。

### 3.1 Project

```kotlin
@Serializable
data class Project(
    val id: String,
    val schemaVersion: String = "1.0",
    val title: String,
    val brief: String,
    val goal: String,
    val style: String? = null,
    val targetDurationSec: Int? = null,
    val audience: String? = null,
    val constraints: ProjectConstraints = ProjectConstraints(),
    val subjects: List<Subject> = emptyList(),
    val scenes: List<Scene> = emptyList(),
    val planVersion: Int = 1,
    val status: ProjectStatus = ProjectStatus.DRAFT,
    val createdAt: Long,
    val updatedAt: Long
)

@Serializable
data class ProjectConstraints(
    val locationHint: String? = null,
    val indoor: Boolean? = null,
    val maxParticipants: Int? = null,
    val equipmentNote: String? = null,
    val notes: String? = null
)
```

**说明：**

- `brief`：用户的创作意图原文/要求；
- `goal`：导演/规划器归一化后的作品目标；
- `style`、`targetDurationSec`、`audience`：作品级约束；
- `subjects`：作品涉及的主体；Shot 的 `targetSubjectIds` 引用这里；
- `scenes`：场景/叙事段；每个 Scene 内包含 Shot；
- `planVersion`：计划修订号；`status` 是作品级运行状态（可更新，不替代计划版本）。

### 3.2 Subject

```kotlin
@Serializable
data class Subject(
    val id: String,
    val projectId: String,
    val name: String,
    val kind: SubjectKind,
    val description: String? = null,
    val referenceAssetIds: List<String> = emptyList()
)
```

- `referenceAssetIds`：参考图/参考片段（可选）；
- 运行时的 3D 锚点、主体框、置信度属于 `SpatialWorld`/`LocalPerception` 的运行态，不写进计划里的 Subject；
- 主体 ID 必须稳定：同一主体在项目内使用同一 ID。

### 3.3 Scene

```kotlin
@Serializable
data class Scene(
    val id: String,
    val projectId: String,
    val order: Int,
    val title: String,
    val narrativeRole: String? = null,
    val description: String? = null,
    val locationHint: String? = null,
    val timeOfDay: String? = null,
    val participantSubjectIds: List<String> = emptyList(),
    val continuity: SceneContinuity = SceneContinuity(),
    val shots: List<Shot> = emptyList()
)

@Serializable
data class SceneContinuity(
    val notes: String? = null,
    val keepParticipantContinuity: Boolean? = null
)
```

- `order`：Scene 在作品中的顺序；
- `narrativeRole`：如“开场/背景介绍/采访/实践过程/总结”；
- `participantSubjectIds`：该场景涉及的主体（必须存在于 Project.subjects）。

### 3.4 Shot（计划字段）

```kotlin
@Serializable
data class Shot(
    val id: String,
    val sceneId: String,
    val order: Int,
    val title: String,
    val purpose: String? = null,
    val mediaType: ShotMediaType = ShotMediaType.VIDEO,
    val required: Boolean = true,
    val priority: Float = 0.5f,
    val targetSubjectIds: List<String> = emptyList(),
    val shotType: ShotType,
    val angle: ShotAngle = ShotAngle.EYE_LEVEL,
    val framing: FramingSpec = FramingSpec(),
    val durationRange: DurationRange? = null,
    val actionDescription: String? = null,
    val requirements: List<String> = emptyList(),
    val continuity: ShotContinuity = ShotContinuity(),
    val camera: CameraRequirements = CameraRequirements(),
    val acceptanceNotes: List<String> = emptyList()
)

@Serializable
data class FramingSpec(
    val subjectFrameRatioMin: Float? = null,
    val subjectFrameRatioMax: Float? = null,
    val headroomRatioMin: Float? = null,
    val ruleOfThirds: Boolean? = null,
    val notes: String? = null
)

@Serializable
data class DurationRange(
    val minMs: Long,
    val maxMs: Long
)

@Serializable
data class ShotContinuity(
    val keepDialogueAxis: Boolean? = null,
    val keepScreenDirection: Boolean? = null,
    val relatedShotIds: List<String> = emptyList(),
    val notes: String? = null
)

@Serializable
data class CameraRequirements(
    val fixedFocalLengthMm: Float? = null,
    val allowZoom: Boolean = false,
    val preferredCameraHeightM: Float? = null,
    val minDistanceM: Float? = null,
    val maxDistanceM: Float? = null
)
```

**字段说明：**

| 用户提出的要求 | 对应字段 |
|---|---|
| 镜头 ID、所属 Scene ID | `id`、`sceneId` |
| 主体 ID | `targetSubjectIds` |
| 景别、角度、构图约束 | `shotType`、`angle`、`framing` |
| 目标时长、优先级 | `durationRange`、`priority` |
| 拍摄要求 | `requirements`、`actionDescription`、`acceptanceNotes` |
| 机位规划要求 | `camera`（焦距/高度/距离）+ `framing` + `angle` |
| 拍摄状态、关联 Take | 不放计划里；由 `ShotProgress`（见 3.5）派生 |
| 顺序、必需/可选 | `order`、`required` |

**约束：**

- `priority` 范围 0.0–1.0；
- 视频镜头的 `durationRange` 建议非空；照片为 null；
- `required = true` 表示 G1 验收的必需镜头；可选镜头不参与基础验收门槛；
- `order` 在同一 Scene 内唯一；Scene 的 `order` 在同一 Project 内唯一；
- `durationRange.minMs <= maxMs`；
- `framing` 的 min/max、headroom 值范围为 0.0–1.0；
- `camera.minDistanceM <= maxDistanceM`。

### 3.5 ShotProgress（派生）

```kotlin
@Serializable
data class ShotProgress(
    val shotId: String,
    val sceneId: String,
    val required: Boolean,
    val status: CoverageStatus,
    val takeIds: List<String> = emptyList(),
    val acceptedTakeIds: List<String> = emptyList(),
    val staleTakeIds: List<String> = emptyList(),
    val updatedAt: Long
)
```

**派生规则（CoverageManager 唯一负责）：**

1. 没有任何 Take：`NOT_STARTED`；
2. 有 Take 但未确认：`PENDING_REVIEW`；
3. 有已接受 Take：`COVERED`（同时检查 stale：若存在 `planVersion` 不一致的接受 Take，计入 `staleTakeIds`；是否仍算覆盖由 CoverageManager 规则决定，G0 必须要求复看）；
4. 有明确的拒绝/重拍标记：`NEEDS_RETAKE`；
5. 用户在当前计划版本中跳过（`ShotOverride.status == SKIPPED`）且没有当前版本 accepted Take：`SKIPPED`；
6. 可选镜头没有接受素材：`OPTIONAL_UNCOVERED`；
7. 正在拍摄/已有进行中状态：`IN_PROGRESS`。

**UI 聚合：**

```kotlin
@Serializable
data class ShotView(
    val shot: Shot,
    val progress: ShotProgress
)
```

### 3.6 ShotOverride（人工跳过记录）

用户跳过镜头是人工决定，不能只存在于某次内存状态里；否则重启或换设备后，`CoverageStatus.SKIPPED` 无法复现。G0 把它记录为单独的数据对象：

```kotlin
@Serializable
data class ShotOverride(
    val projectId: String,
    val sceneId: String,
    val shotId: String,
    val planVersion: Int,
    val status: ShotOverrideStatus,
    val reason: String? = null,
    val updatedAt: Long
)
```

- 只对 `planVersion` 匹配的当前计划生效；旧版本 override 不参与覆盖计算；
- 当前实现只有 `SKIPPED`；后续可扩展人工标记/锁定等；
- 若同一 Shot 在当前版本中又收到了已接受的 Take，则以已接受 Take 为准（`COVERED`），override 不覆盖用户后来的拍摄结果；
- `CoverageManager` 是 `SKIPPED` 的唯一计算者；UI 不直接写状态。

### 3.7 Take（素材）

```kotlin
@Serializable
data class Take(
    val id: String,
    val projectId: String,
    val sceneId: String,
    val shotId: String,
    val planVersion: Int,
    val assetUri: String,
    val mediaType: ShotMediaType,
    val durationMs: Long? = null,
    val recordedAt: Long,
    val capture: CaptureMeta? = null,
    val quality: TakeQuality? = null,
    val semantic: TakeSemantic? = null,
    val status: TakeStatus = TakeStatus.PENDING_REVIEW,
    val userNote: String? = null
)

@Serializable
data class CaptureMeta(
    val cameraMode: CameraMode,
    val arMapVersion: Int? = null,
    val poseTrackPath: String? = null,
    val hasAudio: Boolean = false,
    val startMonotonicNs: Long? = null,
    val endMonotonicNs: Long? = null,
    val trackingAtStart: TrackingStatus? = null,
    val trackingAtEnd: TrackingStatus? = null,
    val intrinsics: CameraIntrinsics? = null,
    val error: String? = null
)

@Serializable
data class CameraIntrinsics(
    val fx: Float,
    val fy: Float,
    val cx: Float,
    val cy: Float,
    val width: Int,
    val height: Int
)

@Serializable
data class TakeQuality(
    val sharpness: Float? = null,
    val exposureScore: Float? = null,
    val stabilityScore: Float? = null,
    val subjectInFrame: Boolean? = null,
    val analyzedAt: Long? = null
)

@Serializable
data class TakeSemantic(
    val summary: String? = null,
    val intentMatch: Float? = null,
    val issues: List<String> = emptyList(),
    val model: String? = null,
    val promptVersion: String? = null,
    val analyzedAt: Long? = null,
    val confidence: Float? = null
)
```

**说明：**

- `assetUri` 指向实际素材文件；G0 建议由 `AssetStore` 解析为 app 私有目录下的相对路径/URI；
- `planVersion` 为该 Take 拍摄时的计划版本；旧版本 Take 在计划升级后标记 stale；
- `capture.cameraMode` 区分 AR 3D 采集、CameraX 2D 采集、导入素材；
- `capture.poseTrackPath` 指向该 Take 的位姿/时间戳 sidecar（JSON），格式见 3.7；
- 一条 Take 只属于一个 Shot；如果未来从一条长素材切出多个镜头，新增 `TakeSegment`，不要破坏现有字段语义；
- `status` 是用户确认/拒绝/重拍的操作结果，不是自动质量结论。

### 3.8 PoseSample（AR 录取 sidecar）

```kotlin
@Serializable
data class PoseTrack(
    val takeId: String,
    val cameraMode: CameraMode,
    val startMonotonicNs: Long,
    val endMonotonicNs: Long? = null,
    val samples: List<PoseSample> = emptyList()
)

@Serializable
data class PoseSample(
    val monotonicNs: Long,
    val arFrameTimestampNs: Long? = null,
    val tracking: TrackingStatus,
    val tx: Float,
    val ty: Float,
    val tz: Float,
    val qx: Float,
    val qy: Float,
    val qz: Float,
    val qw: Float,
    val intrinsics: CameraIntrinsics? = null
)
```

- 采样频率 G0 建议 10Hz（每 100ms）或每个编码帧；记录实际采样数；
- `monotonicNs` 用 `System.nanoTime()` 作为统一时间基；
- 若能从 ARCore `Frame.timestamp` 建立偏移，则同时保存 `arFrameTimestampNs`；保存两套时间基的映射，便于追溯；
- 音频/视频共用 `monotonicNs` 起始时间，Take 的 `startMonotonicNs` 与之对齐；
- 该文件由 `CaptureManager` 生成，G0 可先用 JSON，后续数据量大时换二进制/采样压缩。

### 3.9 CoverageReport（派生）

```kotlin
@Serializable
data class CoverageReport(
    val projectId: String,
    val planVersion: Int,
    val generatedAt: Long,
    val requiredTotal: Int,
    val requiredCovered: Int,
    val optionalTotal: Int,
    val optionalCovered: Int,
    val scenes: List<SceneCoverage> = emptyList(),
    val missingRequiredShotIds: List<String> = emptyList(),
    val missingOptionalShotIds: List<String> = emptyList(),
    val staleTakeIds: List<String> = emptyList()
)

@Serializable
data class SceneCoverage(
    val sceneId: String,
    val requiredTotal: Int,
    val requiredCovered: Int,
    val optionalTotal: Int,
    val optionalCovered: Int,
    val shots: List<ShotProgress> = emptyList()
)
```

- `requiredCovered` 只统计 `required = true` 且状态为 `COVERED` 的 Shot；
- `optionalCovered` 单独统计，不作为 G1 基础验收门槛；
- `missingRequiredShotIds` 是所有尚未覆盖的必需 Shot；
- `staleTakeIds` 用于提醒用户计划变更后需要复看的素材。

---

## 4. 关系与约束

```text
Project 1 ── * Scene 1 ── * Shot 1 ── * Take
  │                         │
  └── * Subject * ──────────┘ (Shot.targetSubjectIds)

CoverageReport / ShotProgress = 由 Project + Takes 派生
```

必须满足：

1. `Project.scenes[].projectId == Project.id`；`Scene.shots[].sceneId == Scene.id`；
2. `Shot.targetSubjectIds` 中的每个 ID 都必须存在于 `Project.subjects`；
3. `Scene.participantSubjectIds` 同理；
4. Scene/Shot 的 `order` 在各自父级内唯一；
5. `Shot.required` 的数量、G1 验收规则由上层使用（G1 要求 3 个必需 + 1–2 个可选，见 G0 规范）；
6. `Take.projectId/sceneId/shotId` 与计划快照一致；若计划快照已不存在，标记为 stale 并拒绝静默覆盖；
7. `Take.planVersion` 必须对应已存在的计划快照；
8. 只有 `Take.status == ACCEPTED` 的 Take 才算 `acceptedTakeIds`；`PENDING_REVIEW`、`REJECTED`、`NEEDS_RETAKE` 不算覆盖；
9. `CoverageReport`/`ShotProgress` 不是持久化真源；每次从计划+Take 计算，缓存必须带 `planVersion` 和 `generatedAt`；
10. 任何计划变化都必须生成新的 `planVersion` 快照，不能在旧快照上原地改。
11. `ShotOverride` 以 `(shotId, planVersion)` 为作用域；只有当前 `planVersion` 的 override 参与覆盖计算；
12. 同一 Shot 既有当前版本 accepted Take 又有 `SKIPPED` override 时，以 accepted Take 为准（记为 `COVERED`），避免覆盖用户后来的实际拍摄。

---

## 5. JSON 示例（节选）

### 5.1 Project（1 个 Scene，3 个必需 Shot + 1 个可选 Shot）

```json
{
  "id": "project-demo-001",
  "schemaVersion": "1.0",
  "title": "校园舞台短片",
  "brief": "拍一段 30 秒校园演出短片，突出主唱和现场氛围",
  "goal": "舞台演出短片",
  "style": "自然、纪实",
  "targetDurationSec": 30,
  "subjects": [
    {"id": "subject-singer", "projectId": "project-demo-001", "name": "主唱", "kind": "PERSON"}
  ],
  "scenes": [
    {
      "id": "scene-stage",
      "projectId": "project-demo-001",
      "order": 1,
      "title": "舞台演出",
      "narrativeRole": "开场与主体",
      "shots": [
        {
          "id": "shot-wide",
          "sceneId": "scene-stage",
          "order": 1,
          "title": "舞台全景",
          "mediaType": "VIDEO",
          "required": true,
          "priority": 0.8,
          "targetSubjectIds": ["subject-singer"],
          "shotType": "WIDE",
          "angle": "EYE_LEVEL",
          "durationRange": {"minMs": 3000, "maxMs": 6000},
          "requirements": ["舞台和观众都要有"],
          "camera": {"fixedFocalLengthMm": 26.0, "minDistanceM": 3.0, "maxDistanceM": 8.0}
        },
        {
          "id": "shot-medium",
          "sceneId": "scene-stage",
          "order": 2,
          "title": "主唱中景",
          "mediaType": "VIDEO",
          "required": true,
          "priority": 0.9,
          "targetSubjectIds": ["subject-singer"],
          "shotType": "MEDIUM",
          "angle": "EYE_LEVEL",
          "durationRange": {"minMs": 3000, "maxMs": 5000},
          "framing": {"subjectFrameRatioMin": 0.2, "subjectFrameRatioMax": 0.5, "ruleOfThirds": true}
        },
        {
          "id": "shot-close",
          "sceneId": "scene-stage",
          "order": 3,
          "title": "主唱特写",
          "mediaType": "VIDEO",
          "required": true,
          "priority": 0.7,
          "targetSubjectIds": ["subject-singer"],
          "shotType": "CLOSE_UP",
          "angle": "LOW_ANGLE",
          "durationRange": {"minMs": 2000, "maxMs": 4000}
        },
        {
          "id": "shot-broll",
          "sceneId": "scene-stage",
          "order": 4,
          "title": "观众/灯光 B-roll",
          "mediaType": "VIDEO",
          "required": false,
          "priority": 0.4,
          "shotType": "DETAIL",
          "angle": "EYE_LEVEL",
          "durationRange": {"minMs": 1500, "maxMs": 3000}
        }
      ]
    }
  ],
  "planVersion": 1,
  "status": "DRAFT",
  "createdAt": 1765800000000,
  "updatedAt": 1765800000000
}
```

### 5.2 Take

```json
{
  "id": "take-001",
  "projectId": "project-demo-001",
  "sceneId": "scene-stage",
  "shotId": "shot-medium",
  "planVersion": 1,
  "assetUri": "projects/project-demo-001/media/take-001.mp4",
  "mediaType": "VIDEO",
  "durationMs": 4200,
  "recordedAt": 1765801000000,
  "capture": {
    "cameraMode": "AR_3D",
    "arMapVersion": 7,
    "poseTrackPath": "projects/project-demo-001/poses/take-001.json",
    "hasAudio": true,
    "trackingAtStart": "TRACKING",
    "trackingAtEnd": "TRACKING"
  },
  "status": "PENDING_REVIEW"
}
```

### 5.3 CoverageReport

```json
{
  "projectId": "project-demo-001",
  "planVersion": 1,
  "generatedAt": 1765802000000,
  "requiredTotal": 3,
  "requiredCovered": 1,
  "optionalTotal": 1,
  "optionalCovered": 0,
  "missingRequiredShotIds": ["shot-wide", "shot-close"],
  "missingOptionalShotIds": ["shot-broll"],
  "staleTakeIds": [],
  "scenes": [
    {
      "sceneId": "scene-stage",
      "requiredTotal": 3,
      "requiredCovered": 1,
      "optionalTotal": 1,
      "optionalCovered": 0,
      "shots": [
        {
          "shotId": "shot-wide", "sceneId": "scene-stage", "required": true,
          "status": "NOT_STARTED", "takeIds": [], "acceptedTakeIds": [], "updatedAt": 1765802000000
        },
        {
          "shotId": "shot-medium", "sceneId": "scene-stage", "required": true,
          "status": "COVERED", "takeIds": ["take-001"], "acceptedTakeIds": ["take-001"], "updatedAt": 1765802000000
        },
        {
          "shotId": "shot-close", "sceneId": "scene-stage", "required": true,
          "status": "NOT_STARTED", "takeIds": [], "acceptedTakeIds": [], "updatedAt": 1765802000000
        },
        {
          "shotId": "shot-broll", "sceneId": "scene-stage", "required": false,
          "status": "OPTIONAL_UNCOVERED", "takeIds": [], "acceptedTakeIds": [], "updatedAt": 1765802000000
        }
      ]
    }
  ]
}
```

---

## 6. 校验与测试要求（G0）

1. 为以上所有数据类写序列化/反序列化测试；
2. 对必填字段缺失、枚举非法、重复 ID、跨父级引用错误、Shot 顺序重复、durationRange 非法、priority 越界、framing 越界写负例测试；
3. `CoverageManager` 的计算测试：NOT_STARTED / PENDING_REVIEW / COVERED / NEEDS_RETAKE / SKIPPED / OPTIONAL_UNCOVERED；必需/可选统计；
4. 计划版本升级后的 stale 检测测试；
5. `Take.status` 变化后的覆盖重算测试；
6. 任何模块不得直接修改 `ShotProgress`/`CoverageReport`；只能由 `CoverageManager` 生成；
7. JSON 文件读写失败/部分写入要可恢复（临时文件+原子 rename），至少保持上一版可用。

## 7. 与 G0 数据存储的关系

- G0 不引入 Room；使用 `ProjectStore` 接口 + JSON 快照文件（见 G0 规范）；Room 可在多项目/查询/历史需求出现后替换，不影响本 schema；
- 计划快照路径、Take 元数据、素材文件和位姿 sidecar 的目录由 G0 规范定义；
- 所有持久化文件使用同一 `Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }` 配置，并做 schemaVersion 检查。

## 8. 后续扩展（不进入 G0）

- `TakeSegment`（一条长素材切分多个 Shot）；
- 参考素材/图片/视频的 `ReferenceAsset`；
- Scene/Shot 的更多连续性/轴线结构化约束；
- 自定义机器可检查的 acceptance criteria；
- 多语言、多次拍摄/多用户协作的字段；
- 计划合并/冲突解决（多人编辑）；
- 空间锚点持久化与跨会话地图。
