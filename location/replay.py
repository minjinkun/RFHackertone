"""Run the original HackRF detector and room-side classifier on the same windows."""

import argparse
import json
from collections.abc import Iterable
from concurrent.futures import ThreadPoolExecutor
from itertools import islice
from pathlib import Path
from typing import BinaryIO
from zipfile import ZipFile

from model.hackrf_spectrum.hackrf_cue_model import CHANNEL_MASKS, SpectralCueDetector
from rfhackertone.location.hackrf import RoomBoundary

BASELINE_WINDOWS = 8  # A's replay_to_backend default


def spectra(capture: Path | BinaryIO) -> list[dict]:
    """Read only HackRF measurements, even for archives with labelled ESP32 records."""
    with ZipFile(capture) as archive, archive.open("spectrum.jsonl") as stream:
        rows = [json.loads(line) for line in stream if line.strip()]
    if len({int(row["window_id"]) for row in rows}) != len(rows):
        raise ValueError("duplicate HackRF window")
    if len({row["session_id"] for row in rows}) != 1:
        raise ValueError("expected one HackRF session")
    return sorted(rows, key=lambda r: int(r["window_id"]))


def parallel_windows(baseline: list[dict], rows: Iterable[dict]):
    """Consume one session in order. A live caller supplies its own existing baseline."""
    boundary = RoomBoundary(baseline, CHANNEL_MASKS)
    detector = SpectralCueDetector()
    detector.fit_baseline(baseline)
    # A's detector carries state between windows. Only the independent side runs off-thread.
    with ThreadPoolExecutor(max_workers=1, thread_name_prefix="room-side") as worker:
        for row in rows:
            pending = worker.submit(boundary.classify, row)
            cue = detector.score_window(row)
            side = pending.result()
            yield cue, side if cue.is_alert else None


def alerts(rows: Iterable[dict], baseline_windows: int = BASELINE_WINDOWS):
    stream = iter(rows)
    baseline = list(islice(stream, baseline_windows))
    if not baseline or len(baseline) != baseline_windows:
        raise ValueError("missing baseline windows")
    if any(r["phase"] != "HOTSPOT_OFF" for r in baseline):
        raise ValueError("expected leading background windows")
    for cue, side in parallel_windows(baseline, stream):
        if side is not None:
            yield cue.window_id, side


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("capture", type=Path)
    args = parser.parse_args()
    for window, side in alerts(spectra(args.capture)):
        print(json.dumps({"window_id": window, "side": side}))
