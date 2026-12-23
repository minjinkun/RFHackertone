"""Reproduce binary development results on measured-v1, grouped by recording."""

import argparse
import csv
import json
from pathlib import Path
from zipfile import ZipFile

import numpy as np

from model.hotspot.baseline import DATA
from model.hotspot.binary_sdr import CORE, THRESHOLD, decision, score
from preprocessing.hackrf import BASELINE, HISTORY, STEP, calibration, levels, spectra, windows
from rfhackertone.model.thresholds import binary_threshold


def sensitivity(rows, ends):
    """Omit one 10 s reference at a time, keeping the cutoff and evaluation data fixed."""
    raw = np.array([levels(row) for row in rows])
    blocks = raw[ends[:, None] + np.arange(1 - HISTORY, 1)]
    trials = []
    for i in range(BASELINE):
        center, scale = calibration(np.delete(raw[:BASELINE], i, axis=0))
        trials.append(score((blocks - center) / scale))
    return np.array(trials)


def episodes(entry):
    path = DATA / entry["file"]
    rows = list(spectra(path))
    with ZipFile(path) as archive:
        meta = json.loads(archive.read("manifest.json"))
    if (
        not meta["completed"]
        or meta["data_source"] != "MEASURED"
        or meta["session_id"] != entry["session_id"]
        or meta["target_location"] != entry["target_location"]
        or meta["target_location"] not in {"INSIDE", "OUTSIDE"}
        or not rows
        or rows[0]["session_id"] != meta["session_id"]
        or [r["phase"] for r in rows] != ["HOTSPOT_OFF"] * 30 + ["HOTSPOT_ON"] * 6
    ):
        raise ValueError(f"inconsistent measured-v1 session: {path.name}")

    # The score and history reset depend solely on spectra and their continuity.
    ends, blocks = zip(*windows(rows), strict=True)
    if ends != (*range(20, 30), *range(32, 36)):
        raise ValueError(f"unexpected measured-v1 timing: {path.name}")
    ends = np.array(ends)
    blocks = np.array(blocks)
    values = score(blocks)
    mean = np.median(blocks.sum(axis=2), axis=1)[:, CORE].mean(axis=-1).max(axis=-1)
    trials = sensitivity(rows, ends)
    for active, start in [(False, BASELINE), (True, 30)]:
        mask = (ends >= 30) == active
        positive = active and meta["target_location"] == "INSIDE"
        calibrate = entry["v1_role"] == "train" or (
            entry["v1_role"] == "calibrate_normal_only" and not active
        )
        alerts = ends[mask & (values >= THRESHOLD)]
        yield {
            "capture": path.stem,
            "phase": "ON" if active else "OFF",
            "truth": "ANOMALY" if positive else "NORMAL",
            "used_for_cut": int(calibrate),
            "peak": float(values[mask].max()),
            "decision": decision(values[mask].max(), THRESHOLD),
            "first_alert_s": int((alerts[0] + 1 - start) * STEP.total_seconds())
            if alerts.size
            else None,
            "alert_windows": len(alerts),
            "windows": int(mask.sum()),
            "alerts_in_18_omissions": int((trials[:, mask].max(axis=1) >= THRESHOLD).sum()),
            "mean_peak": float(mean[mask].max()),
        }


def cut(records, key="peak"):
    return binary_threshold(
        [row["truth"] == "ANOMALY" for row in records],
        [row[key] for row in records],
        midpoint=True,
    )


def replay():
    with (DATA / "index.csv").open(encoding="utf-8") as f:
        report = [episode for entry in csv.DictReader(f) for episode in episodes(entry)]
    calibrated = cut([r for r in report if r["used_for_cut"]])
    for row in report:
        others = [r for r in report if r["capture"] != row["capture"]]
        threshold = cut(others)
        row["other_six_cut"] = round(threshold, 6)
        row["other_six_decision"] = decision(row["peak"], threshold)
        row["mean_other_six_decision"] = decision(row["mean_peak"], cut(others, "mean_peak"))
    return calibrated, report


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    dest = parser.parse_args().directory
    calibrated, report = replay()
    dest.mkdir(exist_ok=True, parents=True)
    with (dest / "binary-sdr-v1.csv").open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=list(report[0]), lineterminator="\n")
        writer.writeheader()
        for row in report:
            writer.writerow({k: round(v, 6) if isinstance(v, float) else v for k, v in row.items()})
    print(f"v1 calibration {calibrated:.6f}, frozen threshold {THRESHOLD}")
    for key in ["mean_other_six_decision", "other_six_decision", "decision"]:
        hits = sum(r[key] == r["truth"] for r in report)
        print(f"{key} {hits}/{len(report)} development episodes correct")
