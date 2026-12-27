package com.openminis.app.vdisplay

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pad size and scratch reuse for a short ImageReader plane.
 * Bitmap is a stub on the JVM, so these tests never construct one.
 */
class VDisplayFramePadTest {

    @Test
    fun padIsZeroWhenThePlaneCoversTheBitmap() {
        assertEquals(0, stridedFramePadBytes(byteCount = 100, remaining = 100))
        assertEquals(0, stridedFramePadBytes(byteCount = 100, remaining = 101))
        assertEquals(0, stridedFramePadBytes(byteCount = 0, remaining = 0))
    }

    @Test
    fun shortPlanePadsToTheFullBitmapSize() {
        assertEquals(100, stridedFramePadBytes(byteCount = 100, remaining = 99))
        assertEquals(100, stridedFramePadBytes(byteCount = 100, remaining = 0))
        assertEquals(1, stridedFramePadBytes(byteCount = 1, remaining = 0))
    }

    @Test
    fun missingScratchAllocatesADirectBufferOfTheBitmapSize() {
        val src = bytes(1, 2, 3)
        val out = takeStridedScratch(src, needed = 8, scratch = null)
        assertTrue(out.isDirect)
        assertEquals(8, out.capacity())
        assertEquals(0, out.position())
        assertEquals(8, out.remaining())
        assertEquals(1.toByte(), out.get())
        assertEquals(2.toByte(), out.get())
        assertEquals(3.toByte(), out.get())
    }

    @Test
    fun scratchIsReusedOnlyWhenItsCapacityMatches() {
        val exact = ByteBuffer.allocateDirect(8)
        val reused = takeStridedScratch(bytes(9, 8, 7), needed = 8, scratch = exact)
        assertSame(exact, reused)
        assertEquals(9.toByte(), reused.get())

        val wrongSize = ByteBuffer.allocateDirect(4)
        val fresh = takeStridedScratch(bytes(1, 2), needed = 8, scratch = wrongSize)
        assertTrue(fresh !== wrongSize)
        assertEquals(8, fresh.capacity())
        assertTrue(fresh.isDirect)
    }

    @Test
    fun heapScratchOfTheRightSizeIsKept() {
        // Only a newly allocated pad is forced direct. An existing buffer of the right size is reused.
        val heap = ByteBuffer.allocate(4)
        val out = takeStridedScratch(bytes(1), needed = 4, scratch = heap)
        assertSame(heap, out)
        assertFalse(out.isDirect)
    }

    @Test
    fun reusedScratchOverwritesFromTheStart() {
        val scratch = ByteBuffer.allocateDirect(4)
        takeStridedScratch(bytes(1, 1, 1, 1), needed = 4, scratch = scratch)
        val again = takeStridedScratch(bytes(4, 5), needed = 4, scratch = scratch)
        assertSame(scratch, again)
        assertEquals(0, again.position())
        assertEquals(4.toByte(), again.get())
        assertEquals(5.toByte(), again.get())
    }

    private fun bytes(vararg values: Int): ByteBuffer =
        ByteBuffer.wrap(ByteArray(values.size) { values[it].toByte() })
}
