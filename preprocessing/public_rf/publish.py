"""Idempotent local import into B. Raw RF files never leave the cache."""

import json
import os
import time
from collections import Counter
from itertools import groupby

import httpx

from .sources import digest


def batches(lines):
    batch = bytearray()
    size = 0
    for line in lines:
        if len(line) > 8 * 1024**2:
            raise ValueError("One row exceeds B's 8 MiB limit")
        if size == 5000 or len(batch) + len(line) > 8 * 1024**2:
            yield bytes(batch), size
            batch.clear()
            size = 0
        batch.extend(line)
        size += 1
    if size:
        yield bytes(batch), size


def request(client, method, path, **kwargs):
    for attempt in range(3):
        try:
            response = client.request(method, path, **kwargs)
        except httpx.TransportError:
            if attempt == 2:
                raise
        else:
            if (
                response.status_code != 503
                or attempt == 2
                or response.json()["error"]["code"] not in {"TRAINING_BUSY", "TRAINING_UNAVAILABLE"}
            ):
                if response.is_error:
                    raise RuntimeError(
                        f"B {path} HTTP {response.status_code}: {response.text[:500]}"
                    )
                return response
        time.sleep(2**attempt)


def require_binary(lines):
    count = 0
    for line in lines:
        if json.loads(line)["collection"].get("ground_truth") not in ("NORMAL", "ANOMALY"):
            raise ValueError("Unreviewed data cannot enter B")
        count += 1
    if not count:
        raise ValueError("No labeled windows")


def upload(client, capture, out):
    directory = out / capture.session_id
    manifest = json.loads((directory / "manifest.json").read_text(encoding="utf-8"))
    session, sensor = manifest["session"], manifest["sensor"]
    path = directory / "windows.jsonl"
    quality = manifest["quality"]
    if not path.exists():
        raise ValueError("No reviewed windows. Build preprocessing.ground_truth for B.")
    if not (
        session["session_id"] == sensor["session_id"] == capture.session_id
        and sensor["sensor_id"] == capture.sensor_id
        and session["source"] == "REAL"
        and session["raw_sha256"] == capture.sha256
        and session["raw_uri"] == capture.url
        and digest(path) == quality["windows_sha256"]
    ):
        raise ValueError(f"{directory}: source or file integrity check failed")
    with path.open(encoding="utf-8") as data:
        require_binary(data)
    request(client, "PUT", "sessions", json=session)
    request(client, "PUT", "sensors", json=sensor)
    counts = Counter(accepted=0, duplicate=0)
    with path.open("rb") as rows:
        for data, size in batches(rows):
            result = request(
                client,
                "POST",
                "windows",
                content=data,
                headers={"Content-Type": "application/x-ndjson"},
            ).json()
            if result["rejected"] or result["accepted"] + result["duplicate"] != size:
                (directory / "rejected.json").write_text(json.dumps(result, indent=2))
                raise ValueError(f"{capture.session_id}: batch incomplete, see rejected.json")
            for key in counts:
                counts[key] += result[key]
    if counts.total() != quality["accepted"]:
        raise ValueError(f"{capture.session_id}: row count mismatch")
    print(capture.session_id, dict(counts), flush=True)
    return counts.total()


def export(client, dataset, out):
    name, version = dataset["name"], dataset["version"]
    path = out / f"{name}-v{version}.jsonl"
    part = path.with_suffix(".part")
    with client.stream("GET", f"datasets/{name}/{version}/export") as response:
        response.raise_for_status()
        with part.open("wb") as stream:
            for chunk in response.iter_bytes():
                stream.write(chunk)
        if (
            response.headers["X-Dataset-SHA256"] != dataset["sha256"]
            or digest(part) != dataset["sha256"]
        ):
            raise ValueError(f"{part}: dataset SHA-256 mismatch")
    with part.open("rb") as stream:
        if sum(1 for _ in stream) != dataset["sample_count"]:
            raise ValueError(f"{part}: dataset row count mismatch")
    part.replace(path)
    path.with_suffix(".json").write_text(json.dumps(dataset, indent=2) + "\n", encoding="utf-8")
    print(path, dataset["sample_count"], dataset["sha256"], flush=True)


def publish(captures, out, port):
    token = os.environ.get("RF_INGEST_TOKEN")
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    with httpx.Client(
        base_url=f"http://127.0.0.1:{port}/internal/v1/training/",
        trust_env=False,
        headers=headers,
        timeout=90,
    ) as client:
        request(client, "GET", "health")
        for source, items in groupby(captures, key=lambda c: c.dataset):
            group = list(items)
            total = sum(upload(client, item, out) for item in group)
            spec = {
                "name": f"public-{source}-replay",
                "created_by": "C",
                "description": "Measured public RF for replay only. No classroom labels.",
                "filters": {
                    "session_ids": [c.session_id for c in group],
                    "sources": ["REAL"],
                    "ground_truths": ["NORMAL", "ANOMALY"],
                },
            }
            dataset = request(client, "POST", "datasets", json=spec).json()["dataset"]
            if dataset["sample_count"] != total:
                raise ValueError(
                    f"{source}: B exported a different selection; check labels and sessions"
                )
            export(client, dataset, out)
