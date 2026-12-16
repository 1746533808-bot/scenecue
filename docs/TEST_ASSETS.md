# G1 Live 测试素材说明

## `app/src/main/assets/live_demo/demo_stage.mp4`

- **类型：** 合成测试素材（程序绘制），不是真实场景/人物拍摄。
- **来源/许可：** 由本项目脚本 `tools/generate_synthetic_demo.py` 生成，无第三方版权素材；可随项目自由使用。
- **规格：** 1280×720，10 fps，20 秒，200 帧，MP4（mp4v），约 0.95 MB。
- **内容分段：**
  - 0–6.7 秒：全景（画面标注 “WIDE SHOT”），舞台 + 观众剪影；
  - 6.7–13.3 秒：中景（“MEDIUM SHOT”），主体向右移动；
  - 13.3–20 秒：特写（“CLOSE-UP”），主体偏左、头顶空间不足。
- **画面水印：** 每帧左上角固定标注 `SYNTHETIC TEST ASSET - NOT REAL FOOTAGE`，右下角显示时间戳。
- **用途：** G1 Live 视频模拟链路（1 秒抽帧 → 分析调度 → Provider → 结构化分析 → UI 展示）。由于素材是合成的，UI、测试报告和演示记录必须标明“合成测试素材”，不得声称是真实场景分析结果。
- **复现：**

```powershell
python tools/generate_synthetic_demo.py
```
