# R133 Android cloud KVM API 37 smoke

Status: **PASS** on GitHub-hosted `ubuntu-latest` (`ubuntu26`, x86_64), 2026-11-29.

- Workflow: [.github/workflows/android-cloud-kvm-api37-smoke.yml](../../../.github/workflows/android-cloud-kvm-api37-smoke.yml)
- Base: GitHub Android `main` at `b0a8bcee487e78bbd59847feefafc75edfd40c5f`
- Branch: `r133/android-cloud-kvm-api37`
- Final successful run: https://github.com/OrekiDawson/AD-Oreki-Edition-Android/actions/runs/46274531702
- Exact run commit: `4e35b8a63addaa1083270445a46a1e25d15be67e`
- Evidence artifact: https://github.com/OrekiDawson/AD-Oreki-Edition-Android/actions/runs/46274531702/artifacts/15314844003 (`sha256:50f06d4c06d1d7bba8c8d977cd7865baa54b9f2c47508bb6665089c89f4e3c99`)
- Earlier successful discovery run: https://github.com/OrekiDawson/AD-Oreki-Edition-Android/actions/runs/46273456031
- Candidate source: run `46167812809`, source `bf53e4bcfd2431d7a3b894fcef19251fb900b6db`
- APK: `32e5553f0562a8d4c9d6bdea3ead3fa1384faf2c9643bf452a1cdd8a9c579a91` (81,771,919 bytes), non-production candidate

## Commits

```text
f7ac3f0bd6595be2de2c6c10fde9b52f756df07d R133：增加 Android 云端 KVM API 37 冒烟
1f0f31d9610f431f024fbacc66d39485e7b71728 R133：修正云端冒烟 SDK 工具入口
3ffcf69839209abc535ef611661465eba6c194c8 R133：修正云端冒烟 SDK 许可与路径
799e070289bfba4f913ab80208770f159734e585 R133：稳定云端冒烟前台窗口判定
4e35b8a63addaa1083270445a46a1e25d15be67e R133：归档最终云端 KVM API 37 通过证据
cb5fc2c0991b61bbb3f06d1af946808a7a7b79bf R133：绑定云端冒烟到 Android 主线基线
```

## Result

| Check | Result | Evidence |
| --- | --- | --- |
| Hosted KVM | PASS | `/dev/kvm` is read/write; `kvm_intel` loaded; `vmx` CPU flag |
| API 37 boot | PASS | `sys.boot_completed=1`, SDK 37, Android 17, x86_64 |
| Headless ADB | PASS | `emulator-5554` online, `ro.kernel.qemu=1`, AVD `r133-cloud-api37` |
| APK install | PASS | Streamed install succeeded; installed base APK hash equals candidate hash |
| App launch | PASS | `Status: ok`, `LaunchState: COLD`, `MainActivity` top-resumed and visible |
| Stability smoke | PASS | PID 3010 alive after five seconds; no fatal/VerifyError/ClassNotFound entries |

The implementation reused the existing candidate artifact and API 37 package/build-tool conventions. Three setup defects were found and fixed during the first hosted attempts: runner-local `sdkmanager` resolution, license acceptance under `pipefail`, and a transient missing top-resumed record immediately after launch. The final foreground gate accepts either top-resumed or a visible package window after `Status: ok`, while still requiring five-second process liveness.

## Boundary

This proves hosted KVM/API 37 headless emulator capability plus candidate install, cold launch, five-second liveness, screenshot, and crash scan. It does not prove gameplay pacing, long-run progression, save compatibility, hybrid signing, ARM64 behavior, or a production deployment. No local AVD, APK deployment, stable release, or pull request was created. No APK artifact was missing.

The reusable workflow accepts another successful candidate run ID and APK hash. If `candidate_run_id` is blank, it records an intentional OS boot/ADB-only result.
