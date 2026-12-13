"""Print a compact family table from build/card_inventory.jsonl."""

from __future__ import annotations

import json
import sys
from pathlib import Path

path = Path(sys.argv[1]) if len(sys.argv) > 1 else Path("build/card_inventory.jsonl")
for line in path.read_text(encoding="utf-8-sig").splitlines():
    if not line.strip():
        continue
    data = json.loads(line)
    variations = []
    for variation in data.get("variations") or []:
        effects = ",".join(f"{key}={value}" for key, value in (variation.get("effects") or {}).items())
        variations.append(f"{variation.get('rarity')}:{effects}")
    print(f"{data.get('id'):>4} | {str(data.get('name_en'))[:36]:36} | " + "; ".join(variations))
