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
9. `train_card_model.py` trains an optional pairwise human card preference model.

## Human-first rule

The training target is human rows (`bot: false`). Bot rows are a baseline for
comparison. `export_dataset.py` excludes bots by default; pass `--include-bots`
only for diagnostics.

## Examples

```bash
python tools/analysis/validate_schema.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/compute_metrics.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/compare_humans_bots.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/recommend_tuning.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/card_choice_report.py --root plugins/Rounds/record_players_gameplay_for_training_bots
python tools/analysis/export_dataset.py --root plugins/Rounds/record_players_gameplay_for_training_bots --out cards.csv --dataset cards
python tools/analysis/export_bc_sequences.py --root plugins/Rounds/record_players_gameplay_for_training_bots --out bc_frames.jsonl
```

The toolkit does not write back into the plugin. Offline model output is a
report for tuning; the server applies only hand weights and the bounded card
bandit stored in `bot_card_weights.yml`.
