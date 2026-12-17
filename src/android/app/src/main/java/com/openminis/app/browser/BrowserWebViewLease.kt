package com.openminis.app.browser

/**
 * [P03-android-browser-surface] Who holds one tab's WebView right now, so the
 * private render surface and a GPU screenshot can never take it from each
 * other.
 *
 * Both want the WebView parented into a private `Presentation` window, and both
 * refuse (or silently degrade) when someone else has it:
 * [HeadlessRenderHost.capture] returns null for `webView.parent != null`, so a
 * screenshot taken while the surface is attached would quietly fall back to the
 * software draw — and worse, the host would then try to re-parent a view the
 * surface holds. The reverse is just as bad: binding the surface while the host
 * is mid-capture detaches the view under it and the screenshot is of an empty
 * window.
 *
 * So each tab carries one owner. Session actions hold it for the action;
 * captures hold it for the capture; whoever comes second gives way:
 *
 *  - [claimForAction]: a capture in flight means the surface does not bind
 *    (the old headless behaviour for that one action — nothing breaks, the
 *    page just does not animate for those few seconds);
 *  - [claimForCapture]: a bound surface is released first, then the capture
 *    runs, then the surface comes back around the next action.
 *
 * Pure logic, no Android types, unit-tested in [BrowserWebViewLeaseTest].
 */
internal object BrowserWebViewLease {

    /** Who holds a tab's WebView. */
    enum class Holder {
        /** Nobody: the WebView is detached and free. */
        FREE,

        /** The private render surface (see [BrowserRenderSurface]). */
        SURFACE,

        /** A GPU screenshot (see [HeadlessRenderHost]). */
        CAPTURE,
    }

    /** What a session action may do before it runs. */
    enum class ActionStep {
        /** Nobody holds it: bind the surface and run. */
        BIND_AND_RUN,

        /** The action's own surface is already attached: run. */
        RUN,

        /**
         * A screenshot holds the WebView. Run the action WITHOUT a surface and
         * leave the capture alone — it is about to read the frame the action's
         * own finish would have changed.
         */
        RUN_WITHOUT_SURFACE,

        /** The UI has the WebView (sheet mount, a human is watching): run headless, never take it. */
        RUN_USER_HELD,
    }

    /** What a capture may do. */
    enum class CaptureStep {
        /** Nobody (or another tab's WebView) holds it: capture as this path always has. */
        CAPTURE_NOW,

        /** The surface holds this very WebView: release it first, then capture. */
        RELEASE_SURFACE_THEN_CAPTURE,
    }

    fun actionStep(holder: Holder, userVisible: Boolean): ActionStep = when {
        // A person looking at the tab outranks anything an agent wants.
        userVisible -> ActionStep.RUN_USER_HELD
        holder == Holder.SURFACE -> ActionStep.RUN
        holder == Holder.CAPTURE -> ActionStep.RUN_WITHOUT_SURFACE
        else -> ActionStep.BIND_AND_RUN
    }

    fun captureStep(holder: Holder, boundWebViewIsTarget: Boolean): CaptureStep =
        if (holder == Holder.SURFACE && boundWebViewIsTarget) {
            CaptureStep.RELEASE_SURFACE_THEN_CAPTURE
        } else {
            CaptureStep.CAPTURE_NOW
        }

}