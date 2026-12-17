package com.openminis.app.browser

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [browser-p05-raf-stall] JVM tests for [BrowserJsStallPolicy] plus the two
 * wiring points that make the fix real: `execute_js` asks the policy for its
 * budget, and the typed-result formatter names the ref it acted on.
 */
class BrowserRafStallTest {

    // ── policy ──────────────────────────────────────────────────────────────

    @Test
    fun `only scripts that await a frame are treated as frame-waiting`() {
        assertTrue(BrowserJsStallPolicy.waitsOnFrames("await new Promise(r => requestAnimationFrame(r))"))
        assertTrue(BrowserJsStallPolicy.waitsOnFrames("window.requestAnimationFrame(cb)"))
        assertFalse(BrowserJsStallPolicy.waitsOnFrames("await new Promise(r => setTimeout(r, 50))"))
        assertFalse(BrowserJsStallPolicy.waitsOnFrames("return document.title"))
        assertFalse(BrowserJsStallPolicy.waitsOnFrames(null))
        assertFalse(BrowserJsStallPolicy.waitsOnFrames(""))
    }

    @Test
    fun `a frame-waiting script on a hidden page gets the short budget`() {
        val raf = "await new Promise(r => requestAnimationFrame(r))"
        assertEquals(BrowserJsStallPolicy.HIDDEN_BUDGET_MS, BrowserJsStallPolicy.awaitBudgetMs(raf, "hidden"))
        assertEquals(BrowserJsStallPolicy.HIDDEN_BUDGET_MS, BrowserJsStallPolicy.awaitBudgetMs(raf, " HIDDEN "))
        assertTrue(BrowserJsStallPolicy.HIDDEN_BUDGET_MS < BrowserJsStallPolicy.VISIBLE_BUDGET_MS)
    }

    @Test
    fun `visible, unknown and non-frame waits keep the full budget`() {
        val raf = "await new Promise(r => requestAnimationFrame(r))"
        assertEquals(BrowserJsStallPolicy.VISIBLE_BUDGET_MS, BrowserJsStallPolicy.awaitBudgetMs(raf, "visible"))
        assertEquals(BrowserJsStallPolicy.VISIBLE_BUDGET_MS, BrowserJsStallPolicy.awaitBudgetMs(raf, null))
        assertEquals(BrowserJsStallPolicy.VISIBLE_BUDGET_MS, BrowserJsStallPolicy.awaitBudgetMs(raf, ""))
        // A slow fetch keeps its time even on a hidden page: fetch is not
        // frame-driven, so hidden does not explain a stall there.
        assertEquals(BrowserJsStallPolicy.VISIBLE_BUDGET_MS, BrowserJsStallPolicy.awaitBudgetMs("await fetch('/x')", "hidden"))
    }

    @Test
    fun `timeout wording names the cause only when it is known`() {
        val rafHidden = BrowserJsStallPolicy.timeoutMessage("hidden", waitsOnFrames = true)
        assertTrue(rafHidden.contains("requestAnimationFrame never fires"))
        assertTrue(rafHidden.contains("foreground"))
        assertFalse("must not claim a plain timeout", rafHidden == BrowserJsStallPolicy.PLAIN_TIMEOUT_TEXT)

        // Visible page: a genuine timeout, unchanged wording.
        assertEquals(BrowserJsStallPolicy.PLAIN_TIMEOUT_TEXT, BrowserJsStallPolicy.timeoutMessage("visible", true))
        // Unknown visibility: never guess a cause.
        assertEquals(BrowserJsStallPolicy.PLAIN_TIMEOUT_TEXT, BrowserJsStallPolicy.timeoutMessage(null, true))
        assertEquals(BrowserJsStallPolicy.PLAIN_TIMEOUT_TEXT, BrowserJsStallPolicy.timeoutMessage("", true))
        // Hidden but not frame-waiting: say what was observed, invent nothing.
        val hiddenOther = BrowserJsStallPolicy.timeoutMessage("hidden", waitsOnFrames = false)
        assertTrue(hiddenOther.contains("visibilityState=hidden"))
        assertFalse(hiddenOther.contains("requestAnimationFrame never fires"))
    }

    // ── wiring ──────────────────────────────────────────────────────────────

    private val manager = ProductionSources.read("browser/BrowserUseManager.kt")

    @Test
    fun `execute_js reads visibility before and after its wait`() {
        val exec = manager.substringAfter("private suspend fun executeJS(").substringBefore("// -- Find Elements --")
        assertTrue(exec.contains("val awaitVisibility = currentVisibilityState()"))
        assertTrue(exec.contains("BrowserJsStallPolicy.awaitBudgetMs(script, awaitVisibility)"))
        assertTrue("timeout re-reads visibility to report what it saw", exec.contains("visibility = currentVisibilityState() ?: awaitVisibility"))
        assertTrue(exec.contains("waitsOnFrames = BrowserJsStallPolicy.waitsOnFrames(script)"))
    }

    @Test
    fun `the visibility probe never condemns the tab`() {
        // Stop at the next declaration, not at a function that appears earlier
        // in the file: substringBefore on a missing marker yields the whole
        // remainder and would let every other helper into the slice.
        val probe = manager.substringAfter("private suspend fun currentVisibilityState()")
            .substringBefore("private suspend fun evaluateJSAndParse")
        assertTrue("probe slice stays local", probe.length in 1..2_000)
        assertTrue("uses its own deferred, not evaluateJavascriptValue", !probe.contains("evaluateJavascriptValue("))
        assertTrue(probe.contains("withTimeoutOrNull(3_000L)"))
        assertTrue("no markWedged on a diagnostic probe", !probe.contains("markWedged"))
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