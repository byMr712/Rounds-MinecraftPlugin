"""Validate a version-2 MLP behavior_policy.json before deploying it to a server."""

from __future__ import annotations

import argparse
import json
import math
import sys
from pathlib import Path

from build_behavior_dataset import AIM_FEATURES
from build_goal_dataset import GOAL_FEATURES
from build_movement_dataset import MOVEMENT_FEATURES


def check_network(errors: list[str], label: str, net, in_dim: int, out_dim: int) -> None:
    if not isinstance(net, dict):
        errors.append(f"{label}: missing network object")
        return
    if net.get("in_dim") != in_dim or net.get("out_dim") != out_dim:
        errors.append(f"{label}: expected dims ({in_dim}->{out_dim}), got ({net.get('in_dim')}->{net.get('out_dim')})")
    layers = net.get("layers")
    if not isinstance(layers, list) or not layers:
        errors.append(f"{label}: missing layers")
        return
    prev = in_dim
    for idx, layer in enumerate(layers):
        w = layer.get("w")
        b = layer.get("b")
        if not isinstance(w, list) or not isinstance(b, list) or len(w) != len(b):
            errors.append(f"{label}.layers[{idx}]: invalid w/b shapes")
            return
        for row in w:
            if not isinstance(row, list) or len(row) != prev:
                errors.append(f"{label}.layers[{idx}]: row width expected {prev}")
                return
            if any(not math.isfinite(float(v)) for v in row):
                errors.append(f"{label}.layers[{idx}]: non-finite weight")
                return
        if any(not math.isfinite(float(v)) for v in b):
            errors.append(f"{label}.layers[{idx}]: non-finite bias")
            return
        prev = len(b)
    if prev != out_dim:
        errors.append(f"{label}: final layer width {prev} != {out_dim}")


def check_norm(errors: list[str], label: str, norm, expected: int) -> None:
    if not isinstance(norm, dict):
        errors.append(f"{label}: missing normalization")
        return
    mean = norm.get("mean")
    std = norm.get("std")
    if not isinstance(mean, list) or len(mean) != expected:
        errors.append(f"{label}.mean: expected {expected}")
    if not isinstance(std, list) or len(std) != expected:
        errors.append(f"{label}.std: expected {expected}")
    elif any(float(v) <= 0.0 or not math.isfinite(float(v)) for v in std):
        errors.append(f"{label}.std: contains invalid values")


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
    if policy.get("version") != 2:
        errors.append(f"expected policy version 2, got {policy.get('version')}")

    aim = policy.get("aim")
    if not isinstance(aim, dict):
        errors.append("aim: missing section")
    else:
        if aim.get("features") != AIM_FEATURES:
            errors.append("aim.features mismatch")
        check_norm(errors, "aim.normalization", aim.get("normalization"), len(AIM_FEATURES))
        check_network(errors, "aim.network", aim.get("network"), len(AIM_FEATURES), 2)
        shoot = aim.get("shoot") or {}
        if shoot.get("network") is not None:
            check_network(errors, "aim.shoot.network", shoot.get("network"), len(AIM_FEATURES), 1)

    movement = policy.get("movement")
    if movement is not None:
        if movement.get("features") != MOVEMENT_FEATURES:
            errors.append("movement.features mismatch")
        check_norm(errors, "movement.normalization", movement.get("normalization"), len(MOVEMENT_FEATURES))
        check_network(errors, "movement.network", movement.get("network"), len(MOVEMENT_FEATURES), 2)
        if movement.get("jump_network") is not None:
            check_network(errors, "movement.jump_network", movement.get("jump_network"), len(MOVEMENT_FEATURES), 1)

    goals = policy.get("goals")
    if goals is not None:
        if goals.get("features") != GOAL_FEATURES:
            errors.append("goals.features mismatch")
        check_norm(errors, "goals.normalization", goals.get("normalization"), len(GOAL_FEATURES))
        check_network(errors, "goals.network", goals.get("network"), len(GOAL_FEATURES), 2)

    human_samples = int(policy.get("human_samples") or 0)
    if not policy.get("human_data") and not args.allow_bots_only:
        errors.append("human_data is false; pass --allow-bots-only only for a smoke test")
    if policy.get("human_data") and human_samples <= 0:
        errors.append("human_data is true but human_samples is zero")

    if errors:
        print("INVALID policy:")
        for e in errors:
            print(f"  - {e}")
        return 1

    print(f"OK: {args.policy} (v2 MLP)")
    print(f"human_data={bool(policy.get('human_data'))} human_samples={human_samples} "
          f"bot_samples={policy.get('bot_samples')} "
          f"shoot_active={bool((aim or {}).get('shoot', {}).get('active'))} "
          f"movement={'none' if not movement else ('active' if movement.get('active') else 'gated')} "
          f"jump_active={bool((movement or {}).get('jump_active'))} "
          f"goals={'none' if not goals else ('active' if goals.get('active') else 'gated')}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
