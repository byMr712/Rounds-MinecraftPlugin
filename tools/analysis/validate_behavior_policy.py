"""Validate a behavior_policy.json before copying it to a server.

Usage:
  python tools/analysis/validate_behavior_policy.py --policy behavior/behavior_policy.json
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

FEATURES = [
    "bias", "distance", "yaw_error", "pitch_error", "target_angular_speed",
    "target_moving", "on_ground", "is_bot", "skill_factor",
    "current_angular_speed", "target_health_ratio",
    "style_aggressive_flanker", "style_tactical_sniper",
    "style_defensive_turtle", "style_erratic_brawler", "abs_yaw_error",
]

MOVEMENT_FEATURES = [
    "bias", "hp_ratio", "ammo_ratio", "enemy_distance", "on_ground",
    "shield_active", "reloading", "inside_zone", "edge_distance",
    "prev_forward", "prev_right", "style_aggressive_flanker",
    "style_tactical_sniper", "style_defensive_turtle", "style_erratic_brawler",
]

GOAL_FEATURES = [
    "bias", "hp_ratio", "ammo_ratio", "enemy_distance", "under_fire",
    "on_ground", "shield_active", "reloading", "inside_zone", "edge_distance",
    "cover_nodes_8m", "nearest_cover_m", "style_aggressive_flanker",
    "style_tactical_sniper", "style_defensive_turtle", "style_erratic_brawler",
]


def check_weights(errors: list[str], label: str, values, expected: int) -> None:
    if not isinstance(values, list):
        errors.append(f"{label}: expected a list")
    elif len(values) != expected:
        errors.append(f"{label}: expected {expected} weights, got {len(values)}")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--policy", required=True, type=Path)
    parser.add_argument("--allow-bots-only", action="store_true")
    args = parser.parse_args()

    try:
        policy = json.loads(args.policy.read_text(encoding="utf-8-sig"))
    except Exception as exc:
        print(f"ERROR: cannot read {args.policy}: {exc}", file=sys.stderr)
        return 2

    errors: list[str] = []
    if policy.get("version") != 1:
        errors.append(f"unsupported version: {policy.get('version')}")
    if policy.get("feature_names") != FEATURES:
        errors.append("feature_names do not match LearnedBehavior.FEATURES")
    normalization = policy.get("normalization") or {}
    mean = normalization.get("mean")
    std = normalization.get("std")
    check_weights(errors, "normalization.mean", mean, len(FEATURES))
    check_weights(errors, "normalization.std", std, len(FEATURES))
    if isinstance(std, list):
        try:
            if any(float(v) <= 0.0 for v in std):
                errors.append("normalization.std contains zero or negative values")
        except (TypeError, ValueError):
            errors.append("normalization.std contains non-numeric values")

    def check_model(label: str, model) -> None:
        if not isinstance(model, dict):
            errors.append(f"{label}: missing model")
            return
        aim = model.get("aim") or {}
        check_weights(errors, f"{label}.aim.yaw_weights", aim.get("yaw_weights"), len(FEATURES))
        check_weights(errors, f"{label}.aim.pitch_weights", aim.get("pitch_weights"), len(FEATURES))
        if str(aim.get("distribution") or "").lower() == "gaussian":
            for key in ("yaw_std", "pitch_std"):
                try:
                    if float(aim.get(key) or 0.0) < 0.0:
                        errors.append(f"{label}.aim.{key}: must be non-negative")
                except (TypeError, ValueError):
                    errors.append(f"{label}.aim.{key}: non-numeric")

    check_model("global", policy.get("global"))
    styles = policy.get("styles") or {}
    for name, model in styles.items():
        check_model(f"styles.{name}", model)

    movement = policy.get("movement") or {}
    if movement:
        if movement.get("features") != MOVEMENT_FEATURES:
            errors.append("movement.features do not match LearnedBehavior.MOVEMENT_FEATURES")
        normalization = movement.get("normalization") or {}
        check_weights(errors, "movement.normalization.mean", normalization.get("mean"), len(MOVEMENT_FEATURES))
        check_weights(errors, "movement.normalization.std", normalization.get("std"), len(MOVEMENT_FEATURES))

        def check_movement_weights(label: str, weights) -> None:
            if not isinstance(weights, dict):
                errors.append(f"{label}: missing weights")
                return
            check_weights(errors, f"{label}.forward_weights", weights.get("forward_weights"), len(MOVEMENT_FEATURES))
            check_weights(errors, f"{label}.right_weights", weights.get("right_weights"), len(MOVEMENT_FEATURES))
            jump = weights.get("jump_weights")
            if jump not in ([], None):
                check_weights(errors, f"{label}.jump_weights", jump, len(MOVEMENT_FEATURES))

        check_movement_weights("movement.global", movement.get("global"))
        for name, weights in (movement.get("styles") or {}).items():
            check_movement_weights(f"movement.styles.{name}", weights)

    goals = policy.get("goals") or {}
    if goals:
        if goals.get("features") != GOAL_FEATURES:
            errors.append("goals.features do not match LearnedBehavior.GOAL_FEATURES")
        normalization = goals.get("normalization") or {}
        check_weights(errors, "goals.normalization.mean", normalization.get("mean"), len(GOAL_FEATURES))
        check_weights(errors, "goals.normalization.std", normalization.get("std"), len(GOAL_FEATURES))
        check_weights(errors, "goals.hold_weights", goals.get("hold_weights"), len(GOAL_FEATURES))
        check_weights(errors, "goals.retreat_weights", goals.get("retreat_weights"), len(GOAL_FEATURES))
        for key in ("hold_threshold", "retreat_threshold"):
            try:
                if not 0.0 <= float(goals.get(key) or 0.0) <= 1.0:
                    errors.append(f"goals.{key}: must be within 0..1")
            except (TypeError, ValueError):
                errors.append(f"goals.{key}: non-numeric")

    human_samples = int(policy.get("human_samples") or 0)
    if not policy.get("human_data") and not args.allow_bots_only:
        errors.append("human_data is false; pass --allow-bots-only only for a smoke test")
    if policy.get("human_data") and human_samples <= 0:
        errors.append("human_data is true but human_samples is zero")

    if errors:
        print("INVALID policy:")
        for error in errors:
            print(f"  - {error}")
        return 1
    print(f"OK: {args.policy}")
    goals_status = "none"
    if goals:
        goals_status = "gated"
        if goals.get("active"):
            modes = []
            if goals.get("hold_active"):
                modes.append("hold")
            if goals.get("retreat_active"):
                modes.append("retreat")
            goals_status = "+".join(modes) or "gated"
    print(f"human_data={bool(policy.get('human_data'))} human_samples={human_samples} "
          f"bot_samples={policy.get('bot_samples')} styles={len(styles)} "
          f"movement={'none' if not movement else ('active' if movement.get('active') else 'gated')} "
          f"goals={goals_status}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
