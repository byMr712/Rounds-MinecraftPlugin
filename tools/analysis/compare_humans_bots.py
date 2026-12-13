"""Compare human and bot distributions and print distance metrics.

Usage:
  python tools/analysis/compare_humans_bots.py --root <telemetry root>
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from pathlib import Path

from telemetry_common import iter_events, ks_statistic, mean, percentile, wasserstein


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args()

    values: dict[str, dict[str, list[float]]] = {
        "human": defaultdict(list),
        "bot": defaultdict(list),
    }
    for event in iter_events(args.root):
        kind = "bot" if event.get("bot") else ("human" if event.get("actor") else None)
        if kind is None:
            continue
        etype = event.get("type")
        if etype == "shoot":
            for field in ("reaction_ms", "aim_error_deg", "distance"):
                value = event.get(field)
                if isinstance(value, (int, float)):
                    values[kind][field].append(float(value))
        elif etype == "bullet_hit":
            value = event.get("damage")
            if isinstance(value, (int, float)):
                values[kind]["hit_damage"].append(float(value))
        elif etype == "card_pick":
            value = event.get("decision_ms")
            if isinstance(value, (int, float)):
                values[kind]["card_decision_ms"].append(float(value))

    result = {}
    for field in sorted(set(values["human"]) & set(values["bot"])):
        human = values["human"][field]
        bot = values["bot"][field]
        result[field] = {
            "human": {"count": len(human), "mean": mean(human), "p50": percentile(human, 0.50), "p90": percentile(human, 0.90)},
            "bot": {"count": len(bot), "mean": mean(bot), "p50": percentile(bot, 0.50), "p90": percentile(bot, 0.90)},
            "ks": ks_statistic(human, bot),
            "wasserstein": wasserstein(human, bot),
        }

    print(json.dumps(result, ensure_ascii=False, indent=2))
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
