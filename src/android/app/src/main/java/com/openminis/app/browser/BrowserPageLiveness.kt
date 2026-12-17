package com.openminis.app.browser

import java.util.concurrent.atomic.AtomicBoolean

/**
 * [browser-p08-hidden-budget] Tracks whether the page's event loop answered a
 * liveness beacon, so a pending `execute_js` can be classified as **slow**
 * (loop alive: keep waiting) instead of **stuck** (loop frozen: fail early).
 *
 * A hidden page is not a dead page: `setTimeout`, microtasks and `fetch` keep
 * running while it is not painted. Cutting every hidden call short would time
 * out legitimate slow requests, so "is the loop advancing" is measured instead
 * of inferred from `document.visibilityState`.
 *
 * Pure Kotlin on purpose: [BrowserUseManager] drives it, this file is testable
 * on the JVM. Thread-safe because the beacon arrives on the WebView's
 * JavaBridge thread while the caller watches from a coroutine.
 */
class BrowserPageLiveness {

    private val beaconed = AtomicBoolean(false)

    /** The token of the probe currently in flight, or null when none is. */
    @Volatile
    var token: String? = null
        private set

    /** Arm a new probe. Call once per `execute_js`. */
    fun arm(newToken: String) {
        token = newToken
        beaconed.set(false)
    }

    /**
     * Record a beacon. Only the armed token counts — a late beacon from a
     * previous call must not be read as this one being alive.
     *
     * @return true when [incomingToken] matched the armed token.
     */
    fun markAlive(incomingToken: String?): Boolean {
        if (incomingToken == null || incomingToken != token) return false
        beaconed.set(true)
        return true
    }

    /** Has the armed probe been answered? */
    fun isAlive(): Boolean = beaconed.get()

    /** Forget the current probe (call when the action finishes). */
    fun disarm() {
        token = null
        beaconed.set(false)
    }
}