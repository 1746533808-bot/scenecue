"""Generate the G1 Live synthetic demo video.

Run from the project root:
    python tools/generate_synthetic_demo.py

Output: app/src/main/assets/live_demo/demo_stage.mp4
Requires opencv-python and numpy. The clip is entirely synthetic (drawn shapes and
English labels) and contains no real people or third-party footage.
"""
import os
import cv2
import numpy as np


def frame(t, w=1280, h=720, fps=10):
    img = np.zeros((h, w, 3), dtype=np.uint8)
    phase = min(int(t // 6.67), 2)  # wide / medium / close-up
    for y in range(h):
        img[y, :] = (28 + phase * 12, 18 + y // 24, 52 + phase * 10)
    cv2.rectangle(img, (0, int(h * 0.78)), (w, h), (35, 45, 70), -1)
    cv2.circle(img, (int(w * 0.25), 90), 38, (0, 220, 255), -1)
    cv2.circle(img, (int(w * 0.75), 90), 38, (255, 120, 220), -1)
    if phase == 0:
        cx, cy, scale = 430, 340, 1.0
        for i in range(12):
            ax = 70 + i * 100
            ay = 640 + (i % 3) * 12
            cv2.circle(img, (ax, ay), 34, (18, 18, 26), -1)
        label = "WIDE SHOT - stage + audience (synthetic)"
    elif phase == 1:
        cx, cy, scale = 520 + int((t - 6.67) * 10), 330, 1.45
        label = "MEDIUM SHOT - performer moves right (synthetic)"
    else:
        cx, cy, scale = 300, 300, 2.1
        label = "CLOSE-UP - performer left, low headroom (synthetic)"
    cv2.circle(img, (cx, cy - int(60 * scale)), int(42 * scale), (230, 200, 170), -1)
    cv2.rectangle(
        img,
        (cx - int(42 * scale), cy - int(10 * scale)),
        (cx + int(42 * scale), cy + int(150 * scale)),
        (200, 60, 60),
        -1,
    )
    cv2.circle(img, (cx, cy - int(60 * scale)), int(48 * scale), (255, 215, 0), max(2, int(3 * scale)))
    cv2.putText(img, "SYNTHETIC TEST ASSET - NOT REAL FOOTAGE", (24, 44),
                cv2.FONT_HERSHEY_SIMPLEX, 0.8, (230, 230, 230), 2, cv2.LINE_AA)
    cv2.putText(img, label, (24, 700), cv2.FONT_HERSHEY_SIMPLEX, 0.75, (255, 255, 255), 2, cv2.LINE_AA)
    cv2.putText(img, "t=%04.1fs" % t, (w - 190, 44), cv2.FONT_HERSHEY_SIMPLEX, 0.75,
                (200, 200, 200), 2, cv2.LINE_AA)
    return img


def main():
    w, h, fps, seconds = 1280, 720, 10, 20
    out_dir = os.path.join("app", "src", "main", "assets", "live_demo")
    os.makedirs(out_dir, exist_ok=True)
    path = os.path.join(out_dir, "demo_stage.mp4")
    writer = cv2.VideoWriter(path, cv2.VideoWriter_fourcc(*"mp4v"), fps, (w, h))
    if not writer.isOpened():
        raise SystemExit("VideoWriter failed to open")
    for i in range(int(fps * seconds)):
        writer.write(frame(i / fps, w, h, fps))
    writer.release()
    print("written", path, "size", os.path.getsize(path))


if __name__ == "__main__":
    main()
