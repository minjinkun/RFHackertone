"""Pinned, measured power matrices. Never concatenate independent captures."""

import csv
import hashlib
import json
from dataclasses import dataclass
from datetime import datetime
from io import TextIOWrapper
from itertools import groupby
from pathlib import Path
from urllib.parse import quote
from urllib.request import urlopen
from zipfile import ZipFile

import numpy as np

WSS = (
    "https://raw.githubusercontent.com/ttwang-szu/"
    "Wireless-Signal-Strength-on-2.4GHz-WSS24-dataset/"
    "e455cf1711ad8da036b7a75729a505cfe8dff586/"
)
NIST = "https://data.nist.gov/od/ds/ark:/88434/mds2-2413/SingleUE/"


@dataclass(frozen=True)
class Capture:
    dataset: str
    name: str
    filename: str
    url: str
    sha256: str
    hardware: str
    location: str
    band: tuple[str, float, float]
    bins: int
    rate: int
    seconds: int
    info: dict

    @property
    def session_id(self):
        return f"public-{self.dataset}-{self.name.lower()}-v1"

    @property
    def sensor_id(self):
        # Do not combine devices at different WSS24 sites for baseline training.
        return f"wss24-{self.name.lower()}" if self.dataset == "wss24" else self.dataset


def wss24(site, digest):
    filename = "laboratory small batch.csv" if site == "laboratory" else site + " Small batch.csv"
    return Capture(
        "wss24",
        site,
        site + ".csv",
        WSS + quote(filename),
        digest,
        "Ellisys BV1",
        "Shenzhen University lab" if site == "laboratory" else "Shenzhen Baoan T3 " + site,
        ("wss24-2g", 2401, 2483),
        79,
        10_000,
        15,
        {
            "axis": "Published band envelope. CSV columns 0..78 only, exact centers unspecified.",
            "bin_hz": 1_000_000,
            "original_first_second": 0.0000265,
        },
    )


def nist(name, rate_kbps, digest):
    return Capture(
        "nist-lte",
        name,
        name + ".zip",
        NIST + name + ".zip",
        digest,
        "Langley Research Antenna System",
        "NASA Langley",
        ("aws1-ul", 1727, 1763),
        2400,
        15_000,
        2,
        {
            "axis": "36 MHz acquisition span within the published 3072-bin periodogram",
            "bin_hz": 15_000,
            "center_hz": 1_745_000_000,
            "uplink_kbps": rate_kbps,
            "member": name + "_periodogram.csv",
            "capture_date": "2019-09-11",
        },
    )


CAPTURES = (
    wss24("laboratory", "864aeff2ec5349ee170a67455df8a37efe21207bfa61505360627a7ecb8fd0cf"),
    wss24("B", "33716834106c9b5490e4eb09198622be810a6cfd1cdf2c936caee396a9687c4f"),
    wss24("D", "abdeae03c547aa62b054004bad51410bf27ec8e37fb62576163d569b32a86233"),
    wss24("E", "6204499d93069197df1c0fb3009740dc0f416ce9978f74b62a60299f225bf511"),
    wss24("G", "d549e59ec5efc2a07ff40834b797c3a0db05c791c82fde9674513498ec8ea715"),
    wss24("LOUNGE", "cf445f86570fc5104363fe1c5c5d11f15c95cb99fd35c3f8a9359eef4d66a95d"),
    nist("S100a", 100, "20b61851c0d08caa1ef8ec0a92ef54a1304d3ec3734c0839695070d3d8107356"),
    nist(
        "S20000a",
        20000,
        "507a1fa22844a2982732433455f3a72d101cb1125107c16e1739e1fdc38fec4a",
    ),
    Capture(
        "logatec",
        "20170606",
        "ws.zip",
        "https://log-a-tec.eu/dataset-files/ws_traffic_20170606.zip",
        "da128bb9c716ec77a68b19b09d3c7f855f247d4185b682e06c32094cf01291bb",
        "SensorLab spectrum sensor",
        "European rooftop",
        ("srd-868", 863, 870),
        1024,
        5,
        86400,
        {
            "axis": "Nominal SRD band only. Measured 192 kHz subset, center unspecified.",
            "span_hz": 192000,
            "member": "ws_traffic_20170606.json",
            "capture_date": "2017-06-06",
            "original_timezone": None,
        },
    ),
)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def raw_file(capture: Capture, folder: Path, fetch: bool):
    path = folder / capture.filename
    if not path.is_file() and fetch:
        folder.mkdir(parents=True, exist_ok=True)
        part = path.with_suffix(path.suffix + ".part")
        with urlopen(capture.url, timeout=90) as response, part.open("wb") as out:
            while chunk := response.read(1024 * 1024):
                out.write(chunk)
        if digest(part) != capture.sha256:
            raise ValueError(f"{part}: download SHA-256 mismatch")
        part.replace(path)
    elif digest(path) != capture.sha256:
        raise ValueError(f"{path}: SHA-256 mismatch")
    return path


def second_blocks(capture, path):
    """Yield (second index, exact offsets within second, dBm matrix) in file order."""
    if capture.dataset == "wss24":
        with path.open("rb") as stream:
            if next(stream).decode().strip().split(",") != [
                "Time",
                *map(str, range(79)),
            ]:
                raise ValueError("Unexpected WSS24 columns")
            yield from regular_blocks(stream, capture, slice(1, None))
    elif capture.dataset == "nist-lte":
        with ZipFile(path) as archive:
            with archive.open(capture.name + "_configuration.csv") as meta:
                row = next(csv.DictReader(TextIOWrapper(meta, newline="")))
                expected = {
                    "Frequency Center": 1745e6,
                    "Frequency Span": 36e6,
                    "Total Time (s)": 2,
                    "Bit Rate": capture.info["uplink_kbps"],
                }
                if any(float(row[k]) != v for k, v in expected.items()):
                    raise ValueError("Unexpected NIST capture configuration")
                if row["Capture Date"] != capture.info["capture_date"]:
                    raise ValueError("Unexpected NIST capture date")
            with archive.open(capture.info["member"]) as stream:
                centers = np.array(next(stream).strip().split(b",")[1:], dtype=float)
                if not np.array_equal(centers, (np.arange(3072) - 1535.5) * 15000):
                    raise ValueError("Unexpected periodogram frequency axis")
                # Exclude the receiver's outer bins beyond its documented 36 MHz span.
                yield from regular_blocks(stream, capture, slice(337, 2737))
    else:
        with ZipFile(path) as archive, archive.open(capture.info["member"]) as stream:
            yield from logatec_blocks(stream, capture)


def regular_blocks(stream, capture, columns):
    expected = np.arange(capture.rate) / capture.rate
    offset = capture.info.get("original_first_second", 0)
    for second in range(capture.seconds):
        # Keep the source time column at double precision.
        rows = np.loadtxt(stream, delimiter=",", max_rows=capture.rate, ndmin=2)
        if len(rows) != capture.rate or not np.allclose(
            rows[:, 0] - offset - second, expected, rtol=0, atol=1e-8
        ):
            raise ValueError(f"Unexpected cadence at {second}s")
        yield (
            second,
            rows[:, 0].copy() - offset - second,
            rows[:, columns].astype(np.float32),
        )
    if stream.read(1):
        raise ValueError("Extra samples at end of capture")


def logatec_blocks(stream, capture):
    origin = datetime.fromisoformat(capture.info["capture_date"])

    def readings():
        previous = -1
        for line in stream:
            data = json.loads(line)
            t = (datetime.fromisoformat(data["Time"]) - origin).total_seconds()
            if not (previous < t < capture.seconds and t >= 0):
                raise ValueError(f"Invalid timestamp {data['Time']}")
            previous = t
            yield t, data["Measurements"]

    for second, group in groupby(readings(), key=lambda x: int(x[0])):
        times, cells = zip(*group)
        yield second, np.asarray(times) - second, np.asarray(cells, dtype=np.float32)
