"""Build aligned state/action frames for offline behavior cloning.

Input is the telemetry written by the plugin. Output is one JSON object per
frame with a fixed feature vector and the human/bot action observed at the
same moment. This script is intentionally dependency-free.

The key input is ``input_raw``: a packet-level look/position frame captured
between server ticks. When it is absent (older recordings), the script falls
back to ``look_delta``.

Usage:
  python tools/analysis/build_behavior_dataset.py \
      --root plugins/Rounds/record_players_gameplay_for_training_bots \
      --out behavior_frames.jsonl

  # Bot-only smoke test of the pipeline (never used for a human policy):
  python tools/analysis/build_behavior_dataset.py --root ... --out ... \
      --include-bots --allow-bots-only
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from collections import defaultdict
from pathlib import Path

from telemetry_common import iter_events

FEATURES = [
    "bias",
    "distance",
    "yaw_error",
    "pitch_error",
    "target_angular_speed",
    "target_moving",
    "on_ground",
    "is_bot",
    "skill_factor",
    "current_angular_speed",
    "target_health_ratio",
    "style_aggressive_flanker",
    "style_tactical_sniper",
    "style_defensive_turtle",
    "style_erratic_brawler",
    "abs_yaw_error",
]

STYLES = [
    "AGGRESSIVE_FLANKER",
    "TACTICAL_SNIPER",
    "DEFENSIVE_TURTLE",
    "ERRATIC_BRAWLER",
]


def clamp(value: float, low: float, high: float) -> float:
    return max(low, min(high, value))


def target_angular_speed(target_pos, target_velocity) -> float:
    if not target_pos or not target_velocity:
        return 0.0
    px, py, pz = (float(v or 0.0) for v in target_pos[:3])
    vx, vy, vz = (float(v or 0.0) for v in target_velocity[:3])
    distance = max(0.5, math.sqrt(px * px + py * py + pz * pz))
    nx, ny, nz = px / distance, py / distance, pz / distance
    radial = vx * nx + vy * ny + vz * nz
    tx, ty, tz = vx - nx * radial, vy - ny * radial, vz - nz * radial
    tangential = math.sqrt(tx * tx + ty * ty + tz * tz)
    return math.degrees(math.atan2(tangential, distance))


def feature_vector(aim: dict, state: dict, observation: dict, style: str,
                   is_bot: bool, skill_factor: float, current_angular: float) -> list[float]:
    distance = float(aim.get("distance") or 0.0)
    yaw_error = float(aim.get("relative_yaw") or 0.0)
    pitch_error = float(aim.get("relative_pitch") or 0.0)
    angular = target_angular_speed(aim.get("target_pos"), aim.get("target_velocity"))
    target_moving = bool(aim.get("target_moving"))
    on_ground = bool(state.get("on_ground"))
    health = float(aim.get("target_health_ratio") or 1.0)
    style_key = (style or "").upper()
    values = [
        1.0,
        clamp(distance / 32.0, 0.0, 4.0),
        clamp(yaw_error / 180.0, -2.0, 2.0),
        clamp(pitch_error / 90.0, -2.0, 2.0),
        clamp(angular / 180.0, 0.0, 4.0),
        1.0 if target_moving else 0.0,
        1.0 if on_ground else 0.0,
        1.0 if is_bot else 0.0,
        clamp(skill_factor, 0.0, 1.0),
        clamp(current_angular / 180.0, 0.0, 4.0),
        clamp(health, 0.0, 1.0),
    ]
    for key in STYLES:
        values.append(1.0 if style_key == key else 0.0)
    values.append(abs(clamp(yaw_error / 180.0, -2.0, 2.0)))
    return values


def nearest(items: list[dict], ts: int, window_ms: int = 120) -> dict | None:
    best = None
    best_delta = window_ms + 1
    for item in items:
        item_ts = int(item.get("ts_ms") or 0)
        delta = abs(item_ts - ts)
        if delta < best_delta:
            best = item
            best_delta = delta
    return best if best_delta <= window_ms else None


def after(items: list[dict], ts: int, window_ms: int = 150) -> dict | None:
    for item in items:
        item_ts = int(item.get("ts_ms") or 0)
        if ts <= item_ts <= ts + window_ms:
            return item
    return None


def actor_style(key, profile: dict | None, observation: dict, events: list[dict]) -> tuple[str | None, float]:
    if profile:
        return profile.get("style_hint"), float(profile.get("style_confidence") or 0.0)
    hint = observation.get("style_hint")
    if hint:
        return hint, float(observation.get("style_confidence") or 0.0)
    bot_profile = observation.get("bot_profile") or {}
    playstyle = bot_profile.get("playstyle")
    if playstyle:
        return playstyle, 1.0
    return None, 0.0


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--include-bots", action="store_true")
    parser.add_argument("--allow-bots-only", action="store_true")
    parser.add_argument("--window-ms", type=int, default=150)
    parser.add_argument("--min-frames", type=int, default=0)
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
    frames = 0
    human_frames = 0
    bot_frames = 0
    skipped = 0
    style_counts: dict[str, int] = defaultdict(int)

    with args.out.open("w", encoding="utf-8") as handle:
        for key, actor_events in grouped.items():
            actor_events.sort(key=lambda e: (int(e.get("ts_ms") or 0), int(e.get("tick") or 0)))
            observations = [e for e in actor_events if e.get("type") == "observation"]
            if not observations:
                continue
            aims = [e for e in actor_events if e.get("type") == "aim_sample"]
            states = [e for e in actor_events if e.get("type") == "state"]
            moves = [e for e in actor_events if e.get("type") == "move_intent"]
            looks = [e for e in actor_events if e.get("type") == "look_delta"]
            raws = [e for e in actor_events if e.get("type") == "input_raw"]
            shots = [e for e in actor_events if e.get("type") == "shoot"]
            if not aims:
                continue
            game, round_number, actor = key
            profile = profiles.get(key)
            current_angular = 0.0
            actor_frames = 0
            for observation in observations:
                ts = int(observation.get("ts_ms") or 0)
                tick = int(observation.get("tick") or 0)
                aim = next((a for a in aims if int(a.get("tick") or 0) == tick), None)
                if aim is None:
                    aim = nearest(aims, ts, args.window_ms)
                if aim is None:
                    skipped += 1
                    continue
                if aim.get("target") is None:
                    skipped += 1
                    continue
                state = next((s for s in states if int(s.get("tick") or 0) == tick), None)
                if state is None:
                    state = nearest(states, ts, args.window_ms)
                if state is None:
                    skipped += 1
                    continue

                yaw_label = pitch_label = None
                raw = after(raws, ts, args.window_ms)
                if raw is not None and raw.get("has_rot"):
                    dt_ms = float(raw.get("dt_ms") or 0.0)
                    if 1.0 <= dt_ms <= 250.0:
                        scale = 50.0 / dt_ms
                        yaw_label = clamp(float(raw.get("dyaw") or 0.0) * scale, -60.0, 60.0)
                        pitch_label = clamp(float(raw.get("dpitch") or 0.0) * scale, -60.0, 60.0)
                if yaw_label is None:
                    look = after(looks, ts, args.window_ms)
                    if look is not None:
                        yaw_label = clamp(float(look.get("dyaw") or 0.0), -60.0, 60.0)
                        pitch_label = clamp(float(look.get("dpitch") or 0.0), -60.0, 60.0)
                if yaw_label is None:
                    skipped += 1
                    continue

                is_bot = bool(observation.get("bot"))
                bot_profile = observation.get("bot_profile") or {}
                level = float(bot_profile.get("level") or 0.0)
                skill_factor = level / 10.0 if is_bot else 0.0
                style, style_confidence = actor_style(key, profile, observation, actor_events)
                features = feature_vector(aim, state, observation, style, is_bot,
                                          skill_factor, current_angular)
                current_angular = abs(yaw_label) + abs(pitch_label)

                shoot = after(shots, ts, args.window_ms)
                move = after(moves, ts, args.window_ms)
                move_forward = move_right = 0.0
                if move:
                    dx = float(move.get("dx") or 0.0)
                    dz = float(move.get("dz") or 0.0)
                    yaw = math.radians(float(state.get("yaw") or 0.0))
                    fx, fz = -math.sin(yaw), math.cos(yaw)
                    rx, rz = -math.cos(yaw), -math.sin(yaw)
                    move_forward = clamp((dx * fx + dz * fz) * 20.0 / 5.0, -1.0, 1.0)
                    move_right = clamp((dx * rx + dz * rz) * 20.0 / 5.0, -1.0, 1.0)

                record = {
                    "schema": 1,
                    "game": game,
                    "round": round_number,
                    "actor": actor,
                    "bot": is_bot,
                    "tick": tick,
                    "ts_ms": ts,
                    "style": style,
                    "style_confidence": style_confidence,
                    "features": features,
                    "labels": {
                        "yaw": yaw_label,
                        "pitch": pitch_label,
                        "shoot": 1 if shoot is not None else 0,
                        "move_forward": move_forward,
                        "move_right": move_right,
                    },
                    "meta": {
                        "target": aim.get("target"),
                        "target_source": aim.get("target_source"),
                        "distance": aim.get("distance"),
                        "yaw_error": aim.get("relative_yaw"),
                        "pitch_error": aim.get("relative_pitch"),
                        "raw_input": raw is not None,
                    },
                }
                handle.write(json.dumps(record, ensure_ascii=False) + "\n")
                frames += 1
                actor_frames += 1
                if is_bot:
                    bot_frames += 1
                else:
                    human_frames += 1
                if style:
                    style_counts[style] += 1

    print(f"frames={frames} human={human_frames} bot={bot_frames} skipped={skipped}")
    if style_counts:
        print("styles=" + ", ".join(f"{k}:{v}" for k, v in sorted(style_counts.items())))
    if human_frames == 0 and not args.allow_bots_only:
        print("ERROR: no human frames found. Record real player games first, or pass "
              "--include-bots --allow-bots-only for a pipeline smoke test.", file=sys.stderr)
        return 2
    if frames < args.min_frames:
        print(f"ERROR: only {frames} frames, need at least {args.min_frames}", file=sys.stderr)
        return 3
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
