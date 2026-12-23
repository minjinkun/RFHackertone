"""Offline LOG-a-TEC model training for the pinned C → B export."""

from __future__ import annotations

import argparse
import csv
import hashlib
import json
from contextlib import ExitStack
from dataclasses import asdict
from datetime import UTC, datetime, timedelta
from pathlib import Path

import numpy as np
import sklearn

from .benchmark import METHODS
from .dataset import FeatureRecord, read_jsonl
from .pipeline import ScoredWindow, ThresholdPolicy, frames
from .registry import ChannelModelRegistry
from .thresholds import tune_thresholds

EXPORT_SHA256 = "e74ffbb3de4271c54f53f1b07bd69743271d26bc953e1ae809bc04e0237c1858"
ORIGIN = datetime(2000, 1, 9, tzinfo=UTC)  # C's replay clock
END_HOURS = {"train": 12, "calibration": 16, "validation": 20, "test": 24}
SEED = 42
ALERT_BUDGET = 1.0


def partition(row: FeatureRecord) -> str:
    """Discard windows straddling a boundary, even when other readings are missing."""
    if (
        row.session_id != "public-logatec-20170606-v1"
        or row.channel_key != ("logatec", "srd-868")
        or (row.phase, row.ground_truth) != ("LIVE", "UNKNOWN")
        or row.window_seconds != 2
        or row.timestamp < ORIGIN
    ):
        raise ValueError("expected an unlabeled two-second LOG-a-TEC replay")
    start = row.timestamp - ORIGIN
    end = start + timedelta(seconds=row.window_seconds)
    if end > timedelta(hours=24):
        raise ValueError("observation outside replay day")
    for name, hour in END_HOURS.items():
        if start < timedelta(hours=hour):
            return name if end <= timedelta(hours=hour) else "purged"
    raise ValueError("observation outside replay day")


def split_export(source: Path, output: Path) -> dict[str, list[FeatureRecord]]:
    # Only this verified public replay may bypass the normal-only training selector.
    data = source.read_bytes()
    if hashlib.sha256(data).hexdigest() != EXPORT_SHA256:
        raise ValueError("expected C's public-logatec-replay-v1.jsonl export from B")
    lines = data.decode("utf-8").splitlines(keepends=True)
    rows = read_jsonl(lines, str(source), ordered=True)
    groups: dict[str, list[FeatureRecord]] = {key: [] for key in (*END_HOURS, "purged")}
    output.mkdir(parents=True, exist_ok=False)
    with ExitStack() as stack:
        files = {key: stack.enter_context((output / f"{key}.jsonl").open("wb")) for key in groups}
        for line, row in zip(lines, rows, strict=True):
            key = partition(row)
            groups[key].append(row)
            files[key].write(line.encode("utf-8"))
    return groups


def measure(windows: list[ScoredWindow], policy: ThresholdPolicy, path: Path) -> dict:
    entries = 0
    alert_seconds = 0
    # One sensor and a one-second grid. Missing steps do not count as monitoring.
    hours = len(windows) * policy.stride_seconds / 3600
    with path.open("w", newline="", encoding="utf-8") as stream:
        writer = csv.writer(stream)
        writer.writerow(["sample_id", "elapsed_s", "score", "state", "first_alert"])
        for frame in frames(windows, policy):
            window, _ = frame.updates[0]
            entries += frame.first_alert
            state = frame.fused.state.name
            alert_seconds += (state == "ALERT") * policy.stride_seconds
            elapsed = int((window.timestamp - ORIGIN).total_seconds())
            writer.writerow(
                [window.sample_id, elapsed, window.score, state, int(frame.first_alert)]
            )
    return {
        "observed_hours": hours,
        "above_threshold_windows": sum(w.score >= policy.alert for w in windows),
        "alert_entries": entries,
        "alerts_per_observed_hour": entries / hours,
        "seconds_in_alert": alert_seconds,
    }


def run(source: Path, output: Path, *, methods=None) -> dict:
    if methods is None:
        methods = METHODS
    groups = split_export(source, output)
    summary = {
        "source": "LOG-a-TEC, SensorLab, Jožef Stefan Institute, CC BY-NC-SA 4.0",
        "source_url": "https://log-a-tec.eu/dataset-files/ws_traffic_20170606.zip",
        "export_sha256": EXPORT_SHA256,
        "origin_replay_utc": ORIGIN.isoformat(),
        "end_hours": END_HOURS,
        "windows": {key: len(rows) for key, rows in groups.items()},
        "assumption": "Unlabeled background replay for training and calibration only.",
        "ground_truth": "UNKNOWN",
        "false_positive_rate": None,
        "recall": None,
        "alert_budget_per_observed_hour": ALERT_BUDGET,
        "seed": SEED,
        "sklearn": sklearn.__version__,
        "numpy": np.__version__,
        "methods": {},
    }
    print(summary["windows"], flush=True)
    baseline = groups["train"] + groups["calibration"]
    key = baseline[0].channel_key
    for name in methods:
        registry = ChannelModelRegistry(
            candidate=name,
            model_version=f"rf-logatec-v1-{name}",
            baseline="public-logatec-v1",
        )
        registry._fit_channels({key: baseline}, {key: len(groups["train"])}, random_state=SEED)
        validation = [w for w, _ in registry.score_batch(groups["validation"])]
        if name != "fixed":
            # Budget all notifications on this unlabeled trace, regardless of correctness.
            search = tune_thresholds(validation, target_false_alerts_per_hour=ALERT_BUDGET)
            registry.policy = search.policy
        registry.selection_end = ORIGIN + timedelta(hours=END_HOURS["validation"])
        registry.save(output / f"{name}.joblib")
        metrics = measure(validation, registry.policy, output / f"{name}-validation.csv")
        summary["methods"][name] = {
            "policy": asdict(registry.policy),
            "validation": metrics,
            "budget_met": metrics["alerts_per_observed_hour"] <= ALERT_BUDGET,
        }
        if name == "lstm":
            import torch

            from .lstm import STEPS

            summary["methods"][name].update(
                sequence_steps=STEPS,
                torch=torch.__version__,
                epoch_loss=registry.detectors[key].losses,
            )
        print(name, registry.policy.alert, metrics, flush=True)

    # Freeze every method before scoring the holdout. No ranking without labeled events.
    for name in methods:
        registry = ChannelModelRegistry.load(output / f"{name}.joblib")
        test = [w for w, _ in registry.score_batch(groups["test"])]
        metrics = measure(test, registry.policy, output / f"{name}-test.csv")
        summary["methods"][name]["test"] = metrics
        print(name, "test", metrics, flush=True)
    (output / "summary.json").write_text(
        json.dumps(summary, indent=2, allow_nan=False) + "\n", encoding="utf-8"
    )
    return summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path, help="B's public-logatec-replay-v1.jsonl")
    parser.add_argument("output", type=Path, help="new directory for splits, models and results")
    parser.add_argument("--methods", nargs="+", choices=(*METHODS, "lstm"))
    args = parser.parse_args()
    run(args.source, args.output, methods=args.methods)
