"""Small deterministic exercise for the benchmark. No measured RF samples."""

from __future__ import annotations

from datetime import UTC, datetime, timedelta

import numpy as np

from .dataset import FeatureRecord


def demo_data() -> tuple[list[FeatureRecord], list[FeatureRecord]]:
    rng = np.random.default_rng(42)
    origin = datetime(2026, 1, 1, tzinfo=UTC)
    dev, test = [], []

    def segment(dest, start, count, phase, scenario=None):
        session = f"synthetic-{start}"
        for i in range(count):
            # Quiet and busy normal intervals with correlated strength and occupancy.
            busy = int((i // 12) % 3 == 1)
            for sensor in (0, 1):
                strength = -82 + 20 * busy + sensor * 2 + rng.normal(0, 1.4)
                occupancy = 0.10 + 0.32 * busy + rng.normal(0, 0.022)
                bursts = int(rng.poisson(2 + 3 * busy))
                # A normal, permitted transmitter appears only in the held-out room.
                if dest is test and phase == "VALIDATION_NORMAL" and 300 <= i < 315:
                    bursts += 11
                if scenario == "strong":
                    strength += 32
                    occupancy += 0.42
                elif scenario == "combination":
                    strength += 20 * (1 - 2 * busy)
                elif scenario == "repeated":
                    bursts += 11
                elif scenario == "weak":
                    strength += 4
                    occupancy += 0.04
                elif scenario == "brief":
                    strength += 35
                    bursts += 18
                occupancy = float(np.clip(occupancy, 0.01, 0.98))
                features = (
                    strength,
                    strength + 10 + rng.normal(),
                    -94 + rng.normal(),
                    occupancy,
                    min(1.0, occupancy + 0.12),
                    0.65 + rng.normal(0, 0.03),
                    bursts,
                    max(0, 42 + rng.normal(0, 6)) if bursts else 0,
                    rng.normal(),
                )
                dest.append(
                    FeatureRecord(
                        f"{session}-{i}-{sensor}",
                        origin + timedelta(seconds=start + i),
                        f"sensor-{sensor}",
                        "wifi-2g",
                        features,
                        session,
                        phase,
                        scenario,
                        "ANOMALY" if scenario else "NORMAL",
                    )
                )

    segment(dev, 0, 240, "BASELINE_EMPTY")
    segment(dev, 300, 240, "BASELINE_PRE_EXAM")
    segment(dev, 600, 240, "VALIDATION_NORMAL")
    segment(dev, 900, 240, "VALIDATION_NORMAL")
    segment(test, 1600, 600, "VALIDATION_NORMAL")
    for dest, start, repeats in ((dev, 1200, 2), (test, 2300, 4)):
        for i in range(repeats):
            for j, kind in enumerate(("strong", "combination", "repeated", "weak", "brief")):
                segment(
                    dest,
                    start + 25 * (5 * i + j),
                    4 if kind == "brief" else 18,
                    "INJECTED_ANOMALY",
                    kind,
                )
    return dev, test
