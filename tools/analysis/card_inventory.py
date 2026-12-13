"""Inventory and duplicate-effect analysis for Rounds card families.

Usage:
  python tools/analysis/card_inventory.py [cards-dir]
  python tools/analysis/card_inventory.py --duplicates [cards-dir]
"""

from __future__ import annotations

import json
import sys
from collections import defaultdict
from pathlib import Path

import yaml


def load_families(root: Path):
    families = []
    for path in sorted(root.glob("*.yml")):
        with path.open(encoding="utf-8") as handle:
            data = yaml.safe_load(handle)
        if not isinstance(data, dict):
            continue
        name = data.get("name") or {}
        variations = []
        for variation in data.get("variations") or []:
            variations.append({
                "rarity": variation.get("rarity"),
                "effects": variation.get("effects") or {},
                "triggers": variation.get("triggers") or [],
            })
        families.append({
            "file": path.name,
            "id": data.get("id"),
            "name_ru": name.get("ru"),
            "name_en": name.get("en"),
            "variations": variations,
        })
    return families


def main() -> int:
    args = [arg for arg in sys.argv[1:] if not arg.startswith("--")]
    root = Path(args[0]) if args else Path("rounds-core/src/main/resources/cards/original")
    families = load_families(root)

    if "--duplicates" in sys.argv:
        signatures = defaultdict(list)
        for family in families:
            for variation in family["variations"]:
                key = json.dumps(variation["effects"], sort_keys=True, ensure_ascii=False)
                signatures[key].append((family["id"], family["name_en"], variation["rarity"], family["file"]))
        for key, rows in signatures.items():
            if len({row[0] for row in rows}) > 1:
                print(json.dumps({"effects": json.loads(key), "cards": rows}, ensure_ascii=False))
        return 0

    for family in sorted(families, key=lambda value: value["id"] or 0):
        print(json.dumps(family, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
