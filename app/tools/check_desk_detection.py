"""교실 사진에서 책상을 찾아 상자를 그린 PNG를 저장하고 개수를 센다.

쓰는 법: python check_desk_detection.py 사진폴더 [--tiles 2] [--threshold 0.3] [--out 폴더]
계산은 detect/DeskDetector.kt와 같다. 한쪽을 고치면 다른 쪽도 고친다.
사진에 얼굴이 나올 수 있으니 결과 PNG를 커밋하지 않는다.
"""
import argparse
import tempfile
import time
from pathlib import Path

import numpy as np
import onnxruntime as ort
from PIL import Image, ImageDraw, ImageOps

SIZE = 640
DESKS = {10: "desk", 99: "dining", 168: "coffee", 169: "side"}
CHAIRS = {3: "chair", 25: "bench", 48: "stool"}
DEFAULT_MODEL = Path.home() / "dev/android-tools/models/dfine_s_obj365.onnx"


def tiles(n):
    """사진 전체와, 1/5씩 겹치게 n x n으로 나눈 조각. (left, top, right, bottom), 0~1."""
    found = [(0.0, 0.0, 1.0, 1.0)]
    if n > 1:
        side = 1 / (n - 0.2 * (n - 1))
        starts = [i * 0.8 * side for i in range(n)]
        found += [(x, y, x + side, y + side) for y in starts for x in starts]
    return found


def run(session, image, tile, threshold):
    w, h = image.size
    crop = image.crop((round(tile[0] * w), round(tile[1] * h), round(tile[2] * w), round(tile[3] * h)))
    pixels = np.asarray(crop.resize((SIZE, SIZE), Image.BILINEAR), np.float32) / 255
    labels = list(DESKS | CHAIRS)
    logits, boxes = session.run(["logits", "pred_boxes"], {"pixel_values": pixels.transpose(2, 0, 1)[None]})
    scores = 1 / (1 + np.exp(-logits[0][:, labels]))
    found = []
    for i in np.flatnonzero(scores.max(1) >= threshold):
        cx, cy, bw, bh = boxes[0][i]
        box = [cx - bw / 2, cy - bh / 2, cx + bw / 2, cy + bh / 2]
        # 조각의 안쪽 경계에 걸려 잘린 상자는 버린다. 옆 조각이나 전체 사진에서 온전히 나온다.
        if any(abs(b - e) < 0.01 and 0.001 < t < 0.999 for b, e, t in zip(box, (0, 0, 1, 1), tile)):
            continue
        tw, th = tile[2] - tile[0], tile[3] - tile[1]
        box = [tile[0] + box[0] * tw, tile[1] + box[1] * th, tile[0] + box[2] * tw, tile[1] + box[3] * th]
        found.append((float(scores[i].max()), labels[int(scores[i].argmax())], [float(b) for b in box]))
    return found


def overlap(a, b):
    """겹친 넓이를 합친 넓이와 작은 쪽 넓이로 각각 나눈 값."""
    w = min(a[2], b[2]) - max(a[0], b[0])
    h = min(a[3], b[3]) - max(a[1], b[1])
    if w <= 0 or h <= 0:
        return 0.0, 0.0
    sizes = [(r[2] - r[0]) * (r[3] - r[1]) for r in (a, b)]
    return w * h / (sum(sizes) - w * h), w * h / min(sizes)


def distinct(found):
    kept = []
    for f in sorted(found, key=lambda f: -f[0]):
        if all(iou < 0.5 and inside < 0.8 for iou, inside in (overlap(f[2], k[2]) for k in kept)):
            kept.append(f)
    return kept


def detect(session, image, threshold, n):
    """책상 상자와 의자 상자. 같은 물건이 양쪽으로 잡히면 책상으로 본다."""
    found = [f for t in tiles(n) for f in run(session, image, t, threshold)]
    desks = distinct([f for f in found if f[1] in DESKS])
    chairs = distinct([f for f in found if f[1] in CHAIRS])
    return desks, [c for c in chairs if all(overlap(c[2], d[2])[0] < 0.5 for d in desks)]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("photos", type=Path, nargs="+")
    ap.add_argument("--model", type=Path, default=DEFAULT_MODEL)
    ap.add_argument("--threshold", type=float, default=0.3)
    ap.add_argument("--tiles", type=int, default=1)
    ap.add_argument("--out", type=Path, default=Path(tempfile.gettempdir()) / "nyangi-desk-check")
    args = ap.parse_args()
    kinds = {".jpg", ".jpeg", ".png", ".webp"}
    files = [f for p in args.photos for f in (sorted(p.iterdir()) if p.is_dir() else [p])]
    for f in files:
        if f.suffix.lower() in {".heic", ".heif"}:
            print(f"{f.name}: HEIC는 읽지 못한다. JPG로 바꿔야 한다.")
    files = [f for f in files if f.suffix.lower() in kinds]
    if not files:
        raise SystemExit("사진이 없다.")
    args.out.mkdir(parents=True, exist_ok=True)
    session = ort.InferenceSession(str(args.model), providers=["CPUExecutionProvider"])
    for f in files:
        image = ImageOps.exif_transpose(Image.open(f)).convert("RGB")
        start = time.time()
        desks, chairs = detect(session, image, args.threshold, args.tiles)
        took = time.time() - start
        draw = ImageDraw.Draw(image)
        line = max(2, max(image.size) // 700)
        for color, group in (("#2f7bff", chairs), ("#ff3b30", desks)):
            for i, (score, label, b) in enumerate(sorted(group, key=lambda f: f[2][0]), 1):
                x0, y0, x1, y1 = b[0] * image.width, b[1] * image.height, b[2] * image.width, b[3] * image.height
                draw.rectangle((x0, y0, x1, y1), outline=color, width=line)
                name = (DESKS | CHAIRS)[label]
                draw.text((x0 + line, y0), f"{i} {name} {score:.2f}", fill=color, font_size=line * 9)
        image.thumbnail((2000, 2000))
        target = args.out / f"{f.stem}_t{args.tiles}.png"
        image.save(target)
        print(f"{f.name}: 책상 {len(desks)}개, 의자 {len(chairs)}개 ({took:.1f}초) -> {target}")


if __name__ == "__main__":
    main()
