"""Recommend humanization parameters from recorded human and bot metrics.

Usage:
  python tools/analysis/recommend_tuning.py --root <telemetry root>
  python tools/analysis/recommend_tuning.py --root <telemetry root> --json tuning.json
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from pathlib import Path

from telemetry_common import iter_events, mean, percentile


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args()

    data: dict[str, dict[str, list[float]]] = {"human": defaultdict(list), "bot": defaultdict(list)}
    for event in iter_events(args.root):
        kind = "bot" if event.get("bot") else ("human" if event.get("actor") else None)
        if kind is None:
            continue
        if event.get("type") == "shoot":
            for field in ("reaction_ms", "aim_error_deg", "distance"):
                value = event.get(field)
                if isinstance(value, (int, float)):
                    data[kind][field].append(float(value))
        elif event.get("type") == "card_pick":
            value = event.get("decision_ms")
            if isinstance(value, (int, float)):
                data[kind]["decision_ms"].append(float(value))

    human = data["human"]
    bot = data["bot"]
    recommendation = {
        "schema": 1,
        "note": "Use these values in bots.humanization and card exploration. Re-run after collecting more human games.",
        "human_samples": {k: len(v) for k, v in human.items()},
        "bot_samples": {k: len(v) for k, v in bot.items()},
        "reaction": {
            "human_p50_ms": percentile(human["reaction_ms"], 0.50),
            "human_p90_ms": percentile(human["reaction_ms"], 0.90),
            "bot_p50_ms": percentile(bot["reaction_ms"], 0.50),
            "bot_p90_ms": percentile(bot["reaction_ms"], 0.90),
        },
        "aim": {
            "human_mean_deg": mean(human["aim_error_deg"]),
            "bot_mean_deg": mean(bot["aim_error_deg"]),
            "suggested_aim_error_multiplier": _safe_ratio(
                mean(human["aim_error_deg"]), mean(bot["aim_error_deg"]), default=1.0),
        },
        "card_decision": {
            "human_p50_ms": percentile(human["decision_ms"], 0.50),
            "bot_p50_ms": percentile(bot["decision_ms"], 0.50),
            "suggested_exploration": 0.12,
        },
        "suggested_config": {
            "bots.humanization.reaction-jitter-ms": _int_or(_difference(
                percentile(human["reaction_ms"], 0.90), percentile(human["reaction_ms"], 0.50)), 55),
            "bots.humanization.reaction-long-tail-chance": 0.08,
            "bots.humanization.reaction-long-tail-ms": _int_or(_difference(
                percentile(human["reaction_ms"], 0.99), percentile(human["reaction_ms"], 0.90)), 220),
            "bots.humanization.aim-error-multiplier": round(
                _safe_ratio(mean(human["aim_error_deg"]), mean(bot["aim_error_deg"]), default=1.0), 2),
            "bots.humanization.card-exploration": 0.12,
        },
    }
    print(json.dumps(recommendation, ensure_ascii=False, indent=2))
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(recommendation, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


def _safe_ratio(a: float | None, b: float | None, default: float) -> float:
    if a is None or b is None or b <= 0:
        return default
    return max(0.5, min(2.0, a / b))


def _int_or(value: float | None, default: int) -> int:
    return int(round(value)) if value is not None else default


def _difference(high: float | None, low: float | None) -> float | None:
    if high is None or low is None:
        return None
    return max(0.0, high - low)


if __name__ == "__main__":
    sys.exit(main())
