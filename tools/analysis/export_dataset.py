"""Export human-first CSV datasets for offline training.

Usage:
  python tools/analysis/export_dataset.py --root <telemetry root> --out cards.csv --dataset cards
  python tools/analysis/export_dataset.py --root <telemetry root> --out shots.csv --dataset shots
  python tools/analysis/export_dataset.py --root <telemetry root> --out states.csv --dataset states
"""

from __future__ import annotations

import argparse
import csv
import sys
from pathlib import Path

from telemetry_common import iter_events


def card_row(event: dict) -> dict:
    offered = event.get("offered_ids") or []
    return {
        "game": event.get("game"),
        "round": event.get("round"),
        "actor": event.get("actor"),
        "bot": int(bool(event.get("bot"))),
        "team": event.get("team"),
        "offered_ids": "|".join(str(x) for x in offered),
        "chosen_id": event.get("chosen_id"),
        "chosen_family": event.get("chosen_family"),
        "chosen_rarity": event.get("chosen_rarity"),
        "decision_ms": event.get("decision_ms"),
        "auto": int(bool(event.get("auto"))),
        "reason": event.get("reason"),
    }


def shot_row(event: dict) -> dict:
    return {
        "game": event.get("game"),
        "round": event.get("round"),
        "tick": event.get("tick"),
        "actor": event.get("actor"),
        "bot": int(bool(event.get("bot"))),
        "team": event.get("team"),
        "target": event.get("target"),
        "distance": event.get("distance"),
        "aim_error_deg": event.get("aim_error_deg"),
        "reaction_ms": event.get("reaction_ms"),
        "ammo_before": event.get("ammo_before"),
        "ammo_after": event.get("ammo_after"),
        "during_reload": int(bool(event.get("during_reload"))),
        "tactic": event.get("tactic"),
    }


def state_row(event: dict) -> dict:
    return {
        "game": event.get("game"),
        "round": event.get("round"),
        "tick": event.get("tick"),
        "actor": event.get("actor"),
        "bot": int(bool(event.get("bot"))),
        "team": event.get("team"),
        "x": event.get("x"),
        "y": event.get("y"),
        "z": event.get("z"),
        "yaw": event.get("yaw"),
        "pitch": event.get("pitch"),
        "hp": event.get("hp"),
        "ammo": event.get("ammo"),
        "cards": "|".join(str(x) for x in (event.get("cards") or [])),
        "alive": int(bool(event.get("alive"))),
        "round_time_ms": event.get("round_time_ms"),
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--dataset", choices=("cards", "shots", "states"), default="cards")
    parser.add_argument("--include-bots", action="store_true",
                        help="Include bot rows. Human-only is the default training target.")
    args = parser.parse_args()

    if args.dataset == "cards":
        event_type, mapper = "card_pick", card_row
    elif args.dataset == "shots":
        event_type, mapper = "shoot", shot_row
    else:
        event_type, mapper = "state", state_row

    rows = []
    for event in iter_events(args.root):
        if event.get("type") != event_type:
            continue
        if event.get("bot") and not args.include_bots:
            continue
        rows.append(mapper(event))

    args.out.parent.mkdir(parents=True, exist_ok=True)
    fieldnames = list(rows[0].keys()) if rows else ["empty"]
    with args.out.open("w", encoding="utf-8", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fieldnames)
        writer.writeheader()
        writer.writerows(rows)
    print(f"wrote {len(rows)} rows to {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
