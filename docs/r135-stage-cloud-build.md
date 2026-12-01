# R135 阶段候选非发布云构建

该入口复用已注册的 `ci.yml` 手动调度和 `r135-stage-build.yml`。它构建精确的
Android 源码提交，使用临时测试密钥，不发布 Release，不上传 APK 或玩家存档；
构建回执仅包含源码、Web、运行 ID、产物哈希和测试签名信息。它不是正式发布验收。

## 前置条件

- `r135/android-stage-speed` 远端分支固定到待构建的 40 位源码 SHA；对该分支手动运行
  `ci.yml`，取得同一 SHA 的 `Source checks (no proprietary APK baseline)` 成功运行 ID。
  完整源码 CI 可能因私有输入缺失而失败，不得把失败的完整构建报告为通过。
- `r135/android-stage-speed-cloud` 包含此构建入口；此分支仅负责调度，不能替代源码回执。
- 专用 GitHub environment `android-r135-stage-candidate` 存在且要求审核；其自定义
  deployment branch policy 必须且只能允许 `r135/android-stage-speed-cloud`。
- 专用环境配置私有 bundle 地址、SHA-256、game JAR SHA-256 与只读下载令牌：
  `OREKI_BUILD_BUNDLE_URL`、`OREKI_BUILD_BUNDLE_SHA256`、`OREKI_GAME_JAR_SHA256`、
  `OREKI_BUILD_BUNDLE_TOKEN`。Web 来源 `OREKI_WEB_REF` 为完整固定提交 SHA。
  不得放入生产签名密钥；缺少输入或保护策略时构建失败。
- 专用环境的 `OREKI_OBSERVATION_COMMENT_ID` 必须指向本仓已有的、由
  `github-actions[bot]` 创建且以 `<!-- android-cloud-observation -->` 开头的状态评论。
  工作流只更新该评论，不新建评论；观测器不接受其他评论。

## 调度和核验

对 cloud 分支手动调度已注册的 `ci.yml`，输入 `r135_source_sha` 和
`r135_source_ci_run_id`。在 environment 所需审核完成后，检查同一运行的构建 job、
`r135-stage-build-identity` 回执中的源码 SHA、Web SHA、运行 ID、APK 哈希与签名信息。
同一 job 构建隔离 Debug APK，在 API 37 KVM 中核验设备安装 APK 的 SHA、清空数据并启动，
再调用观测器运行 180 分钟。观测器每 10 秒读取白名单内存字段、每 60 秒更新专用评论，
每 5 分钟上传脱敏摘要；摘要不是可恢复存档。构建回执、截图或观测完成均不能单独证明
游戏进度、ART 行为或发布资格；构建失败或等待审核时不得报告 PASS。

从本机推送相关分支时使用 `127.0.0.1:7897` 代理；不得提交或上传用户存档。
