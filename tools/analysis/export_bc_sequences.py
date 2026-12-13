"""Export aligned per-tick frames for behavior cloning.

This is a foundation for offline imitation learning. Each output line is one
frame with the state/observation visible at that tick and the actions recorded
at the same tick. It does not train a model by itself.

Usage:
  python tools/analysis/export_bc_sequences.py --root <telemetry root> --out bc_frames.jsonl
  python tools/analysis/export_bc_sequences.py --root <telemetry root> --out bc_frames.jsonl --include-bots
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import defaultdict
from pathlib import Path

from telemetry_common import iter_events, is_human

MERGE_TYPES = {
    "state", "observation", "move_intent", "look_delta", "aim_sample",
    "shoot", "block_start", "reload_start", "action_intent", "action_result",
    "damage_taken", "enemy_visible", "enemy_lost", "jump", "land",
}
ACTION_TYPES = {"shoot", "block_start", "reload_start", "action_intent", "jump"}


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--include-bots", action="store_true")
    parser.add_argument("--min-frames", type=int, default=2)
    args = parser.parse_args()

    frames: dict[tuple, dict[int, dict]] = defaultdict(lambda: defaultdict(lambda: {"features": {}, "actions": []}))
    styles: dict[tuple, dict] = {}

    for event in iter_events(args.root):
        if event.get("type") not in MERGE_TYPES:
            if event.get("type") == "behavior_profile" and event.get("actor"):
                styles[(event.get("game"), event.get("round"), event.get("actor"))] = event
            continue
        if event.get("bot") and not args.include_bots:
            continue
        if not event.get("actor"):
            continue
        key = (event.get("game"), event.get("round"), event.get("actor"))
        tick = int(event.get("tick") or 0)
        frame = frames[key][tick]
        if event.get("type") == "observation":
            frame["features"]["observation"] = event
        elif event.get("type") == "state":
            frame["features"]["state"] = event
        elif event.get("type") in ("move_intent", "look_delta", "aim_sample"):
            frame["features"][event["type"]] = event
        else:
            if event.get("type") in ACTION_TYPES:
                frame["actions"].append(event)

    args.out.parent.mkdir(parents=True, exist_ok=True)
    exported = 0
    with args.out.open("w", encoding="utf-8") as handle:
        for key, timeline in frames.items():
            if len(timeline) < args.min_frames:
                continue
            game, round_number, actor = key
            profile = styles.get(key, {})
            style = profile.get("style_hint")
            for tick in sorted(timeline):
                frame = timeline[tick]
                if not frame["features"].get("state"):
                    continue
                record = {
                    "schema": 1,
                    "game": game,
                    "round": round_number,
                    "actor": actor,
                    "bot": bool(next(iter(frame["features"].values())).get("bot", False))
                    if frame["features"] else False,
                    "tick": tick,
                    "style_hint": style,
                    "style_confidence": profile.get("style_confidence"),
                    "features": frame["features"],
                    "actions": frame["actions"],
                }
                handle.write(json.dumps(record, ensure_ascii=False) + "\n")
                exported += 1
    print(f"wrote {exported} frames to {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
