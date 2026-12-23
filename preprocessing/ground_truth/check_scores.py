"""Join A's blind score output to selected labels, without scoring the context as normal."""

import argparse
import json
from collections import Counter
from datetime import datetime
from pathlib import Path

from ..public_rf.sources import digest


def read(path):
    with path.open(encoding="utf-8") as file:
        for line in file:
            yield json.loads(line)


def check(folder, split, scores):
    from sklearn.metrics import average_precision_score, roc_auc_score

    report = json.loads((folder / "manifest.json").read_text(encoding="utf-8"))
    name = "dev" if split == "validation" else "test"
    labeled = folder / f"{name}.jsonl"
    context = folder / f"{split}-context.jsonl"
    if (
        digest(labeled) != report["datasets"][name]["sha256"]
        or digest(context) != report["blind_context"][split]["sha256"]
    ):
        raise ValueError("Ground truth or context hash mismatch")
    session = f"{report['policy']}-{split}"
    truth = {
        r["sample_id"]: r["collection"]["ground_truth"]
        for r in read(labeled)
        if r["collection"]["session_id"] == session
    }
    labels, values = [], []
    states = {key: Counter() for key in ("NORMAL", "ANOMALY")}
    starts = Counter(NORMAL=0, ANOMALY=0, UNKNOWN=0)
    last_alert = None
    versions = set()
    for row, pred in zip(read(context), read(scores), strict=True):
        if (
            row["sample_id"] != pred["sample_id"]
            or row["sensor_id"] != pred["sensor_id"]
            or row["band"]["name"] != pred["band_name"]
            or row["collection"]["session_id"] != pred["session_id"]
            or datetime.fromisoformat(row["timestamp"]) != datetime.fromisoformat(pred["timestamp"])
        ):
            raise ValueError(f"Wrong split, order or sample at {row['sample_id']}")
        versions.add(pred["model_version"])
        target = truth.pop(row["sample_id"], None)
        # Track new ALERT runs on the complete single-channel replay before
        # removing unscored history. A state carried into another label is not a new alert.
        if pred["fused_state"] == "ALERT":
            stamp = datetime.fromisoformat(row["timestamp"])
            if last_alert is None or (stamp - last_alert).total_seconds() > 1.5:
                starts[target or "UNKNOWN"] += 1
            last_alert = stamp
        else:
            last_alert = None
        if target is None:
            continue
        labels.append(target == "ANOMALY")
        values.append(pred["anomaly_score"])
        states[target][pred["fused_state"]] += 1
    if (
        truth
        or len(versions) != 1
        or len(labels) != report["blind_context"][split]["scored_labels"]
    ):
        raise ValueError("Missing labels or mixed models")
    return {
        "split": split,
        "model": versions.pop(),
        "scored_windows": len(labels),
        "window_roc_auc": roc_auc_score(labels, values),
        "window_average_precision": average_precision_score(labels, values),
        "states_by_truth": states,
        "alert_run_starts": starts,
    }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("split", choices=("validation", "test"))
    parser.add_argument("scores", type=Path)
    args = parser.parse_args()
    print(json.dumps(check(args.folder, args.split, args.scores), indent=2))
