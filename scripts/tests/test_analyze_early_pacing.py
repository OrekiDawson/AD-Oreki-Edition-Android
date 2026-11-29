import json
import tempfile
import unittest
from pathlib import Path

from scripts.analyze_early_pacing import analyze, extract


def save(*, am=10, ad1=0, db=0, gal=0, ip=0, infinities=0, bc=0, iu=0,
         normal=0, break_bits=0, id1=0, ic=0, repl=False, et=0):
    return {
        "lastUpdate": 1,
        "tutorialActive": False,
        "tutorialState": 0,
        "antimatter": {"mantissa": float(am), "exponent": 0.0},
        "auto": {"dimensions": [
            {"bought": ad1 if i == 0 else 0, "isUnlocked": i < 8}
            for i in range(8)
        ]},
        "dimensionBoosts": db,
        "galaxies": gal,
        "infinityPoints": {"mantissa": float(ip or 0), "exponent": 0.0},
        "infinities": infinities,
        "bigCrunches": bc,
        "brake": False,
        "breakInfinityUpgradeBits": break_bits,
        "infinityUpgradeBits": iu,
        "challenge": {
            "normal": {"completedBits": normal},
            "infinity": {"completedBits": ic},
            "eternity": {"completions": [0] * 12, "current": 0, "unlocked": 0},
        },
        "infinityDims": [{"purchases": id1}] + [{"purchases": 0}] * 7,
        "replicanti": {"unl": repl, "amount": {"mantissa": 0.0, "exponent": 0.0}},
        "eternities": et,
        "bigEternities": et,
        "eternityPoints": {"mantissa": 0.0, "exponent": 0.0},
        "realities": 0,
        "records": {"thisEternity": {"maxAM": {"mantissa": 1.0, "exponent": 0.0}}},
    }


class EarlyPacingAnalysisTests(unittest.TestCase):
    def test_extract_uses_observable_save_fields(self):
        state = extract(save(ad1=3, db=4, gal=1, infinities=2, bc=1, iu=1,
                             normal=2, break_bits=1, id1=1, ic=1, repl=True, et=1))
        self.assertEqual(state["ad_purchased"][0], 3)
        self.assertEqual(state["galaxies"], 1)
        self.assertEqual(state["big_crunches"], 1)
        self.assertEqual(state["infinity_upgrade_bits"], 1)
        self.assertEqual(state["normal_completed_count"], 1)
        self.assertTrue(state["replicanti_unlocked"])
        self.assertEqual(state["eternities"], 1)

    def test_analyze_reports_exact_first_observation_and_conflict(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rows = []
            for i, payload in enumerate((save(ad1=1, db=1, infinities=1),
                                         save(ad1=1, db=2, gal=1, infinities=1, bc=1))):
                path = root / f"{i}.json"
                path.write_text(json.dumps(payload))
                rows.append({"monotonic_ms": i * 1000.0, "wall_utc": f"t{i}", "player": str(path)})
            result = analyze(rows)
        self.assertEqual(result["snapshots"], 2)
        self.assertEqual(result["first_observed"][0]["monotonic_ms"], 0.0)
        self.assertIn("Big Crunch", [x["milestone"] for x in result["first_observed"]])
        self.assertIn("Eternity", result["missing"])

    def test_scheduler_actions_use_monotonic_gap_ms(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            save_path = root / "player.json"
            save_path.write_text(json.dumps(save(ad1=1)))
            log_path = root / "sched.log"
            log_path.write_text(
                "I OREKI_SCHED: act bulk @1000ms gap=-1 taskGap=-1\n"
                "I OREKI_SCHED: act idBuy @11020ms gap=10020 taskGap=-1\n"
                "I OREKI_SCHED: act bulk @21010ms gap=9990 taskGap=20010\n"
            )
            result = analyze([{
                "monotonic_ms": 30000.0, "wall_utc": "t", "player": str(save_path),
                "scheduler_log": str(log_path),
            }])
        self.assertEqual(result["scheduler"]["action_count"], 3)
        self.assertEqual(result["scheduler"]["min_gap_ms"], 9990)
        self.assertEqual(result["scheduler"]["below_10s_count"], 1)

    def test_timing_windows_are_not_encoded_as_mechanic_failures(self):
        source = Path(__file__).resolve().parents[1].joinpath("analyze_early_pacing.py").read_text()
        for forbidden in ("720", "900", "1080", "1320", "1800", "2100"):
            self.assertNotIn(f'"{forbidden}"', source)

    def test_persisted_replicanti_observation_after_eternity_is_not_an_order_conflict(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            rows = []
            for i, payload in enumerate((
                save(ad1=1, ip=1, infinities=1, normal=2, id1=1, ic=1, et=1),
                save(ad1=1, ip=1, infinities=1, normal=2, id1=1, ic=1, repl=True, et=1),
            )):
                path = root / f"{i}.json"
                path.write_text(json.dumps(payload))
                rows.append({"monotonic_ms": i * 1000.0, "wall_utc": f"t{i}", "player": str(path)})
            result = analyze(rows)
        self.assertEqual(result["order_conflicts"], [])
        self.assertNotIn("Replicanti unlocked", result["missing"])
        self.assertNotIn("Eternity", result["missing"])


if __name__ == "__main__":
    unittest.main()
