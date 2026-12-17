package com.openminis.app.browser

/**
 * [P03-android-browser-surface] WHEN an agentic browser tab may be given a real
 * private render surface, and how much of the machine it may spend on it.
 *
 * The defect this is written for: a background agent tab renders no frames.
 * A `WebView` that is not in a window gets no `onWindowVisibilityChanged`
 * VISIBLE, and Chromium treats the view as hidden — `requestAnimationFrame`
 * callbacks are not served, CSS animations are frozen and `setTimeout`
 * driven animation never repaints. Pages that gate content behind a timer or
 * a few animation frames (challenge "wait N seconds" buttons, canvas/captcha
 * animations, lazy reveals) therefore never finish under automation, and the
 * action that waited for them times out. The old workarounds were a lie:
 * faking `document.visibilityState` / focus in JS, or a 0-alpha/offscreen
 * view, changes what the page *reads* without giving Chromium a compositor to
 * draw with, so the frames still never happen — and patching the page's own
 * visibility answers is exactly the kind of tampering that makes a flow
 * succeed in automation and fail in a browser.
 *
 * The real fix is the one [HeadlessRenderHost] already uses for screenshots —
 * a PRIVATE `VirtualDisplay` + `Presentation` + `ImageReader`, no permission,
 * no SYSTEM_ALERT_WINDOW, no Shizuku, nothing on the physical screen — but
 * held for the duration of an action instead of one frame. That costs frames,
 * GPU time and main-thread work, so *when* it is allowed is the whole
 * design. This object owns that decision and is deliberately free of Android
 * types: it is unit-tested on the JVM ([BrowserSurfacePolicyTest]).
 *
 * The invariants, each of which has a test:
 *  - ONLY while an agent action is actually running, plus a bounded grace.
 *  - NOT while a human can be looking at the tab, and NOT while the app is in
 *    the background (a surface nobody can see is pure battery burn, and on
 *    API 33+ a background app has no business creating windows).
 *  - NOT while the user has taken over, and never a way for the agent to take
 *    a tab back from a sheet that is showing it.
 *  - A surface is NEVER a reason for `isUserWatching` to become true: the
 *    media script keeps the tab muted. A real surface is what would make a
 *    page's `<video>` audible if anything told it to play.
 *  - At most ONE surface per process, and it must not fight a screenshot:
 *    [HeadlessRenderHost] returns null for an attached WebView, so binding
 *    during a capture would silently push the capture back to the software
 *    draw (and a capture would then re-parent the WebView under the surface).
 *  - Never left attached: the binding expires on a timer, on app background,
 *    on takeover, on tab close/teardown and when the surface itself fails.
 */
internal object BrowserSurfacePolicy {

    /**
     * How long after an action returns the surface is kept, so a page's
     * certificate/completion animation that the action's own snapshot already
     * captured can finish painting and so a quick follow-up action on the same
     * tab (the usual `click` → `wait` → `screenshot` chain) does not pay for a
     * teardown + rebuild. A timer, not "until something else happens": the
     * binding must never drift, per the brief.
     */
    const val GRACE_MS = 3_000L

    /**
     * Hard ceiling on one binding even if actions keep arriving back to back.
     * Without it a long agent chain (`scroll_and_collect` re-arms the grace
     * every second) would hold the surface for minutes. On expiry the binding
     * is released and simply re-acquired around the next action.
     */
    const val MAX_BINDING_MS = 20_000L

    /**
     * Upper bound in physical px on either edge of the surface — the same
     * figure [HeadlessRenderHost] enforces, for the same reason: a full-page
     * capture stretches the view to tens of thousands of px, and that is not
     * a size anyone should allocate a display for. The stretched capture
     * stays on the software path anyway (`gpu = !didStretch`).
     */
    const val MAX_EDGE_PX = 4096

    /**
     * Cap on the frame pacing of a surface nobody is looking at. The surface
     * exists so Chromium's compositor animation clock RUNS; it does not need
     * to run at 120 Hz, and a page with a busy animation would otherwise burn
     * a core and the battery for the length of the binding. 30 Hz keeps
     * `requestAnimationFrame` callbacks dense enough for a countdown/timer to
     * complete promptly (a 30 s challenge timer needs no more) while roughly
     * halving the compositor's work against a 60 Hz screen.
     */
    const val FRAME_RATE_HZ = 30

    /**
     * How long the whole bind + attach + prove cycle may take. The surface is
     * a latency cost paid on top of an agent action, so it is bounded: a page
     * that has not confirmed content within this never blocks the action
     * (binding is a background improvement, not a step the action waits for).
     */
    const val ATTACH_TIMEOUT_MS = 2_000L

    /** Attempts before the path is given up for the process (fail closed). */
    const val MAX_FAILURES = 3

    /** Why a surface is not (or no longer) wanted. Ordered by severity. */
    enum class Stop {
        /** The action returned and the grace window ran out. */
        IDLE,

        /** A human host is (or is about to be) showing this tab. */
        USER_VISIBLE,

        /** The app went to the background — nothing to see, so nothing to render. */
        APP_BACKGROUND,

        /** The user pressed Takeover; the browser is theirs. */
        TAKEOVER,

        /** Tab closed / pool torn down / renderer died. */
        TAB_GONE,

        /** The surface failed to build or its display was lost. Fail closed. */
        FAILED,

        /** Another surface holds the process-wide slot. */
        BUSY,

        /** Folded for a screenshot: the host needs the WebView back. */
        CAPTURE,

        /** The device/ROM refused a private virtual display. */
        UNSUPPORTED,

        /**
         * The tab's viewport is being changed (`set_viewport`). A manual
         * measure/layout only sticks while nothing else lays the view out, and
         * a parent FrameLayout would force it back to the surface's size — so
         * the surface lets go before the new size is applied and the next
         * action binds it at the new one.
         */
        VIEWPORT,
    }

    /**
     * What [BrowserTabPool] knows about a tab and [BrowserUseManager] does
     * not: the tab id the surface is bound for, and whether the user has taken
     * the browser over. [NONE] (id &lt;= 0) means "no surface for this tab", which
     * is what every manager built without a pool gets — the Swift and JVM test
     * paths must not grow a virtual display.
     */
    internal data class Context(val tabId: Int, val takeover: Boolean) {
        val usable: Boolean get() = tabId > 0

        companion object {
            val NONE = Context(tabId = -1, takeover = false)
        }
    }

    /**
     * Everything the decision reads. All of it is already known to
     * [BrowserTabPool]; nothing here has to be asked of the system.
     */
    data class Input(
        /** An agent browser action is executing on this tab right now. */
        val actionRunning: Boolean,
        /** Within [GRACE_MS] of the last action on this tab. */
        val inGrace: Boolean = false,
        /**
         * A human host shows this tab: `BrowserWebView` is composed for it
         * (`manager.isUserWatching`), or a sheet is mounting it. The agent must
         * never take a WebView a person can see.
         */
        val userVisible: Boolean = false,
        /** `MinisApp.isAppForeground()` — an Activity is started. */
        val appForeground: Boolean = false,
        /** `BrowserTabPool.takeoverActive`. */
        val takeover: Boolean = false,
        /** This tab was closed, evicted, preempted or its renderer died. */
        val tabGone: Boolean = false,
        /** `webView.parent != null || webView.isAttachedToWindow`: someone else holds it. */
        val attachedElsewhere: Boolean = false,
        /** This tab's own surface is attached and healthy right now. */
        val alreadyBound: Boolean = false,
        /** Seconds since this tab's binding started; null when not bound. */
        val boundForMs: Long? = null,
        /** The process-wide surface slot is held by ANOTHER tab. */
        val slotBusy: Boolean = false,
        /** A screenshot is in flight anywhere in the process. */
        val captureRunning: Boolean = false,
        /** `HeadlessRenderHost.disabled != null`: the private display path is refused here. */
        val hostDisabled: Boolean = false,
        /** Failures so far, for this process. */
        val failures: Int = 0,
        /** Physical px the surface would be sized to. */
        val widthPx: Int = 0,
        val heightPx: Int = 0,
    )

    sealed class Decision {
        /** Keep / create the surface. */
        object Bind : Decision()

        /** It is already bound and still wanted. */
        object Keep : Decision()

        /** Release it now, for [stop]. */
        data class Release(val stop: Stop, val reason: String) : Decision()

        /** Do nothing: not wanted, not bound. [reason] is for the state line. */
        data class Idle(val reason: String) : Decision()
    }

    /**
     * The one decision [BrowserTabPool] asks before/after every action and on
     * every lifecycle edge. Pure: same input, same output.
     */
    fun decide(i: Input): Decision {
        // ── Stops, in the order a person would apply them. A condition that
        // forces a release wins over anything that would ask for a bind: when
        // both are true the safe side is "no surface".
        if (i.tabGone) {
            return stop(i, Stop.TAB_GONE, "tab closed or renderer gone")
        }
        if (i.hostDisabled || i.failures >= MAX_FAILURES) {
            return stop(i, Stop.FAILED, "private display unavailable (${i.failures} failure(s))")
        }
        if (i.userVisible || i.attachedElsewhere) {
            // NOTE the asymmetry: this is a hard stop even with an action
            // running. If a sheet mounts the tab the user is looking at it;
            // grabbing the WebView back would blank their screen.
            return stop(i, Stop.USER_VISIBLE, "a human host shows this tab")
        }
        if (i.takeover) {
            return stop(i, Stop.TAKEOVER, "user takeover")
        }
        if (!i.appForeground) {
            return stop(i, Stop.APP_BACKGROUND, "app in background")
        }

        // ── Is it wanted at all?
        //
        // Grace KEEPS a surface, it never CREATES one: the window exists so a
        // follow-up action on the same tab does not pay for a teardown, and a
        // grace with nothing bound is simply "no action, nothing to keep".
        val wanted = i.actionRunning || (i.inGrace && i.alreadyBound)
        if (!wanted) {
            return if (i.alreadyBound) {
                Decision.Release(Stop.IDLE, "no action running and grace expired")
            } else {
                Decision.Idle("idle")
            }
        }

        // ── Requests that cost something only when a bind would happen.
        if (i.captureRunning) {
            // Folding for the capture is temporary: an attached WebView makes
            // HeadlessRenderHost.capture return null, and the capture would
            // then draw the view it is about to re-parent.
            return stop(i, Stop.CAPTURE, "screenshot in flight")
        }
        if (!sizeIsSane(i.widthPx, i.heightPx)) {
            return stop(i, Stop.UNSUPPORTED, "surface size ${i.widthPx}x${i.heightPx} out of range")
        }
        if (i.slotBusy && !i.alreadyBound) {
            return Decision.Idle("another tab holds the render surface")
        }

        // Already bound: keep it, unless the binding has lived its full budget.
        if (i.alreadyBound) {
            val held = i.boundForMs ?: 0L
            return if (held >= MAX_BINDING_MS) {
                Decision.Release(Stop.IDLE, "binding reached ${MAX_BINDING_MS}ms budget")
            } else {
                Decision.Keep
            }
        }
        return Decision.Bind
    }

    private fun stop(i: Input, stop: Stop, reason: String): Decision =
        if (i.alreadyBound) Decision.Release(stop, reason) else Decision.Idle(reason)

    /**
     * Whether a surface of this size is worth building at all. Zero/negative
     * means the WebView has not been laid out yet — [HeadlessRenderHost] falls
     * back to measuring it from the profile viewport, and so do we (fail
     * closed rather than bind a 0×0 display, which renders nothing and looks
     * exactly like the bug we are fixing).
     */
    fun sizeIsSane(w: Int, h: Int): Boolean =
        w > 0 && h > 0 && w <= MAX_EDGE_PX && h <= MAX_EDGE_PX

    /**
     * Physical px to build the surface at: the viewport the tab is laid out
     * at (CSS × density), clamped to [MAX_EDGE_PX]. Deliberately NOT the
     * document height — a long page scrolls; a huge page must not become a
     * huge display.
     */
    fun surfaceSize(cssWidth: Int, cssHeight: Int, density: Float): Pair<Int, Int> {
        val d = if (density > 0f) density else 1f
        val w = (cssWidth * d).toInt().coerceIn(1, MAX_EDGE_PX)
        val h = (cssHeight * d).toInt().coerceIn(1, MAX_EDGE_PX)
        return w to h
    }

    /**
     * Milliseconds between forced frame requests for an animated page. At
     * [FRAME_RATE_HZ] this is the delay the surface's pacer waits before the
     * next `invalidate()`.
     */
    const val FRAME_INTERVAL_MS: Long = 1_000L / FRAME_RATE_HZ

    /**
     * Whether the surface should keep pacing frames: only for a page whose
     * own compositor has gone quiet. A page that produces frames by itself
     * (a CSS animation, a video poster, a scrolling element) needs nothing
     * from us — pacing there would only add main-thread invalidates on top of
     * frames the renderer is already producing.
     */
    fun shouldPace(nowMs: Long, lastFrameAtMs: Long): Boolean =
        nowMs - lastFrameAtMs >= FRAME_INTERVAL_MS

    /**
     * One readable line for the browser's state/status surface and the log.
     * The brief requires that a refusal is *visible* and never reported as
     * success: a model that reads "surface: unsupported" can fall back to
     * waiting/screenshotting instead of concluding the challenge finished.
     */
    /**
     * The status line an ACTION result carries when the surface is relevant to
     * its outcome — i.e. only when the surface is attached, or when it could
     * not be (a refused private display, a user watching, a background app).
     * A plain "surface: off(idle)" is noise the model would read as a warning,
     * so it is omitted; a refusal is ALWAYS shown, because that is the case
     * where an animation-gated page may legitimately not advance and the model
     * must not be told the challenge completed.
     */
    fun actionNote(bound: Boolean, stop: Stop?, reason: String?): String? = when {
        bound -> "surface: attached (private off-screen render surface — the page composites frames)"
        stop == null || stop == Stop.IDLE || stop == Stop.CAPTURE -> null
        else -> refusalNote(stop, reason)
    }

    /**
     * The line for "there is no surface, and here is why" — the part a model
     * must see so a page that did not advance is not reported as done. Null for
     * the benign states (idle, folded for a capture), which are not refusals.
     */
    fun refusalNote(stop: Stop?, reason: String?): String? = when {
        // Benign, non-refusals: idle, folded for a capture, let go for a
        // viewport change. None of them means "this tab cannot animate".
        stop == null || stop == Stop.IDLE || stop == Stop.CAPTURE || stop == Stop.VIEWPORT -> null
        else -> "surface: " + stop.name.lowercase().let { w ->
            if (reason.isNullOrBlank()) w else "$w — $reason"
        } + " (no off-screen surface: animation-gated content may not advance)"
    }

    fun statusLine(bound: Boolean, stop: Stop?, reason: String?, failures: Int): String {
        val where = when {
            bound -> "attached"
            stop == null -> "off"
            else -> "off(${stop.name.lowercase()})"
        }
        val why = reason?.takeIf { it.isNotBlank() }
        val base = if (why == null) "surface: $where" else "surface: $where — $why"
        return if (failures > 0 && !bound) "$base (${failures} failure(s))" else base
    }
}