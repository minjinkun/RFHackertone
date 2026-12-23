"""Verify B's versioned export against C's local files using A's real loader."""

import argparse
import json
from itertools import chain
from pathlib import Path

from rfhackertone.model.dataset import read_jsonl

from .sources import CAPTURES, digest


def local_lines(group, directory):
    for capture in group:
        folder = directory / capture.session_id
        manifest = json.loads((folder / "manifest.json").read_text(encoding="utf-8"))
        quality = manifest["quality"]
        path = folder / "windows.jsonl"
        if digest(path) != quality["windows_sha256"]:
            raise ValueError(f"Local checksum failed for {path}")
        with (folder / "excluded.jsonl").open() as excluded:
            skipped = {json.loads(line)["start_s"] for line in excluded}
        if len(skipped) + quality["accepted"] != capture.seconds - 1:
            raise ValueError(f"Missing windows in {folder}")
        expected = (i for i in range(capture.seconds - 1) if i not in skipped)
        with path.open(encoding="utf-8") as rows:
            for i, line in zip(expected, rows, strict=True):
                row = json.loads(line)
                if row["sample_id"] != f"{capture.session_id}-{i:05}":
                    raise ValueError(f"Wrong window sequence in {path}")
                yield line


def check(directory, dataset):
    metadata = json.loads(dataset.with_suffix(".json").read_text(encoding="utf-8"))
    if metadata["sha256"] != digest(dataset):
        raise ValueError(f"B checksum failed for {dataset}")
    ids = metadata["filters"]["session_ids"]
    group = [capture for capture in CAPTURES if capture.session_id in ids]
    if sorted(c.session_id for c in group) != sorted(ids) or not group:
        raise ValueError(f"Unknown sessions in {dataset}")
    original = read_jsonl(local_lines(group, directory), "C", ordered=True)
    with dataset.open(encoding="utf-8") as src:
        exported = read_jsonl(src, str(dataset), ordered=True)
        count = 0
        for left, right in zip(original, exported, strict=True):
            if left != right or right.phase != "LIVE" or right.ground_truth != "UNKNOWN":
                raise ValueError(f"Record or label mismatch at {left.sample_id}")
            count += 1
    if metadata["summary"]["by_source"] != {"REAL": count} or count != metadata["sample_count"]:
        raise ValueError(f"Source or count mismatch in {dataset}")
    print(dataset.name, count, "OK")
    return ids


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("out", type=Path)
    args = parser.parse_args()
    exports = sorted(args.out.glob("public-*-replay-v*.jsonl"))
    sessions = set(chain.from_iterable(check(args.out, path) for path in exports))
    if not sessions:
        parser.error("no B exports found")
