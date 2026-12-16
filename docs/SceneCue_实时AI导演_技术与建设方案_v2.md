# SceneCue 实时 AI 导演：技术与建设方案 v2

**版本：** v2（测试优先 / 可演示优先）  
**日期：** 2026-12-15  
**关联：** [原设计方案](<./SceneCue_AI摄影导演_软件设计方案_修订版(1).md>)、[30 天行动计划](<./SceneCue_赛题三对齐与30天行动计划.md>)、[P0 AR 探针](</C:/Users/FISHROSE/Desktop/软件创新/SceneCue_P0_ARProbe/README.md>)

**一句话：** 手机把视频或摄像头画面按帧交给多模态 API，API 返回“场景理解 + 一条可执行决策 + 自然语言回答”；先用视频模拟跑通完整 API 闭环，再把帧源换成实时摄像头；测试阶段允许把测试用 API Key 放手机端直连，正式阶段接入商家/服务商的商用 API 与自己的后端。

> **本版最重要的调整**
>
> 1. 当前主线收敛为“实时场景理解 → 决策 → 回答”，不再先用拍摄计划和粗剪铺开。
> 2. 从第一版起按帧流设计；视频文件只是帧源之一，不能做成“上传整段视频做总结”。
> 3. 明确测试版与正式版的 API 接入差异：
>    - **测试模式（当前）**：开发者测试 Key 可以放在手机端，App 直连模型 API，验证 UI、Prompt、延迟和成本；
>    - **正式模式**：使用商家/服务商的商用 API；App 不携带长期密钥，由自己的后端或商家后端代理调用。若商家提供 App SDK、应用签名或短期凭证，则遵循商家的安全规范。
> 4. 补齐后端、客户端、数据合约、评估指标和分阶段建设方法。

---

## 0. 本阶段的产品定位

SceneCue 面向没有系统摄影/剪辑经验、但愿意记录校园活动、旅行、毕业纪念等内容的年轻人。它的核心不是再做一个滤镜或剪辑模板，而是 **在现场“看见、理解、给出下一步”**：

- 看见当前画面；
- 理解用户想拍什么、当前镜头要求是什么；
- 给出一条可执行的动作；
- 用户不懂时可以用自然语言提问，得到有画面依据的回答。

当前阶段先做 **AI 实时导演能力**；空间机位搜索、ARCore 位姿/深度、虚拟预览、拍摄覆盖和粗剪，作为后续增强，不阻塞这条 API 闭环。

**M1（先做）**：视频模拟。导入/播放一段 15–30 秒视频，每秒取一帧调用 API，显示该时刻的决策和回答。  
**M2（再做）**：实时摄像头。把帧源换成 CameraX，每秒分析当前画面，叠加显示最新决策，并支持用户提问。  
**M3（后续）**：接入 P0 的 ARCore 位姿/深度和本地视觉检测，成为真正的空间导演；接入正式商家 API/后端，形成完整产品。

---

## 1. 目标、范围与验收

### 1.1 本阶段目标

1. 手机端可切换“视频模拟”和“实时摄像头”两种帧源；
2. 每秒最多调用一次多模态 API；自动分析输出结构化决策，用户提问输出自然语言回答；
3. 实时模式下摄像头预览不被网络请求阻塞；同一时间只有一个请求在途，过期结果丢弃；
4. 网络失败、API 超时、模型输出格式错误时能降级，不崩溃；
5. 能量化延迟、成功率、请求频率和 API 成本；
6. 测试版直接在手机配置测试 Key 即可跑；正式版换成商家 API/自己的后端时，App 业务层不改，只切换 Provider 实现。

### 1.2 本阶段不做

- 不先做 ARCore 局部建图、候选机位搜索、虚拟试拍；
- 不先做摄影覆盖、粗剪、字幕、配乐和导出；
- 不做 30fps 逐帧上传；
- 不把 VLM 当作测距仪，不让它输出精确米数；
- 不做语音双向实时对话（文本提问优先）；
- 不把测试 Key 带入正式发布包。

### 1.3 验收指标

| 项目 | 目标（先定目标，实测后修正） |
|---|---|
| 视频模拟 | 每秒最多 1 帧；连续 50 帧不出错；JSON 解析成功率 ≥95% |
| 首版 API 延迟 | 单帧请求 p50 约 1–2 秒，p95 ≤5 秒（以实测为准） |
| 实时模式 | 预览不卡顿；单请求在途；请求期间新帧被丢弃；30 分钟连续运行稳定 |
| 问答 | 能就当前帧回答“有什么问题/下一步怎么拍/主体是否入框”等问题，并给出依据 |
| 错误处理 | 断网、超时、401/429/5xx、非法图片、JSON 解析失败均有明确状态和降级 |
| 成本 | 记录每次请求的 token/耗时/费用；每设备每日有上限 |
| 隐私 | 上传有开关和明确提示；默认不长期保存原始帧 |
| 兼容 | 普通 Android 真机（minSdk 24）可安装；ARCore 不是运行前提 |

---

## 2. 用户体验与交互

### 2.1 视频模拟流程

1. 进入 Live 页面，选择/导入一段 15–30 秒视频；
2. 选择目标：例如“校园演出 30 秒短片”“拍一段中景舞台”“旅行日记封面”；
3. 开始播放，App 按播放时间每 1 秒取一帧；
4. 画面旁显示该时刻的分析卡片：场景、问题、建议动作、理由；用户可输入问题；
5. 卡片标注“基于 00:12 的画面”；请求处理中显示“分析中”；
6. 用户可暂停分析、关闭上传或只保留最近一条结果。

**视频模拟不是“视频总结”**：App 不会把整段视频一次性发给模型，而是按 1 秒节奏逐帧请求。这样才能验证真实延迟、丢帧和成本。

### 2.2 实时摄像头流程

1. 进入实时页面，授权相机；
2. 点“开始分析”；CameraX 预览正常，后台每秒取一帧；
3. 叠加层显示一条当前建议；用户可随时点“问一句”；
4. 用户移动后，新的分析覆盖旧建议；若请求还没回来，不重复发请求；
5. 点击“暂停”停止上传和分析；点击“停止”结束；
6. 显示“基于 X 秒前的画面”，避免用户把旧建议当实时；
7. 网络不可用时保留上一有效结果并显示“离线”，不阻断镜头。

### 2.3 决策与回答分开

- **自动分析（Decision）**：不需要用户说话，按固定频率返回一条可执行动作，例如：
  - 动作类型：`move` / `turn` / `height` / `wait` / `shoot` / `retake` / `ask`；
  - 内容：简短指令（“向右半步”“手机抬高一点”“可以开始拍”）；
  - 理由：画面依据（“主体太靠左”“头顶空间不足”）；
  - 优先级：0–1；
- **用户提问（Answer）**：用户问“现在的问题是什么/下一镜怎么拍/这个构图可以吗”，返回自然语言答案和依据；可以不返回动作；
- **一次只给一个最有价值的动作**；避免同时给五条建议。

### 2.4 用户可控

- 分析开关可随时关闭；
- 上传提示明确（“本帧会上传到云端分析”）；
- 可暂停、清除历史、退出；
- 用户自己判断是否采用建议；App 不是安全导航系统，不鼓励边看屏幕边走动；
- 显示依据和置信提示，但不把模型置信度当作硬安全结论。

---

## 3. 总体架构

### 3.1 测试模式与正式模式

```text
测试模式（当前，允许测试 Key 在手机端）
Android App ── HTTPS（单帧 JPEG + 目标/上下文）──> 服务商模型 API
   测试 Key 只放在 debug/内部安装包，不提交 Git，不进入正式包

正式模式（目标）
Android App ── HTTPS（自己的接口、短期设备 token）──> 自己的后端
                                                     └──> 商家/服务商商用 API
商家 Key、计费账号、Prompt 版本、限流都在后端

商家提供 App SDK/应用绑定凭证时
Android App ── 商家规定的 SDK/签名机制 ──> 商家服务（按商家安全规范）
```

### 3.2 组件

```text
Android 客户端
  ├─ FrameSource
  │    ├─ VideoFrameSource（视频模拟）
  │    └─ CameraFrameSource（CameraX 实时）
  ├─ FrameSampler：1fps、缩放、JPEG、时间戳
  ├─ ContextBuilder：目标、当前镜头、最近决策、本地信号、用户问题
  ├─ ApiClient：HTTPS、鉴权、超时、取消、错误映射
  ├─ DirectorEngine：单请求在途、冷却、防抖、过期丢弃、降级
  ├─ UiState / UI：预览、决策卡、回答、历史、调试面板
  └─ LocalSignals（后续）：主体检测、画质、ARCore 位姿/深度

后端（正式阶段）
  ├─ 鉴权 / 限流 / 设备额度
  ├─ Prompt 模板管理（版本化）
  ├─ Provider Adapter（DeepSeek / Qwen / 商家 API）
  ├─ 响应 JSON 校验、归一化、错误重试
  ├─ 监控：request_id、耗时、token、错误率
  └─ 可选：会话记录、反馈收集、缓存
```

### 3.3 一次自动分析的数据流

```text
Camera/Video 帧
  → 选择 1 帧（最多 1fps）
  → 缩到 512–768px，JPEG 编码
  → 附加 goal、current_shot、recent_decisions、local_signals
  → ApiClient 发请求
  → API 返回 JSON
  → 解析/校验
  → DirectorEngine 判断是否过期、是否需要冷却、是否是重复动作
  → UI 显示决策（+ 回答）
```

### 3.4 一次用户提问的数据流

```text
当前帧 + 当前目标/镜头 + 最近 1–2 条决策 + question
  → /ask（或同一 API 的 qa 分支）
  → 自然语言回答 + 依据
  → 显示在问答区，不覆盖自动决策，除非用户点“应用建议”
```

---

## 4. 数据合约与接口

### 4.1 请求体（App → 后端 / 测试直连时的统一逻辑）

```json
{
  "schema_version": "1.0",
  "session_id": "demo-20261215-001",
  "timestamp_ms": 1765800000000,
  "mode": "director",
  "goal": "拍一段校园演出 30 秒短片",
  "current_shot": {
    "shot_id": "S2",
    "shot_type": "medium",
    "target": "台上的主唱",
    "duration_s": 5
  },
  "recent_decisions": [
    {"action_type": "move", "instruction": "向右半步", "reason": "主体太靠左"}
  ],
  "local_signals": {
    "subjects": [],
    "camera_stable": true,
    "ar_pose": null
  },
  "question": null,
  "image_jpeg_base64": "..."
}
```

说明：

- `image_jpeg_base64` 为单帧 JPEG，建议长边 512–768px、质量 60–75；
- 只允许 1 张图；v1 不同时传多帧，后续才评估前后两帧；
- `recent_decisions` 最多 3 条，防止上下文膨胀；
- `local_signals` 现在可以为空/简化；后续接本地检测和 ARCore；
- `question` 非空时进入问答分支；自动分析时为 null。

### 4.2 响应体

```json
{
  "schema_version": "1.0",
  "request_id": "req-...",
  "scene": "舞台侧拍，主唱位于画面左侧",
  "issues": ["主体偏左", "头顶空间不足"],
  "decision": {
    "action_type": "move",
    "instruction": "向右半步，并略微抬高手机",
    "reason": "把左侧空白留给视线方向，同时给头顶留空间",
    "priority": 0.8
  },
  "answer": "当前构图可用，但人物太靠左，建议向右移动半步并稍微抬高手机。",
  "confidence": 0.7,
  "need_more_info": false,
  "meta": {
    "provider": "deepseek",
    "model": "deepseek-flash",
    "latency_ms": 1240,
    "prompt_version": "director-v1",
    "tokens": {"input": 0, "output": 0}
  }
}
```

- `decision` 可以为 `null`（例如用户只问了一个知识性问题）；
- 后端负责做 schema 校验和归一化；测试直连时客户端也要做同样校验；
- `meta` 方便调试、成本统计和 A/B 对比；不要把它直接展示成用户界面文案；
- 模型输出失败时返回明确错误码，不要返回一段无法解析的自由文本。

### 4.3 错误码

| 错误 | 含义 | 客户端行为 |
|---|---|---|
| `TIMEOUT` | 模型请求超时 | 保留上一有效结果；提示“分析较慢”，可重试 |
| `RATE_LIMIT` | 触发限流 | 降低频率/暂停；显示提示 |
| `AUTH` | Key 或 token 无效 | 停止分析，提示配置检查 |
| `BAD_IMAGE` | 图片为空/格式不支持/过大 | 跳过该帧，不重试 |
| `MODEL_ERROR` | 模型服务异常 | 冷却后重试，或切换备用模型 |
| `INVALID_RESPONSE` | 返回不是合法 JSON/不符合 schema | 记录并重试一次；仍失败则不展示决策 |
| `OFFLINE` | 客户端无网络 | 本地降级，保留上一结果 |

### 4.4 后端接口（正式阶段）

| 方法 | 路径 | 用途 |
|---|---|---|
| POST | `/v1/analyze` | 单帧自动分析，返回决策 |
| POST | `/v1/ask` | 当前帧问答 |
| POST | `/v1/feedback` | 用户对决策“有用/没用”的反馈（可选） |
| GET | `/health` | 健康检查 |

请求头：

```text
Authorization: Bearer <short-lived-device-token>
Content-Type: application/json
```

鉴权、限流、大小限制和额度都在后端做。正式版 App 不配置任何第三方模型 Key。

### 4.5 请求预算与限制建议

- 每设备最多 1 次请求/秒；默认 1 次/1–2 秒；
- 单请求图片 ≤1 张，建议 ≤300KB；
- 请求超时 8 秒（自动分析），问答可到 12 秒；
- 同一设备同时只允许 1 个自动分析请求在途；
- 服务端设置每设备每日请求上限和全局月预算；
- 所有时间戳由客户端提供，服务端以接收时间做辅助校验，丢弃过期请求。

---

## 5. 模型与 API 选择

### 5.1 候选模型

| 场景 | 首推 | 备选 | 说明 |
|---|---|---|---|
| 每秒单帧分析、决策、回答 | DeepSeek `deepseek-flash` | Qwen3-VL-Plus | `deepseek-flash` 当前文档支持 OpenAI 兼容 `chat/completions` 图片输入，支持 base64、`detail: "low"`，适合 1fps 级轮询；旧模型名 `deepseek-v4-flash-vision-exp` 不要再用 |
| 长视频/更强空间理解/结构化输出 | Qwen3-VL-Plus | 其他多模态模型 | 支持图片、视频输入和结构化输出；通常更重，适合离线评估或复杂问题 |
| 后期真正低延迟原生流式 | Gemini Live API 等 | 其他实时音视频 API | 支持双向音视频交互；国内访问、成本、合规需要单独验证，第一版不要上 |

**建议：** 第一版直接使用 `deepseek-flash` 作为默认 provider；代码里保留 Provider Adapter，后续可无痛换 Qwen/商家 API。模型名称、价格和可用性以调用时的官网文档为准。

### 5.2 为什么先用单帧，不做整段视频

- 实时摄像头天然是逐帧的，模拟阶段必须相同；
- 单帧请求延迟低、成本可控、可随时取消；
- 用户的场景与构图变化不快，1fps 足够观察“主体位置、入框、遮挡、构图”；
- 整段视频上传适合离线总结，不适合做“现在该怎么办”的实时指导；
- 后续若确实需要连续性，再评估“前后两帧”或本地目标跟踪，而不是一开始就传视频。

### 5.3 帧采样策略

- 目标：1fps；网络/模型慢时退到 0.5fps；
- 图片：长边 512–768px，JPEG 质量 60–75；使用 `detail: "low"`（若 provider 支持）；
- 只传 1 帧；后续可以在必要时加“上一帧”做运动变化判断；
- 用本地画面变化检测/主体跟踪做门控：画面几乎没变时减少 API 调用；
- 发送前不裁剪掉主体；保留完整画面比例，避免模型误判。

### 5.4 Prompt 与输出约束

自动分析的系统提示要明确：

- 你是手机摄影/短片导演助手；当前目标、当前镜头要求、最近建议由上下文提供；
- 只根据看到的画面判断，不要编造画面外的内容；
- 一次只给一个最优动作；不要给一串互相冲突的建议；
- 不要输出精确米数、坐标或机位参数；
- 用 JSON 输出；字段：`scene`、`issues`、`decision`、`answer`、`confidence`、`need_more_info`；
- 证据不足时返回 `need_more_info: true` 或建议用户确认，而不是硬猜。

用户提问的系统提示要明确：

- 只回答画面相关问题，给出依据和不确定性；
- 不把猜测写成事实；
- 不提供危险或违规行为建议；
- 回答简短、可执行；如问题超出画面信息，直接说明。

### 5.5 结构化输出与校验

- 优先使用服务商支持的 JSON/结构化输出模式；
- 后端（或测试模式的客户端）用固定 schema 校验；失败时重试一次，并带上“上次输出不符合 JSON schema，请只输出合法 JSON”；
- 关键字段缺失/非法时降级为“无法判断”；
- 保留原始响应供调试，但不写入用户可见数据；日志中打码/截断。

### 5.6 决策策略：模型判断 + 本地规则

- 模型：语义理解、构图问题识别、建议方向；
- 本地：状态机、冷却、重复抑制、过期丢弃、最大频率、错误处理；
- 后续本地 CV/AR：提供主体框、画面质量、相机位姿/方向、可用机位与距离；VLM 不负责测距；
- “置信度”只作为提示，不作为自动搬运设备或安全决策的依据；
- 同一建议连续出现时不要反复弹窗；建议变化或用户提问时再更新。

### 5.7 真实流式（以后）

当 1fps 轮询不能满足交互时，再考虑：

- 后端 SSE/WebSocket 流式返回文字；
- 或原生低延迟音视频 API（如 Gemini Live API）；
- 切换前先确认：延迟收益是否值得成本、开发和合规代价；
- 保持 `FrameSource`/`DirectorEngine` 接口不变，底层可替换。

---

## 6. Android 客户端设计

### 6.1 技术栈

- Kotlin；UI 用 Jetpack Compose 或现有 XML/AppCompat（以团队熟为准，不要双栈）；
- `minSdk 24`，`compileSdk 34`（与现有 P0 工程一致，减少环境问题）；
- CameraX：预览 + `ImageAnalysis`（实时）；
- `VideoView`/ExoPlayer + `MediaMetadataRetriever`（视频模拟）；
- OkHttp + Kotlin Coroutines/Flow（网络、并发）；
- `StateFlow`/ViewModel（状态）；
- `DataStore`/`SharedPreferences`（测试配置）；
- JSON 校验用 `org.json` 或 kotlinx.serialization；
- 后续：MediaPipe/ML Kit（本地检测）、ARCore（P0 已有基础）。

### 6.2 模块与目录建议

```text
app/
  ui/
    live/          视频模拟与实时页面
    components/    决策卡、回答面板、状态条
    settings/      测试模式配置
  domain/
    FrameData
    SceneContext
    SceneDecision
    DirectorState
    DirectorEngine
  data/
    FrameSource
    VideoFrameSource
    CameraFrameSource
    ApiClient
    Provider (TestDirect / Backend)
  platform/
    camera/
    media/
  metrics/
    LatencyRecorder
    DebugPanelState
```

### 6.3 FrameSource 抽象

```kotlin
interface FrameSource {
    fun start(onFrame: (FrameData) -> Unit)
    fun stop()
}

data class FrameData(
    val jpeg: ByteArray,
    val timestampMs: Long,
    val width: Int,
    val height: Int
)
```

两种实现共用后面的所有逻辑：

- **VideoFrameSource**：按播放时间取帧，模拟 1fps；
- **CameraFrameSource**：CameraX `ImageAnalysis`，取最新帧，节流到 1fps。

### 6.4 视频模拟实现

- 用 `MediaMetadataRetriever.getFrameAtTime(timeUs, OPTION_CLOSEST_SYNC)` 或 `MediaCodec` 解码；
- 每 1 秒取一帧，缩到 512–768px，JPEG；
- 帧时间与视频播放位置同步；显示卡片时带上 `timestamp`；
- 15–30 秒素材先验证；长视频再优化解码性能；
- 不要在主线程解码；一帧处理完再取下一帧；处理好循环/暂停/退出；
- 分析中允许暂停；选中问题后发 `qa` 请求。

### 6.5 实时 CameraX 实现

- `PreviewView` + `Preview` + `ImageAnalysis`；
- `ImageAnalysis.Builder().setBackpressureStrategy(STRATEGY_KEEP_ONLY_LATEST)`；
- `ImageAnalysis.Analyzer` 在后台线程执行；取 `ImageProxy` 后复制/转换，**及时 `close()`**，避免阻塞相机；
- 降低分析分辨率（如 640×480 或 720×540）；YUV → JPEG；只保留最新一帧；
- 1fps 节流；网络请求在途时丢弃新帧；
- 每帧带时间戳；结果返回后检查是否过期；
- 生命周期暂停/恢复时停止分析与上传；
- 不调用 `MediaProjection`/录屏 API；只做分析。

### 6.6 状态机与并发

```text
IDLE
  → START → RUNNING
RUNNING
  → 每 1 秒 / 场景变化 / 用户触发 → 构造 Context → 单请求
  → 请求在途时：丢弃新帧（或只保留最新帧等待）
  → 响应有效：更新 UI；记录延迟
  → 响应过期：丢弃
  → 暂停：PAUSED
  → 错误/离线：保留上一结果，进入降级；可重试
PAUSED
  → RESUME → RUNNING
```

- 同一时间只允许 1 个自动分析请求；
- 用户提问可以单独一个请求，但要和自动分析的 UI 分开，避免互相覆盖；
- 切后台/锁屏停止；Activity/Fragment 销毁取消协程；
- 网络请求超时 8–12 秒；重试一次；连续失败显示状态；
- 旧结果判定：`response.timestamp < latestFrame.timestamp` 或超过 10 秒则显示为“旧建议/丢弃”。

### 6.7 测试模式配置（Key 放手机端）

用户已经确认：**测试版允许把测试 Key 放在手机端直连**。建议实现成：

- `debug` build 才启用“测试直连”；
- Key 通过本地配置文件/App 设置项注入，**不提交仓库**；
- 使用测试专用 Key，设置提供商消费上限，测试结束可撤销；
- 日志、崩溃上报、备份中不出现 Key；
- 界面显示“测试模式”标识，避免误当正式版；
- 正式 release 包移除测试直连入口，只保留后端 base URL。

建议的构建配置（示意）：

```kotlin
// debug only; 从 local.properties / 环境变量读取，不写入源码
buildConfigField("String", "TEST_LLM_API_KEY", "\"${localProps["TEST_LLM_API_KEY"] ?: ""}\"")
buildConfigField("String", "TEST_LLM_BASE_URL", "\"https://api.deepseek.com\"")
buildConfigField("String", "TEST_LLM_MODEL", "\"deepseek-flash\"")
```

正式版把 Provider 换成 `BackendProvider`：App 只拿到短期设备 token，Key 在服务器/商家。

### 6.8 本地/离线降级

- 网络不可用时：停止发送、保留最后一帧的分析结果并标注“离线/旧结果”；
- 没有 Key 或 401：显示“未配置/验证失败”，不崩溃；
- 服务商超时：可切换备用 provider（后端做；测试直连时提示用户）；
- 本地规则可先做最基础的东西：画面过暗/模糊/主体出框提示，后续接 MediaPipe/ML Kit；不要把复杂 CV 放在 M1。

### 6.9 与 P0 AR 的关系

- M1/M2 不依赖 ARCore；普通 Android 设备就能演示 API 闭环；
- P0 继续做 ARCore 位姿/深度/直录验证，作为后续空间导演的技术基础；
- M3 把 P0 的 pose/depth、主体位置、可移动方向作为 `local_signals` 的一部分，交给后端/本地决策；
- 注意：P0 的直录路径目前没有音轨，且 App 强依赖 ARCore；正式产品接入时要补音频、ARCore 改为可选能力，不能说 2D 版“已经支持 AR”。

---

## 7. 后端搭建（正式阶段）

### 7.1 为什么需要后端

- 保护商家/服务商的 API Key，不把长期密钥放进 APK；
- 统一模型、Prompt、版本和厂商切换；
- 限流、配额、成本统计；
- 收集延迟/错误/反馈，支撑后续优化；
- 商家最终运营时，App 只需改一个后端地址，业务协议不变。

### 7.2 最小技术栈

- Python 3.11+、FastAPI、Pydantic v2；
- httpx / OpenAI 兼容 SDK；
- Uvicorn + Gunicorn；
- Docker；
- Nginx/Caddy 做 TLS；
- 初期 SQLite（或仅文件日志）即可，不急于上 PostgreSQL/Redis。

### 7.3 接口职责

- `/v1/analyze`：校验设备 token、请求体、图片、目标上下文 → 拼 Prompt → 调 provider → 校验 JSON → 归一化返回；
- `/v1/ask`：校验问题 → 问答 Prompt → 返回回答 + 依据；
- `/v1/feedback`：记录“有用/没用/原因”，用于评估；
- `/health`：健康检查，部署健康探针。

### 7.4 Provider Adapter

```python
class VisionProvider(Protocol):
    async def analyze(self, image_jpeg: bytes, context: SceneContext) -> SceneDecision: ...
    async def ask(self, image_jpeg: bytes, context: SceneContext, question: str) -> SceneAnswer: ...
```

- `DeepSeekProvider`、`QwenProvider`、`MerchantProvider` 分别实现；
- 配置从环境变量读取，切换模型不发布新版 App；
- 失败时可按策略回退备用 provider，但要记录请求 ID 和失败原因；
- 测试阶段也可以在 App 端做 `DirectProvider`，但正式版统一走 BackendProvider。

### 7.5 Prompt 与版本

- Prompt 文件放在后端仓库，版本号写入响应 `meta.prompt_version`；
- 调整 Prompt 后先在离线样例集上对比，不要直接情绪化改线上；
- 自动分析和问答使用不同的系统提示；
- 日志中不保存用户原始图片（或按隐私政策短期保存）；只保存必要的元数据。

### 7.6 限流、配额与成本

- 每设备 1 次/秒；同一设备 1 个自动分析请求在途；
- 每设备每日请求上限、全局每月预算；
- 对超限返回 429，并带 retry-after；
- 记录 token、provider、模型、耗时、缓存命中等；
- 对高频用户降级到本地规则/更低频分析，而不是直接无限调用；
- 防止 Key/额度被滥用：设备 token 不可硬编码在公开仓库，必要时加签名/应用校验。

### 7.7 正式接入商家 API

- 如果商家/服务商的 API 是**服务端调用**：App → 自己的后端 → 商家 API；商家 Key 在服务器；App 只认自己的后端地址；
- 如果商家提供 **App SDK / 应用绑定 Key / 临时凭证**：按商家官方安全规范接入，优先使用短期 token，避免把长期 Key 写进 APK；
- 如果最终由商家运营整个产品：保留 App 的 `/v1/analyze`、`/v1/ask` 合约不变，后端可由商家部署；这样不绑死当前实现；
- 正式 APP 里不出现 `TEST_LLM_API_KEY`、测试后端地址和调试入口。

### 7.8 部署与运维

- 一台低配云服务器 + Docker 足够第一版；选择靠近模型服务端和用户的区域；
- 国内域名/服务器注意备案；也可以用香港/新加坡节点，需实测网络延迟；
- HTTPS 必需；移动端不要使用明文 HTTP；
- 日志、监控、告警：5xx、超时率、p95 延迟、每日费用；
- 发布前做一次压测：模拟 10 个设备、每 1 秒 1 次请求，观察 CPU/内存/限流/上游额度；
- 接口文档和示例请求/响应随代码提交，方便联调。

---

## 8. 建设方法

### 8.1 研发方法

1. **合约先行**：先定好 JSON schema 和错误码，App/后端按同一份合约编码；
2. **Mock 先行**：先做 `MockProvider`，让 UI、状态机和重试逻辑在没有 Key 时就能开发；
3. **纵向切片**：每个里程碑只扩展一个风险点，先让它真实跑通，再扩展；
4. **先测延迟再定频率**：不要拍脑袋定 1fps；先测 0.5/1/2fps 下的 p50/p95 和成本；
5. **日志与版本**：记录 prompt_version、model、latency、tokens、错误，后续对比用；
6. **测试**：解析、状态机、限流、过期丢弃写单元测试；真实视频/摄像头做手动与真机测试；
7. **仓库规范**：Git 分支、README、接口文档、目录结构、注释、Issue；AI 辅助编程保留关键记录；后续代码质量评测会看这些。

### 8.2 分阶段排期

> 下面按 1 名主力开发、每天可投入 3–4 小时估算；有 2 人可以并行，时间可压缩。

| 时间 | 目标 | 交付/验收 |
|---|---|---|
| 12/16–12/18 | 合约、单帧 API 冒烟 | 用一张测试图 + 测试 Key 直连 `deepseek-flash`；测出 p50/p95、token、JSON 成功率；确定 JSON schema |
| 12/19–12/24 | 视频模拟版 | 选视频/内置视频 → 每秒抽帧 → 调 API/mock → 显示决策、回答、延迟；可暂停/关闭；录屏可用 |
| 12/25–1/5 | 实时摄像头第一版 | CameraX 预览 + ImageAnalysis；1fps 节流；单请求；过期丢弃；错误/离线状态；真机跑 30 分钟 |
| 1/6–1/15 | 稳定与提交 | 修复真机问题；测指标；录制视频；并行完成初赛项目计划书；Demo 作为可选 Beta/展示视频 |
| 1/16–2/15 | 正式化 | 后端部署 + 商家 API 接入；移动端切换 BackendProvider；限流/配额/监控；本地 CV（主体/画质） |
| 2/16–4/15 | 产品化与比赛 | 接 P0 ARCore 位姿/深度；决策策略优化；用户测试；性能/成本/隐私；准备区域赛材料 |

**注意：** 1/15 初赛的必需材料仍是项目计划书；上述 Demo 是可选的 Beta/展示视频，也是 4 月区域赛必须有可运行作品的底子。不要把 Demo 当作唯一交付。

### 8.3 人员分工建议

- **Android/Camera**：CameraX、视频抽帧、UI、状态机；
- **后端/AI**：FastAPI、Provider、Prompt、限流、日志；
- **算法/AR**：本地检测、ARCore 集成（M3）；
- **产品/测试/设计**：场景、演示脚本、用户测试、指标。
- 单人团队：按“单帧 → 视频模拟 → 实时”顺序做，先砍本地 CV/AR。

### 8.4 演示脚本（2–3 分钟）

1. 打开 App，选择“校园演出 30 秒短片”，导入一段 20 秒视频；
2. 播放，卡片随时间更新：“主体偏左 → 向右半步”“头顶空间不足 → 抬高手机”；
3. 在某一帧提问“下一镜怎么拍”，显示自然语言回答和依据；
4. 切到实时模式，对着场景；
5. 画面移动后，实时建议更新，显示“基于 X 秒前画面”；
6. 暂停/关闭分析，显示隐私开关；断网演示降级；
7. 最后展示 P0 AR 探针或技术验证片段（如果已通过），不要把它冒充成主产品已实现。

---

## 9. 风险与对策

| 风险 | 影响 | 对策 |
|---|---|---|
| API 延迟/抖动 | 实时建议过时 | 1fps 节流、单请求、过期丢弃、目标 p95、降级/缓存/本地规则 |
| 模型输出不是 JSON | UI 崩溃/不可用 | JSON 模式 + schema 校验 + 重试一次 + 降级 |
| 模型幻觉/误判 | 错误建议 | 只依据当前帧；显示依据；低置信度询问；不让 VLM 测距；用户可控 |
| 成本失控 | 账单/配额 | 1fps 上限、图片压缩、低 detail、本地门控、每日额度、费用日志 |
| 测试 Key 泄漏 | 被滥用 | 仅测试用、debug 构建、不提交 Git、消费上限、测试后撤销；正式走商家/后端 |
| 商家 API 不稳定/变更 | 产品不可用 | Provider Adapter、备用模型、版本固定、合约测试 |
| 网络差/断网 | 无法分析 | 保留上一结果、离线提示、暂停上传、本地低阶规则 |
| CameraX 性能/发热 | 预览卡、耗电 | 低分辨率分析、1fps、KEEP_ONLY_LATEST、及时 close、真机压测 |
| ARCore 支持/录音问题 | 三维功能无法演示 | 不作为主链路前提；P0 单独验证；补音频；保留 2D |
| 隐私/伦理 | 合规风险 | 上传提示、默认不存图、可关闭、不录陌生人、不采集不必要信息 |
| 范围膨胀 | 延期 | 先 API 闭环；粗剪/AR/照片后置；每阶段有验收 |
| 设备/开发工具缺失 | 拖慢 | 真机是第一优先级；无真机时视频模拟可先用模拟器/替代设备 |

---

## 10. 与比赛计划书的关系

- 官方赛题三（AI+影像）允许作品聚焦拍摄、素材检索、视频剪辑、AI 生成、协作分享中的单个问题，也可连接多个环节。实时场景分析/拍摄指导在这个范围内；
- 本方案对应评分中的“技术创新/功能创新/体验设计创新”“应用价值”“软件技术”“软件工程质量”；尤其要写清 AI 做了什么、复用/自研边界、数据如何流转、真实用户体验如何验证；
- 1/15 初赛要交项目计划书：项目概述（背景/目的/创新点）、技术方案（总体架构/功能概述/关键技术/其他技术）、项目计划（可行性/排期）；
- 本 v2 可作为计划书的“技术方案 + 项目计划”底稿；Demo 作为可选 Beta/演示视频；
- 不要把“测试 Key 直连”写成正式架构；正式架构写“App → 自建后端/商家后端 → 商家 API”，测试直连只作为研发验证方式；
- 匿名要求：提交文档、截图、视频中不得出现学校、姓名、指导教师等。

---

## 11. 下一步需要确认的事

1. **模型**：是否先用 DeepSeek `deepseek-flash`？有测试 Key/额度吗？没有就先用 MockProvider；
2. **正式商家 API**：你所说“商家的 API”是否已经确定？是否能拿到接口文档、是否限定服务端调用；
3. **后端**：正式阶段是我们建 FastAPI 后端，还是由商家提供后端？这决定 App 最终要配置的 base URL；
4. **真机**：能否提供一台普通 Android 真机做 CameraX 实时测试；
5. **工程起点**：建议新建 `SceneCue_Live`（不覆盖现有 P0）；先做视频模拟，等真机再开实时。

**测试 Key 的处理：** 自己填到 debug 配置项里即可，不要发到聊天、不要提交 Git；正式版不要带出去。

---

## 附录 A：测试直连请求示例

```http
POST https://api.deepseek.com/chat/completions
Authorization: Bearer <TEST_KEY>
Content-Type: application/json

{
  "model": "deepseek-flash",
  "messages": [
    {
      "role": "system",
      "content": "你是手机摄影导演。只根据画面判断，一次只给一个动作；不要输出精确米数；只输出 JSON。"
    },
    {
      "role": "user",
      "content": [
        {
          "type": "text",
          "text": "目标：拍校园演出中景。当前镜头：S2 主唱 5 秒。最近建议：向右半步。请输出 JSON。"
        },
        {
          "type": "image_url",
          "image_url": {
            "url": "data:image/jpeg;base64,<JPEG_BASE64>",
            "detail": "low"
          }
        }
      ]
    }
  ],
  "response_format": {"type": "json_object"},
  "max_tokens": 300
}
```

> 实际字段以 DeepSeek 当前 API 文档为准：模型名为 `deepseek-flash`；图片支持 `image_url` 的 base64 data URL 和 `detail`。[参考](https://api-docs.deepseek.com/zh-cn/guides/vision/)

## 附录 B：后端骨架示意

```python
from fastapi import FastAPI, Depends, HTTPException
from pydantic import BaseModel

app = FastAPI()

class AnalyzeRequest(BaseModel):
    schema_version: str
    session_id: str
    goal: str
    current_shot: dict | None
    recent_decisions: list[dict] = []
    question: str | None = None
    image_jpeg_base64: str

@app.post("/v1/analyze")
async def analyze(req: AnalyzeRequest, device=Depends(auth_device)):
    validate_size(req.image_jpeg_base64)
    # 1. build controlled prompt
    # 2. call provider adapter (DeepSeek/Qwen/merchant)
    # 3. validate JSON with Pydantic
    # 4. return normalized response + request_id + latency + token usage
    ...

@app.post("/v1/ask")
async def ask(req: AnalyzeRequest, device=Depends(auth_device)):
    ...
```

## 附录 C：参考与依赖

- DeepSeek 图像理解：<https://api-docs.deepseek.com/zh-cn/guides/vision/>
- DeepSeek 模型公告：<https://api-docs.deepseek.com/zh-cn/news/news260821/>
- Qwen3-VL-Plus：<https://www.alibabacloud.com/help/zh/model-studio/qwen3-vl-plus>
- Gemini Live API：<https://docs.cloud.google.com/gemini-enterprise-agent-platform/reference/models/live-api>
- CameraX：<https://developer.android.com/media/camera/camerax>
- ARCore Depth：<https://developers.google.com/ar/develop/depth>
- 现有 P0 工程：[SceneCue_P0_ARProbe](<C:/Users/FISHROSE/Desktop/软件创新/SceneCue_P0_ARProbe/README.md>)

---

**最后的原则：** 先把“看见 → 判断 → 说一句有用的话”做成真实可运行的循环，再谈空间、再谈剪辑和完整产品。测试可以直连、可以 mock，但架构和接口要按正式产品的样子搭，后面换商家 API、加后端、加 AR 都不用重写。
