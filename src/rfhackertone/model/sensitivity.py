"""Replay different conditions on runs never selected for the 60-window injections."""

import hashlib
import json
from dataclasses import asdict, replace
from itertools import groupby
from pathlib import Path

import numpy as np

from .dataset import parse_record
from .registry import ChannelModelRegistry
from .signal_replay import (
    CLIP,
    TEST_SHA256,
    Signal,
    compare,
    load_blocks,
    outcomes_for_policy,
    replay_clip,
)

LENGTH = 42
SEED = 314159


def other_starts(seconds):
    for _, run in groupby(enumerate(seconds), key=lambda pair: pair[1] - pair[0]):
        times = [s for _, s in run]
        if LENGTH <= len(times) < CLIP:
            yield times[0]


def schedules(rng, n):
    yield "control", [None] * n
    for level in (-120, -116, -114, -112, -105):
        yield f"steady_{-level}", [Signal("steady", level)] * n
    yield (
        "variable_length",
        [
            Signal("variable", float(rng.uniform(-120, -95)), int(rng.integers(3, 21)))
            for _ in range(n)
        ],
    )
    jitter = []
    for _ in range(n):
        offsets = [0]
        while (t := offsets[-1] + int(rng.integers(3, 8))) < 20:
            offsets.append(t)
        jitter.append(Signal("jitter", float(rng.uniform(-105, -95)), 1, starts=tuple(offsets)))
    yield "jitter", jitter


def run(root: Path, folder: Path):
    data = (root / "logatec-lstm/test.jsonl").read_bytes()
    if hashlib.sha256(data).hexdigest() != TEST_SHA256:
        raise ValueError("unexpected holdout")
    rows = {int(r["sample_id"].rsplit("-", 1)[1]): r for r in map(json.loads, data.splitlines())}
    starts = list(other_starts(rows))
    blocks, threshold = load_blocks(root / "public-rf-9e03bc2/raw", starts)
    model = ChannelModelRegistry.load(folder / "lstm-repeated.joblib")
    rng = np.random.default_rng(SEED)
    centers = rng.integers(32, 992, len(starts)).tolist()
    output = {
        "seed": SEED,
        "clip_starts": starts,
        "center_bins": centers,
        "model": model.model_version,
        "data": "same day, other runs, synthetic signals",
        "results": {},
        "schedules": {},
    }
    controls = {}
    for case, signals in schedules(rng, len(starts)):
        clips = [
            replay_clip(rows, blocks, t, threshold, bin_id, signal, length=LENGTH)
            for t, bin_id, signal in zip(starts, centers, signals, strict=True)
        ]
        if case in ("variable_length", "jitter"):
            output["schedules"][case] = [asdict(s) for s in signals]
        scored = model.score_batch(parse_record(row) for clip in clips for row in clip)
        result = output["results"][case] = {}
        # Keep scores, watch, observe and release cutoffs fixed for the sensitivity check.
        for alert in (model.policy.alert, 0.98, 0.995):
            policy = replace(model.policy, alert=alert)
            trial = outcomes_for_policy(scored, starts, policy, LENGTH)
            if case == "control":
                controls[alert] = trial
            result[str(alert)] = compare(controls[alert], trial)
        print(case, [r["new_alerts"] for r in result.values()], flush=True)
    return output


if __name__ == "__main__":
    result = run(Path("artifacts"), Path("model/logatec"))
    Path("artifacts/sensitivity.json").write_text(json.dumps(result, indent=2) + "\n")
