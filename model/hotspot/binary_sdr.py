"""Classify fixed HackRF spectra without AP scans, phase labels or a room map."""

import argparse
import json
from pathlib import Path

import numpy as np

from preprocessing.hackrf import spectra, windows

# Frozen by replay_binary on the original training and normal calibration intervals.
THRESHOLD = 4.107178
# Same 10 MHz core for every candidate center from 2412 through 2472 MHz.
CORE = np.arange(2412, 2473, 5)[:, None] - 2400 + np.arange(-5, 5)


def score(block):
    """Require an elevated band in at least two of the last three 10 s intervals."""
    changes = block.sum(axis=-2)  # normalized mean plus normalized (mean - peak)
    bands = np.quantile(changes[..., CORE], 0.75, axis=-1)
    return np.median(bands, axis=-2).max(axis=-1)


def decision(value, threshold):
    return "ANOMALY" if value >= threshold else "NORMAL"


def classify(rows, threshold=THRESHOLD):
    if not np.isfinite(threshold) or threshold <= 0:
        raise ValueError("expected a positive finite threshold")
    for index, block in windows(rows):
        value = float(score(block))
        yield {"end_index": index, "score": value, "decision": decision(value, threshold)}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path, help="measured-v1 ZIP or spectrum.jsonl")
    parser.add_argument("--threshold", type=float, default=THRESHOLD)
    args = parser.parse_args()
    for result in classify(spectra(args.capture), args.threshold):
        print(json.dumps(result, allow_nan=False))
