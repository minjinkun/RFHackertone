"""Experimental room-side decision for a HackRF spectrum window."""

from collections.abc import Mapping, Sequence
from concurrent.futures import Executor
from typing import Literal

import numpy as np

from .room_knn import fitted_knn

# Lowest median channel contrast among the three v1 training captures, rounded to 0.01 dB.
INSIDE_DB = 2.09
# ponytail: old fixed batches had 200 samples. Recheck this cutoff with intermediate rates.
LEGACY_SAMPLES_PER_BIN = 200
Side = Literal["INSIDE", "OUTSIDE"]


class RoomBoundary:
    """Use the detector's existing background and channel masks. No new measurements."""

    def __init__(self, baseline: Sequence[dict], channel_masks: Mapping[int, np.ndarray]):
        if not baseline:
            raise ValueError("missing HackRF background")
        self._session = baseline[0]["session_id"]
        self._fields = ["mean_relative_db"]
        if "p95_relative_db" in baseline[0]:
            self._fields.append("p95_relative_db")
        if "std_relative_db" in baseline[0]:
            self._fields.extend(["peak_relative_db", "std_relative_db"])
        self._continuous = min(r["min_samples_per_bin"] for r in baseline) > LEGACY_SAMPLES_PER_BIN
        masks = np.asarray(list(channel_masks.values()), dtype=bool)
        if masks.shape != (13, 84) or not masks.any(axis=1).all():
            raise ValueError("expected 13 nonempty 2.4 GHz channel masks")
        self._weights = masks / masks.sum(axis=1, keepdims=True)
        self._background = np.median([self._levels(row) for row in baseline], axis=0)

    def _levels(self, row: dict) -> np.ndarray:
        if row["session_id"] != self._session:
            raise ValueError("start a new background for each HackRF session")
        if (row["first_mhz"], row["bin_width_mhz"], row["window_seconds"]) != (2400, 1, 10):
            raise ValueError("expected 10 s sweeps with 1 MHz bins starting at 2400 MHz")
        if row["batches"] <= 0 or row["min_samples_per_bin"] <= 0:
            raise ValueError("empty HackRF sweep")
        if any((k in row) != (k in self._fields) for k in ("p95_relative_db", "std_relative_db")):
            raise ValueError("inconsistent HackRF spectrum format")
        if "std_relative_db" in row and (
            "peak_relative_db" not in row or "p95_relative_db" not in row
        ):
            raise ValueError("incomplete HackRF spectrum")
        levels = np.asarray([row[key] for key in self._fields], dtype=float)
        if levels.shape != (len(self._fields), 84) or not np.isfinite(levels).all():
            raise ValueError("expected 84 finite power values per spectrum")
        if "std_relative_db" in row and np.any(levels[-1] < 0):
            raise ValueError("expected non-negative power deviations")
        return levels

    def features(self, row: dict) -> tuple[float, tuple[float, float] | None]:
        """Select the channel by p95 rise. Neither its number nor any label is a feature."""
        delta = self._levels(row) - self._background
        change = delta @ self._weights.T
        power = change[:2]
        contrast = float((power.max(axis=1) - np.median(power, axis=1)).max())
        if len(change) < 4:
            return contrast, None
        mean, _, peak, spread = change[:, change[1].argmax()]
        # Reduce the influence of isolated peaks and changes common to the whole sweep.
        level = (mean - np.median(delta[0])) + (mean - peak)
        return contrast, (float(level), float(spread))

    def contrast_db(self, row: dict) -> float:
        return self.features(row)[0]

    def classify(self, row: dict) -> Side:
        """Return a binary estimate. Only expose it when the corresponding cue is an alert."""
        contrast, pair = self.features(row)
        if contrast < INSIDE_DB:
            return "OUTSIDE"
        if (
            pair is None
            or not self._continuous
            or row["min_samples_per_bin"] <= LEGACY_SAMPLES_PER_BIN
        ):
            return "INSIDE"
        return "INSIDE" if fitted_knn().predict([pair])[0] else "OUTSIDE"

    def score_with(self, detector, row: dict, worker: Executor):
        """Share one sweep. The stateful anomaly detector stays on the caller's thread."""
        pending = worker.submit(self.classify, row)
        cue = detector.score_window(row)
        side = pending.result()
        return cue, side if cue.is_alert else None
