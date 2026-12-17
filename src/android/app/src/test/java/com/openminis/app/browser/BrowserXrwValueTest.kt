package com.openminis.app.browser

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [browser-p09-xrw-value] Tests for the only supported way to stop WebView
 * stamping the host app's package id into `X-Requested-With`: a custom header
 * that the network layer will not overwrite.
 *
 * The header itself cannot be removed (Chromium deleted the allow-list API in
 * M142), so the honest goal is "the app identity is not on the wire", not
 * "there is no header". The replacement value must be the header's own
 * documented value, never something invented.
 */
class BrowserXrwValueTest {

    // ── the replacement value ───────────────────────────────────────────────

    @Test
    fun `the default profiles replace the app id with the header's own documented value`() {
        assertEquals("XMLHttpRequest", BrowserUaPolicy.requestedWithValue(UserAgentProfile.MOBILE_CHROME, null))
        assertEquals("XMLHttpRequest", BrowserUaPolicy.requestedWithValue(UserAgentProfile.DESKTOP_CHROME, null))
        // A blank custom UA is not "a client the user described".
        assertEquals("XMLHttpRequest", BrowserUaPolicy.requestedWithValue(UserAgentProfile.CUSTOM, "   "))
        assertEquals("XMLHttpRequest", BrowserUaPolicy.requestedWithValue(UserAgentProfile.CUSTOM, null))
    }

    @Test
    fun `a user's own user agent is left alone`() {
        // Someone who typed an UA is describing the client; quietly rewriting
        // another header on top of that would make the tab say something the
        // user did not ask for.
        assertNull(BrowserUaPolicy.requestedWithValue(UserAgentProfile.CUSTOM, "MyAgent/1.0"))
    }

    @Test
    fun `the value is never the package id or an empty string`() {
        for (profile in UserAgentProfile.entries) {
            val v = BrowserUaPolicy.requestedWithValue(profile, "X/1") ?: continue
            assertTrue("v=$v", v.isNotBlank())
            assertFalse("must not leak the app id", v.contains("openminis"))
            assertEquals("XMLHttpRequest", v)
        }
    }

    // ── scoping ────────────────────────────────────────────────────────────

    @Test
    fun `an origin is derived for real pages only`() {
        assertEquals("https://example.com", BrowserUaPolicy.originOf("https://example.com/a/b?c=1"))
        assertEquals("http://example.com", BrowserUaPolicy.originOf("http://example.com"))
        assertEquals("https://example.com:8443", BrowserUaPolicy.originOf("https://example.com:8443/x"))
        assertEquals("https://sub.example.com", BrowserUaPolicy.originOf("https://sub.example.com/"))
    }

    @Test
    fun `documents without a matchable origin yield nothing`() {
        for (url in listOf(null, "", "   ", "about:blank", "data:text/html,<p>x", "blob:https://x/y", "javascript:void 0")) {
            assertNull("url=$url", BrowserUaPolicy.originOf(url))
        }
        // A schemeless or hostless string is not an origin either.
        assertNull(BrowserUaPolicy.originOf("example.com/path"))
        assertNull(BrowserUaPolicy.originOf("https:///nohost"))
    }

    // ── wiring ─────────────────────────────────────────────────────────────

    private val setup = ProductionSources.read("browser/BrowserSignalSetup.kt")
    private val manager = ProductionSources.read("browser/BrowserUseManager.kt")

    @Test
    fun `the replacement is feature-gated and never fatal`() {
        assertTrue(setup.contains("WebViewFeature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)"))
        val block = setup.substringAfter("// ── 2. X-Requested-With").substringBefore("// ── 3. UA-CH")
        assertTrue("the call sits inside runCatching", block.contains("runCatching"))
        assertFalse("the removed allow-list must stay gone", block.contains("setRequestedWithHeaderOriginAllowList"))
    }

    @Test
    fun `every apply call passes the tab's current url`() {
        // Without a URL the header cannot be scoped, so the app id would keep
        // leaking: each entry point must hand over the document it is on.
        assertEquals(
            3,
            Regex("BrowserSignalSetup\\.apply\\(webView, [^)]*\\) \\{ webView\\.url \\}").findAll(manager).count(),
        )
    }

    @Test
    fun `a tab configured before it has a document re-applies on commit`() {
        // Tab creation runs before loadUrl, so the first apply has no origin.
        // Without the commit hook a new tab's first navigation would still
        // ship the package id — observed on a real device with build 40.
        val commit = manager.substringAfter("override fun onPageCommitVisible").substringBefore("override fun onPageFinished")
        assertTrue(commit.contains("BrowserSignalSetup.applyRequestedWithForCurrentPage(view, currentProfile)"))

        val hook = setup.substringAfter("fun applyRequestedWithForCurrentPage")
            .substringBefore("private fun WebView.hasDocumentUrl")
        assertTrue("gated on the provider feature", hook.contains("CUSTOM_REQUEST_HEADERS"))
        assertTrue("scoped to the committed origin", hook.contains("originOf(webView.url)"))
        assertTrue("never fatal", hook.contains("runCatching"))
        assertFalse("must not rewrite the UA mid-load", hook.contains("userAgentString"))
        assertFalse("must not touch UA-CH mid-load", hook.contains("setUserAgentMetadata"))
        assertTrue("bails out when there is no document yet", hook.contains("hasDocumentUrl"))
    }

    @Test
    fun `an origin-less apply says so instead of claiming success`() {
        val block = setup.substringAfter("// ── 2. X-Requested-With").substringBefore("// ── 3. UA-CH")
        assertTrue(block.contains("\"x-requested-with:no-origin\""))
        assertTrue("a provider without the feature is named too",
            block.contains("\"x-requested-with:custom-headers-unsupported\""))
    }

    @Test
    fun `the rule is registered before the load, not after it commits`() {
        // Registering on commit is a race the navigation's own request loses:
        // on device, the first visit to each new origin shipped the package id
        // while every later request was already XMLHttpRequest.
        val nav = manager.substringAfter("private suspend fun navigate(")
            .substringBefore("// Wait with timeout")
        val registerAt = nav.indexOf("applyRequestedWithForTarget")
        val loadAt = nav.indexOf("webView.loadUrl(loadTarget")
        assertTrue("navigate must register the rule", registerAt > 0)
        assertTrue("and it must happen before loadUrl", registerAt < loadAt)

        val hook = setup.substringAfter("fun applyRequestedWithForTarget")
            .substringBefore("fun applyRequestedWithForCurrentPage")
        assertTrue("scoped to the target origin", hook.contains("originOf(targetUrl)"))
        assertTrue("and keeps the current document's rule too", hook.contains("originOf(currentUrl)"))
        assertTrue("never fatal", hook.contains("runCatching"))
        assertTrue("gated on the provider feature", hook.contains("CUSTOM_REQUEST_HEADERS"))
    }

    @Test
    fun `the report distinguishes replaced from visible`() {
        assertTrue(setup.contains("requestedWithReplaced"))
        assertTrue("says the id was replaced", setup.contains("app id replaced"))
        assertTrue("says the id is still visible", setup.contains("app id visible"))
        assertFalse("no field claims suppression any more", setup.contains("requestedWithSuppressed"))
    }
}