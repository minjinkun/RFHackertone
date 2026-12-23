"""Summarize label coverage in independent studies. No trace or user-level exports."""

import argparse
import csv
import hashlib
import json
from collections import Counter
from pathlib import Path
from zipfile import ZipFile

RAN_SHA = "4cc8498466eb7cb258412721ae94a2460f04a7da1235ac07e8e9cd20e15a76a7"
GENAI_MD5 = "0e481e6f0faa989c74e44d890657e04b"


def genai(path):
    with path.open("rb") as src:
        if hashlib.file_digest(src, "md5").hexdigest() != GENAI_MD5:
            raise ValueError("wrong archive")
    counts = Counter()
    with ZipFile(path) as data:
        for name in data.namelist():
            parts = name.split("/")
            if (
                len(parts) != 4
                or parts[1] not in {"generic", "controlled"}
                or not name.endswith(".json")
            ):
                continue
            app = parts[2].split("_")[0]
            if app in ("Chatgpt", "Copilot", "Gemini"):
                counts["ANOMALY" if app == "Chatgpt" else "NORMAL"] += 1
    return counts


def summarize(rows):
    apps = Counter()
    uplink = Counter()
    for row in rows:
        if row["mob_pattern"] != "static" or row["label"] not in (
            "Web Browsing",
            "youtube",
        ):
            continue
        rate = float(row["mac_ul_brate"])
        if not 0 <= rate < float("inf"):
            continue
        apps["ANOMALY" if row["label"] == "Web Browsing" else "NORMAL"] += 1
        uplink["ANOMALY" if rate > 0 else "NORMAL"] += 1
    return {
        "static_browsing_vs_video": apps,
        "static_positive_vs_zero_mac_ul_brate": uplink,
    }


def ran(path):
    with path.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != RAN_SHA:
            raise ValueError("unexpected RAN file")
    with path.open(newline="") as f:
        return summarize(csv.DictReader(f, delimiter=";"))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--genai", type=Path)
    parser.add_argument("--ran", type=Path)
    args = parser.parse_args()
    if args.genai:
        print(json.dumps({"chatgpt_vs_other_genai_files": genai(args.genai)}))
    if args.ran:
        print(json.dumps(ran(args.ran)))
