# SceneCue（G0 工程基线）

通用 AI 影像导演的 Android 产品工程。当前只实现 G0 工程基线，不包含 AR 录制、相机或 AI 调用；这些按《G0 工程启动规范》分阶段接入。

## 当前已完成

- Android 产品工程骨架（Kotlin + Jetpack Compose + Material 3，单 `:app` 模块）
- `Data Schema v1`：`Project / Scene / Shot / Take / ShotOverride / Coverage` 及枚举
- `JsonProjectStore`：JSON 计划快照、Take 元数据、跳过记录；临时文件 + rename 写入
- `CoverageCalculator`：从计划 + Take + 跳过记录派生 `ShotProgress` / `CoverageReport`
- `PhaseReducer`：`DirectorEngine` 纯状态机（正常路径、跳过、拒绝机位、主体移动、跟踪丢失、重新规划、录制失败、暂停/恢复）
- `TemplateProjectPlanService`：G0/G1 模板计划（1 Scene、3 必需 + 1 可选 Shot）；LLM 版本后续替换
- 单元测试：数据序列化、存储、覆盖计算、状态机

## 构建与测试

> 项目路径必须保持纯 ASCII。不要放在 `软件创新` 等中文目录下再跑单元测试：Gradle 在 Windows 中文路径下写测试 worker 的 argfile 会编码不一致，测试会报 `ClassNotFoundException`（详见 `docs/SceneCue_G0_工程启动规范.md` 的 1.2 节）。

```powershell
$env:JAVA_HOME = "C:\Program Files\Microsoft\jdk-17.0.15.6-hotspot"
$env:ANDROID_HOME = "C:\Users\FISHROSE\AppData\Local\Android\Sdk"

.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
```

Debug APK 输出：`app/build/outputs/apk/debug/app-debug.apk`

## 当前里程碑

- G0：工程基线、数据协议、P0 真机证据复核、AR/音频录制验证、空间探针
- G1：`1 Scene + 3 必需 Shot + 1–2 可选 Shot`；3/3 必需覆盖，至少 1 个空间机位

## 下一步（待做）

1. 复核既有 P0 工程的 AR 真机证据（位姿/深度/录制/音频）
2. AR 录制 + 音频合流 spike（GL 纹理 → MediaCodec + AudioRecord/AAC + MediaMuxer）
3. 空间探针：位姿/深度 → 点云 → 地面/障碍/未知 → 候选机位
4. 2D CameraX 录制与 Take 管理
5. 语义 API 测试夹具（测试 Key 仅 debug）

## 文档

- [G0 工程启动规范](docs/SceneCue_G0_工程启动规范.md)
- [Data Schema v1](docs/SceneCue_Data_Schema_v1.md)
- [总体方案 v3](docs/SceneCue_通用AI影像导演_总体方案_v3.md)

## 验证记录（2026-12-15）

- `:app:testDebugUnitTest`：37 个单元测试全部通过（0 failures / 0 errors）
  - Schema 序列化 5，CoverageCalculator 10，JsonProjectStore 5，PhaseReducer 14，ProjectPlanService 3
- `:app:assembleDebug`：成功
- APK：`app/build/outputs/apk/debug/app-debug.apk`（约 9 MB）
- 真机验证：当前 `adb devices` 没有连接设备，尚未做安装/启动/真机验证
- 说明：项目位于纯 ASCII 路径 `C:\Users\FISHROSE\Desktop\SceneCue`；这是规避 Windows 中文路径下 Gradle 测试 worker 的类路径编码问题
