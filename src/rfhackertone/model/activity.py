"""One binary research decision on a single specified, measured task."""

import argparse
import csv
import hashlib
import json
import math
import sys
from pathlib import Path

import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import average_precision_score, confusion_matrix, roc_auc_score
from sklearn.preprocessing import StandardScaler

from .thresholds import binary_threshold

LABELS = ("NORMAL", "ANOMALY")
FEATURES = {
    "wifi": (
        "spread",
        "peak",
        "trough",
        "row_var",
        "col_var",
        "row_edge",
        "col_edge",
        "col_peak",
        "col_std",
        "tail",
    ),
    "lte": (
        "occupied90",
        "effective_bins",
        "entropy",
        "crest_db",
        "time_iqr_db",
        "tail_db",
        "middle_jump_db",
    ),
}


def read(path, features):
    with path.open() as f:
        reader = csv.DictReader(f)
        if reader.fieldnames != ["split", "group", "sample", "label", *features]:
            raise ValueError("wrong feature schema")
        rows = list(reader)
    partitions = {}
    seen = set()
    for row in rows:
        group = row["group"]
        if row["label"] not in LABELS or row["split"] not in ("train", "dev", "test"):
            raise ValueError("expected binary truth on every row")
        if not group or partitions.setdefault(group, row["split"]) != row["split"]:
            raise ValueError("group leakage")
        if not row["sample"] or row["sample"] in seen or None in row:
            raise ValueError("duplicate sample or malformed input")
        seen.add(row["sample"])
    x = np.asarray([[float(row[k]) for k in features] for row in rows])
    y = np.array([row["label"] == "ANOMALY" for row in rows])
    split = np.array([row["split"] for row in rows])
    if (
        not rows
        or not np.isfinite(x).all()
        or any(len(np.unique(y[split == s])) != 2 for s in ("train", "dev", "test"))
    ):
        raise ValueError("need finite measurements and both classes per split")
    return x, y, split, np.array([r["group"] for r in rows])


def decision(profile, values):
    if tuple(profile["features"]) != FEATURES[profile["task"]] or set(values) != set(
        profile["features"]
    ):
        raise ValueError("profile or measurements mismatch")
    x = [values[k] for k in profile["features"]]
    if any(type(v) not in (float, int) or not math.isfinite(v) for v in x):
        raise ValueError("measurements must be finite")
    margin = profile["bias"] + math.fsum(a * b for a, b in zip(x, profile["weights"], strict=True))
    if not math.isfinite(margin):
        raise ValueError("nonfinite model")
    return LABELS[int(margin >= 0)]


def metrics(y, margin, groups):
    tn, fp, fn, tp = confusion_matrix(y, margin >= 0, labels=[False, True]).ravel()
    return {
        "n": len(y),
        "groups": len(set(groups)),
        "tn": int(tn),
        "fp": int(fp),
        "fn": int(fn),
        "tp": int(tp),
        "auc": round(float(roc_auc_score(y, margin)), 6),
        "ap": round(float(average_precision_score(y, margin)), 6),
        "fpr": round(float(fp / (fp + tn)), 6),
        "fnr": round(float(fn / (fn + tp)), 6),
    }


def fit(path, task):
    features = FEATURES[task]
    x, y, s, g = read(path, features)
    train, dev = s == "train", s == "dev"
    scale = StandardScaler().fit(x[train])
    clf = LogisticRegression(class_weight="balanced", max_iter=1000).fit(
        scale.transform(x[train]), y[train]
    )
    scores = clf.decision_function(scale.transform(x[dev]))
    cut = binary_threshold(y[dev], scores, midpoint=True)
    w = clf.coef_[0] / scale.scale_
    profile = {
        "task": task,
        "scope": "offline replay only",
        "features": list(features),
        "weights": w.tolist(),
        "bias": float(clf.intercept_[0] - scale.mean_ @ w - cut),
        "source_sha256": hashlib.sha256(path.read_bytes()).hexdigest(),
    }
    margin = x @ w + profile["bias"]
    result = {}
    for part in ("dev", "test"):
        mask = s == part
        result[part] = metrics(y[mask], margin[mask], g[mask])
    if task == "wifi":
        # Published condition order is used for audit only.
        result["positive_test"] = {}
        for name, idx in (("wifi_only", 0), ("simultaneous", 2)):
            mask = (s == "test") & (g.astype(int) // 100 == idx)
            result["positive_test"][name] = {
                "total": int(mask.sum()),
                "hits": int((margin[mask] >= 0).sum()),
            }
    return profile, result


def train(folder, out):
    out.mkdir(parents=True, exist_ok=True)
    results = {}
    for task in FEATURES:
        profile, results[task] = fit(folder / f"{task}.csv", task)
        (out / f"{task}.json").write_text(json.dumps(profile, indent=2, allow_nan=False) + "\n")
    (out / "results.json").write_text(json.dumps(results, indent=2, allow_nan=False) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument(
        "path", type=Path, help="C data folder or a frozen profile for stdin replay"
    )
    parser.add_argument("--train", metavar="OUTPUT", type=Path)
    args = parser.parse_args()
    if args.train:
        train(args.path, args.train)
    else:
        model = json.loads(args.path.read_text())
        for line in sys.stdin:
            print(json.dumps({"decision": decision(model, json.loads(line))}))
