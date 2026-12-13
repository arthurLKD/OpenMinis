# Upstream 1.16 integration

Integration base: custom preview `8593f79`; upstream `91901db77349579890c2449d607a19e93caf5274` (PR #657, 2026-12-12).

## Required behavior

- Keep OpenUI rendering for `openui` / `openui-lang` fenced blocks in streaming and completed messages. Keep the bundled offline renderer, touch interception, height feedback and R8 JavaScript-interface protection.
- Keep the Shizuku-owned virtual display, Unicode input, explicit per-display accessibility routing, Settings deep link and cross-app floating preview. Never route failed display operations to display 0.
- Keep `com.openminis.app.preview.vdisplay`, the visible application name `Minis` and the existing preview signing certificate. This is independent of the upstream official application's signing-key rotation.
- Preserve upstream 1.16 fixes and UI, including its content-preview floating windows. Those windows preview documents/media/web content; they do not replace the virtual display.
- Drop the optional custom round-count compaction, as authorized by the owner: upstream changed context-trimming steps, warm-up caching, failure recovery and progress guards. Keep upstream Token/context-budget compaction and its live `chat.autoCompact` toggle unchanged. Remove the custom counter policy, settings, config paths and dedicated tests together. Existing stored round preferences are ignored rather than cleared. There is no longer a 95-round guard for providers with a 100-round message-history limit.

## Build and data configuration

- Upstream source reports `1.16-beta.10`, versionCode `48`. The official `1.16` release asset says build49; this integration does not claim source parity with every unpublished build49 change.
- APK output: `src/android/app/build/outputs/apk/github/release/app-github-release.apk`.
- Published preview asset: `MinisApp-VDisplay-preview-arm64-v8a.apk`; prerelease tags follow `vdisplay-preview-<workflow run number>`.
- Preview signer SHA-256: `89f226ab207ea931607a47e173165062a33b045ca3e185133a8abe9c3ac93f91`.
- No new background-display network listener or port is introduced. Screenshots remain under the calling session's `/var/minis/attachments/`.
- PRoot follows upstream submodule `67c0c4bc861fe1286b4d7f300bae7dc5f5da690d`. Build scripts verify the vendored Termux loaders before packaging.
- Upstream anonymous statistics remain inert in the standard preview workflow: neither a statistics endpoint nor version key is injected. Do not put credentials in this document or source.
- Normalize the three literal NUL bytes in upstream `MountedFoldersStore.kt` and `MarkdownClipboard.kt` to equivalent Kotlin `\u0000` escapes; a byte comparison verifies those two files otherwise exactly match upstream.

## Build and verify

The existing GitHub Actions workflow `.github/workflows/build-android.yml` is the full native build environment. A push to `feature/vdisplay-support` triggers it once; do not dispatch a duplicate run. Local ARM64 sandbox checks are static and do not establish compilation or device compatibility.

```sh
git diff upstream/main --check -- . \
  ':(exclude)src/android/app/src/main/assets/openui/openui-bundle.min.js' \
  ':(exclude)src/ios/Resources/OpenUI/openui-bundle.min.js'
cd src/android
./gradlew :app:testGithubReleaseUnitTest --tests '*VDisplay*' --tests '*OpenUIIntegrationContractTest*' --stacktrace
python3 ../../scripts/verify_vdisplay_test_results.py app/build/test-results/testGithubReleaseUnitTest
./gradlew :app:assembleRelease --stacktrace
```

The workflow additionally runs focused upstream Markdown/config/compaction regression tests. The report gate requires all nine existing VDisplay suites and the OpenUI integration suite to be nonempty with zero failures/errors/skips. APK publication requires the expected package, non-debuggable release, arm64-v8a-only native code, successful signature verification and the exact historical preview certificate fingerprint.

## Runtime acceptance

After installation, verify existing chat OpenUI cards render and stay interactive, then use a disposable local application/field to verify virtual-display start, screenshot, input and stop. The background display and content-preview windows must coexist. Restore any temporary audio policy or volume changes before releasing the display. Do not use message sending, payment fields or other sensitive workflows for this smoke test.

```sh
android-vdisplay status
android-vdisplay start --width 1080 --height 2400 --dpi 440
# Apply the documented default-mute policy before launching a target app.
# Use the actual owned display id reported by status for accessibility queries.
android-vdisplay screenshot --output upstream-1.16-smoke.png
android-vdisplay stop
```

## Validation record

Static integration checks passed: all conflicts resolved, 943 Android XML files parsed, tracked source UTF-8/NUL checks passed, 20 AIDL transaction ids are unique, the original preview signing file is unchanged, and required-suite report verification rejects missing/failed samples. Generated OpenUI bundles are byte-identical to the previous preview and excluded only from whitespace lint.

The offline renderer was exercised with Card, Table and BarChart; it rendered without a parse error and shrank from 441 to 38 CSS px after a short-card update. This was an in-app browser resource test, not an Android WebView or device-input test.

SettingsSplit now wires the VDisplay row on both phone and split layouts, with a focused regression assertion. Multidisplay gestures retain explicit display binding and typed refusal outcomes; segmented drag uses a pure API precondition rather than constructing an invalid empty gesture.

Full Android compilation, JUnit, R8/signature/package verification and fresh device smoke acceptance are pending CI. Historical device acceptance does not establish this merged build's compatibility. No running installation has been replaced.
