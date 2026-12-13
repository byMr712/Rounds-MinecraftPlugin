# Rounds telemetry analysis

These tools read the developer-only gameplay recording produced by
`record_players_gameplay_for_training_bots`. They use only the Python standard
library except `train_card_model.py`, which optionally uses scikit-learn.

## Pipeline

1. `validate_schema.py` checks JSON structure and required fields.
2. `parse_telemetry.py` prints event counts, games and actors.
3. `compute_metrics.py` calculates reaction, aim, distance, movement and card metrics.
4. `compare_humans_bots.py` compares human and bot distributions with KS and Wasserstein distance.
5. `card_choice_report.py` summarises offers, picks, rarity and style preferences.
6. `recommend_tuning.py` converts measured human/bot differences into suggested humanization values.
7. `export_dataset.py` exports human-first CSV datasets.
8. `export_bc_sequences.py` aligns human state, observation and actions into per-tick frames for behavior cloning.
9. `build_behavior_dataset.py` turns `input_raw`, observations and actions into fixed-feature behavior frames.
10. `build_movement_dataset.py` keeps every human frame, including movement without a target, and labels forward/right/jump.
11. `build_goal_dataset.py` labels human movement goals (hold, advance, strafe, retreat) from displacement, cover proximity and recent damage.
12. `train_behavior_model.py` trains the aim/shoot policy, empirical aim-error quantiles, the gated movement head and the pause/retreat goal heads, then writes `behavior_policy.json` plus `behavior_profile.yml`.
13. `validate_behavior_policy.py` checks feature names, normalization and weight lengths before deployment.
14. `train_card_model.py` trains an optional pairwise human card preference model.

## Human-first rule

The training target is human rows (`bot: false`). Bots are not written by the
plugin, so there are no bot rows to compare. `export_dataset.py` still accepts
`--include-bots` for compatibility with old recordings, but current telemetry
contains humans only.

`balanced` recordings store one compact `frame` per sample. `iter_events`
expands it into `state`, `move_intent`, `look_delta`, `observation` and
`aim_sample`, so every analysis script works with both old and new files. The
`full` profile keeps the older separate-event layout; `light` lowers the
trajectory rate but keeps all combat and card events.

## Examples

```bash
python tools/analysis/validate_schema.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/compute_metrics.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/compare_humans_bots.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/recommend_tuning.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/card_choice_report.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/export_dataset.py --root plugins/Rounds/record_players_gameplay_for_training_bots --out cards.csv --dataset cards
python tools/analysis/export_bc_sequences.py --root plugins/Rounds/record_players_gameplay_for_training_bots --out bc_frames.jsonl
python tools/analysis/build_behavior_dataset.py --root plugins/Rounds/record_players_gameplay_for_training_bots --out behavior_frames.jsonl
python tools/analysis/build_movement_dataset.py --root plugins/Rounds/record_players_gameplay_for_training_bots --out movement_frames.jsonl
python tools/analysis/build_goal_dataset.py --root plugins/Rounds/record_players_gameplay_for_training_bots --out goal_frames.jsonl
python tools/analysis/train_behavior_model.py --frames behavior_frames.jsonl --movement-frames movement_frames.jsonl --goal-frames goal_frames.jsonl --out plugins/Rounds/behavior/behavior_policy.json --source-root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/validate_behavior_policy.py --policy plugins/Rounds/behavior/behavior_policy.json
# Or all three behavior steps at once, optionally deploying after validation:
python tools/analysis/retrain_behavior.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/retrain_behavior.py --root plugins/Rounds/record_players_gameplay_for_training_bots --deploy plugins/Rounds/behavior
```

The toolkit does not touch live game state. Plain reports never modify the
plugin; `retrain_behavior.py --deploy` copies a validated policy into
`plugins/Rounds/behavior/behavior_policy.json`, where `/rbot policy reload`
picks it up. The server otherwise applies only hand weights, the bounded card
bandit stored in `bot_card_weights.yml`, and the optional learned policy loaded
from that same file.

`train_behavior_model.py` refuses to export a human policy when the dataset has
no human frames. Use `--allow-bots-only` only to smoke-test the pipeline; the
plugin keeps such a policy inactive because `require-human-data: true`.
