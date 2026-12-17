package com.openminis.app.browser

import com.openminis.app.ProductionSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-browser-p02-ua-honesty] The agent tab must not lie about what it is.
 *
 * Before this, every agent tab on every device sent the same hardcoded
 * `(Linux; Android 14; Pixel 8) … Chrome/134.0.0.0` UA — fabricated hardware,
 * fabricated engine version, and a native-Chrome identity for an engine that
 * is an Android WebView. On top of that the engine attached
 * `X-Requested-With: <app package id>` to page requests, announcing the
 * embedding app to every origin.
 *
 * Two layers are pinned here:
 *  1. Behaviour of the pure policy ([BrowserUaPolicy]) — the actual decisions,
 *     no Android needed.
 *  2. A drift guard on the production wiring, so the policy cannot be written
 *     but forgotten (a UA path that bypasses BrowserSignalSetup), and so the
 *     fabricated string cannot come back.
 */
class BrowserUaHonestyTest {

    /** A realistic Android WebView default UA — what the engine reports. */
    private val engineUa =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8 Build/UQ1A.240205.004; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 " +
            "Chrome/134.0.6998.135 Mobile Safari/537.36"

    // ── Policy: the UA string ─────────────────────────────────────────────

    @Test
    fun `mobile sends the installed WebView's own UA, unmodified`() {
        val plan = BrowserUaPolicy.plan(UserAgentProfile.MOBILE_CHROME, null, engineUa)
        // null == "put the engine default back", i.e. write no override at all.
        assertNull("mobile must not override the engine UA", plan.ua)
        assertEquals(BrowserUaPolicy.UaSource.ENGINE_DEFAULT, plan.source)
    }

    @Test
    fun `desktop keeps the real engine versions and never fakes a native Chrome`() {
        val ua = BrowserUaPolicy.plan(UserAgentProfile.DESKTOP_CHROME, null, engineUa).ua!!
        // Real versions of THIS device's engine, not a hardcoded one.
        assertTrue(ua, ua.contains("Chrome/134.0.6998.135"))
        assertTrue(ua, ua.contains("AppleWebKit/537.36"))
        // Desktop mode: no Mobile marker.
        assertFalse(ua, ua.contains(" Mobile"))
        // Still honestly a WebView: the engine's own `wv` marker is kept.
        assertTrue(ua, ua.contains("wv"))
        // And no invented hardware.
        assertFalse("no fabricated device model", ua.contains("Pixel 8"))
        assertFalse("no fabricated OS claim", ua.contains("Android"))
        assertTrue(ua, ua.startsWith("Mozilla/5.0 (X11; Linux x86_64; wv) AppleWebKit/537.36"))
        assertTrue(ua, ua.endsWith("Safari/537.36"))
    }

    @Test
    fun `desktop reuses whatever engine version this device really has`() {
        val old = "Mozilla/5.0 (Linux; Android 11; SM-A125F Build/RP1A; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/96.0.4664.104 Mobile Safari/537.36"
        val ua = BrowserUaPolicy.plan(UserAgentProfile.DESKTOP_CHROME, null, old).ua!!
        // The version tracks the installed WebView, it is not a constant.
        assertTrue(ua, ua.contains("Chrome/96.0.4664.104"))
        assertEquals("96", BrowserUaPolicy.engineMajor(old))
        assertEquals("134", BrowserUaPolicy.engineMajor(engineUa))
    }

    @Test
    fun `an unreadable engine UA yields no fabricated fallback`() {
        val plan = BrowserUaPolicy.plan(UserAgentProfile.DESKTOP_CHROME, null, null)
        assertNull("must not invent a UA", plan.ua)
        assertEquals(BrowserUaPolicy.UaSource.ENGINE_DEFAULT_FALLBACK, plan.source)
        // A UA without Chrome/AppleWebKit tokens is not "upgraded" to a guess.
        assertNull(BrowserUaPolicy.desktopFrom("Mozilla/5.0 (Linux; Android 14; wv)"))
        assertNull(BrowserUaPolicy.resolve(UserAgentProfile.MOBILE_CHROME, null, null))
    }

    @Test
    fun `custom is passed through, trimmed, and header-injection is refused`() {
        assertEquals("MyUA/1.0", BrowserUaPolicy.plan(UserAgentProfile.CUSTOM, " MyUA/1.0 ", engineUa).ua)
        // Empty custom == "no custom value" == engine default, not an empty UA.
        assertNull(BrowserUaPolicy.plan(UserAgentProfile.CUSTOM, "   ", engineUa).ua)
        assertNull("CRLF must not reach a request header",
            BrowserUaPolicy.plan(UserAgentProfile.CUSTOM, "a\r\nX-Evil: 1", engineUa).ua)
    }

    @Test
    fun `the profile enum no longer carries a hardcoded UA`() {
        @Suppress("DEPRECATION")
        for (profile in UserAgentProfile.entries) {
            assertNull("${profile.value} still returns a fixed UA", profile.userAgentString)
        }
        // Aliases/parsing contracts are untouched (ISS-033).
        assertEquals(UserAgentProfile.DESKTOP_CHROME, UserAgentProfile.parse("desktop"))
        assertEquals(UserAgentProfile.MOBILE_CHROME, UserAgentProfile.parse(" MOBILE "))
        assertNull(UserAgentProfile.parse("tablet"))
    }

    // ── Policy: signals that surround the UA ──────────────────────────────

    @Test
    fun `the app-identity header is reported as not removable`() {
        // [browser-p06-xrw-honest] WebView M142+ always sends it; the
        // allow-list API was deleted. The policy must not claim otherwise.
        assertFalse("no provider can drop it today", BrowserUaPolicy.requestedWithHeaderRemovable())
    }

    @Test
    fun `only the desktop profile touches UA-CH, and only its mobile flag`() {
        assertEquals(false, BrowserUaPolicy.metadataMobileFlag(UserAgentProfile.DESKTOP_CHROME))
        // Mobile / custom keep the engine's own value: no invented brand,
        // platform, architecture, model or bitness can enter a client hint.
        assertNull(BrowserUaPolicy.metadataMobileFlag(UserAgentProfile.MOBILE_CHROME))
        assertNull(BrowserUaPolicy.metadataMobileFlag(UserAgentProfile.CUSTOM))
    }

    @Test
    fun `switching back to mobile restores the engine's UA-CH instead of leaving the desktop edit`() {
        // Desktop on a phone: correct mobile=true → false.
        val toDesktop = BrowserUaPolicy.metadataPlan(UserAgentProfile.DESKTOP_CHROME, engineMobile = true)
        assertTrue(toDesktop.write)
        assertFalse(toDesktop.mobile)
        assertFalse(toDesktop.restore)

        // Already correct → no write (idempotent re-apply on every tab create).
        assertFalse(BrowserUaPolicy.metadataPlan(UserAgentProfile.DESKTOP_CHROME, engineMobile = false).write)

        // Back to mobile after a correction: a mobile UA next to mobile=false
        // would be the same contradiction this fix removes, so it must restore.
        val back = BrowserUaPolicy.metadataPlan(
            UserAgentProfile.MOBILE_CHROME, engineMobile = true, previouslyForced = true,
        )
        assertTrue("must write the restore", back.write)
        assertTrue("must restore the engine object", back.restore)
        assertTrue(back.mobile)

        // An untouched mobile tab writes nothing at all.
        val untouched = BrowserUaPolicy.metadataPlan(UserAgentProfile.MOBILE_CHROME, engineMobile = true)
        assertFalse(untouched.write)
        assertFalse(untouched.restore)
    }

    // ── Wiring: the policy must actually be applied, on every UA path ─────

    private val manager = ProductionSources.read("browser/BrowserUseManager.kt")
    private val setup = ProductionSources.read("browser/BrowserSignalSetup.kt")

    @Test
    fun `tab creation applies the signal setup, not a raw UA write`() {
        val configure = manager.substringAfter("fun configureWebView(")
            .substringBefore("// T-android-webview-v3-port")
        assertTrue("configureWebView must delegate to BrowserSignalSetup",
            configure.contains("BrowserSignalSetup.apply(webView, profile, customUA)"))
        assertFalse("no hardcoded UA write left in configureWebView",
            configure.contains("userAgentString = ua"))
        // configureWebView is the single construction path (pool tab,
        // window.open tab, rebuild) — pin that it is still called from init.
        assertTrue(manager.contains("configureWebView(webView, profile)"))
    }

    @Test
    fun `both UA switch paths go through the same entry point`() {
        // UI / Browser Settings path.
        val ui = manager.substringAfter("fun setUserAgent(profile: UserAgentProfile, customUA: String? = null)")
            .substringBefore("applyViewport()")
        assertTrue("UI UA switch must re-apply the full signal layer",
            ui.contains("BrowserSignalSetup.apply(webView, profile, customUA)"))

        // Agent set_user_agent path (still tab-only, still no silent fallback).
        val tool = manager.substringAfter("private suspend fun setUserAgent(profile: UserAgentProfile?, raw: String?)")
            .substringBefore("// -- User Navigation --")
        assertTrue("set_user_agent must re-apply the full signal layer",
            tool.contains("BrowserSignalSetup.apply(webView, newProfile, null)"))
        assertTrue("the result reports what the tab really sends",
            tool.contains("signal.summary()"))
        assertTrue("nothing persisted", !tool.contains("getSharedPreferences"))
    }

    @Test
    fun `the androidx webkit calls are feature-gated and cannot crash a tab`() {
        // Both APIs are provider features, not OS-level: a provider may report
        // unsupported, or report support and throw. Nothing may escape.
        assertTrue(setup.contains("WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)"))
        // [browser-p06-xrw-honest] The XRW allow-list API was removed in
        // WebView M142; calling it is at best a no-op and at worst an
        // UnsupportedOperationException, so the setup must not call it at all.
        assertFalse(setup.contains("setRequestedWithHeaderOriginAllowList"))
        assertFalse(setup.contains("REQUESTED_WITH_HEADER_ALLOW_LIST"))
        // [browser-p09-xrw-value] The value may be replaced (CUSTOM_REQUEST_HEADERS),
        // and when it is not, the report says the app id is visible.
        assertTrue(setup.contains("Feature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)"))
        assertTrue(setup.contains("addCustomHeader("))
        assertTrue(setup.contains("\"x-requested-with:sent-by-webview\""))
        // Every risky call site is inside runCatching.
        val webkitCalls = setup.lines().filter { it.contains("WebSettingsCompat.") && it.contains("(") }
        assertTrue("expected webkit call sites in the setup", webkitCalls.isNotEmpty())
        assertTrue("setup must never throw into the caller",
            setup.contains("runCatching"))
    }

    @Test
    fun `no fabricated Chrome UA survives anywhere in the browser sources`() {
        for (rel in listOf(
            "browser/BrowserUseManager.kt",
            "browser/BrowserTabPool.kt",
            "browser/BrowserAction.kt",
            "browser/BrowserUaPolicy.kt",
            "ui/browser/BrowserSettingsSheet.kt",
        )) {
            // Code only: the comments in these files deliberately quote the
            // removed string while explaining why it is gone.
            val code = ProductionSources.read(rel).lines()
                .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
                .joinToString("\n")
            assertFalse("$rel still claims a Pixel 8", code.contains("Pixel 8) AppleWebKit"))
            assertFalse("$rel still hardcodes Chrome/134", code.contains("Chrome/134.0.0.0"))
        }
        // The settings sheet must show what the tab really sends, derived from
        // the engine — not the enum's old fixed string.
        val sheet = ProductionSources.read("ui/browser/BrowserSettingsSheet.kt")
        assertTrue(sheet.contains("WebSettings.getDefaultUserAgent(context)"))
        assertTrue(sheet.contains("BrowserUaPolicy.plan(profile, customUA, engineUA)"))
    }

    @Test
    fun `the settings sheet never reads the engine UA synchronously on the first frame`() {
        val sheet = ProductionSources.read("ui/browser/BrowserSettingsSheet.kt")
        // Brace-counted extraction (indentation alone crosses into the next
        // lambda: single-line remember{} blocks close on their own line).
        fun lambdaAt(marker: String): List<String> {
            val out = mutableListOf<String>()
            var i = sheet.indexOf(marker)
            while (i >= 0) {
                var depth = 0
                var j = sheet.indexOf('{', i)
                val start = j
                while (j < sheet.length) {
                    if (sheet[j] == '{') depth++
                    if (sheet[j] == '}') { depth--; if (depth == 0) break }
                    j++
                }
                if (start in 0 until j) out += sheet.substring(start, j + 1)
                i = sheet.indexOf(marker, j + 1)
            }
            return out
        }
        val rememberBodies = lambdaAt("remember {")
        assertTrue("expected remember blocks in the sheet", rememberBodies.isNotEmpty())
        for (body in rememberBodies) {
            assertFalse("remember{} must not call the WebSettings UA getter", body.contains("WebSettings.getDefaultUserAgent"))
            assertFalse("remember{} must not construct a WebView", body.contains("WebView(ctx)") || body.contains("WebView(context)"))
        }
        // The deferred read exists, is main-thread bound, and cannot throw.
        val effects = lambdaAt("LaunchedEffect(Unit) {")
        assertTrue("expected a LaunchedEffect block", effects.isNotEmpty())
        val effect = effects.first { it.contains("WebSettings.getDefaultUserAgent") }
        assertTrue("read must be dispatched to the main thread", effect.contains("withContext(Dispatchers.Main)"))
        assertTrue("a provider failure must not take the sheet down", effect.contains("runCatching"))
        // And it must be skipped entirely when a live tab already knows the UA.
        assertTrue(effect, effect.contains("if (engineDefaultUA == null)"))
    }

    @Test
    fun `a live tab hands the settings sheet its already-read engine UA`() {
        // The value is captured ONCE, on the main thread, at tab creation — the
        // one point where the getter is guaranteed to be legal — and served from
        // the manager afterwards, so neither UI nor tool paths re-read it.
        val manager = ProductionSources.read("browser/BrowserUseManager.kt")
        assertTrue(manager.contains("engineUserAgent = configureWebView(webView, profile).engineUserAgent"))
        val prop = manager.substringAfter("var engineUserAgent: String? = null").substringBefore("private set")
        assertTrue("the cache must be read-only outside the class", prop.trim().isEmpty())
        // The pool builds tabs on the main thread; that is what makes the
        // capture above thread-legal.
        val pool = ProductionSources.read("browser/BrowserTabPool.kt")
        assertTrue(pool.contains("private suspend fun acquireTab("))
        assertTrue("createTab must stay reachable only from main-dispatched paths",
            pool.contains("): Tab? = withContext(Dispatchers.Main) {"))

        val sheet = ProductionSources.read("ui/browser/BrowserSettingsSheet.kt")
        assertTrue("the sheet prefers the cached live value",
            sheet.contains("tabPool.tabs.value.firstNotNullOfOrNull { it.manager.engineUserAgent }"))
    }

    @Test
    fun `the pure policy carries no Android types, and the android side is isolated`() {
        // BrowserUaPolicy must stay JVM-testable: if it ever imports android.*
        // the behaviour tests above stop being runnable without a device, and
        // the "shim" that compiles it locally would silently stand in for the
        // real framework. Guard the boundary instead of trusting convention.
        val policy = ProductionSources.read("browser/BrowserUaPolicy.kt")
        for (bad in listOf("import android.", "android.webkit", "android.content", "androidx.webkit")) {
            assertFalse("BrowserUaPolicy must not reference $bad", policy.contains(bad))
        }
        assertTrue("policy must have no imports at all", !policy.lines().any { it.trimStart().startsWith("import ") })
        // The single Android bridge is BrowserSignalSetup, and it is the only
        // place that may touch androidx.webkit.
        val setup = ProductionSources.read("browser/BrowserSignalSetup.kt")
        assertTrue(setup.contains("import androidx.webkit.WebSettingsCompat"))
        for (rel in listOf(
            "browser/BrowserUseManager.kt",
            "browser/BrowserTabPool.kt",
            "ui/browser/BrowserSettingsSheet.kt",
            "browser/BrowserAction.kt",
        )) {
            assertFalse("$rel must not call WebSettingsCompat directly",
                ProductionSources.read(rel).contains("WebSettingsCompat."))
        }
    }
}