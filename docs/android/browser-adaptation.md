# Agent browser adaptation (Android interface, Phase A)

This branch keeps the existing OpenUI renderer, virtual display and signed preview package,
while making the agent WebView more operable and rendering an honest client. It does not
embed Lightpanda or promise to pass Cloudflare/other challenges.

## What is available

- Explicit `browser_use` actions: `snapshot`, `click_ref`, `type_ref` (plus existing actions).
  Snapshot returns bounded page/state data, visible interactive elements with stable refs and
  viewport-relative CSS coordinates, and suspected bot-challenge signals. It never runs a page click
  or includes a screenshot. Tool schemas, the system-prompt hint, CLI arguments, allowlists and
  action routing are wired together. Selectors remain accepted by the old actions.
- References belong to the current tab and latest snapshot; a main-document navigation invalidates
  them. A missing/foreign/stale/disabled/hidden ref fails without guessing another control.
  `click_ref` acts on that element; `type_ref` is text-entry only and drafts a value without
  silently submitting or flipping checkboxes. Event-driven editors may need verification.
- Android WebView's default UA is used for the mobile profile. Desktop mode reuses that engine's
  real version tokens with the desktop platform token and retains `wv`; it does not invent a
  native Chrome client. UA-CH `mobile` is kept in step. Where supported by the installed WebView
  provider, the preview app-ID `X-Requested-With` header is suppressed for the agent's browser.
  Unsupported providers remain functional but may retain the header; this is reported, not faked.
- An active agent action may bind its private tab to a permission-free OWN_CONTENT_ONLY
  VirtualDisplay/Presentation/ImageReader (inactive on unsupported ROMs). It is not the separate
  Shizuku background display. Rendering is bounded, suppresses focus/touch into the physical
  screen, and is released on user viewing/takeover, app background, memory pressure, tab cleanup
  and timeout. See browser-render-surface.md and the implementation for the precise lifecycle/lease.

## Files and integration boundary

Implementation in `src/android/app/src/main/java/com/openminis/app/browser/` and the existing
tool/CLI/chat prompt call sites; focused tests are in `src/android/app/src/test/.../browser/`.
The preview workflow adds these browser suites to its existing VDisplay/OpenUI/upstream gates.
Only Android agent tabs are changed; web preview, OpenUI, vdisplay, iOS clients, Gradle version
and signing are intentionally untouched by this adaptation.

## Verification status

Use `.github/workflows/build-android.yml` for the complete Android/NDK/R8 build. Real Android
compilation and the full unit/Release gates are **not yet established by the local interface
work**. Local compile checks covered selected pure Kotlin/JS/UA classes with Android framework
jars, and a Node fake-DOM exercise of actual generated scripts covered a basic snapshot,
password/URL redaction and ref click/type success. These are not real WebView or device tests.

On-device checks still required: request-header observation on a disposable httpbin/fetch endpoint;
UA/UA-CH desktop→mobile round trip; snapshot count/ref correctness on real dynamic DOM; ref failure
after real navigation; rAF/visibility/frame-counter logs on a disposable page; absence of IME or
physical-screen focus changes; release/takeover/background/capture lease cleanup and periodic
battery check; existing OpenUI/background display smoke checks. Never use payment, login or
message-send flows as a smoke test. Do not bypass challenges, authentication or permission prompts.
