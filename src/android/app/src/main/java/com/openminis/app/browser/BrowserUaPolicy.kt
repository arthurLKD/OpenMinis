package com.openminis.app.browser

/**
 * [T-browser-p02-ua-honesty] Where the agent tab's User-Agent comes from.
 *
 * The agent tab used to send a hardcoded, entirely fabricated UA —
 * `(Linux; Android 14; Pixel 8) … Chrome/134.0.0.0` — on every device,
 * regardless of the installed WebView's real engine version and regardless of
 * the fact that the engine is a WebView and not a standalone Chrome. That is
 * the dishonesty this policy removes:
 *
 *  - **mobile** is the installed WebView's OWN default UA, left verbatim
 *    (`userAgentString = null`). Real device model, real Android version, real
 *    engine version, and the `wv` / `Version/4.0` markers the engine puts
 *    there itself. Nothing is invented, so nothing has to be claimed: a site
 *    that fingerprints the client sees a WebView, which is what we are.
 *  - **desktop** is the same real engine version (AppleWebKit + Chrome tokens
 *    copied from the engine's UA), with the mobile markers dropped and the
 *    platform token replaced by the conventional desktop one. It is an
 *    explicit "desktop mode", the same class of transformation Chrome
 *    DevTools device emulation performs — it never claims to be a native
 *    Chrome build (the `wv` marker stays) and never invents hardware: no CPU,
 *    core, memory or model claim is made here or in UA-CH.
 *  - **custom** is whatever the user typed; we do not touch it.
 *
 * Everything here is pure Kotlin with no Android imports, so the decisions are
 * JVM-testable (BrowserUaHonestyTest). The Android plumbing lives in
 * [BrowserSignalSetup].
 */
object BrowserUaPolicy {

    /**
     * Platform token used by the desktop profile.
     *
     * `wv` is retained on purpose: it is the engine's own "this is a WebView"
     * marker. Dropping it would be the one dishonest move available here — the
     * result would read as a native desktop Chrome build.
     */
    const val DESKTOP_PLATFORM_TOKEN: String = "(X11; Linux x86_64; wv)"

    private val CHROME_TOKEN = Regex("""Chrome/([0-9]+(?:\.[0-9]+)*)""")
    private val WEBKIT_TOKEN = Regex("""AppleWebKit/([0-9]+(?:\.[0-9]+)*)""")

    /** Which UA a tab ended up sending, for honest reporting. */
    enum class UaSource(val label: String) {
        /** The installed WebView's own default, never overridden. */
        ENGINE_DEFAULT("webview-default"),

        /** Derived from the engine default: real versions, desktop platform. */
        ENGINE_DESKTOP("webview-desktop"),

        /** The user's Custom slot. */
        CUSTOM("custom"),

        /** Desktop was asked for but the engine UA was unreadable; default kept. */
        ENGINE_DEFAULT_FALLBACK("webview-default (desktop unavailable)"),
    }

    /**
     * What to do to `WebSettings.userAgentString`.
     *
     * [ua] == null means "put the engine's own default back" (Android clears an
     * override when `userAgentString` is set to null), which is both the mobile
     * answer and the honest fallback when the engine UA could not be read.
     */
    data class UaPlan(val ua: String?, val source: UaSource)

    /**
     * Decide the UA for [profile].
     *
     * @param customUa the user's Custom slot (only consulted for CUSTOM).
     * @param engineDefaultUa `WebSettings.getDefaultUserAgent(context)` — what
     *   this device's installed WebView reports by itself. Null when it could
     *   not be read.
     */
    fun plan(
        profile: UserAgentProfile,
        customUa: String? = null,
        engineDefaultUa: String? = null,
    ): UaPlan = when (profile) {
        // Verbatim. Writing null restores the engine default rather than a
        // copy of it, so the tab cannot drift from the string UA-CH and the
        // renderer derive from the same source.
        UserAgentProfile.MOBILE_CHROME -> UaPlan(null, UaSource.ENGINE_DEFAULT)

        UserAgentProfile.DESKTOP_CHROME -> {
            val engine = sanitize(engineDefaultUa)
            val derived = engine?.let { desktopFrom(it) }
            if (derived != null) UaPlan(derived, UaSource.ENGINE_DESKTOP)
            // Refusing to build a string out of guesses is the point: with no
            // engine UA there is no real version to reuse, and a fabricated
            // "Chrome/134" is exactly what this fix removes.
            else UaPlan(null, UaSource.ENGINE_DEFAULT_FALLBACK)
        }

        UserAgentProfile.CUSTOM -> {
            val custom = sanitize(customUa)
            if (custom != null) UaPlan(custom, UaSource.CUSTOM)
            else UaPlan(null, UaSource.ENGINE_DEFAULT)
        }
    }

    /** Convenience for callers/tests that only need the string ([UaPlan.ua]). */
    fun resolve(
        profile: UserAgentProfile,
        customUa: String? = null,
        engineDefaultUa: String? = null,
    ): String? = plan(profile, customUa, engineDefaultUa).ua

    /** The engine's full version ("134.0.6998.135"), or null when absent. */
    fun engineVersion(ua: String?): String? =
        ua?.let { CHROME_TOKEN.find(it)?.groupValues?.get(1) }

    /** The engine major version ("134") — the only version we ever advertise. */
    fun engineMajor(ua: String?): String? = engineVersion(ua)?.substringBefore('.')

    /**
     * Desktop-mode derivation: reuse the engine's real AppleWebKit and Chrome
     * versions, swap the platform token, drop the ` Mobile` marker, and keep
     * the engine's own `wv` marker.
     *
     * Returns null when the engine UA carries no AppleWebKit or Chrome token.
     */
    fun desktopFrom(engineUa: String): String? {
        val webkit = WEBKIT_TOKEN.find(engineUa)?.groupValues?.get(1) ?: return null
        val chrome = CHROME_TOKEN.find(engineUa)?.groupValues?.get(1) ?: return null
        return "Mozilla/5.0 $DESKTOP_PLATFORM_TOKEN " +
            "AppleWebKit/$webkit (KHTML, like Gecko) Chrome/$chrome Safari/537.36"
    }

    /**
     * The UA-CH `mobile` flag that matches [profile], or null when the profile
     * introduces no contradiction and the engine's own value must be kept.
     *
     * Only the desktop profile needs a correction: it sends a UA with no
     * ` Mobile` marker while the engine still advertises `mobile=true`. Mobile
     * and Custom are left exactly as the engine reports them; no brand,
     * platform, architecture, model or bitness value is ever synthesised, so a
     * client hint can never become a fabricated hardware claim.
     */
    fun metadataMobileFlag(profile: UserAgentProfile): Boolean? = when (profile) {
        UserAgentProfile.DESKTOP_CHROME -> false
        UserAgentProfile.MOBILE_CHROME, UserAgentProfile.CUSTOM -> null
    }

    /** What [BrowserSignalSetup] should do with UA-CH for one apply call. */
    data class MetadataPlan(
        /** True when the flag must be written (engine value differs). */
        val write: Boolean,
        /** The flag to write; ignored when [write] is false. */
        val mobile: Boolean,
        /**
         * True when a previous apply had corrected the flag and the engine's
         * own metadata must be restored verbatim.
         */
        val restore: Boolean,
    )

    /**
     * Decide the UA-CH action for [profile] given the engine's real flag
     * ([engineMobile]) and whether an earlier apply already corrected it
     * ([previouslyForced]).
     *
     * This is where the desktop→mobile switch stays honest: "keep the engine
     * value" (`metadataMobileFlag == null`) does NOT mean "do nothing" when a
     * correction is in force — it means restore, or the tab would send a
     * mobile UA next to `mobile=false`.
     */
    fun metadataPlan(
        profile: UserAgentProfile,
        engineMobile: Boolean?,
        previouslyForced: Boolean = false,
    ): MetadataPlan {
        val wanted = metadataMobileFlag(profile)
        return when {
            wanted != null -> MetadataPlan(write = engineMobile != wanted, mobile = wanted, restore = false)
            previouslyForced -> MetadataPlan(write = true, mobile = engineMobile ?: true, restore = true)
            else -> MetadataPlan(write = false, mobile = engineMobile ?: true, restore = false)
        }
    }

    /**
     * [browser-p06-xrw-honest] `X-Requested-With` cannot be removed on a
     * modern WebView, and this policy no longer pretends otherwise.
     *
     * [browser-p02-ua-honesty] originally emptied the `WebSettings` origin
     * allow-list so an agent tab would stop advertising the hosting app's
     * package id. That was correct when the API was feature-gated, but the
     * feature no longer exists:
     *
     * - Chromium removed the allow-list implementation in WebView **M142**
     *   (`4c9bfe9e`, 2025-09) *after cancelling* the deprecation experiment,
     *   so the header is again sent on every request by the network layer
     *   (`AwProxyingURLLoaderFactory::SetRequestedWithHeader`, untiled by
     *   `if (!request.headers.HasHeader(header))`);
     * - the AndroidX webkit library deprecated the API in **1.15.0** with the same
     *   wording, so `isFeatureSupported` returning false is the expected,
     *   correct answer on such providers — not a transient gap.
     *
     * Nothing supported replaces it: the header lands in CORS-exempt headers
     * after `shouldInterceptRequest` runs (so it can neither be observed nor
     * dropped there), `Profile#addCustomHeader` only overrides its *value*
     * and turns it into a normal (CORS-relevant) header, and
     * `HeaderInterceptor` needs WebView M158+. Re-implementing page loading
     * ourselves to strip one header would lose POST bodies, redirect hops and
     * the HTTP cache — a bad trade for a fingerprint.
     *
     * So the tab reports the truth ([BrowserSignalSetup.Report]) and the
     * Settings text says the header is sent. Same wording as iOS, which has
     * no such header at all.
     */
    fun requestedWithHeaderRemovable(): Boolean = false

    /** Collapse surrounding whitespace; reject empty and header-injecting input. */
    private fun sanitize(ua: String?): String? {
        val trimmed = ua?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it == '\n' || it == '\r' || it == '\u0000' }) return null
        return trimmed
    }

    /**
     * [browser-p09-xrw-value] The `X-Requested-With` value an agent tab should
     * send instead of the hosting app's package id, or null to leave the
     * platform's own behaviour alone.
     *
     * Why this exists: WebView's network layer only injects the package id
     * when the request does not already carry the header, and the header
     * itself can no longer be removed (M142 deleted the allow-list API — see
     * [requestedWithHeaderRemovable]). A custom header with origin rules takes
     * precedence, so the app identity never reaches the wire.
     *
     * Deliberately `XMLHttpRequest`, not a made-up token: that is the value
     * the header had for its entire documented life, so a server that still
     * reads it takes the branch it always did. Anything else — a fake bundle
     * id, an empty string, an invented browser name — would be a different
     * kind of dishonesty and could change how legacy servers answer.
     *
     * Returns null for a custom UA profile that already names its own client:
     * a user who typed an UA is not asking the tool to also rewrite
     * `X-Requested-With`, and the tab has to keep saying what it really sends.
     */
    fun requestedWithValue(profile: UserAgentProfile, customUa: String?): String? = when {
        profile == UserAgentProfile.CUSTOM && !customUa.isNullOrBlank() -> null
        else -> "XMLHttpRequest"
    }

    /**
     * "https://example.com" for a URL, or null when it has no usable origin.
     * Custom-header rules are origins, not URL patterns; a `data:`/`blob:` or
     * opaque document has no origin a request can match.
     */
    fun originOf(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching { java.net.URI(raw) }
            .getOrNull()
            ?.takeIf { it.scheme.equals("http", true) || it.scheme.equals("https", true) }
            ?.takeIf { !it.host.isNullOrBlank() }
            ?.let { "${it.scheme}://${it.host}${if (it.port > 0) ":${it.port}" else ""}" }
    }
}