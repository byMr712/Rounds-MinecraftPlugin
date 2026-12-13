"""Card draft report: offers, picks, rarity, style and decision time.

Usage:
  python tools/analysis/card_choice_report.py --root <telemetry root>
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import Counter, defaultdict
from pathlib import Path

from telemetry_common import iter_events, mean, percentile


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args()

    offers = {"human": 0, "bot": 0}
    picks = {"human": 0, "bot": 0}
    rarity = {"human": Counter(), "bot": Counter()}
    families = {"human": Counter(), "bot": Counter()}
    decision = {"human": [], "bot": []}
    styles = {"human": Counter(), "bot": Counter()}
    auto = {"human": 0, "bot": 0}

    for event in iter_events(args.root):
        kind = "bot" if event.get("bot") else ("human" if event.get("actor") else None)
        if kind is None:
            continue
        if event.get("type") == "card_offer":
            offers[kind] += 1
            style = event.get("playstyle")
            if style:
                styles[kind][str(style)] += 1
        elif event.get("type") == "card_pick":
            picks[kind] += 1
            if event.get("auto"):
                auto[kind] += 1
            rarity[kind][str(event.get("chosen_rarity") or "UNKNOWN")] += 1
            families[kind][str(event.get("chosen_family") or "UNKNOWN")] += 1
            value = event.get("decision_ms")
            if isinstance(value, (int, float)):
                decision[kind].append(float(value))

    result = {}
    for kind in ("human", "bot"):
        result[kind] = {
            "offers": offers[kind],
            "picks": picks[kind],
            "auto_picks": auto[kind],
            "rarity": dict(rarity[kind].most_common()),
            "families": dict(families[kind].most_common(20)),
            "decision_ms": {
                "mean": mean(decision[kind]),
                "p50": percentile(decision[kind], 0.50),
                "p90": percentile(decision[kind], 0.90),
            },
            "styles": dict(styles[kind]),
        }
    print(json.dumps(result, ensure_ascii=False, indent=2))
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
