"""Parse and summarize Rounds gameplay telemetry.

Usage:
  python tools/analysis/parse_telemetry.py --root <telemetry root>
  python tools/analysis/parse_telemetry.py --root <telemetry root> --json report.json
"""

from __future__ import annotations

import argparse
import json
import sys
from collections import Counter, defaultdict
from pathlib import Path

from telemetry_common import iter_events


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--root", required=True, type=Path)
    parser.add_argument("--json", type=Path)
    args = parser.parse_args()

    types: Counter[str] = Counter()
    games: defaultdict[str, set[str]] = defaultdict(set)
    rounds: defaultdict[str, set[int]] = defaultdict(set)
    actors: dict[str, dict] = {}
    files = 0
    lines = 0

    files = len(list(args.root.rglob("*.jsonl"))) + len(list(args.root.rglob("*.jsonl.gz")))

    for event in iter_events(args.root):
        lines += 1
        event_type = str(event.get("type") or "unknown")
        types[event_type] += 1
        game = str(event.get("game") or "unknown")
        games[game].add(event_type)
        try:
            rounds[game].add(int(event.get("round") or 0))
        except (TypeError, ValueError):
            pass
        actor = event.get("actor")
        if actor:
            entry = actors.setdefault(actor, {
                "name": event.get("actor_name"),
                "bot": bool(event.get("bot")),
                "lines": 0,
            })
            entry["lines"] += 1

    report = {
        "root": str(args.root),
        "files": files,
        "lines": lines,
        "games": {k: {"types": sorted(v), "rounds": sorted(rounds.get(k, set()))} for k, v in games.items()},
        "event_types": dict(sorted(types.items())),
        "actors": {
            "humans": sum(1 for a in actors.values() if not a["bot"]),
            "bots": sum(1 for a in actors.values() if a["bot"]),
            "top": sorted(actors.items(), key=lambda kv: kv[1]["lines"], reverse=True)[:20],
        },
    }
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.json:
        args.json.parent.mkdir(parents=True, exist_ok=True)
        args.json.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    return 0


if __name__ == "__main__":
    sys.exit(main())
