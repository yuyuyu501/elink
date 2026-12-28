package com.elink.client

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.Gravity
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast

/** Keep the canvas and buttons in one AndroidView: split touches before interpreting any gestures. */
internal class GameOverlay(context: Context, private val session: RemoteSession) : FrameLayout(context) {
    val canvas = RemoteCanvas(context, session)
    private val targets = mutableListOf<GameTarget>()
    private var layoutKeys = emptyList<GameControl>()
    private var area: GameArea? = null
    private var generation = session.input.keyGeneration
    init {
        isMotionEventSplittingEnabled = true
        addView(canvas)
        canvas.cancelMapping = { targets.forEach { it.cancel() } }
    }

    private fun params(rect: Bounds) = LayoutParams(rect.width, rect.height, Gravity.TOP or Gravity.LEFT).apply {
        leftMargin = rect.left
        topMargin = rect.top
    }

    private var viewport: Bounds? = null
    fun update(rect: Bounds, mode: InputMode, region: GameArea, controls: List<GameControl>) {
        canvas.inputMode = mode
        canvas.geometry = session.video
        if (viewport != rect) {
            viewport = rect
            canvas.layoutParams = params(rect)
        }
        if (generation != session.input.keyGeneration) {
            canvas.cancelMapping()
            generation = session.input.keyGeneration
        }
        if (layoutKeys == controls && region == area) return
        canvas.cancelMapping()
        targets.forEach { removeView(it) }
        targets.clear()
        area = region
        layoutKeys = controls
        for (key in controls) {
            val target = GameTarget(context, session.input, key)
            targets.add(target)
            addView(target, params(region.bounds(key)))
        }
    }
}

private class GameTarget(context: Context, private val input: InputChannel, private val key: GameControl) : View(context) {
    private val contacts = mutableMapOf<Int, GamePress>()
    private val face = GameFace()
    private var directions = 0
    init { contentDescription = key.label }

    fun cancel() {
        contacts.values.forEach { it.release() }
        contacts.clear()
        directions = 0
        invalidate()
    }
    override fun onDetachedFromWindow() {
        cancel()
        super.onDetachedFromWindow()
    }
    override fun onDraw(canvas: Canvas) {
        face.draw(canvas, key, width.toFloat(), contacts.isNotEmpty(), directions)
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(InputDevice.SOURCE_MOUSE)) return false
        val action = event.actionMasked
        if (action == MotionEvent.ACTION_CANCEL || action == MotionEvent.ACTION_OUTSIDE) {
            cancel()
            return true
        }
        if (action == MotionEvent.ACTION_DOWN) cancel()
        val radius = width / 2f
        var mask = 0
        for (i in 0 until event.pointerCount) {
            val id = event.getPointerId(i)
            val x = event.getX(i) / radius - 1f
            val y = event.getY(i) / radius - 1f
            val inside = x * x + y * y <= 1f
            if (i == event.actionIndex && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)) {
                if (!inside) {
                    if (action == MotionEvent.ACTION_DOWN) return false
                    continue
                }
                val press = GamePress(input, key)
                if (!press.down(x, y)) {
                    Toast.makeText(context, "请先在画面上定位鼠标", Toast.LENGTH_SHORT).show()
                    continue
                }
                contacts[id] = press
            }
            val contact = contacts[id] ?: continue
            val up = i == event.actionIndex && (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
            if (up || (!key.pad && !inside)) {
                contacts.remove(id)
                contact.release()
            } else if (key.pad) mask = mask or contact.move(x, y)
        }
        directions = mask
        invalidate()
        return true
    }
}

/** The editor and the live Android touch targets draw exactly the same face. */
internal class GameFace {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }
    fun draw(canvas: Canvas, key: GameControl, size: Float, pressed: Boolean, mask: Int) {
        val r = size / 2f
        val opacity = key.opacity * 255 / 100
        paint.style = Paint.Style.FILL
        paint.color = if (pressed) Color.rgb(22, 105, 192) else Color.rgb(15, 26, 46)
        paint.alpha = if (pressed) 218 else opacity
        canvas.drawCircle(r, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = size * .021f
        paint.color = Color.WHITE
        paint.alpha = if (pressed) 255 else opacity
        canvas.drawCircle(r, r, r - paint.strokeWidth, paint)
        paint.style = Paint.Style.FILL
        fun label(text: String, x: Float, y: Float, limit: Float, font: Float) {
            paint.color = Color.WHITE
            paint.alpha = if (pressed) 255 else (opacity + 82).coerceAtMost(255)
            paint.textSize = font
            val measured = paint.measureText(text)
            if (measured > limit) paint.textSize = font * limit / measured
            canvas.drawText(text, x, y - (paint.ascent() + paint.descent()) / 2, paint)
        }
        if (!key.pad) {
            val text = key.label.let { if (it.length > 6) it.take(5) + "…" else it }
            label(text, r, r, size * .79f, size * .32f)
            return
        }
        var dx = 0f
        var dy = 0f
        for (i in 0..3) {
            val x = when (i) { 1 -> 1f; 3 -> -1f; else -> 0f }
            val y = when (i) { 0 -> -1f; 2 -> 1f; else -> 0f }
            val cx = r + x * r * .64f
            val cy = r + y * r * .64f
            if (mask and (1 shl i) != 0) {
                dx += x; dy += y
                paint.color = Color.rgb(18, 70, 137)
                canvas.drawCircle(cx, cy, r * .27f, paint)
            }
            label(key.keys[i].displayName, cx, cy, r * .51f, r * .28f)
        }
        paint.color = Color.WHITE
        paint.alpha = if (pressed) 240 else opacity
        canvas.drawCircle(r + dx * r * .29f, r + dy * r * .29f, r * .19f, paint)
    }
}
