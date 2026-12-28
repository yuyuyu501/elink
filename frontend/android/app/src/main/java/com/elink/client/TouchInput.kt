package com.elink.client

import android.view.MotionEvent

internal enum class InputMode(val label: String) {
    SCREEN_TOUCH("屏幕触控"),
    TABLET_TOUCH("平板触控"),
    POINTER("鼠标指针")
}


/** Sends complete, ordered contact snapshots for Windows touch injection. */
internal class TouchInput(private val input: InputChannel) {
    private var contacts = linkedMapOf<Int, Position>()
    private var epoch: Long? = null

    fun cancel() {
        if (epoch == input.liveEpoch && contacts.isNotEmpty()) {
            input.touch(contacts.map { (id, p) -> TouchContact(id, p.x, p.y, "cancel") })
        }
        contacts.clear()
        epoch = null
    }

    fun onEvent(event: MotionEvent, geometry: VideoGeometry, width: Int, height: Int): Boolean {
        val action = event.actionMasked
        when (action) {
            MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_OUTSIDE -> { cancel(); return true }
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> Unit
            else -> return false
        }
        val index = event.actionIndex
        val id = if (action == MotionEvent.ACTION_MOVE) null else event.getPointerId(index)
        val points = (0 until event.pointerCount).associate { i ->
            event.getPointerId(i) to geometry.position(event.getX(i), event.getY(i), width, height)
        }
        frame(action, id, points)
        return true
    }

    // Never partially commit a MOVE: the last pointer may already be outside the video.
    internal fun frame(action: Int, changed: Int?, points: Map<Int, Position?>) {
        if (action == MotionEvent.ACTION_DOWN) {
            cancel()
            epoch = input.liveEpoch
        }
        if (epoch == null || epoch != input.liveEpoch) return cancel()
        val down = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN
        val up = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP
        if (points.size !in 1..10 || !points.keys.containsAll(contacts.keys) ||
            points.size != contacts.size + (if (down) 1 else 0) ||
            (down && (changed !in points || changed in contacts)) || (up && changed !in contacts)) {
            return cancel()
        }
        val next = linkedMapOf<Int, Position>()
        val snapshot = points.map { (id, point) ->
            if (id !in 0..31) return cancel()
            val lifting = up && changed == id
            val position = (if (lifting) contacts[id] else point) ?: return cancel()
            if (!lifting) next[id] = position
            val phase = if (lifting) "up" else if (down && id == changed) "down" else "move"
            TouchContact(id, position.x, position.y, phase)
        }
        if (input.touch(snapshot)) contacts = next else contacts.clear()
        if (contacts.isEmpty()) epoch = null
    }
}
