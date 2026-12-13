"""Generate a human-readable card stackability report.

Usage:
  python tools/analysis/card_stackability_report.py [output.md]
"""

from __future__ import annotations

import sys
from pathlib import Path

import yaml

NON_STACKABLE = {
    "empower", "emp", "implode", "shockwave", "stun", "silence-aura", "cold-aura",
    "homing-on-block", "teleport", "sneaky", "heal", "cold",
    "bomb-bullet", "bomb-on-block", "toxic-cloud", "refresh", "tactical-reload",
    "no-party", "highlight", "chameleon", "skyfall", "overheat",
    "bullet-time", "temporal-recall", "radiance", "abyssal", "card-bonus", "random-legendary",
}

ALIASES = {
    "max-ammo": "ammo", "max_ammo": "ammo",
    "bullet_speed": "bullet-speed", "hp_cost": "hp-cost", "cold_aura": "cold-aura",
    "cold_lvl": "cold-level", "poison_lvl": "poison-level", "toxic_cloud": "toxic-cloud",
    "homing_on_block": "homing-on-block", "big_bullet": "big-bullet",
    "bomb_bullet": "bomb-bullet", "bomb_on_block": "bomb-on-block",
    "target_bounce": "target-bounce", "tg_bounce": "target-bounce", "tg-bounce": "target-bounce",
    "truster_lvl": "truster", "truster-lvl": "truster", "attack_speed_reload": "reload",
    "lifesteal_aura": "lifesteal-aura", "block_cd": "block-cd", "block_cooldown": "block-cd",
    "block-cooldown": "block-cd", "shield_cooldown": "block-cd", "shield-cooldown": "block-cd",
    "shield_cd": "block-cd", "shield-cd": "block-cd", "reload_speed": "reload-speed",
    "hp_boost_on_hit": "hp-boost-on-hit", "ammo_per_hit": "ammo-per-hit",
    "blood_furry": "blood-furry", "storm_caller": "storm-caller", "second_wind": "second-wind",
    "bullet_rain": "bullet-rain", "frost_armor": "frost-armor", "no_party": "no-party",
    "blood_cartridge": "blood-cartridge", "blood_cartridge_hp_cost": "blood-cartridge-hp-cost",
    "blood_cartridge_dmg_bonus": "blood-cartridge-dmg-bonus", "spite_razorwire": "spite-razorwire",
    "razorwire_shards": "razorwire-shards", "razorwire_radius": "razorwire-radius",
    "razorwire_damage": "razorwire-damage", "razorwire_homing": "razorwire-homing",
    "razorwire_lifesteal": "razorwire-lifesteal", "temporal_recall": "temporal-recall",
    "bullet_time": "bullet-time", "tactical_reload": "tactical-reload",
    "parazit_level": "parazit-level", "parazit_lvl": "parazit-level",
}

DELETED = [
    (114, "Are You A Wizard?", "RARE", "duplicate of Empower (21)"),
    (94, "Dorime", "COMMON/UNCOMMON/RARE/EPIC", "duplicate of Aunt Zina (99)"),
    (28, "Healing Field", "RARE", "duplicate of Aunt Zina (99)"),
    (105, "Banal Question - Anal Answer", "RARE", "duplicate of Overpower (35)"),
    (103, "MINECRAFT IS MY LIFE", "COMMON/UNCOMMON/RARE/EPIC", "duplicate of Defender (16)"),
    (25, "Frost Slam", "RARE", "duplicate of EMP (20)"),
    (111, "God.. Have Mercy..", "UNCOMMON", "duplicate of Shields Up (50)"),
    (110, "I'm Just Gonna Clap", "UNCOMMON", "duplicate of Shockwave (51)"),
    (104, "Just Kidding!", "COMMON", "duplicate of Sneaky (53)"),
    (112, "Poor Kind Fellow", "RARE", "duplicate of Lifestealer (33)"),
]


def canonical(key: str) -> str:
    key = key.lower().replace("_", "-")
    return ALIASES.get(key, key)


def main() -> int:
    output = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("card_stackability_report.md")
    root = Path("rounds-core/src/main/resources/cards/original")
    families = []
    for path in sorted(root.glob("*.yml")):
        with path.open(encoding="utf-8") as handle:
            data = yaml.safe_load(handle)
        if not isinstance(data, dict):
            continue
        effects = {}
        for variation in data.get("variations") or []:
            for key, value in (variation.get("effects") or {}).items():
                effects[canonical(key)] = value
        keys = set(effects)
        stackable = bool(keys) and not (keys & NON_STACKABLE)
        families.append((data.get("id"), (data.get("name") or {}).get("en"), effects, stackable))

    lines = ["# Стакаемость карточек Rounds", "",
             "Отчёт сгенерирован из YAML-файлов карт. Проверка учитывает эффекты, а не название.", ""]
    lines += ["## Удалённые дубликаты", ""]
    for card_id, name, rarity, reason in DELETED:
        lines.append(f"- ID {card_id}, {name} ({rarity}) — {reason}.")
    lines += ["", "## Стакающиеся семейства", ""]
    lines.append("| ID | Карта | Эффекты |")
    lines.append("|---:|---|---|")
    for card_id, name, effects, stackable in families:
        if stackable:
            lines.append(f"| {card_id} | {name} | {', '.join(f'{k}={v}' for k, v in effects.items())} |")
    lines += ["", "## Уникальные семейства", ""]
    lines.append("| ID | Карта | Эффекты | Причина |")
    lines.append("|---:|---|---|---|")
    for card_id, name, effects, stackable in families:
        if not stackable:
            reason = "нет числового эффекта" if not effects else "содержит уникальную/одноразовую механику"
            lines.append(f"| {card_id} | {name} | {', '.join(f'{k}={v}' for k, v in effects.items())} | {reason} |")
    lines += ["", "## Что можно сделать стакающимся позже", "",
              "- `EMP` / `Frost Slam` — радиус или длительность замедления.",
              "- `Shockwave` / `Implode` — сила отталкивания или притяжения.",
              "- `Heal` / `Aunt Zina` — сила или длительность регенерации.",
              "- `Empower` — количество заряженных выстрелов.",
              "- `Cold Bullets` — уровень замедления, если разрешить повтор.",
              "- `Radiance` — радиус или длительность подсветки.",
              "- `Teleport` / `Temporal Recall` — дополнительные заряды с кулдауном.",
              "- `Bullet Time` — дополнительные заряды, но это меняет текущее правило «один раз за раунд».",
              ""]
    output.write_text("\n".join(lines), encoding="utf-8")
    print(f"wrote {output}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
