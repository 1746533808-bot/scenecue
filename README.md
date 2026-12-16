# SceneCue（G0 基线 + G1 Live AI 导演能力）

通用 AI 影像导演的 Android 产品工程。当前已完成 G0 工程基线与 G1 Live AI 导演的 Phase 1–4：**视频模拟 → 多模态 API → 结构化分析 → 导演决策/建议展示**。G1 不包含实时 CameraX 采集、AR 机位、精确移动、拍摄保存和覆盖闭环，`LiveFrameSource` 已为后续 CameraX 预留接口。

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
- `platform/media/VideoFileFrameSource`：从 assets/本地 URI 每 1 秒抽 JPEG 帧；无相机权限要求
- `ui/live`：`LiveScreen` / `LiveViewModel` / `LiveUiState` / `LiveSettingsDialog`；首页入口“开始 Live 导演（G1）”
  - 任务输入 → 模板计划 → 镜头列表切换 → 视频模拟预览 → 分析状态徽标 → 导演决策/建议/置信度/异常展示
  - 结果来源按实际 Provider 标注（离线模拟 vs 真实 API + 模型名）；低置信度/不可用显式提示；建议镜头需用户点击切换
  - 预览帧与分析帧分离标注：近似框只叠加在分析对应帧；帧不一致时显示分析帧缩略图与 frameId 提示
  - 返回（顶栏/系统返回）会停止抽帧、取消在途请求并停止 Live 会话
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

## G1 Live 演示流程

1. 安装 debug APK（无需相机权限；manifest 只需要 INTERNET）。
2. 首页点击“开始 Live 导演（G1）”。
3. 输入任务文本 → “生成计划”（模板计划，1 Scene、3 必需 + 1 可选 Shot，保存快照并进入 2D Live 指导）。
4. 打开右上角“设置”（仅 debug）：
   - 保持/切换“使用离线模拟” → 页面显示“离线模拟（Mock）”与离线横幅；
   - 或填入测试 API Key、关闭离线模拟 → 页面显示“真实 API · 模型名”。
5. 点击“开始模拟分析”，观察 1 秒抽帧预览、分析状态、当前镜头与结构化分析卡片。
6. 点击镜头列表或“下一步建议”里的按钮切换镜头（API 不会自动切镜头；切换后旧请求作废）。
7. 异常验证：断网 / 错误 Key / 错误模型 → 状态显示错误并保留上一有效分析；超时显示 TIMEOUT。
8. “停止模拟”保留最后有效结果；重新开始会重新进入当前计划。

## 已知边界与未完成项

- 真实 API 冒烟已完成：`deepseek-flash` @ `api.deepseek.com`，合成测试帧返回 `SUCCESS`（约 9 秒，完整解析为 LiveAnalysis）；详见 `docs/G1_ACCEPTANCE.md`。`deepseek-flash` 会消耗推理 token，请求 `max_tokens` 已设为 8192。
- 真机实测已完成（PLV110 / Android 16 / 无线 ADB）：安装启动、视频抽帧预览、离线模拟结果、帧对齐提示、切镜头清空旧结果、结果来源不随设置漂移、错误场景（NETWORK/CLEARTEXT）显示且模拟继续运行、返回停止、20 秒自然结束均通过；详见 `docs/G1_ACCEPTANCE.md` 第 4 节。真机未输入真实 Key（真实 API 由 JVM 冒烟与 MockWebServer 单测覆盖）。
- G1 只做视频模拟，没有实时 CameraX、AR 机位、空间闭环、拍摄保存和覆盖流程。
- 后续阶段（按计划暂缓，不在本轮继续加）：P0 AR 真机证据复核、AR 录制 + 音频合流、空间探针、CameraX 2D 录制、G1 空间机位与覆盖闭环。

## 文档

- [G1 Live AI 复用与接口设计](docs/SceneCue_G1_LiveAI_复用与接口设计.md)
- [G1 收口验收记录](docs/G1_ACCEPTANCE.md)
- [G0 工程启动规范](docs/SceneCue_G0_工程启动规范.md)
- [Data Schema v1](docs/SceneCue_Data_Schema_v1.md)
- [总体方案 v3](docs/SceneCue_通用AI影像导演_总体方案_v3.md)
- [测试素材说明](docs/TEST_ASSETS.md)

## 验证记录（2026-12-16）

- `:app:testDebugUnitTest`：76 个测试，0 failed / 1 skipped（跳过的是默认门禁的 `RealApiSmokeTest`）
  - 常规 75 个全部通过：原 G0 37 个（Schema 5 / Coverage 10 / JsonProjectStore 5 / PhaseReducer 14 / ProjectPlanService 3）+ G1 38 个（LiveAnalysis 9 / Coordinator 8 / LiveDirector 10 / OpenAiProvider 8 / ProviderLabels 3）
  - 真实 API 冒烟（`SCENECUE_RUN_REAL_API_SMOKE=1` 单独执行）：通过，`deepseek-flash` @ `api.deepseek.com`，约 8988 ms，返回并解析为 `analysisStatus=PARTIAL`、`goalMatch=PARTIAL`、`decision=RETRY`；脱敏记录见 `app/build/reports/live_api_smoke.txt`
- `:app:assembleDebug`：成功
- APK：`app/build/outputs/apk/debug/app-debug.apk`（约 10.2 MB，含合成测试视频）
- 真机/UI：PLV110（Android 16）无线调试实测通过（抽帧预览、离线结果标注、帧对齐、切镜头、来源标注不漂移、NETWORK 错误展示、返回停止、自然结束），详见 `docs/G1_ACCEPTANCE.md` 第 4 节
- 说明：项目按用户要求位于 `C:\Users\FISHROSE\Desktop\硅\SceneCue`；`scripts/run-gradle.bat` / `scripts/run-gradle.ps1` 通过 `subst` 临时映射 ASCII 盘符规避 Windows 中文路径下 Gradle 测试 worker 的类路径编码问题（直接在该中文路径下运行 `gradlew.bat :app:testDebugUnitTest` 仍会失败）
