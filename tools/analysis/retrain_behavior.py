"""Rebuild the behaviour policy from a telemetry root in one command.

Usage:
    py tools/analysis/retrain_behavior.py --root <telemetry root>
    py tools/analysis/retrain_behavior.py --root <telemetry root> --deploy <behavior dir>

The root is the plugin's ``record_players_gameplay_for_training_bots`` folder.
Steps: build frames, train the aim/shoot policy, validate it, then optionally
copy it to the server's ``behavior`` directory. Only real human frames are used;
bots are excluded by the dataset builder.
"""

from __future__ import annotations

import argparse
import shutil
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent


def run(script: str, args: list[str]) -> int:
    command = [sys.executable, str(HERE / script), *args]
    print(f"$ {' '.join(command)}", flush=True)
    return subprocess.call(command)


def main() -> int:
    parser = argparse.ArgumentParser(description="Rebuild the behaviour policy from telemetry.")
    parser.add_argument("--root", required=True, type=Path,
                        help="telemetry root (record_players_gameplay_for_training_bots)")
    parser.add_argument("--out-dir", type=Path, default=Path("build"))
    parser.add_argument("--l2", type=float, default=0.001)
    parser.add_argument("--min-style-samples", type=int, default=120)
    parser.add_argument("--deploy", type=Path,
                        help="plugin behavior directory; the policy is copied only after validation")
    args = parser.parse_args()

    root = args.root.resolve()
    if not root.is_dir():
        print(f"telemetry root not found: {root}")
        return 2

    out_dir = args.out_dir.resolve()
    out_dir.mkdir(parents=True, exist_ok=True)
    frames = out_dir / "behavior_frames.jsonl"
    movement_frames = out_dir / "movement_frames.jsonl"
    goal_frames = out_dir / "goal_frames.jsonl"
    policy = out_dir / "behavior_policy.json"
    profile = out_dir / "behavior_profile.yml"

    if run("build_behavior_dataset.py", ["--root", str(root), "--out", str(frames)]):
        print("dataset build failed: no human frames?")
        return 1
    if not frames.exists() or frames.stat().st_size == 0:
        print("dataset is empty; nothing to train")
        return 1
    # Movement is optional: an older telemetry archive may not produce frames.
    run("build_movement_dataset.py", ["--root", str(root), "--out", str(movement_frames)])
    run("build_goal_dataset.py", ["--root", str(root), "--out", str(goal_frames)])

    train_args = [
        "--frames", str(frames),
        "--out", str(policy),
        "--profile-out", str(profile),
        "--source-root", str(root),
        "--l2", str(args.l2),
        "--min-style-samples", str(args.min_style_samples),
    ]
    if movement_frames.exists() and movement_frames.stat().st_size > 0:
        train_args += ["--movement-frames", str(movement_frames)]
    if goal_frames.exists() and goal_frames.stat().st_size > 0:
        train_args += ["--goal-frames", str(goal_frames)]

    if run("train_behavior_model.py", train_args):
        print("training failed")
        return 1

    if run("validate_behavior_policy.py", ["--policy", str(policy)]):
        print("policy failed validation; existing deployed policy was left untouched")
        return 1

    print(f"policy:  {policy}")
    print(f"profile: {profile}")

    if args.deploy:
        target = args.deploy.resolve()
        target.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(policy, target / "behavior_policy.json")
        print(f"deployed: {target / 'behavior_policy.json'}")
        print("reload on the server with /rbot policy reload")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
