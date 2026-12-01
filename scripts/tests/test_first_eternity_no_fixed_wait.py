from pathlib import Path
import unittest
import re
P = Path(__file__).resolve().parents[2] / "app/src/main/kotlin/kajfosz/antimatterdimensions/oreki"


def kotlin_code(source):
    """Mask comments and unrelated literals while preserving source positions."""
    out = list(source)
    i = 0
    while i < len(source):
        start = i
        if source.startswith("//", i):
            end = source.find("\n", i)
            i = len(source) if end < 0 else end
        elif source.startswith("/*", i):
            i += 2
            depth = 1
            while i < len(source) and depth:
                if source.startswith("/*", i):
                    depth += 1
                    i += 2
                elif source.startswith("*/", i):
                    depth -= 1
                    i += 2
                else:
                    i += 1
            if depth:
                raise AssertionError("Unterminated Kotlin block comment")
        elif source.startswith('"""', i):
            end = source.find('"""', i + 3)
            if end < 0:
                raise AssertionError("Unterminated Kotlin raw string")
            i = end + 3
        elif source[i] in ('"', "'"):
            quote = source[i]
            i += 1
            while i < len(source):
                if source[i] == "\\":
                    i += 2
                elif source[i] == quote:
                    i += 1
                    break
                else:
                    i += 1
            else:
                raise AssertionError("Unterminated Kotlin literal")
            if source[start:i] in ('"same-frame-crunch"', '"allow"'):
                continue
        else:
            i += 1
            continue
        for j in range(start, min(i, len(source))):
            if out[j] != "\n":
                out[j] = " "
    return "".join(out)


def assert_same_frame_guard(source):
    code = kotlin_code(source)
    match = re.search(r'\bprivate\s+fun\s+eternityGateReason\s*\(\s*\)\s*:\s*String\s*\{', code)
    if match is None:
        raise AssertionError("Missing eternityGateReason function")
    start = match.end()
    depth = 1
    for end in range(start, len(code)):
        if code[end] == "{":
            depth += 1
        elif code[end] == "}":
            depth -= 1
            if depth == 0:
                break
    else:
        raise AssertionError("Unterminated eternityGateReason function")
    gate = code[start:end]
    if "OrekiAutoEternityGate.reason()" not in gate:
        raise AssertionError("Missing base eternity gate")
    guard = re.search(
        r'\bif\s*\(\s*crunchSkipFrames\s*>\s*0\s*\)\s*'
        r'(?:return\s+"same-frame-crunch"|\{\s*return\s+"same-frame-crunch"\s*;?\s*\})',
        gate,
    )
    allow = re.search(r'\breturn\s+"allow"', gate)
    if guard is None:
        raise AssertionError("Missing same-frame crunch rejection")
    if allow is None or guard.start() >= allow.start():
        raise AssertionError("Missing same-frame crunch rejection before allow")
    return start + guard.start(), start + guard.end()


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
        assert_same_frame_guard(s)
        self.assertIn("GameApi.eternityTick()", s)
        c = (P / "OrekiCrunchPolicy.kt").read_text()
        for x in ("ETERNITY_HOLD_MAX_MS", 'Decision(false, "eternity-hold")', 'Decision(true, "eternity-hold-timeout")'):
            self.assertIn(x, c)

    def test_same_frame_guard_mutations(self):
        prefix = 'private fun eternityGateReason(): String {\n  OrekiAutoEternityGate.reason()\n'
        suffix = '\n  return "allow"\n}\n'
        line = 'if (crunchSkipFrames > 0) return "same-frame-crunch"'
        block = 'if (crunchSkipFrames > 0) { return "same-frame-crunch"; }'
        for guard in (line, block):
            with self.subTest(valid=guard):
                assert_same_frame_guard(prefix + guard + suffix)
            for commented in ('// ' + guard, '/* ' + guard + ' */',
                              '/* outer /* nested */ ' + guard + ' */'):
                with self.subTest(commented=commented):
                    with self.assertRaisesRegex(AssertionError, "Missing same-frame crunch rejection$"):
                        assert_same_frame_guard(prefix + commented + suffix)
        for mutated in (prefix + suffix + line,
                        prefix + 'return "allow"\n' + line + '\n}'):
            with self.subTest(mutated=mutated):
                with self.assertRaises(AssertionError):
                    assert_same_frame_guard(mutated)
        assert_same_frame_guard(prefix + 'val brace = "}" // }\n' + block + suffix)

        source = (P / "OrekiStageAuto.kt").read_text()
        start, end = assert_same_frame_guard(source)
        for guard in (line, block, line + ';'):
            # A comment repeating the guard must not change the selected span.
            variant = '// ' + line + '\n' + source[:start] + guard + source[end:]
            guard_start, guard_end = assert_same_frame_guard(variant)
            original = variant[guard_start:guard_end]
            for commented in ('// ' + original.replace('\n', '\n// ') + '\n',
                              '/* ' + original + ' */'):
                with self.subTest(real_source=guard, commented=commented):
                    with self.assertRaisesRegex(AssertionError, "Missing same-frame crunch rejection$"):
                        assert_same_frame_guard(variant[:guard_start] + commented + variant[guard_end:])

        same_line = prefix + line + '; return "allow"\n}'
        start, end = assert_same_frame_guard(same_line)
        commented = same_line[:start] + '// ' + same_line[start:end] + '\n' + same_line[end:]
        self.assertIn('return "allow"', kotlin_code(commented))
        with self.assertRaisesRegex(AssertionError, "Missing same-frame crunch rejection$"):
            assert_same_frame_guard(commented)

if __name__ == "__main__":
    unittest.main()
