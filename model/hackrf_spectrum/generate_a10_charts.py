"""Generate A10 evolution SVG chart comparing v1 (7 idle sessions) vs v2 (3 active/BT sessions)."""

from __future__ import annotations

from pathlib import Path


def render_a10_evolution_svg(out_path: Path) -> None:
    """Vector chart showing measured AUROC & detection progression from v1 rules to v2 p95+occ ML."""
    width, height = 920, 440
    ml, mr, mt, mb = 74, 34, 78, 88
    pw, ph = width - ml - mr, height - mt - mb

    # Verified measured benchmarks across v1 (7 sessions LOSO) and v2 (3 sessions held-out)
    groups = [
        ("v1 Idle (6 Indoor LOSO)", "Rule-MaxBinZ", 0.526, "ML-OneClassSVM", 0.728, "1/6 -> 4/6 indoor"),
        ("v2 Middle Active", "Legacy Mean", 0.625, "p95 + Occ ML", 0.917, "0 FP, 20s, ch7(±1)"),
        ("v2 Corner Active", "Legacy Mean", 0.625, "p95 + Occ ML", 1.000, "0 FP, 20s, ch6(83%)"),
        ("v2 Connected BT (No Adv)", "FHSS-Blind App", 0.000, "p95 + Occ ML", 0.875, "0 FP, 20s, FHSS"),
    ]

    parts = [
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}">',
        '<rect width="100%" height="100%" fill="#0f172a" rx="12"/>',
        '<text x="74" y="34" fill="#f8fafc" font-family="sans-serif" font-size="18" font-weight="bold">A10 Real-Classroom Evaluation: Baseline vs HackRF Pro Spectral ML (10 Sessions)</text>',
        '<text x="74" y="55" fill="#94a3b8" font-family="sans-serif" font-size="12">Measured AUROC progression across 1st batch (7 Idle sessions) and 2nd batch (3 Active / Connected-BT sessions)</text>',
    ]

    for tick in (0.0, 0.25, 0.5, 0.75, 1.0):
        y = mt + ph * (1.0 - tick)
        parts.append(f'<line x1="{ml}" y1="{y:.1f}" x2="{width - mr}" y2="{y:.1f}" stroke="#1e293b" stroke-width="1"/>')
        parts.append(f'<text x="{ml - 10}" y="{y + 4:.1f}" fill="#94a3b8" font-family="sans-serif" font-size="11" text-anchor="end">{tick:.2f}</text>')

    gw = pw / len(groups)
    bw = min(58.0, gw * 0.27)

    for idx, (title, base_lbl, base_val, ml_lbl, ml_val, note) in enumerate(groups):
        cx = ml + gw * (idx + 0.5)
        for off, val, color in ((-bw * 0.62, base_val, "#64748b"), (bw * 0.62, ml_val, "#22d3ee")):
            bh = max(3.0, ph * val)
            bx = cx + off - bw / 2.0
            by = mt + ph - bh
            parts.append(f'<rect x="{bx:.1f}" y="{by:.1f}" width="{bw:.1f}" height="{bh:.1f}" fill="{color}" rx="5"/>')
            val_txt = "N/A (0%)" if val == 0.0 else f"{val:.3f}"
            parts.append(f'<text x="{cx + off:.1f}" y="{by - 6:.1f}" fill="#f8fafc" font-family="sans-serif" font-size="11" font-weight="bold" text-anchor="middle">{val_txt}</text>')

        parts.append(f'<text x="{cx:.1f}" y="{mt + ph + 22:.1f}" fill="#e2e8f0" font-family="sans-serif" font-size="12" font-weight="bold" text-anchor="middle">{title}</text>')
        parts.append(f'<text x="{cx:.1f}" y="{mt + ph + 40:.1f}" fill="#38bdf8" font-family="sans-serif" font-size="11" text-anchor="middle">{note}</text>')
        parts.append(f'<text x="{cx:.1f}" y="{mt + ph + 56:.1f}" fill="#94a3b8" font-family="sans-serif" font-size="10" text-anchor="middle">{base_lbl} vs {ml_lbl}</text>')

    lx = width - 340
    parts.append(f'<rect x="{lx}" y="20" width="12" height="12" fill="#64748b" rx="2"/>')
    parts.append(f'<text x="{lx + 18}" y="30" fill="#cbd5e1" font-family="sans-serif" font-size="11">Baseline Rule / App</text>')
    parts.append(f'<rect x="{lx + 150}" y="20" width="12" height="12" fill="#22d3ee" rx="2"/>')
    parts.append(f'<text x="{lx + 168}" y="30" fill="#cbd5e1" font-family="sans-serif" font-size="11">HackRF Spectral ML</text>')
    parts.append("</svg>")

    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text("\n".join(parts), encoding="utf-8")


if __name__ == "__main__":
    base = Path(__file__).resolve().parent
    out = base / "reports" / "charts" / "a10_evolution_v1_to_v2.svg"
    render_a10_evolution_svg(out)
    print("Wrote", out)
