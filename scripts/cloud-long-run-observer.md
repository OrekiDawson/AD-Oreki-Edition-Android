# Android 云端长跑观测器

此候选以游戏 tick 中的内存字段为源，限定 Debug 应用且仅在私有文件标记存在时记录白名单字段。空值表示读不到或数值不适合取对数，不代表零；记录不能证明阶段完成或验收通过。不会读取、复制或上传玩家存档。五分钟检查点是进度摘要，不是可恢复存档。

集成到独立的 GitHub-hosted API 37 headless 游戏任务：构建包含该代码的 Debug APK，核对构建源码 SHA、APK SHA 和设备实际安装字节；在独占临时 AVD 中启动游戏并确认进入真实游戏。授予该任务 `issues: write`，提供已有的、由 `github-actions[bot]` 创建且以 `<!-- android-cloud-observation -->` 开头的专用 Issue 评论 ID。不要使用其他任务的评论。

安装 `@actions/artifact@6.3.1` 到独立临时目录，将 `ANDROID_OBSERVER_ARTIFACT_MODULE` 指向该目录，并在同一 Actions 步骤中运行（需要 Actions 运行时制品凭据）：

```sh
GH_TOKEN="$GITHUB_TOKEN" python3 scripts/cloud_long_run_observer.py \
  --device emulator-5554 --repo "$GITHUB_REPOSITORY" --comment "$OBSERVATION_COMMENT_ID" \
  --seconds 10800 --output "$RUNNER_TEMP/android-observation"
```

程序验证 hosted runner、API 37、Debug 包及专用评论，读取对应游戏 PID 的 `OREKI_CLOUD_SAMPLE`，每 10 秒记录一次，60 秒更新同一评论，300 秒生成并上传单独的摘要制品；日志断流、间隔异常、评论写失败或上传失败时退出失败。任务结束后可仅上传输出目录下的 `samples.jsonl`、`checkpoint-*.json` 和 `status.json`。这些文件仅保存明确白名单字段。取消或 runner 突然失效时尚未完成上传的摘要可能丢失。不要上传 AVD 目录、完整 logcat 或 `player.json`。

该脚本不构建、安装、启动、清档或恢复游戏；需由集成工作流负责，并确保无需手动干预。当前未完成真实 APK 编译或云端设备验证，不得作为长跑验收证据。
