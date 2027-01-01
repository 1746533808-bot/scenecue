# SceneCue：窄视角渐进式局部代理与决策方案（修订版）

**日期：** 2027-01-01（依据 `main @ 9d6a2fe` 代码核验修订）  
**定位：** 解决单手机摄像头拍摄角度有限、基线窄、难以完整 3D 重建的核心技术与产品方案  
**配套基准：** [tmp/rgb_3d_bench/README.md](../tmp/rgb_3d_bench/README.md) · `v0.5-g2`（`9d6a2fe`）

> **核心结论：** 手机视角有限是移动摄影的真实物理约束。SceneCue 不追求“单手机秒扫全屋 3D 模型”，而是采用 **「半步横移采集 + 自适应局部可信锥 + 四态渐进决策」**：**采集 2–3 秒建立窄基线局部代理 → 算准就挪半步 → 缺证据就探半步确认 → 到达后以新视角持续更新**（注：2–3 秒仅指采集时长；端侧点云预演实时，GPU 重建为 20–100 秒离线/后台过程）。

---

## 1. 现状与真实边界（严格区分“已实现”与“待验证”）

### 1.1 物理约束
- 普通用户拍照片/短视频时通常只有 **1 台手机、主摄 1x、20°–35° 掠射角**，不愿意绕场 1 分钟拍 50 张照片。
- 原地旋转（纯旋转）基线为 **0**，不产生视差深度；只有**水平平移**才能观测遮挡物后方。

### 1.2 当前仓库已实现 vs 待验证

| 模块 | 当前真实状态 | 证据 / 位置 |
|---|---|---|
| **连续视频 + 逐帧原始 ARCore 位姿采集** | ✅ 已实现（文案已改为半步横移引导） | `app/.../capture/CaptureActivity.kt`、`GlVideoEncoder.kt`、`VideoCaptureModels.kt` |
| **PC 端 `BaselineKeyframeSelector` + `scene_05` 转换** | 🆕 脚本已就绪，待真机数据实跑 | `tmp/rgb_3d_bench/scripts/prepare_halfstep_capture.py` |
| **V/O/U 可见率 + 暗格未知区标注** | ✅ 已有基础 | `spatial-core/.../VirtualViewRenderer.kt`、`OcclusionDecision.kt` |
| **质量熔断（深度漂移 / 暗场降级 2D）** | ✅ 已有基础（容差 250 ms，3 坏帧熔断 / 5 好帧恢复） | `app/.../spatial/ar/SpatialQualityGate.kt` |
| **无平面时的地面估计** | ✅ 已实现 | `spatial-core/.../FloorPlaneEstimator.kt` |
| **GPU 3DGS 基准（52–56 帧大基线/环绕数据集）** | ✅ 公开数据集已完成（室内 4.76 cm / 户外 6.40 cm） | `tmp/rgb_3d_bench/README.md` |
| **窄基线（4–8 帧，0.35–0.5 m）真机 `scene_05` 验证** | ⬜ 待做（P0 必做） | `data/scene_05` 尚未生成 |
| **`EXPLORE_TO_VERIFY` 决策态** | ⬜ 待做（P0 通过后接端侧） | `OcclusionDecisionKind` 当前仅 `KEEP_POSITION / MOVE / NO_SOLUTION` |
| **半步候选与自适应可信锥约束** | ⬜ 待做（当前默认 ±0.8 m / ±0.6 m） | `spatial-core/.../CandidatePlanning.kt` |
| **`observedMask` 门控融合（`difix_ref`）** | ⬜ 待做 | `tmp/rgb_3d_bench/models/difix_refiner.py` |
| **动态人物像素级分割** | ⬜ 后续增强（当前仅 ML Kit Pose 人体框，无分割掩膜） | `app/.../perception/MlKitSubjectDetector.kt` |
| **MVSplat / pixelSplat / DA3 少图模型** | ⬜ 后续探索（当前 bench 零代码） | `tmp/rgb_3d_bench/models/` |
| **超广角 0.5x/0.6x 建图 + 主摄构图** | ⬜ 远期展望（需双摄外参/畸变标定） | — |

---

## 2. 统一的「半步」与「自适应可信锥」参数表（初值，待 P0 标定）

解决原初稿“半步 0.5 m”与“可信锥 ±0.8 m / 右移 0.6 m”的矛盾：

| 参数 | 统一初值 | 说明 |
|---|---|---|
| **半步单步位移** | **0.35–0.45 m** | 文案统一写“挪半步（约 35 cm）” |
| **单步纵深微调** | **≤ 0.20 m** | 仅作微调，不出“后退 0.8 m”大步指令 |
| **单步高度微调** | **≤ 0.15 m** | 对应“稍微抬高/降低手机” |
| **偏航角度上限** | **≤ 25°** | 禁止绕到主体侧面/背面 |
| **单次任务总位移上限** | **≤ 0.80 m** | 超出直接优雅退回 2D 构图细调 |
| **初始自适应可信锥** | **横向 ±0.35 m、前后 ±0.20 m、偏航 ±20°–25°** | 按实际观测基线派生；仅在累计新观测后扩展，上限横向 **±0.60 m** |
| **指令粒度** | 一次只给 **1 个动作**，优先横向半步 | 避免复合多轴指令 |

---

## 3. 四态渐进决策与 `GuidancePhase` 映射（待 P1 落地）

| 决策状态 | 触发条件（基于 `V / O / U`，阈值由 P0 标定） | 用户短指令示例 | 对应 `GuidancePhase` |
|---|---|---|---|
| **`KEEP_POSITION`** | 原位满足硬约束，或候选提升不足以抵消走位成本 | “原位已满足，无需移动，微调构图即可” | `ARRIVED_FOR_2D_FINE_TUNE` |
| **`MOVE`** | 半步内候选满足硬约束，`U` 较低，保守可见率 `V/(V+O+U)` 明显更优 | “向右挪半步（约 35 cm）” | `NAVIGATING` |
| **`EXPLORE_TO_VERIFY`** | 候选 `(V+U)/(V+O+U)` 明显更高，但 `U` 过高（遮挡物背面未观测） | “左侧可能更好，先向左挪半步确认视野” | `NAVIGATING`（探查文案） |
| **`NO_SOLUTION / FALLBACK_2D`** | 半步内无可行候选，或跟踪/深度质量熔断 | “附近无明显更优机位，已切回 2D 构图微调” | `NO_VALID_CANDIDATE` / `DEGRADED_TRACKING_LOST` |

---

## 4. 分阶段执行顺序（P0 先行，通过再改端侧）

### P0：PC 侧窄基线闭环验证（当前立即执行）
1. 用最新 `CaptureActivity`（主摄 1x）采集 **2–3 段半步横移视频**（约 2–3 秒/段，静态场景）；
2. 用 [prepare_halfstep_capture.py](../tmp/rgb_3d_bench/scripts/prepare_halfstep_capture.py) 抽取 4–8 帧输入 + 3 帧严格隔离的 `eval` 帧，导出 `data/scene_05/`，并打印 `max_baseline_m` / `horizontal_span_m` / `total_travel_m`；
3. 在 `scene_05` 上先测现有轻/重方法（`DA2`、`plane-sweep MVS`、`TSDF`、`fast_3dgs`），并对比 **ARCore 原始位姿 vs BA 优化位姿**；
4. **Go / No-Go 标准**：小基线锥内遮挡方向判断准确、主体轮廓误差满足指导需求 → 进入 P1；否则诚实降级为 **“端侧点云 V/O/U 示意 + 2D 构图”**，不强推 3DGS 试拍。

### P1：端侧最小闭环（P0 通过后）
1. `CandidatePlanning.kt` / `LocalSpatialEngine.kt` 收敛为表 2 的半步候选与自适应可信锥；
2. `OcclusionDecision.kt` 落地 `EXPLORE_TO_VERIFY` 四态决策及对应单测；
3. 真机验证连续两次半步走位可收敛或稳定回退 2D。

### P2：增强与后续探索（不阻塞初赛）
1. `difix_refiner.py` 实现 `observedMask` 门控融合（高置信真实像素锁定原值，仅对低置信/孔洞边缘融合）；
2. 真机管线默认开启 per-image 3×4 仿射曝光/AWB 补偿；
3. 动态人物分割掩膜（或至少先做到“检测到动态人物时提示并不承诺虚拟预览精度”）；
4. 评估 `MVSplat` / `pixelSplat` / `DA3` 显存/耗时/许可；
5. 双焦段（`0.5x/0.6x` 建图 + 主摄构图）仅列远期展望。

---

## 5. 竞赛答辩与文档诚实口径
- **明确采集 vs 建模耗时**：采集 2–3 秒；端侧点云预演实时；GPU 重建 20–100 秒（离线/后台）。
- **对比 Polycam / Scaniverse**：它们面向完整网格扫描（通常需绕场 1 分钟）；SceneCue 面向自然窄视角拍摄，以半步横移、局部可信锥与渐进验证回答“往哪挪半步拍得更好”。
- **对比纯生成式 AI / 聊天 VLM**：将几何真值（`V/O/U`）与外观精修分离，未知区标暗格，证据不足宁可提示“探半步确认”也不瞎指挥。
