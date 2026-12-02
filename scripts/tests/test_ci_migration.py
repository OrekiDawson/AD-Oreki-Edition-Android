"""Static fail-closed guard for the staged single-repository migration."""
import pathlib
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[2]


class UnifiedMigrationTests(unittest.TestCase):
    def test_hosted_candidate_cannot_run_on_public_pull_request(self):
        text = (ROOT / ".github/workflows/candidate-unified.yml").read_text()
        self.assertIn("  workflow_dispatch:", text)
        self.assertNotIn("  pull_request:", text)
        self.assertNotIn("  repository_dispatch:", text)
        # Only main and the migration branch may dispatch a signed build.
        self.assertIn("refs/heads/ci/r105-public-build-migration", text)
        self.assertIn('[[ "$GITHUB_REF" == "refs/heads/main" ]]', text)
        self.assertIn('[[ "$sha" == "$GITHUB_SHA" ]]', text)
        self.assertIn("runs-on: ubuntu-latest", text)
        self.assertNotIn("self-hosted", text)
        self.assertIn("environment: android-signing", text)

    def test_secret_stage_and_cleanup(self):
        text = (ROOT / ".github/workflows/candidate-unified.yml").read_text()
        key_pos = text.index("      - name: Stage original production signing key")
        build_pos = text.index("      - name: Build AGP 9.5.2 full-game release APK")
        evidence_pos = text.index("      - name: Write AGP provenance, candidate metadata and release manifest")
        cleanup_pos = text.index("      - name: Remove temporary signing material")
        self.assertLess(key_pos, build_pos)
        self.assertLess(build_pos, evidence_pos)
        self.assertLess(evidence_pos, cleanup_pos)
        self.assertIn("if: always()", text[cleanup_pos:cleanup_pos + 130])
        self.assertIn("secrets.OREKI_KEYSTORE_B64", text)
        self.assertIn("secrets.OREKI_KS_PASS", text)

    def test_no_unpinned_private_resource_download(self):
        text = (ROOT / ".github/workflows/candidate-unified.yml").read_text()
        self.assertIn("OREKI_BUILD_BUNDLE_SHA256", text)
        self.assertIn("secrets.OREKI_BUILD_INPUT_RCLONE_OBJECT", text)
        self.assertIn("secrets.OREKI_BUILD_INPUT_RCLONE_CONFIG_B64", text)
        self.assertIn("python3 source/scripts/fetch_build_bundle.py", text)
        self.assertLess(text.index("Require protected cloud input configuration"),
                        text.index("Prepare hosted Android SDK and Gradle"))
        self.assertIn("protected input object is not configured", text)
        self.assertIn("protected input credential is not configured", text)
        self.assertNotIn("OREKI_BUILD_BUNDLE_URL", text)
        self.assertNotIn("OREKI_BUILD_BUNDLE_TOKEN", text)
        self.assertIn("tar.extractall(root, filter='data')", text)
        self.assertIn("cargo build --release --offline", text)

    def test_separate_independent_verification(self):
        text = (ROOT / ".github/workflows/verify-unified.yml").read_text()
        self.assertIn("workflows: [Android candidate build]", text)
        self.assertIn("runs-on: ubuntu-latest", text)
        self.assertIn("github.event.workflow_run.conclusion == 'success'", text)
        self.assertIn("apksigner", text)
        self.assertIn("sha256sum -c SHA256SUMS.txt", text)

    def test_legacy_private_dispatch_is_removed(self):
        # The deleted physical repo must not be referenced by any retained entrypoint.
        self.assertFalse((ROOT / ".github/workflows/candidate.yml").exists())
        for path in (ROOT / ".github/workflows").glob("*.yml"):
            text = path.read_text()
            self.assertNotIn("AD-Oreki-Private-Build", text, str(path))
            self.assertNotIn("ANDROID_PRIVATE_BUILDER_TOKEN", text, str(path))

    def test_release_workflow_is_three_remote_plus_local_pull(self):
        text = (ROOT / ".github/workflows/release-unified.yml").read_text()
        self.assertIn("--channels github,onedrive,gdrive", text)
        self.assertNotIn("AD_LOCAL_SFTP_REMOTE", text)
        self.assertNotIn("AD_LOCAL_SFTP_DIR", text)
        self.assertNotIn("local_sftp_publish", text)
        self.assertIn("local (dev pull)", text)
        local_pull = (ROOT / "scripts/pull_stable_release.py").read_text()
        self.assertIn("local-channel-receipt.json", local_pull)
        self.assertIn("os.replace(", local_pull)

    def test_release_pipeline_validation_never_publishes_stable(self):
        text = (ROOT / ".github/workflows/release-validate-unified.yml").read_text()
        self.assertIn("workflow_dispatch:", text)
        self.assertNotIn("  push:", text)
        self.assertIn("VALIDATE-ONLY", text)
        self.assertIn("--draft", text)
        self.assertIn("trap cleanup EXIT", text)
        self.assertIn("_validate/", text)
        self.assertIn("Stable Latest changed during validation", text)
        self.assertNotIn("--latest", text)
        self.assertNotIn("PUBLISH-STABLE", text)
        self.assertIn("environment: stable-release", text)
        self.assertIn("ad-oreki-candidate", text)
        self.assertIn("avd-checks.json", text)

    def test_agp_phase1_project_is_real_and_ci_guarded(self):
        settings = (ROOT / "settings.gradle.kts").read_text()
        root_build = (ROOT / "build.gradle.kts").read_text()
        app = (ROOT / "app/build.gradle.kts").read_text()
        props = (ROOT / "gradle.properties").read_text()
        ci = (ROOT / ".github/workflows/ci.yml").read_text()
        self.assertIn('include(":app")', settings)
        self.assertIn('id("com.android.application") version "9.5.2"', root_build)
        self.assertIn('id("com.android.application")', app)
        self.assertIn("compileSdk = 37", app)
        self.assertIn("build/kt/generated", app)
        # AGP 9 built-in Kotlin: no Kotlin Gradle Plugin and no legacy fallbacks.
        self.assertNotIn("org.jetbrains.kotlin.android", root_build + app)
        self.assertNotIn("builtInKotlin", props)
        self.assertNotIn("android.newDsl", props)
        self.assertIn("AGP 专有输入构建（缺输入时明确 NOT RUN）", ci)
        self.assertIn("scripts/verify_agp_parity.py", ci)
        self.assertIn("--verify-abi", ci)
        self.assertIn("agp-kotlin-dex", ci)

    def test_root_app_is_complete_game_without_project_specific_gradle_switches(self):
        app = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        build_config = (
            ROOT
            / "build-logic/src/main/kotlin/kajfosz/antimatterdimensions/buildlogic/OrekiBuildConfig.kt"
        ).read_text(encoding="utf-8")
        candidate = (ROOT / ".github/workflows/candidate-unified.yml").read_text(encoding="utf-8")
        r8 = (ROOT / ".github/workflows/r8-experiment.yml").read_text(encoding="utf-8")

        self.assertIn('applicationId = "net.oreki.antimatterdimensions"', app)
        self.assertIn('applicationIdSuffix = ".debug"', app)
        self.assertIn('create("r8")', app)
        self.assertIn("build/inputs/game-final.jar", build_config)
        self.assertIn("build/inputs/base_decoded_321", build_config)
        self.assertIn("build/inputs/mdpi_decoded_321", build_config)

        for forbidden in (
            'gradleProperty("orekiFullGame")',
            'gradleProperty("oreki.r8")',
            'gradleProperty("orekiGameJar")',
            'gradleProperty("orekiOfficialTree")',
            'gradleProperty("orekiSplitTree")',
            'gradleProperty("orekiFullGameStage")',
        ):
            self.assertNotIn(forbidden, app + build_config)

        for workflow in (candidate, r8):
            self.assertNotIn("-Poreki", workflow)
        self.assertIn(":app:assembleR8", r8)


    def test_r8_experiment_cancels_stale_pr_head_and_skips_draft(self):
        workflow = (ROOT / ".github/workflows/r8-experiment.yml").read_text(encoding="utf-8")
        self.assertIn("types: [opened, reopened, synchronize, ready_for_review]", workflow)
        self.assertIn("group: android-r8-experiment-", workflow)
        self.assertIn("cancel-in-progress: ${{ github.event_name == 'pull_request' }}", workflow)
        self.assertIn("github.event.pull_request.draft == false", workflow)
        self.assertIn("github.event_name == 'workflow_dispatch'", workflow)
        self.assertIn("  r8-contract:", workflow)
        self.assertIn("name: R8 DSL 与 ABI Keep 契约", workflow)
        contract, experiment = workflow.split("  r8-experiment:", 1)
        # Draft 阶段必须执行免费 R8 Keep 单测，不能被昂贵实验的 if 一起跳过。
        self.assertNotIn("github.event.pull_request.draft == false", contract)
        self.assertIn("run: python3 -m unittest scripts.tests.test_agp_r8_experiment -v", contract)
        self.assertNotIn("test_agp_r8_experiment -v", experiment)
        self.assertIn("needs: r8-contract", experiment)
        self.assertIn("github.event.pull_request.draft == false", experiment)
        # 最终实验 R8 ON 仍强制重执行；R8 OFF 可以复用已验证的 Gradle 输入缓存。
        off_command = next(line for line in workflow.splitlines()
                           if "tee r8-evidence/logs/r8off-build.log" in line)
        on_command = next(line for line in workflow.splitlines()
                          if "tee r8-evidence/logs/r8on-build.log" in line)
        self.assertNotIn("--rerun-tasks", off_command)
        self.assertIn(":app:assembleR8", on_command)
        self.assertIn("--rerun-tasks", on_command)
        self.assertIn("if: always()", workflow)
        self.assertIn("name: android-r8-experiment-${{ github.sha }}", workflow)

    def test_candidate_contract_fast_fails_before_gradle_without_duplicate_test(self):
        ci = (ROOT / ".github/workflows/ci.yml").read_text(encoding="utf-8")
        test_command = (
            "python3 -m unittest scripts.tests.test_agp_candidate_wiring "
            "scripts.tests.test_verify_apk_v3 -v"
        )
        self.assertIn(test_command, ci)
        # 按模块名而非完整命令计数，阻止不同参数、合写命令或省略 -v 的重复调用。
        self.assertEqual(ci.count("test_agp_candidate_wiring"), 1)
        self.assertIn("Fast-fail AGP candidate wiring contract", ci)
        self.assertLess(ci.index("Fast-fail AGP candidate wiring contract"),
                        ci.index("actions/setup-java@v6"))
        # 不允许为了加速而变更生产构建验证所需的 Required Check 名称及依赖。
        self.assertIn("name: Source checks (no proprietary APK baseline)", ci)
        self.assertIn("needs: source-policy", ci)
        self.assertIn("if: always()", ci)

    def test_release_and_r8_signing_dispositions_are_explicit(self):
        app = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        self.assertIn('getProperty("oreki.allowUnsignedReleaseExperiment")', app)
        self.assertIn('getProperty("oreki.allowUnsignedR8Experiment")', app)
        self.assertIn("dependsOn(verifyReleaseSigning)", app)
        self.assertIn("dependsOn(verifyR8SigningDisposition)", app)
        self.assertIn("unsigned-release-experiment-explicit", app)
        self.assertIn("unsigned-experiment-explicit", app)

    def test_app_and_build_logic_share_full_game_stage_override(self):
        app = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        build_config = (
            ROOT
            / "build-logic/src/main/kotlin/kajfosz/antimatterdimensions/buildlogic/OrekiBuildConfig.kt"
        ).read_text(encoding="utf-8")
        self.assertIn('localOrProjectPath("oreki.fullGameStage"', app)
        self.assertIn('"oreki.fullGameStage"', build_config)

    def test_pr_summary_draft_sync_is_skipped_but_ready_for_review_is_kept(self):
        summary = (ROOT / ".github/workflows/pr-review-summary.yml").read_text(encoding="utf-8")
        self.assertIn("ready_for_review", summary)
        self.assertIn("github.event.action != 'synchronize'", summary)
        self.assertIn("github.event.pull_request.draft == false", summary)
        self.assertIn("pull-requests: write", summary)
        self.assertIn("if(previous.body!==body)", summary)


if __name__ == "__main__":
    unittest.main()
