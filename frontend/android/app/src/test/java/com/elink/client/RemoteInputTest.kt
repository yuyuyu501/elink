package com.elink.client

import android.view.KeyEvent
import android.view.MotionEvent
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RemoteInputTest {
    private val sent = mutableListOf<Pair<String, JsonObject>>()
    private var blocked = ""
    private val input = InputChannel { label, bytes ->
        if (blocked == label) false else {
            sent += label to ControlFrame.decode(bytes.array())
            true
        }
    }
    private val pointer = PointerInput(input, 8, 500, 60f)
    private val center = Position(32768, 32768)
    private fun events(kind: String) = sent.map { it.second }.filter { it["event_type"] == JsonPrimitive(kind) }
    private fun notify(name: String, epoch: Int) = input.feedback(ControlFrame.encode(buildJsonObject {
        put("kind", "command"); put("name", name); putJsonObject("args") { put("epoch", epoch) }
    }).array())

    @Test fun binaryFramingAndWatchOnly() {
        input.move(center); input.tapKey(65); input.commit("测试"); input.heartbeat(); input.stop()
        assertTrue(sent.isEmpty())
        input.start(false)
        input.commit("测试")
        assertEquals("control" to sample("focus"), sent.single())
        val expected = mobileCases.getValue("focus_hex").jsonPrimitive.content.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertArrayEquals(expected, ControlFrame.encode(sent.single().second).array())
        for (i in listOf(0, 1, 2, 3, 7)) {
            val corrupt = expected.clone().also { it[i] = (it[i] + 1).toByte() }
            assertThrows(IllegalArgumentException::class.java) { ControlFrame.decode(corrupt) }
        }
    }

    @Test fun endpointsRotationAndBars() {
        val g = VideoGeometry(1280, 720, 0)
        assertEquals(Position(0, 0), g.position(0f, 0f, 101, 51))
        assertEquals(Position(65535, 65535), g.position(100f, 50f, 101, 51))
        assertEquals(center, g.position(50f, 25f, 101, 51))
        assertEquals(Position(0, 65535), g.copy(rotation = 90).position(0f, 0f, 51, 101))
        assertEquals(Position(65535, 0), g.copy(rotation = 270).position(0f, 0f, 51, 101))
        assertNull(g.position(-1f, 0f, 100, 50))
        assertNull(g.position(0f, 50f, 100, 50))
        assertNull(g.position(Float.NaN, 0f, 100, 50))
    }

    @Test fun tapDoubleTapRightClickDragAndSecondFingerAreExclusive() {
        input.start(true)
        fun down() = pointer.down(1, 10f, 10f, 0L, center)
        repeat(2) { down(); pointer.up(90, center) }
        down(); pointer.up(501, center)
        down(); pointer.move(25f, 30f, 510, Position(50000, 50100)); pointer.cancel()
        down(); pointer.secondFinger(25f, center); pointer.up(600, center)
        down(); pointer.move(50f, 20f, 100, center); pointer.up(800, center)
        val buttons = events("mouse_button")
        assertEquals(listOf(1, 1, 1, 1, 2, 2, 1, 1), buttons.map { it.getValue("button").jsonPrimitive.int })
        assertEquals(List(8) { it % 2 == 0 }, buttons.map { it.getValue("pressed").jsonPrimitive.boolean })
        sent.forEachIndexed { index, (_, event) ->
            if (event["event_type"] == JsonPrimitive("mouse_button")) {
                assertEquals("control", sent[index - 1].first)
                assertEquals(JsonPrimitive("mouse_move"), sent[index - 1].second["event_type"])
            }
        }
    }

    @Test fun openingControlsCancelsDragAndModifiersWithoutRestartingTheSession() {
        val controls = RemoteControlsState()
        val touch = TouchInput(input)
        input.start(true)
        input.key(17, true)
        pointer.directDrag = true
        pointer.down(1, 0f, 0f, 0, center)
        pointer.move(50f, 40f, 100, center)
        cancelCanvasInput(pointer, touch, input)
        controls.show(ControlPage.PICTURE)
        cancelCanvasInput(pointer, touch, input) // View detach must be idempotent.
        pointer.up(200, center)
        assertEquals(listOf(true, false), events("mouse_button").map { it.getValue("pressed").jsonPrimitive.boolean })
        assertEquals(listOf(true, false), events("key").map { it.getValue("pressed").jsonPrimitive.boolean })
        assertTrue(input.active)
        assertFalse(controls.canvasEnabled(true))
        controls.close()
        assertTrue(controls.canvasEnabled(true))
        input.stop()
        val count = sent.size
        cancelCanvasInput(pointer, touch, input)
        input.tapKey(65)
        assertFalse(controls.canvasEnabled(false))
        assertEquals(count, sent.size)
    }

    @Test fun pendingMotionDoesNotLeakIntoThePanel() {
        input.start(true)
        input.move(center)
        blocked = "motion"
        input.move(Position(1, 1))
        cancelCanvasInput(pointer, TouchInput(input), input)
        blocked = ""
        input.flushMotion()
        assertEquals(1, events("mouse_move").size)
        assertTrue(input.active)
    }

    @Test fun onlyMotionCanBeCoalesced() {
        input.start(true); input.move(center)
        blocked = "motion"
        input.move(Position(1, 1)); input.move(Position(2, 2))
        blocked = ""; input.flushMotion()
        assertEquals("motion", sent.last().first)
        assertEquals(listOf(32768, 2), events("mouse_move").map { it.getValue("x").jsonPrimitive.int })
        blocked = "control"; input.tapKey(65)
        assertFalse(input.active)
    }

    @Test fun expiryDoesNotReplayHeldInputAndStopReleasesInReverseOrder() {
        input.start(true); input.key(17, true); notify("input_expired", 1)
        input.tapKey(65); notify("input_ready", 1); input.tapKey(66)
        assertEquals(1, events("key").size)
        assertEquals(JsonPrimitive(2), sent.last().second.getValue("args").jsonObject["epoch"])
        notify("input_ready", 2)
        input.key(16, true); input.key(37, true); input.stop(); input.stop()
        val keys = events("key")
        assertEquals(listOf(17, 16, 37, 37, 16), keys.map { it.getValue("key_code").jsonPrimitive.int })
        assertEquals(JsonPrimitive(true), keys[2].getValue("extra").jsonObject["extended"])
        assertEquals(JsonPrimitive(false), sent.last().second.getValue("args").jsonObject["active"])
    }

    @Test fun textSplitsByCodePointAndNeverSendsMalformedSurrogates() {
        input.start(true)
        val chunk = "😀".repeat(256)
        input.commit(chunk + "中a 1，\uD800\u0000\r\n\t")
        assertEquals(listOf(chunk, "中a 1，"), events("text").map { it.getValue("text").jsonPrimitive.content })
        assertEquals(listOf(13, 13, 9, 9), events("key").map { it.getValue("key_code").jsonPrimitive.int })
        assertEquals(65, virtualKey(KeyEvent.KEYCODE_A))
        assertEquals(123, virtualKey(KeyEvent.KEYCODE_F12))
        assertNull(virtualKey(KeyEvent.KEYCODE_BACK))
    }

    @Test fun completeKeyboardSeparatesExtendedKeysAndNumpad() {
        val keys = keyboardKeys.values
        val codes = keys.map { it.vk }.toSet()
        for (range in listOf(48..57, 65..90, 96..105, 112..123, 33..40, 186..192, 219..222)) {
            assertTrue(codes.containsAll(range.toList()))
        }
        assertEquals(setOf(false, true), keys.filter { it.vk == 13 }.map { it.extended }.toSet())
        assertEquals(105, virtualKey(KeyEvent.KEYCODE_NUMPAD_9))
        assertEquals(111, virtualKey(KeyEvent.KEYCODE_NUMPAD_DIVIDE))
        for (code in listOf(37, 44, 45, 46, 91, 93, 111, 144)) assertTrue(extendedKey(code))
        assertFalse(extendedKey(97))
    }

    @Test fun virtualChordsReleaseInReverseOrderAndCannotSurviveFocusLoss() {
        val state = VirtualKeyState(input)
        val ctrl = VirtualKey("Ctrl", 17)
        val shift = VirtualKey("Shift", 16)
        val letter = VirtualKey("a", 65)
        state.down(1, listOf(ctrl)); state.down(2, listOf(letter))
        assertFalse(state.active(ctrl))
        assertTrue(sent.isEmpty())
        input.start(true)
        state.down(1, listOf(ctrl)); state.down(2, listOf(shift))
        assertEquals(listOf(17, 16), keyEvents())
        state.down(3, listOf(letter)); state.cancel(); state.release(3)
        assertEquals(listOf(17, 16, 65, 65, 16, 17), events("key").map { it.getValue("key_code").jsonPrimitive.int })
        assertEquals(listOf(true, true, true, false, false, false), events("key").map { it.getValue("pressed").jsonPrimitive.boolean })
        assertFalse(state.active(letter) || state.active(ctrl) || state.active(shift))
        state.down(1, listOf(ctrl)); state.down(2, listOf(letter)); input.stop(); state.cancel()
        assertEquals(10, events("key").size)
        assertFalse(input.active)
    }

    @Test fun releasingOneFingerCannotLatchOrReplayModifiers() {
        input.start(false)
        val state = VirtualKeyState(input)
        state.down(1, listOf(vk(16)))
        state.down(1, listOf(vk(16)))
        state.down(2, listOf(vk(87)))
        assertEquals(listOf(16, 87), keyEvents())
        state.release(1); state.release(1)
        assertTrue(state.active(vk(87)))
        assertFalse(state.active(vk(16)))
        state.release(2)
        state.tap(listOf(vk(67)))
        assertEquals(listOf(16, 87, -16, -87, 67, -67), keyEvents())
        assertTrue(events("text").isEmpty())
    }

    private fun touchContacts() = events("touch").last().getValue("extra").jsonObject
        .getValue("contacts").jsonArray.map { it.jsonObject }

    @Test fun invalidSecondPointerCancelsAtBothLastCommittedPositions() {
        input.start(false)
        val touch = TouchInput(input)
        touch.frame(MotionEvent.ACTION_DOWN, 7, mapOf(7 to center))
        touch.frame(MotionEvent.ACTION_POINTER_DOWN, 2, mapOf(7 to Position(1, 2), 2 to Position(3, 4)))
        touch.frame(MotionEvent.ACTION_MOVE, null, mapOf(7 to Position(50, 60), 2 to null))
        val cancel = touchContacts()
        assertEquals(listOf(1, 3), cancel.map { it.getValue("x").jsonPrimitive.int })
        assertEquals(listOf(2, 4), cancel.map { it.getValue("y").jsonPrimitive.int })
        assertTrue(cancel.all { it["phase"] == JsonPrimitive("cancel") })
        touch.frame(MotionEvent.ACTION_POINTER_DOWN, 5, mapOf(5 to center))
        touch.frame(MotionEvent.ACTION_UP, 7, mapOf(7 to center))
        assertEquals(3, events("touch").size)
        assertTrue(sent.all { it.first == "control" })
    }

    @Test fun partialLiftUsesOldPointAndIdsCanBeReusedOnlyInTheLiveEpoch() {
        input.start(false)
        val touch = TouchInput(input)
        touch.frame(MotionEvent.ACTION_DOWN, 1, mapOf(1 to center))
        touch.frame(MotionEvent.ACTION_POINTER_DOWN, 4, mapOf(1 to center, 4 to Position(4, 4)))
        touch.frame(MotionEvent.ACTION_POINTER_UP, 1, mapOf(4 to Position(5, 5), 1 to null))
        assertEquals(listOf(5, center.x), touchContacts().map { it.getValue("x").jsonPrimitive.int })
        touch.frame(MotionEvent.ACTION_POINTER_DOWN, 1, mapOf(4 to center, 1 to center))
        assertEquals(JsonPrimitive("down"), touchContacts().last()["phase"])
        notify("input_expired", 1); notify("input_ready", 2)
        touch.cancel()
        assertEquals(4, events("touch").size)
        touch.frame(MotionEvent.ACTION_DOWN, 1, mapOf(1 to center))
        blocked = "control"
        assertFalse(input.touch(listOf(TouchContact(1, 0, 0, "move"))))
        assertFalse(input.active)
        blocked = ""; input.start(false); touch.cancel()
        assertEquals(5, events("touch").size)
    }

    @Test fun touchFailureOnlyDowngradesTheCurrentEpochOnceAndKeepsKeys() {
        var failures = 0
        input.onTouchFailure = { failures++ }
        input.start(false)
        notify("touch_failed", 0)
        assertEquals(0, failures)
        repeat(2) { notify("touch_failed", 1) }
        assertEquals(1, failures)
        assertFalse(input.touch(listOf(TouchContact(2, 1, 2, "down"))))
        input.tapKey(87)
        assertEquals(2, events("key").size)
        assertTrue(events("mouse_button").isEmpty())
    }

    private fun keyEvents() = events("key").map {
        val code = it.getValue("key_code").jsonPrimitive.int
        if (it.getValue("pressed").jsonPrimitive.boolean) code else -code
    }
    private fun vk(code: Int) = keyboardKeys.getValue(code to extendedKey(code))

    @Test fun independentGameFingersShareHeldKeysWithHardwareAndShortcuts() {
        input.start(false)
        val state = VirtualKeyState(input)
        state.down(1, listOf(vk(87)))
        state.down(2, listOf(vk(68)))
        assertEquals(listOf(87, 68), keyEvents())
        state.down(3, listOf(vk(32))); state.release(3)
        state.down(4, listOf(vk(87))); state.release(2); state.release(1)
        assertEquals(listOf(87, 68, 32, -32, -68), keyEvents())
        input.key(87, true); state.release(4)
        assertEquals(-68, keyEvents().last())
        input.key(87, false)
        state.down(5, listOf(vk(16)))
        state.tap(listOf(vk(87), vk(16)))
        assertEquals(listOf(-87, 16, 87, -87), keyEvents().takeLast(4))
        state.cancel()
        assertEquals(-16, keyEvents().last())
        assertTrue(events("text").isEmpty())
    }

    @Test fun customChordsPrioritizeModifiersAndCannotReplayAcrossRecovery() {
        input.start(false)
        val state = VirtualKeyState(input)
        state.tap(listOf(vk(83), vk(17), vk(16)))
        assertEquals(listOf(17, 16, 83, -83, -16, -17), keyEvents())
        state.down(1, listOf(vk(87), vk(68)))
        notify("input_expired", 1); notify("input_ready", 2)
        state.release(1); state.tap(listOf(vk(83)))
        assertEquals(8, keyEvents().size)
        VirtualKeyState(input).tap(listOf(vk(87), vk(68)))
        assertEquals(listOf(87, 68, -68, -87), keyEvents().takeLast(4))
    }

    @Test fun directionChangesKeepCommonKeysHeldWhileJumpAndSprintAreIndependent() {
        input.start(false)
        val layout = defaultGameLayout()
        val pad = GamePress(input, layout[0])
        val jump = GamePress(input, layout[1])
        val sprint = GamePress(input, layout[2])
        sprint.down(0f, 0f); pad.down(0f, -1f); pad.move(.1f, -.9f)
        pad.move(1f, -1f); jump.down(0f, 0f); jump.release(); jump.release()
        pad.move(1f, 0f); pad.move(0f, 0f); sprint.release(); pad.release()
        assertEquals(listOf(16, 87, 68, 32, -32, -87, -68, -16), keyEvents())
        assertTrue(events("mouse_button").isEmpty()); assertTrue(events("touch").isEmpty())
    }
    @Test fun gameChordsShareHardwareKeysAndCancelledContactsCannotReenter() {
        val key = defaultGameLayout()[1].copy(keys = listOf(vk(87), vk(16)), title = "冲刺")
        input.start(false)
        val chord = GamePress(input, key)
        chord.down(0f, 0f); input.key(87, true); chord.release(); input.key(87, false)
        assertEquals(listOf(16, 87, -16, -87), keyEvents())
        val pad = GamePress(input, defaultGameLayout()[0])
        pad.down(1f, 0f); notify("input_expired", 1); notify("input_ready", 2)
        pad.move(0f, 1f); pad.release()
        assertEquals(5, keyEvents().size)
        val next = GamePress(input, key)
        next.down(0f, 0f); input.stop(); next.release()
        GamePress(input, key).down(0f, 0f)
        assertEquals(listOf(16, 87, -87, -16), keyEvents().takeLast(4))
    }
    @Test fun mappedMouseRequiresPositionAndSurvivesNormalPointerCancellation() {
        val key = defaultGameLayout()[1].copy(mouse = 1, keys = emptyList())
        input.start(false)
        assertFalse(GamePress(input, key).down(0f, 0f))
        assertTrue(events("mouse_button").isEmpty())
        input.move(center)
        val first = GamePress(input, key); val second = GamePress(input, key)
        first.down(0f, 0f); second.down(0f, 0f)
        pointer.directDrag = true
        pointer.down(0, 0f, 0f, 0, center); pointer.move(80f, 0f, 40, Position(35, 85))
        first.release(); pointer.cancel()
        assertEquals(1, events("mouse_button").size)
        second.release(); second.release()
        assertEquals(listOf(true, false), events("mouse_button").map { it.getValue("pressed").jsonPrimitive.boolean })
        assertEquals(JsonPrimitive(35), events("mouse_move").last()["x"])
        val right = GamePress(input, key.copy(mouse = 2))
        right.down(0f, 0f); input.stop(); right.release()
        assertEquals(listOf(1, 1, 2, 2), events("mouse_button").map { it.getValue("button").jsonPrimitive.int })
    }
}
