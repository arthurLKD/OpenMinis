#!/usr/bin/env bash
# [browser-p10-robolectric-fetch]
#
# Runs the preview (VDisplay + agent browser) unit suites, then the fail-closed
# report verifier.
#
# Why this is a script instead of an inline `run:` block:
#
# 1. The `--tests` list is the actual contract. It has to stay in sync with
#    scripts/verify_vdisplay_test_results.py, and a class missing from the list
#    produces no XML at all — which used to look exactly like a pass. Keeping
#    one list, used twice, is what makes the retry below safe.
# 2. Robolectric downloads its `android-all` runtime jar on first use. A flaky
#    fetch (IOException in MavenArtifactFetcher, seen on a real run taking out
#    five suites including files that change never touched) fails the build. One
#    retry costs seconds; a red build costs a full rerun. The download is
#    covered by the Gradle cache step, so the retry is cheap when the failure
#    was the fetch.
# 3. A retry MUST clear the results directory first: stale XML from the first
#    attempt would otherwise satisfy the verifier for suites the retry did not
#    re-run, turning a real failure into a green build.
#
# Usage: run_preview_unit_tests.sh   (from anywhere; paths are resolved here)
set -uo pipefail

HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$HERE/../.." && pwd)"
GRADLE_DIR="$REPO_ROOT/src/android"
RESULTS="$GRADLE_DIR/app/build/test-results/testGithubReleaseUnitTest"
VERIFIER="$HERE/verify_vdisplay_test_results.py"

TESTS=(
  '*VDisplay*'
  '*OpenUIIntegrationContractTest*'
  '*BrowserSnapshotTest*'
  '*BrowserSnapshotJSTest*'
  '*BrowserUaHonestyTest*'
  '*BrowserUserAgentPerTabTest*'
  '*BrowserSurfacePolicyTest*'
  '*BrowserWebViewLeaseTest*'
  '*BrowserJSErrorDetailTest*'
  '*BrowserSetViewportSerialTest*'
  '*BrowserRafStallTest*'
  '*BrowserXrwValueTest*'
  '*BrowserTabOwnershipTest*'
  '*BrowserTabPoolRegistryTest*'
  '*BrowserTabPoolCollectableTest*'
  '*BrowserReleaseAllSemanticsTest*'
  '*BrowserScreenshotScrollOffsetTest*'
  '*BrowserActionGuardTest*'
  '*BrowserNavigationTimeoutTest*'
  '*BrowserPasswordRedactionTest*'
  '*InterceptedDialogQueueTest*'
  '*MinisWebOriginTest*'
  '*ScreenshotPixelBudgetTest*'
  '*SiteCookieCleanerTest*'
  '*HeadlessSurfaceWiringTest*'
  '*HeadlessGpuCaptureWiringTest*'
  '*MinisResourceCacheRulesTest*'
  '*ConfigReadableKeysTest*'
  '*ChatConfigPrefsBindingTest*'
  '*MarkdownHashLineTerminatesTest*'
  '*MarkdownParserRegexHoistTest*'
  '*AutoCompactOffAgainTest*'
  '*SettingsSplitTest*'
  '*OffloadKnownOptionsTest*'
  '*A11yDisplayTest*'
  '*A11yGestureTest*'
  '*PermissionsPageLayoutTest*'
)

run_gradle() {
  local -a args=()
  for t in "${TESTS[@]}"; do args+=(--tests "$t"); done
  ( cd "$GRADLE_DIR" && ./gradlew :app:testGithubReleaseUnitTest "${args[@]}" --stacktrace )
}

cd "$GRADLE_DIR" && chmod +x gradlew

if run_gradle; then
  echo "unit tests passed"
else
  echo "::warning::unit tests failed once; clearing reports and retrying (flaky Robolectric fetch?)"
  # Never let attempt-1 XML satisfy the verifier for suites attempt-2 skips.
  rm -rf "$RESULTS"
  if ! run_gradle; then
    echo "::error::unit tests failed twice"
    exit 1
  fi
  echo "unit tests passed on retry"
fi

python3 "$VERIFIER" "$RESULTS"