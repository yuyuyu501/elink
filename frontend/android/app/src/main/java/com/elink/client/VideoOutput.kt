package com.elink.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.SurfaceView
import android.widget.FrameLayout
import java.nio.ByteBuffer
import org.webrtc.*
import kotlin.math.min

/** WebRTC's 8-bit I420 screen stream is video-range YUV, with independent plane strides. */
internal fun i420Pixels(width: Int, height: Int, y: ByteBuffer, sy: Int, u: ByteBuffer, su: Int,
                        v: ByteBuffer, sv: Int, pixels: IntArray) {
    fun channel(value: Int) = ((value + 128) shr 8).coerceIn(0, 255)
    for (row in 0 until height) {
        val yi = y.position() + row * sy
        val ui = u.position() + row / 2 * su
        val vi = v.position() + row / 2 * sv
        for (col in 0 until width) {
            val l = 298 * ((y.get(yi + col).toInt() and 255) - 16)
            val b = (u.get(ui + col / 2).toInt() and 255) - 128
            val r = (v.get(vi + col / 2).toInt() and 255) - 128
            pixels[row * width + col] = -0x1000000 or (channel(l + 409 * r) shl 16) or
                (channel(l - 100 * b - 208 * r) shl 8) or channel(l + 516 * b)
        }
    }
}

private class CanvasOutput(context: Context, val presented: (Int, Int, Int) -> Unit, val failed: () -> Unit) :
    SurfaceView(context), VideoSink {
    private val thread = HandlerThread("ElinkCanvas").apply { start() }
    private val worker = Handler(thread.looper)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var bitmap: Bitmap? = null
    private var pixels = IntArray(0)
    private var latest: VideoFrame? = null
    @Volatile private var closed = false

    @Synchronized override fun onFrame(frame: VideoFrame) {
        if (closed) return
        frame.retain()
        val old = latest
        latest = frame
        // One in flight and at most one waiting. Don't queue old screen frames behind a slow canvas.
        if (old != null) old.release() else worker.post {
            val next = synchronized(this) { latest.also { latest = null } } ?: return@post
            try {
                if (!closed && holder.surface.isValid) drawFrame(next)
            } catch (_: RuntimeException) {
                if (!closed && holder.surface.isValid) failed()
            } catch (_: OutOfMemoryError) {
                // A large 4K bitmap must not take the current GPU output down with it.
                if (!closed) failed()
            } finally { next.release() }
        }
    }
    private fun drawFrame(frame: VideoFrame) {
        val w = frame.buffer.width
        val h = frame.buffer.height
        require(w in 1..3840 && h in 1..3840 && w.toLong() * h <= 3840L * 2160)
        val image = bitmap?.takeIf { it.width == w && it.height == h } ?: run {
            bitmap?.recycle()
            pixels = IntArray(w * h)
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap = it }
        }
        val buffer = checkNotNull(frame.buffer.toI420())
        try {
            i420Pixels(w, h, buffer.dataY, buffer.strideY, buffer.dataU, buffer.strideU,
                buffer.dataV, buffer.strideV, pixels)
        } finally { buffer.release() }
        if (closed) return
        image.setPixels(pixels, 0, w, 0, 0, w, h)
        val canvas = holder.lockCanvas() ?: return
        try {
            val scale = min(canvas.width.toFloat() / frame.rotatedWidth, canvas.height.toFloat() / frame.rotatedHeight)
            canvas.drawColor(Color.BLACK)
            canvas.translate(canvas.width / 2f, canvas.height / 2f)
            canvas.rotate(frame.rotation.toFloat())
            canvas.scale(scale, scale)
            canvas.drawBitmap(image, -w / 2f, -h / 2f, paint)
        } finally { holder.unlockCanvasAndPost(canvas) }
        presented(w, h, frame.rotation)
    }
    @Synchronized fun release() {
        closed = true
        latest?.release()
        latest = null
        worker.post { bitmap?.recycle(); bitmap = null; thread.quitSafely() }
    }
}

/** Own both sinks only during a handover. UI and track mutations are serialized on the main thread. */
internal class VideoOutput(context: Context, private val shared: EglBase.Context?,
    private val presented: () -> Unit, private val dimensions: (Int, Int, Int) -> Unit,
    private val changed: (String, String) -> Unit, private val failure: (String) -> Unit
) : FrameLayout(context) {
    private val main = Handler(Looper.getMainLooper())
    private var track: VideoTrack? = null
    private var current: VideoSink? = null
    private var pending: VideoSink? = null
    private var requested = "auto"
    private val timeout = Runnable { pending?.let(::failed) }

    fun attach(video: VideoTrack, mode: String) {
        track = video
        switch(mode)
    }
    fun switch(mode: String, fallback: Boolean = false) {
        val video = track ?: return
        check(mode in displayNames && pending == null)
        requested = mode
        if (shared == null && mode == "gpu") {
            changed(mode, "")
            return
        }
        val cpu = mode == "cpu" || fallback || shared == null
        if (current != null && cpu == (current is CanvasOutput)) {
            changed(mode, if (cpu) "cpu" else "gpu")
            return
        }
        try {
            val sink = if (cpu) {
                lateinit var canvas: CanvasOutput
                canvas = CanvasOutput(context, { w, h, r -> main.post { frame(canvas, w, h, r) } },
                    { main.post { failed(canvas) } })
                canvas
            } else {
                val gpu = SurfaceViewRenderer(context)
                pending = gpu
                gpu.init(shared, object : RendererCommon.RendererEvents {
                    override fun onFirstFrameRendered() = Unit
                    override fun onFrameResolutionChanged(w: Int, h: Int, r: Int) {
                        main.post { if (gpu === current || gpu === pending) dimensions(w, h, r) }
                    }
                })
                gpu.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
                gpu.setEnableHardwareScaler(true)
                gpu.addFrameListener(object : EglRenderer.FrameListener {
                    override fun onFrame(bitmap: Bitmap?) {
                        main.post { if (frame(gpu)) gpu.addFrameListener(this, 0f) }
                    }
                }, 0f)
                gpu
            }
            pending = sink
            addView(sink as SurfaceView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            video.addSink(sink)
            main.postDelayed(timeout, if (current == null) 8500 else 4500)
        } catch (_: RuntimeException) {
            pending?.let { release(it) }
            pending = null
            recover(cpu)
        }
    }
    private fun frame(sink: VideoSink, w: Int = 0, h: Int = 0, r: Int = 0): Boolean {
        if (pending === sink) {
            main.removeCallbacks(timeout)
            current?.let { release(it) }
            current = sink
            pending = null
            changed(requested, if (sink is CanvasOutput) "cpu" else "gpu")
        }
        if (current !== sink) return false
        if (w > 0) dimensions(w, h, r)
        presented()
        return true
    }
    private fun failed(sink: VideoSink) {
        if (sink === pending) {
            main.removeCallbacks(timeout)
            release(sink)
            pending = null
            recover(sink is CanvasOutput)
        } else if (sink === current && pending == null) failure("本机视频显示中断")
    }
    private fun recover(cpu: Boolean) {
        when {
            current != null -> changed(requested, "")
            requested == "auto" && !cpu -> switch(requested, fallback = true)
            else -> failure("本机未能显示所选视频")
        }
    }
    private fun release(sink: VideoSink) {
        track?.removeSink(sink)
        removeView(sink as SurfaceView)
        when (sink) {
            is CanvasOutput -> sink.release()
            is SurfaceViewRenderer -> sink.release()
        }
    }
    fun close() {
        main.removeCallbacks(timeout)
        pending?.let { release(it) }
        current?.let { release(it) }
        pending = null; current = null; track = null
    }
}
