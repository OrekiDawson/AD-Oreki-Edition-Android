from pathlib import Path
import unittest
import re
P = Path(__file__).resolve().parents[2] / "app/src/main/kotlin/kajfosz/antimatterdimensions/oreki"
class FirstEternityContracts(unittest.TestCase):
    def test_source_guards(self):
        g = (P / "OrekiAutoEternityGate.kt").read_text()
        for x in ("FIRST_ETERNITY_DWELL_MS", "firstEternityDwellRemainingMs", "first-eternity-dwell"):
            self.assertNotIn(x, g)
        r = g.split("fun reason(): String {", 1)[1].split("fun allowed()", 1)[0]
        for x in ("OrekiAutomationScheduler.isEnabled()", "autoEternitySwitchOn()", "bootstrapActive()", "adoptionDriveActive()", "GameApi.isDoomed()", "GameApi.isBroken()", "GameApi.canEternity()", "currentEternityChallengeCanBeCompleted()", "shouldHoldEternityForEc4Entry()"):
            self.assertIn(x, r)
        c = g.split("fun challengeAutoStartAllowed(): Boolean {", 1)[1].split("private var lastChallengeBlockedAtMs", 1)[0]
        for x in ("OrekiAutomationScheduler.isEnabled()", "autoEternitySwitchOn()", "bootstrapActive()", "adoptionDriveActive()", "GameApi.canEternity()"):
            self.assertIn(x, c)
        s = (P / "OrekiStageAuto.kt").read_text()
        gate = s.split("private fun eternityGateReason(): String {", 1)[1].split("private fun tickEternityGated()", 1)[0]
        self.assertIn("OrekiAutoEternityGate.reason()", gate)
        guard = re.search(
            r'\bif\s*\(\s*crunchSkipFrames\s*>\s*0\s*\)\s*'
            r'(?:return\s+"same-frame-crunch"|\{\s*return\s+"same-frame-crunch"\s*;?\s*\})',
            gate,
        )
        self.assertIsNotNone(guard, "Missing same-frame crunch rejection")
        self.assertLess(guard.start(), gate.index('return "allow"'))
        self.assertIn("GameApi.eternityTick()", s)
        c = (P / "OrekiCrunchPolicy.kt").read_text()
        for x in ("ETERNITY_HOLD_MAX_MS", 'Decision(false, "eternity-hold")', 'Decision(true, "eternity-hold-timeout")'):
            self.assertIn(x, c)
if __name__ == "__main__":
    unittest.main()
