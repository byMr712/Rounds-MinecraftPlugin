"""Compute human and bot behaviour metrics from telemetry.

Usage:
  python tools/analysis/compute_metrics.py --root <telemetry root>
  python tools/analysis/compute_metrics.py --root <telemetry root> --markdown report.md
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from pathlib import Path

from telemetry_common import mean, percentile, iter_events


def summarize(values: list[float]) -> dict:
    return {
        "count": len(values),
        "mean": mean(values),
        "p50": percentile(values, 0.50),
        "p90": percentile(values, 0.90),
        "p99": percentile(values, 0.99),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--json", type=Path)
    parser.add_argument("--markdown", type=Path)
    args = parser.parse_args()

    metrics: dict[str, dict[str, list[float]]] = {
        "human": defaultdict(list),
        "bot": defaultdict(list),
    }
    card_picks: dict[str, list[float]] = {"human": [], "bot": []}
    card_rarity: dict[str, defaultdict[str, int]] = {
        "human": defaultdict(int), "bot": defaultdict(int)
    }
    last_move: dict[str, tuple[float, float, int]] = {}

    for event in iter_events(args.root):
        kind = "bot" if event.get("bot") else ("human" if event.get("actor") else None)
        if kind is None:
            continue
        etype = event.get("type")
        if etype == "shoot":
            for key, field in (("reaction_ms", "reaction_ms"), ("aim_error_deg", "aim_error_deg"),
                               ("distance", "shot_distance")):
                value = event.get(field)
                if isinstance(value, (int, float)):
                    metrics[kind][key].append(float(value))
        elif etype == "bullet_hit":
            value = event.get("damage")
            if isinstance(value, (int, float)):
                metrics[kind]["hit_damage"].append(float(value))
        elif etype == "damage_taken":
            value = event.get("damage")
            if isinstance(value, (int, float)):
                metrics[kind]["damage_taken"].append(float(value))
        elif etype == "card_pick":
            value = event.get("decision_ms")
            if isinstance(value, (int, float)):
                card_picks[kind].append(float(value))
            rarity = event.get("chosen_rarity")
            if rarity:
                card_rarity[kind][str(rarity)] += 1
        elif etype == "move_intent":
            actor = event.get("actor")
            if not actor:
                continue
            dx = float(event.get("dx") or 0.0)
            dz = float(event.get("dz") or 0.0)
            speed = (dx * dx + dz * dz) ** 0.5
            if speed > 0.01:
                metrics[kind]["move_speed"].append(speed)
            prev = last_move.get(actor)
            tick = int(event.get("tick") or 0)
            if prev and abs(dx) > 1e-4 and abs(dz) > 1e-4:
                if (dx >= 0) != (prev[0] >= 0) or (dz >= 0) != (prev[1] >= 0):
                    metrics[kind]["direction_changes"].append(max(1, tick - prev[2]))
            last_move[actor] = (dx, dz, tick)

    for kind in ("human", "bot"):
        metrics[kind]["card_decision_ms"] = card_picks[kind]

    result = {
        "human": {k: summarize(v) for k, v in metrics["human"].items()},
        "bot": {k: summarize(v) for k, v in metrics["bot"].items()},
        "card_rarity": {k: dict(v) for k, v in card_rarity.items()},
    }

    print(json.dumps(result, ensure_ascii=False, indent=2))
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    if args.markdown:
        args.markdown.parent.mkdir(parents=True, exist_ok=True)
        lines = ["# Отчёт по телеметрии", ""]
        for kind, title in (("human", "Реальные игроки"), ("bot", "Боты")):
            lines.append(f"## {title}")
            for key, value in sorted(result[kind].items()):
                lines.append(f"- {key}: count={value['count']}, p50={value['p50']}, p90={value['p90']}, p99={value['p99']}")
            lines.append("")
        lines.append("## Редкости карт")
        for kind in ("human", "bot"):
            lines.append(f"- {kind}: {result['card_rarity'][kind]}")
        args.markdown.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
