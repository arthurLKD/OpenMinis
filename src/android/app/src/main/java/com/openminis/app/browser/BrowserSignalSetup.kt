package com.openminis.app.browser

import android.util.Log
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.webkit.CustomHeader
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.WeakHashMap

/**
 * [T-browser-p02-ua-honesty] The Android half of the agent-tab honesty fix:
 * applies [BrowserUaPolicy]'s decisions to a real WebView, and switches off the
 * two engine behaviours that make an embedded WebView announce itself as
 * something other than what it is.
 *
 * Everything here is best-effort and non-fatal by construction: every
 * androidx.webkit call sits behind a `WebViewFeature.isFeatureSupported` check
 * AND inside `runCatching`, because the feature list depends on the installed
 * WebView provider, not on the OS version, and a provider that reports support
 * and then throws (or requires a newer provider) must never take a browser tab
 * down. Each skipped step is recorded in the returned [Report] rather than
 * hidden — the point of the fix is that the caller can see what the tab really
 * is.
 *
 * Kept out of [BrowserUseManager] so the policy decisions stay JVM-testable
 * (BrowserUaHonestyTest) and this stays the only file that touches
 * androidx.webkit.
 */
object BrowserSignalSetup {

    private const val TAG = "BrowserSignal"

    /** What [apply] did, per concern, so callers can report honestly. */
    data class Report(
        /** Which UA the tab is sending now. */
        val uaSource: BrowserUaPolicy.UaSource,
        /** The UA string in force (the engine default for [BrowserUaPolicy.UaSource.ENGINE_DEFAULT]). */
        val userAgent: String?,
        /**
         * [browser-p06-xrw-honest] [browser-p09-xrw-value] True when the app's
         * package id was replaced in `X-Requested-With` by a custom header, so
         * the tab no longer announces the hosting app. The header itself is
         * still sent — it cannot be removed on M142+ — so this is "value
         * replaced", not "suppressed".
         */
        val requestedWithReplaced: Boolean,
        /** True when UA-CH client hints were re-aligned with the profile. */
        val metadataAligned: Boolean,
        /** Machine-readable reasons for anything that could not be applied. */
        val notes: List<String> = emptyList(),
        /**
         * [T-browser-p02-ua-honesty] The engine's own default UA as read during
         * this apply, or null when it could not be read.
         *
         * Carried out so a caller can cache it once (BrowserUseManager.
         * engineUserAgent) instead of every consumer — including UI — calling
         * `WebSettings.getDefaultUserAgent` itself. That getter can initialise
         * the WebView provider and is flagged UiThread; this value was read on
         * the main thread inside [apply], which every caller already dispatches
         * onto.
         */
        val engineUserAgent: String? = null,
    ) {
        /** One line for a tool result / settings subtitle. */
        fun summary(): String = buildString {
            append("UA ").append(uaSource.label)
            append(", X-Requested-With ").append(
                if (requestedWithReplaced) {
                    "on, app id replaced (cannot be removed on M142+)"
                } else {
                    "on, app id visible (cannot be removed on M142+)"
                },
            )
            append(", UA-CH ").append(if (metadataAligned) "aligned" else "engine default")
        }
    }

    /**
     * [browser-p11-xrw-upfront] Register the `X-Requested-With` replacement for
     * the origin a navigation is **about to** load.
     *
     * Custom-header rules apply to requests initiated after the call, so the
     * rule has to exist before `loadUrl` — not after the load commits. Doing it
     * on commit left the very first request to every new origin carrying the
     * app's package id, which is precisely the request that leaks it.
     *
     * Registers the target origin **and keeps a rule for the current document's
     * origin**: a same-origin push that never commits (blocked, cancelled,
     * sandboxed) must not silently lose the protection the current page had.
     *
     * @param currentUrl the document the tab is on right now (may be null).
     * @param targetUrl the URL about to be loaded.
     * @return true when at least one rule was registered.
     */
    fun applyRequestedWithForTarget(
        webView: WebView,
        profile: UserAgentProfile,
        currentUrl: String?,
        targetUrl: String?,
    ): Boolean {
        val value = BrowserUaPolicy.requestedWithValue(profile, null) ?: return false
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)) return false
        val origins = listOfNotNull(
            BrowserUaPolicy.originOf(targetUrl),
            BrowserUaPolicy.originOf(currentUrl),
        ).distinct()
        if (origins.isEmpty()) return false
        var registered = false
        for (origin in origins) {
            val ok = runCatching {
                WebViewCompat.getProfile(webView).addCustomHeader(
                    CustomHeader("X-Requested-With", value, setOf(origin)),
                )
                true
            }.onFailure {
                Log.w(TAG, "addCustomHeader for $origin failed: ${it.message}")
            }.getOrDefault(false)
            registered = registered || ok
        }
        return registered
    }

    /**
     * [browser-p09-xrw-value] Re-register the replacement for the document that
     * has just committed. Cheap and idempotent: it covers the case where a tab
     * was created (or reused) with a URL already in place, and keeps the rule
     * for a document that a `pushState`/redirect landed on.
     *
     * Deliberately does not touch the UA string or UA-CH: those are correct
     * already and re-writing them on every commit would make the tab flicker
     * its identity mid-load.
     *
     * @return true when the replacement was registered for this origin.
     */
    fun applyRequestedWithForCurrentPage(webView: WebView, profile: UserAgentProfile): Boolean {
        val value = BrowserUaPolicy.requestedWithValue(profile, null) ?: return false
        if (!webView.hasDocumentUrl()) return false
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)) return false
        val origin = BrowserUaPolicy.originOf(webView.url) ?: return false
        return runCatching {
            WebViewCompat.getProfile(webView).addCustomHeader(
                CustomHeader("X-Requested-With", value, setOf(origin)),
            )
            true
        }.onFailure {
            Log.w(TAG, "addCustomHeader on commit failed: ${it.message}")
        }.getOrDefault(false)
    }

    private fun WebView.hasDocumentUrl(): Boolean =
        runCatching { !url.isNullOrBlank() }.getOrDefault(false)

    /**
     * The engine's untouched default UA for this device, or null when the
     * provider could not be reached. Read from the static API rather than
     * `settings.userAgentString`, so it keeps returning the true default after
     * this tab has overridden it.
     */
    fun engineDefaultUa(webView: WebView): String? = runCatching {
        WebSettings.getDefaultUserAgent(webView.context)
    }.onFailure {
        Log.w(TAG, "getDefaultUserAgent failed: ${it.javaClass.simpleName}")
    }.getOrNull()

    /**
     * Apply UA + `X-Requested-With` + UA-CH for [profile]. Called from
     * [BrowserUseManager.configureWebView] (tab creation — pool tab,
     * window.open tab, rebuild alike) and from every `set_user_agent` /
     * Browser-Settings UA apply, so a UA switch can never leave the signal
     * layer half-configured.
     */
    fun apply(
        webView: WebView,
        profile: UserAgentProfile,
        customUa: String? = null,
        /**
         * [browser-p09-xrw-value] The document URL the tab is on, used to scope
         * the `X-Requested-With` replacement to that origin. A lambda because
         * `WebView.url` may only be read on the UI thread and this is called
         * from the main thread anyway; defaulting to null keeps every existing
         * caller source-compatible (no origin -> no replacement, header stays
         * as the engine sends it).
         */
        currentUrl: () -> String? = { null },
    ): Report {
        val engineUa = engineDefaultUa(webView)
        val plan = BrowserUaPolicy.plan(profile, customUa, engineUa)
        val notes = mutableListOf<String>()

        // ── 1. UA string ────────────────────────────────────────────────────
        runCatching {
            webView.settings.userAgentString = plan.ua
        }.onFailure {
            notes += "ua:${it.javaClass.simpleName}"
            Log.w(TAG, "setUserAgentString failed: ${it.message}")
        }

        // ── 2. X-Requested-With ─────────────────────────────────────────────
        // [browser-p06-xrw-honest] [browser-p09-xrw-value] WebView attaches
        // `X-Requested-With: <app package id>` to every page request in the
        // network layer, and the allow-list that used to suppress it was
        // deleted in WebView M142 (see
        // BrowserUaPolicy.requestedWithHeaderRemovable). The header cannot be
        // removed — but it can be *replaced*: the injector only fires when the
        // request does not already carry the name, so a custom header wins.
        // The replacement value is the header's own documented value, so the
        // app id stops leaking without inventing a new identity for the tab.
        var requestedWithReplaced = false
        val requestedWithValue = BrowserUaPolicy.requestedWithValue(profile, customUa)
        if (requestedWithValue != null && WebViewFeature.isFeatureSupported(WebViewFeature.CUSTOM_REQUEST_HEADERS)) {
            // A tab is configured before it has a document, so the first call
            // has no origin to scope to. That is not a dead end: the caller
            // re-applies on commit (see BrowserUseManager.onPageCommitVisible),
            // and this call reports honestly in the meantime.
            val origin = BrowserUaPolicy.originOf(currentUrl())
            if (origin != null) {
                requestedWithReplaced = runCatching {
                    WebViewCompat.getProfile(webView).addCustomHeader(
                        CustomHeader("X-Requested-With", requestedWithValue, setOf(origin)),
                    )
                    true
                }.onFailure {
                    notes += "x-requested-with:${it.javaClass.simpleName}"
                    Log.w(TAG, "addCustomHeader failed: ${it.message}")
                }.getOrDefault(false)
            } else {
                notes += "x-requested-with:no-origin"
            }
        } else if (requestedWithValue == null) {
            notes += "x-requested-with:kept-for-custom-ua"
        } else {
            notes += "x-requested-with:custom-headers-unsupported"
        }
        if (!requestedWithReplaced) notes += "x-requested-with:sent-by-webview"

        // ── 3. UA-CH client hints ───────────────────────────────────────────
        // Only the `mobile` flag is ever touched (see
        // BrowserUaPolicy.metadataMobileFlag): brand list, platform, version,
        // architecture, model and bitness stay whatever the engine reports
        // about this real device. Nothing is fabricated.
        //
        // `null` means "keep the engine's own value" — and when a previous desktop
        // apply corrected it, that means putting the engine value BACK.
        // Otherwise a desktop→mobile switch would leave the tab sending a
        // mobile UA next to `mobile=false`, i.e. the exact contradiction this
        // fix exists to remove. The decision itself is pure
        // (BrowserUaPolicy.metadataPlan) and unit-tested on the JVM.
        var aligned = runCatching { applyMetadata(webView.settings, profile) }
            .onFailure {
                notes += "ua-ch:${it.javaClass.simpleName}"
                Log.w(TAG, "UA-CH apply failed: ${it.message}")
            }
            .getOrDefault(false)
        if (!aligned) notes += "ua-ch:unsupported"

        val report = Report(
            uaSource = plan.source,
            userAgent = plan.ua ?: engineUa,
            requestedWithReplaced = requestedWithReplaced,
            metadataAligned = aligned,
            notes = notes,
            engineUserAgent = engineUa,
        )
        Log.i(TAG, "apply profile=${profile.value} profileSource=${plan.source.label} notes=$notes")
        return report
    }

    /**
     * The engine's own metadata, remembered per WebSettings so a desktop→mobile
     * switch can restore the real values instead of leaving the `mobile=false`
     * correction behind. Weak keys: a destroyed tab's settings are collectable.
     */
    private val originalMetadata = WeakHashMap<WebSettings, UserAgentMetadata>()

    private fun applyMetadata(settings: WebSettings, profile: UserAgentProfile): Boolean {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) return false
        val engine = originalMetadata[settings]
            ?: runCatching { WebSettingsCompat.getUserAgentMetadata(settings) }.getOrNull()
                ?.also { originalMetadata[settings] = it }
            ?: return false
        val currentlyMobile = engineMetadataMobileNow(settings)
        val plan = BrowserUaPolicy.metadataPlan(
            profile,
            engineMobile = engine.isMobile,
            // "A correction is in force" == the live flag differs from the
            // engine's captured one. If the live value cannot be read, assume
            // a correction may be in force: restoring the engine object is
            // idempotent, and leaving a stale `mobile=false` behind would not
            // be.
            previouslyForced = currentlyMobile?.let { it != engine.isMobile } ?: true,
        )
        return when {
            plan.restore -> {
                // Put the captured engine object back verbatim, so every other
                // hint (brands, platform, model, bitness) is the engine's own
                // values again and not a copy carrying our edit.
                runCatching { WebSettingsCompat.setUserAgentMetadata(settings, engine) }
                true
            }
            plan.write -> {
                WebSettingsCompat.setUserAgentMetadata(
                    settings,
                    UserAgentMetadata.Builder(engine).setMobile(plan.mobile).build(),
                )
                true
            }
            else -> true
        }
    }

    /**
     * The `mobile` flag currently in force. Equal to the captured engine value
     * unless a previous apply wrote a correction — which is exactly the
     * `previouslyForced` signal [BrowserUaPolicy.metadataPlan] needs.
     */
    private fun engineMetadataMobileNow(settings: WebSettings): Boolean? = runCatching {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) null
        else WebSettingsCompat.getUserAgentMetadata(settings)?.isMobile
    }.getOrNull()

    /** Test seam: drop [originalMetadata] so a JVM test cannot leak state. */
    fun clearMetadataCacheForTest() = originalMetadata.clear()
}