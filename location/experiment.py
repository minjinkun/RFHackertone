"""고정 HackRF 한 대로 시험장 안팎을 비교한다. 옵션 없이 실행하면 계획만 표시한다."""

import argparse
import csv
import json
import shutil
import subprocess
import sys
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
from zipfile import BadZipFile, ZipFile

ROOT = Path(__file__).resolve().parents[1]
COLLECTOR = ROOT / "model/hackrf_spectrum/collector"
PLAN = (
    ("door-in", "INSIDE", "출입문 바로 안쪽"),
    ("door-out", "OUTSIDE", "같은 출입문 바로 밖 복도"),
    ("wall-out", "OUTSIDE", "교실 구석과 맞닿은 벽의 복도 쪽"),
    ("wall-in", "INSIDE", "같은 벽 안쪽의 교실 구석"),
)
# The manually recorded four-stop round used these zone names. Scoring labels only.
MANUAL_ZONES = {
    "p1-front-door-in": "door-in",
    "p2-front-door-out": "door-out",
    "p3-rear-wall-out": "wall-out",
    "p4-rear-wall-in": "wall-in",
}


def incoming(folder: Path, zone: str, finished: Event):
    """Tail only complete rows flushed by v2. Read once more after the collector exits."""
    pattern = f"hackrf_*_{zone}_2.4g_active_hotspot/spectrum.jsonl"
    offset = 0
    while True:
        final = finished.is_set()
        for path in folder.glob(pattern):
            with path.open("rb") as stream:
                stream.seek(offset)
                while (line := stream.readline()).endswith(b"\n"):
                    offset = stream.tell()
                    yield json.loads(line)
        if final:
            return
        finished.wait(0.25)


def display_alerts(folder: Path, zone: str, finished: Event):
    try:
        from location.replay import alerts
    except ModuleNotFoundError as exc:
        print(f"{exc.name} 모듈이 없어 이번에는 수집만 합니다.")
        return
    for window, side in alerts(incoming(folder, zone, finished)):
        print(f"[경고] {zone} 구간 {window} → {side}", flush=True)


def collect(output: Path):
    """Use the original v2 CLI, including its OFF and ON prompts and gain defaults."""
    sweep = shutil.which("hackrf_sweep")
    if not sweep:
        raise FileNotFoundError(
            "PATH에서 hackrf_sweep을 찾을 수 없습니다. HackRF 도구를 설치하세요."
        )
    output.mkdir(parents=True, exist_ok=False)
    print(f"실험 저장 폴더 → {output}")
    # The v2 CLI resolves both bin/hackrf_sweep.exe and sessions/ relative to its own file.
    with TemporaryDirectory() as tmp, ThreadPoolExecutor(max_workers=1) as observer:
        work = Path(tmp)
        shutil.copyfile(COLLECTOR / "measure_hackrf.py", work / "measure_hackrf.py")
        (work / "bin").mkdir()
        (work / "bin/hackrf_sweep.exe").symlink_to(Path(sweep).absolute())
        (work / "sessions").symlink_to(output.resolve(), target_is_directory=True)
        for index, (key, side, place) in enumerate(PLAN, 1):
            zone = f"{output.name}_{key}"
            print(
                f"\n[{index}/{len(PLAN)}] {place} ({side})에 두 기기를 함께 놓으세요.", flush=True
            )
            command = [
                sys.executable,
                "-u",
                "measure_hackrf.py",
                "--band",
                "2.4g",
                "--scenario",
                "active_hotspot",
                "--zone",
                zone,
                "--location",
                side,
                "--note",
                place,
            ]
            finished = Event()
            preview = observer.submit(display_alerts, output, zone, finished)
            try:
                subprocess.run(command, cwd=work, check=True)
            finally:
                finished.set()
            preview.result()


def _archives(source: Path):
    if source.is_file():
        with ZipFile(source) as outer:
            entries = [i for i in outer.infolist() if i.filename.lower().endswith(".zip")]
            if len(entries) != len(PLAN):
                raise ValueError("실험 ZIP 4개를 포함한 압축 파일이 필요합니다.")
            for entry in entries:
                yield entry.filename, BytesIO(outer.read(entry))
    else:
        for path in sorted(source.glob("*.zip")):
            yield path.name, path


def load_round(source: Path):
    """Validate a round stored as individual ZIPs or a single ZIP containing them."""
    from location.replay import spectra

    results = {}
    rounds = set()
    sessions = set()
    expected = {key: side for key, side, _ in PLAN}
    for name, path in _archives(source):
        if name.endswith(".partial.zip"):
            raise ValueError(f"중단된 세션은 사용할 수 없습니다. {name}")
        rows = spectra(path)
        with ZipFile(path) as archive:
            meta = json.loads(archive.read("manifest.json").decode("utf-8-sig"))
        env = meta["environment"]
        run, _, key = env["zone_id"].rpartition("_")
        if env["zone_id"] in MANUAL_ZONES:
            run, key = "manual", MANUAL_ZONES[env["zone_id"]]
        side = meta["target_location"]
        sid = meta["session_id"]
        spec = meta["spectrum"]
        if (
            meta["completed"] is not True
            or not run
            or key in results
            or key not in expected
            or expected[key] != side
            or sid in sessions
            or any(r["session_id"] != sid or r["zone_id"] != env["zone_id"] for r in rows)
            or env["band_preset"] != "2.4g"
            or env["scenario"] != "active_hotspot"
            or (spec["lna_db"], spec["vga_db"], spec["amp_enabled"]) != (24, 24, False)
            or [r["window_id"] for r in rows] != list(range(18))
            or [r["phase"] for r in rows] != ["HOTSPOT_OFF"] * 12 + ["HOTSPOT_ON"] * 6
        ):
            raise ValueError(f"실험 조건, 위치 라벨 또는 중복 기록을 확인하세요. {name}")
        sessions.add(sid)
        rounds.add(run)
        results[key] = (side, rows)
    if len(rounds) != 1 or results.keys() != expected.keys():
        raise ValueError("같은 실험에서 완료한 안쪽 2개와 바깥쪽 2개의 ZIP이 필요합니다.")
    return {key: results[key] for key in expected}


def score(folder: Path):
    """Replay the frozen classifier. Use location.benchmark for out-of-fold evaluation."""
    from location.replay import alerts

    results = []
    for key, (side, rows) in load_round(folder).items():
        predictions = dict(alerts(rows))
        active = [predictions.get(r["window_id"]) for r in rows if r["phase"] == "HOTSPOT_ON"]
        results.append(
            {
                "zone": key,
                "target": side,
                "inside": active.count("INSIDE"),
                "outside": active.count("OUTSIDE"),
                "no_alert": active.count(None),
                "off_alerts": sum(
                    r["phase"] == "HOTSPOT_OFF" and r["window_id"] in predictions for r in rows
                ),
            }
        )
    return results


def output_dir(source: Path) -> Path:
    if source.is_dir():
        return source
    return ROOT / "artifacts/location" / source.stem


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--collect", action="store_true", help="기존 수집기로 4회 측정")
    mode.add_argument("--score", type=Path, help="완료된 폴더 또는 묶음 ZIP을 고정 모델로 재생")
    mode.add_argument("--benchmark", type=Path, help="앞문과 뒤쪽 벽을 번갈아 제외하고 모델 비교")
    args = parser.parse_args()
    if args.benchmark:
        try:
            from location.benchmark import benchmark
        except ModuleNotFoundError as exc:
            raise SystemExit(
                f"{exc.name} 모듈이 없습니다. 프로젝트 가상환경의 Python을 사용하세요."
            ) from exc

        benchmark(args.benchmark, output_dir(args.benchmark))
        return
    folder = args.score
    if folder is None:
        print("HackRF와 안테나, 문 상태는 고정하세요. 같은 핫스팟과 연결 기기만 옮깁니다.")
        print("매회 2.4 GHz 핫스팟 OFF 120초 → ON 후 같은 파일 전송 60초. 총 측정 12분.")
        for i, (_, side, place) in enumerate(PLAN, 1):
            print(f"  {i}. {place} ({side})")
        if not args.collect:
            return
        folder = ROOT / "artifacts/location" / datetime.now().strftime("room-%Y%m%d-%H%M%S")
        collect(folder)
    try:
        records = score(folder)
    except ModuleNotFoundError as exc:
        raise SystemExit(
            f'{exc.name} 모듈이 없습니다. 프로젝트 환경에서 --score "{folder}"로 평가하세요.'
        ) from exc
    report = output_dir(folder) / "summary.csv"
    report.parent.mkdir(parents=True, exist_ok=True)
    print("고정 모델 재생 결과입니다. 학습에 쓴 자료의 검증은 --benchmark를 사용하세요.")
    with report.open("w", newline="", encoding="utf-8-sig") as stream:
        writer = csv.DictWriter(stream, fieldnames=records[0])
        writer.writeheader()
        writer.writerows(records)
    for row in records:
        print(
            "{zone} ({target})  내부 {inside}  외부 {outside}  미탐지 {no_alert}  배경 경고 {off_alerts}".format(
                **row
            )
        )
    print(f"결과 → {report}")


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, subprocess.CalledProcessError):
        sys.exit("실험 중단. 이미 완료된 ZIP은 보관합니다.")
    except (OSError, BadZipFile, ValueError, KeyError) as exc:
        sys.exit(f"실험 확인 필요 → {exc}")
