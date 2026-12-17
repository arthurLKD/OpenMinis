package com.openminis.app.browser

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [P03-android-browser-surface] Source-level guards for the private render
 * surface: the properties that make it safe are all "an absent line", which
 * neither a unit test of [BrowserSurfacePolicy] nor a device pass can catch if
 * a later refactor drops them.
 *
 * A behaviour test would need a real private display and a real Chromium
 * renderer (see docs/android/browser-render-surface.md for the device
 * procedure); what is pinned here is that the code keeps doing the safe thing
 * in the places a reviewer would have to re-derive.
 */
class HeadlessSurfaceWiringTest {

    /**
     * Proof of "this code never does X" has to look at CODE: the doc comments
     * in these files deliberately name the very things they avoid (overlay
     * permissions, alpha-0 tricks, JS visibility patching), so a raw `contains`
     * would fail on the explanation rather than the behaviour.
     */
    private fun code(text: String): String = text
        .replace(Regex("""(?s)/\*.*?\*/"""), "")
        .lineSequence()
        .joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0 && line.substring(0, i).count { it == '"' } % 2 == 0) line.substring(0, i) else line
        }

    private val surfaceSrc = File("src/main/java/com/openminis/app/browser/BrowserRenderSurface.kt").readText()
    private val surface = code(surfaceSrc)
    private val managerSrc = File("src/main/java/com/openminis/app/browser/BrowserUseManager.kt").readText()
    private val managerCode = code(managerSrc)

    private val policy = File("src/main/java/com/openminis/app/browser/BrowserSurfacePolicy.kt").readText()
    private val manager = managerSrc
    private val pool = File("src/main/java/com/openminis/app/browser/BrowserTabPool.kt").readText()
    private val host = File("src/main/java/com/openminis/app/browser/HeadlessRenderHost.kt").readText()



    @Test
    fun `the surface is a private virtual display, not an overlay`() {
        assertTrue(surface.contains("DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY"))
        assertFalse("a PUBLIC display would be visible to the user", surface.contains("VIRTUAL_DISPLAY_FLAG_PUBLIC"))
        assertFalse("no overlay permission", surface.contains("SYSTEM_ALERT_WINDOW"))
        assertFalse("no overlay window type", surface.contains("TYPE_APPLICATION_OVERLAY"))
        assertFalse("no Shizuku / privileged path", surface.contains("shizuku") || surface.contains("Shizuku"))
        assertFalse("never the vdisplay feature", surface.contains("VDisplay") || surface.contains("VirtualDisplayManager"))
        // Nothing may reach the physical screen.
        assertTrue("window on the private display only", surface.contains("Presentation(app, display.display)"))
        assertFalse(surface.contains("getDefaultDisplay"))
    }

    @Test
    fun `the IME can never be raised and the physical screen never takes keys`() {
        assertTrue(surface.contains("FLAG_NOT_FOCUSABLE"))
        assertTrue(surface.contains("FLAG_NOT_TOUCHABLE"))
    }



    @Test
    fun `frames and content are verified, not assumed`() {
        // A drained ImageReader means the compositor really produced frames;
        // an unread reader would stall the producer it is meant to feed.
        assertTrue(surface.contains("ImageReader.newInstance"))
        assertTrue(surface.contains("acquireLatestImage"))
        assertTrue(surface.contains("img.close()"))
        assertTrue("frames are counted for the status line", surface.contains("b.frameCount++"))
        assertTrue("visual state proves the page has content", surface.contains("postVisualStateCallback"))
        assertTrue("WebView lifecycle on attach", surface.contains("webView.onResume()"))
        assertTrue(surface.contains("webView.resumeTimers()"))
        // Never patched in the page: the surface works by actually rendering.
        assertFalse(surface.contains("visibilityState"))
        assertFalse(surface.contains("hasFocus ="))
        assertFalse(surface.contains("requestAnimationFrame("))
        assertFalse(managerCode.contains("visibilityState ="))
        // And no alpha-0 trick anywhere on this path.
        assertFalse(surface.contains(".alpha = 0f"))
        assertFalse(surface.contains("setAlpha(0"))
    }

    @Test
    fun `the pixels are thrown away - only the frame clock is wanted`() {
        assertFalse("no Bitmap on this path", surface.contains("Bitmap.Compress") || surface.contains("createBitmap"))
        assertFalse(surface.contains("toBitmap("))
    }



    @Test
    fun `the binding expires on a timer instead of living forever`() {
        assertTrue(policy.contains("const val GRACE_MS = 3_000L"))
        assertTrue(policy.contains("const val MAX_BINDING_MS = 20_000L"))
        assertTrue(surface.contains("main.postDelayed(graceTask, BrowserSurfacePolicy.GRACE_MS)"))
        assertTrue(surface.contains("main.postDelayed(graceTask, BrowserSurfacePolicy.MAX_BINDING_MS)"))
        assertTrue(surface.contains("main.removeCallbacks(graceTask)"))
    }

    @Test
    fun `one surface per process, capped size and capped frame rate`() {
        assertTrue("single binding slot", surface.contains("private var binding: Binding? = null"))
        assertTrue(policy.contains("const val MAX_EDGE_PX = 4096"))
        assertTrue(policy.contains("const val FRAME_RATE_HZ = 30"))
        assertTrue(surface.contains("shouldPace"))
    }

    @Test
    fun `every teardown edge releases the surface`() {
        // App background, memory pressure, tab close, takeover, user watching.
        assertTrue(surface.contains("Stop.APP_BACKGROUND"))
        assertTrue(surface.contains("TRIM_MEMORY_RUNNING_LOW"))
        assertTrue(pool.contains("BrowserRenderSurface.abandonForWebView("))
        assertTrue(pool.contains("Stop.TAKEOVER"))
        assertTrue(manager.contains("releaseRenderSurface(\"a human host is showing this tab\")"))
        // A destroyed WebView must not stay parented.
        assertTrue(pool.contains("Stop.TAB_GONE"))
    }

    @Test
    fun `the surface and a GPU screenshot cannot fight over the WebView`() {
        // The capture folds the surface first, which is what keeps the GPU path.
        assertTrue(manager.contains("BrowserRenderSurface.withholdForCapture(webView)"))
        assertTrue(surface.contains("Stop.CAPTURE, \"screenshot needs the WebView\""))
        assertTrue("screenshots do not bind", manager.contains("input.action != BrowserAction.SCREENSHOT"))
        // The existing screenshot host still refuses an attached WebView.
        assertTrue(host.contains("if (webView.parent != null || webView.isAttachedToWindow) return null"))
    }



    @Test
    fun `a private surface never counts as a human watching`() {
        // The surface must not touch the watcher counter, or the headless media
        // script would lift its mute and a tab nobody can see could play audio.
        assertTrue(manager.contains("val isUserWatching: Boolean get() = watchers > 0"))
        assertTrue(
            "the watcher is still the only path to 'watched'",
            manager.contains("fun addWatcher() {\n        watchers++"),
        )
        // watchers is only ever incremented by addWatcher and decremented by
        // removeWatcher: the surface path must not touch it.
        assertEquals(
            "no other writer to the watcher counter",
            2,
            Regex("""watchers\s*(\+\+|--|-=|\+=)""").findAll(managerCode).count(),
        )
        assertTrue(
            "mediaPlaybackRequiresUserGesture stays on",
            manager.contains("mediaPlaybackRequiresUserGesture = true"),
        )
        // The surface reports the user-watching decision to the policy instead.
        assertTrue(manager.contains("userVisible = isUserWatching"))
        assertTrue(manager.contains("if (isUserWatching) {"))
    }

    @Test
    fun `a refusal is reported to the model instead of looking like success`() {
        assertTrue(manager.contains("BrowserSurfacePolicy.actionNote("))
        assertTrue(policy.contains("may not advance"))
        assertTrue(surface.contains("surface: unsupported"))
        assertTrue("fail closed after repeated failures", surface.contains("disabled = reason"))
    }

    @Test
    fun `a viewport change and a takeover both let go of the surface`() {
        // The surface's FrameLayout would force its own size back on the next
        // layout pass, so set_viewport must release before re-measuring.
        assertTrue(manager.contains("BrowserSurfacePolicy.Stop.VIEWPORT"))
        assertTrue(pool.contains("setSurfaceTakeover(true)"))
        assertTrue(pool.contains("setSurfaceTakeover(false)"))
        // The pool tells the surface whether the app is really in front.
        assertTrue(pool.contains("appForegroundNow ="))
    }

    @Test
    fun `bind happens around the action, not for its whole lifetime`() {
        val executeIdx = manager.indexOf("if (input.action != BrowserAction.SCREENSHOT) beginRenderSurface()")
        val actionIdx = manager.indexOf("val r = executeAction(input)", executeIdx)
        val endIdx = manager.indexOf("endRenderSurface()", actionIdx)
        assertTrue("bind precedes the action", executeIdx in 1 until actionIdx)
        assertTrue("release follows it in a finally", endIdx > actionIdx)
        assertTrue(
            "the release is in a finally so cancellation cannot leave it attached",
            manager.substring(actionIdx, endIdx).contains("} finally {"),
        )
    }
}