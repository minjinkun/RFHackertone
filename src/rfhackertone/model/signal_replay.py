"""Mix additive narrowband power into the LOG-a-TEC holdout and replay frozen models.

Requires C's preprocessing/public_rf at 9e03bc2 on PYTHONPATH. All powers refer to
individual spectrum bins. This simulation neither transmits RF nor decodes payloads.
"""

from __future__ import annotations

import argparse
import hashlib
import json
from copy import copy
from dataclasses import asdict, dataclass
from datetime import timedelta
from itertools import groupby
from pathlib import Path
from statistics import median

import numpy as np

from .dataset import parse_record
from .logatec import ORIGIN
from .pipeline import frames
from .registry import ChannelModelRegistry

TEST_SHA256 = "14fa2a1a771d7fb048699a77560172264a7568515931e1be58f374ad54243581"
CLIP = 60
ONSET = 20
DURATION = 20
SIGMA_BINS = 2.0


@dataclass(frozen=True)
class Signal:
    name: str
    peak_dbm: float
    on_seconds: int = DURATION
    period: int = DURATION
    starts: tuple[int, ...] = ()

    def active(self, offset: int) -> bool:
        if self.starts:
            return any(t <= offset < t + self.on_seconds for t in self.starts)
        return 0 <= offset < DURATION and offset % self.period < self.on_seconds


SIGNALS = (
    Signal("continuous_120", -120),
    Signal("continuous_112", -112),
    Signal("continuous_105", -105),
    Signal("continuous_95", -95),
    Signal("irregular_100", -100, 1, starts=(0, 5, 8, 12, 17)),
    Signal("double_95", -95, 1, starts=(0, 8)),
    Signal("irregular_95", -95, 1, starts=(0, 3, 9, 14, 18)),
    Signal("sparse_95", -95, 1, 6),
    Signal("periodic_105", -105, 1, 4),
    Signal("periodic_95", -95, 1, 4),
    Signal("brief_95", -95, 1),
)


def mix(cells, center, peak_dbm):
    """Add independent powers in mW, keeping the input's dBm representation."""
    x = (np.arange(cells.shape[1]) - center) / SIGMA_BINS
    signal = 10 ** (peak_dbm / 10) * np.exp(-0.5 * x**2)
    total = np.power(10.0, cells.astype(float) / 10) + signal
    return (10 * np.log10(total)).astype(cells.dtype)


def clip_starts(seconds):
    # One fixed-length clip per sufficiently long uninterrupted run, regardless of score.
    for _, run in groupby(enumerate(seconds), key=lambda pair: pair[1] - pair[0]):
        times = [s for _, s in run]
        if len(times) >= CLIP:
            yield times[0]


def load_blocks(raw, starts):
    from preprocessing.public_rf.sources import CAPTURES, raw_file, second_blocks

    capture = next(c for c in CAPTURES if c.dataset == "logatec")
    path = raw_file(capture, raw, fetch=False)
    needed = {s for start in starts for s in range(start, start + CLIP + 1)}
    blocks = {}
    for second, times, cells in second_blocks(capture, path):
        if second in (0, 1) or second in needed:
            blocks[second] = times, cells
    threshold = float(np.median(np.concatenate([blocks[0][1], blocks[1][1]]))) + 15
    return blocks, threshold


def replay_clip(rows, blocks, start, threshold, center, signal, *, length=CLIP):
    from preprocessing.public_rf.features import extract

    name = signal.name if signal else "control"
    session = f"sim-logatec-{name}-{start}"
    changed = {}
    if signal:
        for offset in range(DURATION):
            if signal.active(offset):
                sec = start + ONSET + offset
                changed[sec] = mix(blocks[sec][1], center, signal.peak_dbm)
    out = []
    for sec in range(start, start + length):
        row = rows[sec]
        injected = sec in changed or sec + 1 in changed
        features = row["features"]
        if injected or signal is None:
            ta, a = blocks[sec]
            tb, b = blocks[sec + 1]
            cells = np.concatenate([changed.get(sec, a), changed.get(sec + 1, b)])
            features = extract(cells, np.concatenate([ta, tb + 1]), len(ta), threshold)
            if not injected and features != row["features"]:
                raise ValueError(f"C features differ from the unmodified replay at {sec}")
        collection = dict(
            row["collection"],
            session_id=session,
            scenario=f"LOG-a-TEC / {name}",
            phase="INJECTED_ANOMALY" if injected else "LIVE",
            ground_truth="ANOMALY" if injected else "UNKNOWN",
        )
        out.append(
            dict(row, features=features, collection=collection, sample_id=f"{session}-{sec}")
        )
    return out


def evaluate(model, clips, starts):
    scored = model.score_batch(parse_record(row) for clip in clips for row in clip)
    return outcomes_for_policy(scored, starts, model.policy, len(clips[0]))


def outcomes_for_policy(scored, starts, policy, length):
    if len(scored) != len(starts) * length:
        raise ValueError("expected equal-length replay clips")
    outcomes = []
    for i, start in enumerate(starts):
        onset = ORIGIN + timedelta(seconds=start + ONSET)
        first = None
        watch = False
        active_before = False
        for frame in frames((w for w, _ in scored[i * length : (i + 1) * length]), policy):
            # A decision cannot be available until the 2 s feature window closes.
            delay = (frame.timestamp + timedelta(seconds=2) - onset).total_seconds()
            if delay <= 0:
                active_before = frame.fused.state.name == "ALERT"
            elif delay <= DURATION:
                watch |= frame.fused.state.name in ("WATCH", "ALERT")
                if frame.first_alert and first is None:
                    first = delay
        outcomes.append({"watch_or_higher": watch, "delay_s": first, "pre_alert": active_before})
    return outcomes


def compare(control, trial):
    paired = list(zip(control, trial, strict=True))
    clean = [result for base, result in paired if not base["pre_alert"] and base["delay_s"] is None]
    delays = [r["delay_s"] for r in clean if r["delay_s"] is not None]
    return {
        "pairs": len(paired),
        "control_alert_or_already_active": len(paired) - len(clean),
        "eligible_pairs": len(clean),
        "watch_or_higher": sum(r["watch_or_higher"] for r in clean),
        "new_alerts": len(delays),
        "median_delay_s": median(delays) if delays else None,
    }


def run(root: Path, output: Path):
    data = (root / "logatec-lstm/test.jsonl").read_bytes()
    if hashlib.sha256(data).hexdigest() != TEST_SHA256:
        raise ValueError("expected unchanged LOG-a-TEC holdout")
    rows = {int(r["sample_id"].rsplit("-", 1)[1]): r for r in map(json.loads, data.splitlines())}
    starts = list(clip_starts(rows))
    centers = np.random.default_rng(42).integers(32, 992, size=len(starts)).tolist()
    artifacts = {
        "lstm": root / "logatec-lstm/lstm.joblib",
        "ensemble": root / "logatec-v1/ensemble.joblib",
    }
    models = {k: ChannelModelRegistry.load(p) for k, p in artifacts.items()}
    # Compare identical network weights and thresholds with just the second path toggled.
    models["lstm"].detect_repeats = False
    models["lstm_repeated"] = copy(models["lstm"])
    models["lstm_repeated"].detect_repeats = True
    artifacts["lstm_repeated"] = artifacts["lstm"]
    output.mkdir(parents=True, exist_ok=False)
    blocks, threshold = load_blocks(root / "public-rf-9e03bc2/raw", starts)
    summary = {
        "source": "LOG-a-TEC, SensorLab, Jožef Stefan Institute, CC BY-NC-SA 4.0",
        "source_url": "https://log-a-tec.eu/dataset-files/ws_traffic_20170606.zip",
        "modification": "Synthetic narrowband power added to measured spectrum bins",
        "holdout_sha256": TEST_SHA256,
        "threshold_dbm": threshold,
        "sigma_bins": SIGMA_BINS,
        "seed": 42,
        "onset_s": ONSET,
        "decision_horizon_s": DURATION,
        "signals": [asdict(signal) for signal in SIGNALS],
        "models": {
            name: {
                "artifact_sha256": hashlib.sha256(artifacts[name].read_bytes()).hexdigest(),
                "alert_threshold": model.policy.alert,
                "detect_repeats": model.detect_repeats,
                "results": {},
            }
            for name, model in models.items()
        },
    }
    pairs = [{"start_s": t, "center_bin": c} for t, c in zip(starts, centers, strict=True)]
    control = {}
    for signal in (None, *SIGNALS):
        name = signal.name if signal else "control"
        clips = [
            replay_clip(rows, blocks, start, threshold, center, signal)
            for start, center in zip(starts, centers, strict=True)
        ]
        # The first matched interval is always the demo. Never pick it by its score.
        with (output / f"{name}.jsonl").open("w") as stream:
            for row in clips[0]:
                print(json.dumps(row, allow_nan=False), file=stream)
        for method, model in models.items():
            trial = evaluate(model, clips, starts)
            for pair, result in zip(pairs, trial, strict=True):
                pair.setdefault(method, {})[name] = result
            if signal is None:
                control[method] = trial
            else:
                result = compare(control[method], trial)
                summary["models"][method]["results"][name] = result
                print(method, name, result, flush=True)
    for name, obj in (("summary", summary), ("pairs", pairs)):
        (output / f"{name}.json").write_text(json.dumps(obj, indent=2, allow_nan=False) + "\n")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("artifacts"))
    parser.add_argument("--output", type=Path, default=Path("artifacts/signal-replay"))
    args = parser.parse_args()
    run(args.root, args.output)
