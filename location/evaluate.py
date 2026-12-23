"""Reproduce the indoor reference and audit predictions against capture labels."""

import argparse
import csv
import json
import sys
from pathlib import Path
from statistics import median
from zipfile import ZipFile

from location.replay import BASELINE_WINDOWS, alerts, spectra
from model.hackrf_spectrum.hackrf_cue_model import CHANNEL_MASKS
from rfhackertone.location.hackrf import INSIDE_DB, RoomBoundary

V2 = Path(__file__).resolve().parents[1] / "model/hackrf_spectrum/measured_v2"


def evaluate(v1: Path, v2: Path = V2):
    with (v1 / "index.csv").open(encoding="utf-8-sig") as stream:
        index = list(csv.DictReader(stream))
    training = {r["session_id"] for r in index if r["v1_role"] == "train"}
    v1_files = [v1 / r["file"] for r in index]
    checksums = (v2 / "SHA256SUMS").read_text().splitlines()
    v2_files = [v2 / line.split(maxsplit=1)[1] for line in checksums if line.strip()]
    references = []
    results = []
    seen = set()
    for path in sorted(v1_files) + sorted(v2_files):
        rows = spectra(path)
        predictions = dict(alerts(rows))
        boundary = RoomBoundary(rows[:BASELINE_WINDOWS], CHANNEL_MASKS)
        # Ground truth is read only for scoring, after all predictions have been made.
        with ZipFile(path) as archive:
            meta = json.loads(archive.read("manifest.json"))
        session = meta["session_id"]
        truth = meta["target_location"]
        if truth not in ("INSIDE", "OUTSIDE") or not meta["completed"]:
            raise ValueError(f"invalid recording label or incomplete session: {path.name}")
        if session in seen or any(r["session_id"] != session for r in rows):
            raise ValueError(f"duplicate or mismatched recording: {path.name}")
        seen.add(session)
        is_reference = session in training
        strengths = []
        for row in rows[BASELINE_WINDOWS:]:
            active = row["phase"] == "HOTSPOT_ON"
            contrast = boundary.contrast_db(row)
            if active:
                strengths.append(contrast)
            window = int(row["window_id"])
            results.append(
                {
                    "capture": path.name,
                    "reference": int(is_reference),
                    "window_id": window,
                    "target_side": truth if active else "",
                    "contrast_db": round(contrast, 6),
                    "prediction": predictions.get(window, ""),
                }
            )
        if is_reference:
            if truth != "INSIDE":
                raise ValueError("the v1 indoor reference must contain only indoor signals")
            references.append(median(strengths))
    if len(references) != 3 or round(min(references), 2) != INSIDE_DB:
        raise ValueError("could not reproduce the v1 indoor reference")
    if not any(r["target_side"] == "OUTSIDE" for r in results):
        raise ValueError("missing OUTSIDE signal labels")
    return results


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("v1", type=Path, help="measured-v1 directory with index.csv and ZIPs")
    records = evaluate(parser.parse_args().v1)
    writer = csv.DictWriter(sys.stdout, fieldnames=records[0], lineterminator="\n")
    writer.writeheader()
    writer.writerows(records)
