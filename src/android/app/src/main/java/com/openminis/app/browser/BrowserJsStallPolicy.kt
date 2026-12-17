package com.openminis.app.browser

/**
 * [browser-p05-raf-stall] Why `execute_js` sometimes burns its whole 30s
 * budget: `requestAnimationFrame` callbacks do not run while the page is not
 * being painted (the app in the background, or the tab's private render
 * surface not bound — see [BrowserRenderSurface]). A user script that awaits
 * `new Promise(r => requestAnimationFrame(r))` therefore never settles, and
 * the agent only learned "timed out" half a minute later, with no hint that
 * the page was fine and the *device* was not showing it.
 *
 * This policy is pure: given whether the script waits on frames and what the
 * document reported for `visibilityState`, it decides how long to wait and
 * what to say on timeout. Kept out of [BrowserUseManager] so both halves are
 * JVM-testable (BrowserRafStallTest).
 *
 * Nothing here fabricates a frame: a hidden page still gets an honest error,
 * it just gets it in seconds instead of half a minute, and the text names the
 * real cause and the ways out.
 */
object BrowserJsStallPolicy {

    /** Wait this long for one `evaluateJavascript` callback on a visible page. */
    const val VISIBLE_BUDGET_MS = 30_000L

    /**
     * Same, on a page the system is not painting. Long enough for a genuine
     * `fetch` behind an rAF-prefixed script, short enough that the agent does
     * not sit silent for half a minute before the actionable error.
     */
    const val HIDDEN_BUDGET_MS = 6_000L

    /** The message every existing caller and test knows for a plain timeout. */
    const val PLAIN_TIMEOUT_TEXT = "JavaScript execution timed out (30s)"

    /**
     * True when [script] waits on `requestAnimationFrame` — the only wait that
     * is guaranteed to hang on an unpainted page. `document.hidden` alone is
     * not enough: `setTimeout`, `fetch` and microtasks keep running.
     */
    fun waitsOnFrames(script: String?): Boolean =
        script != null && script.contains("requestAnimationFrame")

    /**
     * Time to allow for the script's result. Only the frame-waiting case is
     * shortened, and only when the document says it is hidden: "unknown" (an
     * older/mocked provider, or a document without the API) keeps the full
     * budget rather than guessing.
     */
    fun awaitBudgetMs(script: String?, visibility: String?): Long =
        if (waitsOnFrames(script) && visibility?.trim().equals("hidden", ignoreCase = true)) {
            HIDDEN_BUDGET_MS
        } else {
            VISIBLE_BUDGET_MS
        }

    /**
     * The error text for a timed-out `execute_js`.
     *
     * @param visibility `document.visibilityState` read after the timeout
     *   (null when it could not be read — a wedged renderer, say).
     * @param waitsOnFrames whether the script awaited a frame callback.
     */
    fun timeoutMessage(visibility: String?, waitsOnFrames: Boolean): String {
        val hidden = visibility?.trim()?.equals("hidden", ignoreCase = true) == true
        // Unknown visibility: keep the message every caller already knows.
        if (visibility == null || visibility.trim().isEmpty()) return PLAIN_TIMEOUT_TEXT
        if (!hidden) return PLAIN_TIMEOUT_TEXT
        if (hidden && waitsOnFrames) {
            return "JavaScript timed out: this page is hidden (document.visibilityState=hidden), so " +
                "requestAnimationFrame never fires and the script's frame wait cannot settle. " +
                "The page itself is fine. Bring Minis to the foreground (or take a screenshot, which " +
                "binds the render surface) and retry, or rewrite the script to await setTimeout/fetch " +
                "instead of requestAnimationFrame."
        }
        return "JavaScript execution timed out (30s); document.visibilityState=$visibility"
    }
}