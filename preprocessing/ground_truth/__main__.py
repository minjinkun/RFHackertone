"""Package real LOG-a-TEC measurements for A using B's isolated offline store."""

import argparse
import csv
import json
from collections import Counter
from contextlib import closing
from datetime import datetime, timedelta
from itertools import pairwise
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from ..public_rf.features import encode, timestamp
from ..public_rf.sources import digest
from .labels import CAPTURE, CUTOFFS, MIN_COVERAGE, MIN_SPAN, US, classify, reviews

POLICY = "logatec-persistent-v1"
# A uses 20 s between peaks, 2 s to pair edges and 11 previous LSTM steps.
HISTORY_SECONDS = 20 + 2 + 11
SCENARIO = "LOG-a-TEC sustained RF proxy / natural traffic / no injection or exam"
SPLITS = {"dev": ("baseline", "tune", "validation"), "test": ("test",)}
CREDIT = (
    "SensorLab, Jožef Stefan Institute © 2019. Gale et al., Automatic Detection of "
    "Wireless Transmissions, IEEE Access 2020. https://log-a-tec.eu/datasets.html "
    "Derived windows, consensus labels and time splits. CC BY-NC-SA 4.0 "
    "https://creativecommons.org/licenses/by-nc-sa/4.0/"
)


def load_source(public, clips):
    directory = public / CAPTURE.session_id
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    session, quality = manifest["session"], manifest["quality"]
    path = directory / "windows.jsonl"
    if not (
        session["session_id"] == CAPTURE.session_id
        and session["source"] == "REAL"
        and session["raw_sha256"] == CAPTURE.sha256
        and session["raw_uri"] == CAPTURE.url
        and session["started_at"] == quality["origin"] == "2000-01-09T00:00:00.000Z"
        and quality["accepted"] == 80231
        and quality["windows_sha256"] == digest(path)
    ):
        raise ValueError("Expected the intact C public LOG-a-TEC v1 replay")
    origin = datetime.fromisoformat(quality["origin"])
    reviewed = {
        s: clip for clip in clips for s in range((clip[0] + US - 1) // US, clip[1] // US - 1)
    }
    rows = {}
    previous = -1
    count = 0
    with path.open(encoding="utf-8") as stream:
        for count, line in enumerate(stream, 1):
            row = json.loads(line)
            s = int(row["sample_id"].rsplit("-", 1)[1])
            if not (
                previous < s < CAPTURE.seconds - 1
                and row["sample_id"] == f"{CAPTURE.session_id}-{s:05}"
                and row["timestamp"] == timestamp(origin, s)
                and row["sensor_id"] == CAPTURE.sensor_id
                and row["window_seconds"] == 2
                and row["collection"]["session_id"] == CAPTURE.session_id
                and row["collection"]["phase"] == "LIVE"
                and row["collection"]["ground_truth"] == "UNKNOWN"
            ):
                raise ValueError(f"Invalid replay row {row['sample_id']}")
            previous = s
            if s in reviewed:
                rows[s] = row
    if count != quality["accepted"]:
        raise ValueError("Replay count mismatch")
    return manifest, rows, reviewed


def role(clip, truth, mixed):
    # A tunes only on normal records. Keep the entire review out of the background
    # pool if it also supplies any positive example to candidate selection.
    if truth == "UNKNOWN":
        return "excluded"
    start, end = clip
    if any(start < hour * 3600 * US <= end for hour in (3, 10, 20)):
        return "crosses_split"
    hour = start // (3600 * US)
    if hour >= 20:
        return "test"
    if hour >= 10 or (hour >= 3 and truth == "ANOMALY"):
        return "validation"
    if mixed:
        return "held_back"
    return "baseline" if hour < 3 else "tune"


def label(rows, reviewed, clips):
    decisions = {s: classify(reviewed[s], clips[reviewed[s]], s) for s in rows}
    mixed = {reviewed[s] for s, (truth, _, _) in decisions.items() if truth == "ANOMALY"}
    selected, evidence = {}, []
    for s, row in rows.items():
        clip = reviewed[s]
        truth, reason, refs = decisions[s]
        group = role(clip, truth, clip in mixed)
        evidence.append(
            {
                "original_id": row["sample_id"],
                "start_s": s,
                "review_start_us": clip[0],
                "review_end_us": clip[1],
                "ground_truth": truth,
                "reason": reason,
                "references": refs,
                "role": group,
            }
        )
        if group in {"excluded", "held_back", "crosses_split"}:
            continue
        phase = "BASELINE_PRE_EXAM" if group == "baseline" else "VALIDATION_NORMAL"
        if truth == "ANOMALY":
            phase = "INJECTED_ANOMALY"
        selected[s] = {
            **row,
            "sample_id": f"{POLICY}-{s:05}",
            "collection": {
                "session_id": f"{POLICY}-{group}",
                "phase": phase,
                "ground_truth": truth,
                "scenario": SCENARIO,
            },
        }
    for a, b in pairwise(selected):
        left, right = selected[a]["collection"], selected[b]["collection"]
        if b < a + 2 and left != right:
            raise ValueError(f"Overlapping roles or opposing labels at {a}, {b}")
    return selected, evidence


def write_context(public, out, evidence, selected):
    """Blind replay. Include real history for A’s LSTM and repeated-burst rule."""
    from rfhackertone.model.dataset import load_jsonl

    by_second = {}
    for r in evidence:
        group = r["role"]
        if group not in {"validation", "test"}:
            continue
        first = (r["review_start_us"] + US - 1) // US
        stop = r["review_end_us"] // US - 1
        for s in range(first - HISTORY_SECONDS, stop):
            if by_second.setdefault(s, group) != group:
                raise ValueError("Context crosses the validation/test boundary")
    data = {"validation": [], "test": []}
    with (public / CAPTURE.session_id / "windows.jsonl").open(encoding="utf-8") as source:
        for line in source:
            row = json.loads(line)
            s = int(row["sample_id"].rsplit("-", 1)[1])
            if s not in by_second:
                continue
            group = by_second[s]
            if s in selected and selected[s]["collection"]["session_id"] != f"{POLICY}-{group}":
                raise ValueError("Context includes a different split")
            row["sample_id"] = f"{POLICY}-{s:05}"
            row["collection"]["session_id"] = f"{POLICY}-{group}-context"
            data[group].append(encode(row))
    result = {}
    for group, lines in data.items():
        path = out / f"{group}-context.jsonl"
        path.write_text("\n".join(lines) + "\n", encoding="utf-8")
        replay = load_jsonl(path)
        ids = {r.sample_id for r in replay if r.ground_truth == "UNKNOWN" and r.phase == "LIVE"}
        expected = {
            r["sample_id"]
            for r in selected.values()
            if r["collection"]["session_id"] == f"{POLICY}-{group}"
        }
        if len(ids) != len(replay) or not expected <= ids:
            raise ValueError(f"Invalid blind replay for {group}")
        result[group] = {"rows": len(ids), "scored_labels": len(expected), "sha256": digest(path)}
    return result


def write_split(store, out, name, roles, rows):
    from rf_backend.training import Exporter
    from rfhackertone.model.dataset import load_jsonl, parse_record

    sessions = [f"{POLICY}-{group}" for group in roles]
    expected = [parse_record(r) for r in rows.values() if r["collection"]["session_id"] in sessions]
    if {r.ground_truth for r in expected} != {"NORMAL", "ANOMALY"}:
        raise ValueError(f"Both classes are required in {name}")
    dataset = store.create_dataset(
        {
            "name": f"logatec-persistent-{name}",
            "created_by": "C",
            "description": f"{SCENARIO}. {CREDIT}",
            "filters": {
                "session_ids": sessions,
                "sources": ["REAL"],
                "ground_truths": ["NORMAL", "ANOMALY"],
            },
        }
    )["dataset"]
    path = out / f"{name}.jsonl"
    part = path.with_suffix(".part")
    exporter = Exporter(dataset)
    with part.open("wb") as stream:
        while page := exporter.next(store):
            stream.write(page)
    if (
        digest(part) != dataset["sha256"]
        or load_jsonl(part) != expected
        or dataset["summary"]["by_source"] != {"REAL": len(expected)}
    ):
        raise ValueError(f"B export differs from the selected C rows for {name}")
    part.replace(path)
    return {
        k: dataset[k] for k in ("name", "version", "sha256", "sample_count", "filters", "summary")
    }


def package(out):
    # Fixed timestamps and file order keep the small handoff independent of SQLite state.
    with ZipFile(out / "logatec-v1.zip", "w") as archive:
        for name in (
            "manifest.json",
            "labels.csv",
            "dev.jsonl",
            "test.jsonl",
            "validation-context.jsonl",
            "test-context.jsonl",
        ):
            archive.writestr(ZipInfo(name), (out / name).read_bytes(), compress_type=ZIP_DEFLATED)


def build(raw, public, out):
    from rf_backend.training import TrainingStore, verify

    clips = reviews(raw)
    manifest, rows, reviewed = load_source(public, clips)
    selected, evidence = label(rows, reviewed, clips)
    out.mkdir(parents=True, exist_ok=True)
    db = str(out / "logatec-proxy.sqlite3")
    config = {
        **manifest["session"]["config"],
        "proxy": POLICY,
        "cutoffs_db": CUTOFFS,
        "required_shared_seconds": MIN_SPAN // US,
        "min_bin_iou": 0.5,
        "min_window_overlap_s": MIN_COVERAGE // US,
        "parent": CAPTURE.session_id,
        "parent_sha256": manifest["quality"]["windows_sha256"],
    }
    with closing(TrainingStore(db, min_free_bytes=512 * 1024**2)) as store:
        if any(not s["session_id"].startswith(POLICY + "-") for s in store.sessions()):
            raise ValueError("Use a separate offline database for the RF proxy")
        for groups in SPLITS.values():
            for group in groups:
                sid = f"{POLICY}-{group}"
                batch = [r for r in selected.values() if r["collection"]["session_id"] == sid]
                if not batch:
                    raise ValueError(f"No windows for {group}")
                end = datetime.fromisoformat(batch[-1]["timestamp"]) + timedelta(seconds=2)
                store.put_session(
                    {
                        **manifest["session"],
                        "session_id": sid,
                        "display_name": sid,
                        "started_at": batch[0]["timestamp"],
                        "ended_at": timestamp(end, 0),
                        "note": f"{SCENARIO}. {CREDIT}",
                        "config": config,
                    }
                )
                store.put_sensor({**manifest["sensor"], "session_id": sid})
                result = store.ingest(batch)
                if result["rejected"] or result["accepted"] + result["duplicate"] != len(batch):
                    raise ValueError(f"Incomplete B import for {sid}: {result}")
                print(sid, result)
        files = {
            name: write_split(store, out, name, groups, selected) for name, groups in SPLITS.items()
        }
    verify(db)
    audit = out / "labels.csv"
    with audit.open("w", encoding="utf-8", newline="") as stream:
        writer = csv.DictWriter(stream, fieldnames=evidence[0], lineterminator="\n")
        writer.writeheader()
        writer.writerows(evidence)
    report = {
        "policy": POLICY,
        "task": SCENARIO,
        "credit": CREDIT,
        "source": CAPTURE.url,
        "raw_sha256": CAPTURE.sha256,
        "config": config,
        "reviewed_clips": len(clips),
        "valid_source_windows": manifest["quality"]["accepted"],
        "outside_full_reviews_unknown": manifest["quality"]["accepted"] - len(rows),
        "reviewed_windows_rejected_by_C": len(reviewed) - len(rows),
        "reviewed_labels": Counter(r["ground_truth"] for r in evidence),
        "roles": Counter(r["role"] for r in evidence),
        "labels_csv_sha256": digest(audit),
        "datasets": files,
        "context_history_seconds": HISTORY_SECONDS,
        "blind_context": write_context(public, out, evidence, selected),
    }
    (out / "manifest.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    package(out)
    print(report["reviewed_labels"], report["roles"])


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--raw", required=True, type=Path, help="C source cache with ws.zip")
    parser.add_argument("--public", required=True, type=Path, help="C public_rf build output")
    parser.add_argument("--out", required=True, type=Path, help="separate offline proxy directory")
    args = parser.parse_args()
    build(args.raw, args.public, args.out)
