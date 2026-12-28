package com.elink.client

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class DisplaySettingsTest {
    @Test fun aSmallerNonPresetScreenIsCheckedAtItsActualDimensions() {
        val profile = DecoderProfile("chip", true, setOf(1080 to 60), AvcLevel.L52, 20000,
            sizeCheck = { it.width == 1600 && it.height == 900 && it.fps <= 60 })
        assertTrue(profile.supports(Picture(1600, 900, 60), AvcLevel.L52))
        assertFalse(profile.supports(Picture(1600, 900, 90), AvcLevel.L52))
    }

    @Test fun nonAvcUsesItsOwnProfileAndEvenDimensionsRatherThanAnAvcLevel() {
        val picture = Picture(3840, 2160, 120, 50000)
        assertEquals(picture, Picture.read(picture.json(), null))
        assertThrows(IllegalArgumentException::class.java) { Picture.read(picture.json(), AvcLevel.L52) }
        assertThrows(IllegalArgumentException::class.java) { picture.copy(width = 3839) }
        val profile = DecoderProfile("av1", false, setOf(2160 to 120), AvcLevel.LEGACY, 50000, "av1")
        assertTrue(profile.supports(picture, null))
        assertFalse(profile.supports(picture.copy(width = 3200), null))
    }

    @Test fun qualityPresetsResolveAndRoundTripWithinTheSupportedRange() {
        assertEquals(Picture(1280, 720, 30, 4000), DisplaySettings().resolve())
        assertEquals(Picture(960, 540, 24, 2000), DisplaySettings(540, 24, 2000).resolve())
        assertEquals(Picture(640, 360, 15, 1000), Picture.read(DisplaySettings(360, 15, 1000).resolve().json()))
        assertThrows(IllegalArgumentException::class.java) { DisplaySettings(480, 30, 4000) }
        assertThrows(IllegalArgumentException::class.java) { Picture.read(Picture(1280, 720, 60, 4000).json()) }
        assertThrows(IllegalArgumentException::class.java) {
            Picture.read(buildJsonObject {
                put("width", "1280")
                put("height", 720)
                put("fps", 30)
                put("bitrate_kbps", 4000)
            })
        }
    }

    @Test fun aspectFitCentersTheVideoAndZoomKeepsTheGestureAnchor() {
        val width = 1000
        val height = 1000
        val aspect = 16f / 9f
        val fitted = Viewport().bounds(width, height, aspect)
        assertEquals(1000, fitted.width)
        assertEquals(563, fitted.height)
        assertEquals(0, fitted.left)
        assertEquals(218, fitted.top)

        val centerX = width / 2f
        val centerY = height / 2f
        val zoomed = Viewport().transform(width, height, aspect, centerX, centerY, 0f, 0f, 2f)
        val bounds = zoomed.bounds(width, height, aspect)
        val sourceX = (centerX - fitted.left) * bounds.width / fitted.width + bounds.left
        val sourceY = (centerY - fitted.top) * bounds.height / fitted.height + bounds.top
        assertEquals(centerX, sourceX, 1f)
        assertEquals(centerY, sourceY, 1f)
    }

    @Test fun halfScreenFitCentersTheInputAndVideoRectangleBetweenBlackBars() {
        val videoHeight = 800 - dockHeightPx(800, 48, ControlPage.INPUT, true, false, false)
        assertEquals(400, videoHeight)
        val landscape = Viewport().bounds(360, videoHeight, 16f / 9f)
        assertEquals(Bounds(width = 360, height = 203, left = 0, top = 98), landscape)
        assertEquals(99, videoHeight - landscape.top - landscape.height)
        val square = Viewport().bounds(360, videoHeight, 1f)
        assertEquals(Bounds(width = 360, height = 360, left = 0, top = 20), square)
        assertEquals(20, videoHeight - square.top - square.height)
    }

    @Test fun zoomAndPanStayInsideTheViewport() {
        val zoomed = Viewport().transform(1000, 600, 16f / 9f, 500f, 300f, 5000f, -5000f, 8f)
        assertEquals(4f, zoomed.zoom)
        val bounds = zoomed.bounds(1000, 600, 16f / 9f)
        assertEquals(0, bounds.left)
        assertEquals(600 - bounds.height, bounds.top)
        assertEquals(1280, DisplaySettings().resolve().width)
    }

    @Test fun capEachCombinationWithoutMultiplyingIndependentMaxima() {
        val high = DisplaySettings(2160, 60, 50000).resolve()
        assertEquals(Picture(3840, 2160, 60, 50000), Picture.read(high.json(), AvcLevel.L52))
        assertFalse(AvcLevel.L51.allows(high))
        assertFalse(AvcLevel.L52.allows(high.copy(fps = 120)))
        assertTrue(AvcLevel.L52.allows(DisplaySettings(1440, 120, 50000).resolve()))
        assertFalse(AvcLevel.L40.allows(DisplaySettings(1080, 60, 4000).resolve()))
        assertFalse(AvcLevel.L40.allows(Picture(rate = 21000)))
        assertTrue(AvcLevel.L42.allows(DisplaySettings(1080, 60, 50000).resolve()))
        assertEquals((0..50).map { it * 1000 }, DisplaySettings.bitrates)
        assertThrows(IllegalArgumentException::class.java) { DisplaySettings(rate = 50001) }
        assertThrows(IllegalArgumentException::class.java) { DisplaySettings(rate = 1500) }
    }

    @Test fun probeMustMatchOneDecoderAndEmptyProbeOnlyAllowsLegacy() {
        val spec = DecoderProfile("test", true, setOf(720 to 30, 1080 to 60), AvcLevel.L42, 16000)
        val p = DisplaySettings(1080, 60, 16000).resolve()
        assertTrue(canDecode(p, AvcLevel.L42, listOf(spec)))
        assertFalse(canDecode(p.copy(rate = 17000), AvcLevel.L42, listOf(spec)))
        assertFalse(canDecode(p.copy(fps = 30), AvcLevel.L42, listOf(spec)))
        assertFalse(canDecode(p, AvcLevel.L52, listOf(spec)))
        assertFalse(canDecode(p, AvcLevel.L42, emptyList()))
        assertTrue(canDecode(Picture(), AvcLevel.LEGACY, emptyList()))
    }
}
