# R133 Android cloud KVM API 37 smoke

Status: **PASS** on GitHub-hosted `ubuntu-latest` (`ubuntu26`, x86_64), 2026-11-29.

- Workflow: [.github/workflows/android-cloud-kvm-api37-smoke.yml](../../../.github/workflows/android-cloud-kvm-api37-smoke.yml)
- Final successful run: https://github.com/OrekiDawson/AD-Oreki-Edition-Android/actions/runs/46274054338
- Branch / run commit: `r133/android-cloud-kvm-api37` / `d3634e369594c6826e371ce6d3dfdc16f63d38ab`
- Evidence artifact: https://github.com/OrekiDawson/AD-Oreki-Edition-Android/actions/runs/46274054338/artifacts/15315860051 (`sha256:07fb48d6d2501fd881463dc4fc99a0f4aebe08bf8371c5083d7787054be7cac2`)
- Initial successful discovery run: https://github.com/OrekiDawson/AD-Oreki-Edition-Android/actions/runs/46273456031
- Candidate source: run `46167812809`, source `bf53e4bcfd2431d7a3b894fcef19251fb900b6db`
- APK: `32e5553f0562a8d4c9d6bdea3ead3fa1384faf2c9643bf452a1cdd8a9c579a91` (81,771,919 bytes), non-production candidate

## Result

| Check | Result | Evidence |
| --- | --- | --- |
| Hosted KVM | PASS | `/dev/kvm` is read/write; hypervisor module loaded; `vmx` CPU flag |
| API 37 boot | PASS | `sys.boot_completed=1`, SDK 37, Android 17, x86_64 |
| Headless ADB | PASS | `emulator-5554` online, `ro.kernel.qemu=1`, AVD `r133-cloud-api37` |
| APK install | PASS | Streamed install succeeded; installed base APK hash equals candidate hash |
| App launch | PASS | `Status: ok`, `LaunchState: COLD`, `MainActivity` top-resumed and visible |
| Stability smoke | PASS | PID 3144 alive after five seconds; no fatal/VerifyError/ClassNotFound entries |

An automatic rerun of evidence commit `c1bee6a6` briefly missed the top-resumed entry immediately after a successful launch. That rerun still showed the package process alive. The workflow was changed to accept either top-resumed or a visible package window after `Status: ok`, while still requiring five-second process liveness. Final dispatch `46274054338` passed both foreground checks.

## Boundary

This proves hosted KVM/API 37 headless emulator capability plus candidate install, cold launch, five-second liveness, screenshot, and crash scan. It does not prove gameplay pacing, long-run progression, save compatibility, hybrid signing, ARM64 behavior, or a production deployment. No local AVD, APK deployment, stable release, or pull request was created.

The reusable workflow accepts another successful candidate run ID and APK hash. If `candidate_run_id` is blank, it records an intentional OS boot/ADB-only result.
