"""Publish only the redistributable CC BY measurement derivatives and attribution."""

import argparse
import csv
import io
from pathlib import Path
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

import numpy as np

from .check_bundle import verify

NOTICE = """Indoor RF reference labels, v1
Derived under https://creativecommons.org/licenses/by/4.0/
No endorsement by the source authors. These are not attendance or cheating labels.

jaen.csv
José Luis López Ruiz and Macarena Espinilla, UJALoc-BLE-NLOS.
https://doi.org/10.5281/zenodo.19076975
Room assignments manually read from plane.pdf. Excluded ambiguous points. ANOMALY means same room, NORMAL means other room.
Replaced transmitter addresses with published numbers and timestamps with relative seconds.
For each beacon the fields are median dBm, count, IQR dB and peak dBm over 2 and 8 seconds.
The 2 s windows advance 1 s. Only windows with a measurement are included.

uex-registry.csv
Fernando J. Aranda et al., Multi-slot BLE raw database for accurate positioning
in mixed indoor/outdoor environments. https://doi.org/10.5281/zenodo.3927588
Aggregated valid received records per deployment, beacon and slot.
Policy for the lookup experiment only: enroll 1 through 29 and reserve 30 as control.
These are dataset aliases, not school identifiers or raw frame parsing results.
"""


def package(bundle, target):
    verify(bundle)
    output = io.StringIO()
    writer = csv.writer(output, lineterminator="\n")
    writer.writerow(["deployment", "beacon", "slot", "policy", "observations"])
    for i in (1, 2, 3):
        with np.load(bundle / f"uex-{i}.npz") as data:
            code = data["code"]
            pairs, counts = np.unique(code[:, 3:5], axis=0, return_counts=True)
            for (beacon, slot), n in zip(pairs, counts, strict=True):
                writer.writerow(
                    [i, beacon, slot, "CONTROL" if beacon == 30 else "EXEMPT", n]
                )
    with ZipFile(target, "w") as archive:
        for name, value in [
            ("NOTICE.txt", NOTICE.encode()),
            ("uex-registry.csv", output.getvalue().encode()),
            ("jaen.csv", (bundle / "jaen.csv").read_bytes()),
        ]:
            archive.writestr(ZipInfo(name), value, compress_type=ZIP_DEFLATED)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("bundle", type=Path)
    parser.add_argument("target", type=Path)
    args = parser.parse_args()
    package(args.bundle, args.target)
