# SceneCue（G0 基线 + G1 Live AI 导演能力 + G1.1 相机主界面 + G1.2 场景理解）

通用 AI 影像导演的 Android 产品工程。当前已完成 G0 工程基线、G1 Live AI 导演的 Phase 1–4、G1.1 相机主界面重构，以及 G1.2 多模态场景理解与本地快速感知：**打开应用直接进入相机为主的 Live 工作台（视频模拟占位）→ 本地快速感知 + 多模态 API 低频场景理解 → 结构化分析 → 用户控制的三态导演交互**。G1 不包含实时 CameraX 采集、AR 机位、精确移动、拍摄保存和覆盖闭环，`LiveFrameSource` 已为后续 CameraX 预留接口；语音输入输出与真实拍摄目前是明确标注的占位入口。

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
  - `DirectingMode` 三态：默认 `OBSERVING`（观察中，静默更新视觉提示）；用户按住说话进入 `DIALOGUE`（对话中）；`DIRECTING`（导演模式）只能由用户显式开启/关闭（`directorModeEnabled` 用户偏好），分析结果不会自动切换模式；与 `DirectorPhase` 解耦
- `domain/perception/LocalFrameAnalyzer` + `platform/media/JpegFrameMetricsExtractor`（G1.2）：每帧在设备端快速计算亮度/对比度/清晰度（Laplacian）/帧间变化与稳定性，作为高频视觉提示源；摘要写入 `LiveShotContext.localMetricsSummary` 并进入 Provider prompt，HUD 显示“本地感知：亮度… · 清晰度… · 画面稳定/有变化”
- 场景理解：`OBSERVING` 模式主界面显示模型返回的场景观察摘要（不再只有通用占位文案），详细场景描述/主体/空间关系/画面问题/目标匹配等在“计划/详情”抽屉中查看；真实 API 已在真机 UI 端到端验证（`真实 API · deepseek-flash`，正确识别合成测试画面）
- `platform/media/VideoFileFrameSource`：从 assets/本地 URI 每 1 秒抽 JPEG 帧；无相机权限要求
- `ui/live`：**G1.1 相机为主界面**（`SceneCueRoot` 直接进入 `LiveScreen`，不再有项目管理首页）
  - 全屏预览（视频模拟占位 + 三分线构图参考 + 分析帧近似框）、顶部 LIVE / SCENE·SHOT / 模式徽标、底部导演建议气泡 + 镜头缺失项 + 按住说话按钮 + 用户拍摄按钮
  - 首次进入显示紧凑的拍摄任务输入卡；生成模板计划后自动进入指导并开始视频模拟
  - “计划/详情”底部抽屉收纳：模板计划、镜头列表切换、完整 Shot 约束（类型/机位/主体/要求/时长范围/构图约束）、模拟开关、结果来源与帧对齐、完整分析卡片/建议/置信度/异常、重新规划任务
  - 结果来源按实际 Provider 标注；预览帧与分析帧分离标注；近似框只叠加在分析对应帧
  - 按住说话进入 `DIALOGUE` 模式并明确提示“语音交互将在 G1.3 接入”；拍摄按钮明确提示“G1.4 接入”；AI 不会自动拍摄
  - 离开/退出时停止抽帧、取消在途请求并停止 Live 会话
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

## G1.1 / G1 Live 演示流程

1. 安装 debug APK（无需相机权限；manifest 只需要 INTERNET）。
2. 打开应用直接进入相机为主界面：首次显示紧凑任务卡（相机画面占位在背景）。
3. 输入任务文本 → 点击“生成计划并进入拍摄”：生成模板计划（1 Scene、3 必需 + 1 可选 Shot），自动进入 `POSITIONING` 并开始视频模拟（默认离线模拟 Mock）。
4. 主界面观察：顶部 `LIVE / SCENE 01 · SHOT 01 / 当前镜头`，默认模式为“观察中”；右上角提供“开启导演模式/关闭导演模式”用户开关；中部为三分线构图参考；底部显示观察提示、按住说话与拍摄按钮。
5. 点击“开启导演模式” → 切到“导演模式”并展示导演建议与“还缺”项；关闭后回到“观察中”。
6. 按住“按住说话 · 与 AI 导演沟通” → 模式临时切到“对话中”，提示“语音交互将在 G1.3 接入”；松开后：导演模式开启则回“导演模式”，未开启则回“观察中”。
7. 点击“拍摄”按钮 → 仅显示占位提示（G1.4 接入），不会自动录制，拍摄始终由用户决定。
8. 点击右上角“计划/详情”打开底部抽屉：查看计划/完整 Shot 约束、切换镜头、启停视频模拟、查看分析来源/帧对齐/完整分析内容、重新规划任务。
9. 右上角“设置”（仅 debug）：保持/切换离线模拟，或填测试 API Key + 关闭离线模拟；Key 不回显明文、不进日志/仓库。
10. 异常验证：断网 / 错误 Key / 错误模型 → 状态显示错误，视频模拟继续运行；上一有效结果保持来源标注。

## 已知边界与未完成项

- 真实 API 冒烟已完成：`deepseek-flash` @ `api.deepseek.com`，合成测试帧返回 `SUCCESS`（约 9 秒，完整解析为 LiveAnalysis）；详见 `docs/G1_ACCEPTANCE.md`。`deepseek-flash` 会消耗推理 token，请求 `max_tokens` 已设为 8192；G1.2 已在真机 UI 上验证真实 API 返回的场景理解（来源标注 `真实 API · deepseek-flash`，合成画面识别完整），验证后已清除测试 Key 并恢复离线模拟。
- 真机实测已完成（PLV110 / Android 16 / 无线 ADB）：旧版 Live 链路见 `docs/G1_ACCEPTANCE.md` 第 4 节；G1.1 相机主界面见第 5 节；G1.2 本地感知与真实 API 场景观察见第 6 节。
- 当前仍为视频模拟输入，尚无真实 CameraX 取景/录制（G1.4）和真实语音 ASR/TTS（G1.3）；语音和拍摄按钮均为明确占位。
- 后续阶段：G1.3 实时语音输入输出与连续对话，G1.4 Shot/Take/Coverage + CameraX 拍摄闭环；之后再进入 P0 AR 真机证据复核、AR 录制 + 音频合流、空间探针与空间机位。

## 文档

- [G1 Live AI 复用与接口设计](docs/SceneCue_G1_LiveAI_复用与接口设计.md)
- [G1 收口验收记录](docs/G1_ACCEPTANCE.md)
- [G0 工程启动规范](docs/SceneCue_G0_工程启动规范.md)
- [Data Schema v1](docs/SceneCue_Data_Schema_v1.md)
- [总体方案 v3](docs/SceneCue_通用AI影像导演_总体方案_v3.md)
- [测试素材说明](docs/TEST_ASSETS.md)

## 验证记录（2026-12-16）

- `:app:testDebugUnitTest`：84 个测试，0 failed / 1 skipped（跳过的是默认门禁的 `RealApiSmokeTest`）
  - 常规 83 个全部通过：原 G0 37 个（Schema 5 / Coverage 10 / JsonProjectStore 5 / PhaseReducer 14 / ProjectPlanService 3）+ G1/G1.1 40 个（LiveAnalysis 9 / Coordinator 8 / LiveDirector 12 / OpenAiProvider 8 / ProviderLabels 3）+ G1.2 本地感知 6 个（LocalFrameAnalyzer 6）
  - 真实 API 冒烟（`SCENECUE_RUN_REAL_API_SMOKE=1` 单独执行）：通过，`deepseek-flash` @ `api.deepseek.com`，约 8988 ms，返回并解析为 `analysisStatus=PARTIAL`、`goalMatch=PARTIAL`、`decision=RETRY`；脱敏记录见 `app/build/reports/live_api_smoke.txt`
- `:app:assembleDebug`：成功
- APK：`app/build/outputs/apk/debug/app-debug.apk`（约 10.2 MB，含合成测试视频）
- 真机/UI：PLV110（Android 16）无线调试实测通过（旧版 Live 链路见 `docs/G1_ACCEPTANCE.md` 第 4 节；G1.1 相机主界面与用户控制三态见第 5 节；G1.2 本地感知行、场景观察摘要与真实 API 场景理解 UI 见第 6 节）
- 说明：项目按用户要求位于 `C:\Users\FISHROSE\Desktop\硅\SceneCue`；`scripts/run-gradle.bat` / `scripts/run-gradle.ps1` 通过 `subst` 临时映射 ASCII 盘符规避 Windows 中文路径下 Gradle 测试 worker 的类路径编码问题（直接在该中文路径下运行 `gradlew.bat :app:testDebugUnitTest` 仍会失败）
