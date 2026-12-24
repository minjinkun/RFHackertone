"""Standalone HackRF Pro spectrum collector for RFHackertone.

No raw IQ or packet payloads are saved. Outputs spectrum.jsonl + manifest.json
(compatible with existing measured-v1 spectrum.jsonl, plus p50/p95/std/occupancy
features so short beacons and Bluetooth bursts are not diluted by 10s averaging).
"""

from __future__ import annotations

import argparse
import atexit
import contextlib
import json
import math
import os
import queue
import secrets
import statistics
import subprocess
import threading
import time
import zipfile
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from pathlib import Path

ROOT = Path(__file__).resolve().parent
SWEEP = ROOT / "bin" / "hackrf_sweep.exe"
INFO = ROOT / "bin" / "hackrf_info.exe"

OFF_PHASE = "HOTSPOT_OFF"
ON_PHASE = "HOTSPOT_ON"


@dataclass(frozen=True)
class BandPreset:
    key: str
    label: str
    fstart: int
    fend: int
    bin_mhz: int
    sweeps_per_batch: int


BAND_PRESETS: dict[str, BandPreset] = {
    "1": BandPreset("2.4g", "2.4 GHz (2400~2484 MHz: Wi-Fi / 핫스팟 / 블루투스)", 2400, 2484, 1, 20),
    "2": BandPreset("5g", "5 GHz Wi-Fi (5150~5850 MHz: 5GHz 핫스팟)", 5150, 5850, 1, 8),
    "3": BandPreset("5g_nr", "5G NR n78 (3420~3700 MHz: 한국 5G 3.5GHz)", 3420, 3700, 1, 12),
    "4": BandPreset("lte_b3", "LTE Band 3 UL (1710~1785 MHz: 이동통신 업링크)", 1710, 1785, 1, 20),
    "5": BandPreset("uhf", "UHF 무전기 (400~470 MHz: 433/448MHz 사설 RF)", 400, 470, 1, 20),
    "6": BandPreset("wide", "광대역 전체 (400~5850 MHz, 5MHz 단위)", 400, 5850, 5, 4),
}

BAND_BY_NAME = {p.key: p for p in BAND_PRESETS.values()}

SCENARIO_PRESETS: dict[str, tuple[str, str]] = {
    "1": ("active_hotspot", "핫스팟 Active (다른 폰 연결 후 사진/웹 전송)"),
    "2": ("idle_hotspot", "핫스팟 Idle (켜놓기만 한 대기 상태)"),
    "3": ("bt_connected", "연결된 블루투스 (광고 OFF 상태에서 음성/음악 재생)"),
    "4": ("cellular_active", "LTE/5G 셀룰러 데이터 전송 (웹/사진 업로드)"),
    "5": ("uhf_radio", "UHF 무전기 송신"),
    "6": ("normal_only", "정상 환경만 수집 (이상 신호 없음, ON=0초)"),
}


def encode(obj: object) -> str:
    return json.dumps(obj, ensure_ascii=False, allow_nan=False)


def power_db(values: list[float]) -> float:
    return round(10.0 * math.log10(statistics.mean(10.0 ** (v / 10.0) for v in values)), 3)


def percentile(sorted_vals: list[float], p: float) -> float:
    if not sorted_vals:
        return float("nan")
    if len(sorted_vals) == 1:
        return round(sorted_vals[0], 3)
    idx = (len(sorted_vals) - 1) * p
    lo = int(math.floor(idx))
    hi = int(math.ceil(idx))
    if lo == hi:
        return round(sorted_vals[lo], 3)
    frac = idx - lo
    return round(sorted_vals[lo] * (1.0 - frac) + sorted_vals[hi] * frac, 3)


def freq_to_wifi_ch_label(mhz: int) -> str:
    if 2412 <= mhz <= 2472:
        ch = round((mhz - 2407) / 5)
        return f"2.4G ch{ch}"
    if 5180 <= mhz <= 5865:
        ch = round((mhz - 5000) / 5)
        return f"5G ch{ch}"
    return f"{mhz}MHz"


def parse_spectrum_line(
    line: str,
    bins: list[list[float]],
    fstart: int,
    n_bins: int,
    bin_mhz: int,
    step_hz: int,
) -> bool:
    if not line.strip():
        return False
    parts = line.split(",")
    if len(parts) < 7:
        return False
    first_hz = int(parts[2].strip())
    last_hz = int(parts[3].strip())
    step = float(parts[4].strip())
    values = parts[6:]
    if abs(step - step_hz) > 1.0 or (last_hz - first_hz) != len(values) * step_hz:
        raise ValueError(f"HackRF 주파수 구간 불일치: {first_hz}-{last_hz} step={step}")
    start_mhz = first_hz // 1_000_000
    added = False
    for k, raw_val in enumerate(values):
        cur_mhz = start_mhz + k * bin_mhz
        idx = (cur_mhz - fstart) // bin_mhz
        if 0 <= idx < n_bins:
            val = float(raw_val)
            if math.isfinite(val):
                bins[idx].append(val)
                added = True
    return added


def parse_spectrum(text: str, fstart: int, fend: int, bin_mhz: int) -> list[list[float]]:
    n_bins = (fend - fstart) // bin_mhz
    bins: list[list[float]] = [[] for _ in range(n_bins)]
    step_hz = bin_mhz * 1_000_000
    for line in text.splitlines():
        parse_spectrum_line(line, bins, fstart, n_bins, bin_mhz, step_hz)
    missing = [i for i, b in enumerate(bins) if not b]
    if missing:
        raise ValueError(f"HackRF 대역 일부가 비었어요 ({len(missing)}/{n_bins} 빈 누락).")
    return bins


def run_hackrf_info() -> str:
    if not INFO.is_file():
        return "(hackrf_info.exe 없음)"
    res = subprocess.run(
        [str(INFO)],
        check=False,
        capture_output=True,
        text=True,
        timeout=5,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    out = (res.stdout or "") + (res.stderr or "")
    if res.returncode != 0:
        raise RuntimeError(f"HackRF Pro를 찾지 못했습니다.\n{out.strip()}")
    return out.strip()


def run_sweep_batch(preset: BandPreset, lna_db: int, vga_db: int, amp: bool) -> list[list[float]]:
    cmd = [
        str(SWEEP),
        "-f",
        f"{preset.fstart}:{preset.fend}",
        "-w",
        str(preset.bin_mhz * 1_000_000),
        "-l",
        str(lna_db),
        "-g",
        str(vga_db),
        "-N",
        str(preset.sweeps_per_batch),
    ]
    if amp:
        cmd.extend(["-a", "1"])
    res = subprocess.run(
        cmd,
        check=False,
        capture_output=True,
        timeout=8,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    if res.returncode != 0:
        err = res.stderr.decode("utf-8", errors="replace").strip()
        raise RuntimeError(
            "HackRF 수신 실패. USB 연결과 다른 프로그램의 장치 점유를 확인하세요."
            + (f"\n{err}" if err else "")
        )
    return parse_spectrum(res.stdout.decode("ascii", errors="ignore"), preset.fstart, preset.fend, preset.bin_mhz)


def summarize_bins(bins: list[list[float]], preset: BandPreset, batches: int) -> dict[str, object]:
    mean_db = []
    peak_db = []
    p50_db = []
    p95_db = []
    std_db = []
    occ_6db = []
    for b in bins:
        sb = sorted(b)
        med = percentile(sb, 0.50)
        mean_db.append(power_db(b))
        peak_db.append(round(sb[-1], 3))
        p50_db.append(med)
        p95_db.append(percentile(sb, 0.95))
        std_db.append(round(statistics.pstdev(b), 3) if len(b) > 1 else 0.0)
        occ_6db.append(round(sum(1 for v in b if v >= med + 6.0) / len(b), 4))
    return {
        "batches": batches,
        "first_mhz": preset.fstart,
        "bin_width_mhz": preset.bin_mhz,
        "min_samples_per_bin": min(len(b) for b in bins),
        "mean_relative_db": mean_db,
        "peak_relative_db": peak_db,
        "p50_relative_db": p50_db,
        "p95_relative_db": p95_db,
        "std_relative_db": std_db,
        "occupancy_6db": occ_6db,
    }


def kill_stale_hackrf_sweep() -> None:
    """Terminate leftover hackrf_sweep.exe zombie processes on Windows before/after capture."""
    if os.name != "nt":
        return
    with contextlib.suppress(OSError, subprocess.SubprocessError):
        subprocess.run(
            ["taskkill", "/F", "/IM", "hackrf_sweep.exe"],
            check=False,
            capture_output=True,
            timeout=3,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )


_ACTIVE_SWEEP_PROCS: set[subprocess.Popen[bytes]] = set()


def _cleanup_active_sweeps() -> None:
    for proc in list(_ACTIVE_SWEEP_PROCS):
        with contextlib.suppress(Exception):
            if proc.poll() is None:
                proc.kill()
    _ACTIVE_SWEEP_PROCS.clear()


atexit.register(_cleanup_active_sweeps)


class SweepStream:
    """Keep a single hackrf_sweep process running across windows instead of respawning every second."""

    def __init__(self, preset: BandPreset, lna_db: int, vga_db: int, amp: bool) -> None:
        self.preset = preset
        self.lna_db = lna_db
        self.vga_db = vga_db
        self.amp = amp
        self._proc: subprocess.Popen[bytes] | None = None
        self._lines: queue.Queue[str | None] = queue.Queue()
        self._stderr: list[str] = []
        self._reader: threading.Thread | None = None
        self._closed = threading.Event()

    def __enter__(self) -> SweepStream:
        kill_stale_hackrf_sweep()
        cmd = [
            str(SWEEP),
            "-f",
            f"{self.preset.fstart}:{self.preset.fend}",
            "-w",
            str(self.preset.bin_mhz * 1_000_000),
            "-l",
            str(self.lna_db),
            "-g",
            str(self.vga_db),
        ]
        if self.amp:
            cmd.extend(["-a", "1"])
        self._proc = subprocess.Popen(
            cmd,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        _ACTIVE_SWEEP_PROCS.add(self._proc)
        assert self._proc.stdout is not None and self._proc.stderr is not None

        def _read_stdout(pipe: object) -> None:
            for raw in pipe:  # type: ignore[attr-defined]
                self._lines.put(raw.decode("ascii", errors="ignore"))
            self._lines.put(None)

        def _read_stderr(pipe: object) -> None:
            for raw in pipe:  # type: ignore[attr-defined]
                self._stderr.append(raw.decode("utf-8", errors="replace").strip())

        self._reader = threading.Thread(target=_read_stdout, args=(self._proc.stdout,), daemon=True)
        self._reader.start()
        threading.Thread(target=_read_stderr, args=(self._proc.stderr,), daemon=True).start()
        return self

    def close(self) -> None:
        self._closed.set()
        proc = self._proc
        self._proc = None
        if proc is None:
            return
        _ACTIVE_SWEEP_PROCS.discard(proc)
        with contextlib.suppress(Exception):
            if proc.poll() is None:
                proc.kill()
                proc.wait(timeout=2)
        with contextlib.suppress(Exception):
            self._lines.put_nowait(None)

    def __exit__(self, *_exc: object) -> None:
        self.close()

    def collect_until(self, end: float) -> dict[str, object]:
        n_bins = (self.preset.fend - self.preset.fstart) // self.preset.bin_mhz
        bins: list[list[float]] = [[] for _ in range(n_bins)]
        step_hz = self.preset.bin_mhz * 1_000_000
        lines_read = 0
        while not self._closed.is_set():
            remain = end - time.monotonic()
            if remain <= 0 and lines_read > 0 and all(bins):
                break
            timeout = max(0.05, min(remain, 0.25)) if remain > 0 else 1.0
            try:
                line = self._lines.get(timeout=timeout)
            except queue.Empty:
                if remain <= 0:
                    break
                continue
            if line is None:
                if self._closed.is_set():
                    break
                first_err = [ln for ln in self._stderr if ln and not ln.startswith(("Usage:", "[-", "-r ", "Output fields:", "date, time"))][:4]
                err = "\n".join(first_err or self._stderr[:4]).strip()
                raise RuntimeError(
                    "HackRF 스트림이 예기치 않게 종료되었습니다."
                    + (f"\n{err}" if err else "")
                )
            if parse_spectrum_line(line, bins, self.preset.fstart, n_bins, self.preset.bin_mhz, step_hz):
                lines_read += 1
        if self._closed.is_set():
            return {}
        missing = [i for i, b in enumerate(bins) if not b]
        if missing:
            raise ValueError(f"HackRF 대역 일부가 비었어요 ({len(missing)}/{n_bins} 빈 누락).")
        sweeps = min(len(b) for b in bins)
        batches = max(1, sweeps // max(1, self.preset.sweeps_per_batch))
        return summarize_bins(bins, self.preset, batches)


def acquire_window(
    preset: BandPreset,
    end: float,
    lna_db: int,
    vga_db: int,
    amp: bool,
    stream: SweepStream | None = None,
) -> dict[str, object]:
    if stream is not None:
        return stream.collect_until(end)
    n_bins = (preset.fend - preset.fstart) // preset.bin_mhz
    bins: list[list[float]] = [[] for _ in range(n_bins)]
    batches = 0
    while end - time.monotonic() >= 0.85 or batches == 0:
        start = time.monotonic()
        part = run_sweep_batch(preset, lna_db, vga_db, amp)
        if batches > 0 and time.monotonic() > end + 0.5:
            break
        for dest, src in zip(bins, part, strict=True):
            dest.extend(src)
        batches += 1
        remain = end - time.monotonic()
        if remain <= 0:
            break
        time.sleep(max(0.0, min(start + 1.0, end) - time.monotonic()))
    if batches == 0:
        raise RuntimeError("HackRF 측정 구간이 비었어요.")
    return summarize_bins(bins, preset, batches)


def archive_session(folder: Path, manifest: dict[str, object]) -> Path:
    (folder / "manifest.json").write_text(encode(manifest), encoding="utf-8")
    suffix = ".zip" if manifest["completed"] else ".partial.zip"
    path = folder.with_name(folder.name + suffix)
    with zipfile.ZipFile(path, "w", compression=zipfile.ZIP_DEFLATED) as zf:
        for name in ("spectrum.jsonl", "manifest.json"):
            zf.write(folder / name, name)
    return path


def describe_live_delta(
    band: dict[str, object],
    baseline_mean: list[float] | None,
    preset: BandPreset,
) -> str:
    cur_mean: list[float] = band["mean_relative_db"]  # type: ignore[assignment]
    cur_p95: list[float] = band["p95_relative_db"]  # type: ignore[assignment]
    cur_peak: list[float] = band["peak_relative_db"]  # type: ignore[assignment]
    avg_all = statistics.mean(cur_mean)
    max_pk = max(cur_peak)
    if baseline_mean is None:
        return f"전체평균 {avg_all:5.1f}dB | 최대피크 {max_pk:5.1f}dB"
    diffs = [c - b for c, b in zip(cur_mean, baseline_mean, strict=True)]
    top_idx = max(range(len(diffs)), key=lambda i: diffs[i])
    top_mhz = preset.fstart + top_idx * preset.bin_mhz
    top_diff = diffs[top_idx]
    top_p95_diff = cur_p95[top_idx] - baseline_mean[top_idx]
    label = freq_to_wifi_ch_label(top_mhz)
    return (
        f"최다상승 {label} ({top_mhz}MHz) {top_diff:+5.1f}dB "
        f"(p95 {top_p95_diff:+5.1f}dB | 최대피크 {max_pk:5.1f}dB)"
    )


def record_session(args: argparse.Namespace, preset: BandPreset) -> None:
    sid = datetime.now(UTC).strftime("%Y%m%dT%H%M%SZ") + "-" + secrets.token_hex(3)
    safe_zone = "".join(c if c.isalnum() or c in "-_" else "_" for c in args.zone)
    folder_name = f"hackrf_{sid}_{safe_zone}_{preset.key}_{args.scenario}"
    folder = ROOT / "sessions" / folder_name
    folder.mkdir(parents=True, exist_ok=False)

    manifest: dict[str, object] = {
        "session_id": sid,
        "format_version": "1.0",
        "data_source": "MEASURED",
        "collector": "hackrf-pro-standalone-v2",
        "completed": False,
        "environment": {
            "zone_id": args.zone,
            "band_preset": preset.key,
            "scenario": args.scenario,
            "note": args.note,
        },
        "target_location": args.location,
        "requested_seconds": {OFF_PHASE: args.off, ON_PHASE: args.on},
        "spectrum": {
            "receiver": "HackRF Pro",
            "unit": "relative_dB",
            "first_mhz": preset.fstart,
            "last_mhz": preset.fend,
            "bin_width_mhz": preset.bin_mhz,
            "lna_db": args.lna,
            "vga_db": args.vga,
            "amp_enabled": bool(args.amp),
            "mode": f"{preset.sweeps_per_batch} sweeps per batch, nominally 1 batch/s",
            "features": [
                "mean_relative_db",
                "peak_relative_db",
                "p50_relative_db",
                "p95_relative_db",
                "std_relative_db",
                "occupancy_6db",
            ],
        },
        "phases": [],
    }

    print(f"\n저장 위치: {folder}", flush=True)
    print(
        f"설정: {preset.label} | 게인 LNA={args.lna}dB VGA={args.vga}dB AMP={'ON' if args.amp else 'OFF'} "
        f"| 창={args.window}초 | 정상 {args.off}초 / 신호 {args.on}초",
        flush=True,
    )

    count = 0
    off_windows_means: list[list[float]] = []
    baseline_mean: list[float] | None = None
    clock = time.monotonic()
    utc = datetime.now(UTC)

    phase_plan: list[tuple[str, int]] = [(OFF_PHASE, args.off)]
    if args.on > 0:
        phase_plan.append((ON_PHASE, args.on))

    try:
        for phase, seconds in phase_plan:
            if phase == ON_PHASE:
                if off_windows_means:
                    n_bins = len(off_windows_means[0])
                    baseline_mean = [
                        statistics.median(row[i] for row in off_windows_means) for i in range(n_bins)
                    ]
                print("\n============================================================", flush=True)
                print(f"[신호 ON 준비] 시나리오: {args.scenario} ({args.location})", flush=True)
                if args.scenario == "active_hotspot":
                    print("  -> 핫스팟을 켜고 다른 폰/PC를 연결해 사진·웹페이지 전송을 시작하세요!", flush=True)
                elif args.scenario == "bt_connected":
                    print("  -> 블루투스 이어폰을 미리 연결(광고 OFF)한 뒤 음성/음악을 재생하세요!", flush=True)
                elif args.scenario == "cellular_active":
                    print("  -> Wi-Fi를 끄고 LTE/5G로 사진·웹 업로드를 시작하세요!", flush=True)
                input("\a준비가 되었으면 Enter를 누르세요 (중단은 Ctrl+C) > ")
                print("============================================================\n", flush=True)

            start = time.monotonic()
            first = utc + timedelta(seconds=start - clock)
            segment = {"started_at": first.isoformat()}
            n_win = seconds // args.window
            with (
                SweepStream(preset, args.lna, args.vga, args.amp) as stream,
                (folder / "spectrum.jsonl").open("a", encoding="utf-8") as fp,
            ):
                for i in range(n_win):
                    end = start + (i + 1) * args.window
                    band = acquire_window(preset, end, args.lna, args.vga, args.amp, stream=stream)
                    ts = (first + timedelta(seconds=i * args.window)).isoformat()
                    row = {
                        "timestamp": ts,
                        "session_id": sid,
                        "zone_id": args.zone,
                        "phase": phase,
                        "scenario": args.scenario,
                        "window_id": count,
                        "window_seconds": args.window,
                        "wifi_scan_count": 0,
                        **band,
                    }
                    fp.write(encode(row) + "\n")
                    fp.flush()

                    if phase == OFF_PHASE:
                        off_windows_means.append(band["mean_relative_db"])  # type: ignore[arg-type]

                    if i == 0:
                        if phase == ON_PHASE:
                            manifest["hotspot_on_at"] = segment["started_at"]
                        manifest["phases"].append({"phase": phase, "segments": [segment]})  # type: ignore[union-attr]
                    segment["ended_at"] = (first + timedelta(seconds=(i + 1) * args.window)).isoformat()
                    count += 1

                    live_txt = describe_live_delta(band, baseline_mean, preset)
                    print(
                        f"[{phase:11s}] {(i + 1) * args.window:3d}/{seconds:3d}초 | "
                        f"{band['batches']}묶음 | {live_txt}",
                        flush=True,
                    )
        manifest["completed"] = True
    finally:
        if count > 0:
            manifest["windows"] = count
            manifest["baseline_windows"] = len(off_windows_means)
            manifest["target_windows"] = count - len(off_windows_means)
            zip_path = archive_session(folder, manifest)
            status = "측정 완료" if manifest["completed"] else "중단된 측정 (partial 보관)"
            print(f"\n{status}: {zip_path}", flush=True)
            print(
                f"총 {count}구간 (정상 {len(off_windows_means)}구간 / 신호 {count - len(off_windows_means)}구간)",
                flush=True,
            )


def prompt_interactive(args: argparse.Namespace) -> BandPreset:
    if args.band:
        if args.band not in BAND_BY_NAME:
            raise ValueError(f"알 수 없는 대역: {args.band} (가능: {', '.join(BAND_BY_NAME)})")
        preset = BAND_BY_NAME[args.band]
    else:
        print("\n=== 측정 주파수 대역 선택 ===")
        for k, p in BAND_PRESETS.items():
            print(f"  [{k}] {p.label}")
        choice = input("번호 선택 (기본 1: 2.4GHz) > ").strip() or "1"
        if choice not in BAND_PRESETS:
            raise ValueError("1~6 사이 번호를 선택하세요.")
        preset = BAND_PRESETS[choice]

    if not args.scenario:
        print("\n=== 측정 시나리오 선택 ===")
        for k, (_, desc) in SCENARIO_PRESETS.items():
            print(f"  [{k}] {desc}")
        sc = input("번호 선택 (기본 1: 핫스팟 Active) > ").strip() or "1"
        if sc not in SCENARIO_PRESETS:
            raise ValueError("1~6 사이 번호를 선택하세요.")
        args.scenario = SCENARIO_PRESETS[sc][0]
        if args.scenario == "normal_only":
            args.on = 0

    if not args.zone:
        args.zone = input("\n측정 구역 이름 (예: corner-active-01, back-bt-01) > ").strip()
        if not args.zone:
            raise ValueError("측정 구역 이름을 입력하세요.")

    if not args.location:
        if args.on == 0:
            args.location = "INSIDE"
        else:
            place = input("신호원 위치 [1 교실 안 / 2 복도] (기본 1) > ").strip() or "1"
            if place not in ("1", "2"):
                raise ValueError("1 또는 2를 입력하세요.")
            args.location = "INSIDE" if place == "1" else "OUTSIDE"

    if not args.note:
        args.note = input("메모 (예: 구석에서 유튜브/사진 전송, 생략 가능) > ").strip()

    input(
        f"\n[정상 구간 준비] 시험용 신호를 끄고 HackRF Pro를 고정한 뒤 Enter를 누르세요.\n"
        f"  (대역: {preset.key} | 정상 {args.off}초 / 신호 {args.on}초 / 창 {args.window}초) > "
    )
    return preset


def main() -> None:
    parser = argparse.ArgumentParser(description="HackRF Pro standalone RF spectrum collector")
    parser.add_argument("--check", action="store_true", help="HackRF Pro 연결 및 수신 점검")
    parser.add_argument("--band", choices=list(BAND_BY_NAME.keys()), help="주파수 대역 프리셋")
    parser.add_argument("--scenario", help="시나리오 이름 (active_hotspot, bt_connected 등)")
    parser.add_argument("--zone", help="측정 구역 이름 (예: corner-active-01)")
    parser.add_argument("--location", choices=["INSIDE", "OUTSIDE"], help="신호원 위치")
    parser.add_argument("--note", default="", help="세션 메모")
    parser.add_argument("--off", type=int, default=120, help="정상 구간 길이(초, 기본 120초)")
    parser.add_argument("--on", type=int, default=60, help="신호 ON 구간 길이(초, 기본 60초, 0=정상만)")
    parser.add_argument("--window", type=int, default=10, help="윈도우 길이(초, 기본 10초)")
    parser.add_argument("--lna", type=int, default=24, help="LNA 게인 dB (0~40, 8단위, 기본 24)")
    parser.add_argument("--vga", type=int, default=24, help="VGA 게인 dB (0~62, 2단위, 기본 24)")
    parser.add_argument("--amp", action="store_true", help="내장 RF 앰프(+14dB) 켜기 (원거리 약신호 시)")
    args = parser.parse_args()

    if not SWEEP.is_file():
        raise FileNotFoundError(f"hackrf_sweep.exe 없음: {SWEEP}")
    if args.window < 2 or args.off < args.window or args.off % args.window != 0:
        parser.error("정상 구간(--off)은 --window의 양의 배수여야 합니다.")
    if args.on < 0 or (args.on > 0 and args.on % args.window != 0):
        parser.error("신호 구간(--on)은 0 또는 --window의 배수여야 합니다.")

    if args.check:
        print("=== 1. HackRF Pro 장치 정보 확인 ===", flush=True)
        print(run_hackrf_info(), flush=True)
        preset = BAND_BY_NAME[args.band] if args.band else BAND_PRESETS["1"]
        print(f"\n=== 2. {preset.label} 1회 스윕 점검 (LNA={args.lna}, VGA={args.vga}) ===", flush=True)
        bins = run_sweep_batch(preset, args.lna, args.vga, args.amp)
        summary = summarize_bins(bins, preset, batches=1)
        means: list[float] = summary["mean_relative_db"]  # type: ignore[assignment]
        peaks: list[float] = summary["peak_relative_db"]  # type: ignore[assignment]
        print(
            f"정상 수신 확인! 빈 개수={len(means)}개, 빈당 표본={summary['min_samples_per_bin']}개, "
            f"평균 전력={statistics.mean(means):.2f}dB, 최대 피크={max(peaks):.2f}dB",
            flush=True,
        )
        print("점검 완료. 이제 04_HACKRF_START.cmd를 실행해서 측정을 시작하세요.")
        return

    preset = prompt_interactive(args)
    print("\nHackRF Pro 사전 연결 확인 중...", flush=True)
    run_sweep_batch(preset, args.lna, args.vga, args.amp)
    print("HackRF Pro 정상 수신 확인! 측정을 시작합니다.", flush=True)
    record_session(args, preset)


if __name__ == "__main__":
    try:
        main()
    except (KeyboardInterrupt, EOFError):
        print("\n측정을 중단했습니다.")
        raise SystemExit(130) from None
    except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as exc:
        print(f"측정 실패: {exc}")
        raise SystemExit(1) from None
