"""Version and verify labeled C data in an isolated B store."""

from contextlib import closing
from datetime import datetime, timedelta
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from ..public_rf.features import timestamp
from ..public_rf.sources import digest

SCENARIO = "LOG-a-TEC sustained RF proxy / natural traffic / no injection or exam"
SPLITS = {"dev": ("baseline", "tune", "validation"), "test": ("test",)}
CREDIT = (
    "SensorLab, Jožef Stefan Institute © 2019. Gale et al., Automatic Detection of "
    "Wireless Transmissions, IEEE Access 2020. https://log-a-tec.eu/datasets.html "
    "Derived windows, consensus labels and time splits. CC BY-NC-SA 4.0 "
    "https://creativecommons.org/licenses/by-nc-sa/4.0/"
)


def write_split(store, out, name, roles, rows, policy, dataset_prefix):
    from rf_backend.training import Exporter
    from rfhackertone.model.dataset import load_jsonl, parse_record

    sessions = [f"{policy}-{group}" for group in roles]
    expected = [parse_record(r) for r in rows.values() if r["collection"]["session_id"] in sessions]
    if {r.ground_truth for r in expected} != {"NORMAL", "ANOMALY"}:
        raise ValueError(f"Both classes are required in {name}")
    dataset = store.create_dataset(
        {
            "name": f"{dataset_prefix}-{name}",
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


def package(out, filename="logatec-v1.zip"):
    # Fixed timestamps and file order keep the small handoff independent of SQLite state.
    with ZipFile(out / filename, "w") as archive:
        for name in (
            "manifest.json",
            "labels.csv",
            "dev.jsonl",
            "test.jsonl",
            "validation-context.jsonl",
            "test-context.jsonl",
        ):
            archive.writestr(ZipInfo(name), (out / name).read_bytes(), compress_type=ZIP_DEFLATED)


def publish(db, out, manifest, config, selected, policy, dataset_prefix):
    from rf_backend.training import TrainingStore, verify

    with closing(TrainingStore(db, min_free_bytes=512 * 1024**2)) as store:
        if any(not s["session_id"].startswith(policy + "-") for s in store.sessions()):
            raise ValueError("Use a separate offline database for the RF proxy")
        for groups in SPLITS.values():
            for group in groups:
                sid = f"{policy}-{group}"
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
            name: write_split(store, out, name, groups, selected, policy, dataset_prefix)
            for name, groups in SPLITS.items()
        }
    verify(db)
    return files
