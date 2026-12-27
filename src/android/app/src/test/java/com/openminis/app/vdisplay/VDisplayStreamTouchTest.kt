package com.openminis.app.vdisplay

import android.view.MotionEvent
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [T-vdisplay-stream-touch] Contract of the streamed single-finger gesture.
 *
 * Direct-touch mode used to feel sluggish: the expanded floating preview
 * polled at 4 fps and only dispatched a whole `swipe` when the finger lifted,
 * so the virtual display saw nothing while a person dragged. Now the preview
 * sends one pointer event per Compose callback through `injectTouch` and the
 * frame cadence rises to 30 fps while the finger is down.
 *
 * The core runs in a Shizuku UserService process that cannot be instantiated
 * off-device, so (like [CoreVDisplayContractTest]) the wiring is pinned
 * against source text, and the pure validation rules are exercised directly.
 */
class VDisplayStreamTouchTest {

    private fun source(path: String): String {
        val f = File(path)
        assertTrue("missing ${f.absolutePath}", f.exists())
        return f.readText()
    }

    /** Code with comment lines removed: prose must not satisfy an assertion. */
    private fun code(text: String): String = text.lineSequence()
        .filterNot {
            val t = it.trimStart()
            t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
        }
        .joinToString("\n")

    private val aidl by lazy { source("src/main/aidl/com/openminis/app/vdisplay/IVirtualDisplayService.aidl") }
    private val inputOps by lazy { code(source("src/main/java/com/openminis/app/vdisplay/VDisplayInputOps.kt")) }
    private val userService by lazy { code(source("src/main/java/com/openminis/app/vdisplay/VDisplayUserService.kt")) }
    private val manager by lazy { code(source("src/main/java/com/openminis/app/vdisplay/VirtualDisplayManager.kt")) }
    private val frameSink by lazy { code(source("src/main/java/com/openminis/app/vdisplay/FrameSink.kt")) }
    private val card by lazy { code(source("src/main/java/com/openminis/app/ui/vdisplay/VDisplayFloatingCard.kt")) }
    private val controller by lazy {
        code(source("src/main/java/com/openminis/app/ui/vdisplay/VDisplayFloatingOverlayController.kt"))
    }

    // ── the wire ──────────────────────────────────────────────────────────

    @Test
    fun `injectTouch is its own AIDL method and the service revision moved`() {
        assertTrue(
            "the streamed pointer event must be on the binder",
            aidl.contains("boolean injectTouch(int displayId, int action, long downTime, long eventTime"),
        )
        assertTrue(aidl.contains("= 20;"))
        assertTrue(userService.contains("override fun injectTouch("))
        assertTrue(
            "method surface changed: a stale UserService must be refused",
            userService.contains("const val SERVICE_VERSION = 3") &&
                manager.contains("EXPECTED_SERVICE_VERSION = 3"),
        )
    }

    // ── validation rules (pure) ───────────────────────────────────────────

    @Test
    fun `a well formed pointer event is accepted`() {
        assertNull(VDisplayTouch.refusal(MotionEvent.ACTION_DOWN, intArrayOf(0), floatArrayOf(10f), floatArrayOf(20f)))
        assertNull(VDisplayTouch.refusal(MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(10f), floatArrayOf(20f)))
        assertNull(VDisplayTouch.refusal(MotionEvent.ACTION_UP, intArrayOf(0), floatArrayOf(10f), floatArrayOf(20f)))
        assertNull(VDisplayTouch.refusal(MotionEvent.ACTION_CANCEL, intArrayOf(0), floatArrayOf(10f), floatArrayOf(20f)))
        val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        assertNull(
            VDisplayTouch.refusal(pointerDown, intArrayOf(0, 1), floatArrayOf(1f, 2f), floatArrayOf(3f, 4f)),
        )
    }

    @Test
    fun `a packet the system would misread is refused`() {
        // DOWN / UP carry exactly one pointer.
        assertNotNull(VDisplayTouch.refusal(MotionEvent.ACTION_DOWN, intArrayOf(0, 1), floatArrayOf(1f, 2f), floatArrayOf(1f, 2f)))
        // Unknown action or stray bits outside the action / index masks.
        assertNotNull(VDisplayTouch.refusal(99, intArrayOf(0), floatArrayOf(1f), floatArrayOf(1f)))
        assertNotNull(VDisplayTouch.refusal(MotionEvent.ACTION_DOWN or 0x1000, intArrayOf(0), floatArrayOf(1f), floatArrayOf(1f)))
        // MOVE must not carry a pointer index.
        assertNotNull(
            VDisplayTouch.refusal(
                MotionEvent.ACTION_MOVE or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                intArrayOf(0), floatArrayOf(1f), floatArrayOf(1f),
            ),
        )
        // Ids: unique, in 0..31. Arrays: equal length, 1..10.
        assertNotNull(VDisplayTouch.refusal(MotionEvent.ACTION_MOVE, intArrayOf(1, 1), floatArrayOf(1f, 2f), floatArrayOf(1f, 2f)))
        assertNotNull(VDisplayTouch.refusal(MotionEvent.ACTION_MOVE, intArrayOf(40), floatArrayOf(1f), floatArrayOf(1f)))
        assertNotNull(VDisplayTouch.refusal(MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(1f), floatArrayOf()))
        assertNotNull(VDisplayTouch.refusal(MotionEvent.ACTION_MOVE, IntArray(11) { it }, FloatArray(11), FloatArray(11)))
        // Coordinates must be finite.
        assertNotNull(VDisplayTouch.refusal(MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(Float.NaN), floatArrayOf(1f)))
        assertNotNull(VDisplayTouch.refusal(MotionEvent.ACTION_MOVE, intArrayOf(0), floatArrayOf(1f), floatArrayOf(Float.POSITIVE_INFINITY)))
    }

    // ── the server side ───────────────────────────────────────────────────

    @Test
    fun `the server refuses a DOWN outside the display and clamps a dragging finger`() {
        val block = inputOps.substringAfter("internal fun VDisplayShellServer.injectTouchEventChecked(")
            .substringBefore("internal fun VDisplayShellServer.injectKeyChecked(")
        assertTrue("must only ever target OUR display", block.contains("ownDisplay(displayId)"))
        assertTrue("DOWN outside the logical bounds is refused", block.contains("refused touch DOWN outside"))
        assertTrue("MOVE / UP are clamped to the edge", block.contains(".coerceIn(0f, (bounds.first - 1).toFloat())"))
        assertTrue("the lift must be processed before returning", block.contains("waitForFinish = masked == MotionEvent.ACTION_UP"))
        assertTrue("no shell `input` fallback for touches", !block.contains("exec("))
    }

    // ── the client side ───────────────────────────────────────────────────

    @Test
    fun `the client streams one pointer event per call, never a whole stroke`() {
        assertTrue(manager.contains("fun touchDown(x: Float, y: Float): Result"))
        assertTrue(manager.contains("fun touchMove(x: Float, y: Float): Result"))
        assertTrue(manager.contains("fun touchUp(x: Float, y: Float): Result"))
        assertTrue(manager.contains("fun touchCancel(x: Float, y: Float): Result"))
        assertTrue(manager.contains("svc.injectTouch(id, action, downTime, eventTime"))
        // One gesture shares its downTime; the next gesture starts fresh.
        assertTrue(manager.contains("streamTouchDownAt = now"))
        assertTrue(manager.contains("streamTouchDownAt = 0L"))
    }

    @Test
    fun `the floating card sends down move up as they happen`() {
        assertTrue(card.contains("actions.onTouchDown("))
        assertTrue(card.contains("actions.onTouchMove("))
        assertTrue(card.contains("actions.onTouchUp("))
        assertTrue(card.contains("actions.onTouchCancel("))
        assertFalse("a lifted finger no longer needs a whole-swipe call", card.contains("actions.onSwipe("))
        assertTrue("move events are throttled, not dropped to one per lift", card.contains("TOUCH_MOVE_MIN_GAP_MS"))
        assertTrue(controller.contains("VirtualDisplayManager.touchDown(x, y)"))
        assertTrue(controller.contains("VirtualDisplayManager.touchMove(x, y)"))
        assertTrue(controller.contains("VirtualDisplayManager.touchUp(x, y)"))
        assertTrue(controller.contains("VirtualDisplayManager.touchCancel(x, y)"))
    }

    @Test
    fun `pointer events are serialized so an UP cannot overtake its MOVE`() {
        assertTrue(controller.contains("touchLane = Dispatchers.IO.limitedParallelism(1)"))
        assertTrue(controller.contains("scope.launch(touchLane)"))
    }

    @Test
    fun `direct touch raises the preview cadence to 30 fps and restores it`() {
        assertTrue(controller.contains("FRAME_POLL_TOUCH_MS = 33L"))
        assertTrue(controller.contains("expanded && directTouch -> FRAME_POLL_TOUCH_MS"))
        assertTrue(controller.contains("VirtualDisplayManager.setInteractiveFrames(expanded && directTouch)"))
        assertTrue(controller.contains("VirtualDisplayManager.setInteractiveFrames(false)"))
        assertTrue(frameSink.contains("INTERACTIVE_FRAME_INTERVAL_MS = 33L"))
        assertTrue(frameSink.contains("fun setInteractive(on: Boolean)"))
        assertTrue(frameSink.contains("frameIntervalMs()"))
        assertTrue(manager.contains("fun setInteractiveFrames(on: Boolean)"))
    }
}
