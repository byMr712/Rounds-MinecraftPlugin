"""Validate Rounds gameplay telemetry JSON Lines.

Usage:
  python tools/analysis/validate_schema.py --root plugins/Rounds/record_players_gameplay_for_training_bots
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

from telemetry_common import iter_events

COMMON_FIELDS = ("schema", "game", "round", "tick", "ts_ms", "type")
ACTOR_FIELDS = ("actor", "bot")

REQUIRED_BY_TYPE = {
    "state": ("x", "y", "z", "yaw", "pitch", "hp"),
    "observation": ("enemies", "allies", "scores"),
    "move_intent": ("dx", "dz"),
    "look_delta": ("dyaw", "dpitch"),
    "input_raw": ("nano_time", "dt_ms", "yaw", "pitch", "has_rot", "packet"),
    "shoot": ("ammo_before", "ammo_after"),
    "bullet_spawn": ("bullet_id", "spawn", "dir"),
    "bullet_hit": ("bullet_id", "damage"),
    "bullet_miss": ("bullet_id", "reason"),
    "damage_taken": ("damage", "hp_before", "hp_after"),
    "card_offer": ("offered", "owned"),
    "card_pick": ("chosen_id", "offered_ids", "decision_ms"),
    "bot_decision": ("level", "playstyle", "tactic"),
    "bot_target_candidates": ("candidates", "chosen"),
    "bot_action_candidates": ("candidates", "chosen"),
    "round_start": ("round", "scores"),
    "round_end": ("round", "winner", "scores"),
    "game_end": ("winner", "reason"),
}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--max-errors", type=int, default=50)
    args = parser.parse_args()

    errors: list[str] = []
    counts: dict[str, int] = {}
    humans = 0
    bots = 0
    for event in iter_events(args.root):
        event_type = str(event.get("type") or "unknown")
        counts[event_type] = counts.get(event_type, 0) + 1
        if event.get("bot"):
            bots += 1
        elif event.get("actor"):
            humans += 1

        for field in COMMON_FIELDS:
            if field not in event:
                errors.append(f"{event.get('_file')}: {event_type}: missing common field {field}")
        if event.get("actor") is not None:
            for field in ACTOR_FIELDS:
                if field not in event:
                    errors.append(f"{event.get('_file')}: {event_type}: missing actor field {field}")
        for field in REQUIRED_BY_TYPE.get(event_type, ()):
            if field not in event:
                errors.append(f"{event.get('_file')}: {event_type}: missing field {field}")
        if len(errors) >= args.max_errors:
            break

    print(f"root: {args.root}")
    print(f"events: {sum(counts.values())} human_actor_lines={humans} bot_actor_lines={bots}")
    for event_type in sorted(counts):
        print(f"  {event_type}: {counts[event_type]}")
    if errors:
        print(f"\nvalidation errors ({len(errors)}):")
        for error in errors[: args.max_errors]:
            print(f"  - {error}")
        return 1
    print("\nOK: schema checks passed")
    return 0


if __name__ == "__main__":
    sys.exit(main())
