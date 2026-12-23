"""C · fixed HackRF Pro, measured-v1. No AP records, experiment labels or dBm."""

import json
from collections import deque
from datetime import datetime, timedelta
from zipfile import ZipFile

import numpy as np

STEP = timedelta(seconds=10)
BASELINE = 18
HISTORY = 3
N_BINS = 84


def spectra(path):
    """Read just spectrum.jsonl, including from the original measured-v1 ZIPs."""
    if path.suffix.lower() == ".zip":
        with ZipFile(path) as archive, archive.open("spectrum.jsonl") as stream:
            yield from map(json.loads, stream)
    else:
        with path.open(encoding="utf-8") as stream:
            yield from map(json.loads, stream)


def levels(row):
    if (row["first_mhz"], row["bin_width_mhz"], row["window_seconds"]) != (2400, 1, 10):
        raise ValueError("expected 10 s at 2400 MHz with 1 MHz bins")
    if row["batches"] <= 0 or row["min_samples_per_bin"] <= 0:
        raise ValueError("empty sweep")
    pair = np.asarray([row["mean_relative_db"], row["peak_relative_db"]], dtype=float)
    if pair.shape != (2, N_BINS) or not np.isfinite(pair).all():
        raise ValueError("expected two complete 84-bin spectra")
    mean, peak = pair
    if (mean > peak).any():
        raise ValueError("peak below mean")
    # An isolated peak increases the gap. Repeated activity can narrow it.
    return np.stack((mean, mean - peak))


def calibration(reference):
    """Same scale per bin throughout a run. Floor the MAD scale at 1 dB."""
    center = np.median(reference, axis=0)
    spread = 1.4826 * np.median(np.abs(reference - center), axis=0)
    return center, np.maximum(1.0, spread)


def windows(rows):
    """Yield the last input index and three contiguous normalized spectra."""
    baseline = []
    recent = deque(maxlen=HISTORY)
    previous = None
    for index, row in enumerate(rows):
        current = datetime.fromisoformat(row["timestamp"])
        if current.utcoffset() is None:
            raise ValueError("expected timezone-aware timestamps")
        if previous is None:
            session = row["session_id"]
        elif session != row["session_id"] or current - previous < STEP:
            raise ValueError("mixed sessions or overlapping spectra")
        elif current - previous > STEP:
            if len(baseline) < BASELINE:
                raise ValueError("interrupted baseline")
            recent.clear()
        previous = current
        pair = levels(row)
        if len(baseline) < BASELINE:
            baseline.append(pair)
            if len(baseline) == BASELINE:
                center, scale = calibration(np.asarray(baseline))
            continue
        recent.append((pair - center) / scale)
        if len(recent) == HISTORY:
            yield index, np.asarray(recent)
    if len(baseline) < BASELINE:
        raise ValueError("need 180 s of initial background")
