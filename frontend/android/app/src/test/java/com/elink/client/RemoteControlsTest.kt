package com.elink.client

import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import org.junit.Assert.*
import org.junit.Test

class RemoteControlsTest {
    @Test fun deviceSettingsDoNotMixDisplayPathWithCodecPreferences() {
        val data = """{"height":540,"fps":24,"rate":2000,"codec":"av1","encoder":"auto","decoder":"system","capture":"dxgi"}"""
        for (path in listOf("system", "software", "auto", "hardware:chip")) {
            val expected = if (path == "system") "software" else path
            assertEquals(DisplaySettings(540,24,2000) to VideoPreference("av1", decoder=expected, capture="dxgi"),
                readVideoPreference(data.replace("system", path)))
        }
        assertNull(readVideoPreference(data.replace("system", "cpu")))
        assertNull(readVideoPreference(data.replace("dxgi", "gdi")))
        assertNull(readVideoPreference(data.replace("2000", "55000")))
        assertEquals(listOf("auto", "gpu", "cpu"), displayNames.keys.toList())
    }

    @Test fun oneSoftwareOptionRegardlessOfFactoryCount() {
        val profiles = videoTestDevice().profiles
        for (implementations in listOf(setOf("software"), setOf("system"), setOf("system", "software"))) {
            val video = LocalVideo(profiles, mapOf("av1" to implementations + "auto"))
            assertEquals(listOf("auto", "software"), video.decoderOptions("av1"))
        }
        val hardwareOnly = videoTestDevice().decoderOptions("hevc")
        assertEquals(listOf("auto", "hardware", "hardware:hevc"), hardwareOnly)
        assertEquals(listOf("auto"), LocalVideo(emptyList(), mapOf("av1" to setOf("system"))).decoderOptions("av1"))
        assertEquals("软件解码", decoderLabel("software"))
        assertEquals(decoderLabel("software"), decoderLabel("system"))
    }

    @Test fun defaultAndCornerDragsKeepTheWholeBallInsideTheSafeArea() {
        val start = BallPosition()
        assertEquals(IntOffset(300, 640), start.offset(300, 640))
        val topLeft = start.move(-500f, -900f, 300, 640)
        assertEquals(IntOffset.Zero, topLeft.offset(300, 640))
        assertEquals(IntOffset(300, 0), topLeft.move(450f, 0f, 300, 640).offset(300, 640))
        assertEquals(IntOffset(0, 640), topLeft.move(0f, 1000f, 300, 640).offset(300, 640))
        assertEquals(BallPosition(), BallPosition(Float.NaN, Float.POSITIVE_INFINITY).bounded())
    }

    @Test fun rotationAndImeDoNotOverwriteRelativePosition() {
        val position = BallPosition().move(-225f, -160f, 300, 640)
        assertEquals(IntOffset(75, 480), position.offset(300, 640))
        assertEquals(IntOffset(160, 225), position.offset(640, 300))
        assertEquals(IntOffset(75, 150), position.offset(300, 200))
        assertEquals(IntOffset.Zero, position.offset(-1, 0))
        assertEquals(position, position.move(50f, 50f, 0, -1))
        assertEquals(IntOffset(75, 480), position.offset(300, 640))
    }

    @Test fun watchOnlyHasNoInputPageOrCanvas() {
        assertEquals(listOf("画面", "显示", "输入", "声音"), ControlPage.available(true).map { it.title })
        assertEquals(listOf("画面", "显示", "声音"), ControlPage.available(false).map { it.title })
        val controls = RemoteControlsState()
        assertFalse(controls.canvasEnabled(false))
        for (page in ControlPage.available(false)) {
            controls.show(page)
            controls.keys()
            assertEquals(ControlLayer.PANEL, controls.layer)
            assertFalse(controls.canvasEnabled(false))
        }
        controls.close()
        assertFalse(controls.canvasEnabled(false))
    }

    @Test fun backDismissesOneLayerAtATimeAndNeverDisconnectsOnTabChange() {
        val state = RemoteControlsState()
        var hides = 0
        var disconnects = 0
        fun back(typing: Boolean = false) = state.back(typing, { hides++ }, { disconnects++ })
        state.show(ControlPage.INPUT)
        state.keys()
        back(true)
        assertEquals(1, hides)
        assertEquals(ControlLayer.KEYS, state.layer)
        back()
        assertEquals(ControlLayer.PANEL, state.layer)
        assertEquals(ControlPage.INPUT, state.page)
        state.keys()
        state.show(ControlPage.SOUND)
        assertEquals(ControlLayer.PANEL, state.layer)
        back()
        assertTrue(state.canvasEnabled(true))
        state.show(ControlPage.DISPLAY)
        state.zoom()
        assertFalse(state.panelOpen)
        assertFalse(state.canvasEnabled(true))
        back()
        assertTrue(state.canvasEnabled(true))
        assertEquals(0, disconnects)
        back()
        assertEquals(1, disconnects)
    }

    @Test fun snapsByPixelDistanceAndPrefersPreviousEdgeForTies() {
        assertEquals(BallPosition(0f, .25f), BallPosition(.4f, .25f).docked(100, 400))
        assertEquals(BallPosition(1f, .5f), BallPosition(.9f, .5f).docked(100, 400))
        assertEquals(BallPosition(.4f, 0f), BallPosition(.4f, .25f).docked(400, 100))
        assertEquals(BallPosition(.4f, 1f), BallPosition(.4f, .8f).docked(400, 100))
        val middle = BallPosition(.5f, .5f)
        for (edge in listOf(BallPosition(0f, .5f), BallPosition(.5f, 1f))) {
            assertEquals(edge, middle.docked(100, 100, edge))
        }
        assertEquals(IntOffset.Zero, middle.docked(0, -1).offset(0, -1))
        assertEquals(BallPosition(1f, .5f), middle.docked(100, 400))
    }

    @Test fun everyExpandedPageLeavesAtLeastHalfOfTheSafeHeightForVideo() {
        for (height in listOf(480, 641, 800, 801, 2401)) {
            for (page in ControlPage.entries) {
                val dock = dockHeightPx(height, 48, page, docked = true, typing = false, adjusting = false)
                assertEquals(height / 2, dock)
                assertEquals((height + 1) / 2, height - dock)
            }
        }
    }

    @Test fun collapsedWatchBarAndExpandedPageRestoreAfterImeOrZoom() {
        for (page in listOf(null, ControlPage.PICTURE, ControlPage.INPUT)) {
            fun height(docked: Boolean = true, ime: Boolean = false, zoom: Boolean = false) =
                dockHeightPx(2401, 144, page, docked, ime, zoom)
            val expected = if (page == null) 144 else 1200
            assertEquals(expected, height())
            assertEquals(0, height(ime = true))
            assertEquals(expected, height())
            assertEquals(0, height(zoom = true))
            assertEquals(expected, height())
            assertEquals(0, height(docked = false))
        }
    }

    @Test fun allKeyGroupsFitTheRegularHalfScreenWithoutShrinkingOnShortScreens() {
        assertEquals(44.dp, with(Density(1f)) { dockedKeyHeight(255.dp, 0) })
        for (group in KeyGroup.entries.filter { it != KeyGroup.SHORTCUTS }) for (picking in listOf(false, true)) {
            val rows = group.rows.size + if (picking) 2 else 1
            with(Density(1f)) {
                val expected = when (rows) { 4 -> 44.dp; 5 -> 41.dp; 6 -> 34.dp; else -> error("unexpected row count") }
                assertEquals(expected, dockedKeyHeight(255.dp, rows))
                assertEquals(34.dp, dockedKeyHeight(120.dp, rows))
                assertEquals(44.dp, dockedKeyHeight(520.dp, rows))
                assertEquals(41.dp, dockedKeyHeight(255.dp, 5))
            }
            for (scale in listOf(1f, 2f, 2.625f, 2.75f, 3f)) with(Density(scale)) {
                val fixed = 3 * 48.dp.roundToPx() + 1.dp.roundToPx()
                val available = 800.dp.roundToPx() / 2 - fixed
                val key = dockedKeyHeight(available.toDp(), rows).roundToPx()
                val used = 2 * 3.dp.roundToPx() + 32.dp.roundToPx() + rows * (key + 2.dp.roundToPx())
                assertTrue("${group.title} at density $scale: $used > $available", used <= available)
            }
        }
    }

    @Test fun bitrateProgressIsLinearAcrossAutomaticFullAndLegacyRanges() {
        val full = DisplaySettings.bitrates.last()
        assertEquals(0f, bitrateFraction(0, full), 0f)
        assertEquals(.02f, bitrateFraction(1000, full), .0001f)
        assertEquals(.26f, bitrateFraction(13000, full), .0001f)
        assertEquals(1f, bitrateFraction(50000, full), 0f)
        assertEquals(1f, bitrateFraction(4000, 4000), 0f)
        assertEquals(0f, bitrateFraction(-1000, full), 0f)
        assertEquals(1f, bitrateFraction(5000, 4000), 0f)
        assertEquals(0f, bitrateFraction(0, 0), 0f)
    }

    @Test fun bitratePreviewRoundsToWholeMbpsAndCommitsKbpsWithinTheNegotiatedLimit() {
        assertEquals(0, bitrateKbps(-1f, 50000))
        assertEquals(0, bitrateKbps(.49f, 50000))
        assertEquals(1000, bitrateKbps(.5f, 50000))
        assertEquals(13000, bitrateKbps(12.5f, 50000))
        assertEquals(13000, bitrateKbps(13.49f, 50000))
        assertEquals(4000, bitrateKbps(13f, 4000))
        assertEquals(50000, bitrateKbps(51f, 50000))
    }

    @Test fun keypadRequiresPresentedLandscapeOrSquareVideoInPortraitWindow() {
        val video = VideoGeometry(1280, 720, 0)
        assertTrue(useKeypad(400, 800, video, true))
        assertTrue(useKeypad(400, 800, video.copy(width = 720), true))
        for (rotation in listOf(90, 270)) {
            assertFalse(useKeypad(400, 800, video.copy(rotation = rotation), true))
            assertTrue(useKeypad(400, 800, VideoGeometry(720, 1280, rotation), true))
        }
        assertFalse(useKeypad(400, 800, video.copy(width = 360), true))
        assertFalse(useKeypad(400, 800, video, false))
        assertFalse(useKeypad(400, 800, null, true))
        assertFalse(useKeypad(400, 800, video.copy(height = 0), true))
        assertFalse(useKeypad(400, 400, video, true))
        assertFalse(useKeypad(800, 400, video, true))
    }

    @Test fun digitsAndDirectionsOnlyAppearOnceAndOnlyInSymbols() {
        val visible = visibleKeyboardKeys
        assertEquals(4, KeyGroup.entries.size)
        assertEquals(visible.size, visible.distinctBy { it.code }.size)
        for (vk in (48..57) + (37..40)) assertEquals(1, visible.count { it.vk == vk })
        assertFalse(KeyGroup.MAIN.rows.flatten().any { it.vk in 48..57 || it.vk in 37..40 })
        assertEquals("1234567890", KeyGroup.SYMBOLS.rows.first().joinToString("") { it.label })
        assertEquals("!@#\$%^&*()", KeyGroup.SYMBOLS.rows.first().joinToString("") { it.shift })
        assertFalse(visible.any { it.vk in 96..111 || it.vk in listOf(144, 20, 45, 44, 145, 19, 93) })
        assertEquals(1, visible.count { it.vk == 13 })
        assertEquals(setOf(16, 17, 18, 91), visible.filter { it.modifier }.map { it.vk }.toSet())
        assertEquals((112..123).toList() + listOf(46, 36, 35, 33, 34), KeyGroup.FUNCTION.rows.flatten().map { it.vk })
        assertTrue(KeyGroup.SHORTCUTS.rows.isEmpty())
    }

    @Test fun invertedTUsesIdenticalWidthColumnsAndTwoInertCorners() {
        val symbols = KeyGroup.SYMBOLS
        assertEquals(3, symbols.rows.size)
        assertNull(symbols.directions(0))
        val pad = symbols.rows.indices.mapNotNull(symbols::directions)
        assertEquals(listOf(null, "↑", null), pad[0].map { it?.label })
        assertEquals(listOf("←", "↓", "→"), pad[1].map { it?.label })
        assertTrue(pad.flatten().filterNotNull().all { it.extended && it.weight == 1f })
        for (other in KeyGroup.entries - symbols) assertTrue(other.rows.indices.all { other.directions(it) == null })
    }

    @Test fun landscapeIsDefaultWithoutRenumberingAnExplicitSystemPreference() {
        assertEquals(listOf(1, 2, 0), remoteOrientations)
        for (old in 0..2) assertEquals(old, remoteOrientation(old))
        for (invalid in listOf(null, -1, 3, "0", 0L, false)) assertEquals(1, remoteOrientation(invalid))
    }

    @Test fun mappingEditorAndInputSubpageNeverDisconnectOrEnableTheViewerCanvas() {
        val state = RemoteControlsState()
        state.show(ControlPage.INPUT)
        state.mapping(true)
        state.back(false, { fail() }, { fail() })
        assertFalse(state.mappingPage)
        assertTrue(state.panelOpen)
        state.mapping(true)
        state.show(ControlPage.DISPLAY)
        assertFalse(state.mappingPage)
        state.close()
        state.mapping(true) // Docked keyboard keeps the live canvas until the editor opens.
        assertTrue(state.canvasEnabled(true))
        state.editMapping()
        assertFalse(state.mappingPage); assertFalse(state.canvasEnabled(true))
        assertFalse(state.canvasEnabled(false))
        state.back(false, { fail() }, { fail() })
        assertTrue(state.canvasEnabled(true)); assertFalse(state.canvasEnabled(false))
    }
}
