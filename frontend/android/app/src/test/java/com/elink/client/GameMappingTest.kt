package com.elink.client

import org.junit.Assert.*
import org.junit.Test

class GameMappingTest {
    private val defaults = defaultGameLayout()
    private val area = GameArea(1920, 1080, 3f)

    @Test fun defaultLayoutAndEditsSurviveRoundTripWithoutChangingTheOriginal() {
        assertEquals(listOf("方向盘", "空格", "Shift", "E"), defaults.map { it.label })
        assertEquals(listOf("W", "D", "S", "A"), defaults.first().keys.map { it.displayName })
        val chord = KeyboardShortcut("突进", listOf(keyboardKeys.getValue(16 to false), keyboardKeys.getValue(38 to true)))
        val saved = area.newKey(defaults)!!.copy(keys = chord.keys, title = chord.name, opacity = 45)
        val draft = defaults.dropLast(1) + defaults.last().copy(mouse = 1, keys = emptyList()) + saved
        assertEquals(draft, decodeGameLayout(encodeGameLayout(draft)))
        assertEquals("E", defaults.last().label)
        assertEquals(defaults, decodeGameLayout(null))
    }
    @Test fun invalidLayoutsRestoreThePreset() {
        val json = encodeGameLayout(defaults.dropLast(1))
        for (bad in listOf("", "{}", json.replace("\"version\":1", "\"version\":2"),
            json.replace("\"vk\":87", "\"vk\":999"), json.replace("\"id\":1", "\"id\":0"),
            json.replace("\"size\":132", "\"size\":0"), json.replace("\"x\":0.06", "\"x\":2.0"))) {
            assertEquals(defaults, decodeGameLayout(bad))
        }
    }
    @Test fun fullHitTargetsStayInsideTheVideoAreaAndOverlapIsRejected() {
        for (region in listOf(area, GameArea(1080, 1047, 2.75f), GameArea(310, 188, 1.5f))) {
            assertFalse(region.overlaps(defaults))
            val key = region.newKey(defaults)!!
            assertFalse(region.overlaps(defaults + key))
            assertTrue(region.overlaps(defaults + defaults.first().copy(id = 8)))
            val moved = region.bounds(region.move(key, 5000f, -5000f))
            assertEquals(region.width, moved.left + moved.width)
            assertEquals(0, moved.top)
        }
    }
    @Test fun clockwisePadSupportsEightDirectionsAndADeadZone() {
        assertEquals(0, directionMask(.1f, -.1f))
        assertEquals(listOf(1, 3, 2, 6, 4, 12, 8, 9), listOf(0 to -1, 1 to -1, 1 to 0, 1 to 1,
            0 to 1, -1 to 1, -1 to 0, -1 to -1).map { directionMask(it.first.toFloat(), it.second.toFloat()) })
    }
}
