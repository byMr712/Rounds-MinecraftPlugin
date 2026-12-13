"""Find card families whose variations are mechanically identical.

Usage:
  python tools/analysis/card_duplicates.py [cards-dir]
"""

from __future__ import annotations

import json
import sys
from collections import defaultdict
from pathlib import Path

import yaml

ALIASES = {
    "max_ammo": "ammo",
    "max-ammo": "ammo",
    "bullet_speed": "bullet-speed",
    "hp_cost": "hp-cost",
    "cold_aura": "cold-aura",
    "cold_lvl": "cold-level",
    "cold_level": "cold-level",
    "poison_lvl": "poison-level",
    "poison_level": "poison-level",
    "toxic_cloud": "toxic-cloud",
    "homing_on_block": "homing-on-block",
    "big_bullet": "big-bullet",
    "bomb_bullet": "bomb-bullet",
    "bomb_on_block": "bomb-on-block",
    "target_bounce": "target-bounce",
    "tg_bounce": "target-bounce",
    "tg-bounce": "target-bounce",
    "truster_lvl": "truster",
    "truster-lvl": "truster",
    "attack_speed_reload": "reload",
    "attack-speed-reload": "reload",
    "lifesteal_aura": "lifesteal-aura",
    "block_cd": "block-cd",
    "block_cooldown": "block-cd",
    "block-cooldown": "block-cd",
    "shield_cooldown": "block-cd",
    "shield-cooldown": "block-cd",
    "shield_cd": "block-cd",
    "shield-cd": "block-cd",
    "reload_speed": "reload-speed",
    "hp_boost_on_hit": "hp-boost-on-hit",
    "ammo_per_hit": "ammo-per-hit",
    "blood_furry": "blood-furry",
    "storm_caller": "storm-caller",
    "second_wind": "second-wind",
    "bullet_rain": "bullet-rain",
    "frost_armor": "frost-armor",
    "no_party": "no-party",
    "blood_cartridge": "blood-cartridge",
    "blood_cartridge_hp_cost": "blood-cartridge-hp-cost",
    "blood_cartridge_dmg_bonus": "blood-cartridge-dmg-bonus",
    "spite_razorwire": "spite-razorwire",
    "razorwire_shards": "razorwire-shards",
    "razorwire_radius": "razorwire-radius",
    "razorwire_damage": "razorwire-damage",
    "razorwire_homing": "razorwire-homing",
    "razorwire_lifesteal": "razorwire-lifesteal",
    "temporal_recall": "temporal-recall",
    "bullet_time": "bullet-time",
    "tactical_reload": "tactical-reload",
    "parazit_level": "parazit-level",
    "parazit_lvl": "parazit-level",
    "chikibamboni": "chikibamboni",
}


def canonical(effects: dict) -> dict:
    result = {}
    for key, value in (effects or {}).items():
        key = key.lower().replace("_", "-")
        key = ALIASES.get(key, key)
        result[key] = value
    return result


def stable(value):
    if isinstance(value, dict):
        return {str(key): stable(item) for key, item in sorted(value.items(), key=lambda item: str(item[0]))}
    if isinstance(value, (list, tuple)):
        return [stable(item) for item in value]
    return value


def main() -> int:
    root = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("rounds-core/src/main/resources/cards/original")
    signatures = defaultdict(list)
    for path in sorted(root.glob("*.yml")):
        with path.open(encoding="utf-8") as handle:
            data = yaml.safe_load(handle)
        if not isinstance(data, dict):
            continue
        name = (data.get("name") or {}).get("en")
        for variation in data.get("variations") or []:
            effects = canonical(variation.get("effects") or {})
            triggers = variation.get("triggers") or data.get("triggers") or []
            commands = variation.get("commands") or data.get("commands") or []
            signature = json.dumps(
                stable({"effects": effects, "triggers": triggers, "commands": commands}),
                sort_keys=True, ensure_ascii=False,
            )
            signatures[signature].append({
                "id": data.get("id"),
                "name": name,
                "rarity": variation.get("rarity"),
                "file": path.name,
            })
    for signature, rows in signatures.items():
        if len({row["id"] for row in rows}) > 1:
            print(json.dumps({"signature": json.loads(signature), "cards": rows}, ensure_ascii=False))
    return 0


if __name__ == "__main__":
    sys.exit(main())
