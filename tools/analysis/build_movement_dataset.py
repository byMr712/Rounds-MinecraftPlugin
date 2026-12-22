"""Build tactical movement frames for offline movement & jump cloning.

Adds relative enemy angle (cos/sin) and recent-damage signal so the model
learns *why* players strafe, push, back up and jump instead of copying momentum.
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from collections import defaultdict
from pathlib import Path

from build_behavior_dataset import STYLES, actor_style, after, clamp
from telemetry_common import iter_events

MOVEMENT_FEATURES = [
    "hp_ratio",
    "ammo_ratio",
    "enemy_distance",
    "enemy_cos",
    "enemy_sin",
    "under_fire",
    "on_ground",
    "shield_active",
    "reloading",
    "inside_zone",
    "edge_distance",
    "prev_forward",
    "prev_right",
    "style_aggressive_flanker",
    "style_tactical_sniper",
    "style_defensive_turtle",
    "style_erratic_brawler",
]


def nearest_value(items: list[dict], ts: int, window_ms: int) -> dict | None:
    best = None
    best_delta = window_ms + 1
    for item in items:
        item_ts = int(item.get("ts_ms") or 0)
        delta = abs(item_ts - ts)
        if delta < best_delta:
            best = item
            best_delta = delta
    return best if best_delta <= window_ms else None


def feature_vector(state: dict, observation: dict, style: str, under_fire: bool,
                   prev_forward: float = 0.0, prev_right: float = 0.0) -> list[float]:
    hp = float(state.get("hp") or 0.0) / max(1.0, float(state.get("max_hp") or 20.0))
    max_ammo = float(state.get("max_ammo") or 0.0)
    ammo = float(state.get("ammo") or 0.0) / max_ammo if max_ammo > 0.0 else 1.0
    enemies = observation.get("enemies") or []
    distance = float(enemies[0].get("distance") or 0.0) if enemies else 0.0
    rel_yaw_rad = math.radians(float(enemies[0].get("relative_yaw") or 0.0)) if enemies else 0.0
    enemy_cos = math.cos(rel_yaw_rad) if enemies else 0.0
    enemy_sin = math.sin(rel_yaw_rad) if enemies else 0.0
    terrain = ((observation.get("world_context") or {}).get("terrain") or {})
    navmesh = observation.get("navmesh") or {}
    edge = float(navmesh.get("distance_to_edge") or 0.0)
    style_key = (style or "").upper()
    values = [
        clamp(hp, 0.0, 1.0),
        clamp(ammo, 0.0, 1.0),
        clamp(distance / 32.0, 0.0, 4.0),
        enemy_cos,
        enemy_sin,
        1.0 if under_fire else 0.0,
        1.0 if state.get("on_ground") else 0.0,
        1.0 if state.get("shield_active") else 0.0,
        1.0 if state.get("reloading") else 0.0,
        1.0 if terrain.get("inside_zone") else 0.0,
        clamp(edge / 20.0, 0.0, 2.0),
        clamp(prev_forward, -1.0, 1.0),
        clamp(prev_right, -1.0, 1.0),
    ]
    for key in STYLES:
        values.append(1.0 if style_key == key else 0.0)
    return values


def jump_after(jumps: list[dict], pads: list[dict], ts: int, window_ms: int) -> int:
    for jump in jumps:
        jump_ts = int(jump.get("ts_ms") or 0)
        if not (ts <= jump_ts <= ts + window_ms):
            continue
        if float(jump.get("vy") or 0.0) <= 0.15:
            continue
        if any(abs(jump_ts - int(pad.get("ts_ms") or 0)) <= 500 for pad in pads):
            continue
        return 1
    return 0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--include-bots", action="store_true")
    parser.add_argument("--allow-bots-only", action="store_true")
    parser.add_argument("--window-ms", type=int, default=150)
    args = parser.parse_args()

    events = list(iter_events(args.root))
    grouped: dict[tuple, list[dict]] = defaultdict(list)
    profiles: dict[tuple, dict] = {}
    for event in events:
        actor = event.get("actor")
        if not actor:
            continue
        key = (event.get("game"), event.get("round"), actor)
        if event.get("type") == "behavior_profile":
            profiles[key] = event
            continue
        if event.get("bot") and not args.include_bots:
            continue
        grouped[key].append(event)

    args.out.parent.mkdir(parents=True, exist_ok=True)
    frames = human_frames = bot_frames = skipped = jump_frames = 0
    style_counts: dict[str, int] = defaultdict(int)
    with args.out.open("w", encoding="utf-8") as handle:
        for key, actor_events in grouped.items():
            actor_events.sort(key=lambda e: (int(e.get("ts_ms") or 0), int(e.get("tick") or 0)))
            observations = [e for e in actor_events if e.get("type") == "observation"]
            states = [e for e in actor_events if e.get("type") == "state"]
            moves = [e for e in actor_events if e.get("type") == "move_intent"]
            jumps = [e for e in actor_events if e.get("type") == "jump"]
            pads = [e for e in actor_events if e.get("type") == "jump_pad"]
            if not observations or not moves:
                continue
            state_by_tick = {int(e.get("tick") or 0): e for e in states}
            prev_forward = prev_right = 0.0
            for observation in observations:
                tick = int(observation.get("tick") or 0)
                ts = int(observation.get("ts_ms") or 0)
                state = state_by_tick.get(tick) or nearest_value(states, ts, args.window_ms)
                move = after(moves, ts, args.window_ms)
                if state is None or move is None:
                    skipped += 1
                    continue
                dx = float(move.get("dx") or 0.0)
                dz = float(move.get("dz") or 0.0)
                yaw = math.radians(float(state.get("yaw") or 0.0))
                fx, fz = -math.sin(yaw), math.cos(yaw)
                rx, rz = -math.cos(yaw), -math.sin(yaw)
                forward = clamp((dx * fx + dz * fz) * 20.0 / 5.0, -1.0, 1.0)
                right = clamp((dx * rx + dz * rz) * 20.0 / 5.0, -1.0, 1.0)
                jump = jump_after(jumps, pads, ts, args.window_ms)

                prev_state = state_by_tick.get(tick - 20)
                under_fire = False
                if prev_state is not None:
                    drop = float(prev_state.get("hp") or 0.0) - float(state.get("hp") or 0.0)
                    under_fire = drop > 0.01

                is_bot = bool(observation.get("bot"))
                style, confidence = actor_style(key, profiles.get(key), observation, actor_events)
                record = {
                    "schema": 2,
                    "game": key[0],
                    "round": key[1],
                    "actor": key[2],
                    "bot": is_bot,
                    "tick": tick,
                    "ts_ms": ts,
                    "style": style,
                    "style_confidence": confidence,
                    "features": feature_vector(state, observation, style, under_fire, prev_forward, prev_right),
                    "labels": {
                        "move_forward": round(forward, 4),
                        "move_right": round(right, 4),
                        "jump": jump,
                    },
                }
                prev_forward, prev_right = forward, right
                handle.write(json.dumps(record, ensure_ascii=False) + "\n")
                frames += 1
                if is_bot:
                    bot_frames += 1
                else:
                    human_frames += 1
                if jump:
                    jump_frames += 1
                if style:
                    style_counts[style] += 1

    print(f"frames={frames} human={human_frames} bot={bot_frames} jumps={jump_frames} skipped={skipped}")
    if style_counts:
        print("styles=" + ", ".join(f"{k}:{v}" for k, v in sorted(style_counts.items())))
    if human_frames == 0 and not args.allow_bots_only:
        print("ERROR: no human movement frames found. Record real player games first, or pass "
              "--include-bots --allow-bots-only for a pipeline smoke test.", file=sys.stderr)
        return 2
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
