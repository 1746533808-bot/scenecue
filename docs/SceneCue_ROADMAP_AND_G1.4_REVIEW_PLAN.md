# SceneCue 路线图与 G1.4 真机验收复核方案

**日期：** 2026-12-16  
**基线：** `v0.3-g1.4` / commit `2ef2395` / `103 tests (102 常规 + 1 skipped)`  
**当前工程路径：** `C:\Users\FISHROSE\Desktop\硅\SceneCue`  
**原则：** 先完成 G1.4 真机验收复核，再进入 G1.5；不提前进入 G2 大规模 AR 开发。

---

## 1. 当前结论与待确认问题

当前能力：
- 真实相机预览：已验证（CameraX `camera ready`，真实录制 9.8s 含音频 MP4，3/3 必需镜头覆盖与项目完成）。
- 真实 DeepSeek 单帧 API：已验证（JVM 冒烟 + 早期视频模拟 UI 单次调用）。
- 真实 DeepSeek 持续分析真实 CameraX 画面：**尚未完成 3 分钟连续稳定性与录像并发验证**。
- 语音：状态机、TTS、底部双入口、原型模拟已具备；真实 ASR/VAD 尚未接入。
- 已知设备限制：PLV110 无系统 `RecognitionService`；真实语音需云端或离线 ASR。

**决策门：** 如果连续 CameraX + DeepSeek 与录像并发复核通过 → 进入 G1.5 真实语音；如果延迟/稳定性/并发不达标 → 先修复现有链路（帧旋转/画质、模型选择、节流/降频/超时策略等），不先做 G1.5。

---

## 2. G1.4 真机验收复核计划

### 2.1 基线与安全措施
- 固定当前仓库 `C:\Users\FISHROSE\Desktop\硅\SceneCue`；旧 `Desktop\SceneCue` 已不存在，不操作旧路径。
- 真实 Key 仅通过环境变量临时注入 debug 设置，不打印、不写日志/报告/仓库；验证后清除并恢复默认 Base URL + 离线模拟。
- 复核阶段不改产品功能代码，只做构建/安装、真机操作、证据记录与文档更新。

### 2.2 重装与权限
1. 用 `scripts/run-gradle.bat :app:testDebugUnitTest :app:assembleDebug` 确认基线测试与 APK。
2. 安装最新 `0.3-g1.4` APK（注意区分设备此前安装的旧 versionCode 构建）。
3. 检查首次启动权限弹窗：
   - 允许相机 + 麦克风：真实相机预览 + 带音频录制；
   - 拒绝相机：视频模拟降级 + 文字输入可用；
   - 拒绝麦克风：真实相机可用，录制降级为无声（`hasAudio=false`）。

### 2.3 真实相机 + DeepSeek 连续分析
- debug 设置临时填入测试 Key，关闭离线模拟，确认来源为 `真实 API · deepseek-flash`。
- 连续运行 ≥3 分钟，移动手机改变主体/光线/遮挡，定时抓 UI 状态：
  - `frameId` / `分析对应帧` 时间戳更新间隔；
  - `场景已识别`、`主体识别`、`场景观察` 是否随实际环境变化；
  - 来源是否始终为真实 API；
  - 错误/超时/限流发生次数与恢复情况；
  - logcat 无 FATAL / AndroidRuntime。
- 可接受“低频持续分析（数秒级更新）”；如实记录实际请求延迟与更新间隔。若不可接受，再评估更快视觉模型/非推理模型/更低频率策略。
- 复核结束清除 Key 与设置。

### 2.4 录像并发验证
- DeepSeek 分析运行时录制 15–30 秒（含音频），期间移动镜头：
  - 预览不黑/不冻结；
  - 录制期间分析帧与 API 结果仍推进（记录 frameId 与场景描述变化）；
  - MP4 时长/音轨/可播放正确；接受 Take → 下一镜头正常；
  - 无 CameraX/编码/麦克风冲突与崩溃。

### 2.5 语音原型与最终连续交互规则对齐
逐项核对：
- 点击语音入口展开连续会话（VOICE_EXPANDED 等待下一句）；
- 模拟说话 → VOICE_LISTENING（动态波形）→ VOICE_PROCESSING → AI_RESPONDING（短句+TTS）→ 自动回 VOICE_EXPANDED；
- AI 回答期间可打断（原型按钮/新输入）；
- 文本与语音共享对话上下文；切换渠道/收起不清空历史；
- 关闭语音/返回停止采集与播报；
- 观察模式默认不开启麦克风；导演模式可自动展开语音且可手动关闭；
- 输出差异列表：当前原型按钮与固定模拟语句、无真实 ASR/VAD/barge-in。

### 2.6 真实 ASR 接入可行性（调研，不实现）
- 本机无系统识别服务；确认云端 ASR（`/audio/transcriptions` 类接口，需要 baseUrl/model/key）或离线 ASR 路线。
- G1.5 方案：本地 VAD 门控采集 → 仅上传语音片段 → `SpeechInput` 事件映射到 `InputInteractionState`（LISTENING / PROCESSING / AI_RESPONDING / WAIT）；TTS 打断；文字/语音共享上下文；完整“用户说话 → AI 回答 → 用户打断 → 新回答”闭环。

### 2.7 复核报告
- 输出真机验收记录：设备/版本/权限/连续分析延迟与更新间隔/录像并发结果/语音原型对齐差异/ASR 可行性结论/证据截图（不含 Key/原始图片）。
- 复跑测试并更新文档；按决策门决定进入 G1.5 或先修复链路。

---

## 3. 后续版本路线

### G1.5：真实语音交互（复核通过后的下一步）
- 接入真实 ASR（云端或离线）。
- 本地 VAD 语音活动检测，仅在会话开启且检测到语音片段时上传。
- 连续语音会话、AI 语音回答、打断（barge-in）、切换文字。
- 完成观察 / 对话 / 导演三模式与真实语音输入边界。
- 验收：真机完成“用户说话 → AI 回答 → 用户打断 → 新回答”完整循环；切换文字不清空上下文；关闭麦克风停止采集；单测覆盖状态映射与打断。

### G1.6：拍摄意图与导演能力增强
- 用户自然语言生成拍摄目标；LLM 规划多个 Shot（保留模板兜底）。
- 对话中修改拍摄目标与计划版本。
- 导演模式持续跟踪当前 Shot；AI 建议与实际镜头状态关联。
- 验收：文本/语音修改目标后计划版本递增、当前 Shot/覆盖状态正确；建议不脱离当前 Shot。

### G2：ARCore 空间感知
- 设备位姿、深度、点云采集；局部空间地图；主体与空间关联；候选机位生成与评分。
- 先做 P0 真机证据复核与空间探针，再做完整 CameraPlanner。

### G3：真正的空间导演
- 机位规划、AR 移动指导、相对位姿导航、移动中动态重新规划、拍摄结果与预期构图验证。

---

## 4. 工程问题与长期约束

### 4.1 API Key 管理
- 当前 debug 设置通过 `LiveSettingsStore`（SharedPreferences）保存测试 Key；仅限本地开发/测试。
- 正式发布不得把长期有效 DeepSeek Key 放入 APK；应通过后端代理、用户授权或短期凭证管理。
- 后续正式阶段新增 `BackendProvider`（HTTPS base URL + 短期设备 token），移除 release 的直接 Key 路径；debug 直连入口不进入正式发布流程。
- Key/真实图片不写入日志、测试报告或 Git。

### 4.2 工程路径
- 当前唯一权威路径：`C:\Users\FISHROSE\Desktop\硅\SceneCue`。
- 旧路径 `C:\Users\FISHROSE\Desktop\SceneCue` 已迁移并不存在。
- 后续 DSHarness / 工具必须以当前 Git 仓库和实际路径为准，不能操作旧工程。
- 中文路径下必须用 `scripts/run-gradle.bat`（subst）执行 Gradle 测试。

### 4.3 基线纪律
- 修改后保持 `103 tests (102 常规 + 1 skipped)` 基线；新增逻辑补单测。
- 不破坏 `domain/` 纯 Kotlin 边界；所有流程状态转移走 `DirectorEngine/PhaseReducer` 与 `InputInteractionReducer`。
- 真机验证证据与已知限制如实记录，不把未验证能力写成已实现。
