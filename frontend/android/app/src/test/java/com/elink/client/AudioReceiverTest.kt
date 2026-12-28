package com.elink.client

import org.junit.Assert.*
import org.junit.Test
import org.webrtc.RTCStats

class AudioReceiverTest {
    private class FakeTrack(var on: Boolean) : PlaybackTrack {
        val changes = mutableListOf<Boolean>()
        val gains = mutableListOf<Double>()
        var ignoreSwitch = false
        var throwSwitch = false
        var throwGain = false
        var returnValue = false
        override fun enabled() = on
        override fun setEnabled(value: Boolean): Boolean {
            changes += value
            if (throwSwitch) error("switch")
            if (!ignoreSwitch) on = value
            return returnValue
        }
        override fun setVolume(gain: Double) {
            if (throwGain) error("gain")
            gains += gain
        }
    }

    private val reports = mutableListOf<AudioReport>()
    private val receiver = AudioReceiver { reports += it }
    private val failure get() = reports.last().failure
    private fun sample(bytes: Long) = InboundAudio("one", bytes, null, null, null)

    @Test fun appMuteBackgroundAndReplacementNeverTearDownThePlaybackDevice() {
        val calls = mutableListOf<String>()
        val audio = AudioReceiver(startPlayout = { calls += "start" }, muteSpeaker = { calls += "mute=$it" }) {
            reports += it
        }
        audio.update(true, 80, true)
        assertTrue(calls.isEmpty())
        audio.attach(FakeTrack(true))
        audio.output(true)
        audio.update(true, 60, true)
        assertEquals(listOf("start", "mute=false"), calls)
        repeat(2) { audio.update(true, 0, true) }
        audio.update(true, 60, true)
        audio.update(true, 60, false)
        audio.update(true, 60, true)
        audio.attach(FakeTrack(false))
        audio.detach()
        assertEquals(listOf("start") + List(8) { "mute=${it % 2 == 1}" }, calls)
        assertTrue(reports.all { it.failure == null })
    }

    @Test fun startupFailureCanRetryButCannotMaskAnOutputError() {
        var attempts = 0
        val audio = AudioReceiver(startPlayout = { if (++attempts == 1) error("failed") }) { reports += it }
        audio.update(true, 80, true)
        audio.attach(FakeTrack(true))
        assertTrue(failure.orEmpty().contains("输出启用失败"))
        audio.fail("声音输出中断")
        audio.update(true, 80, true)
        assertEquals(2, attempts)
        assertTrue(failure.orEmpty().contains("输出中断"))
        audio.output(true)
        assertNull(failure)
    }

    @Test fun alreadyEnabledAndVolumeChangesDoNotToggleTheTrack() {
        val track = FakeTrack(true)
        receiver.update(true, 100, true)
        receiver.attach(track)
        receiver.update(true, 100, true)
        receiver.update(true, 80, true)
        receiver.update(true, 53, true)
        assertEquals(listOf(1.0, .8, .53), track.gains)
        assertTrue(track.changes.isEmpty())
        repeat(2) { assertFalse(receiver.update(true, 53, false)) }
        repeat(2) { assertTrue(receiver.update(true, 53, true)) }
        repeat(2) { receiver.update(true, 0, true) }
        assertEquals(listOf(false, true, false), track.changes)
        assertTrue(reports.all { it.failure == null }) // even with a false return and matching readback
        assertTrue(reports.last().message.contains("Elink 已静音"))
        receiver.detach()
        assertEquals(3, track.changes.size)
        assertNull(failure)
    }

    @Test fun firstFrameAndDataChannelsCanArriveInEitherOrder() {
        for (channelsFirst in listOf(false, true)) {
            val track = FakeTrack(true)
            receiver.update(true, 70, false)
            receiver.attach(track)
            if (channelsFirst) receiver.update(true, 70, false)
            receiver.update(true, 70, true)
            if (!channelsFirst) receiver.update(true, 70, true)
            receiver.update(true, 70, true) // control to watch-only is not a reason to stop audio
            assertEquals(listOf(false, true), track.changes)
            assertTrue(reports.all { it.failure == null })
            receiver.detach()
        }
    }

    @Test fun verifiesActualStateAndSeparatesSwitchGainAndOutputFailures() {
        val track = FakeTrack(false).apply { ignoreSwitch = true; returnValue = true }
        receiver.update(true, 100, true)
        receiver.attach(track)
        assertEquals("音轨启用失败，继续显示画面", failure)
        track.ignoreSwitch = false
        receiver.update(true, 100, true)
        assertNull(failure)
        track.throwSwitch = true
        receiver.update(true, 0, true)
        assertEquals("音轨暂停失败，继续显示画面", failure)
        track.throwSwitch = false
        track.throwGain = true
        receiver.update(true, 75, false)
        assertFalse(track.on)
        assertEquals("音轨音量设置失败，继续显示画面", failure)
        receiver.fail("输出失败")
        track.throwGain = false
        receiver.update(true, 75, true)
        assertEquals(.75, track.gains.last(), .0)
        assertEquals("输出失败，继续显示画面", failure)
        receiver.output(true)
        assertNull(failure)
        track.throwSwitch = true
        receiver.update(true, 75, false)
        assertNotNull(failure)
        receiver.attach(FakeTrack(false))
        assertNull(failure)
    }

    @Test fun negotiatedPlaybackWaitsForFocusAndTrackAndSurvivesMute() {
        val state = AudioState()
        assertTrue(state.message.contains("未协商"))
        state.allowed = true
        state.volume = 65
        assertFalse(state.playing)
        assertTrue(state.message.contains("暂停"))
        state.foreground = true
        assertTrue(state.message.contains("等待系统音轨"))
        state.attached = true
        state.output = true
        repeat(6) { state.sample(null) }
        assertTrue(state.message.contains("暂无收包统计"))
        state.sample(sample(100))
        assertTrue(state.message.contains("65%"))
        state.volume = 0
        assertTrue(state.message.contains("Elink 已静音"))
        state.sample(null)
        state.volume = 55
        state.foreground = false
        assertFalse(state.playing)
        state.foreground = true
        state.sample(sample(100))
        assertTrue(state.message.contains("55%"))
    }

    @Test fun countersDoNotOverrideOutputErrorsOrDetachedTracks() {
        val state = AudioState().apply { allowed = true; attached = true; foreground = true; volume = 80 }
        repeat(4) { state.sample(sample(200)) }
        assertTrue(state.message.contains("停滞"))
        assertEquals(state.message, state.failure)
        state.sample(sample(250))
        assertTrue(state.message.contains("等待本机"))
        state.host = HostAudioStats("silent")
        repeat(5) { state.sample(sample(250)) }
        assertTrue(state.message.contains("静音信号"))
        assertNull(state.failure)
        state.host = HostAudioStats("failed")
        assertTrue(state.message.contains("采集失败"))
        assertEquals(state.message, state.failure)
        state.error = "输出失败"
        state.host = HostAudioStats("active")
        state.sample(sample(300))
        assertTrue(state.message.contains("输出失败"))
        state.stopped = true
        state.attached = false
        state.sample(sample(350))
        assertTrue(state.message.contains("停止共享"))
        assertNull(state.failure)
    }

    @Test fun packetDeltasSilenceAndStatsResetUseTheSameInboundStream() {
        val state = AudioState().apply { allowed = true; attached = true; foreground = true; volume = 80; output = true }
        val first = InboundAudio("one", 200, 3, 1.0, 2.0)
        state.sample(first)
        assertTrue(state.details.contains("信号未知"))
        repeat(5) { state.sample(first.copy(packets = 4L + it, duration = 3.0 + it)) }
        assertTrue(state.message.contains("未检测到声音"))
        assertNull(state.failure)
        state.sample(first.copy(packets = 15, duration = 9.0, energy = 1.2))
        assertTrue(state.details.contains("有信号"))
        state.sample(first)
        assertTrue(state.details.contains("信号未知"))
        repeat(2) { state.sample(first) }
        state.sample(first.copy(id = "two", duration = 3.0))
        assertTrue(state.details.contains("信号未知"))
        assertNull(state.failure)
        repeat(6) { state.sample(first.copy(bytes = null, packets = null)) }
        assertNull(state.failure)
        repeat(4) { state.sample(first.copy(bytes = null)) }
        assertTrue(state.failure.orEmpty().contains("停滞"))
        state.sample(first.copy(bytes = null, packets = 4))
        assertNull(state.failure)
    }

    @Test fun inboundFieldTypesAndLegacyMissingFields() {
        val stats = RTCStats(0L, "inbound-rtp", "one", mapOf(
            "bytesReceived" to 100.toBigInteger(), "packetsReceived" to 5,
            "totalAudioEnergy" to 0.35, "totalSamplesDuration" to 2.5
        ))
        assertEquals(InboundAudio("one", 100, 5, .35, 2.5), inboundAudio(stats))
        val missing = RTCStats(0L, "inbound-rtp", "two", mapOf("bytesReceived" to -1, "totalAudioEnergy" to Double.NaN))
        assertEquals(InboundAudio("two", null, null, null, null), inboundAudio(missing))
    }

    @Test fun samplesFromPreviousTracksOrBeforePauseCannotLeakIntoNewBaselines() {
        receiver.update(true, 50, true)
        receiver.attach(FakeTrack(true))
        receiver.capture(HostAudioStats("active", 400, 300))
        val first = receiver.generation
        receiver.sample(sample(900), first)
        assertTrue(reports.last().details.contains("400 帧 · 发送 300 包"))
        receiver.update(true, 50, false)
        receiver.update(true, 50, true)
        receiver.sample(sample(900), first)
        assertFalse(reports.last().details.contains("900 字节"))
        val second = receiver.generation
        receiver.attach(FakeTrack(false))
        receiver.sample(sample(900), second)
        assertFalse(reports.last().details.contains("400 帧"))
        assertFalse(reports.last().details.contains("900 字节"))
        assertNull(failure)
    }
}
