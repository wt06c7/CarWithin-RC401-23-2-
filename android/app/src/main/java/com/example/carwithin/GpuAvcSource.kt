package com.example.carwithin

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * CarLife H.264 frames are decoded straight into a SurfaceTexture and sampled by the
 * encoder's own GL context. This removes the per-pixel Java YUV → ARGB conversion and
 * the extra Bitmap copy that used to sit on every projected frame.
 */
internal class GpuAvcSource(
    private val preview: VideoPreview,
    private val profile: StreamProfile,
    private val displayArea: OutputDisplayArea,
    private val fallback: MirrorSession.FrameSource,
    private val size: () -> Pair<Int, Int>,
    private val onSurface: (Surface) -> Unit,
    private val onDetach: (Surface) -> Unit,
) : MirrorSession.GpuFrameSource {
    private var gpu: GpuEncoderSurface? = null
    private var ownedSurface: Surface? = null
    private var attached = false
    private var fresh = false
    private var ready = 0L
    private var lastReady = 0L
    private var maxGap = 0L
    private var detachLatch: CountDownLatch? = null
    private val destination = RectF()
    private val clip = RectF()
    private val detachExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "CarWithin-gpu-detach").apply { isDaemon = true }
    }

    override fun attachGpu(gpu: GpuEncoderSurface) {
        if (attached) return
        this.gpu = gpu
        val (width, height) = size()
        val surface = gpu.createExternalSurface(width.coerceAtLeast(16), height.coerceAtLeast(16))
        ownedSurface = surface
        attached = true
        onSurface(surface)
    }

    override fun detachGpu() {
        if (!attached) return
        attached = false
        val surface = ownedSurface
        val done = CountDownLatch(1)
        detachLatch = done
        // Do not block the GL thread here. It must keep draining the SurfaceTexture while
        // the CarLife session closes its decoder, otherwise a full BufferQueue can stall
        // the producer and deadlock shutdown.
        detachExecutor.execute {
            try {
                if (surface != null) onDetach(surface)
            } finally {
                done.countDown()
            }
        }
    }

    override fun detaching(): Boolean = (detachLatch?.count ?: 0L) > 0L

    override fun pump() {
        val surface = gpu
        if (surface == null) {
            fallback.pump()
            return
        }
        if (surface.pumpExternal()) {
            val now = SystemClock.elapsedRealtimeNanos()
            if (lastReady > 0L) maxGap = maxOf(maxGap, now - lastReady)
            lastReady = now
            ready = now
        }
    }

    override fun hasFreshFrame(): Boolean = gpu?.hasExternalFrame() ?: fallback.hasFreshFrame()

    override fun drawGpu(gpu: GpuEncoderSurface, frame: Int, ptsUs: Long): Boolean {
        val (width, height) = size()
        if (width <= 0 || height <= 0 || !gpu.hasExternalFrameEver()) return false
        val area = displayArea.bounded(gpu.width(), gpu.height())
        val usableWidth = gpu.width() - area.left - area.right
        val usableHeight = gpu.height() - area.top - area.bottom
        val bounds = profile.rect(width, height, usableWidth, usableHeight)
        destination.set(
            (area.left + bounds[0]).toFloat(),
            (area.top + bounds[1]).toFloat(),
            (area.left + bounds[2]).toFloat(),
            (area.top + bounds[3]).toFloat(),
        )
        // Scale.CROP can produce a destination larger than the usable area; scissor it
        // exactly like the CPU path's canvas.clipRect so display-area margins stay black.
        clip.set(
            area.left.toFloat(),
            area.top.toFloat(),
            (gpu.width() - area.right).toFloat(),
            (gpu.height() - area.bottom).toFloat(),
        )
        val overlay = preview.overlay(gpu.width(), gpu.height(), area)
        fresh = gpu.renderExternal(destination, clip, ptsUs, overlay.bitmap, overlay.serial)
        // renderExternal always swaps the encoder input, even for a repeated frame.
        return true
    }

    override fun freshFrame(): Boolean = if (gpu != null) fresh else fallback.freshFrame()

    override fun freshFrames(): Long = gpu?.externalFrames() ?: fallback.freshFrames()

    override fun captureStartedNs(): Long = if (gpu != null) ready else fallback.captureStartedNs()

    override fun readyNs(): Long = if (gpu != null) ready else fallback.readyNs()

    override fun maxReadyGapNs(): Long = if (gpu != null) maxGap else fallback.maxReadyGapNs()

    override fun submitted() {
        if (gpu != null) fresh = false else fallback.submitted()
    }

    override fun observeFrames(listener: Runnable?): Boolean = gpu == null && fallback.observeFrames(listener)

    override fun draw(canvas: Canvas, paint: Paint, frame: Int): Boolean =
        if (gpu == null) fallback.draw(canvas, paint, frame) else false

    override fun close() {
        if (attached) detachGpu()
        gpu = null
        ownedSurface = null
        detachExecutor.shutdown()
        fallback.close()
    }
}
