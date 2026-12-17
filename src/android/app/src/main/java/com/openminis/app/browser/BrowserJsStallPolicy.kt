package com.openminis.app.browser

/**
 * [browser-p05-raf-stall] [browser-p08-hidden-budget] Why `execute_js`
 * sometimes burned its whole 30s budget, and what is measured instead.
 *
 * `requestAnimationFrame` callbacks do not run while a page is not being
 * painted (the app in the background, or the tab's private render surface not
 * bound — see [BrowserRenderSurface]). A script that awaits a frame therefore
 * never settles.
 *
 * The first fix keyed off `document.visibilityState == "hidden"` alone. That is
 * too coarse: a hidden page is **alive**. `setTimeout`, microtasks, `fetch` and
 * XHR all keep running; only paint-driven callbacks stop. Cutting every hidden
 * call short would time out a legitimate slow request.
 *
 * So liveness is **measured**: [BrowserUseJS.livenessProbe] hops the task queue
 * and reports back over the `__minis__` bridge ([BrowserPageLiveness]). Within
 * the grace window a draining loop answers; a frozen one does not. Only the
 * frozen case fails fast, and the message names what was actually observed.
 *
 * Pure Kotlin: [BrowserUseManager] drives it, this file is JVM-testable
 * (BrowserRafStallTest). Nothing here invents a frame or a result — a frozen
 * page gets an honest error in seconds instead of half a minute.
 */
object BrowserJsStallPolicy {

    /** Wait this long for one `evaluateJavascript` result when the page is alive. */
    const val VISIBLE_BUDGET_MS = 30_000L

    /**
     * How long the liveness probe gets. Chrome clamps background timers to
     * roughly one per second, so a single hop must be allowed most of a second
     * before "no answer" can be read as "loop frozen".
     */
    const val LIVENESS_GRACE_MS = 2_000L

    /** The message every existing caller and test knows for a plain timeout. */
    const val PLAIN_TIMEOUT_TEXT = "JavaScript execution timed out (30s)"

    /** True when the document reported itself as not painted. */
    fun isHidden(visibility: String?): Boolean =
        visibility?.trim()?.equals("hidden", ignoreCase = true) == true

    /**
     * Time still worth waiting for, **after** the liveness grace window.
     *
     * - `0` — hidden *and* the loop is proven frozen: no callback can ever
     *   arrive, so fail now instead of idling;
     * - otherwise the rest of the normal budget. That includes hidden-but-alive
     *   (a slow `fetch` on a backgrounded page is legitimate) and unknown
     *   visibility (never guess a cause from a missing signal).
     *
     * @param alive whether the beacon was answered; null when unknown.
     */
    fun remainingBudgetMs(visibility: String?, alive: Boolean?): Long =
        if (isHidden(visibility) && alive == false) 0L else VISIBLE_BUDGET_MS - LIVENESS_GRACE_MS

    /**
     * True when the script itself waits on frames — used for wording only, now
     * that the decision is based on measured liveness.
     */
    fun waitsOnFrames(script: String?): Boolean =
        script != null && script.contains("requestAnimationFrame")

    /**
     * The error text for a timed-out `execute_js`.
     *
     * @param visibility `document.visibilityState` read after the timeout.
     * @param alive whether the liveness beacon was answered (null = unknown).
     * @param waitsOnFrames whether the script awaited a frame callback.
     */
    fun timeoutMessage(visibility: String?, alive: Boolean?, waitsOnFrames: Boolean): String {
        val hidden = isHidden(visibility)
        // Nothing observed: keep the wording every caller already knows.
        if (visibility == null || visibility.trim().isEmpty()) return PLAIN_TIMEOUT_TEXT

        if (hidden && alive == false) {
            val base = "JavaScript timed out: the page's event loop is not running " +
                "(document.visibilityState=hidden and the liveness probe got no answer in " +
                "${LIVENESS_GRACE_MS / 1000}s). No callback of any kind can arrive, so the script " +
                "cannot finish. Bring Minis to the foreground and retry."
            return if (waitsOnFrames) {
                base + " This script awaits requestAnimationFrame, which never fires while a page " +
                    "is not being painted; awaiting setTimeout/fetch works once the page is visible."
            } else {
                base
            }
        }

        if (hidden && alive == true) {
            return "JavaScript execution timed out (30s) although the page's event loop is alive " +
                "(it answered the liveness probe); document.visibilityState=hidden. The script itself " +
                "is slow or waiting on something that does not complete" +
                (if (waitsOnFrames) ", and it awaits requestAnimationFrame, which only fires once the " +
                    "page is painted — bring Minis to the foreground" else "") + "."
        }

        if (hidden) {
            return "JavaScript execution timed out (30s); document.visibilityState=hidden"
        }
        return PLAIN_TIMEOUT_TEXT
    }
}