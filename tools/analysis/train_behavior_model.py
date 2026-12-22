"""Train a compact 2-layer MLP behavior-cloning policy (version 2).

Uses pure NumPy (no PyTorch/scikit-learn required):
- Shared nonlinear representation via 2 tanh hidden layers trained with Adam,
  weight decay, cosine LR decay and validation early stopping (actor-grouped split).
- Aim head predicts normalized (dyaw, dpitch) plus correlated 2D residual samples
  so horizontal flicks and vertical tracking preserve their real joint shape.
- Shoot head uses unweighted BCE + validation logit-bias calibration (no 10x distortion).
- Movement head is strictly gated against both zero and momentum baselines.
- Jump & goal heads use unweighted BCE + validation calibration + F1 threshold tuning.
"""

from __future__ import annotations

import argparse
import json
import math
import random
import sys
from datetime import datetime, timezone
from pathlib import Path

import numpy as np

from build_behavior_dataset import AIM_FEATURES
from build_goal_dataset import GOAL_FEATURES, GOALS
from build_movement_dataset import MOVEMENT_FEATURES

POLICY_VERSION = 2
MAX_RESIDUAL_SAMPLES = 96


def finite(value, fallback: float = 0.0) -> float:
    v = float(value)
    return v if math.isfinite(v) else fallback


def load_jsonl(path: Path) -> list[dict]:
    rows: list[dict] = []
    with path.open("r", encoding="utf-8-sig") as handle:
        for line in handle:
            line = line.strip()
            if line:
                rows.append(json.loads(line))
    return rows


def load_aim_frames(path: Path) -> list[dict]:
    out = []
    for r in load_jsonl(path):
        feats = r.get("features")
        labels = r.get("labels") or {}
        if isinstance(feats, list) and len(feats) == len(AIM_FEATURES):
            if labels.get("yaw") is not None and labels.get("pitch") is not None:
                out.append(r)
    return out


def load_movement_frames(path: Path) -> list[dict]:
    out = []
    for r in load_jsonl(path):
        feats = r.get("features")
        labels = r.get("labels") or {}
        if isinstance(feats, list) and len(feats) == len(MOVEMENT_FEATURES):
            if labels.get("move_forward") is not None and labels.get("move_right") is not None:
                out.append(r)
    return out


def load_goal_frames(path: Path) -> list[dict]:
    out = []
    for r in load_jsonl(path):
        feats = r.get("features")
        if isinstance(feats, list) and len(feats) == len(GOAL_FEATURES) and r.get("label") in GOALS:
            out.append(r)
    return out


def split_by_actor(frames: list[dict], seed: int = 42) -> tuple[list[dict], list[dict]]:
    if len(frames) < 12:
        return frames, frames
    actors = sorted({str(f.get("actor")) for f in frames})
    if len(actors) <= 1:
        cut = max(1, int(len(frames) * 0.8))
        return frames[:cut], frames[cut:]
    rng = random.Random(seed)
    rng.shuffle(actors)
    val_actors = set(actors[:max(1, len(actors) // 5)])
    train = [f for f in frames if str(f.get("actor")) not in val_actors]
    val = [f for f in frames if str(f.get("actor")) in val_actors]
    if not train or not val:
        cut = max(1, int(len(frames) * 0.8))
        return frames[:cut], frames[cut:]
    return train, val


def standardize(x_train: np.ndarray, x_val: np.ndarray) -> tuple[np.ndarray, np.ndarray, np.ndarray, np.ndarray]:
    mean = x_train.mean(axis=0)
    std = x_train.std(axis=0)
    std = np.where((~np.isfinite(std)) | (std < 1e-6), 1.0, std)
    return mean, std, (x_train - mean) / std, (x_val - mean) / std


def sigmoid(z: np.ndarray) -> np.ndarray:
    return 1.0 / (1.0 + np.exp(-np.clip(z, -30.0, 30.0)))


def fast_auc(scores: np.ndarray, labels: np.ndarray) -> float:
    y = labels > 0.5
    n_pos = int(y.sum())
    n_neg = len(y) - n_pos
    if n_pos == 0 or n_neg == 0:
        return 0.0
    order = np.argsort(scores, kind="mergesort")
    ranks = np.empty_like(order, dtype=np.float64)
    ranks[order] = np.arange(1, len(scores) + 1, dtype=np.float64)
    pos_rank_sum = ranks[y].sum()
    return float((pos_rank_sum - n_pos * (n_pos + 1) / 2.0) / (n_pos * n_neg))


def bce_loss(logits: np.ndarray, y: np.ndarray) -> float:
    p = sigmoid(logits)
    return float(-np.mean(y * np.log(p + 1e-7) + (1.0 - y) * np.log(1.0 - p + 1e-7)))


class CompactMLP:
    """Two-hidden-layer tanh MLP trained with Adam + early stopping."""

    def __init__(self, in_dim: int, h1: int, h2: int, out_dim: int, seed: int = 42):
        rng = np.random.default_rng(seed)
        self.W1 = rng.normal(0.0, math.sqrt(1.0 / max(1, in_dim)), (in_dim, h1))
        self.b1 = np.zeros(h1, dtype=np.float64)
        self.W2 = rng.normal(0.0, math.sqrt(1.0 / max(1, h1)), (h1, h2))
        self.b2 = np.zeros(h2, dtype=np.float64)
        self.W3 = rng.normal(0.0, math.sqrt(1.0 / max(1, h2)), (h2, out_dim)) * 0.5
        self.b3 = np.zeros(out_dim, dtype=np.float64)

    def params(self) -> list[np.ndarray]:
        return [self.W1, self.b1, self.W2, self.b2, self.W3, self.b3]

    def snapshot(self) -> list[np.ndarray]:
        return [p.copy() for p in self.params()]

    def restore(self, snap: list[np.ndarray]) -> None:
        self.W1, self.b1, self.W2, self.b2, self.W3, self.b3 = [p.copy() for p in snap]

    def forward(self, x: np.ndarray) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
        a1 = np.tanh(x @ self.W1 + self.b1)
        a2 = np.tanh(a1 @ self.W2 + self.b2)
        out = a2 @ self.W3 + self.b3
        return a1, a2, out

    def predict(self, x: np.ndarray) -> np.ndarray:
        return self.forward(x)[2]

    def fit(self, x_train: np.ndarray, y_train: np.ndarray,
            x_val: np.ndarray, y_val: np.ndarray,
            task: str = "regression",
            epochs: int = 40,
            batch_size: int = 256,
            lr: float = 4e-3,
            l2: float = 1e-3,
            patience: int = 7,
            seed: int = 42) -> tuple[float, int]:
        rng = np.random.default_rng(seed)
        n = len(x_train)
        m = [np.zeros_like(p) for p in self.params()]
        v = [np.zeros_like(p) for p in self.params()]
        beta1, beta2, eps = 0.9, 0.999, 1e-8
        step = 0
        best_loss = float("inf")
        best_epoch = 0
        best_snap = self.snapshot()
        no_improve = 0

        for epoch in range(1, epochs + 1):
            order = rng.permutation(n)
            # Cosine LR decay down to 10% of peak LR.
            cur_lr = lr * (0.1 + 0.9 * 0.5 * (1.0 + math.cos(math.pi * (epoch - 1) / max(1, epochs))))
            for start in range(0, n, batch_size):
                idx = order[start:start + batch_size]
                xb = x_train[idx]
                yb = y_train[idx]
                bs = float(len(xb))
                a1, a2, out = self.forward(xb)

                if task == "bce":
                    pred = sigmoid(out)
                    d_out = (pred - yb) / bs
                elif task == "huber":
                    err = out - yb
                    delta = 0.08
                    d_out = np.where(np.abs(err) <= delta, err, delta * np.sign(err)) / bs
                else:
                    d_out = (out - yb) / bs

                gW3 = a2.T @ d_out + l2 * self.W3
                gb3 = d_out.sum(axis=0)
                da2 = (d_out @ self.W3.T) * (1.0 - a2 * a2)
                gW2 = a1.T @ da2 + l2 * self.W2
                gb2 = da2.sum(axis=0)
                da1 = (da2 @ self.W2.T) * (1.0 - a1 * a1)
                gW1 = xb.T @ da1 + l2 * self.W1
                gb1 = da1.sum(axis=0)

                grads = [gW1, gb1, gW2, gb2, gW3, gb3]
                step += 1
                bc1 = 1.0 - beta1 ** step
                bc2 = 1.0 - beta2 ** step
                for i, (p, g) in enumerate(zip(self.params(), grads)):
                    m[i] = beta1 * m[i] + (1.0 - beta1) * g
                    v[i] = beta2 * v[i] + (1.0 - beta2) * (g * g)
                    p -= cur_lr * (m[i] / bc1) / (np.sqrt(v[i] / bc2) + eps)

            val_out = self.predict(x_val)
            if task == "bce":
                val_loss = bce_loss(val_out, y_val)
            elif task == "huber":
                err = val_out - y_val
                delta = 0.08
                val_loss = float(np.mean(np.where(np.abs(err) <= delta, 0.5 * err * err,
                                                  delta * (np.abs(err) - 0.5 * delta))))
            else:
                val_loss = float(np.mean((val_out - y_val) ** 2))

            if val_loss < best_loss - 1e-6:
                best_loss = val_loss
                best_epoch = epoch
                best_snap = self.snapshot()
                no_improve = 0
            else:
                no_improve += 1
                if no_improve >= patience:
                    break

        self.restore(best_snap)
        return best_loss, best_epoch

    def export(self, activation: str = "tanh") -> dict:
        def mat(a: np.ndarray) -> list[list[float]]:
            return [[round(float(x), 6) for x in row] for row in a.T]

        def vec(a: np.ndarray) -> list[float]:
            return [round(float(x), 6) for x in a]

        # Stored in row-major [out][in] order for fast Java dot products.
        return {
            "in_dim": int(self.W1.shape[0]),
            "out_dim": int(self.W3.shape[1]),
            "activation": activation,
            "layers": [
                {"w": mat(self.W1), "b": vec(self.b1)},
                {"w": mat(self.W2), "b": vec(self.b2)},
                {"w": mat(self.W3), "b": vec(self.b3)},
            ],
        }


def calibrate_logit_bias(logits: np.ndarray, y: np.ndarray) -> float:
    """Shift logit bias so mean predicted probability matches empirical positive rate."""
    target = float(np.clip(y.mean(), 1e-4, 1.0 - 1e-4))
    lo, hi = -8.0, 8.0
    for _ in range(32):
        mid = 0.5 * (lo + hi)
        if float(sigmoid(logits + mid).mean()) < target:
            lo = mid
        else:
            hi = mid
    return 0.5 * (lo + hi)


def best_f1_threshold(probs: np.ndarray, y: np.ndarray, min_precision: float = 0.25) -> tuple[float, dict]:
    best = (0.5, {"threshold": 0.5, "precision": 0.0, "recall": 0.0, "f1": 0.0})
    for thr in np.linspace(0.20, 0.85, 27):
        pred = probs >= thr
        tp = float((pred & (y > 0.5)).sum())
        fp = float((pred & (y <= 0.5)).sum())
        fn = float((~pred & (y > 0.5)).sum())
        prec = tp / (tp + fp) if (tp + fp) > 0 else 0.0
        rec = tp / (tp + fn) if (tp + fn) > 0 else 0.0
        f1 = (2.0 * prec * rec / (prec + rec)) if (prec + rec) > 0 else 0.0
        if prec >= min_precision and f1 > best[1]["f1"]:
            best = (float(thr), {
                "threshold": round(float(thr), 3),
                "precision": round(prec, 4),
                "recall": round(rec, 4),
                "f1": round(f1, 4),
            })
    return best


def sample_residuals_2d(residuals: np.ndarray, max_samples: int = MAX_RESIDUAL_SAMPLES) -> list[list[float]]:
    if len(residuals) == 0:
        return []
    # Keep sorted-by-radius stratified sample to preserve both micro-jitter and flicks.
    radii = np.sqrt(residuals[:, 0] ** 2 + residuals[:, 1] ** 2)
    order = np.argsort(radii)
    sorted_res = residuals[order]
    # Trim extreme 0.5% outliers to avoid teleport-like spikes.
    hi = max(1, int(len(sorted_res) * 0.995))
    sorted_res = sorted_res[:hi]
    if len(sorted_res) <= max_samples:
        chosen = sorted_res
    else:
        idx = np.linspace(0, len(sorted_res) - 1, max_samples, dtype=int)
        chosen = sorted_res[idx]
    return [[round(float(r[0]), 6), round(float(r[1]), 6)] for r in chosen]


def train_aim_and_shoot(frames: list[dict], l2: float, epochs: int, seed: int):
    train, val = split_by_actor(frames, seed=seed)
    x_tr_raw = np.asarray([f["features"] for f in train], dtype=np.float64)
    x_va_raw = np.asarray([f["features"] for f in val], dtype=np.float64)
    mean, std, x_tr, x_va = standardize(x_tr_raw, x_va_raw)

    y_tr = np.asarray([[finite(f["labels"]["yaw"]) / 60.0, finite(f["labels"]["pitch"]) / 60.0]
                       for f in train], dtype=np.float64)
    y_va = np.asarray([[finite(f["labels"]["yaw"]) / 60.0, finite(f["labels"]["pitch"]) / 60.0]
                       for f in val], dtype=np.float64)

    aim_mlp = CompactMLP(len(AIM_FEATURES), 24, 16, 2, seed=seed)
    val_loss, best_ep = aim_mlp.fit(x_tr, y_tr, x_va, y_va, task="huber",
                                    epochs=epochs, l2=l2, seed=seed)
    pred_va = aim_mlp.predict(x_va)
    residuals = y_va - pred_va
    yaw_mae = float(np.mean(np.abs(residuals[:, 0]) * 60.0))
    pitch_mae = float(np.mean(np.abs(residuals[:, 1]) * 60.0))
    zero_yaw = float(np.mean(np.abs(y_va[:, 0]) * 60.0))
    zero_pitch = float(np.mean(np.abs(y_va[:, 1]) * 60.0))
    residuals_2d = sample_residuals_2d(residuals)

    # Shoot head (unweighted BCE + logit calibration).
    s_tr = np.asarray([[int(f["labels"].get("shoot") or 0)] for f in train], dtype=np.float64)
    s_va = np.asarray([[int(f["labels"].get("shoot") or 0)] for f in val], dtype=np.float64)
    shoot_mlp = None
    shoot_metrics = {}
    if s_tr.sum() >= 5 and (len(s_tr) - s_tr.sum()) >= 5:
        shoot_mlp = CompactMLP(len(AIM_FEATURES), 16, 8, 1, seed=seed + 1)
        shoot_mlp.fit(x_tr, s_tr, x_va, s_va, task="bce", epochs=epochs, l2=l2, seed=seed + 1)
        va_logits = shoot_mlp.predict(x_va)[:, 0]
        cal_bias = calibrate_logit_bias(va_logits, s_va[:, 0])
        shoot_mlp.b3[0] += cal_bias
        va_probs = sigmoid(va_logits + cal_bias)
        shoot_metrics = {
            "auc": round(fast_auc(va_probs, s_va[:, 0]), 4),
            "positive_rate_human": round(float(s_va.mean()), 4),
            "positive_rate_pred_mean": round(float(va_probs.mean()), 4),
            "brier": round(float(np.mean((va_probs - s_va[:, 0]) ** 2)), 4),
        }

    block = {
        "features": AIM_FEATURES,
        "normalization": {
            "mean": [round(float(v), 6) for v in mean],
            "std": [round(float(v), 6) for v in std],
        },
        "output_scale_deg": 60.0,
        "network": aim_mlp.export(),
        "residuals_2d": residuals_2d,
        "residual_std_deg": [
            round(float(np.std(residuals[:, 0]) * 60.0), 4),
            round(float(np.std(residuals[:, 1]) * 60.0), 4),
        ],
        "shoot": {
            "active": bool(shoot_mlp is not None and shoot_metrics.get("auc", 0.0) >= 0.55),
            "network": shoot_mlp.export() if shoot_mlp is not None else None,
        },
    }
    metrics = {
        "frames": len(frames),
        "train_frames": len(train),
        "val_frames": len(val),
        "best_epoch": best_ep,
        "val_huber": round(float(val_loss), 6),
        "yaw_mae_deg": round(yaw_mae, 4),
        "pitch_mae_deg": round(pitch_mae, 4),
        "zero_yaw_mae_deg": round(zero_yaw, 4),
        "zero_pitch_mae_deg": round(zero_pitch, 4),
        "shoot": shoot_metrics,
        "shoot_active": block["shoot"]["active"],
    }
    return block, metrics


def train_movement(frames: list[dict], l2: float, epochs: int, seed: int):
    if not frames:
        return None, None
    train, val = split_by_actor(frames, seed=seed + 2)
    x_tr_raw = np.asarray([f["features"] for f in train], dtype=np.float64)
    x_va_raw = np.asarray([f["features"] for f in val], dtype=np.float64)
    mean, std, x_tr, x_va = standardize(x_tr_raw, x_va_raw)

    y_tr = np.asarray([[finite(f["labels"]["move_forward"]), finite(f["labels"]["move_right"])]
                       for f in train], dtype=np.float64)
    y_va = np.asarray([[finite(f["labels"]["move_forward"]), finite(f["labels"]["move_right"])]
                       for f in val], dtype=np.float64)

    move_mlp = CompactMLP(len(MOVEMENT_FEATURES), 24, 16, 2, seed=seed + 2)
    move_mlp.fit(x_tr, y_tr, x_va, y_va, task="mse", epochs=epochs, l2=l2, seed=seed + 2)
    pred = move_mlp.predict(x_va)

    prev_idx_f = MOVEMENT_FEATURES.index("prev_forward")
    prev_idx_r = MOVEMENT_FEATURES.index("prev_right")
    f_mae = float(np.mean(np.abs(pred[:, 0] - y_va[:, 0])))
    r_mae = float(np.mean(np.abs(pred[:, 1] - y_va[:, 1])))
    zero_f = float(np.mean(np.abs(y_va[:, 0])))
    zero_r = float(np.mean(np.abs(y_va[:, 1])))
    pers_f = float(np.mean(np.abs(x_va_raw[:, prev_idx_f] - y_va[:, 0])))
    pers_r = float(np.mean(np.abs(x_va_raw[:, prev_idx_r] - y_va[:, 1])))

    beats_momentum = (pers_f > 1e-6 and pers_r > 1e-6
                      and f_mae <= pers_f * 0.98 and r_mae <= pers_r * 0.98
                      and f_mae < zero_f and r_mae < zero_r)

    j_tr = np.asarray([[int(f["labels"].get("jump") or 0)] for f in train], dtype=np.float64)
    j_va = np.asarray([[int(f["labels"].get("jump") or 0)] for f in val], dtype=np.float64)
    jump_mlp = None
    jump_metrics = {}
    if j_tr.sum() >= 5 and (len(j_tr) - j_tr.sum()) >= 5:
        jump_mlp = CompactMLP(len(MOVEMENT_FEATURES), 16, 8, 1, seed=seed + 3)
        jump_mlp.fit(x_tr, j_tr, x_va, j_va, task="bce", epochs=epochs, l2=l2, seed=seed + 3)
        va_logits = jump_mlp.predict(x_va)[:, 0]
        cal_bias = calibrate_logit_bias(va_logits, j_va[:, 0])
        jump_mlp.b3[0] += cal_bias
        va_probs = sigmoid(va_logits + cal_bias)
        jump_metrics = {
            "auc": round(fast_auc(va_probs, j_va[:, 0]), 4),
            "positive_rate_human": round(float(j_va.mean()), 4),
            "positive_rate_pred_mean": round(float(va_probs.mean()), 4),
        }

    jump_active = bool(jump_mlp is not None and jump_metrics.get("auc", 0.0) >= 0.58)
    block = {
        "features": MOVEMENT_FEATURES,
        "normalization": {
            "mean": [round(float(v), 6) for v in mean],
            "std": [round(float(v), 6) for v in std],
        },
        "active": bool(beats_momentum),
        "jump_active": jump_active,
        "network": move_mlp.export(),
        "jump_network": jump_mlp.export() if jump_mlp is not None else None,
    }
    metrics = {
        "frames": len(frames),
        "train_frames": len(train),
        "val_frames": len(val),
        "forward_mae": round(f_mae, 4),
        "right_mae": round(r_mae, 4),
        "zero_forward_mae": round(zero_f, 4),
        "zero_right_mae": round(zero_r, 4),
        "persistence_forward_mae": round(pers_f, 4),
        "persistence_right_mae": round(pers_r, 4),
        "active": block["active"],
        "jump": jump_metrics,
        "jump_active": jump_active,
    }
    return block, metrics


def train_goals(frames: list[dict], l2: float, epochs: int, seed: int):
    if not frames:
        return None, None
    train, val = split_by_actor(frames, seed=seed + 4)
    x_tr_raw = np.asarray([f["features"] for f in train], dtype=np.float64)
    x_va_raw = np.asarray([f["features"] for f in val], dtype=np.float64)
    mean, std, x_tr, x_va = standardize(x_tr_raw, x_va_raw)

    y_tr = np.asarray([[1.0 if f["label"] == "HOLD" else 0.0,
                        1.0 if f["label"] == "RETREAT" else 0.0] for f in train], dtype=np.float64)
    y_va = np.asarray([[1.0 if f["label"] == "HOLD" else 0.0,
                        1.0 if f["label"] == "RETREAT" else 0.0] for f in val], dtype=np.float64)

    goal_mlp = CompactMLP(len(GOAL_FEATURES), 16, 12, 2, seed=seed + 4)
    goal_mlp.fit(x_tr, y_tr, x_va, y_va, task="bce", epochs=epochs, l2=l2, seed=seed + 4)
    va_logits = goal_mlp.predict(x_va)
    for col in range(2):
        bias = calibrate_logit_bias(va_logits[:, col], y_va[:, col])
        goal_mlp.b3[col] += bias
        va_logits[:, col] += bias

    hold_probs = sigmoid(va_logits[:, 0])
    retreat_probs = sigmoid(va_logits[:, 1])
    hold_auc = fast_auc(hold_probs, y_va[:, 0])
    retreat_auc = fast_auc(retreat_probs, y_va[:, 1])
    hold_thr, hold_f1 = best_f1_threshold(hold_probs, y_va[:, 0], min_precision=0.30)
    retreat_thr, retreat_f1 = best_f1_threshold(retreat_probs, y_va[:, 1], min_precision=0.30)

    hold_active = bool(hold_auc >= 0.65)
    retreat_active = bool(retreat_auc >= 0.65 and retreat_f1["precision"] >= 0.30)
    block = {
        "features": GOAL_FEATURES,
        "normalization": {
            "mean": [round(float(v), 6) for v in mean],
            "std": [round(float(v), 6) for v in std],
        },
        "network": goal_mlp.export(),
        "hold_threshold": round(hold_thr, 3),
        "retreat_threshold": round(retreat_thr, 3),
        "hold_active": hold_active,
        "retreat_active": retreat_active,
        "active": bool(hold_active or retreat_active),
    }
    metrics = {
        "frames": len(frames),
        "train_frames": len(train),
        "val_frames": len(val),
        "hold": {"auc": round(hold_auc, 4), "share_human": round(float(y_va[:, 0].mean()), 4), **hold_f1},
        "retreat": {"auc": round(retreat_auc, 4), "share_human": round(float(y_va[:, 1].mean()), 4), **retreat_f1},
        "active": block["active"],
        "hold_active": hold_active,
        "retreat_active": retreat_active,
    }
    return block, metrics


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--frames", required=True, type=Path)
    parser.add_argument("--movement-frames", type=Path)
    parser.add_argument("--goal-frames", type=Path)
    parser.add_argument("--out", required=True, type=Path)
    parser.add_argument("--profile-out", type=Path)
    parser.add_argument("--source-root", type=Path)
    parser.add_argument("--l2", type=float, default=1e-3)
    parser.add_argument("--epochs", type=int, default=40)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument("--min-style-samples", type=int, default=120)  # kept for CLI compatibility
    parser.add_argument("--allow-bots-only", action="store_true")
    args = parser.parse_args()

    frames = load_aim_frames(args.frames)
    if not frames:
        print("ERROR: no valid aim frames found", file=sys.stderr)
        return 2
    human_samples = sum(1 for f in frames if not f.get("bot"))
    bot_samples = len(frames) - human_samples
    if human_samples == 0 and not args.allow_bots_only:
        print("ERROR: zero human frames; refusing to export policy (use --allow-bots-only for smoke tests)",
              file=sys.stderr)
        return 2

    aim_block, aim_metrics = train_aim_and_shoot(frames, args.l2, args.epochs, args.seed)
    move_block = move_metrics = None
    if args.movement_frames and args.movement_frames.is_file():
        m_frames = load_movement_frames(args.movement_frames)
        if m_frames:
            move_block, move_metrics = train_movement(m_frames, args.l2, args.epochs, args.seed)

    goal_block = goal_metrics = None
    if args.goal_frames and args.goal_frames.is_file():
        g_frames = load_goal_frames(args.goal_frames)
        if g_frames:
            goal_block, goal_metrics = train_goals(g_frames, args.l2, args.epochs, args.seed)

    policy = {
        "version": POLICY_VERSION,
        "model_type": "mlp_tanh_2layer",
        "created_at": datetime.now(timezone.utc).isoformat(),
        "human_data": human_samples > 0,
        "human_samples": human_samples,
        "bot_samples": bot_samples,
        "aim": aim_block,
        "movement": move_block,
        "goals": goal_block,
        "metrics": {
            "aim": aim_metrics,
            "movement": move_metrics,
            "goals": goal_metrics,
        },
    }

    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(policy, indent=2), encoding="utf-8")
    print(f"wrote policy v{POLICY_VERSION}: {args.out}")
    print(f"  aim:      yaw_mae={aim_metrics['yaw_mae_deg']:.3f} (zero={aim_metrics['zero_yaw_mae_deg']:.3f}) "
          f"pitch_mae={aim_metrics['pitch_mae_deg']:.3f} (zero={aim_metrics['zero_pitch_mae_deg']:.3f}) "
          f"shoot_active={aim_metrics['shoot_active']} shoot={aim_metrics['shoot']}")
    if move_metrics:
        print(f"  movement: active={move_metrics['active']} jump_active={move_metrics['jump_active']} "
              f"f_mae={move_metrics['forward_mae']:.3f} (pers={move_metrics['persistence_forward_mae']:.3f}) "
              f"r_mae={move_metrics['right_mae']:.3f} (pers={move_metrics['persistence_right_mae']:.3f})")
    if goal_metrics:
        print(f"  goals:    active={goal_metrics['active']} hold_active={goal_metrics['hold_active']} "
              f"retreat_active={goal_metrics['retreat_active']} "
              f"hold_auc={goal_metrics['hold']['auc']:.3f} retreat_auc={goal_metrics['retreat']['auc']:.3f}")

    if args.profile_out:
        args.profile_out.parent.mkdir(parents=True, exist_ok=True)
        lines = [
            f"policy_version: {POLICY_VERSION}",
            f"human_data: {'true' if human_samples > 0 else 'false'}",
            f"human_samples: {human_samples}",
            f"bot_samples: {bot_samples}",
            f"aim_yaw_mae_deg: {aim_metrics['yaw_mae_deg']}",
            f"aim_pitch_mae_deg: {aim_metrics['pitch_mae_deg']}",
            f"shoot_active: {'true' if aim_metrics['shoot_active'] else 'false'}",
        ]
        if move_metrics:
            lines.append(f"movement_active: {'true' if move_metrics['active'] else 'false'}")
            lines.append(f"jump_active: {'true' if move_metrics['jump_active'] else 'false'}")
        if goal_metrics:
            lines.append(f"goals_active: {'true' if goal_metrics['active'] else 'false'}")
        args.profile_out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
