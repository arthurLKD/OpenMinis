package com.openminis.app.vdisplay

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Source contract for the two Mika P0 ports: short-frame padding, and waking
 * an own-group virtual display without lighting the main screen.
 * Comments are stripped so prose cannot satisfy an assertion.
 */
class VDisplayMikaP0ContractTest {

    private fun src(relative: String): String {
        val file = File("src/main/java/com/openminis/app/vdisplay/$relative")
        assertTrue("missing ${file.absolutePath}", file.exists())
        return file.readText()
    }

    private fun code(text: String): String = text.lineSequence()
        .filterNot { line ->
            val t = line.trimStart()
            t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")
        }
        .joinToString("\n")

    private val frame: String by lazy { code(src("FrameSink.kt")) }
    private val server: String by lazy { code(src("VDisplayShellServer.kt")) }
    private val wake: String by lazy { code(src("DisplayWake.kt")) }
    private val input: String by lazy { code(src("VDisplayInputOps.kt")) }
    private val tasks: String by lazy { code(src("VDisplayTaskOps.kt")) }

    @Test
    fun `frame copy pads a short plane instead of copying the raw buffer`() {
        assertFalse(frame.contains("copyPixelsFromBuffer(plane.buffer"))
        assertTrue(frame.contains("src.remaining() < needed"))
        assertTrue(frame.contains("scratch"))
        assertTrue(frame.contains("ByteBuffer"))
        assertTrue(frame.contains("allocateDirect"))
        assertTrue(frame.contains("fun stridedFramePadBytes(byteCount: Int, remaining: Int): Int"))
        assertTrue(frame.contains("if (remaining < byteCount) byteCount else 0"))
        assertTrue(frame.contains("scratch?.takeIf { it.capacity() == needed } ?: ByteBuffer.allocateDirect(needed)"))
        val process = frame.substringAfter("private fun processLatest()").substringBefore("private companion object")
        val copyAt = process.indexOf("copyStridedFrame(")
        val hasAt = process.indexOf("hasFrame = true")
        val atAt = process.indexOf("frameAtMs =")
        assertTrue(copyAt >= 0 && hasAt > copyAt && atAt > hasAt)
        val failure = process.substringAfter("frame copy failed").substringBefore("finally")
        assertFalse(failure.contains("hasFrame"))
        assertFalse(failure.contains("frameAtMs"))
        assertTrue(frame.contains("const val FRAME_INTERVAL_MS = 100L"))
    }

    @Test
    fun `per-display wake is found by the five argument signature`() {
        assertTrue(wake.contains("\"wakeUpWithDisplayId\""))
        assertTrue(wake.contains("const val WAKE_REASON_APPLICATION = 2"))
        assertTrue(wake.contains("\"openminis:wake\""))
        val signature = wake.substringAfter("SIGNATURE = arrayOf<Class<*>>(").substringBefore(")")
        val types = Regex("(Long|Int|String)::class").findAll(signature).map { it.groupValues[1] }.toList()
        assertEquals(listOf("Long", "Int", "String", "String", "Int"), types)
        assertTrue(
            wake.contains("method.invoke(power, now, WAKE_REASON_APPLICATION, DETAILS, opPackageName, displayId)"),
        )
        assertTrue(wake.contains("if (power == null || method == null) return false"))
    }

    @Test
    fun `vdisplay sources never call the display-less wakeUp`() {
        val dir = File("src/main/java/com/openminis/app/vdisplay")
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".kt") }!!.sortedBy { it.name }
        assertTrue(files.isNotEmpty())
        for (file in files) {
            assertFalse("${file.name} must not call wakeUp(", code(file.readText()).contains("wakeUp("))
        }
    }

    @Test
    fun `main screen on reads the default display and interactive is only the fallback`() {
        val main = server.substringAfter("fun mainScreenOn()").substringBefore("fun mainScreenInteractiveFallback")
        assertTrue(main.contains("displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.state"))
        assertFalse(main.contains("isInteractive"))
        val fallback = server.substringAfter("fun mainScreenInteractiveFallback()").substringBefore("internal val awake")
        assertTrue(fallback.contains("isInteractive"))
        val decision = server.substringAfter("fun mainDisplayIsOn(").substringBefore("internal class DisplayAwake")
        assertTrue(decision.contains("Display.STATE_ON"))
        assertTrue(decision.contains("Display.STATE_OFF"))
        assertTrue(decision.contains("else -> interactive()"))
    }

    @Test
    fun `display awake settles a sleeping group and the server wires it`() {
        assertTrue(server.contains("const val SETTLE_MS = 500L"))
        assertTrue(server.contains("fun beforeUse(displayId: Int)"))
        assertTrue(server.contains("private val mainOn: () -> Boolean = { true }"))
        assertTrue(server.contains("private val woken = HashMap<Int, Long>()"))
        assertTrue(server.contains("private const val DEFAULT_DISPLAY = 0"))
        assertTrue(server.contains("if (!mainOn()) wakeGroup(displayId) else synchronized(running) { woken.clear() }"))
        assertTrue(server.contains("woken.remove(displayId)"))
        assertTrue(server.contains("woken.clear()"))
        assertTrue(server.contains("wake = ::wakeOwnDisplay"))
        assertTrue(server.contains("mainOn = ::mainScreenOn"))
        assertTrue(server.contains("now = SystemClock::uptimeMillis"))
        assertTrue(server.contains("pause = SystemClock::sleep"))
        assertTrue(server.contains("displayId > Display.DEFAULT_DISPLAY && ownDisplay(displayId)"))
        assertTrue(server.contains("context.opPackageName"))
        assertTrue(server.contains("internal val awake"))
    }

    @Test
    fun `beforeUse runs only at inject and launch after the display id is checked`() {
        val inject = input.substringAfter("fun VDisplayShellServer.inject(").substringBefore("fun VDisplayShellServer.injectTo(")
        val injectTo = input.substringAfter("fun VDisplayShellServer.injectTo(").substringBefore("fun VDisplayShellServer.inputManager(")
        val launch = tasks.substringAfter("fun VDisplayShellServer.startAppChecked(").substringBefore("fun VDisplayShellServer.topActivityChecked(")
        assertBefore(inject, "if (displayId <= Display.DEFAULT_DISPLAY) return false")
        assertBefore(injectTo, "if (displayId <= Display.DEFAULT_DISPLAY) return false")
        assertBefore(launch, "if (!ownDisplay(displayId)) return VLaunch.ERROR")
        val dir = File("src/main/java/com/openminis/app/vdisplay")
        val calls = dir.listFiles { f -> f.isFile && f.name.endsWith(".kt") }!!.flatMap { file ->
            code(file.readText()).lineSequence().filter { "awake.beforeUse(" in it }.map { file.name }
        }
        assertEquals(listOf("VDisplayInputOps.kt", "VDisplayInputOps.kt", "VDisplayTaskOps.kt"), calls.sorted())
    }

    private fun assertBefore(body: String, guard: String) {
        val guardAt = body.indexOf(guard)
        val useAt = body.indexOf("awake.beforeUse(displayId)")
        assertTrue("guard missing in $body", guardAt >= 0)
        assertTrue("beforeUse missing in $body", useAt > guardAt)
    }
}
