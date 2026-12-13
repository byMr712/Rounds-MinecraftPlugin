"""Train an offline card-choice model on human drafts.

This is optional and intentionally outside the plugin. The plugin ships with
hand weights and a safe contextual bandit; this script is the next step when
enough human data has been collected.

Requires: scikit-learn, numpy (pip install scikit-learn numpy)

Usage:
  python tools/analysis/train_card_model.py --root <telemetry root> --out card_model.json
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from telemetry_common import iter_events


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--out", required=True, type=Path)
    args = parser.parse_args()

    try:
        import numpy as np
        from sklearn.linear_model import LogisticRegression
        from sklearn.metrics import log_loss, top_k_accuracy_score
        from sklearn.model_selection import GroupShuffleSplit
    except Exception as exc:
        print("scikit-learn and numpy are required: pip install scikit-learn numpy", file=sys.stderr)
        print(str(exc), file=sys.stderr)
        return 2

    rows = []
    for event in iter_events(args.root):
        if event.get("type") != "card_pick" or event.get("bot"):
            continue
        offered = event.get("offered_ids") or []
        chosen = event.get("chosen_id")
        if len(offered) < 2 or chosen not in offered:
            continue
        rows.append((str(event.get("game") or "unknown"), [int(x) for x in offered], int(chosen)))

    if len(rows) < 20:
        print(f"not enough human drafts: {len(rows)}", file=sys.stderr)
        return 1

    all_cards = sorted({card for _, offered, _ in rows for card in offered})
    card_index = {card: i for i, card in enumerate(all_cards)}
    features = []
    labels = []
    groups = []
    for game, offered, chosen in rows:
        vector = np.zeros(len(all_cards) + 2, dtype=float)
        for card in offered:
            vector[card_index[card]] = 1.0
        vector[-2] = len(offered)
        vector[-1] = 1.0
        features.append(vector)
        labels.append(offered.index(chosen))
        groups.append(game)
    # A single global multinomial model over slots is not directly comparable
    # when offers differ; train a pairwise preference model instead: each row
    # is one chosen/unchosen pair and the label is "chosen".
    X = []
    y = []
    pair_groups = []
    for (game, offered, chosen), _vector in zip(rows, features):
        for card in offered:
            if card == chosen:
                continue
            pair = np.zeros(len(all_cards) + 1, dtype=float)
            pair[card_index[chosen]] = 1.0
            pair[card_index[card]] = -1.0
            pair[-1] = 1.0
            X.append(pair)
            y.append(1)
            pair_groups.append(game)
            X.append(-pair)
            y.append(0)
            pair_groups.append(game)

    X = np.asarray(X)
    y = np.asarray(y)
    splitter = GroupShuffleSplit(n_splits=1, test_size=0.25, random_state=42)
    train_idx, test_idx = next(splitter.split(X, y, groups=pair_groups))
    model = LogisticRegression(max_iter=2000, C=0.5)
    model.fit(X[train_idx], y[train_idx])
    proba = model.predict_proba(X[test_idx])[:, 1]
    from sklearn.metrics import roc_auc_score
    auc = float(roc_auc_score(y[test_idx], proba))

    weights = {all_cards[i]: float(model.coef_[0][i]) for i in range(len(all_cards))}
    result = {
        "schema": 1,
        "kind": "pairwise_card_preference",
        "human_rows": len(rows),
        "cards": len(all_cards),
        "auc": auc,
        "weights": dict(sorted(weights.items(), key=lambda kv: kv[1], reverse=True)),
        "note": "Positive weights mean the card was chosen more often than its alternatives.",
    }
    args.out.parent.mkdir(parents=True, exist_ok=True)
    args.out.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({k: result[k] for k in ("human_rows", "cards", "auc")}, indent=2))
    print(f"wrote {args.out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
