package com.openminis.app.vdisplay

import android.view.Display
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Per-display wake and "is the main screen on" without a device.
 * The power service is a stand-in looked up by signature; nothing here calls a display-less wake.
 */
class VDisplayWakeLogicTest {

    /** Android 16 IPowerManager: per-display wake, plus the display-less one that must stay unused. */
    class Power16 {
        val calls = mutableListOf<List<Any?>>()
        val globalCalls = mutableListOf<Long>()
        fun wakeUp(time: Long, reason: Int, details: String?, opPackageName: String?) {
            globalCalls += time
        }
        fun wakeUpWithDisplayId(time: Long, reason: Int, details: String?, opPackageName: String?, displayId: Int) {
            calls += listOf(time, reason, details, opPackageName, displayId)
        }
    }

    /** Android 13–15: display-less wake only. */
    class Power15 {
        val globalCalls = mutableListOf<Long>()
        fun wakeUp(time: Long, reason: Int, details: String?, opPackageName: String?) {
            globalCalls += time
        }
    }

    /** Vendor reordered the arguments. That signature is not ours. */
    class PowerVendor {
        var calls = 0
        fun wakeUpWithDisplayId(displayId: Int, time: Long, reason: Int, details: String?, opPackageName: String?) {
            calls += 1
        }
    }

    class Broken {
        fun wakeUpWithDisplayId(time: Long, reason: Int, details: String?, opPackageName: String?, displayId: Int): Unit =
            throw SecurityException("no DEVICE_POWER")
    }

    @Test
    fun wakesOnlyTheGivenDisplayInArgumentOrder() {
        val power = Power16()
        val method = DisplayWake.method(Power16::class.java)
        assertTrue(method != null)
        assertTrue(DisplayWake.wake(power, method, "com.android.shell", 42L, 7))
        assertTrue(DisplayWake.wake(power, method, "com.android.shell", 43L, Display.DEFAULT_DISPLAY))
        assertEquals(
            listOf(
                listOf<Any?>(42L, 2, "openminis:wake", "com.android.shell", 7),
                listOf<Any?>(43L, DisplayWake.WAKE_REASON_APPLICATION, "openminis:wake", "com.android.shell", 0),
            ),
            power.calls,
        )
        assertTrue(power.globalCalls.isEmpty())
    }

    @Test
    fun missingOrReorderedMethodNeverFallsBack() {
        assertNull(DisplayWake.method(Power15::class.java))
        assertNull(DisplayWake.method(PowerVendor::class.java))
        val old = Power15()
        assertFalse(DisplayWake.wake(old, DisplayWake.method(Power15::class.java), "com.android.shell", 1L, 7))
        assertTrue(old.globalCalls.isEmpty())
        assertFalse(DisplayWake.wake(null, DisplayWake.method(Power16::class.java), "com.android.shell", 1L, 7))
        val vendor = PowerVendor()
        assertFalse(DisplayWake.wake(vendor, DisplayWake.method(PowerVendor::class.java), "com.android.shell", 1L, 7))
        assertEquals(0, vendor.calls)
    }

    @Test
    fun failedCallReturnsFalse() {
        assertFalse(DisplayWake.wake(Broken(), DisplayWake.method(Broken::class.java), "com.android.shell", 1L, 7))
    }

    @Test
    fun mainDisplayOffWinsOverAnotherAwakeGroup() {
        for (state in listOf(Display.STATE_OFF, Display.STATE_DOZE, Display.STATE_DOZE_SUSPEND)) {
            assertFalse("state $state", mainDisplayIsOn(state) { true })
        }
    }

    @Test
    fun mainDisplayOnStatesCountAsOn() {
        for (state in listOf(Display.STATE_ON, Display.STATE_VR, Display.STATE_ON_SUSPEND)) {
            assertTrue("state $state", mainDisplayIsOn(state) { false })
        }
    }

    @Test
    fun unreadableStateFallsBackToInteractive() {
        for (state in listOf(null, Display.STATE_UNKNOWN, 99)) {
            assertTrue(mainDisplayIsOn(state) { true })
            assertFalse(mainDisplayIsOn(state) { false })
        }
    }

    @Test
    fun interactiveIsOnlyReadWhenTheStateIsUnknown() {
        var reads = 0
        val probe = { reads += 1; false }
        mainDisplayIsOn(Display.STATE_ON, probe)
        mainDisplayIsOn(Display.STATE_OFF, probe)
        mainDisplayIsOn(Display.STATE_VR, probe)
        mainDisplayIsOn(Display.STATE_ON_SUSPEND, probe)
        mainDisplayIsOn(Display.STATE_DOZE, probe)
        mainDisplayIsOn(Display.STATE_DOZE_SUSPEND, probe)
        assertEquals(0, reads)
        assertFalse(mainDisplayIsOn(null, probe))
        assertEquals(1, reads)
    }

    private class Timer {
        private val tasks = mutableListOf<Runnable>()
        var live = 0
            private set

        fun repeat(r: Runnable): () -> Unit {
            tasks += r
            live += 1
            return {
                tasks.remove(r)
                live -= 1
            }
        }

        fun tick() {
            tasks.toList().forEach { it.run() }
        }
    }

    private class Wakes(var mainOn: Boolean = false, val available: Boolean = true) {
        var clock = 1_000L
        val woke = mutableListOf<Int>()
        val paused = mutableListOf<Long>()

        fun awake(timer: Timer) = DisplayAwake(
            poke = { true },
            repeat = timer::repeat,
            wake = { id -> if (available) { woke += id; true } else false },
            mainOn = { mainOn },
            now = { clock },
            pause = { ms -> paused += ms; clock += ms },
        )
    }

    @Test
    fun beforeUseWakesOnlyOurDisplayWhileTheMainScreenIsOff() {
        val timer = Timer()
        val wakes = Wakes(mainOn = false)
        val awake = wakes.awake(timer)
        awake.start(5)
        timer.tick()
        assertEquals(listOf(5), wakes.woke)
        wakes.woke.clear()
        awake.beforeUse(0)
        awake.beforeUse(9)
        assertTrue(wakes.woke.isEmpty())
        awake.beforeUse(5)
        assertTrue(wakes.woke.isEmpty())
    }

    @Test
    fun firstUseAfterTheMainScreenTurnsOffWakesAndWaitsOnce() {
        val timer = Timer()
        val wakes = Wakes(mainOn = true)
        val awake = wakes.awake(timer)
        awake.start(5)
        awake.beforeUse(5)
        assertTrue(wakes.woke.isEmpty())
        wakes.mainOn = false
        awake.beforeUse(5)
        assertEquals(listOf(5), wakes.woke)
        assertEquals(listOf(DisplayAwake.SETTLE_MS), wakes.paused)
        awake.beforeUse(5)
        assertEquals(listOf(5), wakes.woke)
        assertEquals(1, wakes.paused.size)
        wakes.mainOn = true
        awake.beforeUse(5)
        wakes.mainOn = false
        awake.beforeUse(5)
        assertEquals(listOf(5, 5), wakes.woke)
        assertEquals(2, wakes.paused.size)
    }

    @Test
    fun keepAliveTickWakesTheGroupAndBeforeUseWaitsTheRemainder() {
        val timer = Timer()
        val wakes = Wakes(mainOn = true)
        val awake = wakes.awake(timer)
        awake.start(5)
        timer.tick()
        assertTrue(wakes.woke.isEmpty())
        wakes.mainOn = false
        timer.tick()
        assertEquals(listOf(5), wakes.woke)
        wakes.clock += 100
        awake.beforeUse(5)
        assertEquals(listOf(DisplayAwake.SETTLE_MS - 100), wakes.paused)
        assertEquals(listOf(5), wakes.woke)
    }

    @Test
    fun withoutPerDisplayWakeNothingElseHappens() {
        val timer = Timer()
        val wakes = Wakes(mainOn = false, available = false)
        val awake = wakes.awake(timer)
        awake.start(5)
        timer.tick()
        awake.beforeUse(5)
        assertTrue(wakes.paused.isEmpty())
        assertTrue(wakes.woke.isEmpty())
        assertEquals(1, timer.live)
    }

    @Test
    fun stopAndStopAllForgetTheWake() {
        val timer = Timer()
        val wakes = Wakes(mainOn = false)
        val awake = wakes.awake(timer)
        awake.start(5)
        awake.start(6)
        timer.tick()
        assertEquals(listOf(5, 6), wakes.woke)
        awake.stop(5)
        assertEquals(1, timer.live)
        wakes.woke.clear()
        awake.beforeUse(5)
        assertTrue(wakes.woke.isEmpty())
        awake.stopAll()
        assertEquals(0, timer.live)
        awake.beforeUse(6)
        assertTrue(wakes.woke.isEmpty())
    }

    @Test
    fun pokeFailureStopsKeepAlive() {
        val timer = Timer()
        var pokes = 0
        val woke = mutableListOf<Int>()
        val awake = DisplayAwake(
            poke = { pokes += 1; false },
            repeat = timer::repeat,
            wake = { woke += it; true },
            mainOn = { false },
            now = { 0L },
            pause = {},
        )
        awake.start(5)
        timer.tick()
        assertEquals(listOf(5), woke)
        assertEquals(1, pokes)
        assertEquals(0, timer.live)
        woke.clear()
        awake.beforeUse(5)
        assertTrue(woke.isEmpty())
    }

    @Test
    fun defaultsKeepTheOldPokeOnlyBehaviour() {
        val timer = Timer()
        var pokes = 0
        val awake = DisplayAwake(poke = { pokes += 1; true }, repeat = timer::repeat)
        awake.start(4)
        timer.tick()
        awake.beforeUse(4)
        assertEquals(1, pokes)
        assertEquals(1, timer.live)
    }

    @Test
    fun onlyAnOwnGroupOutsideTheDefaultGroupIsKeptAwake() {
        val own = 1 shl 11
        assertTrue(DisplayAwake.needed(own or 1, own, groupId = 3))
        assertTrue(DisplayAwake.needed(own, own, groupId = null))
        assertFalse(DisplayAwake.needed(own, own, groupId = 0))
        assertFalse(DisplayAwake.needed(0, own, groupId = 3))
    }
}
