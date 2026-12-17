# SceneCue（G0 + G1 Live AI + G1.1 相机主界面 + G1.2 场景理解 + G1.3 对话/双入口 + G1.4 真实拍摄闭环）

通用 AI 影像导演的 Android 产品工程。当前已完成 G0 工程基线、G1 Live AI 导演的 Phase 1–4、G1.1 相机主界面、G1.2 多模态场景理解与本地快速感知、G1.3 对话内核/TTS/底部双入口交互原型，以及 G1.4 真实拍摄闭环：**CameraX 真实取景 → 本地快速感知 + 低频 VLM → 用户快门录制（含音频）→ Take 审核/重拍/拒绝 → Coverage 覆盖统计 → 3/3 必需镜头完成项目 → 重启恢复项目进度**。语音通道仍为可交互前端原型（真实 ASR 待接入）；AR 空间机位与空间探针尚未接入。

## 当前已完成

### G0 基线（保留，未破坏）

- Android 产品工程骨架（Kotlin + Jetpack Compose + Material 3，单 `:app` 模块，包边界按模块划分）
- `Data Schema v1`：`Project / Scene / Shot / Take / ShotOverride / Coverage` 及枚举
- `JsonProjectStore`：JSON 计划快照、Take 元数据、跳过记录；临时文件 + rename 写入
- `CoverageCalculator`：从计划 + Take + 跳过记录派生 `ShotProgress` / `CoverageReport`
- `PhaseReducer`：`DirectorEngine` 纯状态机（正常路径、跳过、拒绝机位、主体移动、跟踪丢失、重新规划、录制失败、暂停/恢复）
- `TemplateProjectPlanService`：G1 模板计划（1 Scene、3 必需 + 1 可选 Shot）
- 原 37 个单元测试全部保持通过

### G1 Live AI（Phase 1–4）

- `domain/live`：稳定 `LiveAnalysis` 协议（schemaVersion 1.0）、`LiveShotContext`（含任务/项目 goal/场景/完整 Shot 约束：framing、durationRange、requirements、acceptanceNotes）、`LiveFrameSource`、`LiveAnalysisProvider`、`LiveAnalysisCoordinator`
- `data/live`：
  - `LiveAnalysisParser`：严格解析/校验（0..1 范围、框合法性、枚举、markdown fence 提取）
  - `MockLiveAnalysisProvider`：确定性离线结果，显式标记 `MOCK_PROVIDER` / “【离线模拟】”
  - `OpenAiCompatibleLiveProvider`：OpenAI 兼容 chat/completions 图像理解（默认 `https://api.deepseek.com` + `deepseek-flash`），错误码映射：AUTH / RATE_LIMIT / SERVER / TIMEOUT / NETWORK / INVALID_RESPONSE / NOT_CONFIGURED
  - `LiveSettingsStore`：仅 debug 设置入口使用的应用私有 SharedPreferences；Key 不回显明文、不进日志/仓库；未配置 Key 自动进入 Mock
- `domain/live/LiveAnalysisCoordinator`：单请求在途、默认 1s 节流、最新帧合并、镜头切换取消在途、超时/取消/异常转为明确失败、旧结果丢弃
- `domain/engine` 加法扩展：`DirectorState` live 字段、`DirectorEvent` live 事件、`PhaseReducer` live 分支（校验 context/frameId，不自动改 phase/shot，不自动切镜头）、`DirectorEngine` 具体实现
  - 记录实际产出结果的 `liveAnalysisProviderId` 与结果帧 `liveResultContext`（来源标注与帧对齐不随设置切换而漂移）
  - `DirectingMode` 工作模式三态：默认 `OBSERVING`（观察中，静默更新视觉提示）；用户打开文字/语音输入渠道时进入 `DIALOGUE`（导演模式开启时保持 `DIRECTING`）；`DIRECTING`（导演模式）只能由用户显式开启/关闭（`directorModeEnabled` 用户偏好），分析结果不会自动切换模式；与 `DirectorPhase` 解耦
- `domain/perception/LocalFrameAnalyzer` + `platform/media/JpegFrameMetricsExtractor`（G1.2）：每帧在设备端快速计算亮度/对比度/清晰度（Laplacian）/帧间变化与稳定性，作为高频视觉提示源；摘要写入 `LiveShotContext.localMetricsSummary` 并进入 Provider prompt，HUD 显示“本地感知：亮度… · 清晰度… · 画面稳定/有变化”
- 场景理解：`OBSERVING` 模式主界面显示模型返回的场景观察摘要（不再只有通用占位文案），详细场景描述/主体/空间关系/画面问题/目标匹配等在“计划/详情”抽屉中查看；真实 API 已在真机 UI 端到端验证（`真实 API · deepseek-flash`，正确识别合成测试画面）
- `domain/dialogue`（G1.3）：`DialogueTurn/DialogueRequest/DialogueProvider`、`DialogueIntentRouter`（本地确定性指令路由：开启/关闭导演模式、下一个/上一个镜头、拍好了等）
- `data/dialogue`（G1.3）：`MockDialogueProvider`（离线上下文回复，明确标注离线模拟对话）、`OpenAiCompatibleDialogueProvider`（复用测试 Key/BaseURL/模型，携带当前镜头/分析/本地指标/最近对话历史）
- `domain/voice` + `platform/voice`（G1.3）：`VoiceOutput` / `SpeechInput` 边界（`UnavailableSpeechInput` 预留 ASR 接口，计划本地 VAD 只上传语音片段）；`AndroidTtsVoiceOutput` 支持播报完成回调，中文优先，manifest 已配置 TTS queries
- `domain/interaction` 底部双入口交互状态机（与 `DirectingMode` 工作模式独立）：`InputInteractionState` / `InputInteractionReducer`
  - 状态：`COLLAPSED`（双入口默认）/ `TEXT_EXPANDED`（文字展开）/ `VOICE_EXPANDED`（语音展开，连续会话等待下一句）/ `VOICE_LISTENING`（正在聆听）/ `VOICE_PROCESSING`（语音处理/识别中）/ `AI_RESPONDING`（AI 正在回答）；`InputChannel` = `NONE/TEXT/VOICE` 记录当前展开渠道
  - 底部统一交互栏：左侧“文字输入”、右侧“语音交流”各占 50% 宽度、同高同视觉权重；展开与收起使用 `Crossfade + animateContentSize` 平滑动画
  - 文字展开：多行输入框（2–4 行）、发送按钮、语音切换入口与收起入口；`adjustResize + imePadding` 处理键盘 Insets，键盘弹出时顶部 HUD 仍可见；AI 回答期间继续发送新文本即可打断并开始新一轮
  - 语音展开：麦克风状态、动态音频波形（`AudioWaveform`，聆听/回答动画、空闲静态）、识别状态/识别结果、文字切换与关闭入口；采用点击开启的连续语音会话（非按住说话）；关闭后停止语音采集并回到双入口，同一对话上下文保留
  - 原型语音（未接真实 ASR 时）：`VOICE_EXPANDED` 下“模拟说话（原型）”演示 `VOICE_LISTENING → VOICE_PROCESSING → AI_RESPONDING → VOICE_EXPANDED`；聆听中“说完了”可手动结束；“打断并再说（原型）”或重新模拟可打断当前 TTS/回答
  - 共享上下文：文字与语音共用同一 `dialogueHistory/dialogueTurns`；切换渠道不清空对话；AI 回答使用与之前相同的 Mock/真实对话 Provider 和 TTS
  - 导演模式：开启时若交互栏为 `COLLAPSED` 会自动展开语音渠道（用户可关闭），并只在语音渠道空闲且出现新的有效建议时进行一次简短主动播报（15 秒节流、同建议不重复、低置信度不播报）；输入方式与工作模式独立
- `platform/media/VideoFileFrameSource`：从 assets/本地 URI 每 1 秒抽 JPEG 帧；无相机权限要求
- `ui/live`：**G1.1 相机为主界面**（`SceneCueRoot` 直接进入 `LiveScreen`，不再有项目管理首页）
  - 全屏预览（视频模拟占位 + 三分线构图参考 + 分析帧近似框）、顶部 LIVE / SCENE·SHOT / 模式徽标；底部在收拢时显示观察/导演建议气泡、镜头缺失项、用户拍摄按钮和“文字输入 | 语音交流”双入口；展开时显示对应文字/语音面板
  - 默认直接进入相机观察界面，不显示居中任务卡；无项目时可通过文字输入说出目标生成计划（Mock/真实对话 Provider），语音原型在无项目时也会模拟一句拍摄目标
  - “计划/详情”底部抽屉收纳：模板计划、镜头列表切换、完整 Shot 约束（类型/机位/主体/要求/时长范围/构图约束）、模拟开关、结果来源与帧对齐、完整分析卡片/建议/置信度/异常、重新规划任务
  - 结果来源按实际 Provider 标注；预览帧与分析帧分离标注；近似框只叠加在分析对应帧
  - 拍摄按钮明确提示“G1.4 接入”；AI 不会自动拍摄；离开/退出时停止抽帧、取消在途请求、关闭输入会话并停止 Live 会话
- **G1.4 真实拍摄闭环**：
  - `platform/camera/CameraXController`：CameraX `PreviewView` 真实取景 + `ImageAnalysis` 每 1 秒生成 JPEG 进入现有 `LiveFrameSource`/`LiveAnalysisCoordinator` 流水线（复用本地感知与 VLM 分析）+ `VideoCapture` 录制（MP4，支持麦克风权限时 `withAudioEnabled()`，拒绝音频权限则降级为无声视频）。
  - 旋转适配：`MainActivity` 声明 `configChanges` 旋转不重建；`LiveScreen` 监听 `display.rotation` 并同步 `Preview / ImageAnalysis / VideoCapture` 的 targetRotation；分析帧按 `rotationDegrees` 旋转 JPEG；横屏/键盘弹出时 HUD 自动紧凑布局；相机帧时间戳改为相对会话起始毫秒。
  - 权限：manifest 增加 `CAMERA` / `RECORD_AUDIO`；Compose 运行时请求 `CAMERA + RECORD_AUDIO`。相机权限拒绝时自动回退到合成视频模拟（文字输入/对话不受影响）；相机就绪后自动切换为真实相机分析帧。
  - 拍摄：快门按钮由用户触发，`POSITIONING/READY_TO_CAPTURE → (TargetReached) → CAPTURING`；录制中显示 `REC 00:xx` 与“停止”；停止后 `VideoCapture` 完成，生成 `Take` 写入 `JsonProjectStore`（`projects/{projectId}/media/{takeId}.mp4` + `takes/{takeId}.json`，含 `cameraMode=CAMERA_2D`、`hasAudio`、起止单调时钟、时长）→ `REVIEWING`。
  - Take 审核：`TakeReviewPanel` 内嵌 `VideoView` 循环预览 + 时长/音频标记；“接受” → `TakeAccepted`（ACCEPTED，更新覆盖，进入下一必需镜头或 `PROJECT_REVIEW`）；“重拍” → `RetakeRequested`（NEEDS_RETAKE）；“拒绝” → `TakeRejected`（REJECTED）。
  - Coverage：`CoverageCalculator` 计算 `ShotProgress/CoverageReport` 并绑定到 `DirectorEngine`；`ShotSelectorCard` 显示状态（未开始/拍摄中/待审核/已覆盖/需重拍/已跳过）；“计划/详情”增加覆盖状态卡；`PROJECT_REVIEW` 显示必需覆盖 `3/3` 与“完成项目”，`FinishProject` → `COMPLETED`。
  - 像素/状态机：`PhaseReducer` 的 `NextShotResolved` 会清空上一镜头 Live 分析与上下文；`DirectorEngine.bindCoverage` 支持 `FinishProject` 的覆盖校验。
  - 持久化恢复：`ProjectStore.loadLatestProject()`（新增）读取最近项目快照；启动时恢复项目、Takes、Overrides、覆盖报告并定位到首个缺失必需镜头，自动重新进入 POSITIONING 与分析。
- 测试素材：`app/src/main/assets/live_demo/demo_stage.mp4`（合成视频，见 `docs/TEST_ASSETS.md`）

## 模块边界

```text
domain/            纯 Kotlin，不依赖 Android/ARCore/CameraX/Compose，可单测
  live/            G1 协议、上下文、帧源/Provider 接口、单请求调度
  engine/          DirectorState/Event/Effect/Context/PhaseReducer/DirectorEngine
  model/ plan/ asset/
data/              JSON 存储、Live Provider、设置存储、解析校验
platform/          视频抽帧（后续 CameraX/AR 放这里）
ui/                Compose 页面与 ViewModel，只通过 DirectorEngine/Coordinator 交互
```

## 构建与测试

> 项目位于 `C:\Users\FISHROSE\Desktop\硅\SceneCue`（用户指定的 `硅` 文件夹）。路径含中文时无法直接用 `gradlew.bat :app:testDebugUnitTest` 跑单测：Gradle 在 Windows 中文路径下写测试 worker 的 argfile 会编码不一致，测试会报 `ClassNotFoundException`（详见 `docs/SceneCue_G0_工程启动规范.md` 的 1.2 节）。`gradle.properties` 已设置 `android.overridePathCheck=true`；构建/测试请用 `scripts/run-gradle.bat`（或 `scripts/run-gradle.ps1`，PowerShell 受限时用 `powershell -ExecutionPolicy Bypass -File .\scripts\run-gradle.ps1 ...`），脚本会自动用 `subst` 映射一个临时 ASCII 盘符来运行 Gradle。

```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-17.0.15.6-hotspot"
$env:ANDROID_HOME = "C:\Users\FISHROSE\AppData\Local\Android\Sdk"

.\scripts\run-gradle.bat :app:testDebugUnitTest :app:assembleDebug
```

也可以手动 `subst S: "C:\Users\FISHROSE\Desktop\硅\SceneCue"`，然后在 `S:\` 下运行 `.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug`。

Debug APK 输出：`app/build/outputs/apk/debug/app-debug.apk`

## G1.3 / 底部双入口交互原型演示流程

1. 安装 debug APK（无需相机/麦克风权限；manifest 只需要 INTERNET）。
2. 打开应用直接进入相机主界面，默认观察模式；底部统一交互栏左侧“文字输入”、右侧“语音交流”各占 50% 宽度，上方为拍摄占位按钮。
3. 点击“文字输入”：面板展开为多行输入框 + “发送” + “语音交流/收起”入口；键盘弹出时布局随 Insets 上移且顶部 HUD 保持可见；发送拍摄目标（如 `shoot a 30s campus stage short film`）自动生成计划并开始视频模拟，AI 回答期间继续发送可打断。
4. 点击“语音交流”（或文字面板中的“语音交流”切换入口）：语音面板展开，显示麦克风状态、动态音频波形、识别/回答状态、“文字/关闭”入口；同一对话上下文保留（可看到上一句），切换输入方式不清空历史。
5. 语音原型（本机无系统 ASR 时）：在“语音已开启”点“模拟说话（原型）” → `VOICE_LISTENING`（动态波形）→ 可点“说完了”或等待自动结束 → `VOICE_PROCESSING`（识别中）→ `AI_RESPONDING`（短句回答 + TTS）→ 自动回到 `VOICE_EXPANDED` 等待下一句；回答中可点“打断并再说（原型）”立即停播并重新聆听。
6. 点击语音面板“关闭”或系统返回：停止语音采集/模拟/播报并收拢为双入口，对话上下文保留；不自动开麦（观察模式默认 COLLAPSED）。
7. 已有项目并开启导演模式：若交互栏收拢会自动展开语音渠道（可关闭麦克风），语音空闲且出现新有效建议时用 TTS 播报一句短句（15 秒节流、同建议不重复、低置信度不播报）。
8. 点击右上角“计划/详情”打开底部抽屉：查看计划/完整 Shot 约束、切换镜头、启停视频模拟、查看分析来源/帧对齐/完整分析内容、重新规划任务。
9. 右上角“API 设置”（仅 debug）：保持/切换离线模拟，或填测试 API Key + 关闭离线模拟；支持“测试连接”；保存后立即生效（若正在运行自动重启分析会话），无需连接电脑。
10. 异常验证：断网 / 错误 Key / 错误对话模型 → 面板显示一行简短错误；视频模拟继续运行。

### 手机直连 DeepSeek API（户外测试）
- 应用通过手机自身网络直接访问 Base URL（默认 `https://api.deepseek.com/chat/completions`，模型 `deepseek-flash`），不需要电脑代理或保持 ADB 连接。
- 在应用右上角点“API 设置”：填写 Base URL / 模型 / API Key（只存本机应用私有 SharedPreferences，不回显明文、不写日志/仓库），关闭“使用离线模拟”，可先点“测试连接”，再点“保存并应用”。
- 保存后顶部显示当前 Provider（`真实 API · deepseek-flash` 为绿色；离线模拟为灰色）；正在运行时立即切换新 Provider 重新分析，离线/真实切换无需重启 App。
- 清除已保存的 Key 后自动回到离线模拟；正式发布仍将改为后端代理/短期凭证，不能把长期 Key 内置到 APK。

截图见 `docs/screenshots/`：`01_collapsed.png`（双入口收拢）、`02_text_expanded.png`（文字展开 + 键盘）、`03_text_responding.png`（文字回答）、`04_voice_expanded.png`（语音展开）、`05_voice_listening.png`（正在聆听/波形）、`07_voice_responding.png`（AI 回答中）。

## 已知边界与未完成项

- 真实 API 冒烟已完成：`deepseek-flash` @ `api.deepseek.com`，合成测试帧返回 `SUCCESS`（约 9 秒，完整解析为 LiveAnalysis）；详见 `docs/G1_ACCEPTANCE.md`。`deepseek-flash` 会消耗推理 token，请求 `max_tokens` 已设为 8192；G1.2 已在真机 UI 上验证真实 API 返回的场景理解（来源标注 `真实 API · deepseek-flash`，合成画面识别完整），验证后已清除测试 Key 并恢复离线模拟。
- 真机实测已完成（PLV110 / Android 16 / 无线 ADB）：旧版 Live 链路见 `docs/G1_ACCEPTANCE.md` 第 4 节；G1.1 相机主界面见第 5 节；G1.2 本地感知与真实 API 场景观察见第 6 节。
- G1.4 已接入真实 CameraX 取景与 2D 拍摄闭环；AR 机位、空间探针、姿态 sidecar、3D 模式（ARCore）尚未接入。相机未授权时仍可用合成视频模拟 + 文字输入进行演示。
- 手机无系统语音识别服务，语音渠道目前是可交互前端原型（状态机/波形/模拟说话/打断/TTS），真实 ASR 尚未接入（`SpeechInput` 接口与本地 VAD 契约已预留，后续接云端 ASR 或离线 ASR 时替换模拟说话入口即可）；文字渠道已可真实生成计划与对话。
- 拍摄计划已改为由真实模型按用户自然语言需求生成（`SceneCuePlanService` 复用已配置的 OpenAI-compatible Chat API）：模型自行分析主体、场景、镜头数量/景别/角度/构图/时长/要求，不再用关键词分流模板；默认 1 Scene · 3 必需 + 1 可选 Shot，并尽量遵循用户明确指定的数量/时长。真实请求失败、离线模拟或未配置 Key 时回退到中性模板（仅按任务文本生成全景/中景/特写/环境细节，不虚构舞台/主唱），并在 UI 明确标注“模板兜底计划（非 AI）”。已用真实 API 验证“在窗边拍操场、窗框作为前景”生成定制计划（“隔窗全景：窗框框住整个操场”等镜头），详见 `docs/G1_ACCEPTANCE.md`；“计划/详情”内保留“清除当前项目，开始新拍摄”（删除旧项目但保留 API 设置）；真实 API prompt 增加窗框/玻璃/栏杆作为环境结构时不要机械判定为遮挡物、不要重复相同建议的规则。
- 相机主界面已补全：双指捏合或 `−/+` 变焦并显示 35mm 等效焦段与倍率（点倍率复位 1x）、照片/视频模式切换（照片模式使用 `ImageCapture`，照片 Take 可审核并计入覆盖）、点击画面对焦 + 中心自动对焦按钮、曝光补偿亮度滑杆；HUD 精简为当前镜头标题/状态 + 计划/导演/设置，移除 LIVE/真实 API/SCENE·SHOT/主体识别/本地感知行和黄色识别框；底部改为键盘/麦克风圆形图标 + 居中快门；横屏使用紧凑布局并限制建议/输入面板宽度；文字输入改为本地状态（避免每次按键重组整屏）、发送后收起键盘并显示进度，文本对话不再等待 TTS 播报；当前 PLV110 无系统 `RecognitionService`，点击麦克风会明确提示改用键盘，不再播放模拟语音（真实 ASR 仍需后续接入云端/离线识别）。
- 后续阶段：G1.3 接 ASR（云端/离线可选）、P0 AR 真机证据复核、AR 录制 + 音频合流、空间探针与空间机位。

## 文档

- [技术交接文档 v0.3-g1.4](docs/SceneCue_TECH_HANDOFF_v0.3-g1.4.md)
- [路线图与 G1.4 真机验收复核方案](docs/SceneCue_ROADMAP_AND_G1.4_REVIEW_PLAN.md)
- [G1 收口验收记录](docs/G1_ACCEPTANCE.md)
- [G1 Live AI 复用与接口设计](docs/SceneCue_G1_LiveAI_复用与接口设计.md)
- [G0 工程启动规范](docs/SceneCue_G0_工程启动规范.md)
- [Data Schema v1](docs/SceneCue_Data_Schema_v1.md)
- [总体方案 v3](docs/SceneCue_通用AI影像导演_总体方案_v3.md)
- [实时 AI 导演技术与建设方案 v2](docs/SceneCue_实时AI导演_技术与建设方案_v2.md)
- [AI 摄影导演软件设计方案 修订版](docs/SceneCue_AI摄影导演_软件设计方案_修订版(1).md)
- [赛题三对齐与 30 天行动计划](docs/SceneCue_赛题三对齐与30天行动计划.md)
- [测试素材说明](docs/TEST_ASSETS.md)

## 验证记录（2026-12-16）

- `:app:testDebugUnitTest`：132 个测试，0 failed / 2 skipped（跳过的是默认门禁的 `RealApiSmokeTest` 与 `RealPlanSmokeTest`）
  - 常规 130 个全部通过：在原有 109 个基础上新增 ARCore 坐标/深度重采样 3 个、契约/NoOp/离线观测包 2 个、2D 构图规则 4 个、素材导出清单 1 个、2D 主体跟踪 2 个、计划编辑 4 个、项目列表 1 个、单镜头模板 1 个、AR_3D/2D 切换 1 个、空间契约不可变/元数据质量 1 个、参考图多模态 1 个
- 第一部分（平台适配、数据采集与产品闭环）进展与真机验证详见 `docs/SceneCue_PART1_PROGRESS.md`：已引入 ARCore 1.45.0 依赖与 optional 元数据、`ArCoreCapabilityProbe`/`ArCoreSessionController`/`ArCoreObservationMapper`/`ObservationDumpRecorder`/`ImuSensorController`/`MlKitSubjectDetector`，并在 PLV110 上验证 `AR_DEPTH`、真实位姿/内参/深度/置信度/JPEG 关键帧、离线观测数据包与 ARCore 内置视频 + 音频 mux 录制（5.183s，含视频+音频）；契约与 `NoOpSpatialEngine` 已挂载，`计划/详情` 已加入已接受素材导出入口。
  - 真实 API 冒烟（`SCENECUE_RUN_REAL_API_SMOKE=1` 单独执行）：通过，`deepseek-flash` @ `api.deepseek.com`，约 8988 ms，返回并解析为 `analysisStatus=PARTIAL`、`goalMatch=PARTIAL`、`decision=RETRY`；脱敏记录见 `app/build/reports/live_api_smoke.txt`
- `:app:assembleDebug`：成功
- APK：`app/build/outputs/apk/debug/app-debug.apk`（约 10.2 MB，含合成测试视频）
- 真机/UI：PLV110（Android 16）无线调试实测通过（旧版 Live 链路见 `docs/G1_ACCEPTANCE.md` 第 4 节；G1.1 相机主界面与用户控制三态见第 5 节；G1.2 本地感知行、场景观察摘要与真实 API 场景理解 UI 见第 6 节；G1.3 对话内核与 TTS 见第 7 节；底部双入口交互原型见第 9 节；G1.4 CameraX 取景/录制、Take 审核、覆盖 3/3、完成项目、重启恢复与截图 `08_project_review.png`/`09_project_completed.png` 见第 10 节）
- 说明：项目按用户要求位于 `C:\Users\FISHROSE\Desktop\硅\SceneCue`；`scripts/run-gradle.bat` / `scripts/run-gradle.ps1` 通过 `subst` 临时映射 ASCII 盘符规避 Windows 中文路径下 Gradle 测试 worker 的类路径编码问题（直接在该中文路径下运行 `gradlew.bat :app:testDebugUnitTest` 仍会失败）
