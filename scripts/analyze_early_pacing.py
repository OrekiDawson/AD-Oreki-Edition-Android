#!/usr/bin/env python3
"""Analyze fresh-game player snapshots without mutating game state.

Input is a JSONL manifest with one snapshot per line:
  {"monotonic_ms": 1234.5, "wall_utc": "2026-...", "player": "path/player.json"}

The analyzer reports first-observed early-game milestones, order conflicts, and
missing observations. It never writes game saves and never changes mechanics.
"""
from __future__ import annotations

import argparse
import json
import math
import re
from pathlib import Path
from typing import Any

SCHED_RE = re.compile(r"act\s+(\w+)\s+@(\d+)ms\s+gap=(-?\d+)\s+taskGap=(-?\d+)")


def log10_value(value: Any) -> float | None:
    if value is None:
        return None
    if isinstance(value, dict):
        try:
            mantissa = float(value.get("mantissa", 0.0))
            exponent = float(value.get("exponent", 0.0))
            if mantissa <= 0:
                return None
            return math.log10(mantissa) + exponent
        except (TypeError, ValueError):
            return None
    try:
        number = float(value)
    except (TypeError, ValueError):
        return None
    return math.log10(number) if number > 0 else None


def number(value: Any) -> float:
    if isinstance(value, dict):
        try:
            return float(value.get("mantissa", 0.0)) * (10.0 ** float(value.get("exponent", 0.0)))
        except (TypeError, ValueError, OverflowError):
            return 0.0
    try:
        return float(value or 0)
    except (TypeError, ValueError):
        return 0.0


def parse_scheduler_actions(lines: list[str]) -> list[dict[str, Any]]:
    actions: list[dict[str, Any]] = []
    for line in lines:
        match = SCHED_RE.search(line)
        if match:
            actions.append({
                "task": match.group(1),
                "at_ms": int(match.group(2)),
                "gap_ms": int(match.group(3)),
                "task_gap_ms": int(match.group(4)),
            })
    return actions


def bit_count(value: Any) -> int:
    try:
        return int(value or 0).bit_count()
    except (TypeError, ValueError, AttributeError):
        return 0


def extract(save: dict[str, Any]) -> dict[str, Any]:
    auto = save.get("auto") or {}
    dimensions = auto.get("dimensions") or []
    challenge = save.get("challenge") or {}
    normal = challenge.get("normal") or {}
    infinity = challenge.get("infinity") or {}
    replicanti = save.get("replicanti") or {}
    records = save.get("records") or {}
    this_eternity = records.get("thisEternity") or {}
    return {
        "lastUpdate": save.get("lastUpdate"),
        "tutorialActive": save.get("tutorialActive"),
        "tutorialState": save.get("tutorialState"),
        "antimatter_log10": log10_value(save.get("antimatter")),
        "ad_purchased": [
            int(number(item.get("bought")))
            if isinstance(item, dict) and item.get("bought") is not None
            else int(number(item.get("bulk")))
            for item in dimensions
        ] if isinstance(dimensions, list) else [],
        "ad_unlocked": [
            bool(item.get("isUnlocked")) if isinstance(item, dict) else False
            for item in dimensions
        ] if isinstance(dimensions, list) else [],
        "dimension_boosts": number(save.get("dimensionBoosts")),
        "galaxies": number(save.get("galaxies")),
        "infinity_points_log10": log10_value(save.get("infinityPoints")),
        "infinities": number(save.get("infinities")),
        "big_crunches": number(save.get("bigCrunches")),
        "brake": bool(save.get("brake")),
        "break_physical": (log10_value(this_eternity.get("maxAM")) or -math.inf) > math.log10(1.7976931348623157e308),
        "break_upgrade_bits": int(number(save.get("breakInfinityUpgradeBits"))),
        "infinity_upgrade_bits": int(number(save.get("infinityUpgradeBits"))),
        "normal_completed_bits": int(number(normal.get("completedBits"))),
        "normal_completed_count": bit_count(normal.get("completedBits")),
        "infinity_completed_bits": int(number(infinity.get("completedBits"))),
        "infinity_completed_count": bit_count(infinity.get("completedBits")),
        "id_purchases": [
            int(number(item.get("purchases")))
            for item in (save.get("infinityDims") or [])
            if isinstance(item, dict)
        ],
        "replicanti_unlocked": bool(replicanti.get("unl")),
        "replicanti_log10": log10_value(replicanti.get("amount")),
        "eternities": number(save.get("eternities")),
        "big_eternities": number(save.get("bigEternities")),
        "eternity_points_log10": log10_value(save.get("eternityPoints")),
        "realities": number(save.get("realities")),
        "scheduler_actions": [],
    }


def milestone_predicates() -> list[tuple[str, Any]]:
    def ad_bought(index: int):
        return lambda s: index < len(s["ad_purchased"]) and s["ad_purchased"][index] > 0

    def ad_unlocked(index: int):
        return lambda s: index < len(s["ad_unlocked"]) and s["ad_unlocked"][index]

    return [
        ("AD1 bought", ad_bought(0)),
        ("AD4 bought", ad_bought(3)),
        ("AD6 unlocked", ad_unlocked(5)),
        ("AD8 unlocked", ad_unlocked(7)),
        ("galaxy", lambda s: s["galaxies"] >= 1),
        ("Big Crunch", lambda s: s["big_crunches"] >= 1),
        ("infinity upgrade", lambda s: s["infinity_upgrade_bits"] != 0),
        ("normal challenge completed (non-C1)", lambda s: bool(s["normal_completed_bits"] & ~1)),
        ("Break observed", lambda s: s["break_physical"] or s["brake"] or s["break_upgrade_bits"] != 0),
        ("ID purchased", lambda s: any(v > 0 for v in s["id_purchases"])),
        ("IC completed", lambda s: s["infinity_completed_count"] >= 1),
        ("Replicanti unlocked", lambda s: s["replicanti_unlocked"] or (s["replicanti_log10"] or -math.inf) > -math.inf),
        ("Eternity", lambda s: s["big_eternities"] >= 1 or s["eternities"] >= 1),
    ]


def analyze(rows: list[dict[str, Any]]) -> dict[str, Any]:
    normalized: list[dict[str, Any]] = []
    for row in sorted(rows, key=lambda r: float(r["monotonic_ms"])):
        save = json.loads(Path(row["player"]).read_text(encoding="utf-8-sig"))
        item = extract(save)
        item["monotonic_ms"] = float(row["monotonic_ms"])
        item["wall_utc"] = row.get("wall_utc")
        log_path = row.get("scheduler_log")
        if log_path:
            item["scheduler_actions"] = parse_scheduler_actions(
                Path(log_path).read_text(encoding="utf-8", errors="replace").splitlines()
            )
        normalized.append(item)
    first: dict[str, dict[str, Any]] = {}
    predicates = milestone_predicates()
    for item in normalized:
        for name, predicate in predicates:
            if name not in first and predicate(item):
                first[name] = item
    # bigCrunches is a lifetime counter and may be reset by higher prestige;
    # infinities is the monotonic early-game signal for first Big Crunch.
    if "Big Crunch" in first:
        first["Big Crunch"] = next(
            (item for item in normalized if item["infinities"] >= 1),
            first["Big Crunch"],
        )
    ordered = [(name, first[name]["monotonic_ms"]) for name, _ in predicates if name in first]
    conflicts: list[dict[str, Any]] = []
    # These are observation-order constraints only. The user timing windows are
    # measurement targets and are deliberately not embedded as pass/fail gates.
    for earlier, later in (
        ("AD1 bought", "AD4 bought"),
        ("AD4 bought", "Big Crunch"),
        ("Big Crunch", "Break observed"),
        ("Break observed", "ID purchased"),
        ("ID purchased", "IC completed"),
        ("IC completed", "Replicanti unlocked"),
        ("Replicanti unlocked", "Eternity"),
    ):
        if earlier in first and later in first and first[later]["monotonic_ms"] < first[earlier]["monotonic_ms"]:
            conflicts.append({"earlier": earlier, "later": later,
                              "earlier_ms": first[earlier]["monotonic_ms"],
                              "later_ms": first[later]["monotonic_ms"]})
    missing = [name for name, _ in predicates if name not in first]
    actions = normalized[-1]["scheduler_actions"] if normalized else []
    gaps = [row["gap_ms"] for row in actions if row["gap_ms"] >= 0]
    scheduler = {
        "actions": actions,
        "action_count": len(actions),
        "min_gap_ms": min(gaps) if gaps else None,
        "max_gap_ms": max(gaps) if gaps else None,
        "below_10s_count": sum(1 for gap in gaps if gap < 10000),
    }
    return {
        "schema": 1,
        "snapshots": len(normalized),
        "first_observed": [
            {"milestone": name, "monotonic_ms": first[name]["monotonic_ms"],
             "wall_utc": first[name]["wall_utc"], "lastUpdate": first[name]["lastUpdate"]}
            for name in [p[0] for p in predicates] if name in first
        ],
        "order_conflicts": conflicts,
        "missing": missing,
        "scheduler": scheduler,
        "last_snapshot": normalized[-1] if normalized else None,
    }


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", required=True)
    parser.add_argument("--json", required=True)
    args = parser.parse_args()
    rows = [json.loads(line) for line in Path(args.manifest).read_text().splitlines() if line.strip()]
    result = analyze(rows)
    Path(args.json).write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 1 if result["order_conflicts"] else 0


if __name__ == "__main__":
    raise SystemExit(main())
