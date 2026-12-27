#!/usr/bin/env python3
"""Fail closed when required VDisplay/OpenUI preview tests are absent or failing."""
import argparse
from pathlib import Path
import xml.etree.ElementTree as ET


def verify(directory: Path) -> int:
    required = {
        "CoreVDisplayContractTest", "VDisplayUiModelTest",
        "VDisplayHandlerContractTest", "VDisplayScreenshotPathTest",
        "VDisplayCliParseTest", "VDisplayUnicodeContractTest",
        "VDisplayAccessibilityRoutingContractTest",
        "VDisplayFloatingOverlayMathTest", "VDisplayFloatingOverlayContractTest",
        "OpenUIIntegrationContractTest",
        "ChatMessageTimeTest", "UsageCapsuleLiveStampTest", "UsageFooterTest",
    }
    # [browser-p05] The agent browser suites have the same fail-closed contract as
    # the VDisplay ones: a class missing from the `--tests` list produces no XML at
    # all, so a green run that silently skipped a suite would look identical to a
    # real pass. Listing them here makes a dropped suite a hard failure.
    browser_required = {
        "BrowserSnapshotTest", "BrowserSnapshotJSTest", "BrowserUaHonestyTest",
        "BrowserUserAgentPerTabTest", "BrowserSurfacePolicyTest",
        "BrowserWebViewLeaseTest", "BrowserJSErrorDetailTest",
        "BrowserSetViewportSerialTest", "BrowserRafStallTest", "BrowserXrwValueTest",
        "BrowserTabOwnershipTest", "BrowserTabPoolRegistryTest",
        "BrowserTabPoolCollectableTest", "BrowserReleaseAllSemanticsTest",
        "BrowserScreenshotScrollOffsetTest", "BrowserActionGuardTest",
        "BrowserNavigationTimeoutTest", "BrowserPasswordRedactionTest",
        "InterceptedDialogQueueTest", "MinisWebOriginTest",
        "ScreenshotPixelBudgetTest", "SiteCookieCleanerTest",
        "HeadlessSurfaceWiringTest", "HeadlessGpuCaptureWiringTest",
        "MinisResourceCacheRulesTest",
    }
    seen = set()
    browser_seen = set()
    total = 0
    browser_total = 0
    failures = []
    for path in sorted(directory.glob("TEST-*.xml")):
        suite = ET.parse(path).getroot()
        name = suite.get("name", "")
        # Other filters can leave empty report stubs; only the preview's
        # required integration suites are part of this non-empty contract.
        short_name = name.rsplit(".", 1)[-1]
        is_browser = short_name in browser_required
        if "VDisplay" not in name and short_name not in required and not is_browser:
            continue
        count = int(suite.get("tests", "0"))
        failed = int(suite.get("failures", "0")) + int(suite.get("errors", "0"))
        skipped = int(suite.get("skipped", "0"))
        if is_browser:
            browser_seen.add(short_name)
            browser_total += count
        else:
            seen.add(short_name)
            total += count
        print(f"{name}: tests={count}, failed={failed}, skipped={skipped}")
        if count == 0 or failed or skipped:
            failures.append(f"empty, failed or skipped suite: {name}")
    missing = required - seen
    if missing:
        failures.append("missing required suites: " + ", ".join(sorted(missing)))
    missing_browser = browser_required - browser_seen
    if missing_browser:
        failures.append("missing browser suites: " + ", ".join(sorted(missing_browser)))
    if not total:
        failures.append("no tests executed")
    for message in failures:
        print("ERROR:", message)
    print(f"Total executed: {total}; suites: {len(seen)}; browser: {browser_total} in {len(browser_seen)} suites")
    return 1 if failures else 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    raise SystemExit(verify(parser.parse_args().directory))
