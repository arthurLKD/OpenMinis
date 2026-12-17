package com.openminis.app.browser

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [P03-android-browser-surface] The arbitration between the private render
 * surface and a GPU screenshot, both of which want the same WebView parented
 * into a private Presentation window.
 *
 * The failure this prevents is silent in both directions: a capture taken while
 * the surface holds the view loses the GPU path (`HeadlessRenderHost` returns
 * null for an attached WebView) and the host then fights the surface for the
 * parent; a bind during a capture detaches the view under the host and the
 * screenshot comes back empty.
 */
class BrowserWebViewLeaseTest {

    @Test
    fun `a free tab binds and runs`() {
        assertEquals(
            BrowserWebViewLease.ActionStep.BIND_AND_RUN,
            BrowserWebViewLease.actionStep(BrowserWebViewLease.Holder.FREE, userVisible = false),
        )
    }

    @Test
    fun `a tab that already holds its surface just runs`() {
        assertEquals(
            BrowserWebViewLease.ActionStep.RUN,
            BrowserWebViewLease.actionStep(BrowserWebViewLease.Holder.SURFACE, userVisible = false),
        )
    }

    @Test
    fun `a capture in flight means the action runs without a surface`() {
        assertEquals(
            BrowserWebViewLease.ActionStep.RUN_WITHOUT_SURFACE,
            BrowserWebViewLease.actionStep(BrowserWebViewLease.Holder.CAPTURE, userVisible = false),
        )
    }

    @Test
    fun `a person watching the tab outranks every agent want`() {
        assertEquals(
            BrowserWebViewLease.ActionStep.RUN_USER_HELD,
            BrowserWebViewLease.actionStep(BrowserWebViewLease.Holder.FREE, userVisible = true),
        )
        assertEquals(
            BrowserWebViewLease.ActionStep.RUN_USER_HELD,
            BrowserWebViewLease.actionStep(BrowserWebViewLease.Holder.SURFACE, userVisible = true),
        )
    }

    @Test
    fun `only the surface holding THIS WebView has to be released before a capture`() {
        assertEquals(
            BrowserWebViewLease.CaptureStep.RELEASE_SURFACE_THEN_CAPTURE,
            BrowserWebViewLease.captureStep(BrowserWebViewLease.Holder.SURFACE, boundWebViewIsTarget = true),
        )
        // Another tab's WebView is on the surface: this capture proceeds as before.
        assertEquals(
            BrowserWebViewLease.CaptureStep.CAPTURE_NOW,
            BrowserWebViewLease.captureStep(BrowserWebViewLease.Holder.SURFACE, boundWebViewIsTarget = false),
        )
        assertEquals(
            BrowserWebViewLease.CaptureStep.CAPTURE_NOW,
            BrowserWebViewLease.captureStep(BrowserWebViewLease.Holder.FREE, boundWebViewIsTarget = false),
        )
    }
}