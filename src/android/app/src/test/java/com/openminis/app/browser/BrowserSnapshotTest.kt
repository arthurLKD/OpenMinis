package com.openminis.app.browser

import com.openminis.app.ProductionSources
import com.openminis.app.sandbox.offload.OffloadKnownOptions
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-JVM tests for Phase A `snapshot`, `click_ref`, and `type_ref`:
 * action enum / tab-routing semantics, JSON input parsing, ref lifecycle &
 * cross-tab/navigation invalidation, escaping boundaries, output budget
 * enforcement, password redaction invariants, and CLI/schema wiring.
 */
class BrowserSnapshotTest {

    @Test
    fun `action enum includes snapshot, click_ref, type_ref with current-tab semantics`() {
        assertEquals(BrowserAction.SNAPSHOT, BrowserAction.fromString("snapshot"))
        assertEquals(BrowserAction.CLICK_REF, BrowserAction.fromString("click_ref"))
        assertEquals(BrowserAction.TYPE_REF, BrowserAction.fromString("type_ref"))

        assertFalse("snapshot must operate on current tab", BrowserAction.SNAPSHOT.opensNewPage)
        assertFalse("click_ref must operate on current tab", BrowserAction.CLICK_REF.opensNewPage)
        assertFalse("type_ref must operate on current tab", BrowserAction.TYPE_REF.opensNewPage)

        assertFalse("snapshot is read-only", BrowserAction.SNAPSHOT in BrowserAction.visualChangeActions)
        assertTrue(BrowserAction.CLICK_REF in BrowserAction.visualChangeActions)
        assertTrue(BrowserAction.TYPE_REF in BrowserAction.visualChangeActions)
    }

    @Test
    fun `input parser handles snapshot, click_ref, type_ref and escaped boundaries`() {
        val snap = BrowserActionInput.parse(
            """{"action":"snapshot","selector":"#app > .panel[data-x='a\"b']","max_depth":4,"tab_id":2}""",
        )
        assertNotNull(snap)
        assertEquals(BrowserAction.SNAPSHOT, snap!!.action)
        assertEquals("#app > .panel[data-x='a\"b']", snap.selector)
        assertEquals(4, snap.maxDepth)
        assertEquals(2, snap.tabId)

        val click = BrowserActionInput.parse("""{"action":"click_ref","ref":" s12-e3 "}""")
        assertNotNull(click)
        assertEquals(BrowserAction.CLICK_REF, click!!.action)
        assertEquals("s12-e3", click.ref)
        assertNull(click.tabId)

        val type = BrowserActionInput.parse("""{"action":"type_ref","ref":"s12-e4","text":"line1\nline2 'q' \"dq\" \\"}""")
        assertNotNull(type)
        assertEquals(BrowserAction.TYPE_REF, type!!.action)
        assertEquals("s12-e4", type.ref)
        assertEquals("line1\nline2 'q' \"dq\" \\", type.text)

        val nullRef = BrowserActionInput.parse("""{"action":"click_ref","ref":null}""")
        assertNotNull(nullRef)
        assertNull(nullRef!!.ref)
    }

    @Test
    fun `jsStringLiteral escapes quotes, newlines, and line separators`() {
        val tricky = "a'b\"c\\d\ne\rf\u2028g\u2029h"
        val lit = BrowserSnapshotJS.jsStringLiteral(tricky)
        assertTrue(lit.startsWith("\"") && lit.endsWith("\""))
        assertFalse(lit.contains("\u2028"))
        assertFalse(lit.contains("\u2029"))
        assertTrue(lit.contains("\\u2028"))
        assertTrue(lit.contains("\\u2029"))
        assertEquals(tricky, JSONObject("{\"v\":$lit}").getString("v"))
    }

    @Test
    fun `snapshot script clamps max_depth and encodes escaped selector`() {
        val scriptLow = BrowserSnapshotJS.snapshot("s1", selector = "div[title=\"x'y\"]", maxDepth = 0)
        assertTrue(scriptLow.contains("var MAX_DEPTH = ${BrowserSnapshotConfig.MIN_MAX_DEPTH};"))
        assertTrue(scriptLow.contains("var TARGET_SEL = \"div[title=\\\"x'y\\\"]\";"))

        val scriptHigh = BrowserSnapshotJS.snapshot("s1", selector = null, maxDepth = 999)
        assertTrue(scriptHigh.contains("var MAX_DEPTH = ${BrowserSnapshotConfig.MAX_MAX_DEPTH};"))
        assertTrue(scriptHigh.contains("var TARGET_SEL = null;"))
    }

    @Test
    fun `ref registry rejects invalid, cross-tab, superseded, and post-navigation refs`() {
        val tabA = SnapshotRefRegistry.nextManagerToken()
        val tabB = SnapshotRefRegistry.nextManagerToken()
        val snapA = SnapshotRefRegistry.issueSnapshotId(tabA)
        val snapB = SnapshotRefRegistry.issueSnapshotId(tabB)
        val activeA = SnapshotRefRegistry.ActiveSnapshot(snapA, tabA, navGen = 3L, url = "https://example.com/a")
        val activeB = SnapshotRefRegistry.ActiveSnapshot(snapB, tabB, navGen = 1L, url = "https://example.com/b")

        val ok = SnapshotRefRegistry.validateRef("click_ref", "$snapA-e1", tabA, activeA, 3L, "https://example.com/a")
        assertTrue(ok is SnapshotRefRegistry.RefValidation.Valid)

        val missing = SnapshotRefRegistry.validateRef("click_ref", "   ", tabA, activeA, 3L, "https://example.com/a")
        assertTrue((missing as SnapshotRefRegistry.RefValidation.Invalid).message.contains("requires 'ref'"))

        val malformed = SnapshotRefRegistry.validateRef("click_ref", "#submit", tabA, activeA, 3L, "https://example.com/a")
        assertTrue((malformed as SnapshotRefRegistry.RefValidation.Invalid).message.contains("Invalid ref"))

        // A ref from an unrelated manager with no recorded owner must still fail.
        val foreignRef = SnapshotRefRegistry.issueSnapshotId(SnapshotRefRegistry.nextManagerToken())
        val unrelated = SnapshotRefRegistry.validateRef("click_ref", "$foreignRef-e1", tabB, activeB, 1L, "https://example.com/b")
        assertTrue((unrelated as SnapshotRefRegistry.RefValidation.Invalid).message.contains("another browser tab"))

        val crossTab = SnapshotRefRegistry.validateRef("click_ref", "$snapA-e1", tabB, activeB, 1L, "https://example.com/b")
        assertTrue((crossTab as SnapshotRefRegistry.RefValidation.Invalid).message.contains("another browser tab"))

        val supersededId = SnapshotRefRegistry.issueSnapshotId(tabA)
        val newerActiveA = SnapshotRefRegistry.ActiveSnapshot(supersededId, tabA, navGen = 3L, url = "https://example.com/a")
        val stale = SnapshotRefRegistry.validateRef("type_ref", "$snapA-e1", tabA, newerActiveA, 3L, "https://example.com/a")
        assertTrue((stale as SnapshotRefRegistry.RefValidation.Invalid).message.contains("stale"))

        val navigatedGen = SnapshotRefRegistry.validateRef("click_ref", "$snapA-e1", tabA, activeA, 4L, "https://example.com/a")
        assertTrue((navigatedGen as SnapshotRefRegistry.RefValidation.Invalid).message.contains("navigation"))

        val navigatedUrl = SnapshotRefRegistry.validateRef("click_ref", "$snapA-e1", tabA, activeA, 3L, "https://example.com/other")
        assertTrue((navigatedUrl as SnapshotRefRegistry.RefValidation.Invalid).message.contains("URL changed"))
    }

    @Test
    fun `snapshot root contract rejects data with a native error and ignores stale navigation`() {
        val manager = ProductionSources.read("browser/BrowserUseManager.kt")
        val snapBody = manager.substringAfter("private suspend fun snapshot(selector: String?, maxDepth: Int?): BrowserActionResult {")
            .substringBefore("// -- Fetch --")
        assertTrue(snapBody.contains("probeLifecycleReadOnly()"))
        assertTrue(snapBody.contains("snapshotInFlight = true"))
        assertTrue(snapBody.contains("snapshotInFlight = false"))
        assertTrue(snapBody.contains("snapNavGen == navigationGeneration"))
        assertTrue(snapBody.contains("BrowserSnapshotFormatter.format(json)"))
        assertFalse("snapshot must never fall through to auto screenshot", manager.substringAfter("BrowserAction.SNAPSHOT ->")
            .substringBefore("BrowserAction.FETCH ->").contains("attachSnapshot"))
        assertTrue(manager.contains("timeoutMs = BrowserSnapshotConfig.NATIVE_PROBE_DEADLINE_MS + BrowserActionGuard.JS_EVAL_TIMEOUT_MS"))
        // A top-level onPageStarted invalidates refs; an iframe completion stays
        // scoped by URL and must not clear the top document's active snapshot.
        assertTrue(manager.contains("override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {\n                notePageStarted(url)\n            }"))
        assertTrue(manager.substringAfter("override fun onPageFinished(view: WebView, url: String?) {")
            .substringBefore("injectMediaScriptLate(view)").contains("notePageFinished(url, isForMainFrame = snapshotPageUrl != null && snapshotPageUrl == url)"))
        val finishAt = manager.indexOf("private fun notePageFinished(url: String?, isForMainFrame: Boolean) {")
        assertTrue(finishAt >= 0)
        val finish = manager.substring(finishAt, manager.indexOf("private val jsBridge", finishAt))
        assertTrue(finish.contains("!snapshotInFlight"))
    }

    @Test
    fun `formatter enforces output budget and reports coordSpace and challenge status`() {
        val interactive = JSONArray()
        for (i in 1..200) {
            interactive.put(
                JSONObject()
                    .put("ref", "s1-e$i")
                    .put("tag", "a")
                    .put("role", "link")
                    .put("name", "Item $i " + "x".repeat(60))
                    .put("rect", JSONObject().put("x", 10).put("y", i * 20).put("w", 120).put("h", 18))
                    .put("inViewport", i < 20)
                    .put("disabled", false)
                    .put("href", "https://example.com/item/$i/" + "p".repeat(120)),
            )
        }
        val tree = JSONArray()
        for (i in 1..200) {
            tree.put("[link ref=s1-e$i] \"Item $i " + "t".repeat(60) + "\"")
        }
        val payload = JSONObject()
            .put("snapshotId", "s1")
            .put("url", "https://example.com")
            .put("title", "Example")
            .put("coordSpace", BrowserSnapshotConfig.COORD_SPACE)
            .put("viewport", JSONObject().put("width", 412).put("height", 915))
            .put(
                "pageState",
                JSONObject()
                    .put("status", "content")
                    .put("reason", "visible_content_present")
                    .put(
                        "visibility",
                        JSONObject().put("visibilityState", "visible").put("hidden", false).put("hasFocus", true).put("readyState", "complete"),
                    )
                    .put("raf", JSONObject().put("status", "active").put("count", 3).put("elapsedMs", 42).put("clockSource", "performance.now"))
                    .put(
                        "botChallenge",
                        JSONObject().put("status", "none").put("confidence", "none").put("vendor", JSONObject.NULL).put("blocking", false).put("signals", JSONArray()),
                    ),
            )
            .put("stats", JSONObject().put("interactiveCount", 200).put("treeLines", 200).put("domVisited", 450).put("truncated", true))
            .put("interactive", interactive)
            .put("tree", tree)

        val formatted = BrowserSnapshotFormatter.format(payload)
        assertTrue(formatted.length <= BrowserSnapshotConfig.MAX_OUTPUT_CHARS)
        assertTrue(formatted.contains("viewport_css_px"))
        assertTrue(formatted.contains("Page state: content"))
        assertTrue(formatted.contains("Bot challenge: status=none"))
        assertTrue(formatted.contains("output budget reached"))
    }

    @Test
    fun `snapshot JS redacts password values and never echoes typeRef text`() {
        val snapSrc = ProductionSources.read("browser/BrowserSnapshotJS.kt")
        assertTrue(snapSrc.contains("if (ty === 'password')"))
        assertTrue(snapSrc.contains("outObj.value = '[redacted]';"))
        val typeRefFn = snapSrc.substringAfter("fun typeRef(").substringBefore("object BrowserSnapshotFormatter")
        assertTrue(typeRefFn.contains("length: TEXT.length"))
        assertFalse(typeRefFn.contains("text: TEXT"))
    }

    @Test
    fun `CLI options, offload handler, and tool schemas include snapshot and ref`() {
        val known = OffloadKnownOptions.TABLE.getValue("minis-browser-use")
        assertTrue("ref must be registered in OffloadKnownOptions", "ref" in known.values)

        val offload = ProductionSources.read("sandbox/offload/BrowserUseOffloadHandler.kt")
        assertTrue(offload.contains("args.get(\"ref\")"))
        assertTrue(offload.contains("snapshot"))
        assertTrue(offload.contains("click_ref"))
        assertTrue(offload.contains("type_ref"))

        val agentTools = ProductionSources.read("tools/AgentTools.kt")
        assertTrue(agentTools.contains("\"ref\" to AgentToolParam("))
        val browserUseTool = ProductionSources.read("tools/BrowserUseTool.kt")
        assertTrue(browserUseTool.contains("properties.put(\"ref\""))
    }
}
