"""Cross-fit the room-side classifiers without scoring any training session on itself."""

import csv
from pathlib import Path

import numpy as np
from sklearn.base import clone
from sklearn.linear_model import LogisticRegression
from sklearn.pipeline import make_pipeline
from sklearn.preprocessing import StandardScaler
from sklearn.svm import SVC

from location.experiment import load_round
from location.replay import BASELINE_WINDOWS
from model.hackrf_spectrum.hackrf_cue_model import CHANNEL_MASKS, SpectralCueDetector
from rfhackertone.location.hackrf import INSIDE_DB, LEGACY_SAMPLES_PER_BIN, RoomBoundary
from rfhackertone.location.room_knn import INSIDE, OUTSIDE, knn

CHOSEN = "contrast+3nn"


def samples(recordings):
    """The first eight OFF windows are the only calibration data from a held-out session."""
    for zone, (target, rows) in recordings.items():
        if any(r["min_samples_per_bin"] <= LEGACY_SAMPLES_PER_BIN for r in rows):
            raise ValueError("연속 스윕으로 측정한 v2 세션이 필요합니다.")
        baseline = rows[:BASELINE_WINDOWS]
        detector = SpectralCueDetector()
        detector.fit_baseline(baseline)
        boundary = RoomBoundary(baseline, CHANNEL_MASKS)
        for row in rows[BASELINE_WINDOWS:]:
            cue = detector.score_window(row)
            contrast, pair = boundary.features(row)
            if pair is None:
                raise ValueError("v2 전력 통계가 누락되었습니다.")
            yield {
                "zone": zone,
                "session_id": row["session_id"],
                "window_id": cue.window_id,
                "cue_channel": cue.top_channel,  # Audit only. Never included in the feature matrix.
                "target": target if row["phase"] == "HOTSPOT_ON" else "",
                "alert": int(cue.is_alert),
                "contrast_db": contrast,
                "adjusted_db": pair[0],
                "spread_change_db": pair[1],
            }


def cross_validate(features, inside, labelled, groups, contrast):
    """Fit each scaler and classifier on active alerts from the other group(s) only."""
    predictions = {"contrast": contrast >= INSIDE_DB}
    candidates = {
        "level-3nn": (knn(), [0]),
        "spread-3nn": (knn(), [1]),
        "1nn": (knn(1), [0, 1]),
        "3nn": (knn(), [0, 1]),
        "5nn": (knn(5), [0, 1]),
        "logistic": (
            make_pipeline(StandardScaler(), LogisticRegression(class_weight="balanced")),
            [0, 1],
        ),
        "linear-svm": (
            make_pipeline(StandardScaler(), SVC(kernel="linear", class_weight="balanced")),
            [0, 1],
        ),
    }
    for name in candidates:
        predictions[name] = np.empty(len(inside), dtype=bool)
    for group in np.unique(groups):
        test = groups == group
        train = labelled & ~test
        if len(np.unique(inside[train])) != 2 or train.sum() < 5:
            raise ValueError(f"{group} 제외 후 학습할 안팎 경고가 부족합니다.")
        for name, (model, columns) in candidates.items():
            x = features[:, columns]
            fitted = clone(model).fit(x[train], inside[train])
            predictions[name][test] = fitted.predict(x[test])
    predictions[CHOSEN] = predictions["contrast"] & predictions["3nn"]
    return predictions


def _write(path: Path, rows):
    with path.open("w", encoding="utf-8-sig", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=rows[0])
        writer.writeheader()
        writer.writerows(rows)


def benchmark(source: Path, output: Path):
    records = list(samples(load_round(source)))
    features = np.array([[r["adjusted_db"], r["spread_change_db"]] for r in records])
    contrast = np.array([r["contrast_db"] for r in records])
    zones = np.array([r["zone"] for r in records])
    boundaries = np.array([z.split("-")[0] for z in zones])
    active = np.array([bool(r["target"]) for r in records])
    inside = np.array([r["target"] == "INSIDE" for r in records])
    alerts = np.array([bool(r["alert"]) for r in records])
    labelled = active & alerts
    if any(not np.any(labelled & (zones == z)) for z in np.unique(zones)):
        raise ValueError("경고가 없는 측정 위치가 있어 안팎 비교가 불가능합니다.")

    comparison = []
    for split, groups in (("boundary", boundaries), ("session", zones)):
        results = cross_validate(features, inside, labelled, groups, contrast)
        for method, predicted in results.items():
            correct = labelled & (predicted == inside)
            hits = (correct & inside).sum()
            rejects = (correct & ~inside).sum()
            n_in = (labelled & inside).sum()
            n_out = (labelled & ~inside).sum()
            comparison.append(
                {
                    "split": split,
                    "method": method,
                    "inside_correct": hits,
                    "inside_as_outside": n_in - hits,
                    "outside_correct": rejects,
                    "outside_as_inside": n_out - rejects,
                    "balanced_accuracy": round((hits / n_in + rejects / n_out) / 2, 4),
                    "off_alerts_called_inside": (alerts & ~active & predicted).sum(),
                }
            )
            if method == CHOSEN:
                print(f"{split}  {CHOSEN}  실내 {hits}/{n_in}  외부 {rejects}/{n_out}")
        for i, record in enumerate(records):
            record[split + "_prediction"] = (
                ("INSIDE" if results[CHOSEN][i] else "OUTSIDE") if alerts[i] else ""
            )

    output.mkdir(parents=True, exist_ok=True)
    _write(output / "comparison.csv", comparison)
    _write(output / "held-out.csv", records)
    print(
        f"ON 구간 {active.sum()}개 중 경고 없음 {(active & ~alerts).sum()}개, 배경 경고 {(~active & alerts).sum()}개는 채점에서 제외했습니다."
    )
    channels = np.array([r["cue_channel"] for r in records])
    indoor = set(channels[labelled & inside].tolist())
    outdoor = set(channels[labelled & ~inside].tolist())
    if indoor.isdisjoint(outdoor):
        print(
            f"탐지기 추정 채널이 실내 {sorted(indoor)}, 외부 {sorted(outdoor)}로 겹치지 않습니다. "
            "같은 채널에서 안팎을 구분하는 성능은 확인되지 않았습니다."
        )
    # Compare only after cross-validation. No deployed exemplars participate in the folds.
    reference = np.array(INSIDE + OUTSIDE)
    training = np.vstack((features[labelled & inside], features[labelled & ~inside]))
    if training.shape == reference.shape and np.allclose(training, reference, rtol=0, atol=5.1e-7):
        print("현재 배포된 3-NN의 학습 자료입니다. 독립 검증 자료가 아닙니다.")
    print(f"결과 → {output}")
