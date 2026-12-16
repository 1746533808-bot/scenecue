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

## 4. 真机 / UI 实测记录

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
