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
  A `type_ref` result names the ref and element it acted on (not a bare `?`).
- `execute_js` that awaits `requestAnimationFrame` cannot settle while the page is not painted, and a
  page whose event loop is frozen (background timer throttling, a wedged renderer) cannot settle at
  all. A **liveness probe** runs alongside every `execute_js`: it hops the task queue three times and
  reports back over the `__minis__` bridge (`BrowserPageLiveness`), so "is this page still running"
  is **measured**, not guessed from `document.visibilityState`. A hidden page is alive — `setTimeout`,
  microtasks and `fetch` keep running — so it keeps the full budget; only a page that cannot answer
  the probe within `BrowserJsStallPolicy.LIVENESS_GRACE_MS` (2 s) fails immediately, and its message
  names what was measured. Unknown visibility never fails early. See `BrowserJsStallPolicy`.
- Android WebView's default UA is used for the mobile profile. Desktop mode reuses that engine's
  real version tokens with the desktop platform token and retains `wv`; it does not invent a
  native Chrome client. UA-CH `mobile` is kept in step.
- `X-Requested-With` is **sent by WebView itself and cannot be removed** on a current provider.
  Chromium deleted the origin allow-list implementation in WebView **M142** (commit `4c9bfe9e`,
  after cancelling the deprecation experiment), so the network layer injects
  `X-Requested-With: <package id>` on every request; AndroidX webkit deprecated the API in
  **1.15.0** with the same wording. **The app's package id is therefore replaced, not the header**:
  the injector only fires when the request does not already carry the name, so a
  `CustomHeader("X-Requested-With", "XMLHttpRequest", <origin of the current page>)` on the WebView's
  `Profile` takes precedence (`androidx.webkit` **1.15.0**, `CUSTOM_REQUEST_HEADERS`). `XMLHttpRequest`
  is the header's own documented value, so a legacy server takes the branch it always did; nothing
  is invented. Scoped to one origin per apply (the apply points are tab creation, UA switch and the
  `set_user_agent` action, each of which reloads), so a navigation to another origin re-applies on
  the next entry point. Not applied when the profile is CUSTOM with a user-typed UA — see
  `BrowserUaPolicy.requestedWithValue`. A tab that could not replace it reports
  `X-Requested-With on, app id visible (cannot be removed on M142+)`; a tab that did reports
  `on, app id replaced`. Known non-solutions, deliberately not used: `shouldInterceptRequest` (the
  header is CORS-exempt and lands *after* that callback, so it can be neither observed nor dropped;
  re-loading pages ourselves would also lose POST bodies, redirect hops and the HTTP cache), and
  `HeaderInterceptor` (needs WebView M158+).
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
UA/UA-CH desktop→mobile round trip; ref failure after real navigation; release/takeover/background/
capture lease cleanup and periodic battery check; existing OpenUI/background display smoke checks.
Never use payment, login or message-send flows as a smoke test. Do not bypass challenges,
authentication or permission prompts.

### On-device results (build34, 2026-12-17, Pixel-class device, Android 17, WebView 155)

Verified on a real device with the release APK (pid/tag `BrowserRenderSurface`, `BrowserSignal`):

- Snapshot: bounded semantic tree, 31 interactive elements with stable refs, viewport CSS bounds,
  rAF state and bot heuristic returned.
- `click_ref` on a real page navigated successfully; refs from the pre-navigation snapshot were
  refused with "no active snapshot" rather than silently reused.
- `type_ref` fills a real `<input>` and `<textarea>` (value read back from the page); a dynamically
  inserted button is visible to a fresh snapshot and clickable; refs from the superseded snapshot
  are rejected as stale.
- Mobile UA is the device's real WebView UA; desktop mode swaps the platform token and keeps `wv`,
  with UA-CH `mobile` following it in both directions.
- Private render surface binds while the app is foregrounded: `attached tab … foreground=true`,
  `visual state confirmed … after 0 frame(s)`, rAF measured at 120 fps, `document.visibilityState`
  `visible`, no IME shown (`mInputShown=false`) and focus stays in the app. Release paths were
  observed for capture, grace expiry and viewport change.
- Still open: `X-Requested-With` remains on this provider — and by design on every M142+ provider
  (see above); the header is reported, not hidden. `httpbin.org/headers` on the device returned
  `X-Requested-With: com.openminis.app.preview.vdisplay` together with the real WebView UA.
- Not attempted: Google OAuth in WebView (permanently disallowed); audio/`PLAY_AUDIO` state unchanged.
