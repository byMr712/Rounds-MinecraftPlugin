"""Build aligned state/action frames with temporal history for offline behavior cloning.

Extracts real human (or bot for smoke tests) frames from Rounds telemetry with:
- Instantaneous geometry (distance, yaw/pitch error, target angular speed)
- Short temporal history (previous yaw/pitch error and previous yaw/pitch step)
- Combat context (on_ground, reloading, target_health_ratio, style one-hot)

Dropped legacy dead features ``is_bot`` and ``skill_factor`` to eliminate
train/serve skew.
"""

from __future__ import annotations

import argparse
import json
import math
import sys
from collections import defaultdict
from pathlib import Path

from telemetry_common import iter_events

AIM_FEATURES = [
    "distance",
    "yaw_error",
    "pitch_error",
    "prev_yaw_error",
    "prev_pitch_error",
    "prev_yaw_step",
    "prev_pitch_step",
    "abs_yaw_error",
    "abs_pitch_error",
    "target_angular_speed",
    "target_moving",
    "on_ground",
    "reloading",
    "target_health_ratio",
    "style_aggressive_flanker",
    "style_tactical_sniper",
    "style_defensive_turtle",
    "style_erratic_brawler",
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


def feature_vector(aim: dict, state: dict, style: str,
                   prev_yaw_error: float, prev_pitch_error: float,
                   prev_yaw_step: float, prev_pitch_step: float) -> list[float]:
    distance = float(aim.get("distance") or 0.0)
    yaw_error = clamp(float(aim.get("relative_yaw") or 0.0) / 180.0, -2.0, 2.0)
    pitch_error = clamp(float(aim.get("relative_pitch") or 0.0) / 90.0, -2.0, 2.0)
    prev_ye = clamp(prev_yaw_error / 180.0, -2.0, 2.0)
    prev_pe = clamp(prev_pitch_error / 90.0, -2.0, 2.0)
    prev_ys = clamp(prev_yaw_step / 60.0, -1.0, 1.0)
    prev_ps = clamp(prev_pitch_step / 60.0, -1.0, 1.0)
    angular = target_angular_speed(aim.get("target_pos"), aim.get("target_velocity"))
    target_moving = 1.0 if aim.get("target_moving") else 0.0
    on_ground = 1.0 if state.get("on_ground") else 0.0
    reloading = 1.0 if state.get("reloading") else 0.0
    health = clamp(float(aim.get("target_health_ratio") or 1.0), 0.0, 1.0)
    style_key = (style or "").upper()
    values = [
        clamp(distance / 32.0, 0.0, 4.0),
        yaw_error,
        pitch_error,
        prev_ye,
        prev_pe,
        prev_ys,
        prev_ps,
        abs(yaw_error),
        abs(pitch_error),
        clamp(angular / 180.0, 0.0, 4.0),
        target_moving,
        on_ground,
        reloading,
        health,
    ]
    for key in STYLES:
        values.append(1.0 if style_key == key else 0.0)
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
    frames = human_frames = bot_frames = skipped = 0
    style_counts: dict[str, int] = defaultdict(int)

    with args.out.open("w", encoding="utf-8") as handle:
        for key, actor_events in grouped.items():
            actor_events.sort(key=lambda e: (int(e.get("ts_ms") or 0), int(e.get("tick") or 0)))
            observations = [e for e in actor_events if e.get("type") == "observation"]
            if not observations:
                continue
            aims = [e for e in actor_events if e.get("type") == "aim_sample"]
            states = [e for e in actor_events if e.get("type") == "state"]
            looks = [e for e in actor_events if e.get("type") == "look_delta"]
            raws = [e for e in actor_events if e.get("type") == "input_raw"]
            shots = [e for e in actor_events if e.get("type") == "shoot"]
            if not aims:
                continue

            aim_by_tick = {int(a.get("tick") or 0): a for a in aims}
            state_by_tick = {int(s.get("tick") or 0): s for s in states}
            profile = profiles.get(key)
            prev_yaw_error = prev_pitch_error = 0.0
            prev_yaw_step = prev_pitch_step = 0.0
            last_target = None
            last_ts = -1

            for observation in observations:
                ts = int(observation.get("ts_ms") or 0)
                tick = int(observation.get("tick") or 0)
                aim = aim_by_tick.get(tick) or nearest(aims, ts, args.window_ms)
                if aim is None or aim.get("target") is None:
                    skipped += 1
                    continue
                state = state_by_tick.get(tick) or nearest(states, ts, args.window_ms)
                if state is None:
                    skipped += 1
                    continue

                yaw_label = pitch_label = None
                raw = after(raws, ts, args.window_ms)
                if raw is not None and raw.get("has_rot"):
                    dt_ms = float(raw.get("dt_ms") or 0.0)
                    if 10.0 <= dt_ms <= 200.0:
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

                target = aim.get("target")
                if target != last_target or (last_ts >= 0 and ts - last_ts > 350):
                    prev_yaw_error = float(aim.get("relative_yaw") or 0.0)
                    prev_pitch_error = float(aim.get("relative_pitch") or 0.0)
                    prev_yaw_step = 0.0
                    prev_pitch_step = 0.0

                is_bot = bool(observation.get("bot"))
                style, style_confidence = actor_style(key, profile, observation, actor_events)
                features = feature_vector(
                    aim, state, style,
                    prev_yaw_error, prev_pitch_error,
                    prev_yaw_step, prev_pitch_step,
                )
                shoot_event = after(shots, ts, 90)
                shoot_label = 1 if shoot_event is not None else 0

                record = {
                    "schema": 2,
                    "game": key[0],
                    "round": key[1],
                    "actor": key[2],
                    "bot": is_bot,
                    "tick": tick,
                    "ts_ms": ts,
                    "style": style,
                    "style_confidence": style_confidence,
                    "features": features,
                    "labels": {
                        "yaw": round(yaw_label, 4),
                        "pitch": round(pitch_label, 4),
                        "shoot": shoot_label,
                    },
                }
                handle.write(json.dumps(record, ensure_ascii=False) + "\n")
                frames += 1
                if is_bot:
                    bot_frames += 1
                else:
                    human_frames += 1
                if style:
                    style_counts[style] += 1

                prev_yaw_error = float(aim.get("relative_yaw") or 0.0)
                prev_pitch_error = float(aim.get("relative_pitch") or 0.0)
                prev_yaw_step = yaw_label
                prev_pitch_step = pitch_label
                last_target = target
                last_ts = ts

    print(f"frames={frames} human={human_frames} bot={bot_frames} skipped={skipped}")
    if style_counts:
        print("styles=" + ", ".join(f"{k}:{v}" for k, v in sorted(style_counts.items())))
    if human_frames == 0 and not args.allow_bots_only:
        print("ERROR: no human behavior frames found. Record real player games first, or pass "
              "--include-bots --allow-bots-only for a pipeline smoke test.", file=sys.stderr)
        return 2
    if frames < args.min_frames:
        print(f"ERROR: got {frames} frames, need at least {args.min_frames}.", file=sys.stderr)
        return 2
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
