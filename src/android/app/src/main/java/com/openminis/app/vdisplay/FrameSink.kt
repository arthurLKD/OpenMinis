/*
 * Copyright 2026 OpenMinis
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.openminis.app.vdisplay

import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

/**
 * Offscreen frame sink for one virtual display. Owns an [ImageReader] whose
 * [surface] is handed to the privileged service as the display's render
 * target; continuously draining the reader keeps the Surface valid for the
 * whole lifetime of the display (long-lived keep-alive) and makes
 * screenshots independent of any accessibility screenshot API.
 *
 * Frame processing is throttled to <= 10 fps: when a frame arrives sooner
 * than [FRAME_INTERVAL_MS] after the last one, processing is deferred and
 * intermediate frames are dropped by acquireLatestImage.
 *
 * [setInteractive] switches to a 30 fps cadence while someone is touching the
 * live preview: at 10 fps a streamed finger shows up in ~100 ms steps, which
 * reads as a laggy drag. It is a hint only — callers must turn it back off,
 * and the cap returns to [FRAME_INTERVAL_MS] as soon as they do.
 *
 * All public methods are safe to call from any thread; buffer copies happen
 * on the dedicated [thread], never on the caller's (or the main) thread.
 */
internal class FrameSink(width: Int, height: Int) {

    private val thread = HandlerThread("openminis-vdisplay-frame").apply { start() }
    private val handler = Handler(thread.looper)
    private val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)

    /** Hand this to the privileged service's createDisplay. */
    val surface: Surface get() = reader.surface

    val bufferWidth: Int = width
    val bufferHeight: Int = height

    private val frameLock = Any()
    private var fullFrame: Bitmap? = null
    // Pad buffer for a plane shorter than the bitmap. Frame thread only (processLatest); no extra lock.
    private var scratch: ByteBuffer? = null
    private var hasFrame = false
    private var frameAtMs = 0L
    private var lastProcessedAt = 0L
    private var pending = false
    @Volatile private var released = false

    /**
     * [vdisplay-stream-touch] True while a person is dragging on the live
     * preview. Raises the frame cadence to [INTERACTIVE_FRAME_INTERVAL_MS] so
     * their finger gets feedback before they lift it; everything else (an idle
     * floating card, the settings preview, screenshots) keeps the 10 fps cap.
     */
    @Volatile private var interactive = false

    private val process = Runnable {
        pending = false
        lastProcessedAt = android.os.SystemClock.uptimeMillis()
        processLatest()
    }

    /** Start consuming frames; call after the display has been created. */
    fun start() {
        reader.setOnImageAvailableListener({ schedule() }, handler)
        // Frames may already be queued from the creation window.
        handler.post { schedule() }
    }

    /**
     * [vdisplay-stream-touch] Switch the processing cadence. On: 30 fps (a
     * dragged finger must not step once per 100 ms). Off: back to the idle cap.
     */
    fun setInteractive(on: Boolean) {
        if (interactive == on) return
        interactive = on
        if (!on || released) return
        // A frame may already be parked behind the old interval: pull it forward.
        handler.removeCallbacks(process)
        pending = false
        handler.post { schedule() }
    }

    private fun frameIntervalMs(): Long =
        if (interactive) INTERACTIVE_FRAME_INTERVAL_MS else FRAME_INTERVAL_MS

    /** A copy of the latest frame, or null when nothing has been drawn yet. Caller owns the Bitmap. */
    fun latestFrameBitmap(): Bitmap? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null || released) null
        else bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false)
    }

    /**
     * Return a [FrameBitmap] only when a newer frame is available.
     *
     * Decision made atomically under [frameLock]:
     *  - returns **null** immediately (no copy) when any of:
     *    - no frame has arrived yet (!hasFrame)
     *    - [fullFrame] is null
     *    - this sink has been released
     *    - the stored frame is not newer than [lastCapturedAtMs]
     *  - otherwise atomically copies the bitmap and returns a [FrameBitmap].
     *
     * Callers (e.g. the floating overlay refresh loop) can pass the
     * [FrameBitmap.capturedAtMs] from the previous call to suppress
     * redundant copies when the display has not redrawn.
     */
    fun latestFrameIfNewer(lastCapturedAtMs: Long): FrameBitmap? = synchronized(frameLock) {
        val bmp = fullFrame
        if (!hasFrame || bmp == null || released || frameAtMs <= lastCapturedAtMs) return@synchronized null
        val copy = bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false)
        FrameBitmap(copy, copy.width, bmp.height, frameAtMs)
    }

    /** PNG encoding of the latest frame; null when there is none. */
    fun latestFramePng(): ByteArray? {
        val copy = latestFrameBitmap() ?: return null
        return try {
            ByteArrayOutputStream().also { copy.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        } finally {
            copy.recycle()
        }
    }

    /**
     * PNG + the geometry and capture time of the SAME frame, taken under one
     * lock so the bytes and the reported size can never disagree. Null when
     * nothing has been drawn yet.
     */
    fun latestFrameSnapshot(): FrameSnapshot? {
        val (copy, atMs) = synchronized(frameLock) {
            val bmp = fullFrame
            if (!hasFrame || bmp == null || released) return null
            bmp.copy(bmp.config ?: Bitmap.Config.ARGB_8888, false) to frameAtMs
        }
        return try {
            val png = ByteArrayOutputStream()
                .also { copy.compress(Bitmap.CompressFormat.PNG, 100, it) }
                .toByteArray()
            FrameSnapshot(png, copy.width, copy.height, atMs)
        } finally {
            copy.recycle()
        }
    }

    fun release() {
        if (released) return
        released = true
        handler.removeCallbacks(process)
        // Finish on the frame thread to avoid racing an in-flight copy.
        handler.post {
            runCatching { reader.close() }
            synchronized(frameLock) {
                fullFrame?.recycle()
                fullFrame = null
                hasFrame = false
            }
        }
        thread.quitSafely()
    }

    private fun schedule() {
        if (pending || released) return
        pending = true
        val wait = lastProcessedAt + frameIntervalMs() - android.os.SystemClock.uptimeMillis()
        if (wait > 0) handler.postDelayed(process, wait) else handler.post(process)
    }

    private fun processLatest() {
        if (released) return
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            Log.w(TAG, "acquireLatestImage failed: ${t.javaClass.simpleName}", t)
            null
        } ?: return
        try {
            val plane = image.planes[0]
            val strideWidth = plane.rowStride / plane.pixelStride
            synchronized(frameLock) {
                var bmp = fullFrame
                if (bmp == null || bmp.width != strideWidth || bmp.height != bufferHeight) {
                    bmp?.recycle()
                    bmp = Bitmap.createBitmap(strideWidth, bufferHeight, Bitmap.Config.ARGB_8888)
                    fullFrame = bmp
                }
                // Last row may omit stride padding, so the plane can be shorter than the bitmap.
                // A direct copy throws and this frame would be discarded.
                scratch = copyStridedFrame(bmp, plane.buffer, scratch)
                hasFrame = true
                frameAtMs = android.os.SystemClock.elapsedRealtime()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "frame copy failed: ${t.javaClass.simpleName}", t)
        } finally {
            image.close()
        }
    }

    private companion object {
        const val TAG = "OpenMinisFrameSink"
        const val FRAME_INTERVAL_MS = 100L
        /** [vdisplay-stream-touch] While a person drags on the preview. */
        const val INTERACTIVE_FRAME_INTERVAL_MS = 33L
    }
}

/**
 * Bytes of direct scratch a strided copy needs.
 *
 * Returns 0 when [remaining] already covers [byteCount]. Otherwise returns
 * [byteCount]: the buffer to allocate so the short plane can be padded out
 * to the bitmap. Equality needs no pad; one byte short pads to the full size.
 */
internal fun stridedFramePadBytes(byteCount: Int, remaining: Int): Int =
    if (remaining < byteCount) byteCount else 0

/**
 * Direct buffer of exactly [needed] bytes with [src] copied in at position 0.
 * Reuses [scratch] when its capacity is already [needed]; otherwise allocates.
 * [src] is consumed. The result is rewound for [Bitmap.copyPixelsFromBuffer].
 */
internal fun takeStridedScratch(src: ByteBuffer, needed: Int, scratch: ByteBuffer?): ByteBuffer {
    val s = scratch?.takeIf { it.capacity() == needed } ?: ByteBuffer.allocateDirect(needed)
    s.clear()
    s.put(src)
    s.rewind()
    return s
}

/**
 * Copy one RGBA_8888 ImageReader frame into [target] (allocated at the plane's
 * row stride). The last row may have no padding, so [src] can be shorter than
 * the bitmap: pad it first, or [Bitmap.copyPixelsFromBuffer] throws and the
 * frame is dropped.
 *
 * [scratch] is the pad buffer from the previous short frame. Returns the buffer
 * used this time (a new one, or the same [scratch]) for the caller to keep.
 * When the plane is long enough, [scratch] is returned unchanged.
 */
internal fun copyStridedFrame(target: Bitmap, src: ByteBuffer, scratch: ByteBuffer?): ByteBuffer? {
    src.rewind()
    val needed = target.byteCount
    if (src.remaining() < needed) {
        val s = takeStridedScratch(src, stridedFramePadBytes(needed, src.remaining()), scratch)
        target.copyPixelsFromBuffer(s)
        return s
    }
    target.copyPixelsFromBuffer(src)
    return scratch
}

/**
 * One immutable frame: encoded PNG bytes plus the geometry and time they
 * belong to, captured under a single lock so they can never disagree.
 */
internal class FrameSnapshot(
    val png: ByteArray,
    val width: Int,
    val height: Int,
    val capturedAtMs: Long,
)

/**
 * A live bitmap frame captured from the virtual display, together with its
 * geometry and the [capturedAtMs] timestamp (from [SystemClock.elapsedRealtime]).
 *
 * The [bitmap] is a fresh copy owned exclusively by the caller; it must be
 * recycled when no longer needed. Width/height are the actual pixel dimensions
 * of [bitmap] (which may differ from the configured display resolution if the
 * ImageReader stride is wider than the logical width).
 *
 * Visible in the `vdisplay` package. Used by the floating overlay renderer to
 * skip redundant copies via [FrameSink.latestFrameIfNewer].
 */
data class FrameBitmap(
    val bitmap: Bitmap,
    val width: Int,
    val height: Int,
    val capturedAtMs: Long,
)
