"""Build human movement-goal frames for goal-conditioned bot decisions.

Instead of cloning a raw per-tick step, this labels what the human decided:
hold position, advance, strafe or retreat. Cover runs are folded into RETREAT;
the actual cover point is still chosen by the navmesh, which keeps collision
and parkour safety in the procedural layer.

Usage:
  python tools/analysis/build_goal_dataset.py \
      --root plugins/Rounds/record_players_gameplay_for_training_bots \
      --out goal_frames.jsonl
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

GOAL_FEATURES = [
    "bias",
    "hp_ratio",
    "ammo_ratio",
    "enemy_distance",
    "under_fire",
    "on_ground",
    "shield_active",
    "reloading",
    "inside_zone",
    "edge_distance",
    "cover_nodes_8m",
    "nearest_cover_m",
    "style_aggressive_flanker",
    "style_tactical_sniper",
    "style_defensive_turtle",
    "style_erratic_brawler",
]

GOALS = ["HOLD", "ADVANCE", "STRAFE", "RETREAT"]


def normalize_angle(angle: float) -> float:
    while angle > 180.0:
        angle -= 360.0
    while angle < -180.0:
        angle += 360.0
    return angle


def nearest_state(states: list[dict], ts: int, window_ms: int) -> dict | None:
    best = None
    best_delta = window_ms + 1
    for state in states:
        delta = abs(int(state.get("ts_ms") or 0) - ts)
        if delta < best_delta:
            best = state
            best_delta = delta
    return best if best_delta <= window_ms else None


def goal_label(state: dict, move: dict, observation: dict,
               under_fire: bool) -> str | None:
    speed = float(move.get("speed") or 0.0)
    hp = float(state.get("hp") or 0.0) / max(1.0, float(state.get("max_hp") or 20.0))
    if speed < 0.6:
        return "HOLD"
    enemies = observation.get("enemies") or []
    if not enemies:
        return None
    enemy_rel = float(enemies[0].get("relative_yaw") or 0.0)
    direction = move.get("direction_deg")
    if direction is None:
        return None
    yaw = float(state.get("yaw") or 0.0)
    move_rel = normalize_angle(float(direction) - yaw)
    approach = math.cos(math.radians(normalize_angle(move_rel - enemy_rel)))
    navmesh = observation.get("navmesh") or {}
    nearest_cover = navmesh.get("nearest_cover_m")
    if (isinstance(nearest_cover, (int, float)) and float(nearest_cover) <= 2.5
            and hp < 0.7 and approach < 0.45):
        return "RETREAT"
    if approach < -0.25:
        return "RETREAT"
    if abs(approach) <= 0.25:
        return "STRAFE"
    return "ADVANCE"


def feature_vector(state: dict, observation: dict, style: str,
                   under_fire: bool) -> list[float]:
    hp = float(state.get("hp") or 0.0) / max(1.0, float(state.get("max_hp") or 20.0))
    max_ammo = float(state.get("max_ammo") or 0.0)
    ammo = float(state.get("ammo") or 0.0) / max_ammo if max_ammo > 0.0 else 1.0
    enemies = observation.get("enemies") or []
    distance = float(enemies[0].get("distance") or 0.0) if enemies else 0.0
    terrain = ((observation.get("world_context") or {}).get("terrain") or {})
    navmesh = observation.get("navmesh") or {}
    covers = navmesh.get("cover_nodes_8m")
    nearest_cover = navmesh.get("nearest_cover_m")
    edge = float(navmesh.get("distance_to_edge") or 0.0)
    style_key = (style or "").upper()
    values = [
        1.0,
        clamp(hp, 0.0, 1.0),
        clamp(ammo, 0.0, 1.0),
        clamp(distance / 32.0, 0.0, 4.0),
        1.0 if under_fire else 0.0,
        1.0 if state.get("on_ground") else 0.0,
        1.0 if state.get("shield_active") else 0.0,
        1.0 if state.get("reloading") else 0.0,
        1.0 if terrain.get("inside_zone") else 0.0,
        clamp(edge / 20.0, 0.0, 2.0),
        clamp(float(covers) / 4.0, 0.0, 2.0) if isinstance(covers, (int, float)) else 0.0,
        clamp(float(nearest_cover) / 8.0, 0.0, 2.0) if isinstance(nearest_cover, (int, float)) else 2.0,
    ]
    for key in STYLES:
        values.append(1.0 if style_key == key else 0.0)
    return values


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
    frames = human_frames = bot_frames = skipped = 0
    counts: dict[str, int] = defaultdict(int)
    style_counts: dict[str, int] = defaultdict(int)
    with args.out.open("w", encoding="utf-8") as handle:
        for key, actor_events in grouped.items():
            actor_events.sort(key=lambda e: (int(e.get("ts_ms") or 0), int(e.get("tick") or 0)))
            observations = [e for e in actor_events if e.get("type") == "observation"]
            states = [e for e in actor_events if e.get("type") == "state"]
            moves = [e for e in actor_events if e.get("type") == "move_intent"]
            if not observations or not states or not moves:
                continue
            state_by_tick = {int(e.get("tick") or 0): e for e in states}
            for observation in observations:
                tick = int(observation.get("tick") or 0)
                ts = int(observation.get("ts_ms") or 0)
                state = state_by_tick.get(tick) or nearest_state(states, ts, args.window_ms)
                move = after(moves, ts, args.window_ms)
                if state is None or move is None:
                    skipped += 1
                    continue
                previous = state_by_tick.get(tick - 20)
                under_fire = False
                if previous is not None:
                    drop = float(previous.get("hp") or 0.0) - float(state.get("hp") or 0.0)
                    under_fire = drop > 0.01
                label = goal_label(state, move, observation, under_fire)
                if label is None:
                    skipped += 1
                    continue
                is_bot = bool(observation.get("bot"))
                style, confidence = actor_style(key, profiles.get(key), observation, actor_events)
                record = {
                    "schema": 1,
                    "game": key[0],
                    "round": key[1],
                    "actor": key[2],
                    "bot": is_bot,
                    "tick": tick,
                    "ts_ms": ts,
                    "style": style,
                    "style_confidence": confidence,
                    "features": feature_vector(state, observation, style, under_fire),
                    "label": label,
                    "meta": {
                        "speed": move.get("speed"),
                        "enemy_distance": (observation.get("enemies") or [{}])[0].get("distance"),
                        "under_fire": under_fire,
                    },
                }
                handle.write(json.dumps(record, ensure_ascii=False) + "\n")
                frames += 1
                counts[label] += 1
                if is_bot:
                    bot_frames += 1
                else:
                    human_frames += 1
                if style:
                    style_counts[style] += 1

    print(f"frames={frames} human={human_frames} bot={bot_frames} skipped={skipped}")
    print("goals=" + ", ".join(f"{k}:{counts[k]}" for k in GOALS))
    if style_counts:
        print("styles=" + ", ".join(f"{k}:{v}" for k, v in sorted(style_counts.items())))
    if human_frames == 0 and not args.allow_bots_only:
        print("ERROR: no human goal frames found. Record real player games first, or pass "
              "--include-bots --allow-bots-only for a pipeline smoke test.", file=sys.stderr)
        return 2
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
