# SceneCue G1 收口验收记录

日期：2026-12-16  
工程：`C:\Users\FISHROSE\Desktop\硅\SceneCue`  
范围：G1 Live AI 导演（视频模拟链路）；不包含 CameraX 实时采集、AR 机位、拍摄保存、覆盖闭环。

## 1. 收口事项对照

| 事项 | 状态 | 证据 |
|---|---|---|
| 任务文本 / goal / 完整 Shot 约束进入请求上下文与 Provider prompt | 已完成 | `LiveShotContext` 增加 `projectTitle/projectBrief/projectGoal/projectStyle/targetDurationSec/sceneTitle/sceneDescription/shotPurpose/actionDescription/targetSubjectNames/framing/durationRange/acceptanceNotes`；`LiveViewModel.buildLiveContext` 从真实 Project/Scene/Shot 填充；`OpenAiCompatibleLiveProvider.buildUserPrompt` 输出这些字段；`OpenAiCompatibleLiveProviderTest.promptContainsTaskGoalAndFullShotConstraints` 覆盖 |
| 用测试 Key 跑真实 API 冒烟 | 已完成 | `RealApiSmokeTest` 使用环境变量 `DEEPSEEK_API_KEY` 直连 `https://api.deepseek.com`，模型 `deepseek-flash`，结果见第 2 节 |
| 结果来源标注 | 已完成 | `DirectorState` 记录 `liveRequestProviderId / liveAnalysisProviderId / liveResultContext`；`PhaseReducer` 只在成功时更新结果来源与结果帧，失败/分析中保留上一有效来源；UI 徽标、横幅、错误提示均按实际产出结果的 Provider 标注；`LiveProviderLabelsTest` 与 `LiveDirectorTest.resultSourceAndResultContextTrackActualProviderAndFrame` 覆盖 |
| 预览帧与分析帧对齐 | 已完成（单测 + 真机） | `LiveViewModel` 维护有界帧缓存，`liveResultContext.frameId` 绑定分析结果对应帧；近似框只叠加在匹配的分析帧上；帧不一致时在“分析状态”显示分析帧缩略图/帧号差异提示；`LiveDirectorTest` 覆盖结果帧上下文变化，真机观察到“分析对应帧与当前预览一致”及切换镜头后“近似框不叠加在非分析帧上” |
| 返回时停止模拟与分析 | 已完成（真机） | `LiveScreen` 顶栏返回与系统 `BackHandler` 统一调用 `LiveViewModel.leaveLive()`：取消抽帧任务、关闭 Coordinator（取消在途请求）、`engine.stopLive()`；真机模拟运行中返回后重新进入显示“已停止模拟（离开 Live 页面）” |
| 重跑测试并提交 Git | 已完成 | 见第 3 节与 Git 提交历史 |
| 真机实测（抽帧/UI/切镜头/断网/返回） | 已完成（PLV110 / Android 16） | 无线调试真机实测记录见第 4 节 |
| G1.1 相机主界面 + 三态模式 | 已完成（真机） | 应用直接进入相机为主的 Live 工作台；`DirectingMode` 区分观察中/对话中/导演模式；按住说话与拍摄为明确占位；计划/详情收进底部抽屉；记录见第 5 节 |
| G1.2 多模态 API + 场景理解 | 已完成（真机） | 本地快速感知（亮度/对比度/清晰度/帧间变化/稳定性）进入 HUD 与 Provider 上下文；观察模式展示场景观察摘要；真机 UI 验证真实 `deepseek-flash` 场景理解；记录见第 6 节 |
| G1.3 对话内核 + TTS（无 ASR 依赖方案） | 已完成（真机文字兜底 + TTS） | 对话上下文、意图路由、Mock/真实对话 Provider、对话气泡、系统 TTS 播报；本机无系统 ASR，使用文字对话兜底并预留 `SpeechInput`；记录见第 7 节 |
| 底部双入口交互原型（文字/语音） | 已完成（状态机单测 + 真机 UI + 截图） | 统一底部栏 50/50 双入口；`InputInteractionState` 六状态独立状态机；文字/语音共享上下文；平滑展开动画；键盘 Insets；动态波形与原型模拟语音/打断；截图见 `docs/screenshots/`，记录见第 9 节 |
| G1.4 CameraX 拍摄 + Take/Coverage 闭环 | 已完成（真机） | CameraX 真实取景/1fps 分析帧 + 录制（含音频）；快门起停；Take 审核接受/重拍/拒绝；覆盖 3/3 与完成项目；重启恢复项目；记录见第 10 节 |

## 2. 真实 API 冒烟记录

- 时间：2026-12-16 16:30:16（本地）
- Endpoint host：`api.deepseek.com`
- Provider：`openai-compatible:deepseek-flash`
- Model：`deepseek-flash`
- 输入：合成测试 JPEG（`app/src/test/resources/smoke_frame.jpg`，320×180，非真实场景） + 完整项目/场景/镜头约束上下文
- 结果：**SUCCESS**
- 延迟：`8988 ms`
- 解析结果：`schemaVersion=1.0`，`analysisStatus=PARTIAL`，`confidence=0.55`，`subjects=2`，`goalMatch=PARTIAL`，`decision=RETRY`
- anomalies：`SYNTHETIC_PLACEHOLDER_FRAME, OVERLAY_TEXT_IN_FRAME, SUBJECT_TOO_CLOSE_TO_EDGE, NO_REAL_SUBJECT_DETAILS`（模型识别出合成占位画面并给出相应异常）
- 说明：
  - 冒烟测试默认跳过，仅当 `SCENECUE_RUN_REAL_API_SMOKE=1` 时执行；Key 只从环境变量读取，不写入日志/报告/仓库；脱敏摘要写到构建目录 `app/build/reports/live_api_smoke.txt`（不提交）。
  - 调试发现 `deepseek-flash` 带推理内容（`reasoning_content`），`max_tokens=1200/2048` 时推理耗尽 token 导致 `finish_reason=length` 且 `message.content` 为空；已将请求 `max_tokens` 调整为 `8192` 并通过冒烟。若后续更换模型/供应商，需要复核该参数。
- 复现命令：

```powershell
$env:SCENECUE_RUN_REAL_API_SMOKE = "1"
# DEEPSEEK_API_KEY 从环境变量读取，不要写入仓库
.\scripts\run-gradle.bat :app:testDebugUnitTest --tests com.scenecue.RealApiSmokeTest --no-daemon
```

## 3. 单测与构建

- 常规全量测试：`103 tests, 0 failed, 1 skipped`
  - 102 个常规单测全部通过；`RealApiSmokeTest` 默认按环境变量门禁跳过
  - 额外在 `SCENECUE_RUN_REAL_API_SMOKE=1` 下单独执行 `RealApiSmokeTest`：通过（`1 test completed, 0 failed`）
  - 分布：G0 37 个（含 G1.4 新增 loadLatestProject 2 个）；G1/G1.1 40 个；G1.2 本地感知 6 个；G1.3 对话 9 个；底部双入口交互状态机 8 个（InputInteractionReducer 8）；可选真实 API 冒烟 1 个
- 构建：`:app:testDebugUnitTest :app:assembleDebug` 成功；Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
- 路径说明：项目位于中文路径 `硅\SceneCue`，使用 `scripts/run-gradle.bat`（`subst` 临时 ASCII 盘符）执行 Gradle；直接在该路径跑单测仍会触发 Gradle/Windows argfile 编码问题。

## 4. 真机 / UI 实测记录（G1 主链路，G1.1 重构前）

设备：PLV110，Android 16（SDK 36），无线调试（adb over Wi-Fi），包名 `com.scenecue`，debug APK。

2026-12-16 真机操作与观察：

1. **安装启动**：APK 安装成功并启动；首页点击“开始 Live 导演（G1）”正常进入 Live 页面。
2. **生成计划**：默认任务点击“生成计划”，显示模板计划“校园舞台短片”、`planVersion 1 · 阶段 POSITIONING · 模式 CAMERA_2D`、镜头列表（必需：舞台全景 / 主唱中景 / 主唱特写）。
3. **视频抽帧与预览**：点击“开始模拟分析”后状态显示“运行中”，预览帧随时间推进（观察到 `当前预览帧 00:05 · frameId 5 · 近似框来自该帧的分析结果`）；logcat 无 FATAL/AndroidRuntime 崩溃，`VideoFileFrameSource` 真机抽帧可用。
4. **离线模拟结果**：约 4 秒后显示“离线模拟结果（非真实 API）”徽标、`展示结果来源：离线模拟（Mock，非真实 API）`以及完整场景描述/主体/空间关系/当前画面分析等卡片；顶栏 Provider 为 `离线模拟（Mock）`。
5. **帧对齐**：分析区显示 `分析对应帧：frameId 10 · 00:10（与当前预览一致）`，近似框与分析帧一致；切换镜头后分析清空，旧预览帧显示“近似框不叠加在非分析帧上”。
6. **切换镜头**：点击“必需 · 主唱中景”芯片后，当前镜头变为 `主唱中景`（MEDIUM），分析状态回到“待分析”，旧分析被清空；重新开始模拟后生成对应主唱中景的新离线模拟结果。
7. **结果来源标注**：模拟结束后在设置中把 Provider 切到真实 API（`真实 API · deepseek-flash`，测试用无效本地地址），顶栏变为真实 API，但页面保留的上一离线结果仍明确标注 `展示结果来源：离线模拟（Mock，非真实 API）`，未发生来源漂移。
8. **错误场景**：设置无效 Base URL `http://127.0.0.1:9`、无效 Key 并关闭离线模拟后开始模拟，分析状态显示 `分析错误：NETWORK` 与 `CLEARTEXT communication to 127.0.0.1 not permitted by network security policy`；视频模拟继续运行，应用未崩溃。401/429/5xx/超时/非法响应由 MockWebServer 单测覆盖（未在真机逐项重放）。
9. **返回停止**：模拟运行中点击顶栏“返回”回到首页；再次进入 Live 页面看到 `已停止模拟（离开 Live 页面）`，视频模拟为停止状态（按钮为“开始模拟分析”），确认离开页面停止抽帧/分析。
10. **自然结束**：20 秒合成视频播放完后显示 `视频模拟播放结束（可点击开始重新播放）`。
11. **清理**：验证后通过设置清除测试 Key、恢复默认 Base URL 与离线模拟，应用数据保持干净；测试 Key/图片未写入日志或仓库。

未在真机验证的项目：
- 真实 API 真机 UI 端到端（真机未输入真实 Key；真实 API 已由 JVM `RealApiSmokeTest` 与 MockWebServer 单测覆盖）；
- 401/429/5xx/超时的真机逐项 UI 展示（逻辑由单测覆盖）；
- 横竖屏旋转/后台/进程重建等生命周期场景（G1 可选）。

## 5. G1.1 相机主界面重构记录（2026-12-16）

### 实现摘要

- SceneCueRoot 直接进入 LiveScreen，移除项目管理首页；首次进入只显示紧凑的拍摄任务卡，生成计划后自动进入 POSITIONING 并开始视频模拟。
- 主界面：全屏视频模拟预览（含三分线构图参考与分析帧近似框）、顶部 LIVE / SCENE·SHOT / 当前镜头、模式徽标与观察状态、底部导演建议气泡 / 缺失项 / 镜头要求、按住说话按钮、用户拍摄按钮。
- DirectingMode 独立于 DirectorPhase，由用户驱动的三态：
  - `OBSERVING`（默认）：打开应用/生成计划/切镜头/停止后进入；只显示中性的观察提示与视觉辅助，不展示导演建议；
  - `DIALOGUE`：按住说话期间临时进入；分析结果到达也不强制退出；
  - `DIRECTING`：只能由用户显式开启（HUD“开启导演模式”按钮或后续语音指令）；`DirectorState.directorModeEnabled` 保存用户偏好；松开说话后若导演模式开启则回 `DIRECTING`，否则回 `OBSERVING`；分析成功/失败不再自动切换模式；停止会话时重置为 `OBSERVING` 并关闭导演模式。
- 计划、镜头列表、完整 Shot 约束、模拟开关、分析来源/帧对齐、完整分析卡片和重新规划任务收纳在“计划/详情”底部抽屉。
- 按住说话与拍摄按钮均为明确占位：对话模式提示“语音交互将在 G1.3 接入”；拍摄提示“拍摄功能将在 G1.4 接入”。AI 不自动拍摄。

### 真机验证（PLV110 / Android 16 / 无线 ADB）

1. 重新安装 APK 启动：直接显示相机取景占位（三分线网格 + 红点“等待拍摄目标”）+ 底部紧凑任务卡（SceneCue / 拍摄目标 / “生成计划并进入拍摄”），无项目管理首页。
2. 点击“生成计划并进入拍摄”：自动生成模板计划、进入 POSITIONING 并开始视频模拟；约 5 秒后主界面显示 `LIVE`、`SCENE 01 · SHOT 01`、`舞台全景`、模式徽标 **“观察中”**、右上角按钮“开启导演模式”、`场景已识别`、`主体识别：模拟主体`、中性观察提示“AI 正在观察；开启导演模式后可查看主动建议。”、来源“离线模拟（Mock，非真实 API）”、当前镜头行、按住说话和拍摄按钮；分析结果带有 `PARTIAL` 建议但没有自动进入导演模式。
3. 点击“开启导演模式”：模式切到 **“导演模式”**，按钮变为“关闭导演模式”，底部出现“导演建议”与“还缺：构图细节需真实模型分析”。
4. 导演模式开启时按住说话：模式切到 **“对话中”**，提示“正在聆听…松开结束。语音交互将在 G1.3 接入…”；松开后回到 **“导演模式”** 并恢复导演建议。
5. 点击“关闭导演模式”后再按住说话：进入 **“对话中”**；松开后回到 **“观察中”**（`AI 正在观察；开启导演模式后可查看主动建议`）。
6. 计划/详情抽屉：可看到模板计划、镜头列表、当前镜头完整约束（景别/机位/主体/要求/时长范围/构图约束）、视频模拟控制、分析来源与帧对齐、完整分析内容、重新规划任务；切换 `主唱中景` 后主界面显示 `SCENE 01 · SHOT 02` / `主唱中景`，旧分析清空；抽屉可关闭。
7. 运行期间 logcat 无 FATAL/AndroidRuntime 崩溃；验证后应用重启停留在相机主界面（底部任务卡）。

### 尚未接入（按计划）

- 真实 CameraX 取景/录制与 Take/Coverage 联动（G1.4）；
- 真实语音 ASR/TTS、对话与指令路由（G1.3）；
- 真实 API 的真机 UI 端到端（仍由 JVM 冒烟 + MockWebServer 单测覆盖）。
## 6. G1.2 多模态 API + 场景理解记录（2026-12-16）

### 实现摘要

- 本地快速感知（高频、设备端）：新增 domain/perception/LocalFrameAnalyzer（纯 Kotlin，可单测）与 platform/media/JpegFrameMetricsExtractor（JPEG 降采样解码 → 灰度 → 指标）。每帧计算亮度、对比度、清晰度（平均 |Laplacian|）、帧间变化分与画面是否稳定；主界面 HUD 显示“本地感知：亮度… · 清晰度… · 画面稳定/画面有变化”。
- 本地指标进入上下文：摘要写入 LiveShotContext.localMetricsSummary，Provider prompt 中标注为粗略估计、不能替代视觉判断；便于模型结合本地稳定性/清晰度做分析，同时不把本地指标当作精确测量。
- 场景观察展示：OBSERVING 模式主界面底部气泡显示模型返回的“场景观察”摘要（sceneDescription + 提示开启导演模式查看主动建议）；完整场景描述、主体、空间关系、画面问题、目标匹配、置信度/异常仍在“计划/详情”抽屉。
- 观察模式仍不主动给导演建议；导演模式开关与对话模式行为保持用户控制。

### 真机验证（PLV110 / Android 16 / 无线 ADB）

1. 安装新 APK → 底部任务卡 → 生成计划并自动开始视频模拟：
   - 主界面在主体识别下方显示 本地感知：亮度偏暗 · 清晰度清晰 · 画面稳定（随合成画面变化更新）；
   - 观察模式底部显示 场景观察 与离线模拟的场景描述，并提示“开启导演模式可查看主动建议”；
   - 模式保持“观察中”，分析结果不会自动开启导演模式。
2. 真实 API 真机 UI 验证（debug 设置临时填入测试 Key，关闭离线模拟）：
   - 重启后生成计划，主界面状态显示 AI 正在分析当前画面…，随后主体识别更新为真实模型返回的 主唱（合成替身） / 左上彩色圆形元素 / 右上彩色圆形元素；
   - 打开“计划/详情”抽屉：展示结果来源：真实 API · deepseek-flash、分析对应帧：frameId 19 · 00:19（与当前预览一致）；场景描述完整识别合成占位素材（简化人形主唱、左上黄色圆形、右上紫色圆形、测试说明文字与时间码），并给出主体、空间关系、置信度等结构化内容；
   - 运行期间无 FATAL/AndroidRuntime 崩溃。
3. 验证后已清除设备上的测试 Key 与设置（恢复默认 Base URL、离线模拟），未写入日志或仓库。

### 说明与限制

- 当前本地感知帧率与视频模拟一致为 1 fps；接入 CameraX 后会提升为相机预览/分析帧率（G1.4）。
- deepseek-flash 为推理模型，真机单次分析约数秒到十秒级，UI 会保持“观察/分析中”诚实状态；后续 G1.3 对话模型与视觉模型分离选型时再评估延迟。
- 真实 API 请求仍需在 debug 构建设置中手动填入测试 Key；正式阶段改为商家 API/后端。
## 7. G1.3 对话内核 + TTS 记录（2026-12-16）

### 设备能力与方案选择

- PLV110 上没有可用的系统语音识别服务（RecognitionService / RECOGNIZE_SPEECH 均为空），所以按用户选择采用“无 ASR 依赖方案”：先落地对话内核、意图路由、TTS 与文字对话兜底，SpeechInput 接口预留，后续可接云端或离线 ASR。
- 设备有系统 TTS 服务（com.oplus.ttsaccessibilityengine）；已在 AndroidManifest.xml 增加 ndroid.intent.action.TTS_SERVICE queries（Android 11+ 包可见性），真机日志确认 TTS ready 与播放请求成功。

### 实现摘要

- domain/dialogue：DialogueTurn / DialogueRequest / DialogueOutcome / DialogueProvider；DialogueIntentRouter 本地确定性解析“开启/关闭导演模式、下一个/上一个镜头、拍好了”等指令，不依赖远程模型。
- data/dialogue：
  - MockDialogueProvider：离线、上下文相关的确定性回复（提及当前镜头、最新画面摘要/建议、调整请求等）；
  - OpenAiCompatibleDialogueProvider：OpenAI 兼容 chat/completions 文本对话，携带当前项目/场景/镜头约束、最新分析、本地指标和最近 10 条历史；错误映射与视觉 Provider 一致；
  - 对话来源在面板中明确标注“离线模拟对话（非真实 API）”或“真实 API 对话 · 模型名”。
- domain/voice + platform/voice：VoiceOutput / SpeechInput 接口；UnavailableSpeechInput 预留；AndroidTtsVoiceOutput 中文优先 TTS（失败回退默认语言），播报回复并以 QUEUE_FLUSH 打断上一条。
- UI/流程：
  - 打开应用默认相机观察界面（不再显示居中任务卡），无项目时按住/点击说话按钮进入 DIALOGUE 并打开对话面板；
  - 对话面板：来源标注、说明（本机无 ASR → 文字兜底 / SpeechInput 已预留）、历史对话气泡、输入框、发送、结束对话；发送中显示“AI 导演正在思考…”；
  - 无项目时发送文字目标 → 生成模板计划、保存快照、进入 POSITIONING、自动开始视频模拟、保持对话模式并回复确认（TTS 播报）；结束对话回到观察模式；
  - 已有项目时：本地指令直接改状态（导演模式开关、切镜头、拍好了 提示 G1.4 接入）；其他问题交给对话 Provider（携带当前上下文与历史），回复 TTS 播报；对话历史上限 60 轮；
  - DirectingMode.DIALOGUE 现在允许在 PLANNING 进入，对话期间切镜头保持对话模式；BackHandler 支持返回关闭对话/抽屉。

### 真机验证（PLV110 / Android 16 / 无线 ADB）

1. 安装新 APK 启动：直接进入相机观察界面（无居中任务卡、无项目时隐藏导演模式开关），底部“按住说话 · 与 AI 导演沟通”可用；点击后进入“对话中”并打开“与 AI 导演对话”面板，明确显示“离线模拟对话（非真实 API）”和“本机暂无可用的语音识别服务，当前使用文字对话兜底；SpeechInput 已预留”。
2. 在对话输入框输入拍摄目标 shoot a 30s campus stage short film 并发送：
   - 自动生成模板计划（1 Scene、3 必需 + 1 可选 Shot），进入 POSITIONING 并开始视频模拟；
   - 对话气泡显示用户目标与 AI 回复“好的，已根据你的目标生成拍摄计划…当前镜头是「舞台全景」。默认处于观察模式…”，面板保持对话中；
   - logcat：SceneCueTts: TTS ready langResult=1，speak len=83 result=0（系统 TTS 接受播报）。
3. 点击“结束对话”：面板关闭，主界面回到“观察中”，视频模拟持续运行并显示 本地感知、场景观察；无 FATAL/AndroidRuntime 崩溃。
4. 单元测试覆盖意图路由、Mock 对话上下文回复、OpenAI 兼容对话请求构造/上下文与历史注入/401/429/空响应/缺 Key。

### 尚未接入（按计划）

- 真实 ASR：SpeechInput 尚未接平台实现（本机无系统识别服务）；后续需选择云端 ASR（/audio/transcriptions 类接口，需 ASR baseUrl/model/key）或离线 ASR 模型。
- 对话内核的真实 API 真机端到端（Mock 对话已真机验证；真实对话 Provider 已由 MockWebServer 单测覆盖，待与 ASR/Key 一起在真机验证）。
- Take/Coverage 联动与真实拍摄（G1.4）。
## 8. 语音会话状态机与极简同页面板记录（2026-12-16）

### 交互定稿（方案 B：点击开启的连续语音会话）

- VoiceSessionState：OFF（未开启交流）→ LISTENING（我在听……）→ ANSWERING（正在回答）→ WAITING（继续交流，无需再次点击）；再次点击麦克风按钮随时 STOP → OFF。
- 打断：ANSWERING 期间再次点击麦克风会立即停止 TTS 并结束会话；后续接入语音输入时，speech_started 会在本地 VAD 检测到用户说话时打断 TTS 并回到 LISTENING（INTERRUPT 转移已实现并单测）。
- 导演模式：开启时自动开启语音会话（用户可手动关闭麦克风）；会话空闲且出现新的有效建议时进行一次主动 TTS 播报（同一建议不重复、15 秒最小间隔、低置信度/UNABLE 不播报）；关闭导演模式时若语音是导演模式自动开启的则一起关闭麦克风，否则保留用户手动开启的语音会话。
- 观察模式绝不默认开启麦克风；默认 OFF。

### 极简界面（按反馈移除文字输入与话痨）

- 相机页不再显示文字输入框、发送按钮或历史聊天墙；VoicePanel 只展示当前语音状态标题/一行副标题、来源标记（离线模拟/真实 API）、ANSWERING 时最多两行的当前回答，以及一行错误提示（如有）。
- 底部主按钮按状态显示：点击与 AI 导演交流 / 正在聆听 · 点击关闭麦克风 / 正在回答 · 点击关闭麦克风 / 继续交流 · 点击关闭麦克风。
- AI 输出缩短：Mock 对话回复改为 1 句短反馈/单个动作（不超过约 20 字）；真实对话 Provider prompt 强制“一句短句（<=25 字）、只给一个动作、不要问候/复述/长篇解释”，并对返回内容截断为第一句（<=60 字）；Mock 视觉建议缩短为“微调构图”，主动播报前缀“模拟建议：”；计划创建、切镜头、导演模式开关等回复均压缩为短句。
- 对话历史仍在后台保留用于上下文记忆（最近 60 轮；模型取最近 10 条），但不在主界面铺开。

### 真机验证（PLV110 / Android 16 / 无线 ADB）

1. 新 APK 启动直接进入相机观察界面，无居中任务卡、无文字输入；底部按钮为“点击与 AI 导演交流”。
2. 点击按钮 → 模式切到“对话中”，同页出现“我在听…… / 说出你的拍摄想法”状态面板，底部按钮变为“正在聆听 · 点击关闭麦克风”；UI 层级中 EditText 数量为 0（确认无文字输入）。
3. 再次点击按钮 → 麦克风关闭，回到观察界面。
4. TTS 真机验证（本次构建）：SceneCueTts: TTS ready langResult=1；导演模式主动播报 `模拟建议：微调构图` 日志为 `speak len=9 result=0`，面板在 ANSWERING 只显示该短句，播报结束后自动回到 WAITING（继续交流）。
5. 麦克风关闭验证：点击底部“正在回答 · 点击关闭麦克风”后语音面板消失、回到导演模式视觉建议界面，导演模式保持开启；无 FATAL/AndroidRuntime 崩溃。
6. “计划/详情”抽屉在无项目时仍可作为接入 ASR 前的开发兜底：通过任务表单生成模板计划后返回相机页，主界面保持默认观察模式。

### 说明与下一步

- 本机无系统 ASR；移除文字输入后，新项目创建需在 ASR 接入后通过语音目标完成。SpeechInput 接口已预留；建议下一步接云端 ASR（/audio/transcriptions 类接口）或离线 ASR，并加入本地 VAD：只在会话开启且检测到语音片段时上传，麦克风状态保持清晰可见。
- G1.4（Shot/Take/Coverage + CameraX 拍摄闭环）尚未开始。
## 9. 底部双入口交互原型记录（2026-12-16）

### 实现摘要

- 状态管理（独立于 DirectingMode 工作模式）：domain/interaction/InputInteraction.kt
  - InputInteractionState：COLLAPSED / TEXT_EXPANDED / VOICE_EXPANDED / VOICE_LISTENING / VOICE_PROCESSING / AI_RESPONDING；InputChannel：NONE / TEXT / VOICE。
  - InputInteractionReducer 纯函数，单测 8 个覆盖：展开/收起、文字提交→回答→回文字、语音聆听→处理→回答→等待下一句、打断、渠道切换保留、错误渠道事件忽略。
- 底部统一交互栏：
  - COLLAPSED：左右“文字输入 / 语音交流”等宽 50%、同高 56dp、同视觉权重；上方为拍摄占位按钮。
  - TEXT_EXPANDED：多行输入框（2–4 行）、发送按钮、“语音交流”切换入口与“收起”；Crossfade(tween 220ms) + animateContentSize 平滑展开/收起；Activity 设置 djustResize + HUD imePadding，键盘弹出时顶部 HUD 仍可见。
  - VOICE_EXPANDED / VOICE_LISTENING / VOICE_PROCESSING / AI_RESPONDING：麦克风状态、AudioWaveform 动态音频波形（聆听/回答无限动画、空闲静态）、识别状态/识别结果、回答文本、“文字/关闭”入口；点击“关闭”停止采集/播报并回 COLLAPSED。
  - 原型语音（未接真实 ASR）：VOICE_EXPANDED 显示“模拟说话（原型）”；点击后进入 VOICE_LISTENING（1.2s 或“说完了”）→ VOICE_PROCESSING（0.6s 识别）→ AI_RESPONDING（调用现有 Mock/真实对话 Provider + TTS）→ 自动回 VOICE_EXPANDED；AI_RESPONDING 提供“打断并再说（原型）”，取消 TTS 与在途任务并重新聆听。
  - 共享上下文：文字与语音共用 dialogueHistory/dialogueTurns；切换输入渠道或收起不清空历史；无项目时文字输入或语音原型发送拍摄目标均可生成计划。
  - 工作模式独立：打开任一输入渠道进入 DIALOGUE（若未开启导演模式）；启用导演模式时工作模式为 DIRECTING，若输入栏 COLLAPSED 则自动展开语音渠道（可手动关闭）；导演模式仅对语音渠道空闲且出现新的有效建议做一次短 TTS 播报（15s 节流、去重、低置信度跳过）。
- 对话输出保持精简：Mock 回复短句；真实对话 prompt 要求一句≤25 字并对返回截断第一句≤60 字；主动播报“模拟建议：微调构图”（真机 TTS 日志 len=9 result=0）。

### 真机验证（PLV110 / Android 16 / 无线 ADB）与截图

截图保存在 docs/screenshots/：

-  1_collapsed.png：底部“文字输入 | 语音交流”双入口收拢态。
-  2_text_expanded.png：文字输入展开（多行输入框 + 发送 + 语音交流/收起；键盘弹出且顶部 HUD 仍可见）。
-  3_text_responding.png：文字发送后生成计划、AI 短回复（TTS len=15 result=0）。
-  4_voice_expanded.png：语音展开（麦克风已开启、波形、上一句上下文保留、模拟说话入口）。
-  5_voice_listening.png：模拟说话后的 VOICE_LISTENING（动态波形/正在聆听）。
-  7_voice_responding.png：VOICE_PROCESSING → AI_RESPONDING（AI 正在回答 + TTS 短句）。

交互验证：

1. 启动应用直接进入相机主界面，底部双入口各 50% 宽度、同高；点击“文字输入”展开面板，键盘弹出时顶部 HUD 仍可见（修复前 adjustPan 会移出屏幕，已改为 adjustResize + imePadding）。
2. 文字发送英文拍摄目标后生成模板计划并开始视频模拟，AI 回复面板显示短句，TTS 播报成功；随后在文字面板点“语音交流”，语音面板显示上一句上下文，验证共享上下文未清空。
3. 语音原型点击“模拟说话（原型）”→ 聆听状态（动态波形）→ 自动/手动“说完了”→ 处理中 → AI 正在回答（短句+TTS）→ 自动回到“语音已开启 · 等待下一句”；回答中触发“打断并再说（原型）”会立即停播并重新聆听（TTS 两次 len=7 result=0）。
4. 点击“关闭”/返回收拢为双入口，停止采集/播报；日志无 FATAL/AndroidRuntime 崩溃。
5. 单测：InputInteractionReducerTest 8 个状态切换测试全部通过；全量 101 tests, 0 failed / 1 skipped；:app:assembleDebug 成功。

### 尚未接入

- 真实 ASR：语音渠道当前为原型模拟（语音状态机、波形、打断/播报链路已就绪）；SpeechInput 预留，后续接云端/离线 ASR 时替换“模拟说话（原型）”入口，计划本地 VAD 仅在检测到语音片段时上传。
- G1.4 Shot/Take/Coverage + CameraX 拍摄闭环。
## 10. G1.4 CameraX 真实拍摄 + Take/Coverage 闭环记录（2026-12-16）

### 实现摘要

- CameraX（1.3.4）接入：platform/camera/CameraXController
  - PreviewView 真实相机预览（后置摄像头，FILL_CENTER），替换授权时的合成视频模拟；相机权限拒绝时自动保留视频模拟作为降级路径，文字输入/对话不受影响。
  - ImageAnalysis（STRATEGY_KEEP_ONLY_LATEST）每 1 秒把最新帧转换为 NV21 → JPEG LiveFrame，交给现有 LiveFrameSource/LiveAnalysisCoordinator 流水线（复用本地感知、Mock/真实 VLM 与对话上下文）。
  - VideoCapture<Recorder>（Quality.HD，降级 SD）录制 MP4 到 pp/files/projects/{projectId}/media/{takeId}.mp4；有 RECORD_AUDIO 权限时 withAudioEnabled()，拒绝音频权限则无声降级；录制回调等待 VideoRecordEvent.Finalize。
  - manifest 声明 CAMERA 与 RECORD_AUDIO；Compose 启动时通过 RequestMultiplePermissions 一次性申请，权限结果同步到 ViewModel。
- 拍摄流程与状态机：
  - 用户点击“拍摄”：POSITIONING → TargetReached(camera-2d) → READY_TO_CAPTURE → StartCapture → CAPTURING；录制中按钮变为停止、顶部显示 REC 00:xx。
  - 再点“停止”：等待编码完成并生成 Take（cameraMode=CAMERA_2D、hasAudio、起止单调时钟、durationMs、assetUri），保存 Take JSON 后 CaptureCompleted → REVIEWING。
  - TakeReviewPanel：内嵌 VideoView 循环预览 + 时长/音频标记；“接受” → TakeAccepted（ACCEPTED）→ 更新覆盖 → 进入下一必需镜头或 AllRequiredShotsDone → PROJECT_REVIEW；“重拍” → RetakeRequested（NEEDS_RETAKE）；“拒绝” → TakeRejected（REJECTED）。
  - DirectorEngine.bindCoverage() 将 CoverageCalculator 结果注入 reducer 上下文，FinishProject 校验 missingRequiredShotIds；NextShotResolved 清空上一镜头 Live 分析与模式并重新进入 POSITIONING。
- 覆盖与持久化：
  - “计划/详情”新增“覆盖状态”卡；镜头列表 chip 显示状态（未开始/拍摄中/待审核/已覆盖/需重拍/已跳过）；
  - ProjectStore.loadLatestProject() 扫描项目目录并选择最新 plan.v{n}.json（按 Project.updatedAt 优先、文件修改时间次之）；启动时恢复 Project/Takes/Overrides/Coverage，并自动定位到首个缺失必需镜头开始分析；
  - PROJECT_REVIEW 顶部面板显示“必需镜头覆盖 3/3”与“完成项目”；COMPLETED 显示“项目已完成”。

### 真机验证（PLV110 / Android 16 / 无线 ADB）

1. 安装新 APK（versionName  .3-g1.4）并通过系统权限弹窗允许相机与麦克风：logcat 出现 SceneCueCamera: camera ready，预览为真实相机（非合成视频）；权限弹窗中拒绝/未授权场景回退视频模拟路径保留。
2. 真实录制：点击拍摄 → 顶部显示 ● REC 00:03；3 秒后点击停止 → Take 审核面板显示 Take 审核 9.8s · 含音频，内嵌 VideoView 可循环播放，文件写入 projects/{projectId}/media/take-*.mp4 与 	akes/take-*.json。
3. 点击“接受”：Take 标记 ACCEPTED，SCENE 01 · SHOT 01（舞台全景）覆盖完成，自动进入 SCENE 01 · SHOT 02（主唱中景）并重新开始新镜头分析（旧分析清空）。
4. 重复“拍摄 → 停止 → 接受”完成主唱中景（SHOT 02）与主唱特写（SHOT 03）：进入 PROJECT_REVIEW，面板显示 必需镜头覆盖 3/3 · 可选 0/1 与“完成项目”按钮（截图 docs/screenshots/08_project_review.png）；点击后显示 项目已完成（截图  9_project_completed.png）。
5. 重启恢复：在已接受 1 个 Take 后 force-stop 并重启应用，自动恢复项目、Takes 与覆盖状态，直接定位到缺失的 SCENE 01 · SHOT 02 并恢复分析；相机自动重新 ready。
6. 运行期间 logcat 无 FATAL/AndroidRuntime 崩溃。

### 尚未接入

- ARCore 3D 机位、空间探针、位姿 sidecar（G1.4 目前为 2D CameraX 模式）。
- 真实 ASR（语音渠道仍为原型模拟）。
- 项目/场景管理多项目列表（当前仅恢复最近项目；旧项目保留在 files/projects 下）。

## 11. G1.4 真机复核与旋转适配记录（2026-12-16）

### 真机复核发现
- 真实 CameraX 画面 + 真实 DeepSeek：已实际返回镜头内真实环境分析（识别到瓷砖墙、插排与线缆、展板，随后识别到桌面笔记本电脑、电源插排、手持瓶状物与手、前景遮挡等），来源标注 `真实 API · deepseek-flash`；确认不是合成视频画面。
- 发现并记录的问题：
  1. `deepseek-flash` 在真实相机连续调用下延迟较长，状态长时间处于 `AI 正在分析当前画面…`；需后续观察/调整节流或模型。
  2. CameraX 分析帧 `timestampMs` 之前写入 `System.currentTimeMillis()`，导致“当前预览帧 29957104:19”之类的错误时间显示；已修复为相对相机会话起始的单调毫秒。
  3. 屏幕旋转时 Preview/ImageAnalysis/VideoCapture targetRotation 未同步，分析帧会横置/近似框错位；已修复。
- 复核过程中未出现 FATAL/AndroidRuntime 崩溃；验证结束后已清除设备上的测试 Key 并恢复离线模拟。

### 旋转适配措施
- `AndroidManifest`：`MainActivity` 增加 `configChanges="orientation|screenSize|screenLayout|smallestScreenSize|keyboardHidden"`，旋转不重建 Activity，CameraX 会话与 ViewModel 保持。
- `CameraXController`：
  - `attach(..., rotation)` 初始化并绑定 `Preview/ImageAnalysis/VideoCapture` 的 targetRotation；
  - `updateTargetRotation(rotation)` 在显示旋转变化时同步三者；
  - `ImageAnalysis` 帧按 `imageInfo.rotationDegrees` 旋转 JPEG 输出后再进入现有 Live 分析流水线（本地感知、VLM、近似框对齐）；
  - `LiveFrame.timestampMs` 改为 `SystemClock.elapsedRealtime() - sessionStartElapsedMs`。
- `LiveScreen/LiveHud`：监听 `LocalView.display.rotation` 与 `LocalConfiguration.orientation`；横屏/键盘弹出使用紧凑 HUD（减少纵向占用、隐藏非必要行），文字/语音面板保持在键盘上方且不遮挡关键取景区域。
- 真机验证（PLV110 / Android 16）：
  - `adb shell settings put system user_rotation 1` 旋转横屏：日志 `SceneCueCamera: target rotation updated to 1`，Activity 进程未重建，HUD 自动压缩为横屏布局（顶部行 + 模式/状态行 + 建议 + 双入口/快门均在屏幕内）。
  - 横屏下打开文字输入面板：面板与发送按钮均位于屏幕可见范围内，无崩溃。
  - 旋转回竖屏 `user_rotation 0`：日志 `SceneCueCamera: target rotation updated to 0`，布局恢复竖屏完整 HUD。
- 说明：横屏旋转时录制中的视频方向由 CameraX `VideoCapture.targetRotation` 同步；旋转过程中的录制已做基础验证（无崩溃/继续录制），长时间横竖屏混录尚未作为专项证据。

## 12. 按用户需求生成拍摄计划（LLM）与窗外场景提示修复

### 问题定位
- 旧 `TemplateProjectPlanService` 对所有任务硬编码“校园舞台短片/主唱/舞台镜头”，且启动时自动恢复最近旧项目，导致用户进入 App 始终看到舞台模板。
- 旧规划逻辑按关键词在“舞台模板/通用模板”间分流，并不能真正理解用户需求。
- 真实 API 视觉 prompt 未说明“窗框/玻璃可能是刻意构图”，且缺少“不要每帧重复相同建议”的约束，隔窗拍操场时模型持续提示移开遮挡物。

### 修复
- 新增 `SceneCuePlanService`（`data/plan`）：当真实 API 已配置且非模拟时，调用已配置的 OpenAI-compatible `/chat/completions` 模型，将用户自然语言任务交给 LLM 生成符合 Schema 的 `Project/Scene/Shot(s)` JSON；解析时严格校验并重建 ID，对未知枚举/非法引用做安全降级；解析失败、HTTP 错误或离线模拟时回退到中性模板并在 UI 标注“模板兜底计划（非 AI）”。
- `TemplateProjectPlanService` 移除关键词舞台分支，仅作为确定性兜底：按任务文本生成 1 Scene + 3 必需 + 1 可选 Shot（全景/中景/特写/环境细节），不虚构“主唱”或舞台。
- `LiveViewModel` 记录 `PlanSource` 并在计划/详情与生成状态文案中区分“AI 生成计划（按你的需求分析）”与“模板兜底计划（非 AI）”；空任务默认文本改为中性“记录当前场景”，移除校园演出默认值。
- `OpenAiCompatibleLiveProvider` 的视觉分析 prompt 新增：隔窗/玻璃/门框/栏杆属于场景结构时不要自动判定为遮挡物（除非确实挡住目标），若当前构图合理则 `KEEP_FRAMING`，避免逐帧重复相同建议。
- “计划/详情”内保留“清除当前项目，开始新拍摄”，可删除旧项目（保留 API 设置）并回到全新相机界面。

### 验证
- 单测：`SceneCuePlanServiceTest` 4 项（模型计划解析/按需求文案与主体映射、非法 JSON 回退、401 回退且不泄露 Key、Mock 模式不发请求）+ `ProjectPlanServiceTest` 新增兜底不推断舞台/主唱测试；全量 `111 tests, 0 failed / 2 skipped`（跳过的是 opt-in 真实 API 冒烟测试）。
- 真实 API 冒烟（`SCENECUE_RUN_REAL_API_SMOKE=1`，JVM，任务“在窗边拍操场上的学生活动，窗框作为前景构图，不要当作遮挡物”）：`source=AI_GENERATED`，生成主体“操场上的学生群像 / 窗框与窗台”，镜头包含“窗边取景的操场全景 / 学生活动中景 / 窗边学生特写 / 环境细节（可选）”，要求包含“以窗框为前景框架构图，不将窗框判作遮挡物”。
- 真机（PLV110 / Android 16，真实 `deepseek-flash`）：在文字输入发送英文任务 `shoot playground through window keep window frame in frame` 后，计划生成为“隔窗全景：窗框框住整个操场”，UI 显示真实 API 且开始分析当前画面；验证后已清除测试项目并保留 API Key，App 留在全新“准备拍摄”界面。

## 13. 相机控件、HUD 精简、横屏适配与文字/语音体验修复

### 相机控件（`CameraXController` + `LiveScreen`）
- 新增 `CameraControlState`（`StateFlow`）：焦段/倍率/变焦范围、曝光补偿范围与 EV、对焦状态、拍摄模式、拍照中状态。
- 变焦：双指捏合（`detectTransformGestures`）与 `−/+` 按钮（`setZoomRatio`），点击倍率复位 1x；通过 `Camera2CameraInfo` 读取主摄焦距与传感器尺寸计算 35mm 等效焦段，当前倍率下实时显示（如 `23mm · 1x` → `36mm · 1.6x`）。
- 照片/视频：`CameraCaptureMode.PHOTO` 时会话绑定 `ImageCapture`（预览+分析+拍照），视频模式绑定 `VideoCapture`；切换时重建 CameraX 会话且保持 1fps 分析帧流；照片保存为 `projects/<id>/media/<takeId>.jpg`，生成 `ShotMediaType.PHOTO` 的 Take，进入“照片审核”面板（静态图预览、接受/重拍/拒绝），并正常参与 Coverage 计算。
- 对焦：点击预览任意点按归一化坐标调用 `startFocusAndMetering(FLAG_AF|FLAG_AE)`，画面显示白色对焦圈（非黄色识别框）；工具栏提供中心自动对焦按钮。
- 亮度：读取 `ExposureState` 支持范围，太阳图标展开曝光补偿滑杆（EV 实时显示，`setExposureCompensationIndex`）。

### HUD 与布局
- 精简约 HUD：顶部只保留当前镜头标题（单行省略）、短状态文本、`导演`/`计划`/设置图标；移除 `LIVE`、`真实 API`、`SCENE 01 · SHOT 01`、`观察中` 模式 chip、主体识别行、本地感知行与长镜头要求行；错误/提示仍按需显示。
- 移除真实相机与帧预览上的黄色主体框；保留极淡三分线网格；焦点环为白色。
- 底部输入从通栏“文字输入/语音交流”改为两个圆形图标（键盘/麦克风）+ 居中快门；拍摄建议气泡压到最多 2 行。
- 工具栏一行容纳变焦/焦段、照片/视频切换、自动对焦、亮度；曝光滑杆仅在点击太阳图标时展开。
- 横屏使用同一紧凑布局但限制宽度（建议气泡 `max 360dp`、输入面板 `max 520dp`、审核面板 `max 440dp`），控件居中；键盘弹出时隐藏顶部与底部控件只保留输入条。

### 文字输入与语音
- 文字面板改为单行紧凑输入 + 发送/收起，输入文本保存在局部状态，不再每次按键触发整个 LiveScreen/ViewModel 状态重组；发送改用 IME Send 或按钮，发送后立即收起键盘并显示进度条。
- 计划生成放到 `Dispatchers.IO`；文本对话回复后直接结束响应态（不再等待 TTS 播报），首次创建计划完成后自动折叠输入面板，避免“发完文字卡住”。
- 语音：实测设备 `adb shell cmd package query-services -a android.speech.RecognitionService` 返回 `No services found`，无系统语音识别服务；麦克风图标现在明确提示“此手机没有系统语音识别服务，请用键盘输入”，不再运行虚假的“模拟说话”并移除了默认校园演出语音台词；真实 ASR 仍属后续云端/离线接入项。

### 计划质量
- `SceneCuePlanService` 规划 prompt 增强为专业摄影指导：按任务自由规划 3–5 个镜头（2–4 必需 + 1 可选，不机械套 3+1）、镜头顺序/景别有变化、要求具体可执行（最多 3 条/每条 ≤20 字）、可给出变焦/焦段建议、标题 ≤12 字/目标 ≤40 字/场景描述 ≤80 字，避免空泛模板话。
- 真实 API 冒烟复测（同“窗边拍操场”任务）：`title=窗边操场活动`，4 个镜头“窗框前景全景 / 窗格中学生 / 长焦抓拍特写 / 缓慢横移收尾”，要求含 `窗框不遮挡学生主体 / 建议2x长焦 / 建议3x长焦压缩`，标题/描述更短更具体。

### 真机验证（PLV110 / Android 16）
- 变焦/焦段：初始 `23mm · 1x`，点击 `+` 两次变为 `36mm · 1.6x`，点击倍率复位 1x。
- 照片模式：切换“照片”后快门文案变为“拍照”，真实拍照生成 `take-...jpg` 文件并显示“照片审核 / 照片 · 静态图像”面板；测试 Take 已拒绝并清理，未影响用户计划。
- 亮度：点击太阳图标出现亮度滑杆与 EV 文本，点击右侧后读数从 `0.0 EV` 变为 `+2.0 EV`。
- 文字输入：键盘图标打开单行输入面板，输入 `what framing is good` 发送后键盘收起、面板回到建议区域并显示 AI 回复“到看台高处俯拍，让跑道边线作引导线”，无卡死/崩溃。
- 语音：点击麦克风显示“此手机没有系统语音识别服务，请用键盘输入”。
- 横屏（`user_rotation 1`，2354×1080）：标题/按钮/建议/相机控件/快门/图标均位于屏幕范围内（最高内容 y≈1020 < 1080），无超长控件；恢复 `user_rotation 0`。
- 全程无 FATAL EXCEPTION / CameraX bind 错误；最终已安装最新 APK，保留用户计划与 API Key。