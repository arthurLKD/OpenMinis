package com.openminis.app.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P03-android-browser-surface] The rules that decide whether an agent tab gets
 * a private off-screen render surface, and who may hold a WebView at any moment.
 *
 * These are the invariants the device pass cannot cheaply prove (it would need
 * a real challenge page, a user takeover mid-action, a background switch and a
 * ROM that refuses virtual displays). They are pure functions precisely so they
 * can be pinned here.
 */
class BrowserSurfacePolicyTest {

    private fun input(
        actionRunning: Boolean = true,
        inGrace: Boolean = false,
        userVisible: Boolean = false,
        appForeground: Boolean = true,
        takeover: Boolean = false,
        tabGone: Boolean = false,
        attachedElsewhere: Boolean = false,
        alreadyBound: Boolean = false,
        boundForMs: Long? = null,
        slotBusy: Boolean = false,
        captureRunning: Boolean = false,
        hostDisabled: Boolean = false,
        failures: Int = 0,
        widthPx: Int = 1080,
        heightPx: Int = 2400,
    ) = BrowserSurfacePolicy.Input(
        actionRunning = actionRunning,
        inGrace = inGrace,
        userVisible = userVisible,
        appForeground = appForeground,
        takeover = takeover,
        tabGone = tabGone,
        attachedElsewhere = attachedElsewhere,
        alreadyBound = alreadyBound,
        boundForMs = boundForMs,
        slotBusy = slotBusy,
        captureRunning = captureRunning,
        hostDisabled = hostDisabled,
        failures = failures,
        widthPx = widthPx,
        heightPx = heightPx,
    )

    // ── The happy path ──────────────────────────────────────────────────────

    @Test
    fun `an action on a tab nobody watches binds the surface`() {
        assertEquals(BrowserSurfacePolicy.Decision.Bind, BrowserSurfacePolicy.decide(input()))
        assertEquals(
            BrowserSurfacePolicy.Decision.Keep,
            BrowserSurfacePolicy.decide(
                input(inGrace = true, alreadyBound = true, boundForMs = 1_000L),
            ),
        )
    }

    @Test
    fun `nothing is bound when no action runs and no grace is pending`() {
        val d = BrowserSurfacePolicy.decide(input(actionRunning = false))
        assertTrue(d is BrowserSurfacePolicy.Decision.Idle)
    }

    @Test
    fun `grace alone may create the surface only if it was already bound`() {
        // inGrace without a binding cannot happen in practice, but must not
        // invent one: grace is "keep what we have", not "start one".
        val d = BrowserSurfacePolicy.decide(input(actionRunning = false, inGrace = true))
        assertTrue("grace never creates a surface", d is BrowserSurfacePolicy.Decision.Idle)
    }

    @Test
    fun `an expired binding is released and re-acquired around the next action`() {
        val d = BrowserSurfacePolicy.decide(
            input(
                alreadyBound = true,
                inGrace = true,
                boundForMs = BrowserSurfacePolicy.MAX_BINDING_MS,
            ),
        )
        assertTrue(d is BrowserSurfacePolicy.Decision.Release)
        assertEquals(BrowserSurfacePolicy.Stop.IDLE, (d as BrowserSurfacePolicy.Decision.Release).stop)
    }

    // ── Hard stops: a human, the system, or a broken path ───────────────────

    @Test
    fun `a tab a human is watching is never taken, even mid-action`() {
        val d = BrowserSurfacePolicy.decide(input(userVisible = true, alreadyBound = true, boundForMs = 100L))
        assertTrue(d is BrowserSurfacePolicy.Decision.Release)
        assertEquals(BrowserSurfacePolicy.Stop.USER_VISIBLE, (d as BrowserSurfacePolicy.Decision.Release).stop)
        // Not bound yet: same answer, no surface.
        assertTrue(BrowserSurfacePolicy.decide(input(userVisible = true)) is BrowserSurfacePolicy.Decision.Idle)
    }

    @Test
    fun `a WebView someone else parented is never stolen`() {
        val d = BrowserSurfacePolicy.decide(input(attachedElsewhere = true))
        assertTrue(d is BrowserSurfacePolicy.Decision.Idle)
    }

    @Test
    fun `user takeover releases at once and refuses to re-bind`() {
        val bound = BrowserSurfacePolicy.decide(input(takeover = true, alreadyBound = true, boundForMs = 10L))
        assertEquals(
            BrowserSurfacePolicy.Stop.TAKEOVER,
            (bound as BrowserSurfacePolicy.Decision.Release).stop,
        )
        assertTrue(BrowserSurfacePolicy.decide(input(takeover = true)) is BrowserSurfacePolicy.Decision.Idle)
    }

    @Test
    fun `the app being in the background releases and refuses`() {
        val bound = BrowserSurfacePolicy.decide(input(appForeground = false, alreadyBound = true, boundForMs = 10L))
        assertEquals(
            BrowserSurfacePolicy.Stop.APP_BACKGROUND,
            (bound as BrowserSurfacePolicy.Decision.Release).stop,
        )
        assertTrue(BrowserSurfacePolicy.decide(input(appForeground = false)) is BrowserSurfacePolicy.Decision.Idle)
    }

    @Test
    fun `a closed tab or a dead renderer releases and refuses`() {
        val bound = BrowserSurfacePolicy.decide(input(tabGone = true, alreadyBound = true, boundForMs = 10L))
        assertEquals(
            BrowserSurfacePolicy.Stop.TAB_GONE,
            (bound as BrowserSurfacePolicy.Decision.Release).stop,
        )
        assertTrue(BrowserSurfacePolicy.decide(input(tabGone = true)) is BrowserSurfacePolicy.Decision.Idle)
    }

    @Test
    fun `a refused private display fails closed and is never retried forever`() {
        // Host flagged unavailable: no bind, and an existing binding is released.
        val d = BrowserSurfacePolicy.decide(input(hostDisabled = true, alreadyBound = true, boundForMs = 1L))
        assertEquals(
            BrowserSurfacePolicy.Stop.FAILED,
            (d as BrowserSurfacePolicy.Decision.Release).stop,
        )
        assertTrue(
            BrowserSurfacePolicy.decide(input(hostDisabled = true)) is BrowserSurfacePolicy.Decision.Idle,
        )
        // Three failures are enough: the policy stops asking after MAX_FAILURES.
        assertTrue(
            BrowserSurfacePolicy.decide(input(failures = BrowserSurfacePolicy.MAX_FAILURES)) is
                BrowserSurfacePolicy.Decision.Idle,
        )
        assertEquals(
            BrowserSurfacePolicy.Decision.Bind,
            BrowserSurfacePolicy.decide(input(failures = BrowserSurfacePolicy.MAX_FAILURES - 1)),
        )
    }

    @Test
    fun `one surface per process - a second tab idles behind it`() {
        val d = BrowserSurfacePolicy.decide(input(slotBusy = true))
        assertTrue(d is BrowserSurfacePolicy.Decision.Idle)
        // The holder itself keeps its binding.
        assertEquals(
            BrowserSurfacePolicy.Decision.Keep,
            BrowserSurfacePolicy.decide(input(slotBusy = false, alreadyBound = true, boundForMs = 100L)),
        )
    }

    @Test
    fun `a screenshot in flight folds the surface`() {
        val d = BrowserSurfacePolicy.decide(input(captureRunning = true, alreadyBound = true, boundForMs = 100L))
        assertEquals(
            BrowserSurfacePolicy.Stop.CAPTURE,
            (d as BrowserSurfacePolicy.Decision.Release).stop,
        )
        assertTrue(BrowserSurfacePolicy.decide(input(captureRunning = true)) is BrowserSurfacePolicy.Decision.Idle)
    }

    // ── Sizing and pacing ───────────────────────────────────────────────────

    @Test
    fun `the surface is the viewport, clamped, and never the document height`() {
        assertEquals(1081 to 2401, BrowserSurfacePolicy.surfaceSize(412, 915, 2.625f))
        assertEquals(BrowserSurfacePolicy.MAX_EDGE_PX to BrowserSurfacePolicy.MAX_EDGE_PX,
            BrowserSurfacePolicy.surfaceSize(9000, 40000, 3f))
        // A zero/negative density must not produce a zero-size display.
        assertEquals(412 to 915, BrowserSurfacePolicy.surfaceSize(412, 915, 0f))
    }

    @Test
    fun `an unlaid-out WebView size is refused rather than bound at zero`() {
        assertFalse(BrowserSurfacePolicy.sizeIsSane(0, 100))
        assertFalse(BrowserSurfacePolicy.sizeIsSane(100, 0))
        assertFalse(BrowserSurfacePolicy.sizeIsSane(-1, 100))
        assertFalse(BrowserSurfacePolicy.sizeIsSane(BrowserSurfacePolicy.MAX_EDGE_PX + 1, 100))
        assertTrue(BrowserSurfacePolicy.sizeIsSane(1080, 2400))
    }

    @Test
    fun `frames are paced at the capped rate, and only when the page is quiet`() {
        assertEquals(1000L / 30, BrowserSurfacePolicy.FRAME_INTERVAL_MS)
        assertTrue("long quiet period", BrowserSurfacePolicy.shouldPace(nowMs = 10_000, lastFrameAtMs = 9_000))
        assertFalse("page animating itself", BrowserSurfacePolicy.shouldPace(nowMs = 10_000, lastFrameAtMs = 9_990))
    }

    // ── Reporting ───────────────────────────────────────────────────────────

    @Test
    fun `a refusal is reported and never presented as success`() {
        val note = BrowserSurfacePolicy.actionNote(false, BrowserSurfacePolicy.Stop.FAILED, "no DisplayManager")
        assertNotNull(note)
        assertTrue(note!!.contains("failed"))
        assertTrue(note.contains("may not advance"))

        val unsupported = BrowserSurfacePolicy.actionNote(false, BrowserSurfacePolicy.Stop.UNSUPPORTED, "size 0x0")
        assertNotNull(unsupported)
        assertTrue(unsupported!!.contains("unsupported"))

        // Attached is reported too, so "the timer ticked" is explainable.
        val attached = BrowserSurfacePolicy.actionNote(true, null, null)
        assertTrue(attached!!.contains("attached"))

        // Letting go for a viewport change is not a refusal either.
        assertNull(BrowserSurfacePolicy.refusalNote(BrowserSurfacePolicy.Stop.VIEWPORT, "viewport changed"))
        // Plain idle/capture states are noise on a result and are omitted.
        assertNull(BrowserSurfacePolicy.actionNote(false, BrowserSurfacePolicy.Stop.IDLE, "no action"))
        assertNull(BrowserSurfacePolicy.actionNote(false, BrowserSurfacePolicy.Stop.CAPTURE, "screenshot"))
        assertNull(BrowserSurfacePolicy.actionNote(false, null, null))
    }

    @Test
    fun `the status line names the state and the reason`() {
        assertTrue(BrowserSurfacePolicy.statusLine(true, null, null, 0).startsWith("surface: attached"))
        assertTrue(BrowserSurfacePolicy.statusLine(false, null, null, 0).contains("off"))
        val refused = BrowserSurfacePolicy.statusLine(false, BrowserSurfacePolicy.Stop.FAILED, "denied", 3)
        assertTrue(refused.contains("failed"))
        assertTrue(refused.contains("denied"))
    }

    @Test
    fun `a manager with no tab context never gets a surface`() {
        assertFalse(BrowserSurfacePolicy.Context.NONE.usable)
        assertTrue(BrowserSurfacePolicy.Context(tabId = 0, takeover = false).let { !it.usable })
        assertTrue(BrowserSurfacePolicy.Context(tabId = 7, takeover = false).usable)
    }
}