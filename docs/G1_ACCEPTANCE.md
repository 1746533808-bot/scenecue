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
| 预览帧与分析帧对齐 | 已完成（代码/单测层面） |  `LiveViewModel` 维护有界帧缓存，`liveResultContext.frameId` 绑定分析结果对应帧；近似框只叠加在匹配的分析帧上；帧不一致时在“分析状态”显示分析帧缩略图/帧号差异提示；`LiveDirectorTest` 覆盖结果帧上下文在分析中/失败/停止/切镜头时的变化 |
| 返回时停止模拟与分析 | 已完成（代码层面） | `LiveScreen` 顶栏返回与系统 `BackHandler` 统一调用 `LiveViewModel.leaveLive()`：取消抽帧任务、关闭 Coordinator（取消在途请求）、`engine.stopLive()`；`onCleared` 同样停止 |
| 重跑测试并提交 Git | 已完成 | 见第 3 节与 Git 提交历史 |
| 真机实测（抽帧/UI/切镜头/断网/返回） | **阻塞** | 当前 `adb devices` 无设备、`emulator -list-avds` 无 AVD；无法执行真机/模拟器实测，见第 4 节 |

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

- 常规全量测试：`76 tests, 0 failed, 1 skipped`
  - 75 个常规单测全部通过；`RealApiSmokeTest` 默认按环境变量门禁跳过
  - 额外在 `SCENECUE_RUN_REAL_API_SMOKE=1` 下单独执行 `RealApiSmokeTest`：通过（`1 test completed, 0 failed`）
  - 分布：G0 37 个（Schema 5 / Coverage 10 / JsonProjectStore 5 / PhaseReducer 14 / ProjectPlanService 3）；G1 38 个（LiveAnalysis 9 / Coordinator 8 / LiveDirector 10 / OpenAiProvider 8 / ProviderLabels 3）；可选真实 API 冒烟 1 个
- 构建：`:app:testDebugUnitTest :app:assembleDebug` 成功；Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
- 路径说明：项目位于中文路径 `硅\SceneCue`，使用 `scripts/run-gradle.bat`（`subst` 临时 ASCII 盘符）执行 Gradle；直接在该路径跑单测仍会触发 Gradle/Windows argfile 编码问题。

## 4. 真机 / UI 实测（待设备接入后完成）

当前环境：
- `adb devices`：空（无连接设备）
- `emulator -list-avds`：空（无可用 AVD）

因此以下项目尚未获得真机/模拟器证据，不能判定通过：
1. 合成视频在真机上的 1 秒抽帧与预览显示；
2. 切换镜头后旧结果作废、新上下文请求与预览/分析帧标注；
3. 断网 / 错误 Key / 错误模型 / 超时场景的 UI 状态与上一有效结果保留；
4. 点击返回与系统返回键后抽帧、在途请求、UI 状态停止；
5. 长按/后台/旋转等生命周期场景（可选）。

代码与单测层已覆盖：单请求/节流/取消/超时（Coordinator 8）、MockWebServer 请求与 401/429/5xx/超时/非法响应（Provider 8）、结果来源与结果帧上下文（LiveDirector 10）、返回停止实现见 `LiveViewModel.leaveLive()` 与 `LiveScreen` 的 `BackHandler`。
