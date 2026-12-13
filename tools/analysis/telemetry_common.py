"""Shared helpers for Rounds gameplay telemetry analysis.

The recorder writes JSON Lines. Files may be plain (``.jsonl``) or gzip
(``.jsonl.gz``). All helpers use only the Python standard library so the
analysis toolkit works on a clean developer machine and in CI.
"""

from __future__ import annotations

import gzip
import json
import math
import re
import sys
from pathlib import Path
from typing import Iterable, Iterator

BOT_NAME = re.compile(r"^rbot\d+$")
FRAME_PARTS = (
    ("state", "state"),
    ("move", "move_intent"),
    ("look", "look_delta"),
    ("observation", "observation"),
    ("aim", "aim_sample"),
)
FRAME_COMMON = ("schema", "game", "round", "tick", "ts_ms", "actor", "actor_name", "bot", "team")


def open_jsonl(path: Path):
    if str(path).endswith(".gz"):
        return gzip.open(path, "rt", encoding="utf-8")
    # Tolerate a UTF-8 BOM from hand-edited or Windows-generated files.
    return path.open("r", encoding="utf-8-sig")


def iter_jsonl(path: Path) -> Iterator[dict]:
    try:
        with open_jsonl(path) as handle:
            for line_no, line in enumerate(handle, 1):
                line = line.strip()
                if not line:
                    continue
                try:
                    value = json.loads(line)
                except json.JSONDecodeError as exc:
                    raise ValueError(f"{path}:{line_no}: invalid JSON: {exc}") from exc
                if isinstance(value, dict):
                    yield value
    except (EOFError, OSError) as exc:
        # A live recording keeps its gzip members open. Reading it before the
        # writer closes is useful for a quick check, so keep every complete line
        # and stop at the incomplete tail instead of failing the whole report.
        if "end-of-stream" not in str(exc) and "Compressed file ended" not in str(exc):
            raise
        print(f"warning: {path}: incomplete gzip tail (recording still open)", file=sys.stderr)


def expand_frame(event: dict) -> Iterator[dict]:
    """Expose a compact ``frame`` as the legacy logical events.

    Compact recordings store state, movement, look, observation and aim in one
    line. Analysis tools still want the old event types, so expand them here.
    Old recordings with separate events are unaffected.
    """
    common = {key: event.get(key) for key in FRAME_COMMON}
    common["_frame"] = True
    common["_file"] = event.get("_file")
    for source, target in FRAME_PARTS:
        payload = event.get(source)
        if not isinstance(payload, dict):
            continue
        child = dict(common)
        child.update(payload)
        child["type"] = target
        yield child


def iter_events(root: Path, dedupe: bool = True) -> Iterator[dict]:
    """Yield events from every stream, de-duplicating actor/events copies.

    The recorder intentionally writes key events to both the actor stream and
    the round event stream. Analysis must count each real action once.
    """
    root = Path(root)
    seen: set[tuple] = set()
    for path in sorted(root.rglob("*.jsonl")) + sorted(root.rglob("*.jsonl.gz")):
        for raw_event in iter_jsonl(path):
            raw_event.setdefault("_file", str(path.relative_to(root)))
            events = expand_frame(raw_event) if raw_event.get("type") == "frame" else (raw_event,)
            for event in events:
                if dedupe:
                    key = (
                        event.get("game"), event.get("round"), event.get("tick"),
                        event.get("ts_ms"), event.get("type"), event.get("actor"),
                        # Packet-level events can share a millisecond and a server
                        # tick; preserve them by sequence/nanotime.
                        event.get("nano_time"), event.get("seq"),
                    )
                    if key in seen:
                        continue
                    seen.add(key)
                yield event


def percentile(values: Iterable[float], p: float) -> float | None:
    data = sorted(float(v) for v in values if v is not None and math.isfinite(float(v)))
    if not data:
        return None
    if len(data) == 1:
        return data[0]
    rank = (len(data) - 1) * max(0.0, min(1.0, p))
    low = int(math.floor(rank))
    high = int(math.ceil(rank))
    if low == high:
        return data[low]
    return data[low] + (data[high] - data[low]) * (rank - low)


def mean(values: Iterable[float]) -> float | None:
    data = [float(v) for v in values if v is not None and math.isfinite(float(v))]
    if not data:
        return None
    return sum(data) / len(data)


def ecdf(values: Iterable[float]) -> list[tuple[float, float]]:
    data = sorted(float(v) for v in values if v is not None and math.isfinite(float(v)))
    if not data:
        return []
    result = []
    for index, value in enumerate(data, 1):
        result.append((value, index / len(data)))
    return result


def ks_statistic(a: Iterable[float], b: Iterable[float]) -> float | None:
    left = sorted(float(v) for v in a if v is not None and math.isfinite(float(v)))
    right = sorted(float(v) for v in b if v is not None and math.isfinite(float(v)))
    if not left or not right:
        return None
    i = j = 0
    best = 0.0
    while i < len(left) and j < len(right):
        if left[i] <= right[j]:
            i += 1
        else:
            j += 1
        best = max(best, abs(i / len(left) - j / len(right)))
    return best


def wasserstein(a: Iterable[float], b: Iterable[float]) -> float | None:
    left = sorted(float(v) for v in a if v is not None and math.isfinite(float(v)))
    right = sorted(float(v) for v in b if v is not None and math.isfinite(float(v)))
    if not left or not right:
        return None
    values = sorted(set(left + right))
    i = j = 0
    total = 0.0
    previous = values[0]
    for value in values:
        while i < len(left) and left[i] <= value:
            i += 1
        while j < len(right) and right[j] <= value:
            j += 1
        total += abs(i / len(left) - j / len(right)) * (value - previous)
        previous = value
    return total


def event_round(event: dict) -> int:
    try:
        return int(event.get("round") or 0)
    except (TypeError, ValueError):
        return 0


def is_human(event: dict) -> bool:
    return event.get("actor") is not None and not is_bot(event)


def is_bot(event: dict) -> bool:
    if event.get("bot"):
        return True
    # A fake player can be removed from BotManager before its disconnect event
    # is delivered. Keep generated bot names recognizable in old recordings.
    return bool(BOT_NAME.match(str(event.get("actor_name") or "")))


def human_shots(events: Iterable[dict]) -> list[dict]:
    return [e for e in events if e.get("type") == "shoot" and is_human(e)]


def bot_shots(events: Iterable[dict]) -> list[dict]:
    return [e for e in events if e.get("type") == "shoot" and is_bot(e)]


def actor_kind(event: dict) -> str:
    if event.get("bot"):
        return "bot"
    if event.get("actor"):
        return "human"
    return "system"


def compact_report(title: str, lines: list[str]) -> str:
    body = "\n".join(lines)
    return f"{title}\n{body}\n"
