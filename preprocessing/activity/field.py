"""Local, consented, synchronized trials. One run, one task and one binary target."""

import argparse
import json
from pathlib import Path

import numpy as np

from .radio import IQ_NAMES, SPS, spectrum

ACTIONS = {"idle", "background", "offline_use", "other_use", "search", "chatgpt"}
TASKS = ("forbidden_tx", "phone_use", "chatgpt", "search", "cellular")
COUNTERS = ("host_tx", "host_rx", "host_cell_tx", "host_cell_rx")
CONTEXT = {
    "admitted_ble",
    "wifi_dbm",
    "wifi_mhz",
    "rx_mbps",
    "tx_mbps",
    "lte_rsrp",
    "lte_rsrq",
    "lte_rssnr",
    "lte_age_ms",
    "nr_rsrp",
    "nr_rsrq",
    "nr_sinr",
    "nr_age_ms",
}


def label(task, intervals, begin, end):
    overlapping = [r for r in intervals if r["start_ms"] < end and r["end_ms"] > begin]
    if len(overlapping) != 1:
        return None
    r = overlapping[0]
    if r.get("verified") is not True or r["start_ms"] > begin or r["end_ms"] < end:
        return None
    if task == "forbidden_tx":
        active = r.get("unapproved_in_room_tx")
    elif task == "cellular":
        active = r.get("confirmed_lte_nr_data")
    else:
        action = r.get("activity")
        if task not in TASKS or action not in ACTIONS:
            return None
        active = action not in {"idle", "background"} if task == "phone_use" else action == task
    if type(active) is bool:
        return "ANOMALY" if active else "NORMAL"
    return None


def context(samples, begin, end):
    """Use only past snapshots within a 100 ms tolerance. Never fill in missing counters."""

    # ponytail: scan short trial logs directly. Index timestamps for long recordings.
    def recent(at):
        return max(
            (s for s in samples if at - 100 <= s["ms"] <= at),
            key=lambda s: s["ms"],
            default={},
        )

    a, b = recent(begin), recent(end)
    out = {k: b[k] for k in sorted(CONTEXT) if k in b}
    for tech in ("lte", "nr"):
        if b.get(tech + "_age_ms", 2001) + end - b.get("ms", end) > end - begin:
            out = {k: v for k, v in out.items() if not k.startswith(tech + "_")}
    if a and b:
        for k in COUNTERS:
            if k in a and k in b and 0 <= a[k] <= b[k]:
                out[k + "_delta"] = b[k] - a[k]
    return out


def records(iq_path, manifest, task):
    if (
        task not in TASKS
        or manifest.get("consent") is not True
        or manifest.get("equipment") != "ADALM-PLUTO"
        or manifest.get("sample_rate") != SPS
        or type(manifest.get("start_ms")) is not int
        or manifest["start_ms"] < 0
        or not 325_000_000 <= manifest["center_hz"] <= 3_800_000_000
        or not manifest.get("session")
        or manifest.get("continuous") is not True
    ):
        raise ValueError("expected a consented contiguous ADALM-PLUTO trial")
    intervals = manifest["intervals"]
    phone = manifest.get("phone", [])
    if any(r.get("session") != manifest["session"] for r in [*phone, *intervals]):
        raise ValueError("mixed session clocks")
    if any(type(r[k]) is not int for r in intervals for k in ("start_ms", "end_ms")) or any(
        r["end_ms"] <= r["start_ms"] for r in intervals
    ):
        raise ValueError("invalid interval")
    for row in phone:
        if (
            set(row) - CONTEXT - set(COUNTERS) - {"ms", "session"}
            or type(row["ms"]) is not int
            or any(type(v) is not int for k, v in row.items() if k != "session")
        ):
            raise ValueError("expected numeric phone context only")
    if iq_path.stat().st_size % 4:
        raise ValueError("incomplete IQ pair")
    samples = np.memmap(iq_path, mode="r", dtype="<i2").reshape(-1, 2)
    for sec in range(len(samples) // SPS - 1):
        begin = manifest["start_ms"] + sec * 1000
        truth = label(task, intervals, begin, begin + 2000)
        if truth is None:
            continue
        sl = samples[sec * SPS : (sec + 2) * SPS]
        iq = sl[:, 0].astype("f4") + np.complex64(1j) * sl[:, 1]
        try:
            stats = spectrum(iq)
        except ValueError:
            continue
        yield {
            "task": task,
            "offset_ms": sec * 1000,
            "label": truth,
            "center_hz": manifest["center_hz"],
            "sdr": dict(zip(IQ_NAMES, map(float, stats), strict=True)),
            "proctor": context(phone, begin, begin + 2000),
        }


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("iq", type=Path)
    parser.add_argument("trial", type=Path)
    parser.add_argument("--task", choices=TASKS, default="forbidden_tx")
    args = parser.parse_args()
    for record in records(args.iq, json.loads(args.trial.read_text()), args.task):
        print(json.dumps(record, allow_nan=False))
