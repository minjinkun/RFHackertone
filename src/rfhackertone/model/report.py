"""Generate portable benchmark artifacts without a plotting dependency."""

from __future__ import annotations

import csv
import json
from collections import Counter
from dataclasses import asdict
from pathlib import Path
from xml.sax.saxutils import escape

from .benchmark import Benchmark

NAMES = {
    "fixed": "고정 임계값",
    "zscore": "평균 · 표준편차",
    "robust": "중앙값 · MAD",
    "isolation_forest": "Isolation Forest",
    "ensemble": "Ensemble",
    "one_class_svm": "One-Class SVM",
    "lof": "LOF",
}
SOURCES = {
    "synthetic": "합성 데이터  /  기능 검증용",
    "real": "실측 데이터  /  사용자 지정",
    "unknown": "데이터 출처 미확인",
}


def _summary(report: Benchmark):
    for r in report.results:
        test = r.test
        search = r.development.threshold_search
        yield {
            "source": report.source,
            "group": r.group,
            "method": r.name,
            "baseline": report.baseline,
            "require_multiple": report.require_multiple,
            "target_per_hour": report.target_per_hour,
            "development_pick": r.representative,
            "alert_threshold": search.policy.alert,
            "tuning_target_met": search.target_met,
            "validation_recall": r.development.validation.event_recall,
            "validation_false_alerts_per_hour": r.development.validation.normal.false_alerts_per_hour,
            "test_target_met": r.test_target_met,
            "test_hits": sum(e.delay_seconds is not None for e in test.episodes),
            "test_episodes": len(test.episodes),
            "test_recall": test.event_recall,
            "test_mean_delay_seconds": test.mean_delay_seconds,
            **{f"test_{key}": value for key, value in asdict(test.normal).items()},
        }


def chart(report: Benchmark) -> str:
    ink, muted, warn = "#122740", "#476077", "#B33A20"
    parts = [
        '<svg xmlns="http://www.w3.org/2000/svg" width="1600" height="900" viewBox="0 0 1600 900">',
        "<title>RF 이상 탐지 비교 · " + SOURCES[report.source] + "</title>",
        '<g font-family="Malgun Gothic, Apple SD Gothic Neo, Noto Sans KR, sans-serif">',
    ]

    def box(x, y, w, h, color, radius=0):
        parts.append(
            f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{radius}" fill="{color}"/>'
        )

    def text(x, y, label, size=24, color=ink, weight=400, anchor="start"):
        parts.append(
            f'<text x="{x}" y="{y}" font-size="{size}" font-weight="{weight}" '
            f'fill="{color}" text-anchor="{anchor}">{escape(str(label))}</text>'
        )

    box(0, 0, 1600, 900, "#F3F7FA")
    box(0, 0, 1600, 185, ink)
    text(62, 50, "RF  /  DETECTION BENCHMARK", 20, "#71DFD4", 700)
    text(60, 112, "규칙과 머신러닝의 이상 신호 탐지 결과", 43, "white", 700)
    box(1160, 49, 375, 58, "#25415F", 12)
    text(1347, 87, SOURCES[report.source], 23, "white", 700, "middle")
    data = report.results[0].test
    seconds = data.normal.monitored_hours * 3600
    timing = f"{seconds / 60:.1f}분" if seconds >= 60 else f"{seconds:.1f}초"
    fusion = "복수 센서 확인 필수" if report.require_multiple else "단일 센서 경고 허용"
    text(
        64,
        158,
        f"정상 관측 {timing}     /     이상 시도 {len(data.episodes)}건     /     오탐 목표 시간당 {report.target_per_hour:g}건 이하     /     {fusion}",
        23,
        "#DCE7F3",
    )
    box(48, 210, 1504, 548, "white", 20)
    for x, label in [
        (80, "분류"),
        (195, "탐지 방식"),
        (496, "이벤트 탐지율"),
        (1030, "오탐 건수"),
        (1184, "시간당 오탐"),
        (1378, "평균 지연"),
    ]:
        text(x, 253, label, 21, muted, 700)
    for i, r in enumerate(report.results):
        y = 272 + 68 * i
        color = "#3A62BA" if r.group == "rules" else "#00796F"
        if r.representative:
            box(60, y, 1480, 66, "#F1F5FF" if r.group == "rules" else "#E8F8F4", 8)
        box(70, y, 1460, 1, "#DDE6EC")
        box(80, y + 22, 6, 24, color, 3)
        text(101, y + 42, "규칙" if r.group == "rules" else "ML", 20, color, 700)
        text(195, y + 43, NAMES[r.name] + (" *" if r.representative else ""), 24, ink, 700)
        test = r.test
        hits = sum(e.delay_seconds is not None for e in test.episodes)
        box(496, y + 25, 281, 18, "#E4EBF2", 8)
        box(496, y + 25, round(281 * test.event_recall, 2), 18, color, 8)
        text(873, y + 43, f"{test.event_recall:.1%}", 24, color, 700, "end")
        text(894, y + 42, f"({hits}/{len(test.episodes)})", 20, muted)
        text(1074, y + 43, test.normal.alert_entries, 24, ink, 700, "middle")
        text(
            1242,
            y + 43,
            f"{test.normal.false_alerts_per_hour:.2f}",
            24,
            muted if r.test_target_met else warn,
            700,
            "middle",
        )
        delay = test.mean_delay_seconds
        text(1424, y + 43, "—" if delay is None else f"{delay:.2f}초", 24, ink, 400, "middle")
    if report.recall_delta_pp is not None:
        line = f"두 대표 모두 오탐 목표 충족     /     탐지율 차이 (ML − 규칙)   {report.recall_delta_pp:+.1f}%p"
    elif sum(r.representative for r in report.results) < 2:
        line = (
            "개발 구간에서 두 그룹의 대표를 모두 선정할 수 없어 탐지율 차이를 계산하지 않았습니다."
        )
    else:
        line = "오탐 목표를 넘긴 대표가 있어 두 방식의 탐지율 차이는 계산하지 않았습니다."
    text(62, 811, line, 25, ink, 700)
    text(
        63,
        859,
        "* 개발 데이터에서 선정한 대표     /     빨간색은 오탐 목표 초과     /     평균 지연은 탐지에 성공한 시도만 집계",
        21,
        muted,
    )
    return "\n".join([*parts, "</g></svg>"])


def scenario_chart(report: Benchmark) -> str:
    """Show which of the same controlled episodes each detector found."""
    scenarios = Counter(e.scenario for e in report.results[0].test.episodes)
    height = 262 + 104 * len(scenarios)
    titles = ["고정값", "표준편차", "MAD", "IF", "앙상블", "SVM", "LOF"]
    translations = (
        {
            "strong": "강한 신호",
            "combination": "낯선 특징 조합",
            "repeated": "반복 송신",
            "weak": "약한 신호",
            "brief": "짧은 신호",
        }
        if report.source == "synthetic"
        else {}
    )
    parts = [
        f'<svg xmlns="http://www.w3.org/2000/svg" width="1600" height="{height}" viewBox="0 0 1600 {height}">',
        '<g font-family="Malgun Gothic, Apple SD Gothic Neo, Noto Sans KR, sans-serif" fill="#122740">',
        '<rect width="100%" height="100%" fill="#F3F7FA"/>',
        '<text x="60" y="76" font-size="42" font-weight="700">시나리오별 탐지 건수</text>',
        f'<text x="1534" y="72" text-anchor="end" font-size="25" fill="#476077">{SOURCES[report.source]}</text>',
        '<text x="60" y="148" font-size="24">탐지 성공 / 전체 시도</text>',
    ]
    for i, title in enumerate(titles):
        x = 403 + 165 * i
        color = "#3A62BA" if i < 3 else "#00796F"
        parts.append(
            f'<text x="{x + 78}" y="148" fill="{color}" text-anchor="middle" font-size="24" font-weight="700">{title}</text>'
        )
    for j, (scenario, total) in enumerate(scenarios.items()):
        y = 176 + 104 * j
        title = translations.get(scenario, scenario) or "미지정"
        short = title if len(title) <= 13 else title[:12] + "…"
        parts.append(
            f'<text x="60" y="{y + 56}" font-size="25">{escape(short)}<title>{escape(title)}</title></text>'
        )
        for i, r in enumerate(report.results):
            x = 403 + 165 * i
            hits = sum(
                e.scenario == scenario and e.delay_seconds is not None for e in r.test.episodes
            )
            color = "#3A62BA" if r.group == "rules" else "#00796F"
            fg = "white" if hits / total >= 0.65 else "#122740"
            parts.append(
                f'<rect x="{x}" y="{y}" width="155" height="94" rx="10" fill="{color}" opacity="{0.07 + 0.93 * hits / total:.3f}"/>'
            )
            parts.append(
                f'<text x="{x + 78}" y="{y + 58}" text-anchor="middle" font-size="28" font-weight="700" fill="{fg}">{hits}/{total}</text>'
            )
    parts.append(
        f'<text x="60" y="{height - 35}" font-size="22" fill="#476077">파랑은 규칙, 초록은 ML입니다. 색이 진할수록 탐지율이 높습니다. 각 시도는 초기 상태에서 시작합니다.</text>'
    )
    return "\n".join([*parts, "</g></svg>"])


def write_report(report: Benchmark, directory: Path, *, inputs: list[Path]) -> None:
    paths = [directory / f"comparison.{suffix}" for suffix in ("json", "csv", "svg")]
    paths.append(directory / "scenarios.svg")
    if {p.resolve() for p in inputs} & {p.resolve() for p in paths}:
        raise ValueError("report would overwrite an input file")
    directory.mkdir(parents=True, exist_ok=True)
    rows = list(_summary(report))
    data = asdict(report)
    for row, details in zip(rows, data["results"], strict=True):
        details.update(name=row["method"], group=row["group"])
    paths[0].write_text(
        json.dumps(data, ensure_ascii=False, allow_nan=False, indent=2) + "\n", encoding="utf-8"
    )
    with paths[1].open("w", encoding="utf-8-sig", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=list(rows[0]))
        writer.writeheader()
        writer.writerows(rows)
    paths[2].write_text(chart(report) + "\n", encoding="utf-8")
    paths[3].write_text(scenario_chart(report) + "\n", encoding="utf-8")
