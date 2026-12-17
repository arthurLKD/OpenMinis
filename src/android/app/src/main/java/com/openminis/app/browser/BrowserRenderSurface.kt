package com.openminis.app.browser

import android.app.Activity
import android.app.Application
import android.app.Presentation
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * [P03-android-browser-surface] A PRIVATE off-screen render surface a pool
 * WebView is attached to *while an agent action drives it*, so Chromium
 * actually composites frames for a tab no human is looking at.
 *
 * The bug: `requestAnimationFrame` is served by the compositor's frame clock,
 * and a WebView that is in no window never gets a visible-window signal, so
 * its animations, CSS transitions and rAF-driven timers are frozen. A page
 * that gates progress on `requestAnimationFrame` (or on a "wait N seconds"
 * challenge button, which is usually driven by one) therefore never advances
 * under automation: `wait_for_dom_stable` times out and the agent sees a stuck
 * page. Faking `document.visibilityState`, `window.focus` or an alpha-0 view
 * does not help — the page *reads* visible either way, but there is still no
 * compositor drawing it, so no frame clock and no animation work happens.
 *
 * What this does instead: for the length of an action (plus a small grace),
 * the WebView is parented into a [Presentation] window on a PRIVATE
 * [VirtualDisplay] whose output goes to an [ImageReader] that is drained and
 * discarded. That is the same primitive [HeadlessRenderHost] uses to obtain a
 * GPU-composited screenshot, and it needs no permission:
 *  - no `SYSTEM_ALERT_WINDOW`, no overlay, no Shizuku, nothing on the
 *    physical screen: the display is created with OWN_CONTENT_ONLY, so only
 *    this app can put content on it and the user never sees it;
 *  - the Presentation window is NOT_FOCUSABLE and NOT_TOUCHABLE, so a focused
 *    `<input>` in the page can never raise the phone's IME or take keys;
 *  - the app's foreground activity is untouched (no Activity is started, no
 *    window is moved) and `vdisplay`'s off-screen display is not used.
 *
 * Deliberately NOT a fake: the WebView really is attached to a window the
 * system composites, so `document.visibilityState` becomes `visible` for a
 * real reason. The page's own visibility/focus/rAF answers are never patched.
 *
 * Cost control (decided by [BrowserSurfacePolicy], enforced here):
 *  - bound only while an action runs, released [BrowserSurfacePolicy.GRACE_MS]
 *    after it returns and forcibly at [BrowserSurfacePolicy.MAX_BINDING_MS];
 *  - one surface per process (single [binding] slot) — a second tab's action
 *    keeps the old headless behaviour instead of doubling the cost;
 *  - frames are *drained* from the ImageReader so the producer never stalls,
 *    and never converted to a Bitmap: the pixels are thrown away, the point is
 *    the frame clock;
 *  - a 30 Hz pacer only invalidates the view when the page has gone quiet for
 *    a frame interval, so a page already animating itself is not double-driven;
 *  - released on app background, on memory-pressure trim, whenever a human
 *    host shows the tab, on takeover, on tab close/teardown and on any failure.
 *
 * Relationship to screenshots: [HeadlessRenderHost.capture] returns null for
 * an attached WebView (it must never take the sheet's view). An agent snapshot
 * taken mid-action would therefore silently lose the GPU path, and the host
 * would try to re-parent a view we hold. [withholdForCapture] releases the
 * surface first, and the screenshot path calls it before the host; the next
 * action re-binds. Captured pixels are unchanged.
 *
 * Fail closed: if the private display cannot be created (some ROMs forbid
 * virtual displays for an app, or a display limit is hit) this records the
 * reason, releases everything, stops trying after
 * [BrowserSurfacePolicy.MAX_FAILURES] and reports through [status] and the
 * log. It never pretends to have worked.
 */
internal object BrowserRenderSurface {
    private const val TAG = "BrowserRenderSurface"

    /** Buffers in the reader: enough to keep the queue moving, and bounds memory. */
    private const val MAX_IMAGES = 2

    /** One attached surface. Every field is main-thread only. */
    private class Binding(
        val tabId: Int,
        val webView: WebView,
        val width: Int,
        val height: Int,
        val startedAt: Long,
    ) {
        var reader: ImageReader? = null
        var display: VirtualDisplay? = null
        var presentation: Presentation? = null
        var container: FrameLayout? = null
        var frameCount = 0L
        var lastFrameAt = 0L
        var visualStateConfirmed = false
        var pacerPosted = false

        /**
         * Remaining lifetime for this binding. At most MAX_BINDING_MS across
         * consecutive actions; each action extends it only after charging time
         * already spent while active, and a pause (grace) is not an action.
         */
        var activeBudgetMs = BrowserSurfacePolicy.MAX_BINDING_MS
        var actionStartedAt: Long? = null
    }

    /** Everything a caller, a log reader or a diagnostics row needs to know. */
    data class Status(
        /** Tab currently holding the surface, or null. */
        val tabId: Int? = null,
        /** True while a WebView is attached to the private display. */
        val attached: Boolean = false,
        /** Size the surface was built at, physical px. */
        val widthPx: Int = 0,
        val heightPx: Int = 0,
        /** Frames drained from the reader since the current binding was made. */
        val frames: Long = 0,
        /** `postVisualStateCallback` came back: the page has content on this surface. */
        val contentConfirmed: Boolean = false,
        /** Why it stopped last, or null when it never was bound. */
        val lastStop: BrowserSurfacePolicy.Stop? = null,
        /** One-line reason behind [lastStop]. */
        val lastReason: String? = null,
        /** Build failures so far this process. */
        val failures: Int = 0,
        /** Non-null once the path was given up for this process. */
        val disabled: String? = null,
    ) {
        fun line(): String = if (disabled != null) {
            "surface: unsupported — $disabled"
        } else {
            BrowserSurfacePolicy.statusLine(attached, lastStop, lastReason, failures)
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var binding: Binding? = null
    private var lastStop: BrowserSurfacePolicy.Stop? = null
    private var lastReason: String? = null
    private var failures = 0
    private var visualStateRequest = 0L

    /**
     * Thread-safe snapshot, republished on every state change so [status] can
     * be read from any dispatcher (a log line, a diagnostics screen, the
     * timeout message the model reads) without hopping to main.
     */
    @Volatile
    private var snapshot = Status()

    /** Non-null once the private-display path has been given up for this process. */
    @Volatile
    var disabled: String? = null
        private set

    // ── App lifecycle  ──────────────────────────────────────────────────────
    // Tracked here rather than read from MinisApp so the surface also works for
    // a pool built against a plain Context, and so a background transition
    // releases at once instead of waiting for the next action.

    private var appRef: Application? = null
    private var startedActivities = 0
    private var lifecycleInstalled = false

    private val appForeground: Boolean get() = startedActivities > 0

    private val graceTask = Runnable {
        val b = binding ?: return@Runnable
        release(b, BrowserSurfacePolicy.Stop.IDLE, "grace expired")
    }

    private val pacerTask = object : Runnable {
        override fun run() {
            val b = binding ?: return
            b.pacerPosted = false
            val now = SystemClock.elapsedRealtime()
            // Only nudge a page that has stopped producing frames by itself: an
            // invalidate on an animating page is main-thread work for nothing.
            if (BrowserSurfacePolicy.shouldPace(now, b.lastFrameAt) &&
                b.webView.parent === b.container
            ) {
                b.webView.invalidate()
            }
            postPacer(b)
        }
    }

    private fun postPacer(b: Binding) {
        if (b.pacerPosted || binding !== b) return
        b.pacerPosted = true
        main.postDelayed(pacerTask, BrowserSurfacePolicy.FRAME_INTERVAL_MS)
    }

    private fun installLifecycle(app: Application, appForegroundNow: Boolean = true) {
        if (lifecycleInstalled && appRef === app) return
        appRef = app
        lifecycleInstalled = true
        // Seeded from the caller's view of the app (MinisApp.isAppForeground,
        // a started/stopped Activity count), because install() runs from a
        // pool's init — which can be after the first Activity started, so the
        // callbacks below may never see a matching onActivityStarted. Assuming
        // foreground keeps the first bind of a session working; assuming
        // background would silently disable the whole path.
        startedActivities = if (appForegroundNow) 1 else 0
        try {
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                override fun onActivityStarted(activity: Activity) {
                    startedActivities++
                }

                override fun onActivityStopped(activity: Activity) {
                    startedActivities = (startedActivities - 1).coerceAtLeast(0)
                    if (startedActivities == 0) {
                        // Nothing on screen can show this surface, and a
                        // background app has no business keeping a private
                        // display drawing: hard release, not the grace path.
                        abandon(BrowserSurfacePolicy.Stop.APP_BACKGROUND, "app went to background")
                    }
                }

                override fun onActivityResumed(activity: Activity) {}
                override fun onActivityPaused(activity: Activity) {}
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {}
            })
            app.registerComponentCallbacks(object : ComponentCallbacks2 {
                override fun onConfigurationChanged(newConfig: Configuration) {}
                override fun onLowMemory() {
                    abandonBlocking(BrowserSurfacePolicy.Stop.FAILED, "system low memory")
                }

                override fun onTrimMemory(level: Int) {
                    if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
                        abandonBlocking(BrowserSurfacePolicy.Stop.FAILED, "trim memory level $level")
                    }
                }
            })
            Log.i(TAG, "app lifecycle hooks installed")
        } catch (t: Throwable) {
            // Not fatal: the per-action decisions still keep the surface bounded.
            Log.w(TAG, "could not install app lifecycle hooks: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Start tracking app foreground/background from the Application, so a bind
     * is only ever attempted while an Activity is started. Call once per
     * process (a pool's `init` does). Safe to call again with the same app.
     */
    fun install(context: Context, appForegroundNow: Boolean = true) {
        val app = context.applicationContext as? Application ?: return
        post { installLifecycle(app, appForegroundNow) }
    }

    // ── Public API  ─────────────────────────────────────────────────────────

    /**
     * Called around an agent action on [tabId]. Binds the private surface when
     * [BrowserSurfacePolicy] allows it, keeps an existing binding, or releases
     * for a stop condition. Returns true when the WebView is attached to our
     * surface afterwards.
     *
     * [actionRunning] is true both before and after the action's own work —
     * the pool calls this with `false` only when it wants the surface folded
     * while the tab is still held (e.g. before a capture).
     */
    suspend fun begin(
        tabId: Int,
        webView: WebView,
        widthPx: Int,
        heightPx: Int,
        actionRunning: Boolean,
        userVisible: Boolean,
        takeover: Boolean,
    ): Boolean = withContext(Dispatchers.Main) {
        val b = binding
        val mine = b != null && b.tabId == tabId && b.webView === webView
        val input = BrowserSurfacePolicy.Input(
            actionRunning = actionRunning,
            inGrace = mine,
            userVisible = userVisible,
            appForeground = appForeground,
            takeover = takeover,
            tabGone = false,
            attachedElsewhere = webView.parent != null && webView.parent !== b?.container,
            alreadyBound = mine,
            boundForMs = if (mine && b != null) {
                val now = SystemClock.elapsedRealtime()
                val carried = BrowserSurfacePolicy.MAX_BINDING_MS - b.activeBudgetMs
                carried + (now - (b.actionStartedAt?.takeIf { actionRunning } ?: now)).coerceAtLeast(0L)
            } else null,
            slotBusy = binding != null && !mine,
            // The one fold that actually has to happen is the screenshot; it
            // goes through withholdForCapture, which releases before the host
            // runs, so this flag stays false here on purpose.
            captureRunning = false,
            hostDisabled = disabled != null,
            failures = failures,
            widthPx = widthPx,
            heightPx = heightPx,
        )
        when (val d = BrowserSurfacePolicy.decide(input)) {
            is BrowserSurfacePolicy.Decision.Bind -> {
                binding?.let { release(it, BrowserSurfacePolicy.Stop.BUSY, "slot taken by tab $tabId") }
                attach(tabId, webView, widthPx, heightPx)
            }

            is BrowserSurfacePolicy.Decision.Keep -> {
                main.removeCallbacks(graceTask)
                if (actionRunning && b != null) {
                    val now = SystemClock.elapsedRealtime()
                    val carry = BrowserSurfacePolicy.MAX_BINDING_MS - b.activeBudgetMs
                    val elapsed = (now - b.startedAt).coerceAtLeast(carry).coerceAtMost(BrowserSurfacePolicy.MAX_BINDING_MS)
                    b.activeBudgetMs = (BrowserSurfacePolicy.MAX_BINDING_MS - elapsed).coerceAtLeast(0L)
                    b.actionStartedAt = now
                    main.postDelayed(graceTask, b.activeBudgetMs)
                }
                touchWebView(webView)
                true
            }

            is BrowserSurfacePolicy.Decision.Release -> {
                release(b!!, d.stop, d.reason)
                false
            }

            is BrowserSurfacePolicy.Decision.Idle -> {
                if (d.reason.isNotBlank() && d.reason != "idle") note(d.reason)
                false
            }
        }
    }

    /**
     * The action on [tabId] returned: keep the surface for the grace window.
     * Non-suspending and main-safe on purpose: the pool calls it from a
     * `finally` that also runs on cancellation, where a suspend hop would
     * throw out of the cleanup.
     */
    fun end(tabId: Int) = post {
        val b = binding ?: return@post
        if (b.tabId != tabId) return@post
        val now = SystemClock.elapsedRealtime()
        b.actionStartedAt?.let { started ->
            b.activeBudgetMs = (b.activeBudgetMs - (now - started).coerceAtLeast(0L)).coerceAtLeast(0L)
        }
        b.actionStartedAt = null
        main.removeCallbacks(graceTask)
        main.postDelayed(graceTask, BrowserSurfacePolicy.GRACE_MS)
        publish()
        Log.i(TAG, "grace armed ${BrowserSurfacePolicy.GRACE_MS}ms for tab $tabId (frames=${b.frameCount})")
    }

    /** Release now, for a reason the policy names. Safe when nothing is bound. */
    fun abandon(stop: BrowserSurfacePolicy.Stop, reason: String) = post {
        binding?.let { release(it, stop, reason) }
    }

    /**
     * Release if [webView] is the one attached. Used by every path that learns
     * a human is about to show this tab (the browser sheet's `BrowserWebView`
     * mount, a new watcher) so the agent can never hold a WebView a person is
     * looking at — the mutual-exclusion requirement, enforced at the moment
     * the UI takes it rather than at the next action.
     */
    fun abandonForWebView(webView: WebView, stop: BrowserSurfacePolicy.Stop, reason: String) = post {
        val b = binding ?: return@post
        if (b.webView !== webView) return@post
        release(b, stop, reason)
    }

    /** Release now if [tabId] holds the surface (tab close / eviction / rebuild). */
    fun abandonTab(tabId: Int, stop: BrowserSurfacePolicy.Stop, reason: String) = post {
        val b = binding ?: return@post
        if (b.tabId != tabId) return@post
        release(b, stop, reason)
    }

    /**
     * Release if [webView] is the one attached, so a GPU screenshot gets the
     * un-parented WebView [HeadlessRenderHost] requires. Suspend because the
     * capture runs right after and must not race the release; returns true
     * when something was released (the next action re-binds).
     */
    suspend fun withholdForCapture(webView: WebView): Boolean = withContext(Dispatchers.Main) {
        val b = binding ?: return@withContext false
        if (b.webView !== webView) return@withContext false
        release(b, BrowserSurfacePolicy.Stop.CAPTURE, "screenshot needs the WebView")
        true
    }

    /** Thread-safe snapshot; never blocks and never touches a View. */
    fun status(): Status = snapshot

    /** One readable line for logs and diagnostics. */
    fun statusLine(): String = snapshot.line()

    // ── Internals (main thread)  ────────────────────────────────────────────

    /**
     * Run [block] on the main thread, asynchronously when off it. Every public
     * entry point uses this: the surface never touches a View off main and the
     * caller is never blocked (an action's own thread has real work to do).
     */
    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun publish() {
        val b = binding
        snapshot = Status(
            tabId = b?.tabId,
            attached = b != null && b.webView.parent === b.container,
            widthPx = b?.width ?: 0,
            heightPx = b?.height ?: 0,
            frames = b?.frameCount ?: 0L,
            contentConfirmed = b?.visualStateConfirmed ?: false,
            lastStop = lastStop,
            lastReason = lastReason,
            failures = failures,
            disabled = disabled,
        )
    }

    private fun attach(tabId: Int, webView: WebView, widthPx: Int, heightPx: Int): Boolean {
        if (disabled != null) return false
        if (webView.parent != null || webView.isAttachedToWindow) {
            note("WebView already parented; not taking it")
            return false
        }
        if (!BrowserSurfacePolicy.sizeIsSane(widthPx, heightPx)) {
            note("surface size ${widthPx}x$heightPx out of range")
            return false
        }
        val app = webView.context.applicationContext as? Application
        if (app == null) {
            note("no Application context for a presentation window")
            return false
        }
        installLifecycle(app)

        var reader: ImageReader? = null
        var display: VirtualDisplay? = null
        var presentation: Presentation? = null
        var container: FrameLayout? = null
        try {
            val dm = app.getSystemService(DisplayManager::class.java)
                ?: return fail("no DisplayManager")
            reader = ImageReader.newInstance(widthPx, heightPx, PixelFormat.RGBA_8888, MAX_IMAGES)
            val b = Binding(tabId, webView, widthPx, heightPx, SystemClock.elapsedRealtime())
            // Drain and discard: an ImageReader nobody reads stops receiving
            // once its queue is full, which would freeze the very compositor
            // this exists to keep running. Nothing is ever turned into a Bitmap.
            reader.setOnImageAvailableListener({ rr ->
                val img = runCatching { rr.acquireLatestImage() }.getOrNull()
                    ?: return@setOnImageAvailableListener
                img.close()
                b.frameCount++
                b.lastFrameAt = SystemClock.elapsedRealtime()
            }, main)

            // OWN_CONTENT_ONLY: a private display only this app can put content
            // on. No PUBLIC flag, no permission, invisible to the user.
            display = dm.createVirtualDisplay(
                "minis-browser-surface-$tabId",
                widthPx,
                heightPx,
                app.resources.displayMetrics.densityDpi,
                reader.surface,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
            ) ?: return fail("createVirtualDisplay returned null")

            presentation = Presentation(app, display.display)
            presentation.window?.apply {
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                )
                setBackgroundDrawable(ColorDrawable(Color.WHITE))
            }
            container = FrameLayout(presentation.context)
            presentation.setContentView(container)
            presentation.show()

            b.reader = reader
            b.display = display
            b.presentation = presentation
            b.container = container
            binding = b
            failures = 0

            container.addView(webView, FrameLayout.LayoutParams(widthPx, heightPx))
            touchWebView(webView)
            // Prove it really renders rather than trusting onResume(): a
            // composited frame from the reader plus a visual-state callback are
            // the two signals that this works, and both are logged.
            requestVisualState(webView, b)
            main.removeCallbacks(graceTask)
            main.postDelayed(graceTask, BrowserSurfacePolicy.MAX_BINDING_MS)
            postPacer(b)
            lastStop = null
            lastReason = null
            publish()
            Log.i(
                TAG,
                "attached tab $tabId ${widthPx}x$heightPx dpi=${app.resources.displayMetrics.densityDpi} " +
                    "foreground=$appForeground",
            )
            return true
        } catch (t: Throwable) {
            runCatching { (webView.parent as? FrameLayout)?.removeView(webView) }
            runCatching { presentation?.dismiss() }
            runCatching { display?.release() }
            runCatching { reader?.close() }
            return fail("surface setup failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * WebView lifecycle for a freshly attached view: nothing in the app pauses
     * a pool tab today, but `onResume()` + `resumeTimers()` is the documented
     * pair that makes an attached WebView run its timers and animations, and
     * calling it explicitly means a tab that was paused somewhere still
     * animates. Deliberately no `onPause()` on release — that would change the
     * behaviour of every other code path that reads the tab afterwards.
     */
    private fun touchWebView(webView: WebView) {
        runCatching {
            webView.onResume()
            webView.resumeTimers()
        }
    }

    private fun requestVisualState(webView: WebView, b: Binding) {
        val id = ++visualStateRequest
        runCatching {
            webView.postVisualStateCallback(
                id,
                object : WebView.VisualStateCallback() {
                    override fun onComplete(requestId: Long) {
                        if (requestId != id || binding !== b) return
                        b.visualStateConfirmed = true
                        publish()
                        Log.i(TAG, "visual state confirmed on tab ${b.tabId} after ${b.frameCount} frame(s)")
                    }
                },
            )
        }
    }

    private fun release(b: Binding, stop: BrowserSurfacePolicy.Stop, reason: String) {
        if (binding !== b) return
        main.removeCallbacks(graceTask)
        main.removeCallbacks(pacerTask)
        b.pacerPosted = false
        val frames = b.frameCount
        val confirmed = b.visualStateConfirmed
        runCatching { b.container?.removeView(b.webView) }
        runCatching { b.container?.removeAllViews() }
        runCatching { b.presentation?.dismiss() }
        runCatching { b.display?.release() }
        runCatching { b.reader?.close() }
        b.presentation = null
        b.display = null
        b.reader = null
        b.container = null
        binding = null
        lastStop = stop
        lastReason = reason
        publish()
        Log.i(
            TAG,
            "released tab ${b.tabId} ${b.width}x${b.height} (${stop.name.lowercase()}: $reason) " +
                "held=${SystemClock.elapsedRealtime() - b.startedAt}ms frames=$frames " +
                "contentConfirmed=$confirmed",
        )
    }

    /** Component callbacks arrive on main already; a direct call is correct there. */
    private fun abandonBlocking(stop: BrowserSurfacePolicy.Stop, reason: String) {
        val b = binding ?: return
        release(b, stop, reason)
    }

    private fun fail(reason: String): Boolean {
        failures++
        lastStop = BrowserSurfacePolicy.Stop.FAILED
        lastReason = reason
        Log.w(TAG, "surface unavailable: $reason (failure $failures/${BrowserSurfacePolicy.MAX_FAILURES})")
        if (failures >= BrowserSurfacePolicy.MAX_FAILURES) {
            disabled = reason
            Log.w(TAG, "private render surface disabled for this process: $reason")
        }
        // Fail closed: nothing stays attached.
        binding?.let { release(it, BrowserSurfacePolicy.Stop.FAILED, reason) }
        publish()
        return false
    }

    private fun note(reason: String) {
        lastReason = reason
        if (binding == null && lastStop == null) lastStop = BrowserSurfacePolicy.Stop.UNSUPPORTED
        publish()
        Log.i(TAG, "surface not bound: $reason")
    }
}