"""Offline room-membership experiment. No classification of device use or misconduct."""

import argparse
import csv
import json
from pathlib import Path

import numpy as np
from sklearn.ensemble import RandomForestClassifier
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import roc_auc_score, roc_curve
from sklearn.pipeline import make_pipeline
from sklearn.preprocessing import StandardScaler

SINGLE = ("median2", "count2", "iqr2", "max2", "median8", "count8", "iqr8", "max8")
EXTRA = ("other2", "margin2", "other8", "margin8")


def threshold(y, scores):
    """Minimum worst conditional error on development receivers, excluding silence."""
    fpr, tpr, cuts = roc_curve(y, scores, drop_intermediate=False)
    return float(cuts[np.argmin(np.maximum(fpr, 1 - tpr))])


def evaluate(y, scores, cut):
    seen = np.isfinite(scores)
    predicted = scores >= cut
    fp = int((predicted & ~y).sum())
    missed = int((~predicted & y).sum())
    pos = int(y.sum())
    neg = len(y) - pos
    return {
        "heard": int(seen.sum()),
        "silent": int((~seen).sum()),
        "positive": pos,
        "negative": neg,
        "fp": fp,
        "fn": missed,
        "positive_silent": int((~seen & y).sum()),
        "fpr": round(fp / neg, 6),
        "fnr": round(missed / pos, 6),
        "fpr_heard": round(fp / int((seen & ~y).sum()), 6),
        "fnr_heard": round(int((~predicted & seen & y).sum()) / int((seen & y).sum()), 6),
        "auc_heard": round(float(roc_auc_score(y[seen], scores[seen])), 6),
    }


def load(path):
    with path.open() as data:
        reader = csv.DictReader(data)
        if reader.fieldnames != [
            "split",
            "session",
            "second",
            "receiver",
            "truth",
            *SINGLE,
            *EXTRA,
        ]:
            raise ValueError("unsupported indoor input")
        rows = list(reader)
    groups = {}
    known = []
    for r in rows:
        group = r["session"].split("-")[0]
        if groups.setdefault(group, r["split"]) != r["split"]:
            raise ValueError("participant in multiple splits")
        if r["truth"] == "UNKNOWN":
            continue
        if r["truth"] not in ("SAME_ROOM", "OTHER_ROOM") or r["split"] not in (
            "train",
            "dev",
            "test",
        ):
            raise ValueError("invalid labels")
        known.append(r)
    x = np.array([[float(r[k] or "nan") for k in SINGLE + EXTRA] for r in known])
    y = np.array([r["truth"] == "SAME_ROOM" for r in known])
    split = np.array([r["split"] for r in known])
    receivers = np.array([r["receiver"] for r in known])
    if np.isinf(x).any() or not (np.isnan(x[:, :8]) == np.isnan(x[:, :1])).all():
        raise ValueError("incomplete current observation")
    return x, y, split, receivers, known


def balanced_cut(y, scores):
    fpr, tpr, cuts = roc_curve(y, scores, drop_intermediate=False)
    return float(cuts[np.argmax(tpr - fpr)])


def smooth(scores, rows, span):
    """Causal mean. Never bridge a missed window, session or change of receiver."""
    history = {}
    result = np.full(len(scores), np.nan)
    for i, (score, row) in enumerate(zip(scores, rows, strict=True)):
        if not np.isfinite(score):
            continue
        key = (row["session"], row["receiver"])
        second = int(row["second"])
        last, values = history.get(key, (-2, []))
        if last + 1 != second:
            values = []
        values = (values + [score])[-span:]
        result[i] = sum(values) / len(values)
        history[key] = second, values
    return result


def runs(rows, y, predicted, mask):
    """Count contiguous positive intervals per receiver and false-positive streaks."""
    state = {}
    targets = detected = false_runs = 0
    for row, actual, hit, selected in zip(rows, y, predicted, mask, strict=True):
        if not selected:
            continue
        receiver = (row["session"], row["receiver"])
        t = int(row["second"])
        last, previous, seen, fp = state.get(receiver, (-2, False, False, False))
        if last + 1 != t:
            previous = seen = fp = False
        if actual and not previous:
            targets += 1
            seen = False
        if actual and hit and not seen:
            detected += 1
            seen = True
        if not actual and hit and not fp:
            false_runs += 1
        state[receiver] = (t, actual, seen, hit and not actual)
    return {"target_runs": targets, "hit_runs": detected, "false_streaks": false_runs}


def site_stress(path, profile, default_cut):
    """Independent fixed beacons. Recalibration only sees other receiving rooms."""
    with path.open() as data:
        rows = [r for r in csv.DictReader(data) if r["truth"] != "UNKNOWN"]
    x = np.array([[float(r[k]) for k in SINGLE] for r in rows])
    y = np.array([r["truth"] == "SAME_ROOM" for r in rows])
    z = x @ profile["weights"] + profile["bias"]
    scores = 1 / (1 + np.exp(-z))
    by_point = {r["point"]: r["beacon"] for r in rows if r["truth"] == "SAME_ROOM"}
    rooms = np.array([by_point[r["point"]] for r in rows])
    beacons = np.array([r["beacon"] for r in rows])
    thresholds = np.empty(len(scores))
    for room in np.unique(rooms):
        fit = (rooms != room) & (beacons != room)
        thresholds[rooms == room] = threshold(y[fit], scores[fit])
    return {
        "median2_frozen": evaluate(y, x[:, 0], default_cut),
        "logistic_frozen": evaluate(y, scores, profile["threshold"]),
        "logistic_room_cv": evaluate(y, scores, thresholds),
        "cuts_by_room": {room: float(thresholds[rooms == room][0]) for room in np.unique(rooms)},
    }


def benchmark(path, output, jaen=None):
    x, y, split, rooms, rows = load(path)
    heard = np.isfinite(x[:, 0])
    train = (split == "train") & heard
    dev = (split == "dev") & heard
    logistic = make_pipeline(StandardScaler(), LogisticRegression())
    candidates = {"median2": x[:, 0], "median8": x[:, 4]}
    for name, model, width in (
        ("one_logistic", logistic, 8),
        (
            "one_forest",
            RandomForestClassifier(
                n_estimators=80, min_samples_leaf=24, max_depth=7, random_state=42
            ),
            8,
        ),
        (
            "four_forest",
            RandomForestClassifier(
                n_estimators=80, min_samples_leaf=24, max_depth=7, random_state=42
            ),
            12,
        ),
    ):
        model.fit(x[train, :width], y[train])
        scores = np.full(len(x), np.nan)
        scores[heard] = model.predict_proba(x[heard, :width])[:, 1]
        candidates[name] = scores

    # Exploratory recall-sensitive policy. Selection uses held-out calibration only.
    options = {}
    for span in (1, 2, 4, 8):
        prediction = smooth(candidates["one_logistic"], rows, span)
        cut = balanced_cut(y[dev], prediction[dev])
        hit = prediction[dev] >= cut
        loss = hit[~y[dev]].mean() + (~hit[y[dev]]).mean()
        options[span] = (loss, cut, prediction)
    selected = min(options, key=lambda n: options[n][0])
    _, balanced, candidates["one_balanced"] = options[selected]
    results = {}
    for name, scores in candidates.items():
        cut = balanced if name == "one_balanced" else threshold(y[dev], scores[dev])
        row = {"threshold": cut}
        if name == "one_balanced":
            row["span"] = selected
        for section in ("dev", "test"):
            mask = split == section
            row[section] = evaluate(y[mask], scores[mask], cut)
        row["test_runs"] = runs(rows, y, scores >= cut, split == "test")
        row["by_receiver"] = {}
        for room in np.unique(rooms):
            mask = (split == "test") & (rooms == room)
            row["by_receiver"][room] = evaluate(y[mask], scores[mask], cut)
        results[name] = row

    scale, clf = logistic.steps[0][1], logistic.steps[1][1]
    weights = clf.coef_[0] / scale.scale_
    profile = {
        "profile": "shib-indoor-v1",
        "features": SINGLE,
        "weights": weights.tolist(),
        "bias": float(clf.intercept_[0] - weights @ scale.mean_),
        "threshold": results["one_logistic"]["threshold"],
        "scope": "SHiB replay only",
        "balanced": {"span": selected, "threshold": balanced},
    }
    z = x[heard, :8] @ weights + profile["bias"]
    np.testing.assert_allclose(1 / (1 + np.exp(-z)), candidates["one_logistic"][heard])
    output.mkdir(exist_ok=True, parents=True)
    files = [("results.json", results), ("one.json", profile)]
    if jaen is not None:
        files.append(("transfer.json", site_stress(jaen, profile, results["median2"]["threshold"])))
    for name, obj in files:
        (output / name).write_text(json.dumps(obj, indent=2, allow_nan=False) + "\n")
    return results


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--jaen", type=Path)
    args = parser.parse_args()
    benchmark(args.csv, args.output, args.jaen)
