# R134 Android 首次 Reality 后资源链修复记录

## 结论

首个可重复的真实业务断点不在 Reality 结算本身，而在首次永恒后的基础自动购买器恢复：

1. 新档首帧读到原版 `autobuyersOn=false`，`OrekiPlayerIntent.refresh()` 将其登记为永久玩家否决。
2. `enableEarly()` 因而跳过，但已消费一次性 `earlyAutomationApplied` 闩锁。
3. 调度器随后恢复原版总开关，8 个维度自动器和计数频率仍保持 `isUnlocked=false`。
4. 永恒重置后 `reconcileManagedAutobuyer()` 又因未解锁永久跳过，只能靠 StageAuto 每 10 秒一次的经济动作手动维持，形成资源链停滞风险。

R133 失败存档 `reports/R133/api37-fresh-404e8019/stall-saves.tar` 中可直接读回全部 8 个维度自动器和计数频率为 `isUnlocked=false/isActive=true`。

## 修复

- 原版总开关和单项控制不再形成跨 tick 永久否决；只有 MOD 独立总开关关闭托管。
- 每个新的策略 tick 先检查 `isUnlocked`，仅当明确读回 false 时走原版 setter 恢复解锁，再对账 active/mode。
- 读回 null 时 fail-closed，不猜绑定，不伪造资源或购买。

## 定向证据

- 基线 HEAD：`697435f2baaf8dc9507d0e17f6ca8e82e5b206f8`
- 修复 Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
- 提交后重建 APK SHA-256：`27d8d4c151d8e05dabef234a3f7516e4dd841163515866ab682513d9ff9ba09f`
- 固定失败存档 SHA-256：`fb7653959b33c7a0439e4bd65f4f3ce487c985088a0e9041c37bebd3691626e5`
- 最终 APK 首拍日志：`reports/R134/final-verified-key.log`
- 最终 APK 自动保存回读：`reports/R134/final-verified-summary.json`

修复包在同一失败存档启动首拍记录：

```text
OREKI_AUB unlocked=9 already=0 nofield=0 failed=0 activeOff=0
detail=dim1:on,dim2:on,dim3:on,dim4:on,dim5:on,dim6:on,dim7:on,dim8:on,tickspeed:on
```

随后真实存档读回：

```text
8 × dimensions[*].isUnlocked=true, isActive=true, mode=10
tickspeed.isUnlocked=true, isActive=true, mode=1
dim1.bulk: 16 -> 32
dim1.cost: 48 -> 116
tickspeed.lastTick: 持续进入真实原版购买执行值
```

## 命令与退出码

| 命令 | 退出码 | 证据 |
|---|---:|---|
| 提交后 `./gradlew :app:assembleDebug --offline --stacktrace`，`ANDROID_HOME=/home/oreki/Android/Sdk` | 0 | `reports/R134/post-commit-assemble-debug.log` |
| 三项受管策略 JUnit4 测试直跑，共 12 tests | 0 | `reports/R134/junitcore-contract-tests.log` |
| `git diff --check` | 0 | 本轮工作树 |
| `python3 scripts/check_automation_scheduler.py` | 1 | `reports/R134/automation-check-pass.log` |

静态契约脚本仍失败 2 项：Gradle `testDebugUnitTest` 在本次 JDK 25 环境下对指定三类测试返回成功但未生成 JUnit XML，脚本因此读到 `0/0/0/0`。直接 JUnitCore 已实际执行并通过 12 项，不把 XML 缺失冒充业务失败或业务 PASS。

首次 AVD 启动使用 `-gpu swiftshader_indirect` 时发生宿主 RenderThread SIGSEGV；改用后台无头 `-gpu off` 后 API37 AVD 正常启动，未抢占桌面焦点。

## 剩余阻断

- 本轮修复只完成首个真实资源链断点闭环，尚无当前候选从新档到首次 Reality、终局和约 180 分钟 PACING 的真实证据。
- 本轮未执行 Release/R8/签名/发布，也未 push、开 PR 或触发付费审查。
