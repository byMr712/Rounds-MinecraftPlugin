"""Train a small behavior-cloning policy from aligned telemetry frames.

The exported JSON is evaluated by ``com.rounds.bot.LearnedBehavior`` and
contains only linear weights, normalization and residual noise. It is not a
neural network and it never trains inside a server tick.

Usage:
  python tools/analysis/train_behavior_model.py \
      --frames behavior_frames.jsonl \
      --out behavior/behavior_policy.json \
      --profile-out behavior/behavior_profile.yml

Bot-only smoke test:
  python tools/analysis/train_behavior_model.py --frames ... --out ... \
      --allow-bots-only
"""

from __future__ import annotations

import argparse
import json
import math
import statistics
import sys
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

try:
    import numpy as np
except ImportError:  # pragma: no cover - fallback for clean machines
    np = None

from telemetry_common import iter_events, ks_statistic, percentile, wasserstein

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

MOVEMENT_FEATURES = [
    "bias",
    "hp_ratio",
    "ammo_ratio",
    "enemy_distance",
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

# Empirical residual quantiles preserve human heavy tails and flicks better
# than a single Gaussian.
QUANTILES = [0.0, 0.01, 0.05, 0.10, 0.25, 0.50, 0.75, 0.90, 0.95, 0.99, 1.0]


def finite(value: float, fallback: float = 0.0) -> float:
    return float(value) if math.isfinite(float(value)) else fallback


def load_frames(path: Path) -> list[dict]:
    frames = []
    with path.open("r", encoding="utf-8-sig") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            record = json.loads(line)
            values = record.get("features")
            labels = record.get("labels") or {}
            if not isinstance(values, list) or len(values) != len(FEATURES):
                continue
            if labels.get("yaw") is None or labels.get("pitch") is None:
                continue
            frames.append(record)
    return frames


def load_movement_frames(path: Path) -> list[dict]:
    frames = []
    with path.open("r", encoding="utf-8-sig") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            record = json.loads(line)
            values = record.get("features")
            labels = record.get("labels") or {}
            if not isinstance(values, list) or len(values) != len(MOVEMENT_FEATURES):
                continue
            if labels.get("move_forward") is None or labels.get("move_right") is None:
                continue
            frames.append(record)
    return frames


def load_goal_frames(path: Path) -> list[dict]:
    frames = []
    with path.open("r", encoding="utf-8-sig") as handle:
        for line in handle:
            line = line.strip()
            if not line:
                continue
            record = json.loads(line)
            values = record.get("features")
            if not isinstance(values, list) or len(values) != len(GOAL_FEATURES):
                continue
            if record.get("label") not in GOALS:
                continue
            frames.append(record)
    return frames


def split_by_actor(frames: list[dict], seed: int = 42) -> tuple[list[dict], list[dict]]:
    actors = sorted({str(frame.get("actor")) for frame in frames})
    if len(frames) < 10:
        # Tiny smoke-test datasets cannot form a meaningful held-out split.
        return frames, frames
    if len(actors) <= 1:
        index = int(len(frames) * 0.8)
        return frames[:index], frames[index:]
    import random
    rng = random.Random(seed)
    rng.shuffle(actors)
    validation_actors = set(actors[:max(1, len(actors) // 5)])
    train = [f for f in frames if str(f.get("actor")) not in validation_actors]
    validation = [f for f in frames if str(f.get("actor")) in validation_actors]
    if not train or not validation:
        index = int(len(frames) * 0.8)
        return frames[:index], frames[index:]
    return train, validation


def standardize(train_x, validation_x):
    if np is None:
        count = len(train_x)
        means = [sum(row[i] for row in train_x) / count for i in range(len(FEATURES))]
        stds = []
        for i in range(len(FEATURES)):
            variance = sum((row[i] - means[i]) ** 2 for row in train_x) / count
            stds.append(math.sqrt(variance) or 1.0)
    else:
        matrix = np.asarray(train_x, dtype=np.float64)
        if matrix.ndim == 1:
            matrix = matrix.reshape(1, -1)
        means = matrix.mean(axis=0).tolist()
        stds = matrix.std(axis=0).tolist()
        if not isinstance(means, list):
            means = [float(means)] * len(FEATURES)
        if not isinstance(stds, list):
            stds = [float(stds)] * len(FEATURES)
    # Keep the intercept column as a real intercept.
    means[0] = 0.0
    stds[0] = 1.0
    for i in range(len(stds)):
        if not math.isfinite(stds[i]) or stds[i] < 1e-6:
            stds[i] = 1.0
    if np is None:
        def transform(rows):
            return [[(row[i] - means[i]) / stds[i] for i in range(len(FEATURES))] for row in rows]
    else:
        def transform(rows):
            matrix = np.asarray(rows, dtype=np.float64)
            return (matrix - np.asarray(means)) / np.asarray(stds)
    return means, stds, transform(train_x), transform(validation_x)


def ridge(train_x, train_y, l2: float):
    if np is not None:
        x = np.asarray(train_x, dtype=np.float64)
        y = np.asarray(train_y, dtype=np.float64)
        identity = np.eye(x.shape[1])
        return np.linalg.solve(x.T @ x + l2 * identity, x.T @ y)
    # Fallback gradient descent for environments without NumPy.
    n = len(train_x)
    dimensions = len(train_x[0])
    weights = [0.0] * dimensions
    for _ in range(1200):
        predictions = [sum(weights[j] * row[j] for j in range(dimensions)) for row in train_x]
        gradient = [0.0] * dimensions
        for row, prediction, target in zip(train_x, predictions, train_y):
            error = prediction - target
            for j in range(dimensions):
                gradient[j] += 2.0 * error * row[j] / n
        for j in range(dimensions):
            gradient[j] += 2.0 * l2 * weights[j]
            weights[j] -= 0.05 * gradient[j]
    return weights


def gaussian_nll(y, mu, log_std) -> float:
    residual = (y - mu) / np.exp(log_std)
    return float(np.mean(0.5 * residual * residual + log_std + 0.5 * math.log(2.0 * math.pi)))


def logistic(train_x, train_y, l2: float, epochs: int = 800):
    if np is None:
        return None
    x = np.asarray(train_x, dtype=np.float64)
    y = np.asarray(train_y, dtype=np.float64)
    positives = float(y.sum())
    if positives < 5:
        return None
    negatives = float(len(y) - positives)
    positive_weight = min(10.0, max(1.0, negatives / max(1.0, positives)))
    weights = np.zeros(x.shape[1], dtype=np.float64)
    learning_rate = 0.25
    for _ in range(epochs):
        logits = x @ weights
        logits = np.clip(logits, -30.0, 30.0)
        predictions = 1.0 / (1.0 + np.exp(-logits))
        sample_weights = np.where(y > 0.5, positive_weight, 1.0)
        gradient = x.T @ ((predictions - y) * sample_weights) / len(y) + l2 * weights
        weights -= learning_rate * gradient
    return weights


def sigmoid(value: float) -> float:
    value = max(-30.0, min(30.0, value))
    return 1.0 / (1.0 + math.exp(-value))


def auc_score(scores: list[float], labels: list[int]) -> float | None:
    positives = [s for s, y in zip(scores, labels) if y > 0.5]
    negatives = [s for s, y in zip(scores, labels) if y <= 0.5]
    if not positives or not negatives:
        return None
    wins = 0.0
    for positive in positives:
        for negative in negatives:
            if positive > negative:
                wins += 1.0
            elif positive == negative:
                wins += 0.5
    return wins / (len(positives) * len(negatives))


def dot(weights, row) -> float:
    return sum(float(w) * float(v) for w, v in zip(weights, row))


def train_model(frames: list[dict], l2: float):
    if not frames:
        return None
    train, validation = split_by_actor(frames)
    train_x_raw = [f["features"] for f in train]
    validation_x_raw = [f["features"] for f in validation]
    means, stds, train_x, validation_x = standardize(train_x_raw, validation_x_raw)
    yaw = [finite(f["labels"]["yaw"]) / 180.0 for f in train]
    pitch = [finite(f["labels"]["pitch"]) / 90.0 for f in train]
    yaw_weights = ridge(train_x, yaw, l2)
    pitch_weights = ridge(train_x, pitch, l2)

    yaw_std = pitch_std = 0.0
    yaw_quantiles: list[float] = []
    pitch_quantiles: list[float] = []
    yaw_mae = pitch_mae = baseline_yaw = baseline_pitch = 0.0
    yaw_nll = pitch_nll = 0.0
    yaw_ks = pitch_ks = 0.0
    yaw_wasserstein = pitch_wasserstein = 0.0

    if np is not None:
        validation_yaw = np.asarray([finite(f["labels"]["yaw"]) for f in validation], dtype=np.float64)
        validation_pitch = np.asarray([finite(f["labels"]["pitch"]) for f in validation], dtype=np.float64)
        x_val = np.asarray(validation_x, dtype=np.float64)
        yaw_mu = x_val @ yaw_weights
        pitch_mu = x_val @ pitch_weights
        predicted_yaw = yaw_mu * 180.0
        predicted_pitch = pitch_mu * 90.0

        if len(validation_yaw):
            yaw_residuals = (validation_yaw / 180.0) - yaw_mu
            pitch_residuals = (validation_pitch / 90.0) - pitch_mu
            yaw_std = float(np.std(yaw_residuals))
            pitch_std = float(np.std(pitch_residuals))
            yaw_quantiles = [float(np.quantile(yaw_residuals, q)) for q in QUANTILES]
            pitch_quantiles = [float(np.quantile(pitch_residuals, q)) for q in QUANTILES]
            yaw_mae = float(np.mean(np.abs(predicted_yaw - validation_yaw)))
            pitch_mae = float(np.mean(np.abs(predicted_pitch - validation_pitch)))
            baseline_yaw = float(np.mean(np.abs(validation_yaw)))
            baseline_pitch = float(np.mean(np.abs(validation_pitch)))
            yaw_logstd = np.full_like(yaw_mu, math.log(max(1e-4, yaw_std)))
            pitch_logstd = np.full_like(pitch_mu, math.log(max(1e-4, pitch_std)))
            yaw_nll = gaussian_nll(validation_yaw / 180.0, yaw_mu, yaw_logstd)
            pitch_nll = gaussian_nll(validation_pitch / 90.0, pitch_mu, pitch_logstd)
            rng = np.random.default_rng(42)
            if yaw_quantiles and pitch_quantiles:
                sampled_yaw = (yaw_mu + np.interp(rng.random(len(yaw_mu)), QUANTILES, yaw_quantiles)) * 180.0
                sampled_pitch = (pitch_mu + np.interp(rng.random(len(pitch_mu)), QUANTILES, pitch_quantiles)) * 90.0
            else:
                sampled_yaw = rng.normal(yaw_mu, max(1e-4, yaw_std)) * 180.0
                sampled_pitch = rng.normal(pitch_mu, max(1e-4, pitch_std)) * 90.0
            yaw_ks = ks_statistic(validation_yaw, sampled_yaw) or 0.0
            pitch_ks = ks_statistic(validation_pitch, sampled_pitch) or 0.0
            yaw_wasserstein = wasserstein(validation_yaw, sampled_yaw) or 0.0
            pitch_wasserstein = wasserstein(validation_pitch, sampled_pitch) or 0.0

    shoot_labels = [int(f["labels"].get("shoot") or 0) for f in train]
    shoot_weights = logistic(train_x, shoot_labels, l2)
    shoot_metrics = {}
    if shoot_weights is not None:
        validation_scores = [sigmoid(dot(shoot_weights, row)) for row in validation_x]
        validation_labels = [int(f["labels"].get("shoot") or 0) for f in validation]
        if validation_labels:
            correct = sum(1 for score, label in zip(validation_scores, validation_labels)
                          if (score >= 0.5) == (label > 0.5))
            shoot_metrics = {
                "accuracy": round(correct / len(validation_labels), 4),
                "positive_rate": round(sum(validation_labels) / len(validation_labels), 4),
                "auc": round(auc_score(validation_scores, validation_labels) or 0.0, 4),
            }

    model = {
        "aim": {
            "yaw_weights": [float(v) for v in yaw_weights],
            "pitch_weights": [float(v) for v in pitch_weights],
            "distribution": "empirical" if yaw_quantiles and pitch_quantiles else "gaussian",
            "yaw_std": round(yaw_std, 6),
            "pitch_std": round(pitch_std, 6),
            "yaw_quantiles": [round(v, 6) for v in yaw_quantiles],
            "pitch_quantiles": [round(v, 6) for v in pitch_quantiles],
            "yaw_residual_std": round(yaw_std, 6),
            "pitch_residual_std": round(pitch_std, 6),
        },
        "shoot": {
            "weights": [float(v) for v in shoot_weights] if shoot_weights is not None else [],
            "bias": 0.0,
        },
    }
    metrics = {
        "frames": len(frames),
        "train_frames": len(train),
        "validation_frames": len(validation),
        "yaw_mae_deg": round(float(yaw_mae), 4),
        "pitch_mae_deg": round(float(pitch_mae), 4),
        "baseline_yaw_mae_deg": round(float(baseline_yaw), 4),
        "baseline_pitch_mae_deg": round(float(baseline_pitch), 4),
        "yaw_nll": round(float(yaw_nll), 4),
        "pitch_nll": round(float(pitch_nll), 4),
        "yaw_std_deg_mean": round(float(yaw_std * 180.0), 4),
        "pitch_std_deg_mean": round(float(pitch_std * 90.0), 4),
        "yaw_distribution_ks": round(float(yaw_ks), 4),
        "pitch_distribution_ks": round(float(pitch_ks), 4),
        "yaw_distribution_wasserstein": round(float(yaw_wasserstein), 4),
        "pitch_distribution_wasserstein": round(float(pitch_wasserstein), 4),
        "shoot": shoot_metrics,
    }
    return model, means, stds, metrics

def normalized(rows: list[list[float]], means: list[float], stds: list[float]) -> list[list[float]]:
    return [
        [(float(v) - m) / (s if s > 1e-6 else 1.0) for v, m, s in zip(row, means, stds)]
        for row in rows
    ]


def train_movement(frames: list[dict], l2: float, min_style_samples: int):
    if not frames:
        return None
    train, validation = split_by_actor(frames)
    means, stds, train_x, validation_x = standardize(
        [f["features"] for f in train], [f["features"] for f in validation])

    def weights(subset_x, subset_y_forward, subset_y_right, subset_y_jump):
        jump_weights = logistic(subset_x, subset_y_jump, l2)
        return {
            "forward_weights": [float(v) for v in ridge(subset_x, subset_y_forward, l2)],
            "right_weights": [float(v) for v in ridge(subset_x, subset_y_right, l2)],
            "jump_weights": [float(v) for v in jump_weights] if jump_weights is not None else [],
        }

    forward = [finite(f["labels"]["move_forward"]) for f in train]
    right = [finite(f["labels"]["move_right"]) for f in train]
    jump = [int(f["labels"].get("jump") or 0) for f in train]
    global_weights = weights(train_x, forward, right, jump)

    forward_mae = right_mae = baseline_forward = baseline_right = 0.0
    persistence_forward = persistence_right = 0.0
    jump_metrics = {}
    still_human = still_predicted = 0.0
    if np is not None and validation:
        x_val = np.asarray(validation_x, dtype=np.float64)
        v_forward = np.asarray([finite(f["labels"]["move_forward"]) for f in validation])
        v_right = np.asarray([finite(f["labels"]["move_right"]) for f in validation])
        prev_forward = np.asarray([finite(f["features"][9]) for f in validation])
        prev_right = np.asarray([finite(f["features"][10]) for f in validation])
        pred_forward = x_val @ np.asarray(global_weights["forward_weights"])
        pred_right = x_val @ np.asarray(global_weights["right_weights"])
        forward_mae = float(np.mean(np.abs(pred_forward - v_forward)))
        right_mae = float(np.mean(np.abs(pred_right - v_right)))
        baseline_forward = float(np.mean(np.abs(v_forward)))
        baseline_right = float(np.mean(np.abs(v_right)))
        # "Keep doing what you were doing" is the honest baseline for movement.
        persistence_forward = float(np.mean(np.abs(prev_forward - v_forward)))
        persistence_right = float(np.mean(np.abs(prev_right - v_right)))
        still_human = float(np.mean((np.abs(v_forward) < 0.05) & (np.abs(v_right) < 0.05)))
        still_predicted = float(np.mean((np.abs(pred_forward) < 0.05) & (np.abs(pred_right) < 0.05)))
        if global_weights["jump_weights"]:
            scores = [sigmoid(dot(global_weights["jump_weights"], row)) for row in validation_x]
            labels = [int(f["labels"].get("jump") or 0) for f in validation]
            if labels:
                correct = sum(1 for s, y in zip(scores, labels) if (s >= 0.5) == (y > 0.5))
                jump_metrics = {
                    "accuracy": round(correct / len(labels), 4),
                    "positive_rate": round(sum(labels) / len(labels), 4),
                    "auc": round(auc_score(scores, labels) or 0.0, 4),
                }

    styles = {}
    for style in STYLES:
        subset = [f for f in frames if (f.get("style") or "").upper() == style]
        if len(subset) < min_style_samples:
            continue
        subset_train = normalized([f["features"] for f in subset], means, stds)
        styles[style] = weights(
            subset_train,
            [finite(f["labels"]["move_forward"]) for f in subset],
            [finite(f["labels"]["move_right"]) for f in subset],
            [int(f["labels"].get("jump") or 0) for f in subset],
        )

    model = {
        "features": MOVEMENT_FEATURES,
        "normalization": {
            "mean": [round(float(v), 6) for v in means],
            "std": [round(float(v), 6) for v in stds],
        },
        "global": global_weights,
        "styles": styles,
    }
    metrics = {
        "frames": len(frames),
        "train_frames": len(train),
        "validation_frames": len(validation),
        "forward_mae": round(float(forward_mae), 4),
        "right_mae": round(float(right_mae), 4),
        "baseline_forward_mae": round(float(baseline_forward), 4),
        "baseline_right_mae": round(float(baseline_right), 4),
        "persistence_forward_mae": round(float(persistence_forward), 4),
        "persistence_right_mae": round(float(persistence_right), 4),
        "still_share_human": round(float(still_human), 4),
        "still_share_predicted": round(float(still_predicted), 4),
        "jump": jump_metrics,
    }
    forward_gain = 1.0 - forward_mae / baseline_forward if baseline_forward > 1e-9 else 0.0
    right_gain = 1.0 - right_mae / baseline_right if baseline_right > 1e-9 else 0.0
    jump_auc = float(jump_metrics.get("auc") or 0.0)
    metrics["forward_gain"] = round(forward_gain, 4)
    metrics["right_gain"] = round(right_gain, 4)
    # A movement head only ships when it clearly beats both the zero baseline
    # and plain momentum. Otherwise the procedural navigation is better.
    beats_momentum = (persistence_forward > 1e-9 and persistence_right > 1e-9
                      and forward_mae <= persistence_forward * 0.98
                      and right_mae <= persistence_right * 0.98)
    model["active"] = bool(beats_momentum)
    model["jump_active"] = bool(jump_auc >= 0.55)
    metrics["active"] = model["active"]
    metrics["jump_active"] = model["jump_active"]
    return model, metrics


def train_goals(frames: list[dict], l2: float):
    """Train the two decisions the bot actually uses: pause and retreat.

    A softmax over four goals collapses to the majority class on this data,
    while independent binary heads keep usable probabilities for the rare but
    important retreat decision.
    """
    if np is None or not frames:
        return None
    train, validation = split_by_actor(frames)
    means, stds, train_x, validation_x = standardize(
        [f["features"] for f in train], [f["features"] for f in validation])
    hold_weights = logistic(train_x, [1 if f["label"] == "HOLD" else 0 for f in train], l2)
    retreat_weights = logistic(train_x, [1 if f["label"] == "RETREAT" else 0 for f in train], l2)
    if hold_weights is None or retreat_weights is None:
        return None

    def head_metrics(weights, label: str, threshold: float) -> dict:
        scores = [sigmoid(dot(weights, row)) for row in validation_x]
        truth = [1 if f["label"] == label else 0 for f in validation]
        predicted = [1 if score >= threshold else 0 for score in scores]
        tp = sum(1 for p, y in zip(predicted, truth) if p and y)
        fp = sum(1 for p, y in zip(predicted, truth) if p and not y)
        fn = sum(1 for p, y in zip(predicted, truth) if not p and y)
        correct = sum(1 for p, y in zip(predicted, truth) if p == y)
        precision = tp / (tp + fp) if tp + fp else 0.0
        recall = tp / (tp + fn) if tp + fn else 0.0
        return {
            "threshold": threshold,
            "accuracy": round(correct / len(truth), 4),
            "precision": round(precision, 4),
            "recall": round(recall, 4),
            "share_human": round(sum(truth) / len(truth), 4),
            "share_predicted": round(sum(predicted) / len(predicted), 4),
            "auc": round(auc_score(scores, truth) or 0.0, 4),
        }

    hold = head_metrics(hold_weights, "HOLD", 0.60)
    retreat = head_metrics(retreat_weights, "RETREAT", 0.65)
    model = {
        "features": GOAL_FEATURES,
        "normalization": {
            "mean": [round(float(v), 6) for v in means],
            "std": [round(float(v), 6) for v in stds],
        },
        "hold_weights": [float(v) for v in hold_weights],
        "retreat_weights": [float(v) for v in retreat_weights],
        "hold_threshold": 0.60,
        "retreat_threshold": 0.65,
        "hold_active": bool(hold["auc"] >= 0.70),
        "retreat_active": bool(retreat["auc"] >= 0.65 and retreat["precision"] >= 0.35),
    }
    model["active"] = model["hold_active"] or model["retreat_active"]
    metrics = {
        "frames": len(frames),
        "train_frames": len(train),
        "validation_frames": len(validation),
        "hold": hold,
        "retreat": retreat,
        "active": model["active"],
        "hold_active": model["hold_active"],
        "retreat_active": model["retreat_active"],
    }
    return model, metrics

def profile_stats(frames: list[dict], events: list[dict]) -> dict:
    human = [f for f in frames if not f.get("bot")]
    bot = [f for f in frames if f.get("bot")]
    human_raw = [e for e in events if e.get("type") == "input_raw" and not e.get("bot")]
    human_shots = [e for e in events if e.get("type") == "shoot" and not e.get("bot")]
    human_profiles = [e for e in events if e.get("type") == "behavior_profile" and not e.get("bot")]
    aim_speeds = [float(e.get("angular_speed_deg_s") or 0.0) for e in human_raw
                  if float(e.get("angular_speed_deg_s") or 0.0) > 0.0]
    intervals = [float(e.get("dt_ms") or 0.0) for e in human_raw
                 if 1.0 <= float(e.get("dt_ms") or 0.0) <= 250.0]
    distances = [float(e.get("distance") or 0.0) for e in human_shots
                 if float(e.get("distance") or 0.0) > 0.0]
    reactions = [float(e.get("reaction_ms") or 0.0) for e in human_shots
                 if float(e.get("reaction_ms") or 0.0) > 0.0]
    strafe = [float(e.get("strafe_changes_per_minute") or 0.0) for e in human_profiles]

    def stats(values: list[float]) -> dict:
        return {
            "count": len(values),
            "median": round(percentile(values, 0.5) or 0.0, 3),
            "p90": round(percentile(values, 0.9) or 0.0, 3),
            "p99": round(percentile(values, 0.99) or 0.0, 3),
            "max": round(max(values), 3) if values else 0.0,
        }

    suggested = {}
    if human and aim_speeds:
        suggested["aim-error-multiplier"] = round(min(2.5, max(0.8, (percentile(aim_speeds, 0.5) or 0.0) / 220.0)), 2)
    if reactions:
        spread = (percentile(reactions, 0.9) or 0.0) - (percentile(reactions, 0.5) or 0.0)
        suggested["reaction-jitter-ms"] = int(min(200, max(20, round(spread))))
    if strafe:
        suggested["card-exploration"] = 0.12
    return {
        "human_frames": len(human),
        "bot_frames": len(bot),
        "aim_speed_deg_s": stats(aim_speeds),
        "packet_interval_ms": stats(intervals),
        "shot_distance": stats(distances),
        "reaction_ms": stats(reactions),
        "strafe_changes_per_minute": stats(strafe),
        "suggested_humanization": suggested,
    }


def write_profile(path: Path, stats: dict, human_data: bool) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    lines = [
        "# Generated by tools/analysis/train_behavior_model.py",
        f"generated_at: {datetime.now(timezone.utc).isoformat()}",
        f"human_data: {'true' if human_data else 'false'}",
        f"human_frames: {stats['human_frames']}",
        f"bot_frames: {stats['bot_frames']}",
        "aim_speed_deg_s:",
    ]
    for key, value in stats["aim_speed_deg_s"].items():
        lines.append(f"  {key}: {value}")
    lines.append("packet_interval_ms:")
    for key, value in stats["packet_interval_ms"].items():
        lines.append(f"  {key}: {value}")
    lines.append("shot_distance:")
    for key, value in stats["shot_distance"].items():
        lines.append(f"  {key}: {value}")
    lines.append("reaction_ms:")
    for key, value in stats["reaction_ms"].items():
        lines.append(f"  {key}: {value}")
    lines.append("strafe_changes_per_minute:")
    for key, value in stats["strafe_changes_per_minute"].items():
        lines.append(f"  {key}: {value}")
    if human_data and stats["suggested_humanization"]:
        lines.append("suggested_humanization:")
        for key, value in stats["suggested_humanization"].items():
            lines.append(f"  {key}: {value}")
    lines.append("")
    path.write_text("\n".join(lines), encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--frames", required=True, type=Path)
    parser.add_argument("--movement-frames", type=Path,
                        help="movement JSONL from build_movement_dataset.py")
    parser.add_argument("--goal-frames", type=Path,
                        help="movement-goal JSONL from build_goal_dataset.py")
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--profile-out", type=Path)
    parser.add_argument("--l2", type=float, default=0.02)
    parser.add_argument("--min-style-samples", type=int, default=120)
    parser.add_argument("--allow-bots-only", action="store_true")
    parser.add_argument("--source-root", type=Path)
    args = parser.parse_args()

    frames = load_frames(args.frames)
    if not frames:
        print("ERROR: no usable frames", file=sys.stderr)
        return 2
    human_frames = [f for f in frames if not f.get("bot")]
    bot_frames = [f for f in frames if f.get("bot")]
    if not human_frames and not args.allow_bots_only:
        print("ERROR: the frame file contains no human samples. Record real player games first, "
              "or pass --allow-bots-only for a smoke test.", file=sys.stderr)
        return 3

    result = train_model(frames, args.l2)
    if result is None:
        print("ERROR: training failed", file=sys.stderr)
        return 4
    model, means, stds, metrics = result

    movement_model = None
    movement_metrics = None
    if args.movement_frames:
        movement_frames = load_movement_frames(args.movement_frames)
        if not movement_frames:
            print("ERROR: no usable movement frames", file=sys.stderr)
            return 5
        movement_result = train_movement(movement_frames, args.l2, args.min_style_samples)
        if movement_result is None:
            print("ERROR: movement training failed", file=sys.stderr)
            return 6
        movement_model, movement_metrics = movement_result
        metrics["movement"] = movement_metrics

    goal_model = None
    if args.goal_frames:
        goal_frames = load_goal_frames(args.goal_frames)
        if not goal_frames:
            print("ERROR: no usable goal frames", file=sys.stderr)
            return 7
        goal_result = train_goals(goal_frames, args.l2)
        if goal_result is None:
            print("ERROR: goal training failed (numpy required)", file=sys.stderr)
            return 8
        goal_model, goal_metrics = goal_result
        metrics["goals"] = goal_metrics

    style_models = {}
    for style in STYLES:
        subset = [f for f in frames if (f.get("style") or "").upper() == style]
        if len(subset) < args.min_style_samples:
            continue
        style_result = train_model(subset, args.l2)
        if style_result is not None:
            style_models[style] = style_result[0]
            metrics.setdefault("styles", {})[style] = style_result[3]

    policy = {
        "version": 1,
        "created_at": datetime.now(timezone.utc).isoformat(),
        "feature_names": FEATURES,
        "human_data": bool(human_frames),
        "human_samples": len(human_frames),
        "bot_samples": len(bot_frames),
        "frame_count": len(frames),
        "normalization": {
            "mean": [round(float(v), 6) for v in means],
            "std": [round(float(v), 6) for v in stds],
        },
        "outputs": {"yaw_scale": 180.0, "pitch_scale": 90.0},
        "global": model,
        "styles": style_models,
        "metrics": metrics,
    }
    if movement_model is not None:
        policy["movement"] = movement_model
    if goal_model is not None:
        policy["goals"] = goal_model
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(policy, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
    print(f"wrote {args.out}")
    print(json.dumps(metrics, indent=2, ensure_ascii=False))

    profile_path = args.profile_out
    if profile_path is None:
        profile_path = args.out.parent / "behavior_profile.yml"
    events = list(iter_events(args.source_root)) if args.source_root else []
    stats = profile_stats(frames, events)
    write_profile(profile_path, stats, bool(human_frames))
    print(f"wrote {profile_path}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
