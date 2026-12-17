package com.openminis.app.browser

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [browser-p05-raf-stall] [browser-p08-hidden-budget] JVM tests for the stall
 * policy, the liveness bookkeeping, and the wiring points that make the fix
 * real.
 *
 * The decision must be **measured**, not inferred from `visibilityState`: a
 * hidden page keeps running timers, microtasks and fetches, so cutting it short
 * on sight would time out legitimate slow work.
 */
class BrowserRafStallTest {

    // ── liveness bookkeeping ────────────────────────────────────────────────

    @Test
    fun `only the armed token counts as alive`() {
        val l = BrowserPageLiveness()
        assertFalse("nothing armed yet", l.isAlive())
        l.arm("t1")
        assertFalse("armed but silent", l.isAlive())
        assertFalse("a stale token from an earlier call must not count", l.markAlive("t0"))
        assertFalse(l.isAlive())
        assertTrue(l.markAlive("t1"))
        assertTrue(l.isAlive())
        l.disarm()
        assertFalse("disarming forgets the probe", l.isAlive())
        assertFalse("and rejects later stragglers", l.markAlive("t1"))
    }

    @Test
    fun `re-arming clears the previous answer`() {
        val l = BrowserPageLiveness()
        l.arm("t1")
        l.markAlive("t1")
        assertTrue(l.isAlive())
        l.arm("t2")
        assertFalse("a new call starts from unknown", l.isAlive())
        assertTrue(l.markAlive("t2"))
    }

    // ── policy: budget ──────────────────────────────────────────────────────

    @Test
    fun `a frozen loop fails at once, a live one keeps waiting`() {
        assertEquals("hidden + frozen: no callback can arrive", 0L,
            BrowserJsStallPolicy.remainingBudgetMs("hidden", false))
        assertTrue("hidden but alive: still a legitimate wait",
            BrowserJsStallPolicy.remainingBudgetMs("hidden", true) > 0L)
        assertTrue("visible: full remaining budget",
            BrowserJsStallPolicy.remainingBudgetMs("visible", false) > 0L)
        assertEquals(
            BrowserJsStallPolicy.VISIBLE_BUDGET_MS - BrowserJsStallPolicy.LIVENESS_GRACE_MS,
            BrowserJsStallPolicy.remainingBudgetMs("visible", true),
        )
    }

    @Test
    fun `unknown visibility is never a reason to fail early`() {
        for (v in listOf(null, "", "  ")) {
            assertTrue("v=$v", BrowserJsStallPolicy.remainingBudgetMs(v, false) > 0L)
        }
        assertTrue(BrowserJsStallPolicy.LIVENESS_GRACE_MS in 1..5_000)
        assertTrue(BrowserJsStallPolicy.VISIBLE_BUDGET_MS > BrowserJsStallPolicy.LIVENESS_GRACE_MS)
    }

    // ── policy: wording ─────────────────────────────────────────────────────

    @Test
    fun `the frozen-loop message says what was measured, and names rAF when relevant`() {
        val frozen = BrowserJsStallPolicy.timeoutMessage("hidden", alive = false, waitsOnFrames = true)
        assertTrue(frozen.contains("event loop is not running"))
        assertTrue("must cite the probe, not a guess", frozen.contains("liveness probe"))
        assertTrue(frozen.contains("requestAnimationFrame"))

        val frozenNoRaf = BrowserJsStallPolicy.timeoutMessage("hidden", alive = false, waitsOnFrames = false)
        assertTrue(frozenNoRaf.contains("event loop is not running"))
        assertFalse("no rAF claim when the script had none", frozenNoRaf.contains("awaits requestAnimationFrame"))
    }

    @Test
    fun `an alive-but-hidden timeout does not blame the page`() {
        val alive = BrowserJsStallPolicy.timeoutMessage("hidden", alive = true, waitsOnFrames = true)
        assertTrue(alive.contains("event loop is alive"))
        assertTrue("the script, not the page, is what did not finish", alive.contains("script itself"))

        // A live page with no rAF involvement is a plain slow script.
        val alivePlain = BrowserJsStallPolicy.timeoutMessage("hidden", alive = true, waitsOnFrames = false)
        assertTrue(alivePlain.startsWith("JavaScript execution timed out (30s)"))
    }

    @Test
    fun `unknown visibility keeps the message every caller already knows`() {
        assertEquals(
            BrowserJsStallPolicy.PLAIN_TIMEOUT_TEXT,
            BrowserJsStallPolicy.timeoutMessage(null, alive = false, waitsOnFrames = true),
        )
        assertEquals(
            BrowserJsStallPolicy.PLAIN_TIMEOUT_TEXT,
            BrowserJsStallPolicy.timeoutMessage("", alive = true, waitsOnFrames = true),
        )
        // Visible timeout is a genuine timeout, unchanged.
        assertEquals(
            BrowserJsStallPolicy.PLAIN_TIMEOUT_TEXT,
            BrowserJsStallPolicy.timeoutMessage("visible", alive = true, waitsOnFrames = true),
        )
    }

    @Test
    fun `frame detection is wording-only and still exact`() {
        assertTrue(BrowserJsStallPolicy.waitsOnFrames("await new Promise(r => requestAnimationFrame(r))"))
        assertFalse(BrowserJsStallPolicy.waitsOnFrames("await new Promise(r => setTimeout(r, 50))"))
        assertFalse(BrowserJsStallPolicy.waitsOnFrames(null))
    }

    @Test
    fun `the probe hops the task queue and never carries a result`() {
        val js = BrowserUseJS.livenessProbe("tok-1")
        assertTrue(js.contains("setTimeout(hop, 0)"))
        assertTrue("three hops prove the queue is drained, not just one callback",
            js.contains("if (hops < 3)"))
        assertTrue(js.contains("__minis__.beacon("))
        assertTrue("the token is embedded", js.contains("tok-1"))
        assertFalse("a beacon must not look like a script result", js.contains("__minis__.resolve"))
        assertTrue("guarded: a dead page must not throw into the caller", js.contains("catch"))
    }

    // ── wiring ──────────────────────────────────────────────────────────────

    private val manager = ProductionSources.read("browser/BrowserUseManager.kt")

    @Test
    fun `execute_js probes liveness instead of judging by visibility alone`() {
        val exec = manager.substringAfter("private suspend fun executeJS(").substringBefore("// -- Find Elements --")
        assertTrue(exec.contains("liveness.arm(probeToken)"))
        assertTrue(exec.contains("BrowserUseJS.livenessProbe(probeToken)"))
        assertTrue(exec.contains("BrowserJsStallPolicy.LIVENESS_GRACE_MS"))
        assertTrue(exec.contains("BrowserJsStallPolicy.remainingBudgetMs(awaitVisibility, aliveAfterGrace)"))
        assertTrue(exec.contains("alive = aliveAfterGrace"))
        assertTrue("disarm sits in finally, so no exit path leaks a probe token",
            exec.contains("} finally {") && exec.contains("liveness.disarm()"))
        assertFalse("visibility must no longer pick the budget by itself", exec.contains("awaitBudgetMs("))
    }

    @Test
    fun `a result that arrived during the grace window is never lost`() {
        val exec = manager.substringAfter("private suspend fun executeJS(").substringBefore("// -- Find Elements --")
        assertTrue(exec.contains("if (raw == null && !deferred.isCompleted)"))
        assertTrue("fall back to the real result", exec.contains("val rawValue = raw ?: deferred.await()"))
    }

    @Test
    fun `the beacon and the deferred can never be confused`() {
        val bridge = manager.substringAfter("fun beacon(token: String)")
            .substringBefore("fun saveBlobDownload")
        assertTrue("beacon slice is local", bridge.length in 1..500)
        assertTrue("beacon routes to liveness, not to the caller's deferred", bridge.contains("liveness.markAlive(token)"))
        assertFalse(bridge.contains("asyncJsDeferred"))
    }

    @Test
    fun `type_ref result names its ref instead of a question mark`() {
        val fmt = manager.substringAfter("private fun formatJSONResult(")
        val typed = fmt.substringAfter("json.optBoolean(\"typed\") ->").substringBefore("json.optBoolean(\"scrolled\")")
        assertTrue(typed.contains("json.optString(\"ref\", \"\")"))
        assertTrue(typed.contains("\"ref \$it\""))
        assertTrue("selector stays as the non-ref fallback", typed.contains("json.optString(\"selector\", \"?\")"))
    }
}